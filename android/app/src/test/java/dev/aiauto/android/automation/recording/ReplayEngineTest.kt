package dev.aiauto.android.automation.recording

/**
 * 测试用途：验证 ReplayEngine 的功能契约、失败语义及自动化安全边界。
 */

import dev.aiauto.android.accessibility.AccessibilityRuntime
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.ActionExecution
import dev.aiauto.android.accessibility.model.ActionRoute
import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import dev.aiauto.android.automation.recording.replay.visual.ExplicitVisualAction
import dev.aiauto.android.automation.recording.replay.visual.ExplicitVisualReplayErrorCode
import dev.aiauto.android.automation.recording.replay.visual.ExplicitVisualReplayResult
import dev.aiauto.android.automation.recording.replay.visual.AuthorizedVisualReplayStepLease
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationProvider
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationRequest
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayRebindRequest
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayRunAuthorization
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayRunBinding
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayRunRequest
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayVerification
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayVerificationRequest
import dev.aiauto.android.accessibility.model.ScreenPoint
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.verify
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayEngineTest {
    @Test
    fun `android gateway pins assertions and clicks to the same explicit display`() {
        for (id in listOf(0, 7)) {
            mockkObject(AccessibilityRuntime) {
                every { AccessibilityRuntime.snapshotOnDisplay(id) } returns success(node())
                every { AccessibilityRuntime.hasPendingAction() } returns false
                every { AccessibilityRuntime.executeOnDisplay(any(), id) } returns
                    success(ActionExecution(route = ActionRoute.NODE_ACTION))
                val check = RecordedPredicate("package", "equals", expected = JsonPrimitive("com.example"))
                val action = RecordedStep("tap", action = clickAction(node()), waitBefore = check, waitAfter = check)
                val assertion = RecordedAction("ui.assert", buildJsonObject {
                    put("kind", JsonPrimitive("package"))
                    put("operator", JsonPrimitive("equals"))
                    put("expected", JsonPrimitive("com.example"))
                })
                val source = script(action.action).copy(steps = listOf(action, RecordedStep("check", action = assertion)))
                val engine = ReplayEngine(AndroidReplayGateway(displayId = id), secretResolver(null), time = FakeTime())
                assertTrue(engine.replay(source).succeeded)
                verify(exactly = 4) { AccessibilityRuntime.snapshotOnDisplay(id) }
                verify(exactly = 1) { AccessibilityRuntime.executeOnDisplay(any(), id) }
                verify(exactly = 0) { AccessibilityRuntime.snapshot(any()) }
                verify(exactly = 0) { AccessibilityRuntime.execute(any(), any()) }
                verify(exactly = 0) { AccessibilityRuntime.executeReplay(any()) }
            }
        }
    }

    @Test
    fun `default gateway replays through the single tap route on the active window`() {
        mockkObject(AccessibilityRuntime) {
            every { AccessibilityRuntime.snapshot(any()) } returns success(node())
            every { AccessibilityRuntime.hasPendingAction() } returns false
            every { AccessibilityRuntime.executeReplay(any()) } returns
                success(ActionExecution(route = ActionRoute.NODE_ACTION))
            val engine = ReplayEngine(AndroidReplayGateway(), secretResolver(null), time = FakeTime())
            assertTrue(engine.replay(script(clickAction(node()))).succeeded)
            verify(exactly = 1) { AccessibilityRuntime.executeReplay(any()) }
            verify(exactly = 0) { AccessibilityRuntime.execute(any(), any()) }
            verify(exactly = 0) { AccessibilityRuntime.executeOnDisplay(any(), any()) }
        }
    }

    @Test
    fun `virtual replay rejects every unsupported suffix before executing prefix`() {
        val valid = script(clickAction(node()))
        val first = valid.steps.single()
        val forbidden = listOf("app.launch", "app.stop", "ui.back", "ui.home", "ui.recents", "ui.tap", "ui.swipe")
            .map { first.copy(action = RecordedAction(it, JsonObject(emptyMap()))) } +
            visualScript().steps.single() + first.copy(provenance = RecordingProvenance.MANUAL) +
            first.copy(action = RecordedAction("ui.click", buildJsonObject {
                put("target", buildJsonObject { put("normalizedScreenPoint", JsonObject(emptyMap())) })
            }))
        for (step in forbidden) {
            val gateway = FakeGateway(mutableListOf(success(node())), displayId = 3)
            val report = engine(gateway).replay(valid.copy(steps = listOf(first, step.copy(id = "bad"))))
            assertFalse(report.succeeded)
            assertEquals("bad", report.steps.single().stepId)
            assertEquals("CAPABILITY_UNAVAILABLE", report.steps.single().errorCode)
            assertEquals(0, report.steps.single().attempts)
            assertTrue(gateway.executed.isEmpty())
            assertEquals(1, gateway.snapshots.size)
        }
    }

    @Test
    fun `between committed clicks wait for a new allowed package and selector`() {
        val first = script(clickAction(node())).steps.single()
        val next = node(resourceId = "com.other:id/next", packageName = "com.other")
        val ok = success(ActionExecution(route = ActionRoute.NODE_ACTION))
        for (id in listOf(null, 7)) {
            val gateway = FakeGateway(
                mutableListOf(
                    success(node()),
                    AccessibilityResult.Failure(AccessibilityErrorCode.WINDOW_UNAVAILABLE, "between windows"),
                    success(node(packageName = "com.system")),
                    success(node()),
                    success(next.copy(resourceId = "com.other:id/old", className = "android.widget.FrameLayout")),
                    success(next),
                ),
                mutableListOf(ok, ok),
                displayId = id,
            )
            val report = engine(gateway).replay(
                script(first.action).copy(
                    targetPackages = listOf("com.example", "com.other"),
                    steps = listOf(first, first.copy(id = "next", action = clickAction(next))),
                ),
            )
            assertTrue(report.toString(), report.succeeded)
            assertEquals(listOf(first.action, clickAction(next)), gateway.executed)
            assertEquals(listOf(1, 1), report.steps.map { it.attempts })
        }
    }

    @Test
    fun `next action waits for outstanding touch attribution without executing twice`() {
        val ok = success(ActionExecution(route = ActionRoute.NODE_ACTION))
        for (id in listOf(null, 4)) {
            val gateway = FakeGateway(
                MutableList(4) { success(node()) },
                mutableListOf(ok, ok),
                displayId = id,
            )
            val source = script(clickAction(node()))
            gateway.pendingChecksAfterClick = 2
            val report = engine(gateway)
                .replay(source.copy(steps = source.steps + source.steps.single().copy(id = "next")))
            assertTrue(report.toString(), report.succeeded)
            assertEquals(2, gateway.executed.size)
            assertEquals(listOf(100L, 100L), (engineTime as FakeTime).sleeps)
        }
    }

    @Test
    fun `postcondition timeout cannot resubmit a successful click`() {
        val source = script(clickAction(node()), RetryPolicy(5))
        val check = RecordedPredicate("package", "equals", expected = JsonPrimitive("other"), timeoutMs = 0)
        for (id in listOf(null, 0)) {
            val gateway = FakeGateway(MutableList(10) { success(node()) }, displayId = id)
            val report = engine(gateway)
                .replay(source.copy(steps = listOf(source.steps.single().copy(waitAfter = check))))
            assertEquals(1, gateway.executed.size)
            assertEquals("CONDITION_TIMEOUT", report.steps.single().errorCode)
            assertEquals(ActionRoute.NODE_ACTION.name, report.steps.single().route)
            assertEquals(1, report.steps.single().attempts)
        }
    }

    @Test
    fun `an action handed to the platform is never submitted again after failure`() {
        // 平台拒绝、超时或取消都无法证明控件没有收到动作，重试次数再大也只能提交一次。
        val unknown = listOf(
            AccessibilityErrorCode.ACTION_FAILED,
            AccessibilityErrorCode.GESTURE_FAILED,
            AccessibilityErrorCode.GLOBAL_ACTION_FAILED,
        )
        for (id in listOf(null, 0)) for (code in unknown) {
            val gateway = FakeGateway(
                MutableList(10) { success(node()) },
                mutableListOf(
                    AccessibilityResult.Failure(code, "unknown outcome", retryable = true),
                    success(ActionExecution(route = ActionRoute.NODE_ACTION)),
                ),
                displayId = id,
            )
            val report = engine(gateway).replay(script(clickAction(node()), RetryPolicy(5)))
            assertFalse(report.succeeded)
            assertEquals(code.name, report.steps.single().errorCode)
            assertEquals(1, report.steps.single().attempts)
            assertEquals(1, gateway.executed.size)
        }
    }

    @Test
    fun `a target lost before submission is observed again within the attempt limit`() {
        val lost = AccessibilityResult.Failure(AccessibilityErrorCode.SELECTOR_NOT_FOUND, "moved", retryable = true)
        val ok = success(ActionExecution(route = ActionRoute.NODE_ACTION))
        for (id in listOf(null, 0)) {
            val recovered = FakeGateway(MutableList(2) { success(node()) }, mutableListOf(lost, ok), displayId = id)
            val report = engine(recovered).replay(script(clickAction(node()), RetryPolicy(2, backoffMs = 50)))
            assertTrue(report.toString(), report.succeeded)
            assertEquals(2, report.steps.single().attempts)
            assertEquals(listOf(50L), (engineTime as FakeTime).sleeps)

            val limited = FakeGateway(MutableList(9) { success(node()) }, mutableListOf(lost, lost, ok), displayId = id)
            val failed = engine(limited).replay(script(clickAction(node()), RetryPolicy(2, backoffMs = 50)))
            assertEquals("SELECTOR_NOT_FOUND", failed.steps.single().errorCode)
            assertEquals(2, failed.steps.single().attempts)
        }
    }

    @Test
    fun `waits tolerate missing windows but never mistake display loss or lock for absent node`() {
        val action = RecordedAction("ui.assert", buildJsonObject {
            put("kind", JsonPrimitive("node"))
            put("operator", JsonPrimitive("notExists"))
            put("target", clickAction(node()).params.getValue("target"))
        })
        for (id in listOf(null, 4)) for (
            code in listOf(AccessibilityErrorCode.DISPLAY_NOT_FOUND, AccessibilityErrorCode.DEVICE_LOCKED)
        ) {
            val gateway = FakeGateway(
                mutableListOf(
                    AccessibilityResult.Failure(AccessibilityErrorCode.WINDOW_UNAVAILABLE, "transition"),
                    AccessibilityResult.Failure(code, "stop"),
                    success(node()),
                ),
                displayId = id,
            )
            val source = script(action)
            val report = engine(gateway).replay(
                source.copy(steps = source.steps + RecordedStep("later", action = clickAction(node()))),
            )
            assertEquals(code.name, report.steps.single().errorCode)
            assertEquals(listOf(100L), (engineTime as FakeTime).sleeps)
            assertTrue(gateway.executed.isEmpty())
            assertEquals(1, gateway.snapshots.size)
        }
    }

    @Test
    fun `precondition stops before click and missing windows have bounded retries`() {
        val source = script(clickAction(node()))
        val condition = RecordedPredicate("package", "equals", expected = JsonPrimitive("other"), timeoutMs = 0)
        for (id in listOf(null, 4)) {
            val gateway = FakeGateway(mutableListOf(success(node())), displayId = id)
            val report = engine(gateway)
                .replay(source.copy(steps = listOf(source.steps.single().copy(waitBefore = condition))))
            assertTrue(gateway.executed.isEmpty())
            assertEquals("CONDITION_TIMEOUT", report.steps.single().errorCode)
            val empty = engine(gateway).replay(source)
            assertEquals("WINDOW_UNAVAILABLE", empty.steps.single().errorCode)
            assertTrue((engineTime as FakeTime).sleeps.sum() in 100L..3000L)
        }
    }

    @Test
    fun `a script with an unrecorded step is rejected before any action`() {
        val source = script(clickAction(node()))
        val gap = RecordedStep("gap", action = RecordedAction("recording.gap", buildJsonObject {
            put("event", JsonPrimitive("click"))
        }))
        for (id in listOf(null, 0, 3)) {
            val gateway = FakeGateway(mutableListOf(success(node())), displayId = id)
            val report = engine(gateway).replay(source.copy(steps = source.steps + gap))
            assertFalse(report.succeeded)
            assertEquals("gap", report.steps.single().stepId)
            assertEquals("STEP_NOT_RECORDED", report.steps.single().errorCode)
            assertEquals(0, report.steps.single().attempts)
            assertTrue(gateway.executed.isEmpty())
            assertEquals(1, gateway.snapshots.size)
        }
    }

    @Test
    fun `leaving the target app as the last step completes for new and saved scripts`() {
        val savedWait = RecordedPredicate("uiStable", "stable", stableDurationMs = 300, timeoutMs = 5_000)
        for (type in listOf("ui.home", "ui.recents")) for (wait in listOf(null, savedWait)) for (id in listOf(null, 0)) {
            val gateway = FakeGateway(
                snapshots = mutableListOf(success(node()), success(node()), success(node(packageName = "com.launcher"))),
                displayId = id,
            )
            val action = RecordedAction(type, JsonObject(emptyMap()))
            val step = script(action).steps.single().copy(waitAfter = wait)
            val report = engine(gateway).replay(script(action).copy(steps = listOf(step)))
            assertTrue(report.toString(), report.succeeded)
            assertEquals(listOf(action), gateway.executed)
            assertEquals(1, report.steps.single().attempts)
            // 只等到应用离开前台为止，不再空等 5 秒。
            assertEquals(listOf(100L), (engineTime as FakeTime).sleeps)
        }
    }

    @Test
    fun `a step after leaving is never submitted to the outgoing app and names the cause`() {
        val click = script(clickAction(node())).steps.single()
        val packageWait = click.copy(action = RecordedAction("ui.wait", buildJsonObject {
            put("kind", JsonPrimitive("package"))
            put("operator", JsonPrimitive("equals"))
            put("expected", JsonPrimitive("com.example"))
        }))
        for (next in listOf(click, packageWait)) {
            val home = click.copy(id = "home", action = RecordedAction("ui.home", JsonObject(emptyMap())))
            val gateway = FakeGateway(
                // 桌面出现前目标应用仍可读，此时提交点击会落在正在退出的界面上。
                snapshots = (List(4) { success(node()) } + List(80) { success(node(packageName = "com.launcher")) })
                    .toMutableList(),
                executions = MutableList(2) { success(ActionExecution(route = ActionRoute.GLOBAL_ACTION)) },
            )
            val report = engine(gateway).replay(
                script(click.action).copy(steps = listOf(click.copy(id = "off", enabled = false), home, next)),
            )
            assertFalse(report.succeeded)
            assertEquals(listOf(home.action), gateway.executed)
            val failed = report.steps.last()
            assertEquals("step", failed.stepId)
            assertEquals("TARGET_APP_LEFT", failed.errorCode)
            assertTrue(failed.message, "Step 2 (ui.home)" in failed.message.orEmpty())
        }
    }

    @Test
    fun `steps continue when the target app returns after leaving`() {
        val click = script(clickAction(node())).steps.single()
        val recents = click.copy(id = "recents", action = RecordedAction("ui.recents", JsonObject(emptyMap())))
        val gateway = FakeGateway(
            snapshots = (
                listOf(success(node())) + List(5) { success(node(packageName = "com.launcher")) } + success(node())
                ).toMutableList(),
            executions = mutableListOf(
                success(ActionExecution(route = ActionRoute.GLOBAL_ACTION)),
                AccessibilityResult.Failure(AccessibilityErrorCode.GESTURE_FAILED, "rejected"),
            ),
        )
        val report = engine(gateway).replay(script(click.action).copy(steps = listOf(recents, click)))
        assertEquals(listOf(recents.action, click.action), gateway.executed)
        // 应用已经回来，之后的失败与离开无关，保留原错误。
        assertEquals("GESTURE_FAILED", report.steps.last().errorCode)
    }

    @Test
    fun `an explicit condition after leaving is still verified`() {
        val home = RecordedAction("ui.home", JsonObject(emptyMap()))
        val step = script(home).steps.single().copy(
            waitAfter = RecordedPredicate("package", "equals", expected = JsonPrimitive("com.other"), timeoutMs = 300),
        )
        val gateway = FakeGateway(MutableList(20) { success(node()) })
        val failed = engine(gateway).replay(script(home).copy(steps = listOf(step))).steps.single()
        assertEquals("CONDITION_TIMEOUT", failed.errorCode)
        assertEquals(ActionRoute.NODE_ACTION.name, failed.route)
        assertEquals(1, gateway.executed.size)
    }

    @Test
    fun `a system action marker names the action and blocks replay until it is disabled`() {
        val first = script(clickAction(node())).steps.single()
        val marker = RecordedStep("marker", action = RecordedAction("recording.gap", buildJsonObject {
            put("event", JsonPrimitive("notifications"))
        }))
        val source = script(first.action).copy(steps = listOf(first, marker))
        val gateway = FakeGateway(mutableListOf(success(node())))
        val blocked = engine(gateway).replay(source).steps.single()
        assertEquals("STEP_NOT_RECORDED", blocked.errorCode)
        assertTrue(blocked.message, "notifications" in blocked.message.orEmpty())
        assertTrue(gateway.executed.isEmpty())

        val report = engine(gateway).replay(source.copy(steps = listOf(first, marker.copy(enabled = false))))
        assertTrue(report.succeeded)
        assertEquals(1, gateway.executed.size)
    }

    @Test
    fun `disabled steps are reported as skipped without touching the device`() {
        val first = script(clickAction(node())).steps.single()
        val off = first.copy(
            id = "off",
            enabled = false,
            action = clickAction(node(resourceId = "com.example:id/removed")),
            waitBefore = RecordedPredicate("package", "equals", expected = JsonPrimitive("com.gone")),
            waitAfter = RecordedPredicate("package", "equals", expected = JsonPrimitive("com.gone")),
        )
        for (id in listOf(null, 0, 3)) {
            val gateway = FakeGateway(
                snapshots = MutableList(2) { success(node()) },
                executions = MutableList(2) { success(ActionExecution(route = ActionRoute.NODE_ACTION)) },
                displayId = id,
            )
            val source = script(first.action)
                .copy(steps = listOf(off, first, off.copy(id = "off2"), first.copy(id = "last")))
            val report = engine(gateway).replay(source)
            assertTrue(report.toString(), report.succeeded)
            assertEquals(listOf("off", "step", "off2", "last"), report.steps.map { it.stepId })
            assertEquals(
                listOf(
                    ReplayStepStatus.SKIPPED, ReplayStepStatus.SUCCEEDED,
                    ReplayStepStatus.SKIPPED, ReplayStepStatus.SUCCEEDED,
                ),
                report.steps.map { it.status },
            )
            assertEquals(listOf(0, 1, 0, 1), report.steps.map { it.attempts })
            assertEquals(listOf(first.action, first.action), gateway.executed)
            assertTrue(gateway.snapshots.isEmpty())
            assertTrue((engineTime as FakeTime).sleeps.isEmpty())
        }
    }

    @Test
    fun `disabled steps do not block preflight or request secrets and visual authorization`() {
        val first = script(clickAction(node())).steps.single()
        val gap = first.copy(action = RecordedAction("recording.gap", buildJsonObject {
            put("event", JsonPrimitive("click"))
        }))
        val secret = first.copy(action = RecordedAction("ui.setText", buildJsonObject {
            put("secretRef", JsonPrimitive("LOGIN_PASSWORD"))
        }))
        val home = first.copy(action = RecordedAction("ui.home", JsonObject(emptyMap())))
        for (blocked in listOf(gap, secret, home, visualScript().steps.single())) {
            val gateway = FakeGateway(
                snapshots = mutableListOf(success(node())),
                executions = mutableListOf(success(ActionExecution(route = ActionRoute.NODE_ACTION))),
                displayId = 3,
            )
            var authorizations = 0
            val report = ReplayEngine(gateway, secretResolver(null), time = FakeTime()).replay(
                script(first.action).copy(steps = listOf(blocked.copy(id = "off", enabled = false), first)),
                visualAuthorizationProvider = {
                    authorizations += 1
                    null
                },
            )
            assertTrue("${blocked.action.type}: $report", report.succeeded)
            assertEquals(ReplayStepStatus.SKIPPED, report.steps.first().status)
            assertEquals(0, authorizations)
            assertEquals(1, gateway.executed.size)
        }
    }

    @Test
    fun `a failed step still stops later steps after a skipped one`() {
        val first = script(clickAction(node())).steps.single()
        val gateway = FakeGateway(
            snapshots = mutableListOf(success(node())),
            executions = mutableListOf(
                AccessibilityResult.Failure(AccessibilityErrorCode.GESTURE_FAILED, "rejected"),
            ),
        )
        val report = engine(gateway).replay(
            script(first.action).copy(
                steps = listOf(first.copy(id = "off", enabled = false), first, first.copy(id = "never")),
            ),
        )
        assertFalse(report.succeeded)
        assertEquals(listOf(ReplayStepStatus.SKIPPED, ReplayStepStatus.FAILED), report.steps.map { it.status })
    }

    @Test
    fun `a script with every step disabled never claims success`() {
        val first = script(clickAction(node())).steps.single().copy(enabled = false)
        val gateway = FakeGateway(mutableListOf(success(node())))
        val report = engine(gateway).replay(
            script(first.action).copy(steps = listOf(first, first.copy(id = "second"))),
        )
        assertFalse(report.succeeded)
        assertFalse(report.requiresIntervention)
        assertEquals(listOf(ReplayStepStatus.SKIPPED, ReplayStepStatus.SKIPPED), report.steps.map { it.status })
        assertEquals(setOf("NO_ENABLED_STEPS"), report.steps.map { it.errorCode }.toSet())
        assertTrue(gateway.executed.isEmpty())
        assertEquals(1, gateway.snapshots.size)
    }

    @Test
    fun `semantic action executes when exactly one node matches`() {
        val node = node(resourceId = "com.example:id/save")
        val gateway = FakeGateway(snapshots = mutableListOf(success(node)))
        val engine = engine(gateway)

        val report = engine.replay(script(action = clickAction(node)))

        assertTrue(report.succeeded)
        assertEquals(1, gateway.executed.size)
        assertEquals(ActionRoute.NODE_ACTION.name, report.steps.single().route)
    }

    @Test
    fun `ambiguous semantic selector fails before any action executes`() {
        val target = node(resourceId = "com.example:id/save")
        val root = node(
            resourceId = "com.example:id/root",
            className = "android.widget.FrameLayout",
            children = listOf(target, target),
        )
        val gateway = FakeGateway(snapshots = mutableListOf(success(root)))
        val engine = engine(gateway)

        val report = engine.replay(script(action = clickAction(target)))

        assertFalse(report.succeeded)
        assertEquals("SELECTOR_AMBIGUOUS", report.steps.single().errorCode)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `missing secret stops before execution and never exposes a literal`() {
        val gateway = FakeGateway()
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            time = FakeTime(),
        )
        val action = RecordedAction(
            type = "ui.setText",
            params = buildJsonObject {
                put("target", clickAction(node()).params.getValue("target"))
                put("secretRef", JsonPrimitive("password"))
            },
        )

        val report = engine.replay(script(action = action))

        assertFalse(report.succeeded)
        assertEquals("SECRET_REQUIRED", report.steps.single().errorCode)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `per replay secret is resolved without mutating the script BitsUT`() {
        val target = node(className = "android.widget.EditText")
        val gateway = FakeGateway(snapshots = mutableListOf(success(target)))
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            time = FakeTime(),
        )
        val action = RecordedAction(
            type = "ui.setText",
            params = buildJsonObject {
                put("target", clickAction(target).params.getValue("target"))
                put("secretRef", JsonPrimitive("account.password"))
            },
        )
        val script = script(action = action)

        val report = engine.replay(
            script = script,
            secrets = mapOf("account.password" to "run-only-value"),
        )

        assertTrue(report.succeeded)
        assertEquals(
            "run-only-value",
            gateway.executed.single().params.getValue("text").jsonPrimitive.content,
        )
        assertFalse("secretRef" in gateway.executed.single().params)
        assertTrue("secretRef" in script.steps.single().action.params)
        assertFalse("text" in script.steps.single().action.params)
    }

    @Test
    fun `recorded package wait is evaluated without dispatching an action`() {
        val gateway = FakeGateway(snapshots = mutableListOf(success(node())))
        val engine = engine(gateway)
        val action = RecordedAction(
            type = "ui.wait",
            params = buildJsonObject {
                put("kind", JsonPrimitive("package"))
                put("operator", JsonPrimitive("equals"))
                put("expected", JsonPrimitive("com.example"))
                put("timeoutMs", JsonPrimitive(500))
            },
        )

        val report = engine.replay(script(action = action))

        assertTrue(report.succeeded)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `ui wait condition timeout fails without dispatching an action BitsUT`() {
        val gateway = FakeGateway(
            snapshots = mutableListOf(
                success(node()),
                success(node()),
                success(node()),
            ),
        )
        val engine = engine(gateway)
        val action = RecordedAction(
            type = "ui.wait",
            params = buildJsonObject {
                put("kind", JsonPrimitive("package"))
                put("operator", JsonPrimitive("equals"))
                put("expected", JsonPrimitive("com.example.auth"))
                put("timeoutMs", JsonPrimitive(200))
            },
        )

        val report = engine.replay(script(action = action))

        assertFalse(report.succeeded)
        assertEquals("CONDITION_TIMEOUT", report.steps.single().errorCode)
        assertEquals(1, report.steps.single().attempts)
        assertEquals(listOf(100L, 100L), (engineTime as FakeTime).sleeps)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `snapshot failure does not satisfy a missing node condition BitsUT`() {
        val gateway = FakeGateway(
            snapshots = mutableListOf(
                AccessibilityResult.Failure(
                    code = AccessibilityErrorCode.SNAPSHOT_FAILED,
                    message = "Snapshot failed",
                    retryable = true,
                ),
            ),
        )
        val engine = engine(gateway)
        val action = RecordedAction(
            type = "ui.wait",
            params = buildJsonObject {
                put("kind", JsonPrimitive("node"))
                put("operator", JsonPrimitive("notExists"))
                put("target", clickAction(node()).params.getValue("target"))
                put("timeoutMs", JsonPrimitive(0))
            },
        )

        val report = engine.replay(script(action = action))

        assertFalse(report.succeeded)
        assertEquals("SNAPSHOT_FAILED", report.steps.single().errorCode)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `multi target action rejects an active package outside the script BitsUT`() {
        val gateway = FakeGateway(
            snapshots = MutableList(30) { success(node(packageName = "com.other")) },
        )
        val engine = engine(gateway)

        val report = engine.replay(
            script(
                action = RecordedAction("ui.back", JsonObject(emptyMap())),
                targetPackages = listOf("com.example", "com.example.auth"),
            ),
        )

        assertFalse(report.succeeded)
        assertEquals("PACKAGE_NOT_ALLOWED", report.steps.single().errorCode)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `multi target wait rejects an active package outside the script BitsUT`() {
        val gateway = FakeGateway(
            snapshots = MutableList(30) { success(node(packageName = "com.other")) },
        )
        val engine = engine(gateway)
        val action = RecordedAction(
            type = "ui.wait",
            params = buildJsonObject {
                put("kind", JsonPrimitive("package"))
                put("operator", JsonPrimitive("equals"))
                put("expected", JsonPrimitive("com.example.auth"))
                put("timeoutMs", JsonPrimitive(500))
            },
        )

        val report = engine.replay(
            script(
                action = action,
                targetPackages = listOf("com.example", "com.example.auth"),
            ),
        )

        assertFalse(report.succeeded)
        assertEquals("PACKAGE_NOT_ALLOWED", report.steps.single().errorCode)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `visual provenance fails closed when explicit port is unavailable BitsUT`() {
        val gateway = FakeGateway()
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            time = FakeTime(),
        )

        val report = engine.replay(visualScript())

        assertFalse(report.succeeded)
        assertEquals(
            ExplicitVisualReplayErrorCode.VISUAL_REPLAY_UNAVAILABLE.name,
            report.steps.single().errorCode,
        )
        assertTrue(gateway.executed.isEmpty())
        assertTrue(gateway.snapshots.isEmpty())
    }

    @Test
    fun `visual run port still requires a current authorization provider BitsUT`() {
        val gateway = FakeGateway()
        var calls = 0
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            explicitVisualReplay = FakeVisualRunPort {
                calls += 1
                error("visual port must not run without current authorization")
            },
            time = FakeTime(),
        )

        val report = engine.replay(visualScript())

        assertFalse(report.succeeded)
        assertEquals(
            ExplicitVisualReplayErrorCode.VISUAL_REBIND_REQUIRED.name,
            report.steps.single().errorCode,
        )
        assertEquals(0, calls)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `visual provenance uses explicit port without semantic gateway BitsUT`() {
        val gateway = FakeGateway()
        var calls = 0
        val visualTime = FakeTime()
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            explicitVisualReplay = FakeVisualRunPort {
                calls += 1
                ExplicitVisualReplayResult.Success(
                    action = ExplicitVisualAction.Tap(ScreenPoint(100, 200)),
                    execution = ActionExecution(route = ActionRoute.COORDINATE_GESTURE),
                )
            },
            time = visualTime,
        )

        val report = engine.replay(
            visualScript(),
            visualAuthorizationProvider = visualAuthorizationProvider(),
        )

        assertTrue(report.succeeded)
        assertEquals(1, calls)
        assertEquals(ActionRoute.COORDINATE_GESTURE.name, report.steps.single().route)
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `post verification failure is not retried after one visual commit BitsUT`() {
        val gateway = FakeGateway()
        var calls = 0
        val visualTime = FakeTime()
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            explicitVisualReplay = FakeVisualRunPort {
                calls += 1
                ExplicitVisualReplayResult.Failure(
                    code = ExplicitVisualReplayErrorCode.POST_ACTION_VERIFICATION_FAILED,
                    message = "verification failed",
                    actionCommitCount = 1,
                )
            },
            time = visualTime,
        )

        val report = engine.replay(
            visualScript(
                retry = RetryPolicy(maxAttempts = 5, backoffMs = 100),
            ),
            visualAuthorizationProvider = visualAuthorizationProvider(),
        )

        assertFalse(report.succeeded)
        assertEquals(1, calls)
        assertEquals(1, report.steps.single().attempts)
        assertTrue(visualTime.sleeps.isEmpty())
        assertTrue(gateway.executed.isEmpty())
    }

    @Test
    fun `visual precondition failure prevents explicit port call BitsUT`() {
        val gateway = FakeGateway(
            snapshots = mutableListOf(success(node(packageName = "com.example"))),
        )
        var calls = 0
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            explicitVisualReplay = FakeVisualRunPort {
                calls += 1
                error("visual port must not run")
            },
            time = FakeTime(),
        )
        val script = visualScript().let { source ->
            source.copy(
                steps = source.steps.map { step ->
                    step.copy(
                        waitBefore = RecordedPredicate(
                            kind = "package",
                            operator = "equals",
                            expected = JsonPrimitive("com.other"),
                            timeoutMs = 0,
                        ),
                    )
                },
            )
        }

        val report = engine.replay(
            script,
            visualAuthorizationProvider = visualAuthorizationProvider(),
        )

        assertFalse(report.succeeded)
        assertEquals("CONDITION_TIMEOUT", report.steps.single().errorCode)
        assertEquals(0, report.steps.single().attempts)
        assertEquals(0, calls)
    }

    @Test
    fun `visual postcondition timeout does not repeat committed action BitsUT`() {
        val gateway = FakeGateway(
            snapshots = mutableListOf(success(node(packageName = "com.example"))),
        )
        var calls = 0
        val engine = ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver(null),
            explicitVisualReplay = FakeVisualRunPort {
                calls += 1
                ExplicitVisualReplayResult.Success(
                    action = ExplicitVisualAction.Tap(ScreenPoint(100, 200)),
                    execution = ActionExecution(route = ActionRoute.COORDINATE_GESTURE),
                )
            },
            time = FakeTime(),
        )
        val script = visualScript(
            retry = RetryPolicy(maxAttempts = 5, backoffMs = 100),
        ).let { source ->
            source.copy(
                steps = source.steps.map { step ->
                    step.copy(
                        waitAfter = RecordedPredicate(
                            kind = "package",
                            operator = "equals",
                            expected = JsonPrimitive("com.other"),
                            timeoutMs = 0,
                        ),
                    )
                },
            )
        }

        val report = engine.replay(
            script,
            visualAuthorizationProvider = visualAuthorizationProvider(),
        )

        assertFalse(report.succeeded)
        assertEquals("CONDITION_TIMEOUT", report.steps.single().errorCode)
        assertEquals(1, report.steps.single().attempts)
        assertEquals(1, calls)
    }

    private var engineTime: ReplayTime = FakeTime()

    private fun engine(gateway: FakeGateway): ReplayEngine {
        engineTime = FakeTime()
        return ReplayEngine(
            gateway = gateway,
            secretResolver = secretResolver("resolved-secret"),
            time = engineTime,
        )
    }

    private fun secretResolver(value: String?): SecretResolver =
        object : SecretResolver {
            override fun resolve(alias: String): String? = value
        }

    private fun script(
        action: RecordedAction,
        retry: RetryPolicy = RetryPolicy(maxAttempts = 1, backoffMs = 0),
        targetPackages: List<String> = listOf("com.example"),
    ) = AutomationScript(
        id = "script",
        name = "Replay",
        targetPackages = targetPackages,
        createdAt = "2026-07-18T00:00:00Z",
        steps = listOf(
            RecordedStep(
                id = "step",
                recordedAtMs = 0,
                action = action,
                retry = retry,
            ),
        ),
    )

    private fun visualScript(
        retry: RetryPolicy = RetryPolicy(maxAttempts = 1, backoffMs = 0),
    ) = AutomationScript(
        id = "visual-script",
        name = "Visual replay",
        targetPackages = listOf("com.example"),
        createdAt = "2026-07-18T00:00:00Z",
        environment = ScriptEnvironment(
            logicalWidth = 1_080,
            logicalHeight = 2_400,
            densityDpi = 420,
            rotation = 0,
        ),
        steps = listOf(
            RecordedStep(
                id = "visual-step",
                provenance = RecordingProvenance.VISUAL,
                action = RecordedAction(
                    type = "ui.tap",
                    params = buildJsonObject {
                        put("x", JsonPrimitive(540))
                        put("y", JsonPrimitive(1_200))
                    },
                ),
                visualTarget = VisualTarget(
                    normalizedPoint = NormalizedPoint(0.5, 0.5),
                    confidence = 0.95,
                    source = RecordingProvenance.VISUAL,
                    observationId = "123e4567-e89b-42d3-a456-426614174045",
                    imageSha256 = "a".repeat(64),
                ),
                retry = retry,
            ),
        ),
    )

    private fun visualAuthorizationProvider() = VisualReplayAuthorizationProvider { request ->
        FakeVisualRunAuthorization(
            VisualReplayRunBinding(
                runId = request.runId,
                scriptId = request.scriptId,
                scriptRevision = request.scriptRevision,
                deviceSerial = "emulator-5554",
                authorizedAtMs = request.requestedAtMs,
                expiresAtMs = request.requestedAtMs + 10_000,
                visualStepIds = request.visualStepIds,
            ),
        )
    }

    private fun clickAction(node: UiNodeSnapshot): RecordedAction =
        requireNotNull(
            RecordingEventMapper().map(
                RecordingEvent(
                    type = RecordingEventType.CLICK,
                    eventTimeMs = 1,
                    packageName = "com.example",
                    source = node,
                ),
            ),
        ).action

    private fun node(
        resourceId: String = "com.example:id/action",
        className: String = "android.widget.Button",
        packageName: String = "com.example",
        children: List<UiNodeSnapshot> = emptyList(),
    ) = UiNodeSnapshot(
        packageName = packageName,
        className = className,
        resourceId = resourceId,
        text = null,
        contentDescription = null,
        bounds = UiBounds(0, 0, 100, 50),
        actions = emptySet(),
        state = UiNodeState(
            enabled = true,
            clickable = true,
            visibleToUser = true,
        ),
        children = children,
    )

    private fun <T> success(value: T): AccessibilityResult.Success<T> =
        AccessibilityResult.Success(value)

    private class FakeGateway(
        val snapshots: MutableList<AccessibilityResult<UiNodeSnapshot>> = mutableListOf(),
        val executions: MutableList<AccessibilityResult<ActionExecution>> = mutableListOf(
            AccessibilityResult.Success(
                ActionExecution(
                    route = ActionRoute.NODE_ACTION,
                    matchScore = 1.0,
                ),
            ),
        ),
        override val displayId: Int? = null,
    ) : ReplayGateway {
        val executed = mutableListOf<RecordedAction>()
        var pendingChecksAfterClick = 0
        override fun hasPendingAction(): Boolean =
            executed.isNotEmpty() && pendingChecksAfterClick-- > 0

        override fun snapshot(expectedPackage: String?): AccessibilityResult<UiNodeSnapshot> =
            snapshots.removeFirstOrNull()
                ?: AccessibilityResult.Failure(
                    code = AccessibilityErrorCode.WINDOW_UNAVAILABLE,
                    message = "No snapshot",
                    retryable = true,
                )

        override fun execute(action: RecordedAction): AccessibilityResult<ActionExecution> {
            executed += action
            return executions.removeFirstOrNull()
                ?: AccessibilityResult.Failure(
                    code = AccessibilityErrorCode.ACTION_FAILED,
                    message = "No execution result",
                )
        }
    }

    private class FakeTime : ReplayTime {
        var now = 1_000L
        val sleeps = mutableListOf<Long>()

        override fun nowMs(): Long = now

        override fun sleep(ms: Long) {
            sleeps += ms
            now += ms
        }
    }

    /** 测试端口只验证 ReplayEngine 的运行授权生命周期，不替代 production rebind。 */
    private class FakeVisualRunPort(
        private val replayBlock: (dev.aiauto.android.automation.recording.replay.visual.VisualReplayRequest) ->
            ExplicitVisualReplayResult,
    ) : ExplicitVisualReplayPort, VisualReplayRunPort {
        private var authorization: VisualReplayRunAuthorization? = null

        override fun beginRun(
            request: VisualReplayRunRequest,
            authorizationRequest: VisualReplayAuthorizationRequest,
            authorization: VisualReplayRunAuthorization?,
        ): Boolean {
            if (
                authorization == null ||
                authorization.binding.runId != request.runId ||
                authorization.binding.scriptId != authorizationRequest.scriptId
            ) {
                authorization?.close()
                return false
            }
            this.authorization = authorization
            return true
        }

        override fun replay(
            request: dev.aiauto.android.automation.recording.replay.visual.VisualReplayRequest,
        ): ExplicitVisualReplayResult = replayBlock(request)

        override fun endRun() {
            authorization?.close()
            authorization = null
        }
    }

    private class FakeVisualRunAuthorization(
        override val binding: VisualReplayRunBinding,
    ) : VisualReplayRunAuthorization {
        override fun currentDeviceSerial(): String = binding.deviceSerial

        override fun acquire(
            request: VisualReplayRebindRequest,
        ): AuthorizedVisualReplayStepLease? = null

        override fun verifyAfter(
            lease: AuthorizedVisualReplayStepLease,
            request: VisualReplayVerificationRequest,
        ): VisualReplayVerification? = null

        override fun close() = Unit
    }
}
