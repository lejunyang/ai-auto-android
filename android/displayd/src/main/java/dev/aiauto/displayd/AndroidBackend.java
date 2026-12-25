package dev.aiauto.displayd;

import android.app.KeyguardManager;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 功能用途：封装固定的 Android 框架调用，管理虚拟屏所有权、锁定边界和取帧生命周期。 */
final class AndroidBackend implements AutoCloseable {
    /** 推流回复在写完 JSON 头后接管连接，直到客户端断开或推流结束。 */
    interface Streamer { void run(java.io.InputStream in, java.io.OutputStream out); }
    record Reply(Map<String, Object> result, byte[] png, Streamer stream) {
        Reply(Map<String, Object> result, byte[] png) { this(result, png, null); }
    }
    private final Map<Integer, Screen> screens = new LinkedHashMap<>();
    // 创建失败的意外活动流也必须保留引用，防止GC/Binder死亡隐式注销；通过shutdown重试。
    private final List<Screen> pendingCreations = new ArrayList<>();
    private final HandlerThread frames = new HandlerThread("displayd-frames");
    private Context context;
    private DisplayManager displays;
    private Object power;
    private Method userActivity;
    private Method interactive;
    private String keepAwakeError;
    private long lastActivityUptimeMs;
    private volatile boolean closed;
    // 跟手注入不进全局锁，避免排在 PNG 编码之后；尺寸表与手势表各自线程安全。
    private final Map<Integer, int[]> motionSizes = new java.util.concurrent.ConcurrentHashMap<>();
    // 显式开启锁屏挂机的屏；跟手注入不进全局锁，所以用并发集合。
    private final java.util.Set<Integer> unlockedIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final MotionPolicy.Gestures gestures = new MotionPolicy.Gestures();
    private final MotionInjector injector = new MotionInjector();
    private final int cameraAssociation;
    private final int cameraUser;
    private Context cameraContext;

    AndroidBackend(int cameraAssociation, int cameraUser) { this.cameraAssociation = cameraAssociation; this.cameraUser = cameraUser; frames.start(); }

    // 本 APK 不安装，运行于 shell app_process；包归属修复只用于此受限路径，失败返回不可用，不改隐藏 API 策略。
    @android.annotation.SuppressLint({"BlockedPrivateApi", "SoonBlockedPrivateApi"})
    private Context cameraContext() throws Exception {
        if (cameraContext != null) return cameraContext;
        initialize();
        // 只有摄像头路径需要真实 shell 包上下文；普通 DisplayManager 初始化保持原契约。
        Context base = context.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
        Class<?> impl = Class.forName("android.app.ContextImpl");
        var op = impl.getDeclaredField("mOpPackageName"); op.setAccessible(true); op.set(base, "com.android.shell");
        var attribution = impl.getDeclaredField("mAttributionSource"); attribution.setAccessible(true);
        attribution.set(base, new AttributionSource.Builder(2000).setPackageName("com.android.shell").build());
        cameraContext = new ShellContext(base);
        android.app.Application application = new android.app.Application();
        Method attach = ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
        attach.setAccessible(true); attach.invoke(application, cameraContext);
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("currentActivityThread").invoke(null);
        var initial = at.getDeclaredField("mInitialApplication"); initial.setAccessible(true); initial.set(thread, application);
        return cameraContext;
    }

    // 只允许固定的内部反射，不接受调用方提供类名、方法名或参数；包名校验需与 shell uid 对齐。
    private void initialize() throws Exception {
        if (displays != null) return;
        // ActivityThread 内部 Handler 绑定当前 Looper；必须在已准备好的主线程构造，不能在 socket worker 构造。
        if (Looper.myLooper() != Looper.getMainLooper()) {
            var task = new java.util.concurrent.FutureTask<Void>(() -> { initialize(); return null; });
            new Handler(Looper.getMainLooper()).post(task);
            try { task.get(3, java.util.concurrent.TimeUnit.SECONDS); }
            finally { task.cancel(false); }
            return;
        }
        Class<?> threadClass = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = threadClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object thread = ctor.newInstance();
        var current = threadClass.getDeclaredField("sCurrentActivityThread");
        current.setAccessible(true); current.set(null, thread);
        Context base = (Context) threadClass.getDeclaredMethod("getSystemContext").invoke(thread);
        context = new ShellContext(base);
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        IBinder binder = (IBinder) serviceManager.getMethod("getService", String.class).invoke(null, "power");
        Class<?> powerInterface = Class.forName("android.os.IPowerManager");
        power = Class.forName("android.os.IPowerManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        userActivity = powerInterface.getMethod("userActivity", int.class, long.class, int.class, int.class);
        if (Build.VERSION.SDK_INT >= 34)
            interactive = powerInterface.getMethod("isDisplayInteractive", int.class);
        var manager = DisplayManager.class.getDeclaredConstructor(Context.class);
        manager.setAccessible(true);
        displays = manager.newInstance(context);
    }

    private boolean credentialLocked() throws Protocol.Failure {
        try {
            initialize();
            int user = (Integer) Class.forName("android.app.ActivityManager")
                    .getMethod("getCurrentUser").invoke(null);
            KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
            boolean secure = (Boolean) KeyguardManager.class.getMethod("isDeviceSecure", int.class)
                    .invoke(keyguard, user);
            boolean locked = (Boolean) KeyguardManager.class.getMethod("isDeviceLocked", int.class)
                    .invoke(keyguard, user);
            return Policy.credentialLocked(secure, locked);
        } catch (Exception error) {
            throw new Protocol.Failure("LOCK_STATE_UNAVAILABLE", "cannot determine foreground user credential lock");
        }
    }

    Reply execute(Protocol.Request request) throws Exception {
        // 在排队进入全局锁前开始计时，多个关闭请求不得各自再追加完整六秒等待。
        long releaseDeadline = CameraRelease.deadline();
        if (request.method().equals("input.motion")) return motion(request);
        synchronized (this) {
        if (closed) throw new Protocol.Failure("SHUTTING_DOWN", "helper is stopping");
        Map<String, Object> result;
        switch (request.method()) {
            case "hello" -> result = Protocol.fields("protocolVersion", 2, "apiLevel", Build.VERSION.SDK_INT,
                    "supported", Build.VERSION.SDK_INT >= 33, "virtualCameraUser", cameraUser,
                    "capabilities", Protocol.fields("virtualDisplay", Build.VERSION.SDK_INT >= 33,
                            "binaryPng", true, "credentialLockGuard", true,
                            "groupAwakeQuery", Build.VERSION.SDK_INT >= 34,
                            "focusIsolation", Build.VERSION.SDK_INT >= 34,
                            "virtualCamera", cameraAssociation > 0,
                            "cameraVideo", cameraAssociation > 0 && Build.VERSION.SDK_INT >= 35, "motionInjection", true, "multiTouch", true, "h264Stream", true,
                            "unlockedDisplay", cameraAssociation > 0 && Build.VERSION.SDK_INT >= 34,
                            // 声音转发：方法存在即 audioStream；两条路线各自的前提单独声明，是否真的可用以探针为准。
                            "audioStream", true, "virtualAudio", cameraAssociation > 0 && Build.VERSION.SDK_INT >= 33,
                            "playbackCapture", Build.VERSION.SDK_INT >= 33),
                    "limits", Protocol.fields("maxMessageBytes", Policy.MAX_MESSAGE_BYTES,
                            "maxFrameBytes", Policy.MAX_FRAME_BYTES, "maxDisplays", Policy.MAX_DISPLAYS, "maxPointers", MotionPolicy.MAX_POINTERS,
                            "minDimension", 128, "maxDimension", 2048, "minDpi", 72, "maxDpi", 640));
            case "display.create" -> {
                int flags = Policy.flags(Build.VERSION.SDK_INT, request.focus());
                Policy.dimensions(request.width(), request.height(), request.dpi());
                Policy.capacity(screens.size() + pendingCreations.size());
                initialize();
                Screen screen = new Screen(request.width(), request.height(), request.dpi(), request.focus());
                try {
                    if (request.virtualAudio()) AudioRules.requireVirtualDevice(cameraAssociation > 0, Build.VERSION.SDK_INT);
                    if (request.allowWhenLocked()) {
                        screen.unlocked = new UnlockedDisplayBackend();
                        screen.display = screen.unlocked.create(cameraContext(), cameraAssociation, screen.width,
                                screen.height, screen.dpi, screen.reader.getSurface(), flags);
                        screen.whenLockedAllow = true;
                        screen.virtualAudio = request.virtualAudio();
                    } else if (request.virtualAudio()) {
                        // 只为声音建在虚拟设备上，锁状态保持默认（锁屏即停）。
                        screen.unlocked = new UnlockedDisplayBackend();
                        screen.display = screen.unlocked.create(cameraContext(), cameraAssociation, screen.width,
                                screen.height, screen.dpi, screen.reader.getSurface(), flags, false);
                        screen.virtualAudio = true;
                    } else if (request.camera().isEmpty()) {
                        screen.display = displays.createVirtualDisplay("aactl-displayd", screen.width, screen.height,
                                screen.dpi, screen.reader.getSurface(), flags);
                    } else {
                        CameraPolicy.requireAvailable(cameraAssociation > 0, Build.VERSION.SDK_INT);
                        Policy.captureAllowed(credentialLocked());
                        screen.camera = new VirtualCameraBackend();
                        try {
                            screen.display = screen.camera.create(cameraContext(), cameraAssociation, screen.width, screen.height,
                                    screen.dpi, screen.reader.getSurface(), flags, releaseDeadline);
                        } catch (Protocol.Failure error) { throw error; }
                        catch (Exception error) {
                            while (error.getCause() instanceof Exception) error = (Exception) error.getCause();
                            String reason = String.valueOf(error.getMessage()).replaceAll("[\\r\\n]", " ");
                            throw new Protocol.Failure("VIRTUAL_CAMERA_UNAVAILABLE", "API " + Build.VERSION.SDK_INT
                                    + ": shell context initialization failed: " + error.getClass().getSimpleName()
                                    + ": " + reason.substring(0, Math.min(500, reason.length())));
                        }
                    }
                    if (screen.display == null) throw new IllegalStateException("null virtual display");
                    int id = screen.display.getDisplay().getDisplayId();
                    if (screen.camera != null) screen.actualFlags = screen.display.getDisplay().getFlags();
                    screens.put(id, screen);
                    motionSizes.put(id, new int[] {screen.width, screen.height});
                    if (screen.whenLockedAllow) {
                        screen.watch = new UnlockPolicy.Watch();
                        unlockedIds.add(id);
                        notifyUnlocked(id, true);
                    }
                    keepAwake();
                    result = screen.describe(id, false);
                } catch (Exception error) {
                    try { screen.close(releaseDeadline); }
                    catch (Exception cleanup) {
                        if (screen.camera != null && !screens.containsValue(screen)) pendingCreations.add(screen);
                        cleanup.addSuppressed(error); throw cleanup;
                    }
                    screens.values().remove(screen);
                    throw error;
                }
            }
            case "display.list" -> result = Protocol.fields("displays", describe(false));
            case "camera.setImage" -> {
                CameraPolicy.path(request.path());
                try {
                    cameraScreen(request.displayId()).setImage(request.path());
                    result = Protocol.fields("displayId", request.displayId(), "imageSet", true);
                } finally { removeTransfer(request.path()); }
            }
            case "camera.setVideo" -> {
                CameraPolicy.videoPath(request.path());
                try {
                    result = Protocol.fields("displayId", request.displayId(), "videoSet", true);
                    result.putAll(cameraScreen(request.displayId()).setVideo(request.path(), request.loop()));
                } finally { removeTransfer(request.path()); }
            }
            case "display.close" -> {
                Screen screen = owned(request.displayId());
                // BUSY时保留原编号和容量；显示已移除，只有相机资源仍待回调排空。
                if (screen.camera == null) screens.remove(request.displayId());
                motionSizes.remove(request.displayId()); gestures.forget(request.displayId());
                screen.close(releaseDeadline); screens.remove(request.displayId());
                if (unlockedIds.remove(request.displayId())) notifyUnlocked(request.displayId(), false);
                result = Protocol.fields("displayId", request.displayId(), "closed", true);
            }
            case "display.capture" -> {
                Screen screen = owned(request.displayId());
                if (screen.releasePending) throw CameraRelease.busy();
                captureAllowed(request.displayId());
                byte[] png = screen.capture();
                // 编码期间设备可能锁定或显示组休眠，再检查一次；错误响应从不携带帧体。
                captureAllowed(request.displayId());
                return new Reply(Protocol.fields("displayId", request.displayId(), "width", screen.width,
                        "height", screen.height, "format", "png", "bytes", png.length), png);
            }
            case "display.stream" -> {
                Screen screen = owned(request.displayId());
                if (screen.camera != null)
                    throw new Protocol.Failure("INVALID_ARGUMENT", "H.264 streaming is not available on camera displays");
                if (screen.tee != null) throw new Protocol.Failure("INVALID_ARGUMENT", "display is already streaming");
                captureAllowed(request.displayId());
                int id = request.displayId();
                VideoTee tee;
                try {
                    tee = VideoTee.start(screen.display, screen.reader.getSurface(),
                            VideoPolicy.even(screen.width), VideoPolicy.even(screen.height), request.bitRate());
                } catch (Exception error) {
                    error.printStackTrace(System.err);
                    throw new Protocol.Failure("ENCODER_UNAVAILABLE", "H.264 encoder or GL pipeline could not start");
                }
                screen.tee = tee;
                return new Reply(Protocol.fields("displayId", id, "width", tee.width, "height", tee.height,
                        "codec", "h264", "format", "annexb"), null, (in, out) -> {
                    try {
                        tee.run(in, out, () -> {
                            try { captureAllowed(id); return true; }
                            catch (Exception locked) { return false; }
                        });
                    } finally {
                        synchronized (AndroidBackend.this) { if (screen.tee == tee) screen.tee = null; }
                    }
                });
            }
            case "display.audio" -> {
                return audio(request);
            }
            case "display.audioProbe" -> result = audioProbe(request);
            case "status" -> result = Protocol.fields("credentialLocked", credentialLocked(),
                    "displays", describe(true), "keepAwakeIntervalMs", 2000,
                    "pendingCameraReleases", pendingCreations.size(),
                    "lastActivityUptimeMs", lastActivityUptimeMs, "keepAwakeError", keepAwakeError);
            case "shutdown" -> { close(releaseDeadline); result = Protocol.fields("stopped", true); }
            default -> throw new Protocol.Failure("UNKNOWN_METHOD", "method is not supported");
        }
        return new Reply(result, null);
        }
    }

    /**
     * 声音转发：在调用方持有全局锁时打开采集源，回复流头后在连接上持续写 Opus 包。
     * 手机上发常驻通知，结束时替换为已停止。
     */
    private Reply audio(Protocol.Request request) throws Exception {
        int id = request.displayId();
        Screen screen = owned(id);
        if (screen.releasePending) throw CameraRelease.busy();
        AudioRules.requireTarget(screen.camera != null, screen.audioStreaming);
        captureAllowed(id);
        String route = AudioRules.choose(request.audioRoute(), screen.virtualAudio, Build.VERSION.SDK_INT);
        Set<Integer> uids = route.equals(AudioRules.ROUTE_PLAYBACK_CAPTURE) ? uidsOn(id) : Set.of();
        AudioStream.Source source = openAudio(id, route, screen, uids);
        screen.audioStreaming = true;
        notifyAudio(id, true);
        return new Reply(Protocol.fields("displayId", id, "codec", "opus", "sampleRate", AudioRules.SAMPLE_RATE,
                "channels", AudioRules.CHANNELS, "route", route, "packet", "aad-audio-packet/1"), null, (in, out) -> {
            try {
                AudioStream.run(source, in, out, () -> audioStopReason(id, screen, route, uids, source));
            } finally {
                synchronized (AndroidBackend.this) { screen.audioStreaming = false; }
                notifyAudio(id, false);
            }
        });
    }

    /** 探针：两条路线各试 seconds 秒，只报是否可用、字节数与峰值，不保存也不转发声音。 */
    private Map<String, Object> audioProbe(Protocol.Request request) throws Exception {
        int id = request.displayId();
        Screen screen = owned(id);
        if (screen.releasePending) throw CameraRelease.busy();
        AudioRules.requireTarget(screen.camera != null, screen.audioStreaming);
        captureAllowed(id);
        List<Object> routes = new ArrayList<>();
        notifyAudio(id, true);
        try {
            for (String route : List.of(AudioRules.ROUTE_VIRTUAL_DEVICE, AudioRules.ROUTE_PLAYBACK_CAPTURE)) {
                try {
                    AudioRules.choose(route, screen.virtualAudio, Build.VERSION.SDK_INT);
                    Set<Integer> uids = uidsOn(id);
                    try (AudioStream.Source source = openAudio(id, route, screen, uids)) {
                        int[] level = AudioStream.probe(source, request.seconds());
                        routes.add(Protocol.fields("route", route, "available", true, "bytes", level[0], "peak", level[1],
                                "apps", uids.size()));
                    }
                } catch (Protocol.Failure error) {
                    routes.add(Protocol.fields("route", route, "available", false, "code", error.code, "message", error.getMessage()));
                } catch (Exception error) {
                    routes.add(Protocol.fields("route", route, "available", false, "code", "AUDIO_UNAVAILABLE",
                            "message", error.getClass().getSimpleName()));
                }
            }
        } finally { notifyAudio(id, false); }
        return Protocol.fields("displayId", id, "seconds", request.seconds(), "routes", routes);
    }

    private AudioStream.Source openAudio(int id, String route, Screen screen, Set<Integer> uids) throws Exception {
        if (route.equals(AudioRules.ROUTE_VIRTUAL_DEVICE)) {
            Object device = screen.unlocked == null ? null : screen.unlocked.device();
            if (device == null) throw new Protocol.Failure("UNSUPPORTED_API", "virtual device is not available for this display");
            AudioStream.Source source = AudioStream.virtualDevice(device, screen.display);
            // 采集前已在屏上的应用由这里改道；之后的变化由每秒一次的停止检查跟进。
            try { source.apps(AudioStream.uidsOnDisplay(cameraContext(), id)); }
            catch (Exception error) {
                source.close();
                throw new Protocol.Failure("AUDIO_UNAVAILABLE", "cannot route apps on the display: " + error.getClass().getSimpleName());
            }
            return source;
        }
        return AudioStream.playbackCapture(cameraContext(), uids);
    }

    private Set<Integer> uidsOn(int id) throws Exception {
        Set<Integer> uids;
        try { uids = AudioStream.uidsOnDisplay(cameraContext(), id); }
        catch (Exception error) { throw new Protocol.Failure("AUDIO_UNAVAILABLE", "cannot list apps on the display: " + error.getClass().getSimpleName()); }
        AudioRules.requireApps(uids);
        return uids;
    }

    // 旁路线程每秒调用；查询失败一律按锁定处理，宁可断流也不在不确定时继续发声音。
    private String audioStopReason(int id, Screen screen, String route, Set<Integer> uids, AudioStream.Source source) {
        boolean present;
        synchronized (this) { present = !closed && screens.get(id) == screen && !screen.releasePending; }
        boolean locked;
        try { locked = !unlockedIds.contains(id) && credentialLocked(); }
        catch (Exception error) { locked = true; }
        boolean changed = false;
        if (present && !locked) {
            try {
                Set<Integer> current = AudioStream.uidsOnDisplay(cameraContext(), id);
                // 播放采集按固定 uid 建立，变化时要重建；虚拟设备音频原地改道，离开该屏的应用立即撤出。
                if (route.equals(AudioRules.ROUTE_PLAYBACK_CAPTURE)) changed = !current.equals(uids);
                else source.apps(current);
            } catch (Exception error) { changed = true; }
        }
        return AudioRules.stopReason(present, locked, changed);
    }

    private static void notifyAudio(int id, boolean active) {
        String text = active
                ? "The connected computer is receiving the sound of virtual display " + id + "."
                : "The connected computer stopped receiving the sound of virtual display " + id + ".";
        try {
            new ProcessBuilder("cmd", "notification", "post", "-S", "bigtext", "-t", "aactl virtual display audio",
                    "aactl-audio-" + id, text).redirectErrorStream(true).start();
        } catch (Exception error) { System.err.println("audio notification failed: " + error.getClass().getSimpleName()); }
    }

    // 只接受本进程拥有的虚拟屏；按下前检查凭据锁，锁定时不向任何屏注入新手势。
    private Reply motion(Protocol.Request request) throws Exception {
        if (closed) throw new Protocol.Failure("SHUTTING_DOWN", "helper is stopping");
        int[] size = motionSizes.get(request.displayId());
        if (size == null) throw new Protocol.Failure("DISPLAY_NOT_FOUND", "display is not owned by this helper");
        MotionPolicy.bounds(request.x(), request.y(), size[0], size[1]);
        if (request.action().equals("down") && !unlockedIds.contains(request.displayId()) && credentialLocked())
            throw new Protocol.Failure("DEVICE_LOCKED", "device is credential locked");
        MotionPolicy.Step step = gestures.step(request.displayId(), request.action(), request.pointerId(),
                request.x(), request.y(), SystemClock.uptimeMillis());
        if (step.cancel() != null) injector.inject(request.displayId(), step.cancel());
        if (step.inject()) injector.inject(request.displayId(), step.event());
        return new Reply(Protocol.fields("displayId", request.displayId(), "action", request.action(),
                "pointerId", request.pointerId(), "injected", step.inject(),
                "pointers", step.inject() ? step.event().ids().length : 0), null);
    }

    private Screen owned(int id) throws Protocol.Failure {
        Screen screen = screens.get(id);
        if (screen == null) throw new Protocol.Failure("DISPLAY_NOT_FOUND", "display is not owned by this helper");
        return screen;
    }

    private void captureAllowed(int id) throws Exception {
        // 先查凭据锁，锁定时不触碰任何电源操作；查询失败也不得发送帧。显式开启锁屏挂机的屏不受锁定限制。
        boolean locked = !unlockedIds.contains(id) && credentialLocked();
        Policy.captureAllowed(locked);
        Display current = displays.getDisplay(id);
        if (current == null || !current.isValid())
            throw new Protocol.Failure("DISPLAY_NOT_FOUND", "display was removed by system");
        Boolean awake = interactive == null ? null : (Boolean) interactive.invoke(power, id);
        Policy.captureAllowed(locked, awake, current.getState());
    }

    /** 锁屏挂机屏在主人锁定后又解锁时自动关闭；由保活定时器每 2 秒调用。 */
    private void closeUnlockedAfterUnlock() {
        if (unlockedIds.isEmpty()) return;
        boolean locked;
        try { locked = credentialLocked(); }
        catch (Exception error) { return; }
        for (int id : new ArrayList<>(unlockedIds)) {
            Screen screen = screens.get(id);
            if (screen == null || screen.watch == null || !screen.watch.observe(locked)) continue;
            unlockedIds.remove(id);
            motionSizes.remove(id); gestures.forget(id);
            try { screen.close(CameraRelease.deadline()); }
            catch (Exception error) { System.err.println("unlocked display close failed: " + error.getClass().getSimpleName()); }
            screens.remove(id);
            notifyUnlocked(id, false);
        }
    }

    // shell 身份可用 cmd notification 发通知；同一 tag 再发一次即替换为“已关闭”，cmd 没有撤销子命令。
    private static void notifyUnlocked(int id, boolean active) {
        String text = active
                ? "Virtual display " + id + " stays usable from the connected computer while this phone is locked. It closes when you next unlock."
                : "Virtual display " + id + " that stayed usable while locked is now closed.";
        try {
            new ProcessBuilder("cmd", "notification", "post", "-S", "bigtext", "-t", "aactl virtual display",
                    "aactl-unlocked-" + id, text).redirectErrorStream(true).start();
        } catch (Exception error) { System.err.println("unlocked display notification failed: " + error.getClass().getSimpleName()); }
    }

    private List<Object> describe(boolean status) throws Exception {
        List<Object> list = new ArrayList<>();
        for (var entry : screens.entrySet()) list.add(entry.getValue().describe(entry.getKey(), status));
        return list;
    }

    /** 换图与换视频共用的前提：能力、锁定状态、归属，以及该屏确实带摄像头且没有在释放。 */
    private VirtualCameraBackend cameraScreen(int id) throws Protocol.Failure {
        CameraPolicy.requireAvailable(cameraAssociation > 0, Build.VERSION.SDK_INT);
        Policy.captureAllowed(credentialLocked());
        Screen screen = owned(id);
        if (screen.releasePending) throw CameraRelease.busy();
        if (screen.camera == null) throw new Protocol.Failure("VIRTUAL_CAMERA_NOT_ENABLED", "Display has no camera; create a new display with --camera back");
        return screen.camera;
    }

    private static void removeTransfer(String path) {
        try { android.system.Os.remove(path); }
        catch (Exception ignored) { /* 即使所有权或锁定检查失败也清理本次文件。 */ }
    }

    synchronized void keepAwake() {
        if (closed || screens.isEmpty()) return;
        closeUnlockedAfterUnlock();
        if (screens.isEmpty()) return;
        try {
            if (!Policy.shouldKeepAwake(credentialLocked(), screens.size())) return;
            for (int id : screens.keySet()) {
                if (screens.get(id).releasePending) continue;
                if (credentialLocked()) return;
                userActivity.invoke(power, id, SystemClock.uptimeMillis(), 0, 0);
                lastActivityUptimeMs = SystemClock.uptimeMillis();
            }
            keepAwakeError = null;
        } catch (Exception error) {
            keepAwakeError = error instanceof Protocol.Failure ? ((Protocol.Failure) error).code : "FRAMEWORK_ERROR";
        }
    }

    @Override public void close() throws Exception { close(CameraRelease.deadline()); }

    private synchronized void close(long deadline) throws Exception {
        if (closed) return;
        motionSizes.clear(); gestures.clear();
        for (int id : new ArrayList<>(unlockedIds)) notifyUnlocked(id, false);
        unlockedIds.clear();
        List<CameraRelease.CloseAction> releases = new ArrayList<>();
        for (var entry : new ArrayList<>(screens.entrySet())) {
            releases.add(until -> {
                Screen screen = entry.getValue();
                if (screen.camera == null) {
                    // 普通屏保留原shutdown的逐屏尽力释放行为；摄像头失败则严格保留所有权。
                    try { screen.close(until); }
                    catch (RuntimeException error) { System.err.println("displayd release failed: " + error); }
                } else screen.close(until);
                screens.remove(entry.getKey());
            });
        }
        for (Screen screen : new ArrayList<>(pendingCreations)) {
            releases.add(until -> { screen.close(until); pendingCreations.remove(screen); });
        }
        CameraRelease.closeAll(releases, deadline, () -> { closed = true; frames.quitSafely(); });
    }

    private final class Screen implements AutoCloseable {
        final int width, height, dpi;
        final String focus;
        final ImageReader reader;
        VirtualDisplay display;
        VirtualCameraBackend camera;
        // 非空表示该屏建在始终解锁的虚拟设备上，锁屏时仍可交互；watch 记录锁定历史以便解锁后自动关闭。
        UnlockedDisplayBackend unlocked;
        UnlockPolicy.Watch watch;
        // whenLockedAllow：锁屏挂机屏；virtualAudio：屏建在虚拟设备上，可用虚拟设备音频；audioStreaming：正在转发声音。
        boolean whenLockedAllow, virtualAudio;
        volatile boolean audioStreaming;
        // 非空表示正在推流：画面经 GL 分流，ImageReader 仍收到同样的帧。
        VideoTee tee;
        private Image latest;
        private boolean released;
        private boolean displayReleased, releasePending;
        private int actualFlags;
        Screen(int width, int height, int dpi, String focus) {
            this.width = width; this.height = height; this.dpi = dpi;
            this.focus = focus;
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(source -> {
                synchronized (this) {
                    if (released) return;
                    Image image = source.acquireLatestImage();
                    if (image == null) return;
                    if (latest != null) latest.close();
                    latest = image;
                }
            }, new Handler(frames.getLooper()));
        }
        Map<String, Object> describe(int id, boolean status) throws Exception {
            Display current = display.getDisplay();
            Map<String, Object> description = Protocol.fields("displayId", id, "width", width,
                    "height", height, "dpi", dpi, "focus", focus,
                    "focusIsolated", Policy.focusIsolated(Build.VERSION.SDK_INT, focus),
                    "whenLocked", whenLockedAllow ? "allow" : "pause");
            if (virtualAudio) description.put("audio", AudioRules.ROUTE_VIRTUAL_DEVICE);
            if (camera != null) {
                description.put("camera", "back");
                Map<String, Object> cameraInfo = camera.describe();
                cameraInfo.put("releasePending", releasePending);
                description.put("cameraInfo", cameraInfo);
                description.put("displayFlags", actualFlags);
                // 读取系统附加的实际标志，不把 VirtualDevice 的结果套用普通屏推断。
                description.put("focusIsolated", (actualFlags & FrameworkDisplayFlags.DisplayResult.STEAL_TOP_FOCUS_DISABLED) != 0
                        && (actualFlags & FrameworkDisplayFlags.DisplayResult.OWN_FOCUS) != 0);
            }
            if (status) {
                if (releasePending) {
                    // 显示已销毁，不再反射失效DisplayInfo或用旧显示编号发电源查询。
                    description.put("state", Display.STATE_UNKNOWN);
                    description.put("displayGroupId", -1);
                    description.put("groupAwake", null);
                    return description;
                }
                Class<?> infoClass = Class.forName("android.view.DisplayInfo");
                Object info = infoClass.getConstructor().newInstance();
                boolean valid = (Boolean) Display.class.getMethod("getDisplayInfo", infoClass).invoke(current, info);
                if (!valid) throw new Protocol.Failure("DISPLAY_NOT_FOUND", "display was removed by system");
                int groupId = info.getClass().getField("displayGroupId").getInt(info);
                description.put("state", current.getState());
                description.put("displayGroupId", groupId);
                if (camera != null) {
                    // 只读系统真实移除策略，不能把创建请求中的销毁标志当作已生效证据。
                    try { description.put("removeMode", infoClass.getField("removeMode").getInt(info)); }
                    catch (ReflectiveOperationException error) { description.put("removeMode", null); }
                }
                // API 33 没有按显示组查询的 binder API；未知值必须如实返回 null，不能借用主屏状态。
                description.put("groupAwake", interactive == null ? null : interactive.invoke(power, id));
            }
            return description;
        }
        synchronized byte[] capture() throws Protocol.Failure {
            if (latest == null) throw new Protocol.Failure("FRAME_NOT_READY", "no frame available yet");
            Bitmap padded = null, cropped = null;
            try {
                Image.Plane plane = latest.getPlanes()[0];
                if (plane.getPixelStride() != 4) throw new IllegalStateException("unexpected pixel stride");
                int stride = plane.getRowStride() / 4;
                padded = Bitmap.createBitmap(stride, height, Bitmap.Config.ARGB_8888);
                // 最后一行可能没有 padding，逐行拷贝可避免读越界或依赖厂商填充行为。
                ByteBuffer source = plane.getBuffer().duplicate();
                ByteBuffer pixels = ByteBuffer.allocate(stride * height * 4);
                for (int row = 0; row < height; row++) {
                    source.position(row * plane.getRowStride());
                    source.limit(row * plane.getRowStride() + width * 4);
                    pixels.position(row * plane.getRowStride()); pixels.put(source);
                    source.limit(plane.getBuffer().limit());
                }
                pixels.rewind(); padded.copyPixelsFromBuffer(pixels);
                cropped = Bitmap.createBitmap(padded, 0, 0, width, height);
                FrameOutput output = new FrameOutput();
                if (!cropped.compress(Bitmap.CompressFormat.PNG, 100, output))
                    throw new Protocol.Failure("CAPTURE_FAILED", "PNG encoding failed");
                Policy.frameSize(output.size());
                return output.toByteArray();
            } catch (FrameOutput.TooLarge error) {
                throw new Protocol.Failure("FRAME_TOO_LARGE", "PNG exceeds frame budget");
            } finally {
                if (cropped != null && cropped != padded) cropped.recycle();
                if (padded != null) padded.recycle();
            }
        }
        @Override public void close() throws Exception { close(CameraRelease.deadline()); }
        void close(long deadline) throws Exception {
            if (released) return;
            if (tee != null) { tee.stop(); tee = null; }
            if (camera == null) {
                // 普通DisplayManager屏继续使用既有立即释放路径，不引入相机排空状态。
                synchronized (this) {
                    released = true;
                    try { if (display != null) display.release(); }
                    finally {
                        try { if (unlocked != null) { unlocked.close(); unlocked = null; } }
                        finally {
                            try { if (latest != null) { latest.close(); latest = null; } }
                            finally { reader.close(); }
                        }
                    }
                }
                return;
            }
            releasePending = true;
            if (!displayReleased && display != null) { display.release(); displayReleased = true; }
            // display释放销毁Activity时仍继续出帧；只有HAL确认全部流关闭后才注销camera/device。
            if (camera != null) camera.close(deadline);
            synchronized (this) {
                released = true;
                try { if (latest != null) { latest.close(); latest = null; } }
                finally { reader.close(); }
            }
        }
    }

    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
        }
        @Override public int getDeviceId() { return 0; }
        @Override public Context getApplicationContext() { return this; }
    }
}
