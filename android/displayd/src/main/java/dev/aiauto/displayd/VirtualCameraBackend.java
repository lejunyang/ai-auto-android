package dev.aiauto.displayd;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import android.os.IBinder;
import android.system.Os;
import android.system.OsConstants;
import android.view.Surface;
import java.io.FileInputStream;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/** 功能用途：集中封装 VirtualDevice 与虚拟摄像头反射，独占设备、图片或视频画面和流，不接触任何应用权限。 */
final class VirtualCameraBackend implements AutoCloseable {
    private Object device, camera;
    private final Map<Integer, CameraStream> streams = new LinkedHashMap<>();
    // 图片与视频互相替换，同一时刻只有一个；generation 在画面每次变化时递增，流据此重传。
    private Bitmap image;
    private CameraVideo video;
    private long generation;
    private boolean closed;
    private String cameraId;
    private int deviceId;
    private final CameraAvailability availability = new CameraAvailability();
    private IBinder cameraService;
    private final IBinder.DeathRecipient cameraDeath = () -> availability.serviceDied();
    private final CameraRelease release = new CameraRelease(this, System::nanoTime,
            (monitor, nanos) -> java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(monitor, nanos), streams::isEmpty,
            this::stopDrainedStreams, this::releaseCamera, this::releaseDevice);

    VirtualDisplay create(Context context, int association, int width, int height, int dpi, Surface surface, int flags, long releaseDeadline) throws Protocol.Failure {
        CameraPolicy.requireAvailable(association > 0, Build.VERSION.SDK_INT);
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) serviceManager.getMethod("getService", String.class).invoke(null, "virtualdevice");
            if (binder == null) throw new IllegalStateException("virtualdevice service missing");
            Class<?> api = Class.forName("android.companion.virtual.IVirtualDeviceManager");
            Object service = Class.forName("android.companion.virtual.IVirtualDeviceManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            Class<?> managerClass = Class.forName("android.companion.virtual.VirtualDeviceManager");
            var constructor = managerClass.getDeclaredConstructor(api, Context.class); constructor.setAccessible(true);
            Object manager = constructor.newInstance(service, context);
            Class<?> params = Class.forName("android.companion.virtual.VirtualDeviceParams");
            Class<?> builderClass = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
            Object builder = builderClass.getConstructor().newInstance();
            builderClass.getMethod("setName", String.class).invoke(builder, "aactl-camera");
            builderClass.getMethod("setDevicePolicy", int.class, int.class).invoke(builder,
                    params.getField("POLICY_TYPE_CAMERA").getInt(null), params.getField("DEVICE_POLICY_CUSTOM").getInt(null));
            device = managerClass.getMethod("createVirtualDevice", int.class, params)
                    .invoke(manager, association, builderClass.getMethod("build").invoke(builder));
            deviceId = (Integer) device.getClass().getMethod("getDeviceId").invoke(device);
            Class<?> callbackClass = Class.forName("android.companion.virtual.camera.VirtualCameraCallback");
            Object callback = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{callbackClass}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "onStreamConfigured" -> configure((Integer) args[0], (Surface) args[1], (Integer) args[2], (Integer) args[3]);
                    case "onStreamClosed" -> closeStream((Integer) args[0]);
                    case "hashCode" -> { return System.identityHashCode(proxy); }
                    case "equals" -> { return proxy == args[0]; }
                    case "toString" -> { return "aactl-camera-callback"; }
                    default -> { /* capture request 不触发无上限补帧，流线程保持固定预算。 */ }
                }
                return null;
            });
            Class<?> configClass = Class.forName("android.companion.virtual.camera.VirtualCameraConfig");
            Class<?> configBuilder = Class.forName("android.companion.virtual.camera.VirtualCameraConfig$Builder");
            Object config = configBuilder.getConstructor(String.class).newInstance("aactl-camera-back");
            for (int[] size : new int[][]{{640, 480}, {1280, 720}, {1920, 1080}})
                configBuilder.getMethod("addStreamConfig", int.class, int.class, int.class, int.class)
                        .invoke(config, size[0], size[1], ImageFormat.YUV_420_888, 30);
            configBuilder.getMethod("setLensFacing", int.class).invoke(config, CameraCharacteristics.LENS_FACING_BACK);
            configBuilder.getMethod("setSensorOrientation", int.class).invoke(config, 0);
            configBuilder.getMethod("setVirtualCameraCallback", Executor.class, callbackClass).invoke(config, (Executor) Runnable::run, callback);
            camera = device.getClass().getMethod("createVirtualCamera", configClass)
                    .invoke(device, configBuilder.getMethod("build").invoke(config));
            cameraId = String.valueOf(camera.getClass().getMethod("getId").invoke(camera));
            // 监视失败仅报告unknown，不影响已创建的相机；不拉起服务、不自动重建。
            boolean monitored = false;
            try {
                cameraService = (IBinder) serviceManager.getMethod("checkService", String.class).invoke(null, "virtual_camera");
                if (cameraService != null) {
                    cameraService.linkToDeath(cameraDeath, 0);
                    monitored = true;
                    if (!cameraService.isBinderAlive()) availability.serviceDied();
                }
            } catch (Exception error) { System.err.println("camera service monitor unavailable: " + error.getClass().getSimpleName()); }
            availability.registered(monitored);
            VirtualDisplayConfig displayConfig = new VirtualDisplayConfig.Builder("aactl-displayd", width, height, dpi)
                    .setSurface(surface).setFlags(CameraPolicy.displayFlags(flags)).build();
            VirtualDisplay display = (VirtualDisplay) device.getClass()
                    .getMethod("createVirtualDisplay", VirtualDisplayConfig.class, Executor.class, VirtualDisplay.Callback.class)
                    .invoke(device, displayConfig, null, null);
            if (display == null) throw new IllegalStateException("null virtual display");
            // 系统附加策略必须检查实际结果；安全显示绝不作为兼容性退路。
            if ((display.getDisplay().getFlags() & android.view.Display.FLAG_SECURE) != 0) {
                display.release(); throw new IllegalStateException("system added SECURE display flag");
            }
            return display;
        } catch (Throwable error) {
            try { close(releaseDeadline); }
            catch (Protocol.Failure busy) { throw busy; }
            catch (Exception cleanup) { error.addSuppressed(cleanup); }
            while (error.getCause() != null) error = error.getCause();
            String reason = String.valueOf(error.getMessage()).replaceAll("[\\r\\n]", " ");
            throw new Protocol.Failure("VIRTUAL_CAMERA_UNAVAILABLE", "API " + Build.VERSION.SDK_INT + ": "
                    + error.getClass().getSimpleName() + ": " + reason.substring(0, Math.min(500, reason.length())));
        }
    }

    private synchronized void configure(int id, Surface surface, int width, int height) {
        closeStream(id);
        if (closed || !release.acceptsStreams() || !CameraPolicy.acceptsStream(width, height) || streams.size() >= 3) {
            surface.release(); System.err.println("camera stream rejected: closed or outside advertised budget"); return;
        }
        CameraStream stream = new CameraStream(surface, width, height, this::withImage, availability::renderFailed);
        streams.put(id, stream); stream.start();
        // 唤醒因没人取流而暂停的视频。
        notifyAll();
    }
    private synchronized void closeStream(int id) {
        CameraStream stream = streams.remove(id);
        if (stream != null) stream.close();
        notifyAll();
    }
    // 图片由渲染线程在锁内上传到纹理，替换后才能安全回收旧位图。
    synchronized void withImage(CameraStream.FrameConsumer consumer) {
        consumer.accept(video != null ? video.frame() : image, generation);
    }

    /** 换上新画面并交还旧资源；调用方在锁外关闭旧视频，避免与它的发布回调互相等待。 */
    private synchronized CameraVideo replace(Bitmap nextImage, CameraVideo nextVideo) throws Protocol.Failure {
        if (closed) throw nextVideo != null ? CameraPolicy.invalidVideo("camera is closed") : CameraPolicy.invalid("camera is closed");
        Bitmap previousImage = image; CameraVideo previousVideo = video;
        image = nextImage; video = nextVideo; generation++;
        if (previousImage != null) previousImage.recycle();
        return previousVideo;
    }

    /** 首帧解码成功后才替换当前画面；失败时原来的图片或视频继续使用。 */
    Map<String, Object> setVideo(String path, boolean loop) throws Protocol.Failure {
        CameraPolicy.videoPath(path);
        CameraVideo next = null;
        try {
            var fd = Os.open(path, OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
            long size;
            try {
                var stat = Os.fstat(fd); size = stat.st_size;
                if (!OsConstants.S_ISREG(stat.st_mode) || size < 1 || size > CameraPolicy.MAX_VIDEO_BYTES)
                    throw CameraPolicy.invalidVideo("video must be a regular file <= 64 MiB");
                // 播放只用已打开的描述符，立即删除名字，helper 异常退出也不会留下文件。
                Os.remove(path);
            } catch (Exception error) { Os.close(fd); throw error; }
            next = new CameraVideo(fd, size, loop, this, () -> !streams.isEmpty(), () -> generation++);
            next.start();
            CameraVideo ready = next;
            CameraVideo previous = replace(null, ready); next = null;
            if (previous != null) previous.close();
            return Protocol.fields("width", ready.width, "height", ready.height, "durationMs", ready.durationMs, "loop", loop);
        } catch (Protocol.Failure error) { throw error; }
        catch (Exception error) { throw CameraPolicy.invalidVideo("cannot read transfer file: " + error.getClass().getSimpleName()); }
        finally {
            if (next != null) next.close();
            try { Os.remove(path); } catch (Exception ignored) { /* 正常情况下已经删除。 */ }
        }
    }

    void setImage(String path) throws Protocol.Failure {
        CameraPolicy.path(path);
        Bitmap decoded = null;
        try {
            // O_NOFOLLOW 与 fstat 防止路径替换/符号链接；仅删除本次校验过的固定模式路径。
            var fd = Os.open(path, OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK, 0);
            try (FileInputStream input = new FileInputStream(fd)) {
                var stat = Os.fstat(fd);
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size < 1 || stat.st_size > CameraPolicy.MAX_IMAGE_BYTES)
                    throw CameraPolicy.invalid("image must be a regular file <= 8 MiB");
                byte[] bytes = input.readNBytes(CameraPolicy.MAX_IMAGE_BYTES + 1);
                var options = new BitmapFactory.Options(); options.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
                CameraPolicy.image(bytes.length, options.outWidth, options.outHeight, options.outMimeType);
                options.inJustDecodeBounds = false; options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
                if (decoded == null) throw CameraPolicy.invalid("image decoding failed");
            }
            CameraVideo previous = replace(decoded, null); decoded = null;
            if (previous != null) previous.close();
        } catch (Protocol.Failure error) { throw error; }
        catch (Exception error) { throw CameraPolicy.invalid("cannot read/decode transfer file: " + error.getClass().getSimpleName()); }
        finally {
            if (decoded != null) decoded.recycle();
            try { Os.remove(path); } catch (Exception ignored) { /* Go 侧对同一路径再做有界清理。 */ }
        }
    }

    synchronized Map<String, Object> describe() {
        if (cameraService != null && !cameraService.isBinderAlive()) availability.serviceDied();
        var statuses = new java.util.ArrayList<Object>();
        for (var entry : streams.entrySet()) statuses.add(entry.getValue().describe(entry.getKey()));
        Map<String, Object> result = Protocol.fields("cameraId", cameraId, "virtualDeviceId", deviceId, "streams", statuses,
                "releasePending", release.pending(), "source", video != null ? "video" : image != null ? "image" : "none");
        if (video != null) result.put("video", video.describe());
        result.putAll(availability.describe());
        return result;
    }
    @Override public void close() throws Exception { close(CameraRelease.deadline()); }

    void close(long deadline) throws Exception {
        release.close(deadline);
        CameraVideo playing;
        synchronized (this) {
            if (image != null) { image.recycle(); image = null; }
            playing = video; video = null; notifyAll();
        }
        if (playing != null) playing.close();
        if (cameraService != null) {
            try { cameraService.unlinkToDeath(cameraDeath, 0); }
            catch (java.util.NoSuchElementException ignored) { /* 服务死亡后可能已自动移除监视。 */ }
        }
    }
    private synchronized void stopDrainedStreams() {
        closed = true;
        // 空流门已封口；回调已对移除的线程发停止信号，不等待可能阻塞的原生Binder/EGL线程join。
        for (CameraStream stream : streams.values()) stream.close();
    }
    private void releaseCamera() throws Exception {
        releaseResource(camera);
        synchronized (this) { camera = null; }
    }
    private void releaseDevice() throws Exception {
        releaseResource(device);
        synchronized (this) { device = null; }
    }
    private static void releaseResource(Object resource) throws Exception {
        if (resource == null) return;
        // Binder调用不得持有流表monitor，失败时不丢所有权，留给后续close/shutdown重试。
        resource.getClass().getMethod("close").invoke(resource);
    }
}
