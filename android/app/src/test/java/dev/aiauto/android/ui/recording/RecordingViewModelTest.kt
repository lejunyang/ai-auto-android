package dev.aiauto.android.ui.recording

/**
 * 测试用途：验证 RecordingViewModel 的功能契约、失败语义及自动化安全边界。
 */

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.lifecycle.ViewModelStore

import dev.aiauto.android.automation.recording.AutomationScript
import dev.aiauto.android.automation.recording.RecordedAction
import dev.aiauto.android.automation.recording.RecordedStep
import dev.aiauto.android.automation.recording.RecordingControllerState
import dev.aiauto.android.automation.recording.RecordingCoordinator
import dev.aiauto.android.automation.recording.RecordingScriptStore
import dev.aiauto.android.automation.recording.ScriptEnvironment
import dev.aiauto.android.automation.recording.ScriptEnvironmentProvider
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val environment = ScriptEnvironment(
        apiLevel = 36,
        logicalWidth = 1080,
        logicalHeight = 2400,
        densityDpi = 420,
        rotation = 0,
        locale = "en-US",
        fontScale = 1.0f,
        appVersion = "0.1.0",
    )
    private val environmentProvider = ScriptEnvironmentProvider { environment }

    @get:Rule
    val mainDispatcherRule: TestWatcher = RecordingMainDispatcherRule(dispatcher)

    @Test
    fun `recording host observes display removal even while backgrounded until cleared`() {
        val context = mockk<Context>()
        val displays = mockk<DisplayManager>(relaxed = true)
        val listener = slot<DisplayManager.DisplayListener>()
        every { context.applicationContext } returns context
        every { context.getSystemService(DisplayManager::class.java) } returns displays
        every { displays.displays } returns emptyArray()
        every { displays.registerDisplayListener(capture(listener), any()) } returns Unit
        val store = ViewModelStore()
        mockkObject(RecordingScriptStore.Companion) {
            every { RecordingScriptStore.from(context) } returns mockk(relaxed = true)
            val model = RecordingViewModel.factory(context).create(RecordingViewModel::class.java)
            store.put("recording", model)
            try {
                model.openNewRecording()
                dispatcher.scheduler.runCurrent()
                assertTrue("录制页必须在切换到夹具后继续监测关屏", listener.isCaptured)
            } finally {
                store.clear()
            }
            verify(exactly = 1) { displays.unregisterDisplayListener(listener.captured) }
        }
    }

    @Test
    fun `start rechecks the selected display without capturing primary metadata on loss`() =
        runTest(dispatcher) {
            val coordinator = FakeRecordingCoordinator()
            val displays = mockk<DisplayManager>(relaxed = true)
            val secondary = mockk<Display>()
            every { secondary.displayId } returns 4
            every { secondary.isValid } returns true
            every { displays.displays } returns arrayOf(secondary)
            every { displays.getDisplay(4) } returns null
            val model = RecordingViewModel(
                coordinator,
                ScriptEnvironmentProvider { error("不应查询主屏") },
                displays,
            ) { environment.copy(logicalWidth = 720) }
            model.updateName("副屏")
            model.updateTargetPackages("com.example")
            model.selectDisplay(4)
            model.start()
            assertNull(coordinator.startedName)
            assertEquals(4, model.uiState.value.selectedDisplayId)
            assertTrue(model.uiState.value.displayUnavailable)

            every { displays.getDisplay(4) } returns secondary
            model.selectDisplay(4)
            model.start()
            assertEquals(4, coordinator.startedDisplayId)
            assertEquals(720, coordinator.startedEnvironment?.logicalWidth)
        }

    @Test
    fun `a stale display selection never starts a default recording`() = runTest(dispatcher) {
        val coordinator = FakeRecordingCoordinator()
        val model = RecordingViewModel(coordinator, environmentProvider)
        model.updateName("已关闭的显示")
        model.updateTargetPackages("com.example")
        model.selectDisplay(9)
        model.start()
        assertNull(coordinator.startedName)
        assertTrue(model.uiState.value.displayUnavailable)
        model.selectDisplay(0)
        model.start()
        assertEquals(0, coordinator.startedDisplayId)
    }

    @Test
    fun `recording controls delegate parsed input and cancel stays in session BitsUT`() =
        runTest(dispatcher) {
            val coordinator = FakeRecordingCoordinator()
            val viewModel = viewModel(coordinator)
            runCurrent()

            viewModel.openNewRecording()
            viewModel.updateName("Checkout")
            viewModel.updateTargetPackages("com.example.shop, com.example.auth")
            viewModel.start()
            viewModel.pause()
            viewModel.resume()

            assertEquals(RecordingDestination.SESSION, viewModel.uiState.value.destination)
            assertEquals("Checkout", coordinator.startedName)
            assertEquals(
                setOf("com.example.shop", "com.example.auth"),
                coordinator.startedPackages,
            )
            assertEquals(1, coordinator.pauseCalls)
            assertEquals(1, coordinator.resumeCalls)

            // SESSION 返回：先停止录制接收，宿主再 pop 回技能页；destination 仍为 SESSION，
            // 真正退出由导航层 onBack 完成，不再落回冗余 LIST。
            viewModel.cancelActiveRecording()

            assertEquals(1, coordinator.cancelCalls)
            assertEquals(RecordingDestination.SESSION, viewModel.uiState.value.destination)
        }

    @Test
    fun `recording start always passes an environment summary BitsUT`() =
        runTest(dispatcher) {
            val coordinator = FakeRecordingCoordinator()
            val viewModel = viewModel(coordinator)
            runCurrent()
            viewModel.openNewRecording()
            viewModel.updateName("Environment")
            viewModel.updateTargetPackages("com.example")

            viewModel.start()

            assertNotNull(coordinator.startedEnvironment)
            assertEquals(environment, coordinator.startedEnvironment)
        }

    @Test
    fun `detail replay passes only required in memory secrets BitsUT`() =
        runTest(dispatcher) {
            val script = secretScript()
            val coordinator = FakeRecordingCoordinator(mapOf(script.id to script))
            val viewModel = viewModel(coordinator)
            runCurrent()

            viewModel.openScript(script.id)
            runCurrent()

            assertEquals(RecordingDestination.DETAIL, viewModel.uiState.value.destination)
            assertEquals(listOf("account.password"), viewModel.uiState.value.requiredSecretRefs)

            viewModel.replay(
                mapOf(
                    "account.password" to "run-only-value",
                    "unused" to "must-not-pass",
                ),
            )

            assertEquals(script, coordinator.replayedScript)
            assertEquals(
                mapOf("account.password" to "run-only-value"),
                coordinator.replayedSecrets,
            )
            assertTrue("run-only-value" !in viewModel.uiState.value.toString())
        }

    @Test
    fun `detail replay forwards only the current visual authorization provider BitsUT`() =
        runTest(dispatcher) {
            val script = secretScript()
            val coordinator = FakeRecordingCoordinator(mapOf(script.id to script))
            val viewModel = viewModel(coordinator)
            val provider = VisualReplayAuthorizationProvider { null }
            runCurrent()
            viewModel.openScript(script.id)
            runCurrent()

            viewModel.replay(
                secretValues = mapOf("account.password" to "run-only-value"),
                visualAuthorizationProvider = provider,
            )

            assertTrue(coordinator.replayedVisualProvider === provider)
            assertEquals(script, coordinator.replayedScript)
        }

    @Test
    fun `finish saves current name and opens saved script detail BitsUT`() =
        runTest(dispatcher) {
            val script = secretScript()
            val coordinator = FakeRecordingCoordinator(finishedScript = script)
            val viewModel = viewModel(coordinator)
            runCurrent()
            viewModel.openNewRecording()
            viewModel.updateName("Named recording")

            viewModel.finish()
            runCurrent()

            assertEquals("Named recording", coordinator.finishedName)
            assertEquals(RecordingDestination.DETAIL, viewModel.uiState.value.destination)
            assertEquals(script, viewModel.uiState.value.selectedScript)
        }

    @Test
    fun `detail replay rejects missing secret and delete keeps detail for nav exit BitsUT`() =
        runTest(dispatcher) {
            val script = secretScript()
            val coordinator = FakeRecordingCoordinator(mapOf(script.id to script))
            val viewModel = viewModel(coordinator)
            runCurrent()
            viewModel.openScript(script.id)
            runCurrent()

            viewModel.replay(emptyMap())

            assertNull(coordinator.replayedScript)

            viewModel.deleteSelected()

            assertEquals(script.id, coordinator.deletedId)
            // 删除只做数据操作、destination 仍为 DETAIL，由导航层 pop 回技能页。
            assertEquals(RecordingDestination.DETAIL, viewModel.uiState.value.destination)
        }

    @Test
    fun `detail enters editor and saved script returns to refreshed detail BitsUT`() =
        runTest(dispatcher) {
            val script = secretScript()
            val coordinator = FakeRecordingCoordinator(mapOf(script.id to script))
            val viewModel = viewModel(coordinator)
            runCurrent()
            viewModel.openScript(script.id)
            runCurrent()

            viewModel.openEditor()
            assertEquals(RecordingDestination.EDITOR, viewModel.uiState.value.destination)

            viewModel.closeEditor(script.id)
            runCurrent()
            assertEquals(RecordingDestination.DETAIL, viewModel.uiState.value.destination)
            assertEquals(script.id, coordinator.selectedId)
        }

    @Test
    fun `clearing ViewModel closes recording coordinator BitsUT`() {
        val coordinator = FakeRecordingCoordinator()
        val store = ViewModelStore()
        store.put("recording", viewModel(coordinator))

        store.clear()

        assertTrue(coordinator.closed)
    }

    private fun viewModel(coordinator: RecordingCoordinator) = RecordingViewModel(
        coordinator = coordinator,
        environmentProvider = environmentProvider,
    )

    private fun secretScript() = AutomationScript(
        id = "secret-script",
        name = "Secret form",
        targetPackages = listOf("com.example.shop"),
        createdAt = "2026-07-18T00:00:00Z",
        steps = listOf(
            RecordedStep(
                id = "step-1",
                recordedAtMs = 0,
                action = RecordedAction(
                    type = "ui.setText",
                    params = buildJsonObject {
                        put("secretRef", JsonPrimitive("account.password"))
                    },
                ),
            ),
        ),
    )

    private class FakeRecordingCoordinator(
        private val availableScripts: Map<String, AutomationScript> = emptyMap(),
        private val finishedScript: AutomationScript? = null,
    ) : RecordingCoordinator {
        private val mutableState = MutableStateFlow(RecordingControllerState())
        override val state: StateFlow<RecordingControllerState> = mutableState

        var startedName: String? = null
        var startedDisplayId: Int? = null
        var startedPackages: Set<String>? = null
        var startedEnvironment: ScriptEnvironment? = null
        var pauseCalls = 0
        var resumeCalls = 0
        var cancelCalls = 0
        var finishedName: String? = null
        var deletedId: String? = null
        var selectedId: String? = null
        var replayedScript: AutomationScript? = null
        var replayedSecrets: Map<String, String>? = null
        var replayedVisualProvider: VisualReplayAuthorizationProvider? = null
        var closed = false

        override fun start(
            name: String,
            targetPackages: Set<String>,
            environment: ScriptEnvironment,
            displayId: Int,
        ) {
            startedDisplayId = displayId
            start(name, targetPackages, environment)
        }

        override fun start(
            name: String,
            targetPackages: Set<String>,
            environment: ScriptEnvironment,
        ) {
            startedName = name
            startedPackages = targetPackages
            startedEnvironment = environment
        }

        override fun pause() {
            pauseCalls += 1
        }

        override fun resume() {
            resumeCalls += 1
        }

        override fun cancelRecording() {
            cancelCalls += 1
        }

        override fun finish(name: String) {
            finishedName = name
            mutableState.value = mutableState.value.copy(selectedScript = finishedScript)
        }

        override fun refresh() = Unit

        override fun select(id: String) {
            selectedId = id
            mutableState.value = mutableState.value.copy(
                selectedScript = availableScripts[id],
            )
        }

        override fun delete(id: String) {
            deletedId = id
            mutableState.value = mutableState.value.copy(selectedScript = null)
        }

        override fun replay(
            script: AutomationScript,
            secrets: Map<String, String>,
        ) {
            replayedScript = script
            replayedSecrets = secrets
        }

        override fun replay(
            script: AutomationScript,
            secrets: Map<String, String>,
            visualAuthorizationProvider: VisualReplayAuthorizationProvider?,
        ) {
            replayedScript = script
            replayedSecrets = secrets
            replayedVisualProvider = visualAuthorizationProvider
        }

        override fun close() {
            closed = true
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class RecordingMainDispatcherRule(
    private val dispatcher: TestDispatcher,
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}
