package dev.aiauto.displayd;

import android.graphics.SurfaceTexture;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 功能用途：推流期间用 GL 把虚拟屏画面同时绘制到取帧 ImageReader 与 H.264 编码器，截图与推流互不打断。 */
final class VideoTee {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final String VERTEX = "attribute vec4 aPos;attribute vec4 aTex;uniform mat4 uTex;varying vec2 vTex;"
            + "void main(){gl_Position=aPos;vTex=(uTex*aTex).xy;}";
    private static final String FRAGMENT = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;varying vec2 vTex;uniform samplerExternalOES sTex;"
            + "void main(){gl_FragColor=texture2D(sTex,vTex);}";
    private static final float[] QUAD = {-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1};

    final int width, height;
    private final VirtualDisplay display;
    private final Surface reader;
    private final MediaCodec codec;
    private final Surface codecInput;
    private final HandlerThread thread = new HandlerThread("displayd-video");
    private final Handler handler;
    private final float[] matrix = new float[16];
    private final FloatBuffer quad = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().put(QUAD);
    private EGLDisplay egl = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface idle = EGL14.EGL_NO_SURFACE, toEncoder = EGL14.EGL_NO_SURFACE, toReader = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface input;
    private int program, positionLoc, coordLoc, matrixLoc;
    private volatile boolean stopped;
    private boolean released;

    private VideoTee(VirtualDisplay display, Surface reader, int width, int height, MediaCodec codec, Surface codecInput) {
        this.display = display; this.reader = reader; this.width = width; this.height = height;
        this.codec = codec; this.codecInput = codecInput;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /** 创建编码器与 GL 管线后把虚拟屏改接到 GL 输入；任何一步失败都把虚拟屏接回 ImageReader。 */
    static VideoTee start(VirtualDisplay display, Surface reader, int width, int height, int bitRate) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        // 画面静止时编码器每 100ms 重复上一帧，连接断开能及时被写失败发现。
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        Surface codecInput;
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codecInput = codec.createInputSurface();
            codec.start();
        } catch (Exception error) { codec.release(); throw error; }
        VideoTee tee = new VideoTee(display, reader, width, height, codec, codecInput);
        try {
            tee.onThread(() -> { tee.setUp(); return null; });
            display.setSurface(tee.input);
            // 改接后旧生产者异步断开，短暂重试直到 ImageReader 可作为 GL 目标。
            tee.onThread(() -> { tee.attachReader(); return null; });
        } catch (Exception error) {
            tee.stop();
            throw error;
        }
        return tee;
    }

    private <T> T onThread(Callable<T> body) throws Exception {
        FutureTask<T> task = new FutureTask<>(body);
        handler.post(task);
        try { return task.get(3, TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException error) {
            throw error.getCause() instanceof Exception ? (Exception) error.getCause() : error;
        } finally { task.cancel(false); }
    }

    private void setUp() {
        egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (!EGL14.eglInitialize(egl, version, 0, version, 1)) throw new IllegalStateException("eglInitialize");
        int[] attributes = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(egl, attributes, 0, configs, 0, 1, count, 0) || count[0] < 1)
            throw new IllegalStateException("eglChooseConfig");
        config = configs[0];
        context = EGL14.eglCreateContext(egl, config, EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (context == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("eglCreateContext");
        idle = EGL14.eglCreatePbufferSurface(egl, config, new int[] {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        current(idle);
        program = program();
        positionLoc = GLES20.glGetAttribLocation(program, "aPos");
        coordLoc = GLES20.glGetAttribLocation(program, "aTex");
        matrixLoc = GLES20.glGetUniformLocation(program, "uTex");
        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        texture = new SurfaceTexture(textures[0]);
        texture.setDefaultBufferSize(width, height);
        texture.setOnFrameAvailableListener(source -> draw(), handler);
        input = new Surface(texture);
        toEncoder = window(codecInput);
    }

    private void attachReader() throws InterruptedException {
        for (int attempt = 0; attempt < 20; attempt++) {
            EGLSurface surface = EGL14.eglCreateWindowSurface(egl, config, reader, new int[] {EGL14.EGL_NONE}, 0);
            if (surface != EGL14.EGL_NO_SURFACE) { toReader = surface; return; }
            Thread.sleep(50);
        }
        throw new IllegalStateException("ImageReader surface stayed connected to the display");
    }

    private EGLSurface window(Surface surface) {
        EGLSurface result = EGL14.eglCreateWindowSurface(egl, config, surface, new int[] {EGL14.EGL_NONE}, 0);
        if (result == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("eglCreateWindowSurface");
        return result;
    }

    private void current(EGLSurface surface) {
        if (!EGL14.eglMakeCurrent(egl, surface, surface, context)) throw new IllegalStateException("eglMakeCurrent");
    }

    private static int shader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("shader compile failed");
        return shader;
    }

    private static int program() {
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("program link failed");
        return program;
    }

    // 每个新画面画两遍：先送编码器并打上画面时间，再送 ImageReader 供 display.capture 使用。
    private void draw() {
        if (released) return;
        try {
            current(idle);
            texture.updateTexImage();
            texture.getTransformMatrix(matrix);
            render(toEncoder);
            EGLExt.eglPresentationTimeANDROID(egl, toEncoder, texture.getTimestamp());
            EGL14.eglSwapBuffers(egl, toEncoder);
            if (toReader != EGL14.EGL_NO_SURFACE) {
                render(toReader);
                EGL14.eglSwapBuffers(egl, toReader);
            }
        } catch (RuntimeException error) {
            System.err.println("displayd video frame dropped: " + error.getMessage());
        }
    }

    private void render(EGLSurface target) {
        current(target);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(program);
        quad.position(0);
        GLES20.glVertexAttribPointer(positionLoc, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(positionLoc);
        quad.position(2);
        GLES20.glVertexAttribPointer(coordLoc, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(coordLoc);
        GLES20.glUniformMatrix4fv(matrixLoc, 1, false, matrix, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    /**
     * 在调用线程上把编码器输出原样写给客户端，直到客户端断开、写失败、allowed 返回 false 或 stop。
     * 客户端写入 {@link VideoPolicy#KEY_REQUEST} 时请求尽快出关键帧。
     */
    void run(InputStream in, OutputStream out, BooleanSupplier allowed) {
        Thread control = new Thread(() -> {
            try {
                int b;
                while (!stopped && (b = in.read()) != -1) {
                    if (b == VideoPolicy.KEY_REQUEST) {
                        Bundle request = new Bundle();
                        request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        try { codec.setParameters(request); } catch (IllegalStateException ignored) { /* 编码器已停止。 */ }
                    }
                }
            } catch (IOException ignored) { /* 连接关闭。 */ }
            stopped = true;
        }, "displayd-video-control");
        control.setDaemon(true);
        control.start();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long nextCheck = 0;
        byte[] chunk = new byte[0];
        try {
            while (!stopped) {
                long now = android.os.SystemClock.uptimeMillis();
                if (now >= nextCheck) {
                    // 推流期间每秒复查锁屏与显示组唤醒，锁定后立刻断流，不再送出画面。
                    if (!allowed.getAsBoolean()) break;
                    nextCheck = now + 1000;
                }
                int index = codec.dequeueOutputBuffer(info, 100_000);
                if (index < 0) continue;
                try {
                    if (info.size > 0) {
                        ByteBuffer buffer = codec.getOutputBuffer(index);
                        if (chunk.length < info.size) chunk = new byte[info.size];
                        buffer.position(info.offset);
                        buffer.get(chunk, 0, info.size);
                        out.write(chunk, 0, info.size);
                        out.flush();
                    }
                } finally { codec.releaseOutputBuffer(index, false); }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } catch (IOException | IllegalStateException closed) {
            // 客户端断开或编码器被 stop 释放，统一走下面的收尾。
        } finally { stop(); }
    }

    /** 幂等：先断开 GL 对 ImageReader 的占用，再把虚拟屏接回 ImageReader，最后释放编码器与 GL。 */
    synchronized void stop() {
        stopped = true;
        if (released) return;
        try {
            onThread(() -> {
                released = true;
                if (toReader != EGL14.EGL_NO_SURFACE) { EGL14.eglDestroySurface(egl, toReader); toReader = EGL14.EGL_NO_SURFACE; }
                return null;
            });
        } catch (Exception error) {
            System.err.println("displayd video stop: " + error.getMessage());
        }
        try { display.setSurface(reader); }
        catch (RuntimeException error) { System.err.println("displayd could not reattach reader: " + error.getMessage()); }
        try { codec.stop(); } catch (RuntimeException ignored) { /* 编码器已出错。 */ }
        codec.release();
        try {
            onThread(() -> {
                if (egl != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (toEncoder != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl, toEncoder);
                    if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl, idle);
                    // 默认 EGLDisplay 进程内共享，两块屏可能同时推流，所以只销毁自己的上下文，不 terminate。
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(egl, context);
                }
                if (input != null) input.release();
                if (texture != null) texture.release();
                return null;
            });
        } catch (Exception error) {
            System.err.println("displayd video cleanup: " + error.getMessage());
        }
        codecInput.release();
        thread.quitSafely();
    }
}
