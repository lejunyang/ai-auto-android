package dev.aiauto.displayd;

import static org.junit.Assert.*;
import org.junit.Test;

/** 测试用途：验证跟手触摸的动作、坐标、指针编号与多指手势顺序，防止抬起或移动脱离按下单独注入。 */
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
    @Test public void limitsPointerIds() throws Exception {
        assertEquals(0, MotionPolicy.pointer(0));
        assertEquals(9, MotionPolicy.pointer(9));
        rejects(() -> MotionPolicy.pointer(-1));
        rejects(() -> MotionPolicy.pointer(10));
    }
    @Test public void followsOneGesturePerDisplay() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        rejects(() -> gestures.step(2, "move", 0, 1, 1, 1));
        rejects(() -> gestures.step(2, "up", 0, 1, 1, 1));
        var down = gestures.step(2, "down", 0, 10, 20, 100);
        assertNull(down.cancel()); assertEquals(MotionPolicy.ACTION_DOWN, down.event().action());
        assertEquals(100, down.event().downTime());
        var move = gestures.step(2, "move", 0, 11, 21, 120);
        assertEquals(MotionPolicy.ACTION_MOVE, move.event().action()); assertEquals(100, move.event().downTime());
        assertArrayEquals(new int[]{11}, move.event().xs());
        // 另一块屏的手势互不影响。
        assertEquals(130, gestures.step(3, "down", 0, 1, 1, 130).event().downTime());
        assertEquals(MotionPolicy.ACTION_UP, gestures.step(2, "up", 0, 12, 22, 140).event().action());
        rejects(() -> gestures.step(2, "move", 0, 1, 1, 150));
        assertEquals(130, gestures.step(3, "move", 0, 1, 1, 150).event().downTime());
    }
    @Test public void secondPointerJoinsAndLeavesTheGesture() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        gestures.step(2, "down", 0, 10, 10, 100);
        var second = gestures.step(2, "down", 1, 50, 60, 110);
        assertEquals(MotionPolicy.ACTION_POINTER_DOWN | (1 << MotionPolicy.POINTER_INDEX_SHIFT), second.event().action());
        assertArrayEquals(new int[]{0, 1}, second.event().ids());
        assertArrayEquals(new int[]{10, 50}, second.event().xs());
        assertEquals(100, second.event().downTime());
        var move = gestures.step(2, "move", 1, 55, 65, 120);
        assertEquals(MotionPolicy.ACTION_MOVE, move.event().action());
        assertArrayEquals(new int[]{10, 55}, move.event().xs());
        // 先抬起第一根：POINTER_UP 带序号 0，剩下的手指继续，最后一根抬起才是 UP。
        var first = gestures.step(2, "up", 0, 12, 12, 130);
        assertEquals(MotionPolicy.ACTION_POINTER_UP, first.event().action());
        assertArrayEquals(new int[]{0, 1}, first.event().ids());
        rejects(() -> gestures.step(2, "move", 0, 1, 1, 135));
        var last = gestures.step(2, "up", 1, 56, 66, 140);
        assertEquals(MotionPolicy.ACTION_UP, last.event().action());
        assertArrayEquals(new int[]{1}, last.event().ids());
        rejects(() -> gestures.step(2, "move", 1, 1, 1, 150));
    }
    @Test public void newDownOfAPressedPointerCancelsTheGesture() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        gestures.step(2, "down", 0, 1, 1, 100);
        gestures.step(2, "down", 1, 2, 2, 110);
        var again = gestures.step(2, "down", 0, 3, 3, 200);
        assertEquals(MotionPolicy.ACTION_CANCEL, again.cancel().action());
        assertArrayEquals(new int[]{0, 1}, again.cancel().ids());
        assertEquals(MotionPolicy.ACTION_DOWN, again.event().action()); assertEquals(200, again.event().downTime());
        assertArrayEquals(new int[]{0}, again.event().ids());
    }
    @Test public void cancelWithoutGestureIsNoOp() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        assertFalse(gestures.step(2, "cancel", 0, 0, 0, 1).inject());
        gestures.step(2, "down", 0, 1, 1, 5);
        gestures.step(2, "down", 1, 2, 2, 6);
        var cancel = gestures.step(2, "cancel", 0, 0, 0, 7);
        assertTrue(cancel.inject()); assertEquals(MotionPolicy.ACTION_CANCEL, cancel.event().action());
        assertEquals(2, cancel.event().ids().length);
        assertFalse(gestures.step(2, "cancel", 0, 0, 0, 8).inject());
        gestures.step(2, "down", 0, 1, 1, 9); gestures.forget(2);
        rejects(() -> gestures.step(2, "up", 0, 1, 1, 10));
    }
    @Test public void limitsPointerCount() throws Exception {
        var gestures = new MotionPolicy.Gestures();
        for (int i = 0; i < MotionPolicy.MAX_POINTERS; i++) gestures.step(2, "down", i, i, i, 100 + i);
        // 已满时任何已按下的编号再次按下都会先取消；这里换一块屏核对上限本身。
        var other = new MotionPolicy.Gestures();
        for (int i = 0; i < MotionPolicy.MAX_POINTERS; i++) other.step(3, "down", i, i, i, i);
        assertEquals(MotionPolicy.MAX_POINTERS, other.step(3, "move", 0, 1, 1, 50).event().ids().length);
    }
}
