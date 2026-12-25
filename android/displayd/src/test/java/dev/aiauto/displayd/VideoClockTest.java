package dev.aiauto.displayd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 测试用途：验证摄像头视频按时间戳播放、抽掉过密的帧、落后时追赶但不停住，以及暂停与循环衔接。 */
public class VideoClockTest {
    private static final long MS = 1_000_000L;
    private final VideoClock clock = new VideoClock();

    private long show(long nowMs, long ptsMs) {
        long delay = clock.delay(nowMs * MS, ptsMs * 1000);
        if (delay >= 0) clock.shown(nowMs * MS + delay, ptsMs * 1000);
        return delay < 0 ? -1 : delay / MS;
    }

    @Test public void followsTimestampsFromAnyStart() {
        assertEquals(0, show(1000, 500));
        assertEquals(40, show(1000, 540));
        assertEquals(30, show(1050, 580));
    }
    @Test public void dropsFramesDenserThanTheCameraCanShow() {
        int shown = 0;
        for (int i = 0; i < 60; i++) if (show(i * 1000L / 60, i * 1000L / 60) >= 0) shown++;
        assertTrue("shown=" + shown, shown >= 28 && shown <= 31);
    }
    @Test public void catchesUpWithoutFreezing() {
        show(0, 0);
        assertEquals(-1, show(400, 100));
        assertEquals("a slow decoder still shows a frame", 0, show(600, 140));
        assertEquals("the backlog is not carried over", 40, show(600, 180));
    }
    @Test public void resumesWhereItPaused() {
        show(0, 0); show(0, 40);
        clock.rebase();
        assertEquals(0, show(60_000, 80));
        assertEquals(40, show(60_000, 120));
    }
    @Test public void keepsTheIntervalAcrossTheLoopPoint() {
        show(0, 0); show(0, 960);
        clock.rebase();
        assertEquals(29, show(961, 0));
        assertEquals(40, show(990, 40));
    }
}
