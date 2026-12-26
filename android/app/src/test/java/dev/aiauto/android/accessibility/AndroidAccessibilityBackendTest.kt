package dev.aiauto.android.accessibility

/**
 * 测试用途：验证 AndroidAccessibilityBackend 的功能契约、失败语义及自动化安全边界。
 */

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.hardware.display.DisplayManager

import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.GlobalAction
import dev.aiauto.android.accessibility.model.ScreenBounds
import dev.aiauto.android.accessibility.model.UiWindowSnapshot
import dev.aiauto.android.accessibility.settings.AccessibilitySettings
import dev.aiauto.android.accessibility.settings.AccessibilitySettingsRepository
import dev.aiauto.android.accessibility.snapshot.AccessibilitySnapshotter
import dev.aiauto.android.accessibility.snapshot.WindowSnapshotter
import dev.aiauto.android.automation.recording.RecordingController
import dev.aiauto.android.automation.recording.RecordingScriptStore
import dev.aiauto.android.automation.recording.RecordingStateMachine
import dev.aiauto.android.automation.recording.ReplayEngine
import dev.aiauto.android.automation.recording.ScriptEnvironment
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAccessibilityBackendTest {
    @Test
    fun `missing locked and disallowed display windows never use active root or harness exemption`() {
        val service = mockk<AccessibilityService>()
        val keyguard = mockk<KeyguardManager>()
        val settings = mockk<AccessibilitySettingsRepository>()
        val snapshots = mockk<WindowSnapshotter>()
        val harness = mockk<UiWindowSnapshot>()
        every { harness.root.packageName } returns "dev.aiauto.android"
        every { settings.load() } returns AccessibilitySettings(true, setOf("com.example"))
        every { service.getSystemService(KeyguardManager::class.java) } returns keyguard
        for (id in listOf(0, 5)) {
            val backend = AndroidAccessibilityBackend(service, settings, mockk(), windowSnapshotter = snapshots, displayId = id)
            every { keyguard.isDeviceLocked } returns true
            fun refused(code: AccessibilityErrorCode) {
                val result = backend.openNodeSession(null) as AccessibilityResult.Failure
                assertEquals(code, result.error.code)
            }
            refused(AccessibilityErrorCode.DEVICE_LOCKED)
            every { keyguard.isDeviceLocked } returns false
            every { snapshots.snapshotDisplayWindows(service, id) } returns emptyList()
            refused(AccessibilityErrorCode.WINDOW_UNAVAILABLE)
            every { snapshots.snapshotDisplayWindows(service, id) } returns listOf(harness)
            refused(AccessibilityErrorCode.PACKAGE_NOT_ALLOWED)
        }
        verify(exactly = 0) { service.rootInActiveWindow }
        verify(exactly = 0) { service.windows }
    }

    @Test
    fun `missing target display has no valid coordinates`() {
        val service = mockk<AccessibilityService>()
        val manager = mockk<DisplayManager>()
        every { service.getSystemService(DisplayManager::class.java) } returns manager
        every { manager.getDisplay(8) } returns null
        val backend = AndroidAccessibilityBackend(service, mockk(), mockk(), displayId = 8)
        assertEquals(ScreenBounds(0, 0, 0, 0), backend.screenBounds())
    }

    @Test
    fun `successful service global action is published to recording runtime BitsUT`() {
        val service = mockk<AccessibilityService>()
        every {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } returns true
        var nowMs = 1_000L
        val stateMachine = RecordingStateMachine(
            clockMs = { nowMs },
            idFactory = { "step" },
        )
        val store = mockk<RecordingScriptStore>()
        every { store.list() } returns emptyList()
        val controller = RecordingController(
            stateMachine = stateMachine,
            store = store,
            replayEngine = mockk<ReplayEngine>(),
            dispatcher = Dispatchers.Unconfined,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        controller.start(
            name = "Navigation",
            targetPackages = setOf("com.example"),
            environment = ScriptEnvironment(),
        )

        try {
            val backend = backend(service)
            nowMs = 1_100
            val first = backend.performGlobal(GlobalAction.BACK)
            nowMs = 1_300
            val duplicate = backend.performGlobal(GlobalAction.BACK)

            assertTrue(first)
            assertTrue(duplicate)
            assertEquals(1, controller.state.value.draft.steps.size)
            assertEquals("ui.back", controller.state.value.draft.steps.single().action.type)
        } finally {
            controller.close()
        }
    }

    private fun backend(service: AccessibilityService) = AndroidAccessibilityBackend(
        service = service,
        settingsRepository = mockk<AccessibilitySettingsRepository>(),
        snapshotter = mockk<AccessibilitySnapshotter>(),
    )
}
