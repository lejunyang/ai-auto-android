package dev.aiauto.android.accessibility

/**
 * 测试用途：验证 UserTouchMonitor 的功能契约、失败语义及自动化安全边界。
 */

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.InputDevice
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

import dev.aiauto.android.accessibility.model.UiBounds
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserTouchMonitorTest {
    @Test
    fun `event display without source is still passed to user takeover`() {
        val notifications = mutableListOf<Pair<String, Int>>()
        val monitor = UserTouchMonitor(
            notifyUserTouch = { pkg, display -> notifications.add(pkg to display) },
        )
        val unknown = signal(AccessibilityEvent.TYPE_VIEW_CLICKED, null)
        assertTrue(monitor.onLegacyInteraction(unknown.copy(displayId = 8)))
        assertTrue(monitor.onLegacyInteraction(unknown))
        assertEquals(listOf(TARGET_PACKAGE to 8, TARGET_PACKAGE to 0), notifications)
    }

    @Test
    fun `legacy event display uses its source window and defaults to primary after closure`() {
        val displays = mutableListOf<Int>()
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, display -> displays.add(display) },
            sdkInt = 32,
        )
        val window = mockk<AccessibilityWindowInfo>()
        every { window.displayId } returns 7
        val source = mockk<AccessibilityNodeInfo>(relaxed = true)
        every { source.window } returns window
        every { source.packageName } returns TARGET_PACKAGE
        val event = mockk<AccessibilityEvent>()
        every { event.packageName } returns TARGET_PACKAGE
        every { event.source } returns source
        every { event.eventType } returns AccessibilityEvent.TYPE_VIEW_CLICKED
        every { event.eventTime } returns 100L
        assertTrue(monitor.onAccessibilityEvent(event))
        every { source.window } returns null
        assertTrue(monitor.onAccessibilityEvent(event))
        assertEquals(listOf(7, 0), displays)
    }

    @Test
    fun `touch on another display during dispatch does not discard an armed signal`() {
        val click = AccessibilityEvent.TYPE_VIEW_CLICKED
        val target = identity().copy(displayId = 4)
        val displays = mutableListOf<Int>()
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, display -> displays.add(display) },
            nowMs = { 100L },
        )
        val token = checkNotNull(monitor.armAutomationAction(target, eventBudgets(click)))
        assertFalse(monitor.onLegacyInteraction(signal(click, target)))
        // 直接输入来自主屏，随后虚拟屏动作被平台拒绝，两次都必须按原屏通知接管。
        assertTrue(monitor.onLegacyInteraction(signal(click, identity())))
        assertTrue(monitor.abortAutomationAction(token))
        assertEquals(listOf(0, 4), displays)
    }

    @Test
    fun `same package interaction on another display preserves the pending automatic click`() {
        val click = AccessibilityEvent.TYPE_VIEW_CLICKED
        for ((session, other) in listOf(4 to 0, 0 to 4, 4 to 7)) {
            var notifications = 0
            val monitor = UserTouchMonitor(
                notifyUserTouch = { pkg, display ->
                    assertEquals(TARGET_PACKAGE, pkg)
                    assertEquals(other, display)
                    notifications++
                    false
                },
                nowMs = { 100L },
            )
            val target = identity().copy(displayId = session)
            val token = checkNotNull(monitor.armAutomationAction(target, eventBudgets(click)))
            assertTrue(monitor.commitAutomationAction(token))

            // 同包另一屏的事件应通知运行时判断接管，不能删掉本屏仍在途的点击回执。
            assertFalse(monitor.onLegacyInteraction(signal(click, target.copy(displayId = other))))
            assertEquals(1, notifications)
            assertTrue(monitor.hasPendingAction())
            assertFalse(monitor.onLegacyInteraction(signal(click, target)))
            assertFalse(monitor.hasPendingAction())
            assertEquals(1, notifications)
        }
    }

    @Test
    fun `replay readiness observes attribution without consuming its budget`() {
        var now = 100L
        val monitor = UserTouchMonitor(notifyUserTouch = { _, _ -> error("Unexpected user touch") }, nowMs = { now })
        val click = AccessibilityEvent.TYPE_VIEW_CLICKED
        val target = identity().copy(displayId = 4)
        val token = checkNotNull(monitor.armAutomationAction(target, eventBudgets(click)))
        assertTrue(monitor.hasPendingAction())
        assertTrue(monitor.commitAutomationAction(token))
        assertTrue(monitor.hasPendingAction())
        assertFalse(monitor.onLegacyInteraction(signal(click, target)))
        assertFalse(monitor.hasPendingAction())
        checkNotNull(monitor.armAutomationAction(target, eventBudgets(click), timeoutMs = 100L))
        now = 200
        assertTrue(monitor.hasPendingAction())
        now++
        assertFalse(monitor.hasPendingAction())
    }

    @Test
    fun `unknown event display after window closes matches only the legacy primary action`() {
        for (display in listOf(null, 4)) {
            var notifications = 0
            val monitor = UserTouchMonitor(
                notifyUserTouch = { _, _ -> notifications++; true },
                sdkInt = 32,
                nowMs = { 100L },
            )
            val window = mockk<AccessibilityWindowInfo>()
            every { window.displayId } returns (display ?: 0)
            val node = mockk<AccessibilityNodeInfo>(relaxed = true)
            every { node.packageName } returns TARGET_PACKAGE
            every { node.windowId } returns 7
            every { node.window } returns window
            val event = mockk<AccessibilityEvent>()
            every { event.packageName } returns TARGET_PACKAGE
            every { event.source } returns node
            every { event.eventType } returns AccessibilityEvent.TYPE_VIEW_CLICKED
            every { event.eventTime } returns 100L

            assertTrue(monitor.runAttributedAction(node, eventBudgets(event.eventType), displayId = display) { true })
            // 点击已关闭弹窗，事件仍有原节点与窗口编号，但系统不能再读取窗口的显示编号。
            every { node.window } returns null
            assertEquals(display != null, monitor.onAccessibilityEvent(event))
            assertEquals(if (display == null) 0 else 1, notifications)
        }
    }

    @Test
    fun `api 34 configuration uses view events without observing raw touchscreen BitsUT`() {
        val monitor = UserTouchMonitor(notifyUserTouch = { _, _ -> true }, sdkInt = 34)
        val flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_SEND_MOTION_EVENTS or
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        val motionSources = InputDevice.SOURCE_MOUSE

        val configuration = monitor.configuration(
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            flags = flags,
            motionEventSources = motionSources,
        )

        assertEquals(AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS, configuration.flags)
        assertEquals(0, configuration.motionEventSources)
        assertEquals(
            0,
            configuration.flags and
                AccessibilityServiceInfo.FLAG_SEND_MOTION_EVENTS,
        )
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_CLICKED)
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_SCROLLED)
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
    }

    @Test
    fun `api 33 configuration adds view events and clears raw motion sources BitsUT`() {
        val flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        val monitor = UserTouchMonitor(notifyUserTouch = { _, _ -> true }, sdkInt = 33)

        val configuration = monitor.configuration(
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            flags = flags,
            motionEventSources = InputDevice.SOURCE_MOUSE,
        )

        assertEquals(flags, configuration.flags)
        assertEquals(0, configuration.motionEventSources)
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_CLICKED)
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_SCROLLED)
        assertEventEnabled(configuration, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
    }

    @Test
    fun `api 33 notifies for unattributed view event BitsUT`() {
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            sdkInt = 33,
        )

        val compatibilityHandled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                sourceIdentity = null,
            ),
        )

        assertTrue(compatibilityHandled)
        assertEquals(1, notifications)
    }

    @Test
    fun `package and event type alone cannot suppress legacy user interaction BitsUT`() {
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            sdkInt = 33,
            nowMs = { 100L },
        )
        val token = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_CLICKED),
            ),
        )
        assertTrue(monitor.commitAutomationAction(token))

        val handled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                sourceIdentity = null,
            ),
        )

        assertTrue(handled)
        assertEquals(1, notifications)
    }

    @Test
    fun `matching node event is consumed only within its event budget BitsUT`() {
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            sdkInt = 33,
            nowMs = { 100L },
        )
        val token = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_CLICKED),
            ),
        )
        assertTrue(monitor.commitAutomationAction(token))

        val firstHandled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                sourceIdentity = identity(),
            ),
        )
        val secondHandled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                sourceIdentity = identity(),
            ),
        )

        assertFalse(firstHandled)
        assertTrue(secondHandled)
        assertEquals(1, notifications)
    }

    @Test
    fun `event set remains attributed until each expected type is consumed BitsUT`() {
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ -> true },
            sdkInt = 33,
            nowMs = { 100L },
        )
        val token = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = mapOf(
                    AccessibilityEvent.TYPE_VIEW_CLICKED to 1,
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED to 1,
                ),
            ),
        )
        assertTrue(monitor.commitAutomationAction(token))

        assertFalse(
            monitor.onLegacyInteraction(
                signal(
                    eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                    sourceIdentity = identity(),
                ),
            ),
        )
        assertFalse(
            monitor.onLegacyInteraction(
                signal(
                    eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                    sourceIdentity = identity(),
                ),
            ),
        )
    }

    @Test
    fun `weak node identity cannot arm legacy attribution BitsUT`() {
        val monitor = UserTouchMonitor(notifyUserTouch = { _, _ -> true }, sdkInt = 33)

        val token = monitor.armAutomationAction(
            sourceIdentity = identity(resourceId = "").copy(
                uniqueId = null,
                nodeIdentityHash = 0,
            ),
            eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_CLICKED),
        )

        assertEquals(null, token)
    }

    @Test
    fun `different window event cannot consume automation expectation BitsUT`() {
        assertMismatchedSourceNotifies(identity(windowId = 8))
    }

    @Test
    fun `next virtual scroll can replace only a committed budget for the same node`() {
        val monitor = UserTouchMonitor(notifyUserTouch = { _, _ -> true }, nowMs = { 100L })
        val first = identity().copy(displayId = 3)
        val budget = mapOf(AccessibilityEvent.TYPE_VIEW_SCROLLED to 3)
        fun renew(source: AutomationNodeIdentity) =
            monitor.armAutomationAction(source, budget, allowScrollRenewal = true)
        val token = checkNotNull(monitor.armAutomationAction(first, budget))
        assertEquals(null, renew(first))
        assertTrue(monitor.commitAutomationAction(token))
        assertEquals(null, monitor.armAutomationAction(first, budget))
        assertEquals(null, renew(first.copy(displayId = 4)))
        assertEquals(null, renew(first.copy(windowId = 9)))
        val next = checkNotNull(renew(first))
        assertFalse(monitor.abortAutomationAction(token))
        assertTrue(monitor.commitAutomationAction(next))
    }

    @Test
    fun `identical controls on different displays still signal user interaction`() {
        val virtual = identity().copy(displayId = 7)
        assertMismatchedSourceNotifies(virtual)
        assertMismatchedSourceNotifies(identity(), virtual)
        assertMismatchedSourceNotifies(identity().copy(uniqueId = "same"), virtual.copy(uniqueId = "same"))
    }

    @Test
    fun `different source event cannot consume automation expectation BitsUT`() {
        assertMismatchedSourceNotifies(
            identity(
                resourceId = "com.example.app:id/other",
                bounds = UiBounds(20, 20, 30, 30),
            ),
        )
    }

    @Test
    fun `stale token cannot abort a newer automation action BitsUT`() {
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            sdkInt = 33,
            nowMs = { 100L },
        )
        val firstToken = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_CLICKED),
            ),
        )
        assertTrue(monitor.commitAutomationAction(firstToken))
        assertFalse(
            monitor.onLegacyInteraction(
                signal(
                    eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                    sourceIdentity = identity(),
                ),
            ),
        )
        val secondToken = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_SCROLLED),
            ),
        )
        assertTrue(monitor.commitAutomationAction(secondToken))

        assertFalse(monitor.abortAutomationAction(firstToken))
        val handled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_SCROLLED,
                sourceIdentity = identity(),
            ),
        )

        assertFalse(handled)
        assertEquals(0, notifications)
    }

    @Test
    fun `new session cannot consume previous session automation event BitsUT`() {
        var sessionId = 1L
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            currentSessionId = { sessionId },
            sdkInt = 34,
            nowMs = { 100L },
        )
        val token = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_CLICKED),
            ),
        )
        assertTrue(monitor.commitAutomationAction(token))
        sessionId = 2L

        val handled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                sourceIdentity = identity(),
            ),
        )

        assertTrue(handled)
        assertEquals(1, notifications)
    }

    @Test
    fun `failed action attributes pending matching signal to user BitsUT`() {
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            sdkInt = 33,
            nowMs = { 100L },
        )
        val token = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_CLICKED),
            ),
        )
        val pendingHandled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                sourceIdentity = identity(),
            ),
        )

        assertFalse(pendingHandled)
        assertTrue(monitor.abortAutomationAction(token))
        assertEquals(1, notifications)
    }

    @Test
    fun `expired legacy event notifies user touch BitsUT`() {
        var nowMs = 100L
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            sdkInt = 33,
            nowMs = { nowMs },
        )
        val token = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = identity(),
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED),
            ),
        )
        assertTrue(monitor.commitAutomationAction(token))
        nowMs += 1_001L

        val handled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                sourceIdentity = identity(),
                eventTimeMs = nowMs,
            ),
        )

        assertTrue(handled)
        assertEquals(1, notifications)
    }

    private fun assertMismatchedSourceNotifies(
        signalIdentity: AutomationNodeIdentity,
        expectedIdentity: AutomationNodeIdentity = identity(),
    ) {
        var notifications = 0
        val monitor = UserTouchMonitor(
            notifyUserTouch = { _, _ ->
                notifications += 1
                true
            },
            sdkInt = 33,
            nowMs = { 100L },
        )
        val token = checkNotNull(
            monitor.armAutomationAction(
                sourceIdentity = expectedIdentity,
                eventBudgets = eventBudgets(AccessibilityEvent.TYPE_VIEW_CLICKED),
            ),
        )
        assertTrue(monitor.commitAutomationAction(token))

        val handled = monitor.onLegacyInteraction(
            signal(
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                sourceIdentity = signalIdentity,
            ),
        )

        assertTrue(handled)
        assertEquals(1, notifications)
    }

    private fun eventBudgets(eventType: Int): Map<Int, Int> = mapOf(eventType to 1)

    private fun signal(
        eventType: Int,
        sourceIdentity: AutomationNodeIdentity?,
        eventTimeMs: Long = 100L,
    ) = LegacyInteractionSignal(
        eventType = eventType,
        packageName = TARGET_PACKAGE,
        eventTimeMs = eventTimeMs,
        sourceIdentity = sourceIdentity,
    )

    private fun identity(
        windowId: Int = 7,
        resourceId: String = "com.example.app:id/target",
        bounds: UiBounds = UiBounds(0, 0, 10, 10),
    ) = AutomationNodeIdentity(
        packageName = TARGET_PACKAGE,
        windowId = windowId,
        uniqueId = null,
        nodeIdentityHash = resourceId.hashCode(),
        resourceId = resourceId,
        className = "android.widget.Button",
        bounds = bounds,
    )

    private fun assertEventEnabled(
        configuration: TouchMonitoringConfiguration,
        eventType: Int,
    ) {
        assertTrue(configuration.eventTypes and eventType != 0)
    }

    private companion object {
        const val TARGET_PACKAGE = "com.example.app"
    }
}
