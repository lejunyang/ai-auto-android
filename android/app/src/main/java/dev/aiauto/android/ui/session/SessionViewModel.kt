package dev.aiauto.android.ui.session

/**
 * 功能用途：实现 AI 自动化会话的状态展示、确认、暂停与停止交互。
 *
 * 架构边界：
 * - ViewModel 仅为 UI 展示层：订阅 SessionCoordinator.sessionState，通过 command 端口操作。
 * - 不创建/启动/停止 engine，不写历史（由 SessionCoordinator 作为唯一 owner 负责）。
 * - onCleared 只取消自己的 collection Job，不停止会话（显式用户 stop 才停）。
 * - Activity 销毁/配置变更/返回界面后，重新订阅同一 coordinator 即可恢复状态。
 */

import android.content.Context
import android.hardware.display.DisplayManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope

import dev.aiauto.android.automation.session.AutomationSessionState
import dev.aiauto.android.automation.session.coordinator.SessionRuntime
import dev.aiauto.android.automation.session.service.AutomationSessionService
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SessionUiState(
    val taskInput: String = "",
    val targetPackageInput: String = "",
    val screenshotsAllowed: Boolean = false,
    val availableTargetPackages: List<String> = emptyList(),
    val session: AutomationSessionState = AutomationSessionState(),
    val setupError: String? = null,
    val displayId: Int = 0,
    val displayUnavailable: Boolean = false,
)

class SessionViewModel(
    private val appContext: Context,
    private val availablePackages: List<String>,
    displayId: Int = 0,
) : ViewModel() {
    private val mutableUiState = MutableStateFlow(
        SessionUiState(
            availableTargetPackages = availablePackages,
            targetPackageInput = availablePackages.firstOrNull().orEmpty(),
            displayId = displayId,
        ),
    )
    private var stateCollectionJob: Job? = null

    val uiState: StateFlow<SessionUiState> = mutableUiState.asStateFlow()

    fun updateTask(value: String) {
        if (!mutableUiState.value.session.isRunning) {
            mutableUiState.value = mutableUiState.value.copy(
                taskInput = value.take(MAX_TASK_LENGTH),
                setupError = null,
            )
        }
    }

    fun updateTargetPackage(value: String) {
        if (!mutableUiState.value.session.isRunning) {
            mutableUiState.value = mutableUiState.value.copy(
                targetPackageInput = value.take(MAX_PACKAGE_LENGTH),
                setupError = null,
            )
        }
    }

    fun updateScreenshotsAllowed(value: Boolean) {
        if (!mutableUiState.value.session.isRunning) {
            mutableUiState.value = mutableUiState.value.copy(
                screenshotsAllowed = value,
                setupError = null,
            )
        }
    }

    /**
     * 启动会话：通过前台 Service 传递完整 SessionRequest。
     * Service 作为薄壳调用 SessionCoordinator.start()，coordinator 是唯一 runtime owner。
     * 启动后订阅 coordinator.sessionState 同步 UI。
     */
    fun start() {
        val state = mutableUiState.value
        if (state.session.isRunning || state.displayUnavailable) {
            return
        }
        val task = state.taskInput.trim()
        val targetPackage = state.targetPackageInput.trim()
        if (task.isEmpty() || targetPackage.isEmpty()) {
            mutableUiState.value = state.copy(
                setupError = "Enter a task and select an authorized target package.",
            )
            return
        }

        // 从首页进入表单后屏幕仍可能失效。开始和重试都复查，失效后须返回首页主动重选。
        if (state.displayId != 0 &&
            state.displayId !in appContext.getSystemService(DisplayManager::class.java).sessionDisplayIds()
        ) {
            mutableUiState.value = state.copy(displayUnavailable = true)
            return
        }

        val coordinator = SessionRuntime.getCoordinator()
        if (coordinator == null) {
            mutableUiState.value = state.copy(
                setupError = "Session runtime is not initialized.",
            )
            return
        }

        // 显示与授权来自同一份表单，运行期间不跟随首页变化。
        AutomationSessionService.start(
            context = appContext,
            task = task,
            targetPackage = targetPackage,
            screenshotsAllowed = state.screenshotsAllowed,
            displayId = state.displayId,
        )

        // 订阅 coordinator.sessionState，同步 UI 状态。
        subscribeToCoordinator()
    }

    /** 订阅 coordinator.sessionState，Activity 恢复时也可调用重新订阅。 */
    fun subscribeToCoordinator() {
        val coordinator = SessionRuntime.getCoordinator() ?: return
        stateCollectionJob?.cancel()
        stateCollectionJob = viewModelScope.launch {
            coordinator.sessionState.collect { sessionState ->
                mutableUiState.value = mutableUiState.value.copy(
                    session = sessionState,
                    setupError = null,
                )
            }
        }
    }

    fun pause() {
        SessionRuntime.getCoordinator()?.pause()
    }

    fun resume() {
        SessionRuntime.getCoordinator()?.resume()
    }

    fun confirm(confirmationId: Int, approved: Boolean) {
        SessionRuntime.getCoordinator()?.confirm(confirmationId, approved)
    }

    fun stop() {
        // 用户显式 stop：通过 Service 发送 ACTION_STOP，Service 路由到 coordinator.stop()。
        AutomationSessionService.stop(appContext)
    }

    /**
     * ViewModel 销毁时只取消自己的订阅，不停止会话。
     * 后台会话由 Service/coordinator 持有，Activity 销毁不影响运行。
     */
    override fun onCleared() {
        stateCollectionJob?.cancel()
        stateCollectionJob = null
        super.onCleared()
    }

    companion object {
        fun factory(
            appContext: Context,
            availablePackages: List<String>,
            displayId: Int = 0,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(SessionViewModel::class.java))
                    return SessionViewModel(appContext, availablePackages, displayId) as T
                }
            }

        internal const val MAX_TASK_LENGTH = 4_000
        internal const val MAX_PACKAGE_LENGTH = 255
    }
}
