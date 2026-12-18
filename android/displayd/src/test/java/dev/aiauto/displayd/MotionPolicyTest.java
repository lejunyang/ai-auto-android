package dev.aiauto.displayd;

import static org.junit.Assert.*;
import org.junit.Test;

/** 测试用途：验证跟手触摸的动作、坐标与单指手势顺序，防止抬起或移动脱离按下单独注入。 */
public class MotionPolicyTest {
    private static void rejects(ThrowingRunnable body) {
        try { body.run(); fail("expected INVALID_ARGUMENT"); }
        catch (Protocol.Failure error) { assertEquals("INVALID_ARGUMENT", error.code); }
    }
    private interface ThrowingRunnable { void run() throws Protocol.Failure; }

    @Test public void acceptsOnlyFourActions() throws Exception {
        for (String action : new String[]{"down", "move", "up", "cancel"}) assertEquals(action, MotionPolicy.action(action));
        for (String action : new String[]{"", "DOWN", "press", "hover"}) rejects(() -> MotionPolicy.action(action));
    }
    @Test public void keepsPointsInsideDisplay() throws Exception {
        MotionPolicy.bounds(0, 0, 720, 1280);
        MotionPolicy.bounds(719, 1279, 720, 1280);
        rejects(() -> MotionPolicy.bounds(720, 10, 720, 1280));
        rejects(() -> MotionPolicy.bounds(10, 1280, 720, 1280));
    }
    @Test public void followsOneGesturePerDisplay() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        rejects(() -> gestures.step(2, "move", 1));
        rejects(() -> gestures.step(2, "up", 1));
        var down = gestures.step(2, "down", 100);
        assertNull(down.cancelDownTime()); assertEquals(100, down.downTime()); assertTrue(down.inject());
        assertEquals(100, gestures.step(2, "move", 120).downTime());
        // 另一块屏的手势互不影响。
        assertEquals(130, gestures.step(3, "down", 130).downTime());
        assertEquals(100, gestures.step(2, "up", 140).downTime());
        rejects(() -> gestures.step(2, "move", 150));
        assertEquals(130, gestures.step(3, "move", 150).downTime());
    }
    @Test public void newDownCancelsUnfinishedGesture() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        gestures.step(2, "down", 100);
        var again = gestures.step(2, "down", 200);
        assertEquals(Long.valueOf(100), again.cancelDownTime()); assertEquals(200, again.downTime());
    }
    @Test public void cancelWithoutGestureIsNoOp() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        assertFalse(gestures.step(2, "cancel", 1).inject());
        gestures.step(2, "down", 5);
        var cancel = gestures.step(2, "cancel", 6);
        assertTrue(cancel.inject()); assertEquals(5, cancel.downTime());
        assertFalse(gestures.step(2, "cancel", 7).inject());
        gestures.step(2, "down", 8); gestures.forget(2);
        rejects(() -> gestures.step(2, "up", 9));
    }
}
