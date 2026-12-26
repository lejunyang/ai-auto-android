package dev.aiauto.android.accessibility

/**
 * 功能用途：提供按显示编号在焦点输入框光标处插入任意 Unicode 文本的无障碍实现，供虚拟屏中文输入使用。
 */

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.snapshot.dropNodeCache
import dev.aiauto.android.accessibility.snapshot.recycleSafely
import dev.aiauto.android.accessibility.snapshot.windowsOnDisplay

/** 文本插入结果：mode 说明是光标处插入还是因读不到原文而整框替换。 */
data class TextInsertion(
    val displayId: Int,
    val packageName: String,
    val mode: String,
    val cursor: Int,
    val selectionSet: Boolean,
)

/**
 * 在指定显示上找到获得输入焦点的可编辑节点，按光标位置拼接插入任意 Unicode 文本。
 *
 * 不依赖输入法：isolated 虚拟屏没有 IME，`input text` 又只能可靠传 ASCII，这里走无障碍
 * ACTION_SET_TEXT 整框写回拼接结果，再用 ACTION_SET_SELECTION 把光标放到新文本之后。
 * 只写目标包白名单内的节点；不读写剪贴板。
 */
internal class DisplayTextInserter(private val service: AccessibilityService) {
    fun insert(
        displayId: Int,
        text: String,
        allowedPackages: Set<String>,
    ): AccessibilityResult<TextInsertion> {
        // 插入是整框写回：读到旧文字会丢掉用户或应用刚写入的内容，所以先丢弃框架缓存。
        service.dropNodeCache()
        val windows = service.windowsOnDisplay(displayId)
        if (windows.isNullOrEmpty()) {
            return failure(
                AccessibilityErrorCode.WINDOW_UNAVAILABLE,
                "No accessibility window is visible on the requested display",
                retryable = true,
            )
        }
        val node = focusedInput(windows) ?: return failure(
            AccessibilityErrorCode.SELECTOR_NOT_FOUND,
            "No input field has focus on the requested display",
            retryable = true,
        )
        try {
            val packageName = node.packageName?.toString().orEmpty()
            if (packageName !in allowedPackages) {
                return failure(
                    AccessibilityErrorCode.PACKAGE_NOT_ALLOWED,
                    "The focused input field is not in the target package allowlist",
                )
            }
            if (!node.isEditable) {
                return failure(
                    AccessibilityErrorCode.INVALID_ACTION,
                    "The focused element on the requested display is not editable",
                )
            }
            // 密码框读不到明文，显示提示文字时 text 是提示而不是内容：这两种都退回整框替换。
            val readable = !node.isPassword && !node.isShowingHintText
            val current = if (readable) node.text?.toString().orEmpty() else null
            val spliced = TextSplice.splice(
                current,
                node.textSelectionStart,
                node.textSelectionEnd,
                text,
            )
            val written = node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        spliced.text,
                    )
                },
            )
            if (!written) {
                return failure(
                    AccessibilityErrorCode.ACTION_FAILED,
                    "The focused input field rejected the text",
                    retryable = true,
                )
            }
            // 输入框的长度过滤可能截断写入结果，光标不能超过写回后的实际长度。
            node.refresh()
            val cursor = minOf(spliced.cursor, node.text?.length ?: spliced.cursor)
            val selectionSet = node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
                },
            )
            return AccessibilityResult.Success(
                TextInsertion(
                    displayId = displayId,
                    packageName = packageName,
                    mode = spliced.mode.wire,
                    cursor = cursor,
                    selectionSet = selectionSet,
                ),
            )
        } finally {
            node.recycleSafely()
        }
    }

    // 先看获得焦点的窗口，再按 z 序看其余窗口；只取 FOCUS_INPUT，不猜测可编辑节点。
    private fun focusedInput(windows: List<AccessibilityWindowInfo>): AccessibilityNodeInfo? {
        for (window in windows.sortedByDescending { it.isFocused }) {
            val root = window.root ?: continue
            val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focus == null) {
                root.recycleSafely()
                continue
            }
            if (focus != root) root.recycleSafely()
            return focus
        }
        return null
    }

    private fun failure(
        code: AccessibilityErrorCode,
        message: String,
        retryable: Boolean = false,
    ): AccessibilityResult.Failure = AccessibilityResult.Failure(
        code = code,
        message = message,
        retryable = retryable,
    )
}
