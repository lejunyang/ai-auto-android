package dev.aiauto.android.ui.recording

/**
 * 功能用途：实现 RecordingDetailScreen 对应的录制、脚本预览、保存与回放交互。
 */

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import dev.aiauto.android.ui.components.ProtoPrimaryButton
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import dev.aiauto.android.ui.components.ProtoSecondaryButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

import dev.aiauto.android.R
import dev.aiauto.android.automation.recording.AutomationScript
import dev.aiauto.android.automation.recording.RecordedStep
import dev.aiauto.android.automation.recording.ReplayReport
import dev.aiauto.android.automation.recording.ReplayStepStatus
import dev.aiauto.android.ui.components.ScreenScaffold

@Composable
fun RecordingDetailScreen(
    script: AutomationScript,
    replayReport: ReplayReport?,
    busy: Boolean,
    errorMessage: String?,
    requiredSecretRefs: List<String>,
    secretValues: Map<String, String>,
    onSecretChanged: (String, String) -> Unit,
    onReplay: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
) {
    ScreenScaffold(
        title = script.name,
        onBack = onBack,
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = script.targetPackages.joinToString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.recording_step_count, script.steps.size),
                style = MaterialTheme.typography.titleMedium,
            )
            RecordingGapNotice(script.steps)
            if (requiredSecretRefs.isNotEmpty()) {
                Card {
                    Text(
                        text = stringResource(R.string.recording_secret_required),
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                requiredSecretRefs.forEach { alias ->
                    OutlinedTextField(
                        value = secretValues[alias].orEmpty(),
                        onValueChange = { value -> onSecretChanged(alias, value) },
                        label = {
                            Text(stringResource(R.string.recording_secret_label, alias))
                        },
                        supportingText = {
                            Text(stringResource(R.string.recording_secret_memory_notice))
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !busy,
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(RecordingTestTags.secretInput(alias)),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ProtoPrimaryButton(
                    text = stringResource(R.string.recording_replay),
                    onClick = onReplay,
                    enabled = !busy && hasRequiredSecrets(
                        requiredRefs = requiredSecretRefs,
                        secretValues = secretValues,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag(RecordingTestTags.REPLAY),
                )
                ProtoSecondaryButton(
                    text = "编辑",
                    onClick = onEdit,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )
                ProtoSecondaryButton(
                    text = stringResource(R.string.recording_delete),
                    onClick = onDelete,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )
            }
            errorMessage?.let { message ->
                Text(text = message, color = MaterialTheme.colorScheme.error)
            }
            replayReport?.let { report ->
                ReplayReportCard(report, script.steps)
            }
            Text(
                text = stringResource(R.string.recording_all_steps),
                style = MaterialTheme.typography.titleMedium,
            )
            // 从 PackageManager 查询步骤中涉及的包名→应用 label 映射。
            val context = LocalContext.current
            val pkgNames = remember(script) {
                script.steps.mapNotNull { step ->
                    val target = step.action.params["target"] as? kotlinx.serialization.json.JsonObject
                    (target?.get("packageName") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                }.toSet() + script.targetPackages
            }
            val pkgLabel = produceState<Map<String, String>>(initialValue = emptyMap(), pkgNames) {
                value = withContext(Dispatchers.Default) {
                    pkgNames.associateWith { pkg ->
                        runCatching {
                            val pm = context.packageManager
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        }.getOrDefault(pkg.substringAfterLast('.'))
                    }
                }
            }
            script.steps.forEachIndexed { index, step ->
                RecordingStepCard(number = index + 1, step = step, packageLabel = pkgLabel.value)
            }
        }
    }
}

@Composable
private fun ReplayReportCard(report: ReplayReport, scriptSteps: List<RecordedStep>) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(RecordingTestTags.REPLAY_RESULT),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (report.succeeded) {
                    stringResource(R.string.recording_replay_succeeded)
                } else {
                    stringResource(R.string.recording_replay_failed)
                },
                style = MaterialTheme.typography.titleMedium,
                color = if (report.succeeded) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
            if (report.requiresIntervention) {
                Text(
                    text = stringResource(R.string.recording_replay_intervention),
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.testTag(RecordingTestTags.REPLAY_INTERVENTION),
                )
            }
            report.steps.forEachIndexed { index, step ->
                // 预检拒绝时报告只有出问题的那一步，序号要按它在脚本里的位置显示。
                val number = (scriptSteps.indexOfFirst { it.id == step.stepId }.takeIf { it >= 0 } ?: index) + 1
                val status = when (step.status) {
                    ReplayStepStatus.SUCCEEDED -> "OK"
                    ReplayStepStatus.FAILED -> "FAILED"
                    ReplayStepStatus.SKIPPED -> stringResource(R.string.recording_replay_step_skipped)
                }
                Text(
                    text = "$number. $status · ${step.route.orEmpty()} · " +
                        "${step.errorCode.orEmpty()}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
