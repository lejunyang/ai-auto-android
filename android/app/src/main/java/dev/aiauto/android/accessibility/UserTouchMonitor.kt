package dev.aiauto.android.accessibility

/**
 * 功能用途：实现 UserTouchMonitor 对应的无障碍观察、截图、动作或用户触摸安全控制。
 */

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.snapshot.recycleSafely

internal data class TouchMonitoringConfiguration(
    val eventTypes: Int,
    val flags: Int,
    val motionEventSources: Int,
)

internal data class AutomationNodeIdentity(
    val packageName: String,
    val windowId: Int,
    val uniqueId: String?,
    val nodeIdentityHash: Int,
    val resourceId: String?,
    val className: String?,
    val bounds: UiBounds,
    val displayId: Int = 0,
) {
    fun isStrong(): Boolean =
        !uniqueId.isNullOrBlank() ||
            nodeIdentityHash != 0

    fun matches(other: AutomationNodeIdentity): Boolean {
        if (displayId != other.displayId || packageName != other.packageName || windowId != other.windowId) {
            return false
        }
        if (uniqueId != null || other.uniqueId != null) {
            return uniqueId != null && uniqueId == other.uniqueId
        }
        return nodeIdentityHash == other.nodeIdentityHash &&
            resourceId == other.resourceId &&
            className == other.className &&
            bounds == other.bounds
    }
}

internal data class LegacyInteractionSignal(
    val eventType: Int,
    val packageName: String,
    val eventTimeMs: Long,
    val sourceIdentity: AutomationNodeIdentity?,
    // 关窗后可能仍有事件显示编号，但已经没有可匹配自动动作的节点。
    val displayId: Int = sourceIdentity?.displayId ?: Display.DEFAULT_DISPLAY,
)

internal data class AutomationActionToken(
    val value: Long,
)

internal class UserTouchMonitor(
    private val notifyUserTouch: (String, Int) -> Boolean,
    private val currentSessionId: (String) -> Long? = { null },
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val nowMs: () -> Long = SystemClock::uptimeMillis,
) {
    private var expectedAction: ExpectedAutomationAction? = null
    private var nextToken = 1L

    fun configuration(
        eventTypes: Int,
        flags: Int,
        motionEventSources: Int,
    ): TouchMonitoringConfiguration = TouchMonitoringConfiguration(
        // 只观察普通 View 语义事件；触摸探索和原始 MotionEvent 会改变部分设备的正常触控语义。
        eventTypes = eventTypes or LEGACY_INTERACTION_EVENTS,
        flags = flags and
            AccessibilityServiceInfo.FLAG_SEND_MOTION_EVENTS.inv() and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv(),
        motionEventSources = 0,
    )

    @Synchronized
    fun armAutomationAction(
        sourceIdentity: AutomationNodeIdentity,
        eventBudgets: Map<Int, Int>,
        timeoutMs: Long = EXPECTED_EVENT_TIMEOUT_MS,
        allowScrollRenewal: Boolean = false,
    ): AutomationActionToken? {
        if (
            !sourceIdentity.isStrong() ||
            timeoutMs <= 0L
        ) {
            return null
        }
        clearExpiredActionLocked()
        val monitoredBudgets = eventBudgets
            .filterKeys { it in LEGACY_INTERACTION_EVENT_TYPES }
            .filterValues { it > 0 }
        if (monitoredBudgets.isEmpty()) {
            return null
        }
        val session = currentSessionId(sourceIdentity.packageName)
        // SCROLLED 预算是上限，列表每轮可能只发一次。仅同一会话、同屏同节点的连续滚动
        // 可以替换已提交的剩余额度；新令牌不继承旧预算，也不能抢占仍在执行的动作。
        expectedAction?.let { previous ->
            if (!allowScrollRenewal || previous.lifecycle != AutomationActionLifecycle.COMMITTED ||
                previous.sessionId != session || !previous.sourceIdentity.matches(sourceIdentity) ||
                monitoredBudgets.keys.singleOrNull() != AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                previous.remainingEventBudgets.keys.singleOrNull() != AccessibilityEvent.TYPE_VIEW_SCROLLED
            ) return null
        }
        val startedAtMs = nowMs()
        val token = AutomationActionToken(nextToken++)
        expectedAction = ExpectedAutomationAction(
            token = token,
            sourceIdentity = sourceIdentity,
            sessionId = session,
            remainingEventBudgets = monitoredBudgets.toMutableMap(),
            startedAtMs = startedAtMs,
            expiresAtMs = startedAtMs + timeoutMs,
        )
        return token
    }

    fun runAttributedAction(
        source: AccessibilityNodeInfo,
        eventBudgets: Map<Int, Int>,
        timeoutMs: Long = EXPECTED_EVENT_TIMEOUT_MS,
        displayId: Int? = null,
        action: () -> Boolean,
    ): Boolean {
        val identity = source.toAutomationNodeIdentity(displayId) ?: return false
        val token = armAutomationAction(identity, eventBudgets, timeoutMs, allowScrollRenewal = displayId != null)
            ?: return false
        return try {
            action().also { accepted ->
                if (accepted) {
                    commitAutomationAction(token)
                } else {
                    abortAutomationAction(token)
                }
            }
        } catch (error: RuntimeException) {
            abortAutomationAction(token)
            throw error
        }
    }

    fun requiresStrictAttribution(): Boolean = true

    /** 只观察原有归因期限，不提前释放或接管其他动作的事件预算。 */
    @Synchronized
    internal fun hasPendingAction(): Boolean =
        expectedAction?.let { nowMs() <= it.expiresAtMs } == true

    /**
     * 判断给定事件预算里是否有本监视器真正会观察的事件类型。
     *
     * 调用方必须先问这一句再决定走不走归因路径。原因是 armAutomationAction
     * 会把预算过滤到 LEGACY_INTERACTION_EVENT_TYPES，过滤后为空时返回 null，
     * 于是 runAttributedAction 返回 false——动作根本不会被执行。
     *
     * 而「预算非空但无一项可监听」是常见情况：例如 SET_SELECTION 只产生
     * TYPE_VIEW_TEXT_SELECTION_CHANGED，缩放只在 View 内部生效不发语义事件。
     * 这类动作应直接执行，而不是被误判成归因失败。
     */
    fun hasMonitorableBudget(eventBudgets: Map<Int, Int>): Boolean =
        eventBudgets.any { (type, budget) ->
            type in LEGACY_INTERACTION_EVENT_TYPES && budget > 0
        }

    @Synchronized
    fun commitAutomationAction(token: AutomationActionToken): Boolean {
        val expected = expectedAction?.takeIf { it.token == token } ?: return false
        expected.lifecycle = AutomationActionLifecycle.COMMITTED
        expected.pendingSignals.forEach(expected::consume)
        expected.pendingSignals.clear()
        if (expected.remainingEventBudgets.isEmpty()) {
            expectedAction = null
        }
        return true
    }

    fun abortAutomationAction(token: AutomationActionToken): Boolean {
        val pending = synchronized(this) {
            val expected = expectedAction?.takeIf { it.token == token } ?: return false
            expectedAction = null
            expected.pendingSignals.firstOrNull()
        }
        if (pending != null) {
            notifyUserTouch(pending.packageName, pending.displayId)
        }
        return true
    }

    @Synchronized
    fun clearAutomationActions() {
        expectedAction = null
    }

    fun onAccessibilityEvent(event: AccessibilityEvent): Boolean {
        val packageName = event.packageName?.toString()
        if (packageName.isNullOrBlank() || event.eventType !in monitoredEventTypes()) {
            return false
        }
        val source = event.source
        val signal = try {
            // API 33 起优先采用事件里的显示编号，关窗后仍可识别原显示。
            val eventDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                sdkInt >= Build.VERSION_CODES.TIRAMISU
            ) {
                event.displayId.takeIf { it >= 0 }
            } else {
                null
            }
            val displayId = eventDisplay ?: source.sourceDisplayOrDefault()
            LegacyInteractionSignal(
                eventType = event.eventType,
                packageName = packageName,
                eventTimeMs = event.eventTime,
                sourceIdentity = source?.toAutomationNodeIdentity(displayId),
                displayId = displayId,
            )
        } finally {
            source?.recycleSafely()
        }
        return onLegacyInteraction(signal)
    }

    fun onLegacyInteraction(signal: LegacyInteractionSignal): Boolean {
        // 会话、显示、窗口、节点身份、事件预算和生命周期必须全部匹配。
        val automationEvent = synchronized(this) {
            clearExpiredActionLocked()
            val expected = expectedAction
            if (
                expected == null ||
                !expected.matches(signal, currentSessionId(signal.packageName))
            ) {
                // 同包另一屏的操作不能抢走当前动作的触摸预算。锁内只清理刚检查过的动作。
                if (expected?.sourceIdentity?.displayId == signal.displayId) expectedAction = null
                false
            } else {
                when (expected.lifecycle) {
                    AutomationActionLifecycle.ARMED -> expected.pendingSignals += signal
                    AutomationActionLifecycle.COMMITTED -> {
                        expected.consume(signal)
                        if (expected.remainingEventBudgets.isEmpty()) {
                            expectedAction = null
                        }
                    }
                }
                true
            }
        }
        if (automationEvent) {
            return false
        }
        return notifyUserTouch(signal.packageName, signal.displayId)
    }

    // 未知来源沿用主屏规则，不能凭包名或窗口编号判成某个虚拟屏。
    private fun AccessibilityNodeInfo?.sourceDisplayOrDefault(): Int =
        this?.window?.displayId?.takeIf { it >= 0 } ?: Display.DEFAULT_DISPLAY

    private fun AccessibilityNodeInfo.toAutomationNodeIdentity(displayId: Int?): AutomationNodeIdentity? {
        val packageName = packageName?.toString()?.takeIf(String::isNotBlank) ?: return null
        val screenBounds = Rect()
        getBoundsInScreen(screenBounds)
        return AutomationNodeIdentity(
            displayId = displayId ?: sourceDisplayOrDefault(),
            packageName = packageName,
            windowId = windowId,
            uniqueId = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                sdkInt >= Build.VERSION_CODES.TIRAMISU
            ) {
                uniqueId
            } else {
                null
            },
            nodeIdentityHash = hashCode(),
            resourceId = viewIdResourceName,
            className = className?.toString(),
            bounds = UiBounds(
                left = screenBounds.left,
                top = screenBounds.top,
                right = screenBounds.right,
                bottom = screenBounds.bottom,
            ),
        )
    }

    private fun monitoredEventTypes(): Set<Int> = LEGACY_INTERACTION_EVENT_TYPES

    @Synchronized
    private fun clearExpiredActionLocked() {
        if (expectedAction?.expiresAtMs?.let { it < nowMs() } == true) {
            expectedAction = null
        }
    }

    private data class ExpectedAutomationAction(
        val token: AutomationActionToken,
        val sourceIdentity: AutomationNodeIdentity,
        val sessionId: Long?,
        val remainingEventBudgets: MutableMap<Int, Int>,
        val startedAtMs: Long,
        val expiresAtMs: Long,
        var lifecycle: AutomationActionLifecycle = AutomationActionLifecycle.ARMED,
        val pendingSignals: MutableList<LegacyInteractionSignal> = mutableListOf(),
    ) {
        fun matches(signal: LegacyInteractionSignal, currentSessionId: Long?): Boolean =
            sessionId == currentSessionId &&
                signal.displayId == sourceIdentity.displayId &&
                signal.eventType in remainingEventBudgets &&
                signal.eventTimeMs in startedAtMs..expiresAtMs &&
                signal.sourceIdentity?.let(sourceIdentity::matches) == true

        fun consume(signal: LegacyInteractionSignal) {
            val remaining = remainingEventBudgets[signal.eventType] ?: return
            if (remaining <= 1) {
                remainingEventBudgets.remove(signal.eventType)
            } else {
                remainingEventBudgets[signal.eventType] = remaining - 1
            }
        }
    }

    private enum class AutomationActionLifecycle {
        ARMED,
        COMMITTED,
    }

    private companion object {
        const val EXPECTED_EVENT_TIMEOUT_MS = 1_000L
        val LEGACY_INTERACTION_EVENT_TYPES = setOf(
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
        )
        val LEGACY_INTERACTION_EVENTS = LEGACY_INTERACTION_EVENT_TYPES
            .fold(0) { result, eventType -> result or eventType }
    }
}
