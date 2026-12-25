package dev.aiauto.android.accessibility.snapshot

/**
 * 测试用途：验证虚拟屏语义快照的窗口挑选：剔除系统界面、只留白名单包、按层级排序，以及空屏与非白名单的错误码。
 */

import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.ScreenBounds
import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import dev.aiauto.android.accessibility.model.UiWindowSnapshot
import dev.aiauto.android.accessibility.model.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayWindowSelectionTest {
    @Test
    fun `keeps allowlisted windows ordered by layer and active first`() {
        val result = selectDisplayWindows(
            listOf(
                window(1, "com.example.notes", layer = 1),
                window(2, SYSTEM_UI_PACKAGE, layer = 9),
                window(3, "com.example.notes", layer = 5),
                window(4, "com.other.app", layer = 7),
                window(5, "com.example.notes", layer = 5, active = true),
            ),
            setOf("com.example.notes"),
        )

        assertTrue(result is AccessibilityResult.Success)
        val ids = (result as AccessibilityResult.Success).value.map { it.windowId }
        assertEquals(listOf(5, 3, 1), ids)
    }

    @Test
    fun `an empty display is retryable window unavailable`() {
        val empty = selectDisplayWindows(emptyList(), setOf("com.example.notes"))
        val onlySystem = selectDisplayWindows(listOf(window(1, SYSTEM_UI_PACKAGE)), setOf("com.example.notes"))

        listOf(empty, onlySystem).forEach { result ->
            val failure = result as AccessibilityResult.Failure
            assertEquals(AccessibilityErrorCode.WINDOW_UNAVAILABLE, failure.error.code)
            assertTrue(failure.error.retryable)
        }
    }

    @Test
    fun `windows outside the allowlist are refused rather than returned`() {
        val result = selectDisplayWindows(listOf(window(1, "com.other.app")), setOf("com.example.notes"))

        val failure = result as AccessibilityResult.Failure
        assertEquals(AccessibilityErrorCode.PACKAGE_NOT_ALLOWED, failure.error.code)
    }

    private fun window(id: Int, packageName: String, layer: Int = 0, active: Boolean = false) =
        UiWindowSnapshot(
            windowId = id,
            kind = WindowKind.APPLICATION,
            layer = layer,
            active = active,
            focused = active,
            bounds = ScreenBounds(0, 0, 100, 100),
            root = UiNodeSnapshot(
                packageName = packageName,
                className = "android.widget.FrameLayout",
                resourceId = null,
                text = null,
                contentDescription = null,
                bounds = UiBounds(0, 0, 100, 100),
                actions = emptySet(),
                state = UiNodeState(),
                children = emptyList(),
            ),
        )
}
