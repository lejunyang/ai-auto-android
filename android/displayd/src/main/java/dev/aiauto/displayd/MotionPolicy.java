package dev.aiauto.displayd;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 功能用途：校验跟手触摸请求并按虚拟屏记录多指手势，把按下、移动、抬起转换成带全部手指坐标的触摸事件计划。 */
final class MotionPolicy {
    private static final Set<String> ACTIONS = Set.of("down", "move", "up", "cancel");
    /** 与 MotionEvent 常量一致；这里不依赖 Android 类，纯 JVM 单测也能核对。 */
    static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3,
            ACTION_POINTER_DOWN = 5, ACTION_POINTER_UP = 6, POINTER_INDEX_SHIFT = 8;
    static final int MAX_POINTERS = 10;

    private MotionPolicy() {}

    static String action(String action) throws Protocol.Failure {
        if (!ACTIONS.contains(action))
            throw new Protocol.Failure("INVALID_ARGUMENT", "action must be down, move, up or cancel");
        return action;
    }

    static int pointer(int pointerId) throws Protocol.Failure {
        if (pointerId < 0 || pointerId >= MAX_POINTERS)
            throw new Protocol.Failure("INVALID_ARGUMENT", "pointerId must be between 0 and " + (MAX_POINTERS - 1));
        return pointerId;
    }

    static void bounds(int x, int y, int width, int height) throws Protocol.Failure {
        if (x < 0 || y < 0 || x >= width || y >= height)
            throw new Protocol.Failure("INVALID_ARGUMENT", "x/y must be inside the display");
    }

    /** 一个要注入的事件：带指针序号的动作码、手势起点，以及按指针顺序排列的全部手指 id 与坐标。 */
    record Event(int action, long downTime, int[] ids, int[] xs, int[] ys) {}

    /** 一次注入计划：先注入 cancel（可空，取消旧手势），再注入 event（可空，表示什么也不做）。 */
    record Step(Event cancel, Event event) {
        boolean inject() { return event != null; }
    }

    private static final class Gesture {
        final long downTime;
        final List<int[]> pointers = new ArrayList<>(); // {id, x, y}，按按下顺序
        Gesture(long downTime) { this.downTime = downTime; }

        int index(int id) {
            for (int i = 0; i < pointers.size(); i++) if (pointers.get(i)[0] == id) return i;
            return -1;
        }

        Event event(int action) {
            int n = pointers.size();
            int[] ids = new int[n], xs = new int[n], ys = new int[n];
            for (int i = 0; i < n; i++) { ids[i] = pointers.get(i)[0]; xs[i] = pointers.get(i)[1]; ys[i] = pointers.get(i)[2]; }
            return new Event(action, downTime, ids, xs, ys);
        }
    }

    /**
     * 每块虚拟屏一个手势，最多 MAX_POINTERS 根手指。第一根按下为 DOWN，之后按下为 POINTER_DOWN；
     * 抬起非最后一根为 POINTER_UP，最后一根为 UP。已按下的手指再次按下会先取消整个旧手势；没有手势时取消什么也不做。
     */
    static final class Gestures {
        private final Map<Integer, Gesture> active = new HashMap<>();

        synchronized Step step(int displayId, String action, int pointerId, int x, int y, long now) throws Protocol.Failure {
            Gesture gesture = active.get(displayId);
            switch (action) {
                case "down" -> {
                    Event cancel = null;
                    if (gesture != null && gesture.index(pointerId) >= 0) {
                        cancel = gesture.event(ACTION_CANCEL);
                        gesture = null;
                    }
                    if (gesture == null) {
                        gesture = new Gesture(now);
                        gesture.pointers.add(new int[]{pointerId, x, y});
                        active.put(displayId, gesture);
                        return new Step(cancel, gesture.event(ACTION_DOWN));
                    }
                    if (gesture.pointers.size() >= MAX_POINTERS)
                        throw new Protocol.Failure("INVALID_ARGUMENT", "too many pointers on this display");
                    gesture.pointers.add(new int[]{pointerId, x, y});
                    int index = gesture.pointers.size() - 1;
                    return new Step(null, gesture.event(ACTION_POINTER_DOWN | (index << POINTER_INDEX_SHIFT)));
                }
                case "move", "up" -> {
                    int index = gesture == null ? -1 : gesture.index(pointerId);
                    if (index < 0) throw new Protocol.Failure("INVALID_ARGUMENT", "no active touch for this pointer on this display");
                    int[] pointer = gesture.pointers.get(index);
                    pointer[1] = x; pointer[2] = y;
                    if (action.equals("move")) return new Step(null, gesture.event(ACTION_MOVE));
                    if (gesture.pointers.size() == 1) {
                        active.remove(displayId);
                        return new Step(null, gesture.event(ACTION_UP));
                    }
                    Event up = gesture.event(ACTION_POINTER_UP | (index << POINTER_INDEX_SHIFT));
                    gesture.pointers.remove(index);
                    return new Step(null, up);
                }
                case "cancel" -> {
                    if (gesture == null) return new Step(null, null);
                    active.remove(displayId);
                    return new Step(null, gesture.event(ACTION_CANCEL));
                }
                default -> throw new Protocol.Failure("INVALID_ARGUMENT", "action must be down, move, up or cancel");
            }
        }

        synchronized void forget(int displayId) { active.remove(displayId); }

        synchronized void clear() { active.clear(); }
    }
}
