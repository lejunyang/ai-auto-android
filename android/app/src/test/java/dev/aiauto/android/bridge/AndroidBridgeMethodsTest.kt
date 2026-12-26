package dev.aiauto.android.bridge

/**
 * 测试用途：验证 AndroidBridgeMethods 的功能契约、失败语义及自动化安全边界。
 */

import android.content.Context

import dev.aiauto.android.accessibility.TextInsertion
import dev.aiauto.android.accessibility.TransientMessage
import dev.aiauto.android.accessibility.model.AccessibilityCommand
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.ActionExecution
import dev.aiauto.android.accessibility.model.ActionRoute
import dev.aiauto.android.accessibility.model.ScreenPoint
import dev.aiauto.android.accessibility.model.ScreenBounds
import dev.aiauto.android.accessibility.model.UiBounds
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiNodeState
import dev.aiauto.android.accessibility.model.UiWindowSnapshot
import dev.aiauto.android.accessibility.model.WindowKind
import dev.aiauto.android.automation.recording.AutomationScript
import dev.aiauto.android.automation.recording.AutomationScriptSummary
import dev.aiauto.android.automation.recording.RecordedAction
import dev.aiauto.android.automation.recording.RecordedStep
import dev.aiauto.android.automation.recording.RecordingScriptStore
import dev.aiauto.android.automation.recording.ReplayReport
import dev.aiauto.android.automation.recording.ReplayStepResult
import dev.aiauto.android.automation.recording.ReplayStepStatus
import dev.aiauto.android.automation.recording.ScriptRequirements
import dev.aiauto.android.automation.recording.ScriptVariable
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidBridgeMethodsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `unavailable accessibility returns capability error without invoking it`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val gateway = UnavailableGateway()
        val methods = AndroidBridgeMethods(
            context = context,
            recording = FakeRecordingGateway(),
            accessibility = gateway,
        )

        val error = assertThrows(BridgeException::class.java) {
            methods.handle("ui.snapshot", buildJsonObject {})
        }

        assertEquals(BridgeErrorCode.CAPABILITY_UNAVAILABLE, error.code)
        assertEquals(0, gateway.snapshotCalls)
        assertFalse(
            methods.capabilities()
                .single { it.name == "ui.snapshot" }
                .available,
        )
    }

    @Test
    fun `attested visual method is exposed only through its injected narrow gateway`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val visual = FakeAttestedVisualGateway()
        val methods = AndroidBridgeMethods(
            context = context,
            recording = FakeRecordingGateway(),
            accessibility = UnavailableGateway(),
            attestedVisual = visual,
        )
        val params = buildJsonObject { put("opaqueEvidence", "test-only") }

        val result = methods.handle("visual.action.execute", params)

        assertEquals(params, visual.lastParams)
        assertEquals(JsonPrimitive("not_committed"), result["commitStatus"])
        assertTrue(
            methods.capabilities()
                .single { it.name == "visual.action.execute" }
                .available,
        )
    }

    @Test
    fun `recording list returns only sanitized protocol summary fields`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val summary = AutomationScriptSummary(
            id = "123e4567-e89b-42d3-a456-426614174000",
            name = "Save a note",
            targetPackages = listOf("com.example.notes"),
            stepCount = 3,
            createdAt = "2026-07-18T01:30:00Z",
            requirements = ScriptRequirements(
                minApiLevel = 30,
                capabilities = listOf("accessibility.snapshot", "accessibility.action"),
            ),
        )
        val methods = AndroidBridgeMethods(
            context = context,
            recording = FakeRecordingGateway(summaries = listOf(summary)),
            accessibility = UnavailableGateway(),
        )

        val result = methods.handle("recording.list", buildJsonObject {})

        val expected = checkNotNull(
            javaClass.classLoader?.getResourceAsStream("recording-list-result.json"),
        ).bufferedReader().use { reader ->
            Json.parseToJsonElement(reader.readText()).jsonObject
        }
        val encoded = result.toString()
        val recording = result.getValue("recordings").jsonArray.single().jsonObject
        assertEquals(expected, result)
        assertEquals(
            setOf(
                "id",
                "name",
                "targetPackages",
                "stepCount",
                "createdAt",
                "requirements",
            ),
            recording.keys,
        )
        assertEquals(JsonPrimitive(3), recording["stepCount"])
        assertEquals(
            30,
            recording.getValue("requirements").jsonObject
                .getValue("minApiLevel").jsonPrimitive.content.toInt(),
        )
        assertFalse(encoded.contains("variables"))
        assertFalse(encoded.contains("secretRef"))
        assertTrue(
            methods.capabilities()
                .single { it.name == "recording.list" }
                .available,
        )
    }

    @Test
    fun `bridge factory lists scripts from the real app store without secret metadata`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.filesDir } returns temporaryFolder.root
        val store = RecordingScriptStore.from(context)
        store.save(secretScript())

        val result = AndroidBridgeMethodsFactory.create(context)
            .handle("recording.list", buildJsonObject {})

        val encoded = result.toString()
        assertTrue(encoded.contains("Save a note"))
        assertTrue(encoded.contains("accessibility.action"))
        assertFalse(encoded.contains("account.password"))
        assertFalse(encoded.contains("secretRef"))
        assertFalse(encoded.contains("variables"))
    }

    @Test
    fun `recording list rejects unsupported parameters before reading storage`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val recording = FakeRecordingGateway()
        val methods = AndroidBridgeMethods(
            context = context,
            recording = recording,
            accessibility = UnavailableGateway(),
        )

        val error = assertThrows(BridgeException::class.java) {
            methods.handle(
                "recording.list",
                buildJsonObject { put("includeSecrets", true) },
            )
        }

        assertEquals(BridgeErrorCode.INVALID_ARGUMENT, error.code)
        assertEquals(0, recording.listCalls)
    }

    @Test
    fun `recording replay delegates an explicit script and returns a report`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val scriptId = "123e4567-e89b-42d3-a456-426614174000"
        val recording = FakeRecordingGateway(
            report = ReplayReport(
                scriptId = scriptId,
                startedAtMs = 10,
                finishedAtMs = 20,
                succeeded = true,
                requiresIntervention = false,
                steps = listOf(
                    ReplayStepResult(
                        stepId = "step-1",
                        status = ReplayStepStatus.SUCCEEDED,
                        attempts = 1,
                        route = "nodeAction",
                    ),
                ),
            ),
        )
        val methods = AndroidBridgeMethods(
            context = context,
            accessibility = UnavailableGateway(),
            recording = recording,
        )

        val result = methods.handle(
            "recording.replay",
            buildJsonObject {
                put("scriptId", scriptId)
                put("idempotencyKey", "123e4567-e89b-42d3-a456-426614174001")
            },
        )

        assertEquals(scriptId, recording.lastScriptId)
        assertEquals(null, recording.lastDisplayId)
        assertEquals(JsonPrimitive(true), result["succeeded"])
    }

    @Test
    fun `explicit replay advertises its own capability and validates display before reading script`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val recording = FakeRecordingGateway()
        val methods = AndroidBridgeMethods(context, recording, UnavailableGateway())
        fun replay(display: String) = methods.handle(
            "recording.replay",
            buildJsonObject {
                put("scriptId", "123e4567-e89b-42d3-a456-426614174000")
                put("idempotencyKey", "123e4567-e89b-42d3-a456-426614174001")
                put("displayId", Json.parseToJsonElement(display))
            },
        )
        for (id in listOf("-1", "null", "true", "1.5", "\"7\"", "2147483648")) {
            assertEquals(BridgeErrorCode.INVALID_ARGUMENT, assertThrows(BridgeException::class.java) { replay(id) }.code)
        }
        assertEquals(null, recording.lastScriptId)
        assertTrue(methods.capabilities().any { it.name == "recording.replay.displayId" && it.available })
        for (id in listOf(0, 4)) {
            assertEquals(BridgeErrorCode.SCRIPT_NOT_FOUND, assertThrows(BridgeException::class.java) { replay("$id") }.code)
            assertEquals(id, recording.lastDisplayId)
        }
    }

    @Test
    fun `recording replay reports a missing script without executing a guess`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val methods = AndroidBridgeMethods(
            context = context,
            accessibility = UnavailableGateway(),
            recording = FakeRecordingGateway(report = null),
        )

        val error = assertThrows(BridgeException::class.java) {
            methods.handle(
                "recording.replay",
                buildJsonObject {
                    put("scriptId", "123e4567-e89b-42d3-a456-426614174000")
                    put("idempotencyKey", "123e4567-e89b-42d3-a456-426614174001")
                },
            )
        }

        assertEquals(BridgeErrorCode.SCRIPT_NOT_FOUND, error.code)
    }

    @Test
    fun `text insert validates parameters and returns the insertion result`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val gateway = InsertingGateway()
        val methods = AndroidBridgeMethods(
            context = context,
            recording = FakeRecordingGateway(),
            accessibility = gateway,
        )

        val result = methods.handle(
            "text.insert",
            buildJsonObject {
                put("displayId", 3)
                put("text", "中文😀")
            },
        )

        assertEquals(listOf(3 to "中文😀"), gateway.calls)
        assertEquals(JsonPrimitive("insert"), result["mode"])
        assertEquals(JsonPrimitive(4), result["cursor"])
        assertEquals(JsonPrimitive("com.example.notes"), result["packageName"])
        assertTrue(methods.capabilities().single { it.name == "text.insert" }.available)

        val invalid = listOf(
            buildJsonObject { put("displayId", "3"); put("text", "中") },
            buildJsonObject { put("displayId", -1); put("text", "中") },
            buildJsonObject { put("displayId", 3); put("text", "") },
            buildJsonObject { put("displayId", 3); put("text", "中".repeat(3334)) },
            buildJsonObject { put("displayId", 3) },
            buildJsonObject { put("displayId", 3); put("text", "中"); put("extra", true) },
        )
        invalid.forEach { params ->
            val error = assertThrows(BridgeException::class.java) {
                methods.handle("text.insert", params)
            }
            assertEquals(params.toString(), BridgeErrorCode.INVALID_ARGUMENT, error.code)
        }
        assertEquals(1, gateway.calls.size)
    }

    @Test
    fun `text insert is unavailable without accessibility`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val methods = AndroidBridgeMethods(
            context = context,
            recording = FakeRecordingGateway(),
            accessibility = UnavailableGateway(),
        )

        val error = assertThrows(BridgeException::class.java) {
            methods.handle(
                "text.insert",
                buildJsonObject {
                    put("displayId", 3)
                    put("text", "中")
                },
            )
        }

        assertEquals(BridgeErrorCode.CAPABILITY_UNAVAILABLE, error.code)
        assertFalse(methods.capabilities().single { it.name == "text.insert" }.available)
    }

    @Test
    fun `display snapshot returns windows of the requested display and validates parameters`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val gateway = DisplayGateway()
        val methods = AndroidBridgeMethods(
            context = context,
            recording = FakeRecordingGateway(),
            accessibility = gateway,
        )

        val result = methods.handle(
            "ui.snapshot",
            buildJsonObject {
                put("displayId", 4)
                put("maxDepth", 2)
            },
        )

        assertEquals(listOf(4), gateway.calls)
        assertEquals(JsonPrimitive(4), result["displayId"])
        val windows = result["windows"]!!.jsonArray
        assertEquals(1, windows.size)
        assertEquals(
            JsonPrimitive("com.example.notes"),
            windows[0].jsonObject["root"]!!.jsonObject["packageName"],
        )
        assertTrue(methods.capabilities().single { it.name == "ui.snapshot.displayId" }.available)

        val invalid = listOf(
            buildJsonObject { put("displayId", "4") },
            buildJsonObject { put("displayId", -1) },
            buildJsonObject { put("displayId", 4); put("targetPackage", "com.example.notes") },
            buildJsonObject { put("displayId", 4); put("maxDepth", 0) },
            buildJsonObject { put("displayId", 4); put("extra", true) },
        )
        invalid.forEach { params ->
            val error = assertThrows(BridgeException::class.java) {
                methods.handle("ui.snapshot", params)
            }
            assertEquals(params.toString(), BridgeErrorCode.INVALID_ARGUMENT, error.code)
        }
        assertEquals(1, gateway.calls.size)
    }

    @Test
    fun `display snapshot maps a credential lock to a retryable permission error`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val methods = AndroidBridgeMethods(
            context = context,
            recording = FakeRecordingGateway(),
            accessibility = DisplayGateway(locked = true),
        )

        val error = assertThrows(BridgeException::class.java) {
            methods.handle("ui.snapshot", buildJsonObject { put("displayId", 4) })
        }

        assertEquals(BridgeErrorCode.PERMISSION_DENIED, error.code)
        assertTrue(error.retryable)
    }

    // 线上只允许在 action 旁指定显示；缺少显示执行能力时绝不能调用旧的 execute。
    private fun clickParams(display: String? = null): JsonObject = buildJsonObject {
        put("idempotencyKey", "123e4567-e89b-42d3-a456-426614174001")
        put(
            "action",
            Json.parseToJsonElement(
                """{"type":"ui.click","params":{"target":{"selectorCandidates":""" +
                    """[{"strategy":"text","value":"OK","weight":1.0}]}}}""",
            ),
        )
        if (display != null) put("displayId", Json.parseToJsonElement(display))
    }

    @Test
    fun `only an omitted display uses legacy execution and response bytes do not change`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val gateway = mockk<AccessibilityBridgeGateway>()
        every { gateway.isAvailable() } returns true
        val success = AccessibilityResult.Success(ActionExecution(route = ActionRoute.NODE_ACTION))
        every { gateway.execute(any()) } returns success
        every { gateway.executeOnDisplay(any(), any()) } returns success
        val methods = AndroidBridgeMethods(context, FakeRecordingGateway(), gateway)
        for (id in listOf(null, "0", "4", "2147483647")) {
            val result = methods.handle("action.execute", clickParams(id))
            assertEquals("""{"route":"nodeAction"}""", result.toString())
        }
        verify(exactly = 1) { gateway.execute(any<AccessibilityCommand.Click>()) }
        for (id in listOf(0, 4, Int.MAX_VALUE)) {
            verify(exactly = 1) { gateway.executeOnDisplay(any<AccessibilityCommand.Click>(), id) }
        }
    }

    @Test
    fun `explicit display gestures use strict protocol pixel coordinates without changing provider commands`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val gateway = mockk<AccessibilityBridgeGateway>()
        every { gateway.isAvailable() } returns true
        every { gateway.executeOnDisplay(any(), 4) } returns
            AccessibilityResult.Success(ActionExecution(route = ActionRoute.SCREEN_GESTURE))
        val methods = AndroidBridgeMethods(context, FakeRecordingGateway(), gateway)
        fun run(action: String, id: String? = "4") = methods.handle(
            "action.execute",
            JsonObject(clickParams(id) + ("action" to Json.parseToJsonElement(action))),
        )
        val tap = """{"type":"ui.tap","params":{"x":35,"y":81}}"""
        val swipe = """{"type":"ui.swipe","params":{"start":{"x":2,"y":8},"end":{"x":2,"y":1},"durationMs":450}}"""
        run(tap)
        run(swipe)
        for (raw in listOf(tap, swipe)) {
            assertThrows(BridgeException::class.java) { run(raw, null) }
        }
        for (bad in listOf(
            tap.replace("35", "\"35\""), tap.replace("35", "-1"), tap.replace("81", "null"),
            tap.replace("35", "100001"), tap.replace("35", "1.2"), tap.replace("35", "35,\"displayId\":0"),
            swipe.replace("450", "0"), swipe.replace("450", "60001"), swipe.replace("450", "450,\"extra\":0"),
        )) {
            assertEquals(BridgeErrorCode.INVALID_ARGUMENT, assertThrows(BridgeException::class.java) { run(bad) }.code)
        }
        verify(exactly = 1) { gateway.executeOnDisplay(AccessibilityCommand.Tap(ScreenPoint(35, 81)), 4) }
        verify(exactly = 1) {
            gateway.executeOnDisplay(AccessibilityCommand.Swipe(ScreenPoint(2, 8), ScreenPoint(2, 1), 450), 4)
        }
        verify(exactly = 2) { gateway.executeOnDisplay(any(), any()) }
        verify(exactly = 0) { gateway.execute(any()) }
    }

    @Test
    fun `display actions reject invalid ids and never fall back to legacy execution`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val methods = AndroidBridgeMethods(context, FakeRecordingGateway(), DisplayGateway())
        for (id in listOf("null", "\"4\"", "-1", "4.2", "true", "[]", "{}", "2147483648")) {
            val error = assertThrows(BridgeException::class.java) {
                methods.handle("action.execute", clickParams(id))
            }
            assertEquals(id, BridgeErrorCode.INVALID_ARGUMENT, error.code)
        }
        // expectGeneration 由电脑端校验，不能由发起方塞入 Bridge 线协议后跳过复核。
        val extra = JsonObject(clickParams("4") + ("expectGeneration" to JsonPrimitive("s1-test")))
        assertEquals(
            BridgeErrorCode.INVALID_ARGUMENT,
            assertThrows(BridgeException::class.java) { methods.handle("action.execute", extra) }.code,
        )
        for (id in listOf("0", "4")) {
            val error = assertThrows(BridgeException::class.java) {
                methods.handle("action.execute", clickParams(id))
            }
            assertEquals(id, BridgeErrorCode.CAPABILITY_UNAVAILABLE, error.code)
        }
    }

    @Test
    fun `display action capability follows live accessibility availability`() {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        val gateway = mockk<AccessibilityBridgeGateway>()
        val methods = AndroidBridgeMethods(context, FakeRecordingGateway(), gateway)
        for (enabled in listOf(true, false)) {
            every { gateway.isAvailable() } returns enabled
            val capability = methods.capabilities().single { it.name == "action.execute.displayId" }
            assertEquals(enabled, capability.available)
            assertEquals(if (enabled) "granted" else "denied", capability.permission)
        }
    }

    private class DisplayGateway(private val locked: Boolean = false) : AccessibilityBridgeGateway {
        val calls = mutableListOf<Int>()

        override fun isAvailable(): Boolean = true

        override fun snapshot(expectedPackage: String?): AccessibilityResult<UiNodeSnapshot> =
            error("primary snapshot must not run")

        override fun windows(expectedPackage: String?): AccessibilityResult<List<UiWindowSnapshot>> =
            error("windows must not run")

        override fun transientMessages(toastsOnly: Boolean): AccessibilityResult<List<TransientMessage>> =
            error("transientMessages must not run")

        override fun execute(command: AccessibilityCommand): AccessibilityResult<ActionExecution> =
            error("execute must not run")

        override fun displayWindows(displayId: Int): AccessibilityResult<List<UiWindowSnapshot>> {
            calls += displayId
            if (locked) {
                return AccessibilityResult.Failure(
                    code = AccessibilityErrorCode.DEVICE_LOCKED,
                    message = "locked",
                    retryable = true,
                )
            }
            return AccessibilityResult.Success(
                listOf(
                    UiWindowSnapshot(
                        windowId = 7,
                        kind = WindowKind.APPLICATION,
                        layer = 1,
                        active = true,
                        focused = true,
                        bounds = ScreenBounds(0, 0, 720, 1280),
                        root = UiNodeSnapshot(
                            packageName = "com.example.notes",
                            className = "android.widget.FrameLayout",
                            resourceId = null,
                            text = null,
                            contentDescription = null,
                            bounds = UiBounds(0, 0, 720, 1280),
                            actions = emptySet(),
                            state = UiNodeState(),
                            children = emptyList(),
                        ),
                    ),
                ),
            )
        }
    }

    private class InsertingGateway : AccessibilityBridgeGateway {
        val calls = mutableListOf<Pair<Int, String>>()

        override fun isAvailable(): Boolean = true

        override fun snapshot(expectedPackage: String?): AccessibilityResult<UiNodeSnapshot> =
            error("snapshot must not run")

        override fun windows(expectedPackage: String?): AccessibilityResult<List<UiWindowSnapshot>> =
            error("windows must not run")

        override fun transientMessages(toastsOnly: Boolean): AccessibilityResult<List<TransientMessage>> =
            error("transientMessages must not run")

        override fun execute(command: AccessibilityCommand): AccessibilityResult<ActionExecution> =
            error("execute must not run")

        override fun insertText(displayId: Int, text: String): AccessibilityResult<TextInsertion> {
            calls += displayId to text
            return AccessibilityResult.Success(
                TextInsertion(
                    displayId = displayId,
                    packageName = "com.example.notes",
                    mode = "insert",
                    cursor = text.length,
                    selectionSet = true,
                ),
            )
        }
    }

    private class UnavailableGateway : AccessibilityBridgeGateway {
        var snapshotCalls = 0

        override fun isAvailable(): Boolean = false

        override fun snapshot(
            expectedPackage: String?,
        ): AccessibilityResult<UiNodeSnapshot> {
            snapshotCalls += 1
            error("snapshot must not run")
        }

        // 多窗口与瞬时消息在本 fake 中不提供：相关用例不覆盖这两条路径，
        // 返回明确失败比返回空列表好——空列表会被误读成「确实没有窗口」。
        override fun windows(
            expectedPackage: String?,
        ): AccessibilityResult<List<UiWindowSnapshot>> =
            error("windows must not run")

        override fun transientMessages(
            toastsOnly: Boolean,
        ): AccessibilityResult<List<TransientMessage>> =
            error("transientMessages must not run")

        override fun execute(
            command: AccessibilityCommand,
        ): AccessibilityResult<ActionExecution> = error("execute must not run")
    }

    private class FakeRecordingGateway(
        private val summaries: List<AutomationScriptSummary> = emptyList(),
        private val report: ReplayReport? = null,
    ) : RecordingBridgeGateway {
        var lastScriptId: String? = null
        var lastDisplayId: Int? = null
        var listCalls = 0

        override fun isAvailable(): Boolean = true

        override fun list(): List<AutomationScriptSummary> {
            listCalls += 1
            return summaries
        }

        override fun replay(scriptId: String, displayId: Int?): ReplayReport? {
            lastScriptId = scriptId
            lastDisplayId = displayId
            return report
        }
    }

    private class FakeAttestedVisualGateway : AttestedVisualActionBridgeGateway {
        var lastParams: JsonObject? = null

        override fun isAvailable(): Boolean = true

        override fun execute(params: JsonObject): JsonObject {
            lastParams = params
            return buildJsonObject {
                put("commitStatus", "not_committed")
                put("actionCommits", 0)
                put("verified", false)
            }
        }
    }

    private fun secretScript() = AutomationScript(
        id = "123e4567-e89b-42d3-a456-426614174000",
        name = "Save a note",
        targetPackages = listOf("com.example.notes"),
        createdAt = "2026-07-18T01:30:00Z",
        requirements = ScriptRequirements(
            minApiLevel = 30,
            capabilities = listOf("accessibility.snapshot", "accessibility.action"),
        ),
        variables = listOf(
            ScriptVariable(
                name = "account.password",
                type = "secret",
                sensitive = true,
            ),
        ),
        steps = listOf(
            RecordedStep(
                id = "123e4567-e89b-42d3-a456-426614174001",
                recordedAtMs = 0,
                action = RecordedAction(
                    type = "ui.setText",
                    params = JsonObject(
                        mapOf(
                            "secretRef" to JsonPrimitive("account.password"),
                        ),
                    ),
                ),
            ),
        ),
    )
}
