package dev.aiauto.android.accessibility.action

/**
 * 测试用途：验证 AccessibilityActionRouter 的功能契约、失败语义及自动化安全边界。
 */

import android.os.Bundle
import android.view.accessibility.AccessibilityEvent

import dev.aiauto.android.accessibility.model.AccessibilityCommand
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.ActionExecution
import dev.aiauto.android.accessibility.model.ActionRoute
import dev.aiauto.android.accessibility.model.ClipboardOperation
import dev.aiauto.android.accessibility.model.DeviceKey
import dev.aiauto.android.accessibility.model.GlobalAction
import dev.aiauto.android.accessibility.model.Gesture
import dev.aiauto.android.accessibility.model.NodeAction
import dev.aiauto.android.accessibility.model.NodePath
import dev.aiauto.android.accessibility.model.NodeTarget
import dev.aiauto.android.accessibility.model.NormalizedPoint
import dev.aiauto.android.accessibility.model.ScreenBounds
import dev.aiauto.android.accessibility.model.ScreenPoint
import dev.aiauto.android.accessibility.model.ScrollDirection
import dev.aiauto.android.accessibility.model.SelectorCandidate
import dev.aiauto.android.accessibility.model.SelectorStrategy
import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import dev.aiauto.android.accessibility.selector.SelectorMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityActionRouterTest {
    @Test
    fun `screen scroll rechecks the session package at validation and dispatch`() {
        val backend = FakeActionBackend(displayId = 4)
        val scroll = AccessibilityCommand.Scroll(ScrollDirection.DOWN, expectedPackage = "com.other")
        assertTrue(router(backend).execute(scroll) is AccessibilityResult.Failure)
        assertTrue(backend.dispatchedGestures.isEmpty())
        val expected = selectorTarget().packageName
        router(backend).execute(scroll.copy(expectedPackage = expected))
        assertEquals(1, backend.dispatchedGestures.size)
        assertEquals(expected, backend.lastExpectedPackage)
    }

    @Test
    fun `display gesture carries matched package and never retries a rejected tap`() {
        val backend = FakeActionBackend(displayId = 5)
        val target = selectorTarget().copy(normalizedScreenPoint = NormalizedPoint(0.1, 0.2))
        backend.gestureResults.add(false)
        backend.gestureResults.add(true)
        val failed = router(backend).execute(AccessibilityCommand.Click(target))
        assertEquals(AccessibilityErrorCode.GESTURE_FAILED, (failed as AccessibilityResult.Failure).error.code)
        assertEquals(1, backend.dispatchedGestures.size)
        assertEquals(target.packageName, backend.lastExpectedPackage)
        router(backend).execute(AccessibilityCommand.MultiTap(target = target))
        assertEquals(2, backend.dispatchedGestures.size)
        assertEquals(target.packageName, backend.lastExpectedPackage)
    }

    @Test
    fun `replay taps once while the plain default route still falls back to coordinates`() {
        val target = selectorTarget().copy(normalizedScreenPoint = NormalizedPoint(0.1, 0.2))
        for (command in listOf(AccessibilityCommand.Click(target), AccessibilityCommand.LongClick(target))) {
            for ((single, taps) in listOf(true to 1, false to 2)) {
                val backend = FakeActionBackend()
                backend.gestureResults.addAll(listOf(false, true))
                AccessibilityActionRouter(backend, SelectorMatcher(), singleTap = single).execute(command)
                assertEquals(taps, backend.dispatchedGestures.size)
            }
        }
    }

    @Test
    fun `virtual display rejects device wide effects before lookup`() {
        val backend = FakeActionBackend(displayId = 4)
        val router = router(backend)
        val commands = GlobalAction.entries.map { AccessibilityCommand.Navigate(it) } +
            listOf(
                AccessibilityCommand.PressKey(DeviceKey.MOVE_HOME),
                AccessibilityCommand.ImeShow,
                AccessibilityCommand.ClipboardSet("test"),
                AccessibilityCommand.PerformNodeAction(selectorTarget(), NodeAction.PASTE),
            ) + ClipboardOperation.entries.map { AccessibilityCommand.Clipboard(selectorTarget(), it) }
        for (command in commands) {
            val result = router.execute(command) as AccessibilityResult.Failure
            assertEquals(AccessibilityErrorCode.ACTION_NOT_SUPPORTED, result.error.code)
        }
        assertEquals(0, backend.validations)
        assertEquals(0, backend.openSessionCount)
        assertTrue(backend.performedGlobalActions.isEmpty())
        assertEquals(null, backend.writtenClipboard)
        assertEquals(0, backend.focusInputCalls)
    }

    @Test
    fun `a committed click stays successful when the window closes or switches packages`() {
        for (display in listOf(0, 4)) {
            for (change in listOf(AccessibilityErrorCode.WINDOW_UNAVAILABLE, AccessibilityErrorCode.PACKAGE_NOT_ALLOWED)) {
                val backend = FakeActionBackend(displayId = display).apply {
                    nodeActionResult = true
                    afterClickFailure = change
                }
                val result = router(backend).execute(AccessibilityCommand.Click(selectorTarget()))
                assertEquals(ActionRoute.NODE_ACTION, result.execution().route)
                assertEquals(1, backend.validations)
                assertEquals(1, backend.openSessionCount)
                assertEquals(listOf(NodeAction.CLICK), backend.performedNodeActions)
                assertTrue(backend.dispatchedGestures.isEmpty())
            }
        }
    }

    @Test
    fun `tap rejects duration outside typed action bounds BitsUT`() {
        val backend = FakeActionBackend()
        val router = router(backend)

        for (duration in listOf(0L, 10_001L)) {
            val result = router.execute(
                AccessibilityCommand.Tap(
                    point = ScreenPoint(20, 20),
                    durationMs = duration,
                ),
            )

            assertTrue(result is AccessibilityResult.Failure)
            result as AccessibilityResult.Failure
            assertEquals(AccessibilityErrorCode.INVALID_ACTION, result.error.code)
        }
        assertTrue(backend.dispatchedGestures.isEmpty())
    }

    @Test
    fun `routes click to a fresh node action before gestures`() {
        val backend = FakeActionBackend()
        backend.nodeActionResult = true
        val router = router(backend)

        val first = router.execute(AccessibilityCommand.Click(selectorTarget()))
        val second = router.execute(AccessibilityCommand.Click(selectorTarget()))

        assertEquals(ActionRoute.NODE_ACTION, first.execution().route)
        assertEquals(ActionRoute.NODE_ACTION, second.execution().route)
        assertEquals(2, backend.openSessionCount)
        assertEquals(listOf(NodeAction.CLICK, NodeAction.CLICK), backend.performedNodeActions)
        assertEquals(
            mapOf(AccessibilityEvent.TYPE_VIEW_CLICKED to 1),
            backend.lastExpectedEventBudgets,
        )
        assertTrue(backend.dispatchedGestures.isEmpty())
    }

    @Test
    fun `falls back from failed node click to the matched node center`() {
        val backend = FakeActionBackend()
        backend.nodeActionResult = false
        backend.gestureResults.add(true)

        val result = router(backend).execute(
            AccessibilityCommand.Click(selectorTarget()),
        )

        assertEquals(ActionRoute.NODE_GESTURE, result.execution().route)
        assertEquals(
            Gesture.Tap(point = ScreenPoint(150, 225), durationMs = 100),
            backend.dispatchedGestures.single(),
        )
    }

    @Test
    fun `uses normalized fallback only after a matched node gesture is rejected`() {
        val backend = FakeActionBackend()
        backend.nodeActionResult = false
        backend.gestureResults.add(false)
        backend.gestureResults.add(true)
        val target = selectorTarget().copy(
            normalizedScreenPoint = NormalizedPoint(x = 0.75, y = 0.25),
        )

        val result = router(backend).execute(AccessibilityCommand.Click(target))

        assertEquals(ActionRoute.COORDINATE_GESTURE, result.execution().route)
        assertEquals(2, backend.dispatchedGestures.size)
        assertEquals(
            ScreenPoint(x = 750, y = 500),
            (backend.dispatchedGestures.last() as Gesture.Tap).point,
        )
    }

    @Test
    fun `does not use coordinate fallback for an ambiguous selector`() {
        val duplicate = backendRoot().children.single()
        val backend = FakeActionBackend(
            root = backendRoot().copy(children = listOf(duplicate, duplicate)),
        )
        val target = selectorTarget().copy(
            normalizedScreenPoint = NormalizedPoint(x = 0.5, y = 0.5),
        )

        val result = router(backend).execute(AccessibilityCommand.Click(target))

        assertTrue(result is AccessibilityResult.Failure)
        assertEquals(
            AccessibilityErrorCode.SELECTOR_AMBIGUOUS,
            (result as AccessibilityResult.Failure).error.code,
        )
        assertTrue(backend.dispatchedGestures.isEmpty())
    }

    @Test
    fun `routes set text only through the node action`() {
        val backend = FakeActionBackend()
        backend.nodeActionResult = true

        val result = router(backend).execute(
            AccessibilityCommand.SetText(selectorTarget(), "hello"),
        )

        assertEquals(ActionRoute.NODE_ACTION, result.execution().route)
        assertEquals("hello", backend.lastText)
        assertEquals(listOf(NodeAction.SET_TEXT), backend.performedNodeActions)
    }

    @Test
    fun `uses forward node action before a fallback gesture for scroll down`() {
        val backend = FakeActionBackend()
        backend.nodeActionResult = true

        val result = router(backend).execute(
            AccessibilityCommand.Scroll(
                direction = ScrollDirection.DOWN,
                target = selectorTarget(),
            ),
        )

        assertEquals(ActionRoute.NODE_ACTION, result.execution().route)
        assertEquals(listOf(NodeAction.SCROLL_FORWARD), backend.performedNodeActions)
        assertTrue(backend.dispatchedGestures.isEmpty())
    }

    @Test
    fun `routes tap swipe and global navigation through their dedicated backends`() {
        val backend = FakeActionBackend()
        backend.gestureResults.add(true)
        backend.gestureResults.add(true)
        backend.globalActionResult = true
        val router = router(backend)

        val tap = router.execute(
            AccessibilityCommand.Tap(
                point = ScreenPoint(20, 30),
                expectedPackage = "com.example",
            ),
        )
        assertEquals("com.example", backend.lastExpectedPackage)
        val swipe = router.execute(
            AccessibilityCommand.Swipe(
                start = ScreenPoint(20, 30),
                end = ScreenPoint(80, 90),
                durationMs = 500,
            ),
        )
        val home = router.execute(AccessibilityCommand.Navigate(GlobalAction.HOME))

        assertEquals(ActionRoute.SCREEN_GESTURE, tap.execution().route)
        assertEquals(ActionRoute.SCREEN_GESTURE, swipe.execution().route)
        assertEquals(ActionRoute.GLOBAL_ACTION, home.execution().route)
        assertEquals(listOf(GlobalAction.HOME), backend.performedGlobalActions)
    }

    @Test
    fun `rejects out of bounds gestures before dispatch`() {
        val backend = FakeActionBackend()

        val result = router(backend).execute(
            AccessibilityCommand.Tap(ScreenPoint(x = 1000, y = 20)),
        )

        assertTrue(result is AccessibilityResult.Failure)
        assertEquals(
            AccessibilityErrorCode.INVALID_COORDINATE,
            (result as AccessibilityResult.Failure).error.code,
        )
        assertTrue(backend.dispatchedGestures.isEmpty())
    }

    /**
     * ime.show 的语义是「聚焦输入控件」，不是确定的键盘可见性开关。
     * 成功时 route 必须落在节点动作上，表示做的是聚焦而非某种键盘控制。
     */
    @Test
    fun `ime show focuses the input control through a node action`() {
        val backend = FakeActionBackend()
        backend.focusInputResult = true
        val router = router(backend)

        val result = router.execute(AccessibilityCommand.ImeShow)

        assertEquals(ActionRoute.NODE_ACTION, result.execution().route)
        assertEquals(1, backend.focusInputCalls)
        // 聚焦走专用后端方法，不应顺带发出手势或全局动作。
        assertTrue(backend.dispatchedGestures.isEmpty())
        assertTrue(backend.performedGlobalActions.isEmpty())
    }

    /**
     * 当前没有可聚焦的输入控件时必须明确失败。
     *
     * 刻意不返回「成功但键盘可能没弹出」：无障碍无法查询键盘可见性，
     * 若把聚焦失败也算成功，调用方会以为焦点已就绪而继续写入文本，
     * 文本将落到不可预期的位置。
     */
    @Test
    fun `ime show fails when no input control can be focused`() {
        val backend = FakeActionBackend()
        backend.focusInputResult = false
        val router = router(backend)

        val result = router.execute(AccessibilityCommand.ImeShow)

        assertTrue(result is AccessibilityResult.Failure)
        result as AccessibilityResult.Failure
        assertEquals(AccessibilityErrorCode.ACTION_NOT_SUPPORTED, result.error.code)
        assertEquals(1, backend.focusInputCalls)
        assertTrue(backend.dispatchedGestures.isEmpty())
    }

    /**
     * 能力上限断言：结果不得声称键盘已显示。
     *
     * ActionExecution 只有 route / matchedPath / matchScore 三个字段，没有任何
     * 「键盘可见」的表达位。这条测试把该约束钉住——若将来有人给 ime.show 加一个
     * keyboardVisible 之类的字段并填 true，那就是在承诺一个无法验证的事实。
     */
    @Test
    fun `ime show result does not claim keyboard visibility`() {
        val backend = FakeActionBackend()
        backend.focusInputResult = true
        val router = router(backend)

        val execution = router.execute(AccessibilityCommand.ImeShow).execution()

        // matchedPath 与 matchScore 是选择器匹配证据，聚焦当前焦点节点时无从谈起。
        assertEquals(null, execution.matchedPath)
        assertEquals(null, execution.matchScore)
    }

    @Test
    fun `clipboard set writes text through the backend`() {
        val backend = FakeActionBackend()
        val router = router(backend)

        val result = router.execute(AccessibilityCommand.ClipboardSet("hello 中文"))

        // route 是全局动作：写的是系统剪贴板，不是某个节点。
        assertEquals(ActionRoute.GLOBAL_ACTION, result.execution().route)
        assertEquals("hello 中文", backend.writtenClipboard)
        assertTrue(backend.performedNodeActions.isEmpty())
    }

    @Test
    fun `clipboard set fails when the backend cannot write`() {
        val backend = FakeActionBackend()
        backend.clipboardWriteResult = false

        val result = router(backend).execute(AccessibilityCommand.ClipboardSet("x"))

        assertTrue(result is AccessibilityResult.Failure)
        result as AccessibilityResult.Failure
        assertEquals(AccessibilityErrorCode.ACTION_NOT_SUPPORTED, result.error.code)
    }

    // 超长文本必须在写入前被拒，且上限与协议声明一致。
    @Test
    fun `clipboard set rejects text beyond the protocol limit`() {
        val backend = FakeActionBackend()

        val result = router(backend).execute(
            AccessibilityCommand.ClipboardSet("x".repeat(10_001)),
        )

        assertTrue(result is AccessibilityResult.Failure)
        result as AccessibilityResult.Failure
        assertEquals(AccessibilityErrorCode.INVALID_ACTION, result.error.code)
        // 关键：拒绝必须发生在写入之前，不能先写进去再报错。
        assertEquals(null, backend.writtenClipboard)
    }

    // 上限边界内的文本必须放行，否则上面那条可能只是「什么都写不进去」。
    @Test
    fun `clipboard set accepts text at the protocol limit`() {
        val backend = FakeActionBackend()
        val text = "x".repeat(10_000)

        val result = router(backend).execute(AccessibilityCommand.ClipboardSet(text))

        assertEquals(ActionRoute.GLOBAL_ACTION, result.execution().route)
        assertEquals(text, backend.writtenClipboard)
    }

    private fun router(backend: FakeActionBackend) = AccessibilityActionRouter(
        backend = backend,
        selectorMatcher = SelectorMatcher(minimumScore = 0.70, uniquenessMargin = 0.15),
    )

    private fun selectorTarget() = NodeTarget(
        packageName = "com.example",
        selectorCandidates = listOf(
            SelectorCandidate(
                strategy = SelectorStrategy.RESOURCE_ID,
                value = "com.example:id/continue",
                weight = 1.0,
                required = true,
            ),
        ),
    )

    private fun backendRoot() = UiNodeSnapshot(
        packageName = "com.example",
        className = "android.widget.FrameLayout",
        resourceId = null,
        text = null,
        contentDescription = null,
        bounds = UiBounds(left = 0, top = 0, right = 1000, bottom = 2000),
        actions = emptySet(),
        state = UiNodeState(enabled = true, visibleToUser = true),
        children = listOf(
            UiNodeSnapshot(
                packageName = "com.example",
                className = "android.widget.Button",
                resourceId = "com.example:id/continue",
                text = "Continue",
                contentDescription = null,
                bounds = UiBounds(left = 100, top = 200, right = 200, bottom = 250),
                actions = setOf(
                    NodeAction.CLICK,
                    NodeAction.SET_TEXT,
                    NodeAction.SCROLL_FORWARD,
                ),
                state = UiNodeState(
                    enabled = true,
                    clickable = true,
                    editable = true,
                    visibleToUser = true,
                ),
                children = emptyList(),
            ),
        ),
    )

    private inner class FakeActionBackend(
        private val root: UiNodeSnapshot = backendRoot(),
        override val displayId: Int? = null,
    ) : AccessibilityActionBackend {
        var validations = 0
        // 模拟已接受的点击使当前窗口消失或切换到未授权包，后续观察才会见到该变化。
        var afterClickFailure: AccessibilityErrorCode? = null
        var openSessionCount = 0
        var nodeActionResult = false
        var globalActionResult = false
        var lastText: String? = null
        // lastArguments 记录带参数动作（SET_SELECTION / SET_PROGRESS /
        // SCROLL_TO_POSITION）实际收到的 Bundle，供断言参数是否正确构造。
        var lastArguments: Bundle? = null
        var lastExpectedPackage: String? = null
        var lastExpectedEventBudgets: Map<Int, Int> = emptyMap()
        // focusInput* 记录 ime.show 的聚焦调用：无障碍侧只能聚焦输入控件，
        // 无法查询键盘是否真的弹出，因此这里只断言聚焦本身。
        var focusInputResult = false
        // 剪贴板只记录写入：读取没有出口，fake 也不提供，否则测试会给人
        // 「读取可用」的错觉。
        var clipboardWriteResult = true
        var writtenClipboard: String? = null
        var focusInputCalls = 0
        val gestureResults = ArrayDeque<Boolean>()
        val performedNodeActions = mutableListOf<NodeAction>()
        val performedGlobalActions = mutableListOf<GlobalAction>()
        val dispatchedGestures = mutableListOf<Gesture>()

        override fun validateTarget(expectedPackage: String?): AccessibilityResult<Unit> {
            validations++
            if (NodeAction.CLICK in performedNodeActions) {
                afterClickFailure?.let { return AccessibilityResult.Failure(it, "Window changed") }
            }
            return if (expectedPackage == null || expectedPackage == root.packageName) {
                AccessibilityResult.Success(Unit)
            } else {
                AccessibilityResult.Failure(
                    code = AccessibilityErrorCode.PACKAGE_NOT_ALLOWED,
                    message = "Package is not allowed",
                )
            }
        }

        override fun openNodeSession(
            expectedPackage: String?,
        ): AccessibilityResult<AccessibilityNodeSession> {
            openSessionCount += 1
            return AccessibilityResult.Success(
                object : AccessibilityNodeSession {
                    override val rootSnapshot: UiNodeSnapshot = root

                    override fun perform(
                        path: NodePath,
                        action: NodeAction,
                        text: String?,
                        arguments: Bundle?,
                        expectedEventBudgets: Map<Int, Int>,
                        timeoutMs: Long,
                    ): Boolean {
                        performedNodeActions += action
                        lastText = text
                        lastArguments = arguments
                        lastExpectedEventBudgets = expectedEventBudgets
                        return nodeActionResult
                    }

                    override fun close() = Unit
                },
            )
        }

        override fun dispatch(
            gesture: Gesture,
            sourcePath: NodePath?,
            expectedPackage: String?,
            expectedEventBudgets: Map<Int, Int>,
            timeoutMs: Long,
        ): Boolean {
            dispatchedGestures += gesture
            lastExpectedPackage = expectedPackage
            lastExpectedEventBudgets = expectedEventBudgets
            return gestureResults.removeFirstOrNull() ?: false
        }

        override fun performGlobal(action: GlobalAction): Boolean {
            performedGlobalActions += action
            return globalActionResult
        }

        override fun focusInputControl(): Boolean {
            focusInputCalls += 1
            return focusInputResult
        }

        override fun writeClipboard(text: String): Boolean {
            writtenClipboard = text
            return clipboardWriteResult
        }

        override fun screenBounds(): ScreenBounds =
            ScreenBounds(left = 0, top = 0, right = 1000, bottom = 2000)
    }

    private fun AccessibilityResult<ActionExecution>.execution(): ActionExecution {
        assertTrue(this is AccessibilityResult.Success)
        return (this as AccessibilityResult.Success).value
    }
}
