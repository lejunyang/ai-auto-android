package dev.aiauto.android.accessibility.snapshot

/**
 * 功能用途：提供按显示编号读取窗口并按白名单挑选窗口快照的逻辑，供虚拟屏语义快照使用；挑选部分是纯逻辑，便于 JVM 单测。
 */

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityWindowInfo
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.UiWindowSnapshot

/** 系统界面包：状态栏、导航栏等，不属于任何目标应用，不返回。 */
internal const val SYSTEM_UI_PACKAGE = "com.android.systemui"

/**
 * 取某个显示上的平台窗口列表（App minSdk 30，getWindowsOnAllDisplays 总是可用）；没有该屏时返回空表。
 *
 * 文本插入与语义快照共用这一处，保证两者看到的是同一份窗口表。
 */
internal fun AccessibilityService.windowsOnDisplay(displayId: Int): List<AccessibilityWindowInfo> =
    runCatching { windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()

/**
 * 从某屏的全部窗口快照中挑出目标包白名单内的窗口，按 layer 降序、同层活动窗口在前。
 *
 * 一个窗口都没有时返回可重试的 WINDOW_UNAVAILABLE（常见于屏刚建好或主屏息屏）；
 * 有窗口但都不在白名单内时返回 PACKAGE_NOT_ALLOWED，不把非白名单内容带出。
 */
internal fun selectDisplayWindows(
    windows: List<UiWindowSnapshot>,
    allowedPackages: Set<String>,
): AccessibilityResult<List<UiWindowSnapshot>> {
    val candidates = windows.filter { it.root.packageName != SYSTEM_UI_PACKAGE }
    if (candidates.isEmpty()) {
        return AccessibilityResult.Failure(
            code = AccessibilityErrorCode.WINDOW_UNAVAILABLE,
            message = "No accessibility window is visible on the requested display",
            retryable = true,
        )
    }
    val allowed = candidates.filter { it.root.packageName in allowedPackages }
    if (allowed.isEmpty()) {
        return AccessibilityResult.Failure(
            code = AccessibilityErrorCode.PACKAGE_NOT_ALLOWED,
            message = "No window on the requested display belongs to the target package allowlist",
        )
    }
    return AccessibilityResult.Success(
        allowed.sortedWith(
            compareByDescending<UiWindowSnapshot> { it.layer }.thenByDescending { it.active },
        ),
    )
}
