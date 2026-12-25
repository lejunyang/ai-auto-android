package dev.aiauto.displayd;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * 功能用途：约束虚拟屏声音转发的路线选择、请求参数、包格式与自动停止条件；纯逻辑，便于 JVM 单测。
 *
 * 两条路线都只采集该虚拟屏上应用的声音：virtualDevice 用虚拟设备音频（屏须以 audio:"virtualDevice" 建在虚拟设备上），
 * playbackCapture 按该屏应用的 uid 建播放采集。不提供整机混音路线，也不采集主屏、通话或麦克风。
 */
final class AudioRules {
    private AudioRules() {}

    static final String ROUTE_VIRTUAL_DEVICE = "virtualDevice";
    static final String ROUTE_PLAYBACK_CAPTURE = "playbackCapture";
    static final int SAMPLE_RATE = 48_000;
    static final int CHANNELS = 2;
    static final int BIT_RATE = 96_000;
    /** 单个编码包上限；Opus 20ms 包远小于它，超出说明编码器异常，直接断流。 */
    static final int MAX_PACKET_BYTES = 16_384;
    static final int MAX_PROBE_SECONDS = 3;
    /** 包类型：编码器配置（OpusHead）、音频包、结束（负载为原因）。 */
    static final byte PACKET_CONFIG = 1, PACKET_AUDIO = 2, PACKET_END = 3;
    /** 结束原因：客户端关闭、屏被关闭、凭据锁定、该屏的应用变化（playbackCapture 需要按新 uid 重建）、采集出错。 */
    static final String END_CLOSED = "closed", END_DISPLAY_GONE = "displayGone", END_LOCKED = "locked",
            END_APPS_CHANGED = "appsChanged", END_CAPTURE_FAILED = "captureFailed";

    /** 虚拟设备音频需要伴生设备关联（`display start --virtual-camera`）与 API 33+。 */
    static void requireVirtualDevice(boolean association, int api) throws Protocol.Failure {
        if (api < 33) throw new Protocol.Failure("UNSUPPORTED_API", "Virtual device audio requires API 33+");
        if (!association) throw new Protocol.Failure("UNSUPPORTED_API",
                "Operator must restart the helper with aactl display start --device SERIAL --virtual-camera to create the companion association");
    }

    /** 建屏参数：audio 只接受 "virtualDevice"，不能与摄像头同用。 */
    static boolean createOption(Object value, String camera) throws Protocol.Failure {
        if (value == null) return false;
        if (!ROUTE_VIRTUAL_DEVICE.equals(value)) throw new Protocol.Failure("INVALID_ARGUMENT", "audio must be virtualDevice");
        if (!camera.isEmpty()) throw new Protocol.Failure("INVALID_ARGUMENT", "audio cannot be combined with camera");
        return true;
    }

    /** 请求里的路线：缺省为空串，由 choose 决定；只接受两个已知值。 */
    static String route(Object value) throws Protocol.Failure {
        if (value == null) return "";
        if (ROUTE_VIRTUAL_DEVICE.equals(value) || ROUTE_PLAYBACK_CAPTURE.equals(value)) return (String) value;
        throw new Protocol.Failure("INVALID_ARGUMENT", "route must be virtualDevice or playbackCapture");
    }

    static int probeSeconds(int seconds) throws Protocol.Failure {
        if (seconds < 1 || seconds > MAX_PROBE_SECONDS)
            throw new Protocol.Failure("INVALID_ARGUMENT", "seconds must be between 1 and " + MAX_PROBE_SECONDS);
        return seconds;
    }

    /**
     * 选路线：缺省时建在虚拟设备上的屏用 virtualDevice，其余用 playbackCapture。
     * 显式指定的路线不可用时直接报错，不悄悄换成另一条。
     */
    static String choose(String requested, boolean virtualDeviceDisplay, int api) throws Protocol.Failure {
        String route = requested.isEmpty() ? (virtualDeviceDisplay ? ROUTE_VIRTUAL_DEVICE : ROUTE_PLAYBACK_CAPTURE) : requested;
        if (route.equals(ROUTE_VIRTUAL_DEVICE) && !virtualDeviceDisplay)
            throw new Protocol.Failure("UNSUPPORTED_API",
                    "This display is not on a virtual device; create it with aactl display create --virtual-audio");
        if (route.equals(ROUTE_PLAYBACK_CAPTURE) && api < 33)
            throw new Protocol.Failure("UNSUPPORTED_API", "Per-app playback capture requires API 33+");
        return route;
    }

    /** 摄像头屏不支持；每屏同时只允许一路声音。 */
    static void requireTarget(boolean camera, boolean alreadyStreaming) throws Protocol.Failure {
        if (camera) throw new Protocol.Failure("INVALID_ARGUMENT", "Audio is not available on camera displays");
        if (alreadyStreaming) throw new Protocol.Failure("INVALID_ARGUMENT", "display is already streaming audio");
    }

    /** playbackCapture 需要该屏上至少一个应用；没有就没有可采集的 uid。 */
    static void requireApps(Set<Integer> uids) throws Protocol.Failure {
        if (uids.isEmpty()) throw new Protocol.Failure("DISPLAY_EMPTY", "No app is running on the display; launch one first");
    }

    /** 写一个包：[u8 类型][u32 长度][u64 微秒时间戳][负载]，大端。 */
    static void writePacket(OutputStream out, byte type, byte[] payload, int offset, int length, long ptsUs) throws IOException {
        if (length < 0 || length > MAX_PACKET_BYTES) throw new IOException("audio packet exceeds budget");
        ByteBuffer header = ByteBuffer.allocate(13);
        header.put(type).putInt(length).putLong(ptsUs);
        out.write(header.array());
        out.write(payload, offset, length);
    }

    static void writeEnd(OutputStream out, String reason) throws IOException {
        byte[] text = reason.getBytes(StandardCharsets.US_ASCII);
        writePacket(out, PACKET_END, text, 0, text.length, 0);
        out.flush();
    }

    /** 16 位小端 PCM 的峰值（0..32767），探针只报这个数，不保存声音。 */
    static int peak(byte[] pcm, int length) {
        int peak = 0;
        for (int i = 0; i + 1 < length; i += 2) {
            int sample = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            peak = Math.max(peak, sample == Short.MIN_VALUE ? Short.MAX_VALUE : Math.abs(sample));
        }
        return peak;
    }

    /** 采集期间的停止判断：屏不在、锁定（锁屏挂机屏除外）、应用集合变化（仅 playbackCapture）。 */
    static String stopReason(boolean displayPresent, boolean locked, boolean appsChanged) {
        if (!displayPresent) return END_DISPLAY_GONE;
        if (locked) return END_LOCKED;
        if (appsChanged) return END_APPS_CHANGED;
        return null;
    }
}
