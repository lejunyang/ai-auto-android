package dev.aiauto.displayd;

import android.content.Context;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import android.os.IBinder;
import android.view.Surface;
import java.util.concurrent.Executor;

/**
 * 功能用途：提供建在虚拟设备上的虚拟屏，用操作员建立的伴生设备关联创建虚拟设备并在其上建屏，供两种显式开启的屏使用：
 * 锁屏挂机屏（锁状态始终解锁）与虚拟设备音频屏（默认锁状态，该屏应用的声音可交给 displayd）。
 *
 * 能否生效取决于系统是否放行 shell 设置 LOCK_STATE_ALWAYS_UNLOCKED 或创建虚拟设备；失败时如实返回原因，不退回普通屏。
 */
final class UnlockedDisplayBackend implements AutoCloseable {
    private Object device;

    VirtualDisplay create(Context context, int association, int width, int height, int dpi, Surface surface, int flags)
            throws Protocol.Failure {
        UnlockPolicy.requireAvailable(association > 0, Build.VERSION.SDK_INT);
        return create(context, association, width, height, dpi, surface, flags, true);
    }

    /** alwaysUnlocked 为 false 时只建虚拟设备、不改锁状态，供虚拟设备音频使用。 */
    VirtualDisplay create(Context context, int association, int width, int height, int dpi, Surface surface, int flags,
            boolean alwaysUnlocked) throws Protocol.Failure {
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
            builderClass.getMethod("setName", String.class).invoke(builder, alwaysUnlocked ? "aactl-unlocked" : "aactl-audio");
            if (alwaysUnlocked) builderClass.getMethod("setLockState", int.class)
                    .invoke(builder, params.getField("LOCK_STATE_ALWAYS_UNLOCKED").getInt(null));
            device = managerClass.getMethod("createVirtualDevice", int.class, params)
                    .invoke(manager, association, builderClass.getMethod("build").invoke(builder));
            VirtualDisplayConfig config = new VirtualDisplayConfig.Builder("aactl-displayd", width, height, dpi)
                    .setSurface(surface).setFlags(CameraPolicy.displayFlags(flags)).build();
            VirtualDisplay display = (VirtualDisplay) device.getClass()
                    .getMethod("createVirtualDisplay", VirtualDisplayConfig.class, Executor.class, VirtualDisplay.Callback.class)
                    .invoke(device, config, null, null);
            if (display == null) throw new IllegalStateException("null virtual display");
            if ((display.getDisplay().getFlags() & android.view.Display.FLAG_SECURE) != 0) {
                display.release(); throw new IllegalStateException("system added SECURE display flag");
            }
            return display;
        } catch (Throwable error) {
            close();
            while (error.getCause() != null) error = error.getCause();
            String reason = String.valueOf(error.getMessage()).replaceAll("[\\r\\n]", " ");
            throw new Protocol.Failure("UNSUPPORTED_API", "API " + Build.VERSION.SDK_INT + ": "
                    + (alwaysUnlocked ? "always-unlocked" : "audio") + " virtual device unavailable: "
                    + error.getClass().getSimpleName() + ": " + reason.substring(0, Math.min(500, reason.length())));
        }
    }

    /** 建屏成功后的虚拟设备对象，供虚拟设备音频创建 VirtualAudioDevice；未建或已关闭时为 null。 */
    Object device() { return device; }

    @Override public void close() {
        Object current = device;
        device = null;
        if (current == null) return;
        try { current.getClass().getMethod("close").invoke(current); }
        catch (Exception error) { System.err.println("unlocked device close failed: " + error.getClass().getSimpleName()); }
    }
}
