package dev.aiauto.android.automation.session

/** 功能用途：约束副屏会话的可用操作、同屏窗口过渡和用户可见的停机原因。 */

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import dev.aiauto.android.accessibility.AccessibilityRuntime
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.bridge.BridgeErrorCode
import dev.aiauto.android.bridge.BridgeException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal const val WINDOW_TRANSITION_MS = 2_000L
internal const val WINDOW_POLL_MS = 100L
internal const val LOCKED_MESSAGE = "手机已锁屏或熄屏，会话已停止。"

internal class SessionDisplayStopped(val reason: String) : IllegalStateException(reason)

internal fun targetAbsent(id: Int) =
    SessionDisplayStopped("目标应用不在显示 $id 上，会话已停止。请先在电脑上把应用打开到这块屏。")

internal fun displayClosed(id: Int) = SessionDisplayStopped("显示 $id 已关闭，会话已停止。")

/** 主屏只读取电源状态，应用内容始终来自用户所选副屏。 */
internal fun Context.checkSessionDisplay(id: Int) {
    if (id == 0) return
    val manager = getSystemService(DisplayManager::class.java)
    val target = manager?.getDisplay(id)?.takeIf { it.isValid } ?: throw displayClosed(id)
    if (target.flags and Display.FLAG_PRESENTATION == 0 || target.flags and Display.FLAG_PRIVATE != 0) {
        throw SessionDisplayStopped("显示 $id 已不可用，请返回首页重新选择。")
    }
    // 独立电源组能让整机在主屏熄灭时仍报告 Awake，且可能不发送 SCREEN_OFF。
    val keyguard = getSystemService(KeyguardManager::class.java)
    if (manager.getDisplay(Display.DEFAULT_DISPLAY)?.state != Display.STATE_ON ||
        keyguard?.isDeviceLocked != false || keyguard.isKeyguardLocked
    ) throw SessionDisplayStopped(LOCKED_MESSAGE)
}

/** 仅表示能力边界，允许的动作仍须经原有参数与风险校验。 */
internal fun requireSessionCapability(type: String) {
    val message = when (type) {
        "app.launch" -> "请先在电脑上把应用打开到这块屏，手机无法在这里启动应用。"
        "ui.back", "ui.home", "ui.recents", "ui.notifications", "ui.quickSettings",
        "ui.lockScreen", "ui.powerDialog", "ui.dismissNotificationShade" -> "这块屏不支持全局操作，请使用应用内的按钮。"
        else -> return
    }
    throw SessionFailureException(message, BridgeException(BridgeErrorCode.CAPABILITY_UNAVAILABLE, message))
}

internal fun displayFailure(code: AccessibilityErrorCode, id: Int): Exception = when (code) {
    AccessibilityErrorCode.DISPLAY_NOT_FOUND -> displayClosed(id)
    AccessibilityErrorCode.DEVICE_LOCKED -> SessionDisplayStopped(LOCKED_MESSAGE)
    AccessibilityErrorCode.WINDOW_UNAVAILABLE, AccessibilityErrorCode.PACKAGE_NOT_ALLOWED -> targetAbsent(id)
    else -> SessionFailureException("无法读取显示 $id 上的目标应用，请检查无障碍服务和应用授权。")
}

/** 同屏语义观察和截图复核都只允许空窗、应用过渡重读。 */
internal fun AccessibilityErrorCode.isWindowTransition() =
    this == AccessibilityErrorCode.WINDOW_UNAVAILABLE || this == AccessibilityErrorCode.PACKAGE_NOT_ALLOWED

internal fun AccessibilityResult<UiNodeSnapshot>.sessionWindow(id: Int, targetPackage: String): UiNodeSnapshot? =
    when (this) {
        is AccessibilityResult.Success -> value.takeIf { it.packageName == targetPackage }
        is AccessibilityResult.Failure -> if (error.code.isWindowTransition()) null else throw displayFailure(error.code, id)
    }

/** 关窗、跳页时可短暂没有窗口。只重读目标屏，绝不重发刚才的动作。 */
internal suspend fun awaitSessionWindow(
    request: SessionRequest,
    beforeAction: Boolean,
    checkDisplay: (Int) -> Unit,
): UiNodeSnapshot {
    val id = request.displayId
    require(id > 0)
    var waitingForTouch = false
    return withTimeoutOrNull(WINDOW_TRANSITION_MS) {
        var ready: UiNodeSnapshot? = null
        while (ready == null) {
            checkDisplay(id)
            val root = AccessibilityRuntime.snapshotOnDisplay(id).sessionWindow(id, request.targetPackage)
            waitingForTouch = root != null && beforeAction && AccessibilityRuntime.hasPendingAction()
            if (root != null && !waitingForTouch) ready = root else delay(WINDOW_POLL_MS)
        }
        ready
    } ?: if (waitingForTouch) {
        throw SessionFailureException("上一步操作尚未确认，未执行下一步。")
    } else {
        throw targetAbsent(id)
    }
}
