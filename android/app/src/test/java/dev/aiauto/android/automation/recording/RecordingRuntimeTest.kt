package dev.aiauto.android.automation.recording

/**
 * 测试用途：验证 RecordingRuntime 的功能契约、失败语义及自动化安全边界。
 */

import android.accessibilityservice.AccessibilityService
import android.hardware.display.DisplayManager
import android.util.SparseArray
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import dev.aiauto.android.accessibility.model.GlobalAction

import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingRuntimeTest {
    @Test
    fun `virtual click on the same package must not contaminate primary draft`() {
        val machine = RecordingStateMachine(clockMs = { 1000L }, idFactory = { "step" })
        machine.start("Primary", setOf("com.example"))
        val sink = RecordingEventSink { machine.accept(it) }
        val event = mockk<AccessibilityEvent>(relaxed = true)
        every { event.packageName } returns "com.example"
        every { event.eventType } returns AccessibilityEvent.TYPE_VIEW_CLICKED
        every { event.displayId } returns 4
        RecordingRuntime.attach(sink)
        try {
            RecordingRuntime.publish(event, node(), event.displayId, 1100L)
            assertEquals(emptyList<RecordedStep>(), machine.current().steps)
        } finally {
            RecordingRuntime.detach(sink)
        }
    }

    @Test
    fun `legacy primary-only recording keeps clicks even after their window closes`() {
        val service = mockk<AccessibilityService>()
        val manager = mockk<DisplayManager>()
        val primary = mockk<Display>()
        every { service.getSystemService(DisplayManager::class.java) } returns manager
        every { primary.displayId } returns Display.DEFAULT_DISPLAY
        every { manager.displays } returns arrayOf(primary)
        every { service.windowsOnAllDisplays } throws IllegalStateException("window closed")

        assertEquals(Display.DEFAULT_DISPLAY, service.legacyRecordingDisplay(15))
        assertEquals(Display.DEFAULT_DISPLAY, service.legacyRecordingDisplay(-1))
        verify(exactly = 0) { service.windowsOnAllDisplays }
    }

    @Test
    fun `legacy multiple displays require unique window even when only primary has windows`() {
        val service = mockk<AccessibilityService>()
        val manager = mockk<DisplayManager>()
        val primary = mockk<Display>()
        val secondary = mockk<Display>()
        every { service.getSystemService(DisplayManager::class.java) } returns manager
        every { primary.displayId } returns Display.DEFAULT_DISPLAY
        every { secondary.displayId } returns 7
        every { manager.displays } returns arrayOf(primary, secondary)
        val windows = mockk<SparseArray<List<AccessibilityWindowInfo>>>()
        val window = mockk<AccessibilityWindowInfo>()
        every { service.windowsOnAllDisplays } returns windows
        every { window.id } returns 15
        every { windows.size() } returns 1
        every { windows.keyAt(0) } returns Display.DEFAULT_DISPLAY
        every { windows.valueAt(0) } returns listOf(window)

        assertEquals(null, service.legacyRecordingDisplay(11))
        assertEquals(Display.DEFAULT_DISPLAY, service.legacyRecordingDisplay(15))
        every { windows.size() } returns 2
        every { windows.keyAt(1) } returns 7
        every { windows.valueAt(1) } returns listOf(window)
        assertEquals(null, service.legacyRecordingDisplay(15))
        every { windows.valueAt(0) } returns emptyList()
        assertEquals(7, service.legacyRecordingDisplay(15))
    }

    @Test
    fun `legacy empty or secondary-only display list cannot imply the primary display`() {
        val service = mockk<AccessibilityService>()
        val manager = mockk<DisplayManager>()
        val secondary = mockk<Display>()
        val windows = mockk<SparseArray<List<AccessibilityWindowInfo>>>()
        every { service.getSystemService(DisplayManager::class.java) } returns manager
        every { secondary.displayId } returns 7
        every { service.windowsOnAllDisplays } returns windows
        every { windows.size() } returns 0

        every { manager.displays } returns emptyArray()
        assertEquals(null, service.legacyRecordingDisplay(15))
        every { manager.displays } returns arrayOf(secondary)
        assertEquals(null, service.legacyRecordingDisplay(15))
    }

    @Test
    fun `legacy lookup requires a unique live window on a known display`() {
        val windows = mockk<SparseArray<List<AccessibilityWindowInfo>>>()
        val window = mockk<AccessibilityWindowInfo>()
        every { window.id } returns 15
        every { windows.size() } returns 2
        every { windows.keyAt(0) } returns 0
        every { windows.keyAt(1) } returns 7
        every { windows.valueAt(0) } returns emptyList()
        every { windows.valueAt(1) } returns listOf(window)
        assertEquals(7, recordingDisplayForWindow(15, windows))
        assertEquals(null, recordingDisplayForWindow(11, windows))
        assertEquals(null, recordingDisplayForWindow(-1, windows))
        every { windows.valueAt(0) } returns listOf(window)
        assertEquals(null, recordingDisplayForWindow(15, windows))
        every { windows.valueAt(1) } returns emptyList()
        assertEquals(0, recordingDisplayForWindow(15, windows))
    }

    @Test
    fun `display filtering preserves exact mapped draft and keeps global actions on primary`() {
        fun machine() = RecordingStateMachine(clockMs = { 1000L }, idFactory = { "fixed" })
            .apply { start("Test", setOf("com.example")) }
        for (id in listOf(0, 4)) {
            val actual = machine()
            val expected = machine()
            val sink = object : RecordingEventSink {
                override fun accept(event: RecordingEvent) { actual.accept(event) }
                override fun acceptGlobalAction(action: GlobalAction) { actual.recordGlobalAction(action) }
            }
            val event = mockk<AccessibilityEvent>(relaxed = true)
            every { event.packageName } returns "com.example"
            every { event.text } returns mutableListOf("test")
            RecordingRuntime.attach(sink, id)
            try {
                listOf(
                    AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                ).forEachIndexed { i, type ->
                    every { event.eventType } returns type
                    val time = 1100L + i * 500
                    RecordingRuntime.publish(event, node(), if (id == 0) 4 else 0, time - 1)
                    RecordingRuntime.publish(event, node(), -1, time - 1)
                    RecordingRuntime.publish(event, node(), id, time)
                    expected.accept(checkNotNull(AndroidRecordingEventAdapter.map(event, node(), time)))
                    assertEquals(expected.current(), actual.current())
                }
                RecordingRuntime.publishGlobalAction(GlobalAction.BACK)
                if (id == 0) expected.recordGlobalAction(GlobalAction.BACK)
                assertEquals(expected.current(), actual.current())
            } finally {
                RecordingRuntime.detach(sink)
            }
        }
    }

    @Test
    fun `accessibility event uses runtime wall clock and reaches state machine BitsUT`() {
        val stateMachine = RecordingStateMachine(
            clockMs = { 1_000L },
            idFactory = { "step" },
        )
        stateMachine.start("Click", setOf("com.example"))
        val sink = RecordingEventSink { event ->
            stateMachine.accept(event)
        }
        val event = mockk<AccessibilityEvent>(relaxed = true)
        every { event.packageName } returns "com.example"
        every { event.eventType } returns AccessibilityEvent.TYPE_VIEW_CLICKED
        RecordingRuntime.attach(sink)

        try {
            RecordingRuntime.publish(
                event = event,
                source = node(),
                displayId = 0,
                receivedAtMs = 1_100L,
            )

            val step = stateMachine.current().steps.single()
            assertEquals(100L, step.recordedAtMs)
            assertEquals("ui.click", step.action.type)
        } finally {
            RecordingRuntime.detach(sink)
        }
    }

    @Test
    fun `observer follows the bound display and learns the current binding when it reconnects`() {
        val seen = mutableListOf<String>()
        val sink = RecordingEventSink { }
        val old: (Int?) -> Unit = { seen += "old $it" }
        val new: (Int?) -> Unit = { seen += "new $it" }
        try {
            RecordingRuntime.observe(old)
            RecordingRuntime.attach(sink, 4)
            RecordingRuntime.attach(sink, 4)
            RecordingRuntime.detach(RecordingEventSink { })
            RecordingRuntime.observe(new)
            RecordingRuntime.stopObserving(old)
            RecordingRuntime.detach(sink)
            RecordingRuntime.stopObserving(new)
            RecordingRuntime.attach(sink)
            assertEquals(listOf("old null", "old 4", "new 4", "new null"), seen)
        } finally {
            RecordingRuntime.stopObserving(new)
            RecordingRuntime.detach(sink)
        }
    }

    @Test
    fun `actions whose source is gone leave a visible gap without any event content`() {
        for ((type, name) in listOf(
            AccessibilityEvent.TYPE_VIEW_CLICKED to "click",
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED to "longClick",
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED to "setText",
        )) {
            val machine = RecordingStateMachine(clockMs = { 1_000L }, idFactory = { "step" })
            machine.start("Gap", setOf("com.example"))
            val sink = RecordingEventSink { machine.accept(it) }
            val event = mockk<AccessibilityEvent>(relaxed = true)
            every { event.packageName } returns "com.example"
            every { event.eventType } returns type
            every { event.text } returns mutableListOf("private-value")
            every { event.contentDescription } returns "private-description"
            RecordingRuntime.attach(sink)
            try {
                RecordingRuntime.publish(event, source = null, displayId = 0, receivedAtMs = 1_100L)
            } finally {
                RecordingRuntime.detach(sink)
            }
            val step = machine.current().steps.single()
            assertEquals("recording.gap", step.action.type)
            assertEquals("{\"event\":\"$name\"}", step.action.params.toString())
            assertEquals(null, step.waitAfter)
            assertEquals(false, step.toString().contains("private"))
        }
    }

    private fun node() = UiNodeSnapshot(
        packageName = "com.example",
        className = "android.widget.Button",
        resourceId = "com.example:id/action",
        text = "Continue",
        contentDescription = null,
        bounds = UiBounds(0, 0, 100, 50),
        actions = emptySet(),
        state = UiNodeState(
            enabled = true,
            clickable = true,
            visibleToUser = true,
        ),
        children = emptyList(),
    )
}
