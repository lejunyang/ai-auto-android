package dev.aiauto.displayd;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/** 功能用途：通过 shell 身份的输入管理器把单指触摸事件直接注入指定虚拟屏，不再为每个事件启动 input 进程。 */
final class MotionInjector {
    // InputManager.INJECT_INPUT_EVENT_MODE_ASYNC：不等待应用消费，跟手延迟只取决于传输。
    private static final int INJECT_ASYNC = 0;
    private Object manager;
    private Method inject;
    private Method setDisplayId;

    // 只反射固定的输入管理器入口；API 34 起实现移到 InputManagerGlobal，旧版本仍在 InputManager。
    @android.annotation.SuppressLint({"BlockedPrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi"})
    private synchronized void initialize() throws Exception {
        if (inject != null) return;
        Class<?> type;
        Object target;
        try {
            type = Class.forName("android.hardware.input.InputManagerGlobal");
            target = type.getMethod("getInstance").invoke(null);
        } catch (ClassNotFoundException older) {
            type = android.hardware.input.InputManager.class;
            target = type.getMethod("getInstance").invoke(null);
        }
        Method method = type.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
        manager = target;
        inject = method;
    }

    void inject(int displayId, String action, long downTime, int x, int y) throws Exception {
        initialize();
        int code = switch (action) {
            case "down" -> MotionEvent.ACTION_DOWN;
            case "move" -> MotionEvent.ACTION_MOVE;
            case "up" -> MotionEvent.ACTION_UP;
            default -> MotionEvent.ACTION_CANCEL;
        };
        var properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_FINGER;
        var coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = code == MotionEvent.ACTION_DOWN || code == MotionEvent.ACTION_MOVE ? 1f : 0f;
        coords.size = 1f;
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), code, 1,
                new MotionEvent.PointerProperties[] {properties}, new MotionEvent.PointerCoords[] {coords},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            setDisplayId.invoke(event, displayId);
            if (!(Boolean) inject.invoke(manager, event, INJECT_ASYNC))
                throw new Protocol.Failure("FRAMEWORK_ERROR", "input injection was rejected");
        } finally { event.recycle(); }
    }
}
