package dev.aiauto.displayd;

/** 功能用途：约束锁屏挂机虚拟屏的开启条件，并按锁定历史判断何时在主人解锁后自动关闭该屏。 */
final class UnlockPolicy {
    private UnlockPolicy() {}

    /** 需要伴生设备关联（`display start --virtual-camera` 建立）与 API 34+。 */
    static void requireAvailable(boolean association, int api) throws Protocol.Failure {
        if (api < 34) throw new Protocol.Failure("UNSUPPORTED_API", "Displays that stay usable while locked require API 34+");
        if (!association) throw new Protocol.Failure("UNSUPPORTED_API",
                "Operator must restart the helper with aactl display start --device SERIAL --virtual-camera to create the companion association");
    }

    /** 锁屏挂机屏与虚拟摄像头互斥，避免两套虚拟设备生命周期纠缠。 */
    static void compatible(boolean allowWhenLocked, String camera) throws Protocol.Failure {
        if (allowWhenLocked && !camera.isEmpty())
            throw new Protocol.Failure("INVALID_ARGUMENT", "allowWhenLocked cannot be combined with camera");
    }

    /** 记录一次锁定观测；返回 true 表示曾在锁定后又解锁，应关闭该屏。 */
    static final class Watch {
        private boolean sawLocked;

        synchronized boolean observe(boolean locked) {
            if (locked) { sawLocked = true; return false; }
            return sawLocked;
        }
    }
}
