package dev.aiauto.android.automation.recording

/**
 * 测试用途：验证窗口关闭后只在证据唯一且未过期时找回点击来源，其余情况一律交给缺口标记。
 */

import android.view.accessibility.AccessibilityEvent
import dev.aiauto.android.accessibility.model.NodeAction
import dev.aiauto.android.accessibility.model.ScreenBounds
import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import dev.aiauto.android.accessibility.model.UiWindowSnapshot
import dev.aiauto.android.accessibility.model.WindowKind
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordingWindowTrackerTest {
    private var now = 1_000L
    private var captureCostMs = 0L
    private var onRead = { }
    private var windows = listOf<UiWindowSnapshot>()
    private val captures = mutableListOf<Long>()
    private val tasks = mutableListOf<Pair<Long, () -> Unit>>()
    private val tracker = RecordingWindowTracker(
        capture = {
            captures += now
            onRead()
            now += captureCostMs
            windows
        },
        schedule = { delay, task -> tasks += now + delay to task },
        nowMs = { now },
    )

    @Test
    fun `a click that closed its window maps to the same step as a live source`() {
        val dismiss = button("dismiss", "Dismiss", "Close it")
        show(window(9, dismiss, button("later", "Later", null)))
        windows = emptyList()
        now = 5_100

        val found = tracker.locate(click(9, "Dismiss", "Close it", at = 5_000))

        assertEquals(dismiss, found)
        assertEquals(actionOf(dismiss), actionOf(found))
    }

    @Test
    fun `long clicks need a long clickable match`() {
        val row = button("row", "Row", null)
        show(window(9, row))
        val event = click(9, "Row", null, at = 3_000, type = AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)
        assertNull(tracker.locate(event))
        val holdable = row.copy(actions = setOf(NodeAction.LONG_CLICK))
        restart(window(9, holdable))
        assertEquals(holdable, tracker.locate(event))
    }

    @Test
    fun `a clickable row is matched by the text of its children`() {
        val row = button("row", null, null)
            .copy(className = "android.widget.LinearLayout", children = listOf(label("Title"), label("Detail")))
        show(window(9, row, row.copy(resourceId = "other", children = listOf(label("Title"), label("More")))))
        val event = click(9, "Title", null, at = 3_000)
        every { event.className } returns "android.widget.LinearLayout"
        every { event.text } returns mutableListOf("Title", "Detail")
        assertEquals(row, tracker.locate(event))
    }

    @Test
    fun `duplicates unknown windows and mismatched content are never guessed`() {
        show(window(9, button("one", "OK", null), button("two", "OK", null), button("go", "Go", "Go now")))
        assertNull(tracker.locate(click(9, "OK", null, at = 3_000)))
        assertNull(tracker.locate(click(8, "Go", "Go now", at = 3_000)))
        assertNull(tracker.locate(click(9, "Go", null, at = 3_000)))
        assertNull(tracker.locate(click(9, "Gone", "Go now", at = 3_000)))
        assertNull(tracker.locate(click(9, "Go", "Go now", at = 3_000, packageName = "com.other")))
        assertNull(tracker.locate(click(9, "Go", "Go now", at = 3_000, type = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)))
    }

    @Test
    fun `sensitive content can never be located and blocks an otherwise unique match`() {
        val secret = button("pay", null, null).let { it.copy(state = it.state.copy(sensitive = true)) }
        show(window(9, secret))
        assertNull(tracker.locate(click(9, "支付", null, at = 3_000)))
        // 脱敏后无法知道它的文字，不能断定“确定”就是另一个按钮。
        restart(window(9, secret, button("ok", "确定", null)))
        assertNull(tracker.locate(click(9, "确定", null, at = 3_000)))
        restart(window(9, button("ok", "确定", null)))
        val password = click(9, "确定", null, at = 3_000)
        every { password.isPassword } returns true
        assertNull(tracker.locate(password))
    }

    @Test
    fun `a tree that changed well before the click is stale until captured again`() {
        val old = button("old", "OK", null)
        show(window(9, old))
        now = 3_100
        tracker.onEvent(changed(9, at = 3_000))
        // 点击回调自己改动界面属于点击的一部分，不使点击前的树失效。
        assertEquals(old, tracker.locate(click(9, "OK", null, at = 3_200)))
        assertNull(tracker.locate(click(9, "OK", null, at = 3_301)))
        val fresh = button("new", "OK", null)
        windows = listOf(window(9, fresh))
        runTasks()
        assertEquals(fresh, tracker.locate(click(9, "OK", null, at = 3_400)))
    }

    @Test
    fun `scrolling invalidates the tree because the first scroll time is unknown`() {
        show(window(9, button("ok", "OK", null)))
        now = 3_100
        tracker.onEvent(changed(9, at = 3_000, type = AccessibilityEvent.TYPE_VIEW_SCROLLED))
        assertNull(tracker.locate(click(9, "OK", null, at = 3_050)))
        runTasks()
        assertEquals("ok", tracker.locate(click(9, "OK", null, at = 3_200))?.resourceId)
    }

    @Test
    fun `only a capture finished before the click is evidence`() {
        val before = button("before", "OK", null)
        show(window(9, before))
        captureCostMs = 100
        windows = listOf(window(9, button("after", "OK", null)))
        now = 4_000
        tracker.onEvent(changed(9, at = 3_990))
        runTasks()
        assertEquals(before, tracker.locate(click(9, "OK", null, at = 4_050)))
        assertEquals("after", tracker.locate(click(9, "OK", null, at = 4_100))?.resourceId)
    }

    @Test
    fun `captures are throttled and idle screens are not read again`() {
        show(window(9, button("ok", "OK", null)))
        runTasks(until = 3_000)
        captures.clear()
        for (time in 3_000L..3_090L step 10) {
            now = time
            tracker.onEvent(changed(9, at = time))
            runTasks()
        }
        runTasks(until = 10_000)
        assertEquals(listOf(3_000L, 3_250L), captures)
        tracker.onEvent(changed(9, at = 3_100))
        runTasks(until = 20_000)
        assertEquals(2, captures.size)
    }

    @Test
    fun `slow reads take at most a third of the time and changes during a read are kept`() {
        show(window(9, button("ok", "OK", null)))
        runTasks(until = 3_000)
        captures.clear()
        captureCostMs = 200
        now = 3_000
        onRead = { tracker.onEvent(changed(9, at = 3_100)) }
        tracker.onEvent(changed(9, at = 3_000))
        runTasks()
        onRead = { }
        // 读取期间的变化可能没进这棵树，点击距离它过久就不能采用。
        assertNull(tracker.locate(click(9, "OK", null, at = 3_401)))
        runTasks(until = 10_000)
        assertEquals(listOf(3_000L, 3_600L), captures)
        assertEquals("ok", tracker.locate(click(9, "OK", null, at = 3_900))?.resourceId)
    }

    @Test
    fun `window transitions are read until the window list settles`() {
        show()
        runTasks(until = 3_000)
        captures.clear()
        now = 3_000
        tracker.onEvent(changed(9, at = 2_900, type = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        runTasks(until = 10_000)
        assertEquals(listOf(3_000L, 3_250L, 3_500L), captures)
    }

    @Test
    fun `stopping drops every tree and pending work`() {
        show(window(9, button("ok", "OK", null)))
        assertEquals(0, tracker.displayOf(9))
        assertNull(tracker.displayOf(8))
        now = 3_000
        tracker.onEvent(changed(9, at = 2_990))
        tracker.stop()
        captures.clear()
        runTasks()
        assertEquals(emptyList<Long>(), captures)
        assertNull(tracker.displayOf(9))
        assertNull(tracker.locate(click(9, "OK", null, at = 3_400)))
        tracker.onEvent(changed(9, at = 3_000))
        assertEquals(0, tasks.size)
    }

    @Test
    fun `a failed read counts as seeing no window`() {
        val failing = RecordingWindowTracker(
            capture = { error("window changed") },
            schedule = { delay, task -> tasks += now + delay to task },
            nowMs = { now },
        )
        failing.start(0)
        runTasks()
        assertNull(failing.locate(click(9, "OK", null, at = 2_000)))
    }

    private fun show(vararg shown: UiWindowSnapshot) {
        windows = shown.toList()
        tracker.start(0)
        runTasks(until = now)
    }

    private fun restart(vararg shown: UiWindowSnapshot) {
        tracker.stop()
        tasks.clear()
        now = 1_000
        show(*shown)
    }

    private fun runTasks(until: Long = now) {
        while (true) {
            val next = tasks.filter { it.first <= until }.minByOrNull { it.first } ?: break
            tasks -= next
            now = maxOf(now, next.first)
            next.second()
        }
    }

    private fun actionOf(source: UiNodeSnapshot?) = RecordingEventMapper()
        .map(RecordingEvent(RecordingEventType.CLICK, 1, "com.example", source))

    private fun changed(windowId: Int, at: Long, type: Int = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) =
        click(windowId, "", null, at, type)

    private fun click(
        windowId: Int,
        text: String,
        description: String?,
        at: Long,
        type: Int = AccessibilityEvent.TYPE_VIEW_CLICKED,
        packageName: String = "com.example",
    ) = mockk<AccessibilityEvent> {
        every { eventType } returns type
        every { this@mockk.windowId } returns windowId
        every { this@mockk.packageName } returns packageName
        every { className } returns "android.widget.Button"
        every { this@mockk.text } returns mutableListOf(text)
        every { contentDescription } returns description
        every { eventTime } returns at
        every { isPassword } returns false
    }

    private fun window(id: Int, vararg nodes: UiNodeSnapshot) = UiWindowSnapshot(
        windowId = id,
        kind = WindowKind.APPLICATION,
        layer = 1,
        active = true,
        focused = true,
        bounds = ScreenBounds(0, 0, 100, 100),
        root = label(null).copy(className = "android.widget.FrameLayout", children = nodes.toList()),
    )

    private fun button(id: String, text: String?, description: String?) = label(text).copy(
        className = "android.widget.Button",
        resourceId = id,
        contentDescription = description,
        actions = setOf(NodeAction.CLICK),
    )

    private fun label(text: String?) = UiNodeSnapshot(
        packageName = "com.example",
        className = "android.widget.TextView",
        resourceId = null,
        text = text,
        contentDescription = null,
        bounds = UiBounds(0, 0, 10, 10),
        actions = emptySet(),
        state = UiNodeState(enabled = true, visibleToUser = true),
        children = emptyList(),
    )
}
