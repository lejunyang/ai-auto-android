package dev.aiauto.android.ui.displayhost

/**
 * 功能用途：展示“虚拟屏服务”页，让用户经 Shizuku 在手机上启动或停止虚拟屏 helper。
 *
 * 启动与停止只由本页按钮触发；页面如实显示当前缺的前提，不代替用户授权。
 */

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiauto.android.R
import dev.aiauto.android.displayhost.HelperState
import dev.aiauto.android.displayhost.ShizukuAvailability
import dev.aiauto.android.displayhost.ShizukuDisplayHost
import dev.aiauto.android.ui.components.NoteText
import dev.aiauto.android.ui.components.NoticeBar
import dev.aiauto.android.ui.components.NoticeTone
import dev.aiauto.android.ui.components.PageDesc
import dev.aiauto.android.ui.components.PageHeading
import dev.aiauto.android.ui.components.ProtoCard
import dev.aiauto.android.ui.components.ProtoPrimaryButton
import dev.aiauto.android.ui.components.ProtoSecondaryButton
import dev.aiauto.android.ui.components.ScreenScaffold
import dev.aiauto.android.ui.components.TagChip
import dev.aiauto.android.ui.components.TagTone
import dev.aiauto.android.ui.theme.AppColors
import dev.aiauto.android.ui.theme.AppSpacing

@Composable
fun DisplayHostScreen(viewModel: DisplayHostViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // 用户常会切到 Shizuku 去启动或授权，每次回到本页都重新核对。
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    ScreenScaffold(
        title = stringResource(R.string.display_host_title),
        onBack = onBack,
        subtitle = stringResource(R.string.display_host_subtitle),
        infoText = stringResource(R.string.display_host_info),
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppSpacing.ScreenHorizontal)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PageHeading(text = stringResource(R.string.display_host_heading))
            PageDesc(text = stringResource(R.string.display_host_desc))
            StatusSection(
                state = state,
                onStart = viewModel::start,
                onStop = viewModel::stop,
                onRefresh = viewModel::refresh,
                onRequestPermission = viewModel::requestPermission,
                onOpenShizuku = { openShizuku(context) },
            )
            NoticeBar(
                text = stringResource(R.string.display_host_scope_body),
                title = stringResource(R.string.display_host_scope_title),
            )
        }
    }
}

@Composable
private fun StatusSection(
    state: DisplayHostUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRefresh: () -> Unit,
    onRequestPermission: () -> Unit,
    onOpenShizuku: () -> Unit,
) {
    val report = state.report
    val running = report?.state == HelperState.RUNNING
    ProtoCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.display_host_status),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = AppColors.Ink,
            )
            TagChip(
                text = stringResource(
                    when {
                        state.availability != ShizukuAvailability.READY -> R.string.display_host_tag_unavailable
                        report == null -> R.string.display_host_tag_unknown
                        running -> R.string.display_host_tag_running
                        report.state == HelperState.FOREIGN -> R.string.display_host_tag_foreign
                        else -> R.string.display_host_tag_stopped
                    },
                ),
                tone = if (running) TagTone.SUCCESS else TagTone.NEUTRAL,
            )
        }
        NoteText(
            text = if (running) stringResource(R.string.display_host_running_detail, report.pid, report.displays)
            else stringResource(availabilityText(state.availability)),
            modifier = Modifier.padding(top = 8.dp, bottom = 14.dp),
        )
        if (running && !report.sameBuild) {
            NoteText(
                text = stringResource(R.string.display_host_other_build),
                modifier = Modifier.padding(bottom = 14.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (state.availability) {
                ShizukuAvailability.READY -> {
                    if (running) {
                        ProtoPrimaryButton(
                            text = stringResource(R.string.display_host_stop),
                            onClick = onStop,
                            loading = state.busy,
                        )
                    } else {
                        ProtoPrimaryButton(
                            text = stringResource(R.string.display_host_start),
                            onClick = onStart,
                            enabled = report?.state == HelperState.STOPPED,
                            loading = state.busy,
                        )
                    }
                    ProtoSecondaryButton(
                        text = stringResource(R.string.display_host_refresh),
                        onClick = onRefresh,
                        enabled = !state.busy,
                    )
                }

                ShizukuAvailability.NEEDS_PERMISSION -> ProtoPrimaryButton(
                    text = stringResource(R.string.display_host_request_permission),
                    onClick = onRequestPermission,
                )

                ShizukuAvailability.NOT_RUNNING,
                ShizukuAvailability.OUTDATED,
                ShizukuAvailability.PERMISSION_BLOCKED,
                -> ProtoPrimaryButton(
                    text = stringResource(R.string.display_host_open_shizuku),
                    onClick = onOpenShizuku,
                )

                ShizukuAvailability.UNSUPPORTED_ANDROID,
                ShizukuAvailability.NOT_INSTALLED,
                ShizukuAvailability.ROOT_IDENTITY,
                -> Unit
            }
        }
    }
    (state.failure ?: report?.errorCode?.let { "${report.message.orEmpty()}（$it）" })?.let { message ->
        NoticeBar(text = message, tone = NoticeTone.AMBER, title = stringResource(R.string.display_host_error))
    }
}

private fun availabilityText(availability: ShizukuAvailability): Int = when (availability) {
    ShizukuAvailability.UNSUPPORTED_ANDROID -> R.string.display_host_need_android
    ShizukuAvailability.NOT_INSTALLED -> R.string.display_host_need_install
    ShizukuAvailability.NOT_RUNNING -> R.string.display_host_need_running
    ShizukuAvailability.OUTDATED -> R.string.display_host_need_update
    ShizukuAvailability.ROOT_IDENTITY -> R.string.display_host_root
    ShizukuAvailability.NEEDS_PERMISSION -> R.string.display_host_need_permission
    ShizukuAvailability.PERMISSION_BLOCKED -> R.string.display_host_permission_blocked
    ShizukuAvailability.READY -> R.string.display_host_ready
}

private fun openShizuku(context: Context) {
    context.packageManager.getLaunchIntentForPackage(ShizukuDisplayHost.MANAGER_PACKAGE)?.let(context::startActivity)
}
