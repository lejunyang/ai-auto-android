package dev.aiauto.android.ui.recording

/**
 * 功能用途：实现 RecordingViewModel 对应的录制、脚本预览、保存与回放交互。
 */

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope

import dev.aiauto.android.automation.recording.AndroidScriptEnvironmentProvider
import dev.aiauto.android.automation.recording.AndroidReplayGateway
import dev.aiauto.android.automation.recording.AutomationScript
import dev.aiauto.android.automation.recording.RecordedStep
import dev.aiauto.android.automation.recording.RecordingController
import dev.aiauto.android.automation.recording.RecordingControllerState
import dev.aiauto.android.automation.recording.RecordingCoordinator
import dev.aiauto.android.automation.recording.RecordingScriptStore
import dev.aiauto.android.automation.recording.RecordingStateMachine
import dev.aiauto.android.automation.recording.RecordingStatus
import dev.aiauto.android.automation.recording.ReplayEngine
import dev.aiauto.android.automation.recording.SecretResolver
import dev.aiauto.android.automation.recording.ScriptEnvironment
import dev.aiauto.android.automation.recording.ScriptEnvironmentProvider
import dev.aiauto.android.automation.recording.replay.visual.AndroidVisualReplayActionExecutor
import dev.aiauto.android.automation.recording.replay.visual.ExplicitVisualReplayExecutor
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationProvider
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

enum class RecordingDestination {
    SESSION,
    DETAIL,
    EDITOR,
}

data class RecordingUiState(
    val destination: RecordingDestination = RecordingDestination.SESSION,
    val recording: RecordingControllerState = RecordingControllerState(),
    val nameInput: String = "",
    val targetPackagesInput: String = "",
    val selectedScriptId: String? = null,
    val secondaryDisplayIds: List<Int> = emptyList(),
    val selectedDisplayId: Int = Display.DEFAULT_DISPLAY,
    val displayUnavailable: Boolean = false,
) {
    val selectedScript: AutomationScript?
        get() = recording.selectedScript?.takeIf { it.id == selectedScriptId }

    val requiredSecretRefs: List<String>
        get() = selectedScript?.let(::requiredSecretRefs).orEmpty()
}

class RecordingViewModel(
    private val coordinator: RecordingCoordinator,
    private val environmentProvider: ScriptEnvironmentProvider,
    private val displayManager: DisplayManager? = null,
    private val captureDisplay: (Display) -> ScriptEnvironment = { error("缺少显示环境") },
) : ViewModel() {
    private val mutableUiState = MutableStateFlow(
        RecordingUiState(recording = coordinator.state.value),
    )
    private var awaitingFinishedScript = false

    val uiState: StateFlow<RecordingUiState> = mutableUiState.asStateFlow()

    // 用户切换到目标应用时录制页会进入后台，关屏监听必须随 ViewModel 而非可见页面存活。
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshDisplays()
        override fun onDisplayChanged(displayId: Int) = refreshDisplays()
        override fun onDisplayRemoved(displayId: Int) {
            coordinator.onDisplayRemoved(displayId)
            refreshDisplays()
        }
    }

    init {
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        refreshDisplays()
        viewModelScope.launch {
            coordinator.state.collect { recordingState ->
                mutableUiState.update { current ->
                    val finishedScript = recordingState.selectedScript
                        ?.takeIf {
                            awaitingFinishedScript &&
                                recordingState.draft.status == RecordingStatus.IDLE &&
                                !recordingState.busy
                        }
                    if (finishedScript != null) {
                        awaitingFinishedScript = false
                    }
                    current.copy(
                        recording = recordingState,
                        destination = if (finishedScript == null) {
                            current.destination
                        } else {
                            RecordingDestination.DETAIL
                        },
                        selectedScriptId = finishedScript?.id ?: current.selectedScriptId,
                    )
                }
            }
        }
    }

    private fun refreshDisplays() {
        // 公开接口只提供应用可见的显示，不能用名称或编号认定 helper 归属。
        val ids = displayManager?.displays.orEmpty()
            .filter { it.displayId > 0 && it.isValid }
            .map { it.displayId }
            .sorted()
        mutableUiState.update {
            it.copy(
                secondaryDisplayIds = ids,
                displayUnavailable = it.displayUnavailable ||
                    (it.selectedDisplayId != 0 && it.selectedDisplayId !in ids),
            )
        }
    }

    fun selectDisplay(displayId: Int) {
        if (coordinator.state.value.draft.status != RecordingStatus.IDLE) return
        // 移除回调可能先于旧控件的点击到达。保留失效的选择，让用户明确改选，避免误录主屏。
        mutableUiState.update {
            it.copy(
                selectedDisplayId = displayId,
                displayUnavailable = displayId != 0 && displayId !in it.secondaryDisplayIds,
            )
        }
    }

    fun openNewRecording() {
        if (coordinator.state.value.draft.status != RecordingStatus.IDLE) return
        awaitingFinishedScript = false
        mutableUiState.update {
            it.copy(
                destination = RecordingDestination.SESSION,
                nameInput = "",
                targetPackagesInput = "",
                selectedScriptId = null,
                selectedDisplayId = Display.DEFAULT_DISPLAY,
                displayUnavailable = false,
            )
        }
    }

    fun updateName(value: String) {
        if (mutableUiState.value.recording.draft.status == RecordingStatus.IDLE) {
            mutableUiState.update { it.copy(nameInput = value.take(MAX_NAME_LENGTH)) }
        }
    }

    fun updateTargetPackages(value: String) {
        if (mutableUiState.value.recording.draft.status == RecordingStatus.IDLE) {
            mutableUiState.update {
                it.copy(targetPackagesInput = value.take(MAX_TARGET_PACKAGES_INPUT_LENGTH))
            }
        }
    }

    fun start() {
        val state = mutableUiState.value
        val name = state.nameInput.trim()
        val targetPackages = parseTargetPackages(state.targetPackagesInput)
        if (name.isEmpty() || targetPackages.isEmpty() || state.displayUnavailable) {
            return
        }
        val displayId = state.selectedDisplayId
        val environment = if (displayId == Display.DEFAULT_DISPLAY) {
            environmentProvider.capture()
        } else {
            // 列表可能已过时。只从指定显示读取录制环境，失效时保留选择，等用户重新指定。
            runCatching {
                val display = checkNotNull(displayManager?.getDisplay(displayId))
                check(display.isValid && display.displayId == displayId)
                captureDisplay(display)
            }.getOrElse {
                mutableUiState.update { it.copy(displayUnavailable = true) }
                return
            }
        }
        coordinator.start(
            name = name,
            targetPackages = targetPackages,
            environment = environment,
            displayId = displayId,
        )
    }

    fun pause() {
        coordinator.pause()
    }

    fun resume() {
        coordinator.resume()
    }

    fun finish() {
        awaitingFinishedScript = true
        coordinator.finish(mutableUiState.value.nameInput)
    }

    /**
     * 功能用途：放弃当前录制草稿并停止底层录制事件接收。
     * 仅清理录制状态、不做页面跳转；是否退出宿主由导航层决定。新架构下从技能页
     * 进入的录制子流程，取消后由 Host 直接 pop 回技能页，不再落回冗余的 LIST。
     */
    fun cancelActiveRecording() {
        awaitingFinishedScript = false
        coordinator.cancelRecording()
    }

    fun openScript(id: String) {
        awaitingFinishedScript = false
        mutableUiState.update {
            it.copy(
                destination = RecordingDestination.DETAIL,
                selectedScriptId = id,
            )
        }
        coordinator.select(id)
    }

    fun replay(
        secretValues: Map<String, String>,
        visualAuthorizationProvider: VisualReplayAuthorizationProvider? = null,
    ) {
        val script = mutableUiState.value.selectedScript ?: return
        val requiredRefs = requiredSecretRefs(script)
        if (!hasRequiredSecrets(requiredRefs, secretValues)) {
            return
        }
        val replaySecrets = requiredRefs.associateWith { alias ->
            requireNotNull(secretValues[alias])
        }
        coordinator.replay(
            script = script,
            secrets = replaySecrets,
            visualAuthorizationProvider = visualAuthorizationProvider,
        )
    }

    /**
     * 功能用途：删除当前选中脚本。只执行数据删除、不做页面跳转，
     * 删除后由导航层 pop 回技能页（技能列表自动刷新，被删脚本消失）。
     */
    fun deleteSelected() {
        val id = mutableUiState.value.selectedScriptId ?: return
        coordinator.delete(id)
    }

    fun openEditor() {
        if (mutableUiState.value.selectedScript != null) {
            mutableUiState.update { it.copy(destination = RecordingDestination.EDITOR) }
        }
    }

    fun closeEditor(scriptId: String) {
        mutableUiState.update {
            it.copy(
                destination = RecordingDestination.DETAIL,
                selectedScriptId = scriptId,
            )
        }
        coordinator.select(scriptId)
    }

    fun openSavedCopy(scriptId: String) {
        openScript(scriptId)
    }

    override fun onCleared() {
        // ViewModel 离开导航栈时必须释放录制 sink 和协程，避免后台继续接收目标 App 事件。
        displayManager?.unregisterDisplayListener(displayListener)
        coordinator.close()
        super.onCleared()
    }

    companion object {
        fun factory(context: Context): ViewModelProvider.Factory {
            val applicationContext = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(RecordingViewModel::class.java))
                    val coordinator = RecordingController(
                        stateMachine = RecordingStateMachine(),
                        store = RecordingScriptStore.from(applicationContext),
                        replayEngine = ReplayEngine(
                            gateway = AndroidReplayGateway(),
                            secretResolver = object : SecretResolver {
                                override fun resolve(alias: String): String? = null
                            },
                            explicitVisualReplay = ExplicitVisualReplayExecutor(
                                authorizations = VisualReplayAuthorizationRegistry(),
                                actions = AndroidVisualReplayActionExecutor,
                            ),
                        ),
                    )
                    return RecordingViewModel(
                        coordinator = coordinator,
                        environmentProvider = AndroidScriptEnvironmentProvider(applicationContext),
                        displayManager = applicationContext.getSystemService(DisplayManager::class.java),
                        captureDisplay = { display ->
                            val window = applicationContext.createDisplayContext(display)
                                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
                            AndroidScriptEnvironmentProvider(window).capture()
                        },
                    ) as T
                }
            }
        }

        private const val MAX_NAME_LENGTH = 128
        private const val MAX_TARGET_PACKAGES_INPUT_LENGTH = 4_000
    }
}

/** 停用的步骤不会执行，不能要求用户为它输入密钥。 */
internal fun requiredSecretRefs(script: AutomationScript): List<String> =
    script.steps.filter(RecordedStep::enabled).mapNotNull { step ->
        step.action.params["secretRef"]?.jsonPrimitive?.contentOrNull
    }.distinct()

internal fun hasRequiredSecrets(
    requiredRefs: List<String>,
    secretValues: Map<String, String>,
): Boolean = requiredRefs.all { alias ->
    secretValues[alias]?.isNotBlank() == true
}

private fun parseTargetPackages(value: String): Set<String> =
    value.split(TARGET_PACKAGE_SEPARATOR)
        .map(String::trim)
        .filter(String::isNotEmpty)
        .toSet()

private val TARGET_PACKAGE_SEPARATOR = Regex("[\\s,]+")
