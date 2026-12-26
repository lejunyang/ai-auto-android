package dev.aiauto.android.ui.displayhost

/**
 * 功能用途：管理“虚拟屏服务”页的状态，按 Shizuku 可用性查询 helper，并串行执行启动与停止。
 */

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.aiauto.android.displayhost.DisplayHostPort
import dev.aiauto.android.displayhost.DisplayHostReport
import dev.aiauto.android.displayhost.IDisplayHost
import dev.aiauto.android.displayhost.ShizukuAvailability
import dev.aiauto.android.displayhost.ShizukuDisplayHost
import dev.aiauto.android.displayhost.ShizukuRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** report 为空表示还没有读到 helper 状态；failure 是连接 Shizuku 服务本身失败的原因。 */
data class DisplayHostUiState(
    val availability: ShizukuAvailability,
    val busy: Boolean = false,
    val report: DisplayHostReport? = null,
    val failure: String? = null,
)

class DisplayHostViewModel(private val port: DisplayHostPort) : ViewModel() {
    private val mutableState = MutableStateFlow(DisplayHostUiState(ShizukuRules.availability(port.facts())))
    val state: StateFlow<DisplayHostUiState> = mutableState.asStateFlow()
    private val observation = port.observe(::onAvailabilityChanged)

    init {
        if (state.value.availability == ShizukuAvailability.READY) refresh()
    }

    /** 从系统设置或 Shizuku 返回时重新探测；授权可能在别处被撤销。 */
    fun refresh() {
        updateAvailability()
        run(IDisplayHost::status)
    }

    fun start() = run(IDisplayHost::start)

    fun stop() = run(IDisplayHost::stop)

    fun requestPermission() {
        updateAvailability()
        if (state.value.availability == ShizukuAvailability.NEEDS_PERMISSION) port.requestPermission()
    }

    private fun onAvailabilityChanged() {
        val before = state.value.availability
        updateAvailability()
        if (state.value.availability == ShizukuAvailability.READY && before != ShizukuAvailability.READY) refresh()
    }

    private fun updateAvailability() {
        val availability = ShizukuRules.availability(port.facts())
        mutableState.update {
            // 前提失效后旧的 helper 状态不再可信，一并清掉，按钮随之不可用。
            if (availability == ShizukuAvailability.READY) it.copy(availability = availability)
            else DisplayHostUiState(availability, busy = it.busy)
        }
    }

    private fun run(operation: (IDisplayHost) -> String) {
        while (true) {
            val current = state.value
            if (current.busy || current.availability != ShizukuAvailability.READY) return
            if (mutableState.compareAndSet(current, current.copy(busy = true, failure = null))) break
        }
        viewModelScope.launch {
            val outcome = try {
                Result.success(port.call(operation))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            mutableState.update {
                if (it.availability != ShizukuAvailability.READY) it.copy(busy = false)
                else it.copy(
                    busy = false,
                    report = outcome.getOrNull(),
                    failure = outcome.exceptionOrNull()?.let { error -> error.message ?: error.javaClass.simpleName },
                )
            }
            updateAvailability()
        }
    }

    override fun onCleared() {
        observation.close()
        port.release()
    }

    companion object {
        fun factory(context: Context): ViewModelProvider.Factory {
            val application = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    DisplayHostViewModel(ShizukuDisplayHost(application)) as T
            }
        }
    }
}
