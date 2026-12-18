package dev.aiauto.displayd;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 功能用途：校验跟手触摸请求并按虚拟屏记录手势起点，保证移动与抬起只跟随已按下的单指手势。 */
final class MotionPolicy {
    private static final Set<String> ACTIONS = Set.of("down", "move", "up", "cancel");

    private MotionPolicy() {}

    static String action(String action) throws Protocol.Failure {
        if (!ACTIONS.contains(action))
            throw new Protocol.Failure("INVALID_ARGUMENT", "action must be down, move, up or cancel");
        return action;
    }

    static void bounds(int x, int y, int width, int height) throws Protocol.Failure {
        if (x < 0 || y < 0 || x >= width || y >= height)
            throw new Protocol.Failure("INVALID_ARGUMENT", "x/y must be inside the display");
    }

    /** 一次注入计划：先取消的旧手势起点（可空）、本次事件的手势起点，以及是否需要真正注入。 */
    record Step(Long cancelDownTime, long downTime, boolean inject) {}

    /** 每块虚拟屏最多一根手指；新的按下会先取消未结束的旧手势，取消没有手势时什么也不做。 */
    static final class Gestures {
        private final Map<Integer, Long> active = new HashMap<>();

        synchronized Step step(int displayId, String action, long now) throws Protocol.Failure {
            switch (action) {
                case "down" -> {
                    Long previous = active.put(displayId, now);
                    return new Step(previous, now, true);
                }
                case "move", "up" -> {
                    Long down = active.get(displayId);
                    if (down == null) throw new Protocol.Failure("INVALID_ARGUMENT", "no active touch on this display");
                    if (action.equals("up")) active.remove(displayId);
                    return new Step(null, down, true);
                }
                case "cancel" -> {
                    Long down = active.remove(displayId);
                    return down == null ? new Step(null, 0, false) : new Step(null, down, true);
                }
                default -> throw new Protocol.Failure("INVALID_ARGUMENT", "action must be down, move, up or cancel");
            }
        }

        synchronized void forget(int displayId) { active.remove(displayId); }

        synchronized void clear() { active.clear(); }
    }
}
