package dev.aiauto.displayd;

/** 功能用途：按视频时间戳安排摄像头帧，处理暂停、循环与超过 30fps 的抽帧；纯逻辑，便于单测。 */
final class VideoClock {
    /** 摄像头流最高约 29.4fps，更密的帧解出来也不会被看到。 */
    static final long MIN_INTERVAL_US = 30_000;
    /** 落后这么多就跳帧追赶。 */
    static final long LATE_US = 150_000;
    /** 解码一直追不上时，至少每隔这么久显示一帧，画面不会停住。 */
    static final long MAX_GAP_NS = 500_000_000L;

    private boolean anchored;
    private long baseNs, lastPtsUs, lastShownNs;
    private boolean shown;

    /** 下一帧立即显示并作为新的时间起点；用于暂停恢复与循环重新开始。 */
    void rebase() { anchored = false; }

    /** 返回应等待的纳秒数；负数表示跳过这一帧。 */
    long delay(long nowNs, long ptsUs) {
        if (!anchored) {
            anchored = true;
            // 循环衔接处也保持最小间隔，避免首尾两帧挤在一起。
            long start = shown ? Math.max(nowNs, lastShownNs + MIN_INTERVAL_US * 1000) : nowNs;
            baseNs = start - ptsUs * 1000;
            return start - nowNs;
        }
        long delay = baseNs + ptsUs * 1000 - nowNs;
        if (shown && ptsUs - lastPtsUs < MIN_INTERVAL_US) return -1;
        if (delay < -LATE_US * 1000) {
            if (nowNs - lastShownNs < MAX_GAP_NS) return -1;
            // 跟不上原速：以当前帧为新起点继续，不无限累积落后量。
            baseNs = nowNs - ptsUs * 1000;
        }
        return Math.max(0, delay);
    }

    void shown(long nowNs, long ptsUs) { shown = true; lastShownNs = nowNs; lastPtsUs = ptsUs; }
}
