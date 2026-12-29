package com.minidrop.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MiniDropTabs(
    titles: List<String>,
    selected: Int,
    enabled: Boolean = true,
    alert: Int? = null,
    onSelect: (Int) -> Unit,
) {
    val textSize = MaterialTheme.typography.titleSmall.fontSize
    val character = with(LocalDensity.current) { textSize.toDp() }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        val narrow = maxWidth / titles.size < character * titles.maxOf { it.length } + 12.dp
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = if (narrow) 3 else titles.size) {
            titles.forEachIndexed { index, title ->
                val active = index == selected
                val weight = if (narrow && titles.size == 3) title.length.toFloat() else 1f
                Box(Modifier.weight(weight).heightIn(min = 44.dp).selectable(
                    active, enabled = enabled, role = Role.Tab, onClick = { onSelect(index) },
                ).semantics { if (index == alert) stateDescription = "有上传失败的投递" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 4.dp),
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    if (index == alert)
                        Box(Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 4.dp).size(6.dp)
                            .background(MaterialTheme.colorScheme.error, RoundedCornerShape(3.dp)))
                    if (active) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp)
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)))
                }
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}
