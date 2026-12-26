package dev.aiauto.android.automation.session

/**
 * 功能用途：实现 AndroidSessionAdapters 对应的受控 AI 自动化会话、风险判断与生命周期管理。
 */

import android.content.Context
import android.content.Intent

import dev.aiauto.android.accessibility.AccessibilityRuntime
import dev.aiauto.android.accessibility.model.AccessibilityCommand
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.AccessibilityScreenshot
import dev.aiauto.android.accessibility.settings.AccessibilitySettingsRepository
import dev.aiauto.android.automation.recording.AndroidReplayGateway
import dev.aiauto.android.automation.recording.ConditionWaiter
import dev.aiauto.android.automation.recording.RecordedPredicate
import dev.aiauto.android.bridge.AccessibilityCommandJsonParser
import dev.aiauto.android.bridge.BridgeException
import dev.aiauto.android.provider.AutomationPrompt
import dev.aiauto.android.provider.AutomationProvider
import dev.aiauto.android.provider.LocalDemoProvider
import dev.aiauto.android.provider.OpenAICompatibleProvider
import dev.aiauto.android.provider.ProviderAction
import dev.aiauto.android.provider.ProviderActionParser
import dev.aiauto.android.provider.ProviderConfigRepository
import dev.aiauto.android.provider.ProviderType
import dev.aiauto.android.provider.VisualObservationContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.runInterruptible

class ProviderSessionPlanner internal constructor(
    private val provider: AutomationProvider,
    private val currentSnapshot: (String) -> AccessibilityResult<
        dev.aiauto.android.accessibility.model.UiNodeSnapshot
        > = AccessibilityRuntime::snapshot,
    private val acquireAuthorization: (String) -> ScreenshotAuthorization? =
        AutomationSessionRuntime::acquireScreenshotAuthorization,
    private val isAuthorizationActive: (ScreenshotAuthorization) -> Boolean =
        AutomationSessionRuntime::isScreenshotAuthorizationActive,
    private val captureGeometry: (
        dev.aiauto.android.accessibility.model.UiNodeSnapshot,
        AccessibilityScreenshot,
    ) -> VisualCaptureGeometry = { hierarchy, _ ->
        VisualCaptureGeometry(
            screen = dev.aiauto.android.observe.visual.VisualScreen(
                width = hierarchy.bounds.width,
                height = hierarchy.bounds.height,
                rotation = 0,
            ),
            crop = dev.aiauto.android.observe.visual.PixelBounds(
                left = 0,
                top = 0,
                right = hierarchy.bounds.width,
                bottom = hierarchy.bounds.height,
            ),
        )
    },
    private val actionValidator: ProviderActionParser = ProviderActionParser(),
    private val visualContextFactory: AuthorizedVisualActionContextFactory? = null,
    private val screenshotCapture: suspend (String) -> AccessibilityResult<AccessibilityScreenshot> =
        AccessibilityRuntime::captureScreenshot,
) : SessionPlanner {
    override suspend fun plan(request: SessionPlanRequest): SessionPlannedAction {
        val visualLease = if (request.screenshotsAllowed) {
            val hierarchy = request.observation.hierarchy
                ?: throw SessionFailureException(
                    "The current hierarchy is unavailable for visual observation.",
                )
            val factory = VisualSessionObservationFactory(
                displayId = request.displayId,
                screenshotCapture = screenshotCapture,
                currentSnapshot = currentSnapshot,
                acquireAuthorization = acquireAuthorization,
                isAuthorizationActive = isAuthorizationActive,
                captureGeometry = captureGeometry,
            )
            try {
                factory.create(targetPackage = request.targetPackage, hierarchy = hierarchy)
            } catch (_: SessionImageUnavailable) {
                // 没有图像时不向模型提供视觉动作能力。敏感内容与失效授权仍然终止。
                null
            }
        } else {
            null
        }
        var providerImage: ByteArray? = null
        var transferLease = false
        return try {
            providerImage = visualLease?.copyProviderImage()
            val provided = provider.planNextAction(
                AutomationPrompt(
                    task = request.task,
                    virtualDisplay = request.displayId > 0,
                    uiSummary = buildString {
                        appendLine("Authorized target package: ${request.targetPackage}")
                        append(request.observation.uiSummary)
                    },
                    previousActionSummary = request.previousActionSummary,
                    screenshotPng = providerImage,
                    visualObservation = visualLease?.observation?.toProviderContext(),
                ),
            ).action
            val action = try {
                actionValidator.validate(provided)
            } catch (error: dev.aiauto.android.provider.ProviderActionParseException) {
                throw SessionFailureException("The Provider returned an invalid action.", error)
            }.bindToTargetPackage(request.targetPackage)
            val visualTarget = providerVisualTarget(action)
            val hasVisualTarget = action.params["visualTarget"] != null
            if (action.type in VISUAL_ACTION_TYPES) {
                val requiredTarget = visualTarget
                    ?: throw SessionFailureException(
                        "Authorized visual action evidence is invalid.",
                    )
                val lease = visualLease
                    ?: throw SessionFailureException(
                        "Authorized visual action requires an active screenshot observation.",
                    )
                val factory = visualContextFactory
                    ?: throw SessionFailureException(
                        "Authorized visual action execution is unavailable.",
                    )
                val mappedCandidate = lease.mapModelCandidate(
                    id = requiredTarget.candidateId,
                    expectedPackage = requiredTarget.packageName,
                    point = requiredTarget.point,
                    bounds = requiredTarget.bounds,
                    confidence = requiredTarget.confidence,
                )
                val context = factory.create(
                    action = action,
                    target = requiredTarget.copy(
                        point = mappedCandidate.point,
                        bounds = mappedCandidate.bounds,
                    ),
                    hierarchy = request.observation.hierarchy
                        ?: throw SessionFailureException(
                            "The visual action hierarchy is unavailable.",
                        ),
                    lease = lease,
                )
                transferLease = true
                SessionPlannedAction(action, context)
            } else {
                if (hasVisualTarget) {
                    throw SessionFailureException(
                        "Visual evidence is only accepted for visual action types.",
                    )
                }
                SessionPlannedAction(action)
            }
        } finally {
            providerImage?.fill(0)
            if (!transferLease) {
                visualLease?.close()
            }
        }
    }

    private fun dev.aiauto.android.observe.visual.VisualObservation.toProviderContext() =
        VisualObservationContext(
            id = id,
            foregroundPackage = foregroundPackage,
            width = screen.width,
            height = screen.height,
            rotation = screen.rotation,
            cropLeft = crop.left,
            cropTop = crop.top,
            cropRight = crop.right,
            cropBottom = crop.bottom,
            capturedAt = capturedAt,
            expiresAt = expiresAt,
            pngSizeBytes = png.sizeBytes,
            pngSha256 = png.sha256,
        )

    private fun ProviderAction.bindToTargetPackage(targetPackage: String): ProviderAction {
        val target = params["target"] as? JsonObject ?: return this
        if ("packageName" in target) {
            return this
        }
        val boundTarget = JsonObject(
            target + ("packageName" to JsonPrimitive(targetPackage)),
        )
        return copy(
            params = JsonObject(params + ("target" to boundTarget)),
        )
    }

    private companion object {
        val VISUAL_ACTION_TYPES = setOf("ui.tap", "ui.longClick", "ui.swipe")
    }
}

class RuntimeSessionObserver(
    private val contextBuilder: UiContextBuilder = UiContextBuilder(),
    private val checkDisplay: (Int) -> Unit,
) : SessionObserver {
    override suspend fun observe(request: SessionRequest): SessionObservation = read(request, false)

    override suspend fun beforeAction(request: SessionRequest): SessionObservation = read(request, true)

    private suspend fun read(request: SessionRequest, beforeAction: Boolean): SessionObservation {
        val root = if (request.displayId > 0) {
            awaitSessionWindow(request, beforeAction, checkDisplay)
        } else {
            // 主屏仍允许本应用处于启动过渡，包名准入由引擎统一复核。
            when (val snapshot = AccessibilityRuntime.snapshot(null)) {
                is AccessibilityResult.Failure -> throw SessionFailureException(snapshot.error.message)
                is AccessibilityResult.Success -> snapshot.value
            }
        }
        return SessionObservation(
            activePackage = root.packageName ?: throw SessionFailureException("The active UI has no package name."),
            uiSummary = contextBuilder.build(root),
            hierarchy = root,
        )
    }
}

class RuntimeSessionExecutor(
    context: Context,
    private val commandParser: AccessibilityCommandJsonParser =
        AccessibilityCommandJsonParser(),
) : SessionExecutor {
    private val applicationContext = context.applicationContext

    override suspend fun execute(
        action: ProviderAction,
        request: SessionRequest,
    ): SessionExecutionResult {
        if (request.displayId > 0) {
            requireSessionCapability(action.type)
            applicationContext.checkSessionDisplay(request.displayId)
            if (action.type == "ui.wait" || action.type == "ui.assert") {
                return checkDisplayCondition(action, request)
            }
        }
        return executeAllowed(action, request.targetPackage, request.displayId)
    }

    // 等待和断言复用定屏回放的只读条件求值，暂停或停止不产生新输入。
    private suspend fun checkDisplayCondition(
        action: ProviderAction,
        request: SessionRequest,
    ): SessionExecutionResult {
        val params = action.params
        val stableMs = params["stableDurationMs"]?.jsonPrimitive?.longOrNull
        val predicate = RecordedPredicate(
            kind = params.getValue("kind").jsonPrimitive.content,
            operator = params.getValue("operator").jsonPrimitive.content,
            target = params["target"] as? JsonObject,
            expected = params["expected"],
            stableDurationMs = stableMs,
            timeoutMs = params["timeoutMs"]?.jsonPrimitive?.longOrNull ?: (5_000 + (stableMs ?: 0)),
        )
        val waiter = ConditionWaiter(AndroidReplayGateway(displayId = request.displayId))
        val result = runInterruptible { waiter.await(predicate, setOf(request.targetPackage)) }
        return when (result) {
            is AccessibilityResult.Failure -> throw displayFailure(result.error.code, request.displayId)
            is AccessibilityResult.Success -> if (result.value) {
                SessionExecutionResult("The requested UI condition was met.")
            } else {
                throw SessionFailureException("这块屏上的应用没有在规定时间内满足条件。")
            }
        }
    }

    private suspend fun executeAllowed(
        action: ProviderAction,
        targetPackage: String,
        displayId: Int,
    ): SessionExecutionResult = when (action.type) {
        "app.launch" -> launchApp(action, targetPackage)
        "app.stop" -> throw SessionFailureException(
            "Stopping another app is not supported by the non-privileged executor.",
        )

        "ui.wait" -> {
            // 读取 durationMs 参数，真实延迟指定毫秒，让 running 维持足够时间。
            val durationMs = action.params["durationMs"]?.toString()?.trim('"')?.toLongOrNull() ?: 1000L
            kotlinx.coroutines.delay(durationMs)
            SessionExecutionResult("Waited for ${durationMs}ms.")
        }
        "ui.assert" -> SessionExecutionResult("Assertion deferred to verification.")
        else -> executeAccessibilityAction(action, displayId, targetPackage)
    }

    private fun launchApp(
        action: ProviderAction,
        targetPackage: String,
    ): SessionExecutionResult {
        val requestedPackage = action.params["packageName"]
            ?.toString()
            ?.trim('"')
            ?: throw SessionFailureException("The launch action has no package name.")
        if (requestedPackage != targetPackage) {
            throw SessionFailureException("The launch action targets a different package.")
        }
        val intent = applicationContext.packageManager
            .getLaunchIntentForPackage(requestedPackage)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: throw SessionFailureException("The target app has no launchable activity.")
        applicationContext.startActivity(intent)
        return SessionExecutionResult("Launched the authorized target app.")
    }

    private fun executeAccessibilityAction(
        action: ProviderAction,
        displayId: Int,
        targetPackage: String,
    ): SessionExecutionResult {
        val command = try {
            commandParser.parse(
                kotlinx.serialization.json.buildJsonObject {
                    put("type", kotlinx.serialization.json.JsonPrimitive(action.type))
                    put("params", action.params)
                },
            )
        } catch (error: BridgeException) {
            throw SessionFailureException(error.message ?: "The action cannot be executed.", error)
        }
        val result = if (displayId == 0) {
            AccessibilityRuntime.execute(command)
        } else {
            // 没有控件选择器的整屏滚动也必须在提交时复核目标应用。
            val bound = if (command is AccessibilityCommand.Scroll) {
                command.copy(expectedPackage = targetPackage)
            } else command
            AccessibilityRuntime.executeOnDisplay(bound, displayId)
        }
        return when (result) {
            is AccessibilityResult.Failure -> {
                if (displayId > 0 && result.error.code in setOf(
                        AccessibilityErrorCode.DEVICE_LOCKED, AccessibilityErrorCode.DISPLAY_NOT_FOUND,
                    )
                ) throw displayFailure(result.error.code, displayId)
                throw SessionFailureException(result.error.message)
            }
            is AccessibilityResult.Success -> SessionExecutionResult(
                "Executed ${action.type} through ${result.value.route.name.lowercase()}.",
            )
        }
    }
}

class AndroidAutomationSessionFactory(
    context: Context,
    private val providerRepository: ProviderConfigRepository,
    private val accessibilityRepository: AccessibilitySettingsRepository,
    private val limits: SessionLimits = SessionLimits(),
) : AutomationSessionFactory {
    private val applicationContext = context.applicationContext

    override fun create(): Result<AutomationSessionEngine> = runCatching {
        val storedProvider = providerRepository.load()
        // LOCAL_DEMO 不需要 API key，用于无真实 AI 时的 UI/流程验证。
        val provider: AutomationProvider = when (storedProvider.config.type) {
            ProviderType.LOCAL_DEMO -> LocalDemoProvider()
            ProviderType.OPENAI -> {
                val apiKeyChars = providerRepository.readApiKey()
                    ?: throw SessionFailureException("Configure an AI Provider API key first.")
                val apiKey = try {
                    apiKeyChars.concatToString()
                } finally {
                    apiKeyChars.fill('\u0000')
                }
                OpenAICompatibleProvider(
                    config = storedProvider.config,
                    apiKey = apiKey,
                    actionParser = ProviderActionParser(),
                )
            }
        }
        val settings = accessibilityRepository.load()
        if (!settings.isReady) {
            throw SessionFailureException(
                "Accept the accessibility disclosure and configure target packages first.",
            )
        }
        AutomationSessionEngine(
            observer = RuntimeSessionObserver(checkDisplay = applicationContext::checkSessionDisplay),
            planner = SessionPlanner { request ->
                // 屏幕来自本次不可变请求。Provider 保持会话级实例，不读取界面上下一次的选择。
                val display = SessionVisualSource(applicationContext, request.displayId)
                ProviderSessionPlanner(
                    provider = provider,
                    currentSnapshot = display::snapshot,
                    acquireAuthorization = display::authorization,
                    captureGeometry = display.geometry::capture,
                    visualContextFactory = AndroidAuthorizedVisualActionContextFactory(display),
                    screenshotCapture = display::capture,
                ).plan(request)
            },
            executor = RuntimeSessionExecutor(applicationContext),
            riskPolicy = AutomationRiskPolicy(settings.targetPackages),
            limits = limits,
        )
    }

    override fun configuredTargetPackages(): Set<String> =
        accessibilityRepository.load().targetPackages
}
