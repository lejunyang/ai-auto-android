package dev.aiauto.displayd;

import static dev.aiauto.displayd.FrameworkDisplayFlags.VirtualDisplayRequest.*;

/** 功能用途：约束摄像头启用、图片与视频文件预算、等比居中规则，纯逻辑不依赖设备框架。 */
final class CameraPolicy {
    static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    static final long MAX_VIDEO_BYTES = 64L * 1024 * 1024;
    static final long MAX_VIDEO_US = 10 * 60 * 1_000_000L;
    // 保留普通屏的请求组策略；销毁内容是独立安全约束，绝不能按Display结果位误删。
    static int displayFlags(int requestFlags) {
        return (requestFlags | DESTROY_CONTENT_ON_REMOVAL) & ~SECURE;
    }
    static final String PATH_PATTERN = "/data/local/tmp/aactl-camera-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\.img";
    static void requireAvailable(boolean enabled, int api) throws Protocol.Failure {
        if (!enabled) throw new Protocol.Failure("VIRTUAL_CAMERA_NOT_ENABLED",
                "Operator must stop and restart helper with aactl display start --device SERIAL --virtual-camera");
        if (api < 35) throw new Protocol.Failure("VIRTUAL_CAMERA_UNAVAILABLE", "Virtual camera requires API 35+");
    }
    static final String VIDEO_PATH_PATTERN = PATH_PATTERN.substring(0, PATH_PATTERN.length() - "img".length()) + "mp4";
    static void videoPath(String path) throws Protocol.Failure {
        if (path == null || !path.matches(VIDEO_PATH_PATTERN)) throw invalidVideo("video path must match the tool UUID transfer path");
    }
    /** 尺寸上限按长短边判断，竖拍视频与横拍视频同等对待；时长未知视为不合格。 */
    static void video(String mime, int width, int height, long durationUs) throws Protocol.Failure {
        if (!"video/avc".equals(mime) && !"video/hevc".equals(mime)) throw invalidVideo("expected H.264 or H.265 video, got " + mime);
        if (width < 16 || height < 16 || Math.max(width, height) > 1920 || Math.min(width, height) > 1088)
            throw invalidVideo("video must be within 1920x1080, got " + width + "x" + height);
        if (durationUs <= 0 || durationUs > MAX_VIDEO_US) throw invalidVideo("video must last at most 10 minutes");
    }
    static boolean loops(String playback) throws Protocol.Failure {
        if ("loop".equals(playback)) return true;
        if ("once".equals(playback)) return false;
        throw new Protocol.Failure("INVALID_ARGUMENT", "playback must be loop or once");
    }
    static Protocol.Failure invalidVideo(String reason) { return new Protocol.Failure("CAMERA_VIDEO_INVALID", reason); }
    static void path(String path) throws Protocol.Failure {
        if (path == null || !path.matches(PATH_PATTERN)) throw invalid("image path must match the tool UUID transfer path");
    }
    static void image(long bytes, int width, int height, String mime) throws Protocol.Failure {
        if (bytes < 1 || bytes > MAX_IMAGE_BYTES || width < 1 || height < 1 || width > 4096 || height > 4096
                || !("image/png".equals(mime) || "image/jpeg".equals(mime)))
            throw invalid("expected PNG/JPEG <= 8 MiB and decoded dimensions 1..4096");
    }
    static Protocol.Failure invalid(String reason) { return new Protocol.Failure("CAMERA_IMAGE_INVALID", reason); }
    static boolean acceptsStream(int width, int height) {
        return (width == 640 && height == 480) || (width == 1280 && height == 720) || (width == 1920 && height == 1080);
    }
    static int[] fit(int sourceW, int sourceH, int targetW, int targetH) {
        double scale = Math.min((double) targetW / sourceW, (double) targetH / sourceH);
        int width = Math.max(1, (int) Math.round(sourceW * scale));
        int height = Math.max(1, (int) Math.round(sourceH * scale));
        int left = (targetW - width) / 2, top = (targetH - height) / 2;
        return new int[]{left, top, left + width, top + height};
    }
}
