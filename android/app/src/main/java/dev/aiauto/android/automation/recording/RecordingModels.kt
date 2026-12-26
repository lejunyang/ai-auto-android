package dev.aiauto.android.automation.recording

/**
 * 功能用途：实现 RecordingModels 对应的语义录制、脚本持久化或确定性回放能力。
 */

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

const val RECORDING_SCHEMA_VERSION = "1.1"
const val RECORDING_LEGACY_SCHEMA_VERSION = "1.0"

/** 记录脚本或步骤的来源，避免编辑和回放阶段猜测坐标的可信度。 */
@Serializable
enum class RecordingProvenance {
    @SerialName("semantic")
    SEMANTIC,

    @SerialName("visual")
    VISUAL,

    @SerialName("coordinate")
    COORDINATE,

    @SerialName("manual")
    MANUAL,

    @SerialName("imported")
    IMPORTED,
}

/** 可持久化、可迁移且受 revision 乐观锁保护的自动化脚本。 */
@Serializable
data class AutomationScript(
    val id: String,
    val schemaVersion: String = RECORDING_SCHEMA_VERSION,
    val revision: Long = 1,
    val name: String,
    val description: String = "",
    val targetPackages: List<String>,
    val createdAt: String,
    val updatedAt: String = createdAt,
    val provenance: RecordingProvenance = RecordingProvenance.SEMANTIC,
    val requirements: ScriptRequirements = ScriptRequirements(),
    val environment: ScriptEnvironment? = null,
    val variables: List<ScriptVariable> = emptyList(),
    val steps: List<RecordedStep>,
)

@Serializable
data class ScriptRequirements(
    val minApiLevel: Int = 30,
    val capabilities: List<String> = listOf(
        "accessibility.snapshot",
        "accessibility.action",
    ),
)

@Serializable
data class ScriptEnvironment(
    val apiLevel: Int? = null,
    val logicalWidth: Int? = null,
    val logicalHeight: Int? = null,
    val densityDpi: Int? = null,
    val rotation: Int? = null,
    val locale: String? = null,
    val fontScale: Float? = null,
    val appVersion: String? = null,
)

@Serializable
data class ScriptVariable(
    val name: String,
    val type: String,
    val scope: String = "run",
    val sensitive: Boolean,
    @SerialName("default")
    val defaultValue: JsonElement? = null,
)

/** 视觉目标只保存可验证的归一化元数据；原图与本地路径在默认导出时剥离。 */
@Serializable
data class VisualTarget(
    val normalizedPoint: NormalizedPoint? = null,
    val normalizedBounds: NormalizedBounds? = null,
    val confidence: Double,
    val source: RecordingProvenance,
    val observationId: String? = null,
    val imageSha256: String? = null,
    val screenshotBase64: String? = null,
    val deviceLocalPath: String? = null,
)

@Serializable
data class NormalizedPoint(
    val x: Double,
    val y: Double,
)

@Serializable
data class NormalizedBounds(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
)

/** 单个录制步骤携带来源、启停状态及编辑器需要的等待和说明字段。 */
@Serializable
data class RecordedStep(
    val id: String,
    val recordedAtMs: Long = 0,
    val provenance: RecordingProvenance = RecordingProvenance.SEMANTIC,
    val enabled: Boolean = true,
    val action: RecordedAction,
    val visualTarget: VisualTarget? = null,
    val notes: String? = null,
    val waitBefore: RecordedPredicate? = null,
    val waitAfter: RecordedPredicate? = null,
    val retry: RetryPolicy = RetryPolicy(),
    val failurePolicy: String = "stop",
)

/** 录制时确有一步但不能录成动作的占位：找不到目标，或是脚本不支持的系统操作。只记事件种类，不可执行。 */
const val RECORDING_GAP_ACTION = "recording.gap"

/**
 * 会离开目标应用或锁住设备的系统操作，键是占位步骤的 `event`，值供界面说明。
 * 打开通知栏等面板后读不到目标应用，回放必然停在半路，因此只留标记，不作为可执行步骤。
 */
val SYSTEM_GAP_LABELS = mapOf(
    "notifications" to "打开通知栏",
    "quickSettings" to "打开快捷设置",
    "dismissNotificationShade" to "收起通知栏",
    "lockScreen" to "锁屏",
    "powerDialog" to "打开电源菜单",
    "takeScreenshot" to "系统截屏",
    "keyboardShortcuts" to "打开快捷键帮助",
)

/** 执行后目标应用会离开前台的动作，不能用“目标界面稳定”作为后置条件。 */
val TARGET_LEAVING_ACTIONS = setOf("ui.home", "ui.recents")

fun RecordedStep.isGap(): Boolean = action.type == RECORDING_GAP_ACTION

fun RecordedStep.gapEvent(): String? =
    (action.params["event"] as? JsonPrimitive)?.contentOrNull?.takeIf { isGap() }

@Serializable
data class RecordedAction(
    val type: String,
    val params: JsonObject,
)

@Serializable
data class RecordedPredicate(
    val kind: String,
    val operator: String,
    val target: JsonObject? = null,
    val expected: JsonElement? = null,
    val stableDurationMs: Long? = null,
    val timeoutMs: Long = 5_000,
)

@Serializable
data class RetryPolicy(
    val maxAttempts: Int = 2,
    val backoffMs: Long = 250,
    val backoffMultiplier: Double = 1.0,
    val maxBackoffMs: Long? = null,
) {
    init {
        require(maxAttempts in 1..5)
        require(backoffMs in 0..30_000)
        require(backoffMultiplier in 1.0..10.0)
        require(maxBackoffMs == null || maxBackoffMs in backoffMs..300_000)
    }
}

data class AutomationScriptSummary(
    val id: String,
    val name: String,
    val targetPackages: List<String>,
    val createdAt: String,
    val stepCount: Int,
    val requirements: ScriptRequirements,
)

enum class RecordingStatus {
    IDLE,
    RECORDING,
    PAUSED,
}

data class RecordingDraft(
    val status: RecordingStatus = RecordingStatus.IDLE,
    val name: String = "",
    val targetPackages: Set<String> = emptySet(),
    val startedAtMs: Long? = null,
    val steps: List<RecordedStep> = emptyList(),
    val variables: List<ScriptVariable> = emptyList(),
    val errorMessage: String? = null,
)

enum class ReplayStepStatus {
    SUCCEEDED,
    FAILED,
    SKIPPED,
}

data class ReplayStepResult(
    val stepId: String,
    val status: ReplayStepStatus,
    val attempts: Int,
    val route: String? = null,
    val matchScore: Double? = null,
    val errorCode: String? = null,
    val message: String? = null,
)

data class ReplayReport(
    val scriptId: String,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val succeeded: Boolean,
    val requiresIntervention: Boolean,
    val steps: List<ReplayStepResult>,
)
