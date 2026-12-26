package dev.aiauto.android.automation.recording

/**
 * 功能用途：实现 RecordingController 对应的语义录制、脚本持久化或确定性回放能力。
 */

import java.io.Closeable

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import dev.aiauto.android.accessibility.model.GlobalAction
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationProvider

data class RecordingControllerState(
    val draft: RecordingDraft = RecordingDraft(),
    val scripts: List<AutomationScriptSummary> = emptyList(),
    val selectedScript: AutomationScript? = null,
    val replayReport: ReplayReport? = null,
    val busy: Boolean = false,
    val errorMessage: String? = null,
    val displayRemoved: Boolean = false,
)

interface RecordingCoordinator : Closeable {
    val state: StateFlow<RecordingControllerState>

    fun start(
        name: String,
        targetPackages: Set<String>,
        environment: ScriptEnvironment,
    )

    /** 旧协调器只能处理主屏，显式副屏不能被静默忽略。 */
    fun start(
        name: String,
        targetPackages: Set<String>,
        environment: ScriptEnvironment,
        displayId: Int,
    ) {
        require(displayId == 0)
        start(name, targetPackages, environment)
    }

    fun onDisplayRemoved(displayId: Int) = Unit

    fun pause()

    fun resume()

    fun cancelRecording()

    fun finish(name: String)

    fun refresh()

    fun select(id: String)

    fun delete(id: String)

    fun replay(
        script: AutomationScript = requireNotNull(state.value.selectedScript),
        secrets: Map<String, String> = emptyMap(),
    )

    fun replay(
        script: AutomationScript,
        secrets: Map<String, String>,
        visualAuthorizationProvider: VisualReplayAuthorizationProvider? = null,
    ) {
        replay(script, secrets)
    }
}

class RecordingController(
    private val stateMachine: RecordingStateMachine,
    private val store: RecordingScriptStore,
    private val replayEngine: ReplayEngine,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : RecordingCoordinator, RecordingEventSink {
    private val mutableState = MutableStateFlow(RecordingControllerState())
    override val state: StateFlow<RecordingControllerState> = mutableState.asStateFlow()
    // 编号只在当前录制期间有效，不进入草稿、脚本或导出内容。
    private var recordingDisplayId = 0

    init {
        refresh()
    }

    override fun start(
        name: String,
        targetPackages: Set<String>,
        environment: ScriptEnvironment,
    ) = start(name, targetPackages, environment, displayId = 0)

    override fun start(
        name: String,
        targetPackages: Set<String>,
        environment: ScriptEnvironment,
        displayId: Int,
    ) {
        runCatching {
            require(displayId >= 0)
            val draft = stateMachine.start(name, targetPackages, environment)
            try {
                RecordingRuntime.attach(this, displayId)
            } catch (error: IllegalStateException) {
                stateMachine.cancel()
                throw error
            }
            recordingDisplayId = displayId
            mutableState.value = mutableState.value.copy(
                draft = draft,
                displayRemoved = false,
                replayReport = null,
                errorMessage = null,
            )
        }.onFailure(::showError)
    }

    /** 关屏后立即解绑。借用暂停态保留保存和取消入口，禁止向新建显示续录。 */
    override fun onDisplayRemoved(displayId: Int) {
        if (displayId != recordingDisplayId) return
        val draft = stateMachine.current()
        if (draft.status == RecordingStatus.IDLE) return
        RecordingRuntime.detach(this)
        mutableState.value = mutableState.value.copy(
            draft = if (draft.status == RecordingStatus.RECORDING) stateMachine.pause() else draft,
            displayRemoved = true,
        )
    }

    override fun pause() = updateDraft(stateMachine::pause)

    override fun resume() {
        if (!mutableState.value.displayRemoved) updateDraft(stateMachine::resume)
    }

    override fun cancelRecording() {
        RecordingRuntime.detach(this)
        updateDraft(stateMachine::cancel)
    }

    override fun finish(name: String) {
        runCatching {
            val script = stateMachine.finish(name)
            RecordingRuntime.detach(this)
            script
        }.onSuccess { script ->
            scope.launch {
                setBusy(true)
                runCatching {
                    withContext(dispatcher) { store.save(script) }
                }.onSuccess {
                    mutableState.value = mutableState.value.copy(
                        draft = stateMachine.current(),
                        displayRemoved = false,
                        selectedScript = script,
                        scripts = withContext(dispatcher) { store.list() },
                        busy = false,
                        errorMessage = null,
                    )
                }.onFailure {
                    setBusy(false)
                    showError(it)
                }
            }
        }.onFailure(::showError)
    }

    override fun refresh() {
        scope.launch {
            setBusy(true)
            runCatching { withContext(dispatcher) { store.list() } }
                .onSuccess { scripts ->
                    mutableState.value = mutableState.value.copy(
                        scripts = scripts,
                        busy = false,
                        errorMessage = null,
                    )
                }
                .onFailure {
                    setBusy(false)
                    showError(it)
                }
        }
    }

    override fun select(id: String) {
        scope.launch {
            setBusy(true)
            runCatching { withContext(dispatcher) { store.get(id) } }
                .onSuccess { script ->
                    mutableState.value = mutableState.value.copy(
                        selectedScript = script,
                        replayReport = null,
                        busy = false,
                        errorMessage = null,
                    )
                }
                .onFailure {
                    setBusy(false)
                    showError(it)
                }
        }
    }

    override fun delete(id: String) {
        scope.launch {
            setBusy(true)
            runCatching {
                withContext(dispatcher) {
                    store.delete(id)
                    store.list()
                }
            }.onSuccess { scripts ->
                mutableState.value = mutableState.value.copy(
                    scripts = scripts,
                    selectedScript = mutableState.value.selectedScript
                        ?.takeUnless { it.id == id },
                    replayReport = null,
                    busy = false,
                    errorMessage = null,
                )
            }.onFailure {
                setBusy(false)
                showError(it)
            }
        }
    }

    override fun replay(
        script: AutomationScript,
        secrets: Map<String, String>,
    ) {
        replay(script, secrets, visualAuthorizationProvider = null)
    }

    override fun replay(
        script: AutomationScript,
        secrets: Map<String, String>,
        visualAuthorizationProvider: VisualReplayAuthorizationProvider?,
    ) {
        scope.launch {
            setBusy(true)
            runCatching {
                withContext(dispatcher) {
                    replayEngine.replay(script, secrets, visualAuthorizationProvider)
                }
            }
                .onSuccess { report ->
                    mutableState.value = mutableState.value.copy(
                        replayReport = report,
                        busy = false,
                        errorMessage = report.steps.lastOrNull()?.message
                            ?.takeUnless { report.succeeded },
                    )
                }
                .onFailure {
                    setBusy(false)
                    showError(it)
                }
        }
    }

    override fun accept(event: RecordingEvent) {
        val draft = stateMachine.accept(event)
        mutableState.value = mutableState.value.copy(draft = draft)
    }

    override fun acceptGlobalAction(action: GlobalAction) {
        val draft = stateMachine.recordGlobalAction(action)
        mutableState.value = mutableState.value.copy(draft = draft)
    }

    override fun close() {
        RecordingRuntime.detach(this)
        scope.cancel()
    }

    private fun updateDraft(operation: () -> RecordingDraft) {
        runCatching(operation)
            .onSuccess { draft ->
                mutableState.value = mutableState.value.copy(
                    draft = draft,
                    displayRemoved = false,
                    errorMessage = null,
                )
            }
            .onFailure(::showError)
    }

    private fun setBusy(busy: Boolean) {
        mutableState.value = mutableState.value.copy(busy = busy)
    }

    private fun showError(error: Throwable) {
        mutableState.value = mutableState.value.copy(
            errorMessage = error.message ?: "Recording operation failed",
        )
    }
}
