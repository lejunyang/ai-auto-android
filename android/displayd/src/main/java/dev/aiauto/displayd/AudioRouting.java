package dev.aiauto.displayd;

import java.util.Set;

/**
 * 功能用途：跟踪虚拟设备音频屏上的应用集合，只在集合变化时把“哪些应用改道”交给系统声音会话；纯逻辑，便于 JVM 单测。
 *
 * 系统只在运行应用变化时才更新改道，并且开始采集时会先清空自己的记录：采集前已在屏上的应用永远不会被改道，
 * 之后它们离开该屏也不会触发撤销。所以这里在开始时主动交一次，并在每次变化（包括变空）时重新交。
 */
final class AudioRouting {
    /** 把这些 uid 的声音改送到采集端；空集合表示撤销全部改道。 */
    interface Target { void apply(Set<Integer> uids) throws Exception; }

    private final Target target;
    private Set<Integer> routed = Set.of();

    AudioRouting(Target target) { this.target = target; }

    /** 集合与上次相同则不动，避免重建采集造成断续；应用失败时不记录，下次会重试。 */
    synchronized boolean update(Set<Integer> uids) throws Exception {
        if (routed.equals(uids)) return false;
        target.apply(uids);
        routed = Set.copyOf(uids);
        return true;
    }
}
