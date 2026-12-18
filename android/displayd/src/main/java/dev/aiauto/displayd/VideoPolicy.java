package dev.aiauto.displayd;

/** 功能用途：限定虚拟屏 H.264 推流的码率与编码尺寸，并定义推流连接上客户端可发的控制字节。 */
final class VideoPolicy {
    static final int MIN_BIT_RATE = 500_000;
    static final int MAX_BIT_RATE = 20_000_000;
    /** 客户端在推流连接上写这个字节请求尽快出关键帧；其他字节忽略。 */
    static final int KEY_REQUEST = 'k';

    private VideoPolicy() {}

    static int bitRate(int bitRate) throws Protocol.Failure {
        if (bitRate < MIN_BIT_RATE || bitRate > MAX_BIT_RATE)
            throw new Protocol.Failure("INVALID_ARGUMENT", "bitRate must be 500000..20000000");
        return bitRate;
    }

    /** H.264 编码器要求偶数宽高；虚拟屏尺寸已在 128..2048 内，向下取偶即可。 */
    static int even(int extent) { return extent / 2 * 2; }
}
