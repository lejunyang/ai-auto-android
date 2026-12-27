package dev.aiauto.android.automation.recording

/**
 * 功能用途：实现 RecordingRuntime 对应的语义录制、脚本持久化或确定性回放能力。
 */

import android.accessibilityservice.AccessibilityService
import android.hardware.display.DisplayManager
import android.util.SparseArray
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

import dev.aiauto.android.accessibility.model.GlobalAction
import dev.aiauto.android.accessibility.model.UiNodeSnapshot

/** API 30–32 仅在系统确认只有主屏时跳过窗口查询，避免点击关窗后丢失事件。 */
internal fun AccessibilityService.legacyRecordingDisplay(windowId: Int): Int? = runCatching {
    // 没有窗口的副屏也可能产生事件，窗口表的大小不能用来判断是否单屏。
    val displays = getSystemService(DisplayManager::class.java)?.displays
    if (displays?.singleOrNull()?.displayId == Display.DEFAULT_DISPLAY) return Display.DEFAULT_DISPLAY
    recordingDisplayForWindow(windowId, windowsOnAllDisplays)
}.getOrNull()

/** 窗口反查只接受唯一匹配，窗口已关或跨屏重复时不接收。 */
internal fun recordingDisplayForWindow(
    windowId: Int,
    windows: SparseArray<out List<AccessibilityWindowInfo>>,
): Int? {
    if (windowId < 0) return null
    var display: Int? = null
    for (i in 0 until windows.size()) {
        if (windows.valueAt(i).none { it.id == windowId }) continue
        if (display != null) return null
        display = windows.keyAt(i)
    }
    return display?.takeIf { it >= 0 }
}

fun interface RecordingEventSink {
    fun accept(event: RecordingEvent)

    fun acceptGlobalAction(action: GlobalAction) = Unit
}

object RecordingRuntime {
    // 进程内只允许一个活动录制接收器，避免多个页面同时消费同一批无障碍事件。
    @Volatile
    private var binding: Binding? = null

    // 无障碍服务据此只在录制期间订阅内容变化并读取窗口。
    private var observer: ((displayId: Int?) -> Unit)? = null

    private data class Binding(val sink: RecordingEventSink, val displayId: Int)

    fun isListening(): Boolean = binding != null

    fun isListeningOn(displayId: Int): Boolean = binding?.displayId == displayId

    /** 服务可能在录制中途重连，注册时立即告知当前绑定。 */
    @Synchronized
    fun observe(observer: (displayId: Int?) -> Unit) {
        this.observer = observer
        observer(binding?.displayId)
    }

    /** 旧服务实例可能晚于新实例注册才销毁，只解除自己的监听。 */
    @Synchronized
    fun stopObserving(observer: (displayId: Int?) -> Unit) {
        if (this.observer === observer) this.observer = null
    }

    @Synchronized
    fun attach(eventSink: RecordingEventSink, displayId: Int = 0) {
        require(displayId >= 0)
        val current = binding
        check(current == null || (current.sink === eventSink && current.displayId == displayId)) {
            "Another recording event sink is already attached"
        }
        binding = Binding(eventSink, displayId)
        if (current == null) observer?.invoke(displayId)
    }

    @Synchronized
    fun detach(eventSink: RecordingEventSink) {
        if (binding?.sink === eventSink) {
            binding = null
            observer?.invoke(null)
        }
    }

    fun publish(
        event: AccessibilityEvent,
        source: UiNodeSnapshot?,
        displayId: Int,
        receivedAtMs: Long = System.currentTimeMillis(),
    ) {
        val currentSink = binding?.takeIf { it.displayId == displayId }?.sink ?: return
        val mapped = AndroidRecordingEventAdapter.map(event, source, receivedAtMs) ?: return
        currentSink.accept(mapped)
    }

    fun publishGlobalAction(action: GlobalAction) {
        binding?.takeIf { it.displayId == 0 }?.sink?.acceptGlobalAction(action)
    }
}

object AndroidRecordingEventAdapter {
    fun map(
        event: AccessibilityEvent,
        source: UiNodeSnapshot?,
        receivedAtMs: Long = System.currentTimeMillis(),
    ): RecordingEvent? {
        val packageName = event.packageName?.toString()?.takeIf(String::isNotBlank)
            ?: return null
        val type = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> RecordingEventType.CLICK
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> RecordingEventType.LONG_CLICK
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> RecordingEventType.TEXT_CHANGED
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> RecordingEventType.SCROLLED
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            -> RecordingEventType.WINDOW_CHANGED

            else -> return null
        }
        // 敏感输入只保留事件类型和引用所需元数据，原始文本绝不进入录制草稿。
        val sensitive = event.isPassword ||
            source?.state?.password == true ||
            source?.state?.sensitive == true
        return RecordingEvent(
            type = type,
            eventTimeMs = receivedAtMs,
            packageName = packageName,
            source = source,
            text = if (sensitive) null else event.text.lastOrNull()?.toString(),
            sensitive = sensitive,
            scrollDeltaX = event.scrollDeltaX,
            scrollDeltaY = event.scrollDeltaY,
        )
    }
}
