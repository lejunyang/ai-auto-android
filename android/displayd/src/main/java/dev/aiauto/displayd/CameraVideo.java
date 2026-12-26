package dev.aiauto.displayd;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.system.Os;
import android.system.OsConstants;
import android.view.Surface;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 功能用途：把操作员提供的本地 MP4 解码成摄像头画面，默认循环；没有应用打开摄像头时暂停。
 *
 * 解码到 SurfaceTexture，再读回到两张轮换的位图，与静态图片走同一条出流路径。
 * 读写位图的归属靠摄像头锁：流只在锁内读当前位图，本线程只写另一张，写完再在锁内交换。
 */
final class CameraVideo implements AutoCloseable {
    private static final long FIRST_FRAME_SECONDS = 4;
    private final FileDescriptor fd;
    private final Object lock;
    private final BooleanSupplier watched;
    private final Runnable published;
    private final boolean loop;
    private final MediaExtractor extractor = new MediaExtractor();
    private final MediaFormat format;
    private final String mime;
    final int width, height;
    final long durationMs;
    private final Bitmap[] frames = new Bitmap[2];
    private final CountDownLatch first = new CountDownLatch(1);
    private final Thread thread;
    private int current = -1;
    private volatile boolean stopped, ended;
    private volatile String error;
    private volatile long decoded, loops;

    /** 接管 fd；构造失败时由本类关闭它。watched 在 lock 内调用，返回当前是否有应用在取流。 */
    CameraVideo(FileDescriptor fd, long size, boolean loop, Object lock, BooleanSupplier watched, Runnable published)
            throws Protocol.Failure {
        this.fd = fd; this.loop = loop; this.lock = lock; this.watched = watched; this.published = published;
        try {
            // 由本进程按需读取，不把 shell 临时文件交给媒体服务打开，避免各 ROM 的文件标签差异。
            extractor.setDataSource(new FileSource(fd, size));
            int track = -1;
            for (int i = 0; i < extractor.getTrackCount() && track < 0; i++)
                if (String.valueOf(extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)).startsWith("video/")) track = i;
            if (track < 0) throw CameraPolicy.invalidVideo("no video track");
            format = extractor.getTrackFormat(track); mime = format.getString(MediaFormat.KEY_MIME);
            int codedWidth = format.getInteger(MediaFormat.KEY_WIDTH), codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT);
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
            CameraPolicy.video(mime, codedWidth, codedHeight, durationUs);
            int rotation = format.containsKey(MediaFormat.KEY_ROTATION) ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
            boolean swap = rotation == 90 || rotation == 270;
            width = swap ? codedHeight : codedWidth; height = swap ? codedWidth : codedHeight;
            durationMs = durationUs / 1000;
            extractor.selectTrack(track);
            for (int i = 0; i < frames.length; i++) frames[i] = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        } catch (Exception failure) {
            releaseInput(); recycle();
            if (failure instanceof Protocol.Failure known) throw known;
            throw CameraPolicy.invalidVideo("cannot read MP4: " + failure.getClass().getSimpleName());
        }
        thread = new Thread(this::run, "displayd-camera-video"); thread.setDaemon(true);
    }

    /** 等到第一帧真正解出来才算成功；失败时调用方保留原来的画面。 */
    void start() throws Protocol.Failure {
        thread.start();
        boolean ready = false;
        try { ready = first.await(FIRST_FRAME_SECONDS, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        String reason = error;
        if (ready && reason == null) return;
        close();
        throw CameraPolicy.invalidVideo(reason == null ? "no frame decoded in " + FIRST_FRAME_SECONDS + "s" : reason);
    }

    /** 仅在持有摄像头锁时调用。 */
    Bitmap frame() { return current < 0 ? null : frames[current]; }

    Map<String, Object> describe() {
        return Protocol.fields("width", width, "height", height, "durationMs", durationMs, "loop", loop,
                "state", error != null ? "failed" : ended ? "ended" : watched.getAsBoolean() ? "playing" : "paused",
                "frames", decoded, "loops", loops, "error", error);
    }

    /** 调用前必须已在摄像头锁内把本视频换下，之后不会再有流读取它的位图。 */
    @Override public void close() {
        boolean finished;
        synchronized (this) { stopped = true; finished = ended || !thread.isAlive(); }
        thread.interrupt();
        // 播放线程仍在时由它自己退出后回收，避免回收正在写入的位图。
        if (finished) recycle();
    }

    private void run() {
        try { decode(); }
        catch (InterruptedException stop) { /* 关闭视频时的正常退出。 */ }
        catch (Exception failure) {
            if (!stopped) {
                String reason = failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage()).replaceAll("[\\r\\n]", " ");
                error = reason.substring(0, Math.min(300, reason.length()));
                System.err.println("camera video stopped: " + error);
            }
        } finally {
            releaseInput();
            boolean discard;
            synchronized (this) { ended = true; discard = stopped; }
            first.countDown();
            if (discard) recycle();
        }
    }

    private void decode() throws Exception {
        MediaCodec codec = null; Target target = null;
        try {
            target = new Target(width, height);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, target.surface, null, 0); codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            VideoClock clock = new VideoClock();
            boolean inputDone = false; long loopFrames = 0;
            while (!stopped) {
                // 第一帧先解出来供校验和预览，之后没人看就停在原处。
                if (decoded > 0 && waitWatched()) clock.rebase();
                if (!inputDone) {
                    int index = codec.dequeueInputBuffer(5_000);
                    if (index >= 0) {
                        int size = extractor.readSampleData(codec.getInputBuffer(index), 0);
                        if (size < 0) { codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true; }
                        else { codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0); extractor.advance(); }
                    }
                }
                int index = codec.dequeueOutputBuffer(info, 5_000);
                if (index < 0) continue;
                boolean last = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                long delay = info.size > 0 ? clock.delay(System.nanoTime(), info.presentationTimeUs) : -1;
                if (delay < 0) codec.releaseOutputBuffer(index, false);
                else {
                    if (delay > 0) TimeUnit.NANOSECONDS.sleep(delay);
                    codec.releaseOutputBuffer(index, true);
                    int back = current == 0 ? 1 : 0;
                    target.read(frames[back]);
                    synchronized (lock) { current = back; published.run(); }
                    clock.shown(System.nanoTime(), info.presentationTimeUs);
                    decoded++; loopFrames++; first.countDown();
                }
                if (last) {
                    if (loopFrames == 0) throw new IOException("video has no decodable frame");
                    loops++;
                    if (!loop) return;
                    codec.flush(); extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                    clock.rebase(); inputDone = false; loopFrames = 0;
                }
            }
        } finally {
            if (codec != null) codec.release();
            if (target != null) target.close();
        }
    }

    /** 没有应用取流时等待，返回是否真的等过。 */
    private boolean waitWatched() throws InterruptedException {
        boolean waited = false;
        synchronized (lock) {
            while (!stopped && !watched.getAsBoolean()) { waited = true; lock.wait(); }
        }
        return waited;
    }

    private void releaseInput() {
        extractor.release();
        try { Os.close(fd); } catch (Exception ignored) { /* 只在本类内关闭一次。 */ }
    }

    private synchronized void recycle() {
        for (int i = 0; i < frames.length; i++) { if (frames[i] != null) frames[i].recycle(); frames[i] = null; }
    }

    /** 用 pread 按位置读取已删除的临时文件，不移动共享的文件偏移。 */
    private static final class FileSource extends MediaDataSource {
        private final FileDescriptor fd; private final long size;
        FileSource(FileDescriptor fd, long size) { this.fd = fd; this.size = size; }
        @Override public int readAt(long position, byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (position < 0 || position >= size) return -1;
            try {
                int count = Os.pread(fd, buffer, offset, (int) Math.min(length, size - position), position);
                return count == 0 ? -1 : count;
            } catch (android.system.ErrnoException failure) { throw new IOException(failure); }
        }
        @Override public long getSize() { return size; }
        @Override public void close() { /* fd 由 CameraVideo 统一关闭。 */ }
    }

    /** 解码线程独占的离屏渲染目标：旋转与裁切由 SurfaceTexture 的变换矩阵处理。 */
    private static final class Target implements AutoCloseable {
        private final int width, height;
        private final ByteBuffer pixels;
        private final Semaphore available = new Semaphore(0);
        private final HandlerThread callbacks = new HandlerThread("displayd-camera-video-frames");
        private final float[] matrix = new float[16];
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
        private SurfaceTexture texture;
        private int transform;
        Surface surface;

        Target(int width, int height) {
            this.width = width; this.height = height;
            pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
            callbacks.start();
            try { prepare(); } catch (RuntimeException failure) { close(); throw failure; }
        }

        private void prepare() {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2]; CameraStream.check(EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize");
            EGLConfig[] configs = new EGLConfig[1]; int[] count = new int[1];
            CameraStream.check(EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE}, 0, configs, 0, 1, count, 0) && count[0] > 0, "eglChooseConfig");
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            pbuffer = EGL14.eglCreatePbufferSurface(display, configs[0], new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            CameraStream.check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context), "eglMakeCurrent");
            int program = CameraStream.program("attribute vec2 p; attribute vec2 uv; uniform mat4 m; varying vec2 t;"
                            + " void main(){gl_Position=vec4(p,0.,1.);t=(m*vec4(uv,0.,1.)).xy;}",
                    "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 t;"
                            + " uniform samplerExternalOES image; void main(){gl_FragColor=vec4(texture2D(image,t).rgb,1.);}");
            transform = GLES20.glGetUniformLocation(program, "m");
            int[] names = new int[2]; GLES20.glGenTextures(2, names, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, names[0]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            int[] framebuffer = new int[1]; GLES20.glGenFramebuffers(1, framebuffer, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, names[0], 0);
            CameraStream.check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE, "framebuffer");
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, names[1]);
            for (int name : new int[]{GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER})
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name, GLES20.GL_LINEAR);
            for (int name : new int[]{GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T})
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name, GLES20.GL_CLAMP_TO_EDGE);
            // 读回的第一行是帧缓冲底边，因此底边取画面顶部，位图就是正向的。
            CameraStream.attribute(program, "p", CameraStream.buffer(-1, -1, 1, -1, -1, 1, 1, 1));
            CameraStream.attribute(program, "uv", CameraStream.buffer(0, 1, 1, 1, 0, 0, 1, 0));
            GLES20.glViewport(0, 0, width, height);
            texture = new SurfaceTexture(names[1]);
            texture.setOnFrameAvailableListener(ignored -> available.release(), new Handler(callbacks.getLooper()));
            surface = new Surface(texture);
        }

        void read(Bitmap output) throws Exception {
            if (!available.tryAcquire(2, TimeUnit.SECONDS)) throw new IOException("decoder produced no frame");
            texture.updateTexImage(); texture.getTransformMatrix(matrix);
            GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            pixels.rewind(); GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
            CameraStream.check(GLES20.glGetError() == GLES20.GL_NO_ERROR, "video draw/readback");
            pixels.rewind(); output.copyPixelsFromBuffer(pixels);
        }

        @Override public void close() {
            if (surface != null) surface.release();
            if (texture != null) texture.release();
            callbacks.quitSafely();
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer);
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                EGL14.eglTerminate(display); EGL14.eglReleaseThread();
            }
        }
    }
}
