package dev.aiauto.displayd;

import static org.junit.Assert.*;
import org.junit.Test;

/** 测试用途：验证推流码率上下限与编码尺寸取偶，防止调用方请求无界码率或编码器不接受的奇数尺寸。 */
public class VideoPolicyTest {
    @Test public void boundsBitRate() throws Exception {
        assertEquals(500_000, VideoPolicy.bitRate(500_000));
        assertEquals(20_000_000, VideoPolicy.bitRate(20_000_000));
        for (int bad : new int[]{0, 499_999, 20_000_001}) {
            try { VideoPolicy.bitRate(bad); fail("accepted " + bad); }
            catch (Protocol.Failure error) { assertEquals("INVALID_ARGUMENT", error.code); }
        }
    }
    @Test public void roundsDownToEven() {
        assertEquals(720, VideoPolicy.even(720));
        assertEquals(720, VideoPolicy.even(721));
        assertEquals(128, VideoPolicy.even(129));
    }
}
