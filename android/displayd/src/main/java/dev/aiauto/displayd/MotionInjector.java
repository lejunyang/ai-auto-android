package dev.aiauto.displayd;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/** 功能用途：通过 shell 身份的输入管理器把单指或多指触摸事件直接注入指定虚拟屏，不再为每个事件启动 input 进程。 */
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

    void inject(int displayId, MotionPolicy.Event plan) throws Exception {
        initialize();
        int count = plan.ids().length;
        int masked = plan.action() & MotionEvent.ACTION_MASK;
        int lifted = masked == MotionEvent.ACTION_POINTER_UP
                ? (plan.action() & MotionEvent.ACTION_POINTER_INDEX_MASK) >> MotionEvent.ACTION_POINTER_INDEX_SHIFT : -1;
        var properties = new MotionEvent.PointerProperties[count];
        var coords = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = plan.ids()[i];
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = plan.xs()[i];
            coords[i].y = plan.ys()[i];
            // 抬起与取消时不再有压力；POINTER_UP 只有被抬起的那根手指压力为 0。
            boolean pressed = masked != MotionEvent.ACTION_UP && masked != MotionEvent.ACTION_CANCEL && i != lifted;
            coords[i].pressure = pressed ? 1f : 0f;
            coords[i].size = 1f;
        }
        MotionEvent event = MotionEvent.obtain(plan.downTime(), SystemClock.uptimeMillis(), plan.action(), count,
                properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            setDisplayId.invoke(event, displayId);
            if (!(Boolean) inject.invoke(manager, event, INJECT_ASYNC))
                throw new Protocol.Failure("FRAMEWORK_ERROR", "input injection was rejected");
        } finally { event.recycle(); }
    }
}
