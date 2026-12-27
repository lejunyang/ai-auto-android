package dev.aiauto.android.automation.recording

/**
 * 功能用途：录制期间记录目标窗口最近几次语义树，为来源已失效的点击找回当时的控件。
 *
 * 系统攒 100 毫秒才送达事件。点击若关掉了弹窗或换了页面，此时窗口已经不在，
 * event.source 为空。事件仍带有窗口编号、类名、文字和描述，可以和点击之前的语义树核对。
 */

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import dev.aiauto.android.accessibility.model.NodeAction
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiWindowSnapshot

internal class RecordingWindowTracker(
    private val capture: (displayId: Int) -> List<UiWindowSnapshot>,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val nowMs: () -> Long = SystemClock::uptimeMillis,
) {
    /** 一次读取的结果。firstChange 记录各窗口在读取开始之后最早一次变化。 */
    private class Capture(
        val startedAt: Long,
        val finishedAt: Long,
        val windows: Map<Int, UiNodeSnapshot>,
        val firstChange: MutableMap<Int, Long> = mutableMapOf(),
    )

    private val captures = ArrayDeque<Capture>()
    // 读取期间到达的变化还没有对应的 Capture，先记下，读完再并入。
    private val changesWhileReading = mutableListOf<Triple<Int, Long, Long>>()
    private var displayId: Int? = null
    private var generation = 0
    private var pending = false
    private var reading = false
    private var requestedWhileReading = false
    private var nextReadAt = 0L
    private var settleUntil = 0L

    @Synchronized
    fun start(displayId: Int) {
        reset()
        this.displayId = displayId
        settleUntil = nowMs() + SETTLE_MS
        request()
    }

    @Synchronized
    fun stop() {
        reset()
        displayId = null
    }

    /** 只处理录制屏上的事件，调用方负责先按显示过滤。 */
    @Synchronized
    fun onEvent(event: AccessibilityEvent) {
        if (displayId == null) return
        val at = event.eventTime
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> markChanged(event.windowId, from = at, at = at)
            // 连续滚动只送达最后一次，开始时间未知，之前的树一律视为过期。
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> markChanged(event.windowId, from = Long.MIN_VALUE, at = at)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                markChanged(event.windowId, from = at, at = at)
                // 系统窗口表的更新晚于事件，切换后多读几次直到稳定。
                settleUntil = nowMs() + SETTLE_MS
                request()
            }
        }
    }

    /** API 30–32 的事件没有显示编号。窗口已关时，它在录制屏上被读到过就是归属证据。 */
    @Synchronized
    fun displayOf(windowId: Int): Int? = displayId?.takeIf { captures.any { windowId in it.windows } }

    /**
     * 用点击之前的语义树找回来源。类名、文字和描述必须全部一致且只有一个候选。
     * 文字只用于核对，不写入脚本，目标取自已脱敏的树。找不到时由调用方留下缺口。
     */
    @Synchronized
    fun locate(event: AccessibilityEvent): UiNodeSnapshot? {
        val action = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> NodeAction.CLICK
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> NodeAction.LONG_CLICK
            else -> return null
        }
        if (event.isPassword) return null
        val clickedAt = event.eventTime
        val before = captures.lastOrNull { it.finishedAt <= clickedAt } ?: return null
        val root = before.windows[event.windowId] ?: return null
        val changedAt = before.firstChange[event.windowId]
        if (changedAt != null && clickedAt - changedAt > MAX_STALE_MS) return null

        val packageName = event.packageName?.toString() ?: return null
        val className = event.className?.toString() ?: return null
        val description = event.contentDescription?.toString().orEmpty()
        val texts = event.text.mapNotNull { text -> text?.toString()?.takeIf(String::isNotBlank) }
        return root.flatten().filter { node ->
            if (node.packageName != packageName || node.className != className ||
                !node.state.visibleToUser || action !in node.actions
            ) return@filter false
            val content = node.flatten()
            // 脱敏节点的文字未知，按可能命中计入，让结果变成不唯一。
            content.any { it.state.sensitive } || node.contentDescription.orEmpty() == description &&
                content.mapNotNull { it.text?.takeIf(String::isNotBlank) } == texts
        }.singleOrNull()?.takeIf { node -> node.flatten().none { it.state.sensitive } }
    }

    private fun markChanged(windowId: Int, from: Long, at: Long) {
        captures.forEach { it.markChanged(windowId, from, at) }
        if (reading) changesWhileReading += Triple(windowId, from, at)
        val latest = captures.lastOrNull()
        if (latest == null || at > latest.startedAt || windowId !in latest.windows) request()
    }

    private fun Capture.markChanged(windowId: Int, from: Long, at: Long) {
        // 读取开始前的变化已经包含在树里。
        if (at <= startedAt) return
        firstChange[windowId] = minOf(firstChange[windowId] ?: Long.MAX_VALUE, maxOf(from, startedAt))
    }

    private fun request() {
        if (reading) requestedWhileReading = true
        if (pending || reading) return
        pending = true
        val expected = generation
        schedule(maxOf(0, nextReadAt - nowMs())) { refresh(expected) }
    }

    /** 在调用方提供的后台线程上读取，锁外执行跨进程调用，不阻塞事件处理。 */
    private fun refresh(expected: Int) {
        val startedAt: Long
        val display: Int
        synchronized(this) {
            if (expected != generation) return
            display = displayId ?: return
            pending = false
            reading = true
            startedAt = nowMs()
        }
        // 窗口可能在读取中关闭。读不到就当作没看见，后续点击会留下缺口而不是用旧树猜。
        val windows = runCatching { capture(display) }.getOrDefault(emptyList())
        synchronized(this) {
            if (expected != generation) return
            val finishedAt = nowMs()
            nextReadAt = startedAt + maxOf(INTERVAL_MS, (finishedAt - startedAt) * MIN_READ_CYCLES)
            val result = Capture(startedAt, finishedAt, windows.associate { it.windowId to it.root })
            changesWhileReading.forEach { (windowId, from, at) -> result.markChanged(windowId, from, at) }
            changesWhileReading.clear()
            reading = false
            captures += result
            if (captures.size > MAX_CAPTURES) captures.removeFirst()
            if (requestedWhileReading || startedAt < settleUntil) request()
            requestedWhileReading = false
        }
    }

    private fun reset() {
        generation++
        captures.clear()
        changesWhileReading.clear()
        reading = false
        pending = false
        requestedWhileReading = false
        nextReadAt = 0
        settleUntil = 0
    }

    private fun UiNodeSnapshot.flatten(): List<UiNodeSnapshot> =
        buildList {
            fun add(node: UiNodeSnapshot) {
                this += node
                node.children.forEach(::add)
            }
            add(this@flatten)
        }

    private companion object {
        /** 两次读取的最短间隔。动画会持续产生变化，不能让读取占满目标应用的主线程。 */
        const val INTERVAL_MS = 250L

        /** 节点很多时读取变慢，间隔随之拉长，使读取最多占三分之一时间。 */
        const val MIN_READ_CYCLES = 3

        /**
         * 界面在点击前多久内的变化可以忽略。
         * 人从看到控件到点完至少约 300 毫秒，更晚出现的内容不可能是点击目标。
         */
        const val MAX_STALE_MS = 300L
        const val SETTLE_MS = 500L

        /** 事件晚到 100 毫秒，期间可能已有更新的读取，需要保留几次历史。 */
        const val MAX_CAPTURES = 4
    }
}
