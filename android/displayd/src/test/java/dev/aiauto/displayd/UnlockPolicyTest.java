package dev.aiauto.displayd;

import static org.junit.Assert.*;
import org.junit.Test;

/** 测试用途：验证锁屏挂机屏的开启前提、与摄像头互斥，以及只在锁定后再解锁时才自动关闭。 */
public class UnlockPolicyTest {
    private static void rejects(String code, ThrowingRunnable body) {
        try { body.run(); fail("expected " + code); }
        catch (Protocol.Failure error) { assertEquals(code, error.code); }
    }
    private interface ThrowingRunnable { void run() throws Protocol.Failure; }

    @Test public void requiresAssociationAndApi34() throws Exception {
        UnlockPolicy.requireAvailable(true, 34);
        rejects("UNSUPPORTED_API", () -> UnlockPolicy.requireAvailable(true, 33));
        rejects("UNSUPPORTED_API", () -> UnlockPolicy.requireAvailable(false, 35));
    }
    @Test public void excludesCamera() throws Exception {
        UnlockPolicy.compatible(true, "");
        UnlockPolicy.compatible(false, "back");
        rejects("INVALID_ARGUMENT", () -> UnlockPolicy.compatible(true, "back"));
    }
    @Test public void closesOnlyAfterLockThenUnlock() {
        var watch = new UnlockPolicy.Watch();
        assertFalse(watch.observe(false));
        assertFalse(watch.observe(false));
        assertFalse(watch.observe(true));
        assertFalse(watch.observe(true));
        assertTrue(watch.observe(false));
    }
}
