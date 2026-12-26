package dev.aiauto.android.automation.recording

/**
 * 测试用途：验证目标显示被移除时停止收录并保留可保存的步骤，其他屏的变化不影响录制。
 */

import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingControllerTest {
    @Test
    fun `removed target stops listening and preserves steps for saving without resuming`() {
        for (paused in listOf(false, true)) {
            controller().use { controller ->
                controller.start("录制", setOf("com.example"), ScriptEnvironment(), displayId = 7)
                controller.accept(click())
                val original = controller.state.value.draft.steps
                assertEquals("ui.click", original.single().action.type)
                if (paused) controller.pause()

                controller.onDisplayRemoved(8)
                assertTrue(RecordingRuntime.isListening())
                controller.onDisplayRemoved(7)
                assertFalse(RecordingRuntime.isListening())
                assertTrue(controller.state.value.displayRemoved)
                controller.resume()
                controller.accept(click().copy(eventTimeMs = 2_000))
                assertEquals(RecordingStatus.PAUSED, controller.state.value.draft.status)
                assertEquals(original, controller.state.value.draft.steps)

                controller.finish("保留")
                assertEquals(original, controller.state.value.selectedScript?.steps)
                assertEquals(RecordingStatus.IDLE, controller.state.value.draft.status)
                assertFalse(controller.state.value.displayRemoved)
            }
        }
    }

    @Test
    fun `cancel after display removal does not affect the next primary session`() {
        controller().use { controller ->
            controller.start("副屏", setOf("com.example"), ScriptEnvironment(), displayId = 7)
            controller.onDisplayRemoved(7)
            controller.cancelRecording()
            controller.start("主屏", setOf("com.example"), ScriptEnvironment())
            controller.onDisplayRemoved(7)
            assertTrue(RecordingRuntime.isListening())
            assertFalse(controller.state.value.displayRemoved)
            assertEquals(RecordingStatus.RECORDING, controller.state.value.draft.status)
        }
    }

    private fun controller(): RecordingController {
        val store = mockk<RecordingScriptStore>()
        every { store.list() } returns emptyList()
        every { store.save(any()) } answers { RecordingSaveResult.Saved(firstArg()) }
        return RecordingController(
            stateMachine = RecordingStateMachine(clockMs = { 1_000L }),
            store = store,
            replayEngine = mockk(),
            dispatcher = Dispatchers.Unconfined,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
    }

    private fun click() = RecordingEvent(
        type = RecordingEventType.CLICK,
        eventTimeMs = 1_100L,
        packageName = "com.example",
        source = UiNodeSnapshot(
            packageName = "com.example",
            className = "android.widget.Button",
            resourceId = "com.example:id/action",
            text = "Continue",
            contentDescription = null,
            bounds = UiBounds(0, 0, 100, 50),
            actions = emptySet(),
            state = UiNodeState(enabled = true, clickable = true, visibleToUser = true),
            children = emptyList(),
        ),
    )
}
