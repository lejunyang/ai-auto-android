package dev.aiauto.displayd;

import static org.junit.Assert.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.junit.Test;

/** 测试用途：验证声音转发的路线选择不悄悄换路、请求参数校验、包格式、峰值计算与自动停止条件。 */
public class AudioRulesTest {
    private interface ThrowingRunnable { void run() throws Exception; }
    private static void rejects(String code, ThrowingRunnable body) throws Exception {
        try { body.run(); fail("expected " + code); }
        catch (Protocol.Failure error) { assertEquals(code, error.code); }
    }
    private static Protocol.Request read(String text) throws Exception {
        return Protocol.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test public void choosesVirtualDeviceOnlyForVirtualDeviceDisplays() throws Exception {
        assertEquals(AudioRules.ROUTE_VIRTUAL_DEVICE, AudioRules.choose("", true, 34));
        assertEquals(AudioRules.ROUTE_PLAYBACK_CAPTURE, AudioRules.choose("", false, 34));
        assertEquals(AudioRules.ROUTE_PLAYBACK_CAPTURE, AudioRules.choose(AudioRules.ROUTE_PLAYBACK_CAPTURE, true, 33));
        rejects("UNSUPPORTED_API", () -> AudioRules.choose(AudioRules.ROUTE_VIRTUAL_DEVICE, false, 35));
        rejects("UNSUPPORTED_API", () -> AudioRules.choose("", false, 32));
    }

    @Test public void virtualDeviceNeedsAssociationAndApi33() throws Exception {
        AudioRules.requireVirtualDevice(true, 33);
        rejects("UNSUPPORTED_API", () -> AudioRules.requireVirtualDevice(true, 32));
        rejects("UNSUPPORTED_API", () -> AudioRules.requireVirtualDevice(false, 35));
    }

    @Test public void refusesCameraDisplaysSecondStreamsAndEmptyDisplays() throws Exception {
        AudioRules.requireTarget(false, false);
        rejects("INVALID_ARGUMENT", () -> AudioRules.requireTarget(true, false));
        rejects("INVALID_ARGUMENT", () -> AudioRules.requireTarget(false, true));
        rejects("DISPLAY_EMPTY", () -> AudioRules.requireApps(Set.of()));
        AudioRules.requireApps(Set.of(10123));
    }

    @Test public void parsesAudioRequestsStrictly() throws Exception {
        var stream = read("{\"id\":1,\"method\":\"display.audio\",\"displayId\":3}\n");
        assertEquals(3, stream.displayId()); assertEquals("", stream.audioRoute());
        assertEquals(AudioRules.ROUTE_PLAYBACK_CAPTURE,
                read("{\"id\":1,\"method\":\"display.audio\",\"displayId\":3,\"route\":\"playbackCapture\"}\n").audioRoute());
        rejects("INVALID_ARGUMENT", () -> read("{\"id\":1,\"method\":\"display.audio\",\"displayId\":3,\"route\":\"submix\"}\n"));
        rejects("INVALID_REQUEST", () -> read("{\"id\":1,\"method\":\"display.audio\",\"displayId\":3,\"seconds\":2}\n"));
        assertEquals(3, read("{\"id\":1,\"method\":\"display.audioProbe\",\"displayId\":3,\"seconds\":3}\n").seconds());
        rejects("INVALID_ARGUMENT", () -> read("{\"id\":1,\"method\":\"display.audioProbe\",\"displayId\":3,\"seconds\":4}\n"));
        rejects("INVALID_ARGUMENT", () -> read("{\"id\":1,\"method\":\"display.audioProbe\",\"displayId\":3,\"seconds\":0}\n"));
        rejects("INVALID_REQUEST", () -> read("{\"id\":1,\"method\":\"display.audioProbe\",\"displayId\":3}\n"));
    }

    @Test public void createAcceptsOnlyVirtualDeviceAudioWithoutCamera() throws Exception {
        String base = "{\"id\":1,\"method\":\"display.create\",\"width\":720,\"height\":1280,\"dpi\":240";
        assertFalse(read(base + "}\n").virtualAudio());
        assertTrue(read(base + ",\"audio\":\"virtualDevice\"}\n").virtualAudio());
        var both = read(base + ",\"audio\":\"virtualDevice\",\"whenLocked\":\"allow\"}\n");
        assertTrue(both.virtualAudio() && both.allowWhenLocked());
        rejects("INVALID_ARGUMENT", () -> read(base + ",\"audio\":\"playbackCapture\"}\n"));
        rejects("INVALID_ARGUMENT", () -> read(base + ",\"audio\":\"virtualDevice\",\"camera\":\"back\"}\n"));
    }

    @Test public void packetsAreTypedLengthPrefixedAndBounded() throws Exception {
        var out = new ByteArrayOutputStream();
        AudioRules.writePacket(out, AudioRules.PACKET_AUDIO, new byte[] {9, 8, 7}, 1, 2, 20_000);
        ByteBuffer packet = ByteBuffer.wrap(out.toByteArray());
        assertEquals(AudioRules.PACKET_AUDIO, packet.get());
        assertEquals(2, packet.getInt());
        assertEquals(20_000, packet.getLong());
        assertEquals(8, packet.get()); assertEquals(7, packet.get());
        assertFalse(packet.hasRemaining());
        try { AudioRules.writePacket(out, AudioRules.PACKET_AUDIO, new byte[20_000], 0, 20_000, 0); fail("oversized packet"); }
        catch (java.io.IOException expected) { /* 超过预算不写。 */ }
        var end = new ByteArrayOutputStream();
        AudioRules.writeEnd(end, AudioRules.END_LOCKED);
        assertEquals(AudioRules.PACKET_END, end.toByteArray()[0]);
        assertEquals("locked", new String(end.toByteArray(), 13, 6, StandardCharsets.US_ASCII));
    }

    @Test public void peakReadsSignedLittleEndianSamples() {
        assertEquals(0, AudioRules.peak(new byte[] {0, 0, 0, 0}, 4));
        assertEquals(256, AudioRules.peak(new byte[] {0, 1, 0, 0}, 4));
        assertEquals(32767, AudioRules.peak(new byte[] {0, (byte) 0x80}, 2));
        assertEquals(1, AudioRules.peak(new byte[] {(byte) 0xff, (byte) 0xff, 5}, 3));
    }

    @Test public void stopReasonsPrioritiseDisplayThenLockThenApps() {
        assertNull(AudioRules.stopReason(true, false, false));
        assertEquals(AudioRules.END_DISPLAY_GONE, AudioRules.stopReason(false, true, true));
        assertEquals(AudioRules.END_LOCKED, AudioRules.stopReason(true, true, true));
        assertEquals(AudioRules.END_APPS_CHANGED, AudioRules.stopReason(true, false, true));
    }
}
