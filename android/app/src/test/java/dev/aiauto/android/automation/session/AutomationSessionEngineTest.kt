package dev.aiauto.android.automation.session

/**
 * 测试用途：验证 AutomationSessionEngine 的功能契约、失败语义及自动化安全边界。
 */

import dev.aiauto.android.provider.ProviderAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutomationSessionEngineTest {
    @Test
    fun `start forwards screenshot authorization only to planning BitsUT`() = runTest {
        var planRequest: SessionPlanRequest? = null
        val engine = engine(
            observer = FakeObserver(),
            planner = SessionPlanner {
                planRequest = it
                SessionPlannedAction(finishAction("done"))
            },
            executor = FakeExecutor(),
        )

        engine.start(
            SessionRequest(
                task = "Inspect the inbox",
                targetPackage = TARGET_PACKAGE,
                screenshotsAllowed = true,
            ),
        )

        assertTrue(requireNotNull(planRequest).screenshotsAllowed)
    }

    @Test
    fun `start completes after one action and post execution observation BitsUT`() = runTest {
        val observer = FakeObserver()
        val planner = QueuePlanner(
            mutableListOf(
                action("ui.back"),
                finishAction("done"),
            ),
        )
        val executor = FakeExecutor()
        val engine = engine(observer, planner, executor)

        engine.start(request())

        assertEquals(SessionPhase.Completed, engine.state.value.phase)
        assertEquals("done", engine.state.value.completionSummary)
        assertEquals(4, observer.calls)
        assertEquals(listOf("ui.back"), executor.actionTypes)
        assertTrue(engine.state.value.audit.none { it.message.contains("params") })
    }

    @Test
    fun `start blocks unsupported provider action before execution BitsUT`() = runTest {
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(mutableListOf(action("shell.exec"))),
            executor = executor,
        )

        engine.start(request())

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("unsupported"))
        assertTrue(executor.actionTypes.isEmpty())
    }

    @Test
    fun `start waits for explicit confirmation before send action BitsUT`() = runTest {
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(
                mutableListOf(
                    semanticClick("Send message"),
                    finishAction("sent"),
                ),
            ),
            executor = executor,
        )
        val job = launch { engine.start(request()) }

        runCurrent()
        assertEquals(SessionPhase.AwaitingConfirmation, engine.state.value.phase)
        assertTrue(executor.actionTypes.isEmpty())

        engine.confirmPendingAction(engine.pendingConfirmationId(), approved = true)
        advanceUntilIdle()

        assertEquals(SessionPhase.Completed, engine.state.value.phase)
        assertEquals(listOf("ui.click"), executor.actionTypes)
        job.join()
    }

    @Test
    fun `start stops when user rejects pending action BitsUT`() = runTest {
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(mutableListOf(semanticClick("Delete item"))),
            executor = executor,
        )
        val job = launch { engine.start(request()) }

        runCurrent()
        engine.confirmPendingAction(engine.pendingConfirmationId(), approved = false)
        advanceUntilIdle()

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("rejected"))
        assertTrue(executor.actionTypes.isEmpty())
        job.join()
    }

    @Test
    fun `duplicate confirmation cannot approve the next risky action BitsUT`() = runTest {
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(
                mutableListOf(
                    semanticClick("Send message"),
                    semanticClick("Delete item"),
                    finishAction("done"),
                ),
            ),
            executor = executor,
        )
        val job = launch { engine.start(request()) }

        runCurrent()
        val firstConfirmationId = engine.pendingConfirmationId()
        engine.confirmPendingAction(firstConfirmationId, approved = true)
        engine.confirmPendingAction(firstConfirmationId, approved = true)
        runCurrent()

        assertEquals(SessionPhase.AwaitingConfirmation, engine.state.value.phase)
        assertEquals(2, engine.state.value.step)
        assertEquals(listOf("ui.click"), executor.actionTypes)

        engine.confirmPendingAction(firstConfirmationId, approved = true)
        runCurrent()
        assertEquals(SessionPhase.AwaitingConfirmation, engine.state.value.phase)

        engine.confirmPendingAction(engine.pendingConfirmationId(), approved = true)
        advanceUntilIdle()

        assertEquals(SessionPhase.Completed, engine.state.value.phase)
        assertEquals(listOf("ui.click", "ui.click"), executor.actionTypes)
        job.join()
    }

    @Test
    fun `start blocks payment task before observation planning or execution BitsUT`() = runTest {
        val observer = FakeObserver()
        val planner = QueuePlanner(mutableListOf(finishAction("unexpected")))
        val executor = FakeExecutor()
        val engine = engine(observer, planner, executor)

        engine.start(request(task = "Pay the outstanding invoice"))

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertEquals(0, observer.calls)
        assertEquals(0, planner.calls)
        assertTrue(executor.actionTypes.isEmpty())
    }

    @Test
    fun `start fails when observer reports a different active package BitsUT`() = runTest {
        val observer = FakeObserver(activePackage = "com.other.app")
        val planner = QueuePlanner(mutableListOf(finishAction("unexpected")))
        val engine = engine(observer, planner, FakeExecutor())

        engine.start(request())

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("active package"))
        assertEquals(0, planner.calls)
    }

    @Test
    fun `start rechecks target package immediately before execution BitsUT`() = runTest {
        var observations = 0
        val observer = SessionObserver {
            observations += 1
            SessionObservation(
                activePackage = if (observations == 1) TARGET_PACKAGE else "com.other.app",
                uiSummary = "package=$TARGET_PACKAGE",
            )
        }
        val executor = FakeExecutor()
        val engine = engine(
            observer = observer,
            planner = QueuePlanner(mutableListOf(action("ui.back"))),
            executor = executor,
        )

        engine.start(request())

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("active package"))
        assertTrue(executor.actionTypes.isEmpty())
    }

    @Test
    fun `start stops repeated actions before another execution BitsUT`() = runTest {
        val repeated = action("ui.back")
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(
                mutableListOf(repeated, repeated, repeated, finishAction("unexpected")),
            ),
            executor = executor,
            limits = limits(repeatedActionLimit = 3),
        )

        engine.start(request())

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("repeated"))
        assertEquals(listOf("ui.back", "ui.back"), executor.actionTypes)
    }

    @Test
    fun `start detects structurally identical actions with different key order BitsUT`() = runTest {
        val first = ProviderAction(
            type = "ui.scroll",
            params = buildJsonObject {
                put("direction", "down")
                put("amount", 0.5)
            },
        )
        val second = ProviderAction(
            type = "ui.scroll",
            params = buildJsonObject {
                put("amount", 0.5)
                put("direction", "down")
            },
        )
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(mutableListOf(first, second)),
            executor = executor,
            limits = limits(repeatedActionLimit = 2),
        )

        engine.start(request())

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("repeated"))
        assertEquals(listOf("ui.scroll"), executor.actionTypes)
    }

    @Test
    fun `start converts per step timeout into failed state BitsUT`() = runTest {
        val planner = SessionPlanner {
            kotlinx.coroutines.delay(5_000)
            SessionPlannedAction(finishAction("late"))
        }
        val engine = engine(
            observer = FakeObserver(),
            planner = planner,
            executor = FakeExecutor(),
            limits = limits(stepTimeoutMs = 500, totalTimeoutMs = 5_000),
        )

        engine.start(request())

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("per-step"))
    }

    @Test
    fun `start times out while awaiting confirmation BitsUT`() = runTest {
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(mutableListOf(semanticClick("Send message"))),
            executor = FakeExecutor(),
            limits = limits(stepTimeoutMs = 500, totalTimeoutMs = 1_000),
        )
        val job = launch { engine.start(request()) }

        runCurrent()
        assertEquals(SessionPhase.AwaitingConfirmation, engine.state.value.phase)
        advanceUntilIdle()

        assertEquals(SessionPhase.Failed, engine.state.value.phase)
        assertTrue(engine.state.value.failureMessage!!.contains("total time"))
        job.join()
    }

    @Test
    fun `pause prevents execution until resume BitsUT`() = runTest {
        val plannedAction = CompletableDeferred<ProviderAction>()
        val planner = QueuePlanner(
            mutableListOf(action("ui.back"), finishAction("done")),
            firstActionGate = plannedAction,
        )
        val executor = FakeExecutor()
        val engine = engine(FakeObserver(), planner, executor)
        val job = launch { engine.start(request()) }

        runCurrent()
        engine.pause()
        plannedAction.complete(action("ui.back"))
        runCurrent()

        assertEquals(SessionPhase.Paused, engine.state.value.phase)
        assertTrue(executor.actionTypes.isEmpty())

        engine.resume()
        advanceUntilIdle()
        assertEquals(listOf("ui.back"), executor.actionTypes)
        assertEquals(SessionPhase.Completed, engine.state.value.phase)
        job.join()
    }

    @Test
    fun `stop changes state synchronously and prevents execution BitsUT`() = runTest {
        val planner = SessionPlanner {
            awaitCancellation()
        }
        val executor = FakeExecutor()
        val engine = engine(FakeObserver(), planner, executor)
        val job = launch { engine.start(request()) }

        runCurrent()
        engine.stop()

        assertEquals(SessionPhase.Stopped, engine.state.value.phase)
        assertFalse(engine.state.value.isRunning)
        assertEquals(null, engine.state.value.pendingConfirmation)
        assertEquals(null, engine.state.value.observationSummary)
        assertTrue(executor.actionTypes.isEmpty())
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test
    fun `stop cancels confirmation wait and clears pending action BitsUT`() = runTest {
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(mutableListOf(semanticClick("Send message"))),
            executor = executor,
        )
        val job = launch { engine.start(request()) }

        runCurrent()
        assertEquals(SessionPhase.AwaitingConfirmation, engine.state.value.phase)
        assertTrue(engine.state.value.pendingConfirmation != null)

        engine.stop()
        job.join()

        assertEquals(SessionPhase.Stopped, engine.state.value.phase)
        assertEquals(null, engine.state.value.pendingConfirmation)
        assertTrue(executor.actionTypes.isEmpty())
        assertTrue(job.isCancelled)
    }

    @Test
    fun `target app touch stops active session before executor submission BitsUT`() = runTest {
        val plannedAction = CompletableDeferred<ProviderAction>()
        val executor = FakeExecutor()
        val engine = engine(
            observer = FakeObserver(),
            planner = QueuePlanner(
                actions = mutableListOf(action("ui.back")),
                firstActionGate = plannedAction,
            ),
            executor = executor,
        )
        val job = launch { engine.start(request()) }

        runCurrent()
        assertEquals(SessionPhase.Planning, engine.state.value.phase)

        assertTrue(AutomationSessionRuntime.notifyUserTouch(TARGET_PACKAGE))
        assertEquals(SessionPhase.Stopped, engine.state.value.phase)
        assertEquals(
            "Session stopped because the user touched the target app.",
            engine.state.value.audit.last().message,
        )
        plannedAction.complete(action("ui.back"))
        advanceUntilIdle()

        assertEquals(SessionPhase.Stopped, engine.state.value.phase)
        assertEquals(
            "Session stopped because the user touched the target app.",
            engine.state.value.audit.last().message,
        )
        assertTrue(executor.actionTypes.isEmpty())
        assertFalse(AutomationSessionRuntime.isScreenshotAuthorized(TARGET_PACKAGE))
        assertEquals(null, AutomationSessionRuntime.activeSessionId(TARGET_PACKAGE))
        job.join()
    }

    @Test
    fun `external cancellation propagates without becoming failed state BitsUT`() = runTest {
        val engine = engine(
            observer = FakeObserver(),
            planner = SessionPlanner { awaitCancellation() },
            executor = FakeExecutor(),
        )
        val job = launch { engine.start(request()) }

        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(SessionPhase.Planning, engine.state.value.phase)
    }

    @Test
    fun `virtual display never exempts the harness and keeps the selected screen`() = runTest {
        val planner = QueuePlanner(mutableListOf(finishAction("done")))
        val engine = engine(FakeObserver("dev.aiauto.android"), planner, FakeExecutor())
        engine.start(request().copy(displayId = 4))
        assertEquals(0, planner.calls)
        assertEquals(SessionPhase.Stopped, engine.state.value.phase)
        assertEquals(4, engine.state.value.displayId)
    }

    @Test
    fun `virtual launch and global actions never reach an executor`() = runTest {
        for (type in listOf("app.launch", "ui.back", "ui.home", "ui.recents")) {
            val executor = FakeExecutor()
            val engine = engine(FakeObserver(), QueuePlanner(mutableListOf(action(type))), executor)
            engine.start(request().copy(displayId = 4))
            assertTrue(executor.actionTypes.isEmpty())
            assertTrue(engine.state.value.failureMessage.orEmpty().contains(
                if (type == "app.launch") "电脑" else "全局",
            ))
        }
    }

    @Test
    fun `same package intervention is display scoped including screenshot authorization`() = runTest {
        for (display in listOf(4, 0)) {
            val gate = CompletableDeferred<ProviderAction>()
            val engine = engine(FakeObserver(), QueuePlanner(mutableListOf(finishAction("done")), gate), FakeExecutor())
            val job = launch { engine.start(request().copy(displayId = display, screenshotsAllowed = true)) }
            runCurrent()
            try {
                assertFalse(AutomationSessionRuntime.notifyUserTouch(TARGET_PACKAGE, 4 - display))
                assertEquals(SessionPhase.Planning, engine.state.value.phase)
                assertEquals(display == 0, AutomationSessionRuntime.isScreenshotAuthorized(TARGET_PACKAGE))
                assertTrue(AutomationSessionRuntime.notifyUserTouch(TARGET_PACKAGE, display))
                if (display == 0) {
                    assertEquals(SessionPhase.Stopped, engine.state.value.phase)
                } else {
                    gate.complete(finishAction("done"))
                    runCurrent()
                    assertEquals(SessionPhase.Paused, engine.state.value.phase)
                    engine.resume()
                    runCurrent()
                    assertEquals(SessionPhase.Completed, engine.state.value.phase)
                }
            } finally {
                engine.stop()
                job.join()
            }
        }
    }

    @Test
    fun `takeover during confirmation pauses without granting or dropping consent`() = runTest {
        val executor = FakeExecutor()
        val engine = engine(
            FakeObserver(),
            QueuePlanner(mutableListOf(semanticClick("Send message"), finishAction("done"))),
            executor,
        )
        val job = launch { engine.start(request().copy(displayId = 4)) }
        try {
            runCurrent()
            val pending = engine.pendingConfirmationId()
            assertTrue(AutomationSessionRuntime.notifyUserTouch(TARGET_PACKAGE, 4))
            assertEquals(SessionPhase.Paused, engine.state.value.phase)
            engine.confirmPendingAction(pending, true)
            engine.resume()
            runCurrent()
            assertTrue(executor.actionTypes.isEmpty())
            assertEquals(SessionPhase.AwaitingConfirmation, engine.state.value.phase)
            engine.confirmPendingAction(pending, false)
            runCurrent()
            assertTrue(executor.actionTypes.isEmpty())
            assertEquals(SessionPhase.Failed, engine.state.value.phase)
        } finally {
            engine.stop()
            job.join()
        }
    }

    @Test
    fun `screen off pauses primary but stops secondary even during planning`() = runTest {
        for (display in listOf(4, 0)) {
            val executor = FakeExecutor()
            val engine = engine(FakeObserver(), SessionPlanner { awaitCancellation() }, executor)
            val job = launch { engine.start(request().copy(displayId = display)) }
            runCurrent()
            engine.onScreenOff(display)
            runCurrent()
            if (display > 0) {
                assertEquals(SessionPhase.Stopped, engine.state.value.phase)
                assertEquals(LOCKED_MESSAGE, engine.state.value.failureMessage)
            } else {
                assertEquals(SessionPhase.Paused, engine.state.value.phase)
                engine.stop()
            }
            assertTrue(executor.actionTypes.isEmpty())
            job.join()
        }
    }

    private fun engine(
        observer: SessionObserver,
        planner: SessionPlanner,
        executor: SessionExecutor,
        limits: SessionLimits = limits(),
    ) = AutomationSessionEngine(
        observer = observer,
        planner = planner,
        executor = executor,
        riskPolicy = AutomationRiskPolicy(setOf(TARGET_PACKAGE)),
        limits = limits,
    )

    private fun request(
        task: String = "Open the inbox",
        targetPackage: String = TARGET_PACKAGE,
    ) = SessionRequest(task = task, targetPackage = targetPackage)

    private fun AutomationSessionEngine.pendingConfirmationId(): Int =
        requireNotNull(state.value.pendingConfirmation).id

    private fun limits(
        stepTimeoutMs: Long = 1_000,
        totalTimeoutMs: Long = 10_000,
        repeatedActionLimit: Int = 3,
    ) = SessionLimits(
        maxSteps = 10,
        stepTimeoutMs = stepTimeoutMs,
        totalTimeoutMs = totalTimeoutMs,
        repeatedActionLimit = repeatedActionLimit,
    )

    private fun action(type: String) = ProviderAction(type, buildJsonObject {})

    private fun finishAction(summary: String) = ProviderAction(
        type = "task.finish",
        params = buildJsonObject { put("summary", summary) },
    )

    private fun semanticClick(value: String) = ProviderAction(
        type = "ui.click",
        params = buildJsonObject {
            put(
                "target",
                buildJsonObject {
                    put("packageName", TARGET_PACKAGE)
                    put(
                        "fingerprint",
                        buildJsonObject {
                            put("text", JsonPrimitive(value))
                        },
                    )
                },
            )
        },
    )

    private class FakeObserver(
        private val activePackage: String = TARGET_PACKAGE,
    ) : SessionObserver {
        var calls = 0

        override suspend fun observe(request: SessionRequest): SessionObservation {
            calls += 1
            return SessionObservation(
                activePackage = activePackage,
                uiSummary = "package=$activePackage\n- role=Button text=Continue",
            )
        }
    }

    private class QueuePlanner(
        private val actions: MutableList<ProviderAction>,
        private val firstActionGate: CompletableDeferred<ProviderAction>? = null,
    ) : SessionPlanner {
        var calls = 0

        override suspend fun plan(request: SessionPlanRequest): SessionPlannedAction {
            calls += 1
            if (calls == 1 && firstActionGate != null) {
                firstActionGate.await()
            }
            return SessionPlannedAction(actions.removeFirst())
        }
    }

    private class FakeExecutor : SessionExecutor {
        val actionTypes = mutableListOf<String>()

        override suspend fun execute(
            action: ProviderAction,
            request: SessionRequest,
        ): SessionExecutionResult {
            actionTypes += action.type
            return SessionExecutionResult("executed ${action.type}")
        }
    }

    private companion object {
        const val TARGET_PACKAGE = "com.example.app"
    }
}
