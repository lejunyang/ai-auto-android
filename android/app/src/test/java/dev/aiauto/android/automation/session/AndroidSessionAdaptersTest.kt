package dev.aiauto.android.automation.session

/**
 * 测试用途：验证 AndroidSessionAdapters 的功能契约、失败语义及自动化安全边界。
 */

import dev.aiauto.android.accessibility.AccessibilityRuntime
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.ActionExecution
import dev.aiauto.android.accessibility.model.ActionRoute
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import dev.aiauto.android.accessibility.model.AccessibilityScreenshot
import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import dev.aiauto.android.provider.AutomationPrompt
import dev.aiauto.android.provider.AutomationProvider
import dev.aiauto.android.provider.ProviderAction
import dev.aiauto.android.provider.ProviderConnectionResult
import dev.aiauto.android.provider.ProviderResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AndroidSessionAdaptersTest {
    @Test
    fun `planner binds semantic target to authorized package BitsUT`() = runTest {
        val provider = FakeProvider(
            ProviderAction(
                type = "ui.click",
                params = buildJsonObject {
                    put(
                        "target",
                        buildJsonObject {
                            put(
                                "selectorCandidates",
                                kotlinx.serialization.json.buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("strategy", "text")
                                            put("value", "Continue")
                                            put("weight", 1.0)
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            ),
        )

        val planned = ProviderSessionPlanner(provider).plan(
            SessionPlanRequest(
                task = "Continue",
                targetPackage = TARGET_PACKAGE,
                observation = SessionObservation(
                    activePackage = TARGET_PACKAGE,
                    uiSummary = "package=$TARGET_PACKAGE",
                ),
                previousActionSummary = null,
            ),
        )

        assertEquals(
            TARGET_PACKAGE,
            planned.action.params.getValue("target")
                .jsonObject
                .getValue("packageName")
                .jsonPrimitive
                .content,
        )
        assertEquals(
            TARGET_PACKAGE,
            provider.lastPrompt!!.uiSummary
                .lineSequence()
                .first()
                .substringAfter(": "),
        )
    }

    @Test
    fun `planner captures one authorized screenshot and clears it after provider returns BitsUT`() =
        runTest {
            val screenshotBytes = byteArrayOf(1, 2, 3, 4)
            val capturedPng = pngBytes(screenshotBytes)
            val provider = FakeProvider(finishAction())
            var captures = 0
            val planner = visualPlanner(provider) {
                captures += 1
                AccessibilityResult.Success(
                    AccessibilityScreenshot(capturedPng, 100, 200, 1L),
                )
            }

            planner.plan(request(screenshotsAllowed = true))

            assertEquals(1, captures)
            assertArrayEquals(pngBytes(screenshotBytes), provider.screenshotAtCall)
            assertEquals(TARGET_PACKAGE, provider.visualAtCall?.foregroundPackage)
            assertEquals(100, provider.visualAtCall?.width)
            assertEquals(200, provider.visualAtCall?.height)
            assertEquals(provider.screenshotAtCall?.size, provider.visualAtCall?.pngSizeBytes)
            assertTrue(provider.visualAtCall?.pngSha256?.length == 64)
            assertTrue(requireNotNull(provider.lastPrompt?.screenshotPng).all { it == 0.toByte() })
            assertTrue(capturedPng.all { it == 0.toByte() })
        }

    @Test
    fun `planner does not capture when screenshot authorization is disabled BitsUT`() = runTest {
        val provider = FakeProvider(finishAction())
        var captures = 0
        val planner = ProviderSessionPlanner(provider) {
            captures += 1
            error("capture must not run")
        }

        planner.plan(request(screenshotsAllowed = false))

        assertEquals(0, captures)
        assertEquals(null, provider.lastPrompt?.screenshotPng)
    }

    @Test
    fun `planner clears screenshot when provider fails BitsUT`() = runTest {
        val screenshotBytes = byteArrayOf(9, 8, 7)
        val capturedPng = pngBytes(screenshotBytes)
        var failedPrompt: AutomationPrompt? = null
        val planner = ProviderSessionPlanner(
            provider = object : AutomationProvider {
                override suspend fun planNextAction(prompt: AutomationPrompt): ProviderResult {
                    failedPrompt = prompt
                    throw IllegalStateException("provider failed")
                }

                override suspend fun testConnection(): ProviderConnectionResult =
                    ProviderConnectionResult.Success
            },
            currentSnapshot = { AccessibilityResult.Success(hierarchy()) },
            acquireAuthorization = { AUTHORIZATION },
            isAuthorizationActive = { it == AUTHORIZATION },
            screenshotCapture = {
                AccessibilityResult.Success(
                    AccessibilityScreenshot(capturedPng, 100, 200, 1L),
                )
            },
        )

        try {
            planner.plan(request(screenshotsAllowed = true))
            fail("Expected provider failure")
        } catch (error: IllegalStateException) {
            assertEquals("provider failed", error.message)
        }
        assertTrue(requireNotNull(failedPrompt?.screenshotPng).all { it == 0.toByte() })
        assertTrue(capturedPng.all { it == 0.toByte() })
    }

    @Test
    fun `planner clears visual image and propagates provider cancellation BitsUT`() = runTest {
        val capturedPng = pngBytes(byteArrayOf(6, 5, 4))
        var cancelledPrompt: AutomationPrompt? = null
        val planner = visualPlanner(
            provider = object : AutomationProvider {
                override suspend fun planNextAction(prompt: AutomationPrompt): ProviderResult {
                    cancelledPrompt = prompt
                    throw CancellationException("cancelled")
                }

                override suspend fun testConnection(): ProviderConnectionResult =
                    ProviderConnectionResult.Success
            },
            screenshotCapture = {
                AccessibilityResult.Success(
                    AccessibilityScreenshot(capturedPng, 100, 200, 1L),
                )
            },
        )

        try {
            planner.plan(request(screenshotsAllowed = true))
            fail("Expected provider cancellation")
        } catch (error: CancellationException) {
            assertEquals("cancelled", error.message)
        }

        assertTrue(requireNotNull(cancelledPrompt?.screenshotPng).all { it == 0.toByte() })
        assertTrue(capturedPng.all { it == 0.toByte() })
    }

    @Test
    fun `planner transfers visual lease to context and closes it with planned action BitsUT`() =
        runTest {
            val capturedPng = pngBytes(byteArrayOf(7, 7, 7))
            var leaseVisibleAtFactory = false
            var contextClosed = false
            val planner = ProviderSessionPlanner(
                provider = FakeProvider(visualTap(capturedPng)),
                currentSnapshot = { AccessibilityResult.Success(hierarchy()) },
                acquireAuthorization = { AUTHORIZATION },
                isAuthorizationActive = { it == AUTHORIZATION },
                visualContextFactory = AuthorizedVisualActionContextFactory {
                        _, _, _, lease,
                    ->
                    leaseVisibleAtFactory = lease.hasObservation()
                    object : SessionActionContext {
                        override suspend fun validateBefore(
                            observation: SessionObservation,
                            targetPackage: String,
                        ) = Unit

                        override suspend fun execute(targetPackage: String) =
                            SessionExecutionResult("visual")

                        override suspend fun verifyAfter(
                            observation: SessionObservation,
                            targetPackage: String,
                        ) = Unit

                        override fun close() {
                            contextClosed = true
                            lease.close()
                        }
                    }
                },
                screenshotCapture = {
                    AccessibilityResult.Success(
                        AccessibilityScreenshot(capturedPng, 100, 200, 1L),
                    )
                },
            )

            val planned = planner.plan(request(screenshotsAllowed = true))

            assertTrue(leaseVisibleAtFactory)
            assertTrue(planned.context != null)
            assertTrue(capturedPng.all { it == 0.toByte() })
            assertTrue(!contextClosed)
            planned.close()
            assertTrue(contextClosed)
            assertEquals(null, planned.context)
        }

    @Test
    fun `planner rejects bare visual swipe and missing factory while closing screenshot lease BitsUT`() =
        runTest {
            for (action in listOf(
                ProviderAction(
                    type = "ui.tap",
                    params = buildJsonObject {},
                ),
                visualTap(pngBytes()).copy(type = "ui.swipe"),
                visualTap(pngBytes()),
            )) {
                val capturedPng = pngBytes(byteArrayOf(4, 4, 4))
                val planner = ProviderSessionPlanner(
                    provider = FakeProvider(action),
                    currentSnapshot = { AccessibilityResult.Success(hierarchy()) },
                    acquireAuthorization = { AUTHORIZATION },
                    isAuthorizationActive = { it == AUTHORIZATION },
                    screenshotCapture = {
                        AccessibilityResult.Success(
                            AccessibilityScreenshot(capturedPng, 100, 200, 1L),
                        )
                    },
                )

                val failure = try {
                    planner.plan(request(screenshotsAllowed = true))
                    null
                } catch (error: SessionFailureException) {
                    error
                }

                assertTrue(failure != null)
                assertTrue(capturedPng.all { it == 0.toByte() })
            }
        }

    @Test
    fun `planner rejects forged visual evidence when screenshots are not authorized BitsUT`() =
        runTest {
            var contextCalls = 0
            val planner = ProviderSessionPlanner(
                provider = FakeProvider(visualTap(pngBytes())),
                visualContextFactory = AuthorizedVisualActionContextFactory { _, _, _, _ ->
                    contextCalls += 1
                    error("context factory must not run without an authorized observation")
                },
                screenshotCapture = {
                    error("screenshot capture must not run without authorization")
                },
            )

            val failure = try {
                planner.plan(request(screenshotsAllowed = false))
                null
            } catch (error: SessionFailureException) {
                error
            }

            assertTrue(failure?.message.orEmpty().contains("active screenshot observation"))
            assertEquals(0, contextCalls)
        }

    @Test
    fun `only a virtual session tells the provider to restrict actions`() = runTest {
        val provider = FakeProvider(finishAction())
        val planner = ProviderSessionPlanner(provider)
        planner.plan(request(false).copy(displayId = 4))
        assertTrue(provider.lastPrompt!!.virtualDisplay)
        assertEquals("Authorized target package: $TARGET_PACKAGE\npackage=$TARGET_PACKAGE", provider.lastPrompt!!.uiSummary)
    }

    @Test
    fun `dismiss and navigate wait for window and attribution without resubmission`() = runTest {
        mockkObject(AccessibilityRuntime)
        try {
            val node = AccessibilityResult.Success(hierarchy())
            val empty = AccessibilityResult.Failure(AccessibilityErrorCode.WINDOW_UNAVAILABLE, "transition")
            val other = AccessibilityResult.Success(hierarchy().copy(packageName = "dev.aiauto.android"))
            every { AccessibilityRuntime.snapshotOnDisplay(4) } returnsMany
                listOf(node, node, empty, other, node, node, node, node, node, node)
            every { AccessibilityRuntime.hasPendingAction() } returnsMany listOf(false, true, false)
            every { AccessibilityRuntime.executeOnDisplay(any(), 4) } returns
                AccessibilityResult.Success(ActionExecution(ActionRoute.NODE_ACTION))
            val context = mockk<android.content.Context>()
            every { context.applicationContext } returns context
            val manager = mockk<android.hardware.display.DisplayManager>()
            val lock = mockk<android.app.KeyguardManager>()
            every { context.getSystemService(android.hardware.display.DisplayManager::class.java) } returns manager
            every { context.getSystemService(android.app.KeyguardManager::class.java) } returns lock
            every { lock.isDeviceLocked } returns false
            every { lock.isKeyguardLocked } returns false
            every { manager.getDisplay(0) } returns mockk { every { state } returns android.view.Display.STATE_ON }
            every { manager.getDisplay(4) } returns mockk {
                every { isValid } returns true
                every { flags } returns android.view.Display.FLAG_PRESENTATION
            }
            val actions = listOf("dismiss", "next").map { value ->
                ProviderAction("ui.click", buildJsonObject {
                    put("target", buildJsonObject {
                        put("packageName", TARGET_PACKAGE)
                        put("selectorCandidates", kotlinx.serialization.json.buildJsonArray {
                            add(buildJsonObject {
                                put("strategy", "text")
                                put("value", value)
                                put("weight", 1.0)
                            })
                        })
                    })
                })
            }.plus(finishAction()).iterator()
            val engine = AutomationSessionEngine(
                RuntimeSessionObserver(checkDisplay = { assertEquals(4, it) }), SessionPlanner {
                    assertEquals(4, it.displayId)
                    SessionPlannedAction(actions.next())
                }, RuntimeSessionExecutor(context), AutomationRiskPolicy(setOf(TARGET_PACKAGE)),
            )
            engine.start(SessionRequest("Continue", TARGET_PACKAGE, displayId = 4))
            assertEquals(SessionPhase.Completed, engine.state.value.phase)
            verify(exactly = 2) { AccessibilityRuntime.executeOnDisplay(any(), 4) }
            verify(exactly = 3) { AccessibilityRuntime.hasPendingAction() }
            verify(exactly = 0) { AccessibilityRuntime.snapshot(any()) }
            verify(exactly = 0) { AccessibilityRuntime.execute(any(), any()) }
        } finally {
            unmockkObject(AccessibilityRuntime)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `absent target waits but lock and display removal stop immediately`() = runTest {
        mockkObject(AccessibilityRuntime)
        try {
            for ((code, reason) in listOf(
                AccessibilityErrorCode.PACKAGE_NOT_ALLOWED to "目标应用",
                AccessibilityErrorCode.DISPLAY_NOT_FOUND to "已关闭",
                AccessibilityErrorCode.DEVICE_LOCKED to "锁屏",
            )) {
                every { AccessibilityRuntime.snapshotOnDisplay(4) } returns AccessibilityResult.Failure(code, "private")
                val start = testScheduler.currentTime
                val error = runCatching {
                    RuntimeSessionObserver(checkDisplay = { assertEquals(4, it) }).observe(SessionRequest("Continue", TARGET_PACKAGE, displayId = 4))
                }.exceptionOrNull()
                assertTrue(error is SessionDisplayStopped && reason in error.reason)
                assertEquals(if (code == AccessibilityErrorCode.PACKAGE_NOT_ALLOWED) 2_000L else 0L,
                    testScheduler.currentTime - start)
            }
        } finally {
            unmockkObject(AccessibilityRuntime)
        }
    }

    @Test
    fun `primary sleep stops a session even while the other display keeps the device awake`() {
        val context = mockk<android.content.Context>()
        val manager = mockk<android.hardware.display.DisplayManager>()
        val lock = mockk<android.app.KeyguardManager>()
        val primary = mockk<android.view.Display>()
        val secondary = mockk<android.view.Display>()
        every { context.getSystemService(android.hardware.display.DisplayManager::class.java) } returns manager
        every { context.getSystemService(android.app.KeyguardManager::class.java) } returns lock
        every { manager.getDisplay(0) } returns primary
        every { manager.getDisplay(4) } returns secondary
        every { secondary.isValid } returns true
        every { secondary.flags } returns android.view.Display.FLAG_PRESENTATION
        every { primary.state } returns android.view.Display.STATE_OFF
        every { lock.isDeviceLocked } returns false
        every { lock.isKeyguardLocked } returns false
        assertEquals(LOCKED_MESSAGE, runCatching { context.checkSessionDisplay(4) }.exceptionOrNull()?.message)
        every { primary.state } returns android.view.Display.STATE_ON
        context.checkSessionDisplay(4)
        every { lock.isDeviceLocked } returns true
        assertEquals(LOCKED_MESSAGE, runCatching { context.checkSessionDisplay(4) }.exceptionOrNull()?.message)
        every { lock.isDeviceLocked } returns false
        every { secondary.isValid } returns false
        assertEquals(displayClosed(4).reason, runCatching { context.checkSessionDisplay(4) }.exceptionOrNull()?.message)
    }

    @Test
    fun `window loss at screenshot callback discards that frame and waits on the same display`() = runTest {
        val provider = FakeProvider(finishAction())
        val auth = AUTHORIZATION.copy(displayId = 4)
        val frames = mutableListOf<ByteArray>()
        var reads = 0
        val planner = ProviderSessionPlanner(
            provider,
            currentSnapshot = {
                if (++reads < 3) AccessibilityResult.Failure(AccessibilityErrorCode.WINDOW_UNAVAILABLE, "transition")
                else AccessibilityResult.Success(hierarchy())
            },
            acquireAuthorization = { auth },
            isAuthorizationActive = { it == auth },
            screenshotCapture = {
                assertTrue(frames.all { previous -> previous.all { it == 0.toByte() } })
                frames += pngBytes(byteArrayOf(frames.size.toByte()))
                AccessibilityResult.Success(AccessibilityScreenshot(frames.last(), 100, 200, 1L))
            },
        )
        planner.plan(request(true).copy(displayId = 4))
        assertEquals(2, frames.size)
        assertTrue(frames.all { frame -> frame.all { it == 0.toByte() } })
        assertArrayEquals(pngBytes(byteArrayOf(1)), provider.screenshotAtCall)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `screenshot transition times out without sending or capturing an absent target`() = runTest {
        val provider = FakeProvider(finishAction())
        val auth = AUTHORIZATION.copy(displayId = 4)
        var captures = 0
        val missing = AccessibilityResult.Failure(AccessibilityErrorCode.PACKAGE_NOT_ALLOWED, "left")
        val planner = ProviderSessionPlanner(
            provider,
            currentSnapshot = { missing },
            acquireAuthorization = { auth },
            isAuthorizationActive = { it == auth },
            screenshotCapture = { captures++; missing },
        )
        val error = runCatching { planner.plan(request(true).copy(displayId = 4)) }.exceptionOrNull()
        assertTrue(error is SessionDisplayStopped && "目标应用" in error.reason)
        assertEquals(2_000L, testScheduler.currentTime)
        assertEquals(1, captures)
        assertEquals(null, provider.lastPrompt)
    }

    @Test
    fun `an unavailable image allows only verified same screen semantics and no sensitive fallback`() = runTest {
        val provider = FakeProvider(finishAction())
        var code = AccessibilityErrorCode.SCREENSHOT_FAILED
        val auth = AUTHORIZATION.copy(displayId = 4)
        val planner = ProviderSessionPlanner(
            provider,
            currentSnapshot = { AccessibilityResult.Success(hierarchy()) },
            acquireAuthorization = { auth },
            isAuthorizationActive = { it == auth },
            screenshotCapture = { AccessibilityResult.Failure(code, "denied") },
        )
        planner.plan(request(true).copy(displayId = 4))
        assertTrue(provider.lastPrompt!!.virtualDisplay)
        assertEquals(null, provider.screenshotAtCall)
        assertEquals(null, provider.visualAtCall)
        for (denial in listOf(AccessibilityErrorCode.SCREENSHOT_SECURE_WINDOW,
                AccessibilityErrorCode.SCREENSHOT_SENSITIVE_CONTENT, AccessibilityErrorCode.SCREENSHOT_NOT_AUTHORIZED)) {
            code = denial
            provider.lastPrompt = null
            assertTrue(runCatching { planner.plan(request(true).copy(displayId = 4)) }.isFailure)
            assertEquals(null, provider.lastPrompt)
        }
        assertTrue(runCatching { planner.plan(request(true)) }.isFailure)
    }

    private fun visualPlanner(
        provider: AutomationProvider,
        screenshotCapture: suspend (String) -> AccessibilityResult<AccessibilityScreenshot>,
    ) = ProviderSessionPlanner(
        provider = provider,
        currentSnapshot = { AccessibilityResult.Success(hierarchy()) },
        acquireAuthorization = { AUTHORIZATION },
        isAuthorizationActive = { it == AUTHORIZATION },
        screenshotCapture = screenshotCapture,
    )

    private fun request(screenshotsAllowed: Boolean) = SessionPlanRequest(
        task = "Continue",
        targetPackage = TARGET_PACKAGE,
        observation = SessionObservation(
            TARGET_PACKAGE,
            "package=$TARGET_PACKAGE",
            hierarchy(),
        ),
        previousActionSummary = null,
        screenshotsAllowed = screenshotsAllowed,
    )

    private fun finishAction() = ProviderAction(
        type = "task.finish",
        params = buildJsonObject { put("summary", "done") },
    )

    private fun visualTap(png: ByteArray) = ProviderAction(
        type = "ui.tap",
        params = buildJsonObject {
            put(
                "visualTarget",
                buildJsonObject {
                    put("packageName", TARGET_PACKAGE)
                    put("observationId", "123e4567-e89b-42d3-a456-426614174044")
                    put("imageSha256", sha256(png))
                    put("candidateId", "123e4567-e89b-42d3-a456-426614174045")
                    put("source", "model")
                    put("confidence", 0.93)
                    put("point", buildJsonObject {
                        put("x", 0.5)
                        put("y", 0.75)
                    })
                    put("bounds", buildJsonObject {
                        put("left", 0.4)
                        put("top", 0.7)
                        put("right", 0.6)
                        put("bottom", 0.8)
                    })
                },
            )
        },
    )

    private class FakeProvider(
        private val action: ProviderAction,
    ) : AutomationProvider {
        var lastPrompt: AutomationPrompt? = null
        var screenshotAtCall: ByteArray? = null
        var visualAtCall: dev.aiauto.android.provider.VisualObservationContext? = null

        override suspend fun planNextAction(prompt: AutomationPrompt): ProviderResult {
            lastPrompt = prompt
            screenshotAtCall = prompt.screenshotPng?.copyOf()
            visualAtCall = prompt.visualObservation
            return ProviderResult(action = action, rawContent = action.toString())
        }

        override suspend fun testConnection(): ProviderConnectionResult =
            ProviderConnectionResult.Success
    }

    private companion object {
        const val TARGET_PACKAGE = "com.example.app"
        val AUTHORIZATION = ScreenshotAuthorization(17, TARGET_PACKAGE)

        fun hierarchy() = UiNodeSnapshot(
            packageName = TARGET_PACKAGE,
            className = "android.view.View",
            resourceId = null,
            text = null,
            contentDescription = null,
            bounds = UiBounds(0, 0, 100, 200),
            actions = emptySet(),
            state = UiNodeState(enabled = true, visibleToUser = true),
            children = emptyList(),
        )

        fun pngBytes(tail: ByteArray = byteArrayOf()): ByteArray =
            byteArrayOf(
                0x89.toByte(),
                0x50,
                0x4e,
                0x47,
                0x0d,
                0x0a,
                0x1a,
                0x0a,
            ) + tail

        fun sha256(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
