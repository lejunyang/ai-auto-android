package dev.aiauto.android.automation.recording

/**
 * 功能用途：实现 ReplayEngine 对应的语义录制、脚本持久化或确定性回放能力。
 */

import dev.aiauto.android.accessibility.AccessibilityRuntime
import dev.aiauto.android.accessibility.model.AccessibilityCommand
import dev.aiauto.android.accessibility.model.AccessibilityError
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.ActionExecution
import dev.aiauto.android.accessibility.model.NodeTarget
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.selector.SelectorMatch
import dev.aiauto.android.accessibility.selector.SelectorMatcher
import dev.aiauto.android.bridge.AccessibilityCommandJsonParser
import dev.aiauto.android.bridge.BridgeException
import dev.aiauto.android.automation.recording.replay.visual.ExplicitVisualReplayErrorCode
import dev.aiauto.android.automation.recording.replay.visual.ExplicitVisualReplayResult
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationProvider
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayAuthorizationRequest
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayRequest
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayRunAuthorization
import dev.aiauto.android.automation.recording.replay.visual.VisualReplayRunRequest
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

interface ReplayGateway {
    /** null 保留旧活动窗口语义。显式显示绑定整次回放，不能在步骤间切换。 */
    val displayId: Int? get() = null

    /** 上一动作的异步事件尚未完成归因时，后续提交会被触摸监视器拒绝。 */
    fun hasPendingAction(): Boolean = false

    fun snapshot(expectedPackage: String?): AccessibilityResult<UiNodeSnapshot>

    fun execute(action: RecordedAction): AccessibilityResult<ActionExecution>
}

interface SecretResolver {
    fun resolve(alias: String): String?
}

interface ReplayTime {
    fun nowMs(): Long

    fun sleep(ms: Long)
}

fun interface ExplicitVisualReplayPort {
    fun replay(request: VisualReplayRequest): ExplicitVisualReplayResult
}

interface VisualReplayRunPort {
    fun beginRun(
        request: VisualReplayRunRequest,
        authorizationRequest: VisualReplayAuthorizationRequest,
        authorization: VisualReplayRunAuthorization?,
    ): Boolean

    fun endRun()
}

object SystemReplayTime : ReplayTime {
    override fun nowMs(): Long = System.currentTimeMillis()

    override fun sleep(ms: Long) = Thread.sleep(ms)
}

private fun ReplayGateway.snapshotForReplay(
    targetPackages: Set<String>,
    expectedPackage: String? = null,
): AccessibilityResult<UiNodeSnapshot> {
    if (targetPackages.isEmpty()) {
        return AccessibilityResult.Failure(
            code = AccessibilityErrorCode.TARGET_PACKAGES_NOT_CONFIGURED,
            message = "The script does not declare any target packages",
        )
    }
    if (expectedPackage != null && expectedPackage !in targetPackages) {
        return AccessibilityResult.Failure(
            code = AccessibilityErrorCode.PACKAGE_NOT_ALLOWED,
            message = "The action target package is not allowed by the script",
        )
    }
    return when (val snapshot = snapshot(expectedPackage)) {
        is AccessibilityResult.Failure -> snapshot
        is AccessibilityResult.Success -> {
            val currentPackage = snapshot.value.packageName
            when {
                currentPackage !in targetPackages -> AccessibilityResult.Failure(
                    code = AccessibilityErrorCode.PACKAGE_NOT_ALLOWED,
                    message = "The active package is not allowed by the script",
                )

                expectedPackage != null && currentPackage != expectedPackage ->
                    AccessibilityResult.Failure(
                        code = AccessibilityErrorCode.PACKAGE_NOT_ALLOWED,
                        message = "The active package does not match the action target",
                        retryable = true,
                    )

                else -> snapshot
            }
        }
    }
}

class AndroidReplayGateway(
    private val commandParser: AccessibilityCommandJsonParser =
        AccessibilityCommandJsonParser(),
    override val displayId: Int? = null,
) : ReplayGateway {
    override fun hasPendingAction(): Boolean = AccessibilityRuntime.hasPendingAction()

    override fun snapshot(expectedPackage: String?): AccessibilityResult<UiNodeSnapshot> =
        if (displayId == null) AccessibilityRuntime.snapshot(expectedPackage)
        else AccessibilityRuntime.snapshotOnDisplay(displayId)

    override fun execute(action: RecordedAction): AccessibilityResult<ActionExecution> {
        val command = try {
            commandParser.parse(
                buildJsonObject {
                    put("type", JsonPrimitive(action.type))
                    put("params", action.params)
                },
            )
        } catch (error: BridgeException) {
            return AccessibilityResult.Failure(
                code = AccessibilityErrorCode.INVALID_ACTION,
                message = error.message,
            )
        }
        return if (displayId == null) AccessibilityRuntime.executeReplay(command)
        else AccessibilityRuntime.executeOnDisplay(command, displayId)
    }
}

/** 关窗、换包时可重新观察；屏被移除、凭据锁定和未授权等错误必须立即上报。 */
private fun AccessibilityResult.Failure.isWindowTransition(): Boolean =
    error.code == AccessibilityErrorCode.WINDOW_UNAVAILABLE ||
        error.code == AccessibilityErrorCode.PACKAGE_NOT_ALLOWED

/**
 * 只有目标在提交前丢失才能重试，这些错误都在动作路由调用平台之前返回。
 * 平台拒绝、取消或超时不能证明控件没收到动作，一律不重发。
 */
private fun AccessibilityResult.Failure.isBeforeSubmission(): Boolean =
    isWindowTransition() || error.code == AccessibilityErrorCode.SELECTOR_NOT_FOUND

class ConditionWaiter(
    private val gateway: ReplayGateway,
    private val selectorMatcher: SelectorMatcher = SelectorMatcher(),
    private val time: ReplayTime = SystemReplayTime,
    private val pollIntervalMs: Long = 100,
) {
    fun await(
        predicate: RecordedPredicate,
        targetPackages: Set<String>,
    ): AccessibilityResult<Boolean> {
        val deadline = time.nowMs() + predicate.timeoutMs
        var stableSince: Long? = null
        var previousFingerprint: String? = null
        do {
            val root = when (val snapshot = gateway.snapshotForReplay(targetPackages)) {
                is AccessibilityResult.Failure -> {
                    if (!snapshot.isWindowTransition()) return snapshot
                    // 空窗口既不能满足 notExists，也不能计作 UI 稳定时间。
                    previousFingerprint = null
                    stableSince = null
                    val remaining = deadline - time.nowMs()
                    if (remaining <= 0) return snapshot
                    time.sleep(minOf(pollIntervalMs, remaining))
                    continue
                }
                is AccessibilityResult.Success -> snapshot.value
            }
            val satisfied = when (predicate.kind) {
                "node", "text" -> evaluateNode(root, predicate)
                "package", "window" -> evaluatePackage(root, predicate)
                "uiStable" -> {
                    val current = snapshotFingerprint(root)
                    if (current == previousFingerprint) {
                        stableSince = stableSince ?: time.nowMs()
                    } else {
                        stableSince = null
                    }
                    previousFingerprint = current
                    val duration = predicate.stableDurationMs ?: DEFAULT_STABLE_DURATION_MS
                    stableSince?.let { time.nowMs() - it >= duration } == true
                }

                else -> false
            }
            if (satisfied) {
                return AccessibilityResult.Success(true)
            }
            val remaining = deadline - time.nowMs()
            if (remaining <= 0) {
                return AccessibilityResult.Success(false)
            }
            time.sleep(minOf(pollIntervalMs, remaining))
        } while (time.nowMs() <= deadline)
        return AccessibilityResult.Success(false)
    }

    private fun evaluateNode(
        root: UiNodeSnapshot,
        predicate: RecordedPredicate,
    ): Boolean {
        val target = predicate.target?.let(::targetFromJson) ?: return false
        val match = selectorMatcher.match(root, target)
        val found = match is SelectorMatch.Found
        return when (predicate.operator) {
            "exists" -> found
            "notExists" -> !found
            "equals", "contains", "matches" -> {
                val node = (match as? SelectorMatch.Found)?.node ?: return false
                val actual = node.text.orEmpty()
                val expected = predicate.expected?.jsonPrimitive?.contentOrNull.orEmpty()
                when (predicate.operator) {
                    "equals" -> actual == expected
                    "contains" -> expected in actual
                    "matches" -> runCatching { Regex(expected).containsMatchIn(actual) }
                        .getOrDefault(false)

                    else -> false
                }
            }

            else -> false
        }
    }

    private fun evaluatePackage(
        root: UiNodeSnapshot,
        predicate: RecordedPredicate,
    ): Boolean {
        val actual = root.packageName.orEmpty()
        val expected = predicate.expected?.jsonPrimitive?.contentOrNull.orEmpty()
        return when (predicate.operator) {
            "equals" -> actual == expected
            "contains" -> expected in actual
            "matches" -> runCatching { Regex(expected).matches(actual) }.getOrDefault(false)
            else -> false
        }
    }

    private fun snapshotFingerprint(root: UiNodeSnapshot): String =
        buildString {
            fun appendNode(node: UiNodeSnapshot) {
                append(node.packageName)
                append('|')
                append(node.className)
                append('|')
                append(node.resourceId)
                append('|')
                append(node.text)
                append(';')
                node.children.forEach(::appendNode)
            }
            appendNode(root)
        }

    private companion object {
        const val DEFAULT_STABLE_DURATION_MS = 300L
    }
}

class ReplayEngine(
    private val gateway: ReplayGateway,
    private val secretResolver: SecretResolver,
    private val explicitVisualReplay: ExplicitVisualReplayPort? = null,
    private val selectorMatcher: SelectorMatcher = SelectorMatcher(),
    private val time: ReplayTime = SystemReplayTime,
    private val waiter: ConditionWaiter = ConditionWaiter(
        gateway = gateway,
        selectorMatcher = selectorMatcher,
        time = time,
    ),
    private val runIdFactory: () -> String = { UUID.randomUUID().toString() },
) {
    fun replay(
        script: AutomationScript,
        secrets: Map<String, String> = emptyMap(),
        visualAuthorizationProvider: VisualReplayAuthorizationProvider? = null,
    ): ReplayReport {
        require(script.schemaVersion == RECORDING_SCHEMA_VERSION)
        val startedAt = time.nowMs()
        fun reject(step: RecordedStep, code: String, message: String) = ReplayReport(
            scriptId = script.id,
            startedAtMs = startedAt,
            finishedAtMs = time.nowMs(),
            succeeded = false,
            requiresIntervention = false,
            steps = listOf(failure(step, 0, code, message)),
        )
        // 停用的步骤视同不在脚本里：不参与任何预检，也不读取它的 secret 或申请视觉授权。
        val enabledSteps = script.steps.filter(RecordedStep::enabled)
        if (enabledSteps.isEmpty() && script.steps.isNotEmpty()) {
            // 什么都没执行时不能报告回放完成。
            return ReplayReport(
                scriptId = script.id,
                startedAtMs = startedAt,
                finishedAtMs = time.nowMs(),
                succeeded = false,
                requiresIntervention = false,
                steps = script.steps.map {
                    skipped(it).copy(
                        errorCode = "NO_ENABLED_STEPS",
                        message = "Every step is disabled, so nothing was replayed",
                    )
                },
            )
        }
        // 已知缺步的脚本不能执行前半段再停在半路，也不能自行跳过缺口；停用缺口由用户决定。
        val gap = script.steps.indexOfFirst { it.enabled && it.isGap() }
        if (gap >= 0) {
            val event = script.steps[gap].gapEvent()
            val message = if (event in SYSTEM_GAP_LABELS) {
                "Step ${gap + 1} marks a system action ($event) that scripts cannot replay. " +
                    "Disable or delete the marker if it is not needed"
            } else {
                "Step ${gap + 1} was not recorded. Record it again, or disable or delete the marker if it is not needed"
            }
            return reject(script.steps[gap], "STEP_NOT_RECORDED", message)
        }
        // 在读取 secret、申请视觉授权或执行任何前缀之前审查完整脚本。新动作默认不可定向。
        if ((gateway.displayId ?: 0) > 0) {
            val index = script.steps.indexOfFirst { it.enabled && !it.supportsVirtualDisplay() }
            if (index >= 0) {
                val step = script.steps[index]
                val reason = "Step ${index + 1} (${step.action.type}) cannot target a virtual display"
                return reject(step, "CAPABILITY_UNAVAILABLE", reason)
            }
        }
        val results = mutableListOf<ReplayStepResult>()
        var requiresIntervention = false
        val targetPackages = script.targetPackages.toSet()
        val visualStepIds = enabledSteps
            .filter { it.provenance in EXPLICIT_VISUAL_PROVENANCE }
            .map(RecordedStep::id)
            .toSet()
        val visualRun = visualStepIds.takeIf(Set<String>::isNotEmpty)?.let {
            VisualReplayRunRequest(
                runId = runIdFactory(),
                scriptId = script.id,
                scriptRevision = script.revision,
                startedAtMs = startedAt,
                visualStepIds = visualStepIds,
            )
        }
        val runPort = explicitVisualReplay as? VisualReplayRunPort
        val visualRunReady = visualRun?.let { request ->
            val authorizationRequest = VisualReplayAuthorizationRequest(
                runId = request.runId,
                scriptId = request.scriptId,
                scriptRevision = request.scriptRevision,
                requestedAtMs = request.startedAtMs,
                visualStepIds = request.visualStepIds,
            )
            val authorization = try {
                visualAuthorizationProvider?.authorize(authorizationRequest)
            } catch (_: Throwable) {
                null
            }
            if (runPort == null) {
                runCatching { authorization?.close() }
                false
            } else {
                runPort.beginRun(request, authorizationRequest, authorization)
            }
        } ?: true

        try {
            // 上一个执行的步骤若离开了目标应用，记下它，后一步失败时才能说清原因。
            var leavingStep: Int? = null
            for ((index, step) in script.steps.withIndex()) {
                if (!step.enabled) {
                    results += skipped(step)
                    continue
                }
                val replayed = replayStep(
                    step = step,
                    environment = script.environment,
                    targetPackages = targetPackages,
                    secrets = secrets,
                    visualRun = visualRun,
                    visualRunReady = visualRunReady,
                )
                val result = leavingStep?.let { explainMissingTarget(replayed, it, script, targetPackages) } ?: replayed
                leavingStep = index.takeIf { step.action.type in TARGET_LEAVING_ACTIONS }
                results += result
                if (result.status == ReplayStepStatus.FAILED) {
                    requiresIntervention = step.failurePolicy == "requestIntervention"
                    break
                }
            }
        } finally {
            if (visualRun != null) {
                runPort?.endRun()
            }
        }
        return ReplayReport(
            scriptId = script.id,
            startedAtMs = startedAt,
            finishedAtMs = time.nowMs(),
            succeeded = results.size == script.steps.size &&
                results.none { it.status == ReplayStepStatus.FAILED },
            requiresIntervention = requiresIntervention,
            steps = results,
        )
    }

    /** 旧导入脚本可能只带坐标，没有视觉来源标记。语义选择器附带的录制边界仍可保留。 */
    private fun RecordedStep.supportsVirtualDisplay(): Boolean {
        if (provenance in EXPLICIT_VISUAL_PROVENANCE || visualTarget != null) return false
        if (action.type == "ui.wait" || action.type == "ui.assert") return true
        if (action.type !in SEMANTIC_ACTION_TYPES) return false
        val target = action.params["target"] as? JsonObject ?: return action.type == "ui.scroll"
        return !(target["selectorCandidates"] as? JsonArray).isNullOrEmpty()
    }

    private fun replayStep(
        step: RecordedStep,
        environment: ScriptEnvironment?,
        targetPackages: Set<String>,
        secrets: Map<String, String>,
        visualRun: VisualReplayRunRequest?,
        visualRunReady: Boolean,
    ): ReplayStepResult {
        val resolved = resolveSecret(step.action, secrets) ?: return failure(
            step = step,
            attempts = 0,
            code = "SECRET_REQUIRED",
            message = "A required secret value was not provided",
        )
        if (resolved.type == "ui.wait" || resolved.type == "ui.assert") {
            val predicate = resolved.toPredicate() ?: return failure(
                step = step,
                attempts = 0,
                code = "INVALID_PREDICATE",
                message = "The recorded condition is invalid",
            )
            return when (val waited = waiter.await(predicate, targetPackages)) {
                is AccessibilityResult.Failure -> failure(
                    step = step,
                    attempts = 0,
                    code = waited.error.code.name,
                    message = waited.error.message,
                )

                is AccessibilityResult.Success -> if (waited.value) {
                    ReplayStepResult(
                        stepId = step.id,
                        status = ReplayStepStatus.SUCCEEDED,
                        attempts = 1,
                    )
                } else {
                    failure(
                        step = step,
                        attempts = 1,
                        code = "CONDITION_TIMEOUT",
                        message = "The recorded condition did not become true",
                    )
                }
            }
        }
        if (step.provenance in EXPLICIT_VISUAL_PROVENANCE) {
            val port = explicitVisualReplay ?: return failure(
                step = step,
                attempts = 0,
                code = ExplicitVisualReplayErrorCode.VISUAL_REPLAY_UNAVAILABLE.name,
                message = "Explicit visual replay is unavailable",
            )
            if (!visualRunReady || visualRun == null) {
                return failure(
                    step = step,
                    attempts = 0,
                    code = ExplicitVisualReplayErrorCode.VISUAL_REBIND_REQUIRED.name,
                    message = "Fresh visual replay authorization is required",
                )
            }
            step.waitBefore?.let { predicate ->
                when (val waited = waiter.await(predicate, targetPackages)) {
                    is AccessibilityResult.Failure -> return failure(
                        step = step,
                        attempts = 0,
                        code = waited.error.code.name,
                        message = waited.error.message,
                    )

                    is AccessibilityResult.Success -> if (!waited.value) {
                        return failure(
                            step = step,
                            attempts = 0,
                            code = "CONDITION_TIMEOUT",
                            message = "The visual pre-action condition did not become true",
                        )
                    }
                }
            }
            val replayEnvironment = environment ?: return failure(
                step = step,
                attempts = 0,
                code = ExplicitVisualReplayErrorCode.SCREEN_METADATA_MISMATCH.name,
                message = "Visual replay requires recorded screen metadata",
            )
            return when (
                val visual = port.replay(
                    VisualReplayRequest(
                        step = step.copy(action = resolved),
                        environment = replayEnvironment,
                        targetPackages = targetPackages,
                        run = visualRun,
                    ),
                )
            ) {
                is ExplicitVisualReplayResult.Success -> {
                    step.waitAfter?.let { predicate ->
                        when (val waited = waiter.await(predicate, targetPackages)) {
                            is AccessibilityResult.Failure -> return failure(
                                step = step,
                                attempts = 1,
                                code = waited.error.code.name,
                                message = waited.error.message,
                            )

                            is AccessibilityResult.Success -> if (!waited.value) {
                                return failure(
                                    step = step,
                                    attempts = 1,
                                    code = "CONDITION_TIMEOUT",
                                    message = "The visual post-action condition did not become true",
                                )
                            }
                        }
                    }
                    ReplayStepResult(
                        stepId = step.id,
                        status = ReplayStepStatus.SUCCEEDED,
                        attempts = 1,
                        route = visual.execution.route.name,
                        matchScore = visual.execution.matchScore,
                    )
                }

                is ExplicitVisualReplayResult.Failure -> failure(
                    step = step,
                    attempts = if (visual.actionCommitCount == 0) 0 else 1,
                    code = visual.code.name,
                    message = visual.message,
                )
            }
        }
        val expectedPackage = resolved.params["target"]
            ?.let { it as? JsonObject }
            ?.get("packageName")
            ?.jsonPrimitive
            ?.contentOrNull
        val semanticTarget = semanticTarget(resolved)

        step.waitBefore?.let { predicate ->
            when (val before = waiter.await(predicate, targetPackages)) {
                is AccessibilityResult.Failure ->
                    return failure(step, 0, before.error.code.name, before.error.message)
                is AccessibilityResult.Success -> if (!before.value) {
                    return failure(step, 0, "CONDITION_TIMEOUT", "The pre-action condition timed out")
                }
            }
        }
        var lastFailure: AccessibilityError? = null
        repeat(step.retry.maxAttempts) { index ->
            val attempts = index + 1
            val root = when (
                val snapshot = snapshotBeforeAction(targetPackages, expectedPackage, semanticTarget)
            ) {
                is AccessibilityResult.Failure -> return failure(
                    step = step,
                    attempts = index,
                    code = snapshot.error.code.name,
                    message = snapshot.error.message,
                )

                is AccessibilityResult.Success -> snapshot.value
            }
            semanticTarget?.let { target ->
                when (val match = selectorMatcher.match(root, target)) {
                    is SelectorMatch.NotFound -> return failure(
                        step,
                        index,
                        "SELECTOR_LOW_CONFIDENCE",
                        "No semantic selector reached the minimum confidence",
                    )

                    is SelectorMatch.Ambiguous -> return failure(
                        step,
                        index,
                        "SELECTOR_AMBIGUOUS",
                        "Multiple semantic targets matched with similar confidence",
                    )

                    is SelectorMatch.Found -> Unit
                }
            }
            when (val execution = gateway.execute(resolved)) {
                is AccessibilityResult.Success -> {
                    val submitted = ReplayStepResult(
                        stepId = step.id,
                        status = ReplayStepStatus.SUCCEEDED,
                        attempts = attempts,
                        route = execution.value.route.name,
                        matchScore = execution.value.matchScore,
                    )
                    val leaving = step.action.type in TARGET_LEAVING_ACTIONS
                    // 旧脚本给离开动作也录了默认的稳定等待，它在目标应用之外永远不成立，这里不采用。
                    val predicate = step.waitAfter?.takeUnless { leaving && it.kind == "uiStable" }
                    if (predicate == null) {
                        if (leaving) awaitDeparture(root.packageName, targetPackages)
                        return submitted
                    }
                    // 动作已经提交，后置验证失败时只保留回执，不能再发一次。
                    return when (val waited = waiter.await(predicate, targetPackages)) {
                        is AccessibilityResult.Failure -> submitted.copy(
                            status = ReplayStepStatus.FAILED,
                            errorCode = waited.error.code.name,
                            message = "Action submitted. ${waited.error.message}",
                        )

                        is AccessibilityResult.Success -> if (waited.value) submitted else submitted.copy(
                            status = ReplayStepStatus.FAILED,
                            errorCode = "CONDITION_TIMEOUT",
                            message = "Action submitted. The post-action condition timed out",
                        )
                    }
                }

                is AccessibilityResult.Failure -> {
                    if (!execution.isBeforeSubmission()) {
                        return failure(step, attempts, execution.error.code.name, execution.error.message)
                    }
                    lastFailure = execution.error
                }
            }
            if (attempts < step.retry.maxAttempts) {
                time.sleep(step.retry.backoffMs)
            }
        }

        return failure(
            step = step,
            attempts = step.retry.maxAttempts,
            code = lastFailure?.code?.name ?: "ACTION_FAILED",
            message = lastFailure?.message ?: "The recorded action failed",
        )
    }

    /**
     * 同一应用跳页期间旧根可能仍可读，上一动作的触摸归因也可能还没结束。
     * 两者都就绪后才提交，最多等 2 秒；默认与定屏回放共用这一规则。
     */
    private fun snapshotBeforeAction(
        packages: Set<String>,
        expected: String?,
        target: NodeTarget?,
    ): AccessibilityResult<UiNodeSnapshot> {
        val deadline = time.nowMs() + TRANSITION_TIMEOUT_MS
        while (true) {
            val snapshot = gateway.snapshotForReplay(packages, expected)
            val pending = snapshot is AccessibilityResult.Success && gateway.hasPendingAction()
            when (snapshot) {
                is AccessibilityResult.Failure -> if (!snapshot.isWindowTransition()) return snapshot
                is AccessibilityResult.Success -> {
                    if (!pending && (target == null ||
                            selectorMatcher.match(snapshot.value, target) !is SelectorMatch.NotFound)
                    ) return snapshot
                }
            }
            val remaining = deadline - time.nowMs()
            if (remaining <= 0 && pending) return AccessibilityResult.Failure(
                AccessibilityErrorCode.ACTION_FAILED, "Timed out waiting for the preceding action's events",
            )
            if (remaining <= 0) return snapshot
            time.sleep(minOf(100L, remaining))
        }
    }

    /**
     * 系统接受离开动作后，原应用还会短暂留在前台。等它离开再继续，避免后一步提交到正在退出的界面。
     * 目标本身就是桌面时不会离开，最多等 2 秒，之后仍由后一步自己的前台检查把关。
     */
    private fun awaitDeparture(from: String?, packages: Set<String>) {
        val deadline = time.nowMs() + TRANSITION_TIMEOUT_MS
        while (true) {
            val snapshot = gateway.snapshotForReplay(packages)
            if (snapshot !is AccessibilityResult.Success || snapshot.value.packageName != from) return
            val remaining = deadline - time.nowMs()
            if (remaining <= 0) return
            time.sleep(minOf(100L, remaining))
        }
    }

    /** 离开后的下一步没有提交，且目标应用仍不在前台时，用离开的步骤解释失败；其他失败保留原错误。 */
    private fun explainMissingTarget(
        result: ReplayStepResult,
        leavingStep: Int,
        script: AutomationScript,
        packages: Set<String>,
    ): ReplayStepResult? {
        if (result.route != null || result.errorCode !in MISSING_TARGET_CODES) return null
        val snapshot = gateway.snapshotForReplay(packages) as? AccessibilityResult.Failure ?: return null
        if (!snapshot.isWindowTransition()) return null
        val type = script.steps[leavingStep].action.type
        return result.copy(
            errorCode = "TARGET_APP_LEFT",
            message = "Step ${leavingStep + 1} ($type) left the target app and it did not return to the foreground. " +
                "Disable that step or make it the last one",
        )
    }

    private fun resolveSecret(
        action: RecordedAction,
        secrets: Map<String, String>,
    ): RecordedAction? {
        if (action.type != "ui.setText") {
            return action
        }
        val alias = action.params["secretRef"]?.jsonPrimitive?.contentOrNull ?: return action
        val value = secrets[alias] ?: secretResolver.resolve(alias) ?: return null
        return action.copy(
            params = buildJsonObject {
                action.params.forEach { (key, element) ->
                    if (key != "secretRef") {
                        put(key, element)
                    }
                }
                put("text", JsonPrimitive(value))
            },
        )
    }

    private fun semanticTarget(action: RecordedAction): NodeTarget? {
        if (action.type !in SEMANTIC_ACTION_TYPES) {
            return null
        }
        val rawTarget = action.params["target"] as? JsonObject ?: return null
        return targetFromJson(rawTarget)
    }

    private fun RecordedAction.toPredicate(): RecordedPredicate? {
        val kind = params["kind"]?.jsonPrimitive?.contentOrNull ?: return null
        val operator = params["operator"]?.jsonPrimitive?.contentOrNull ?: return null
        return RecordedPredicate(
            kind = kind,
            operator = operator,
            target = params["target"] as? JsonObject,
            expected = params["expected"],
            stableDurationMs = params["stableDurationMs"]?.jsonPrimitive?.longOrNull,
            timeoutMs = params["timeoutMs"]?.jsonPrimitive?.longOrNull ?: 5_000,
        )
    }

    private fun failure(
        step: RecordedStep,
        attempts: Int,
        code: String,
        message: String,
    ): ReplayStepResult = ReplayStepResult(
        stepId = step.id,
        status = ReplayStepStatus.FAILED,
        attempts = attempts,
        errorCode = code,
        message = message,
    )

    private fun skipped(step: RecordedStep): ReplayStepResult =
        ReplayStepResult(stepId = step.id, status = ReplayStepStatus.SKIPPED, attempts = 0)

    private companion object {
        val EXPLICIT_VISUAL_PROVENANCE = setOf(
            RecordingProvenance.VISUAL,
            RecordingProvenance.COORDINATE,
            RecordingProvenance.MANUAL,
        )
        val SEMANTIC_ACTION_TYPES = setOf(
            "ui.click",
            "ui.longClick",
            "ui.setText",
            "ui.scroll",
        )
        const val TRANSITION_TIMEOUT_MS = 2_000L

        /** 目标应用不在前台时，未提交的动作和等待可能返回的错误。 */
        val MISSING_TARGET_CODES = setOf(
            AccessibilityErrorCode.PACKAGE_NOT_ALLOWED.name,
            AccessibilityErrorCode.WINDOW_UNAVAILABLE.name,
            "CONDITION_TIMEOUT",
        )
    }
}

private fun targetFromJson(value: JsonObject): NodeTarget {
    val action = RecordedAction(
        type = "ui.click",
        params = buildJsonObject { put("target", value) },
    )
    return when (
        val command = try {
            AccessibilityCommandJsonParser().parse(
                buildJsonObject {
                    put("type", JsonPrimitive(action.type))
                    put("params", action.params)
                },
            )
        } catch (_: BridgeException) {
            null
        }
    ) {
        is AccessibilityCommand.Click -> command.target
        else -> NodeTarget()
    }
}
