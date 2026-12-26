package dev.aiauto.android.ui.components

/** 功能用途：为录制和 AI 会话提供可换行的选屏单选组，保留无障碍选择状态。 */

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.aiauto.android.R
import dev.aiauto.android.ui.theme.AppColors

@Composable
internal fun displayLabel(id: Int): String =
    if (id == 0) stringResource(R.string.record_display_primary)
    else stringResource(R.string.record_display_other, id)

@Composable
internal fun DisplayChoices(
    displayIds: List<Int>,
    selectedId: Int,
    enabled: Boolean,
    unavailable: Boolean,
    onSelect: (Int) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        maxItemsInEachRow = 3,
    ) {
        (listOf(0) + displayIds).forEach { id ->
            val selected = selectedId == id && !unavailable
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(13.dp))
                    .background(if (selected) AppColors.PrimaryContainer else AppColors.Surface)
                    .selectable(selected, enabled, Role.RadioButton) { onSelect(id) }
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = displayLabel(id),
                    fontSize = 14.sp,
                    color = if (selected) AppColors.Primary else AppColors.Muted,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}
