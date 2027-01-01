package com.minidrop.app.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

@Composable
internal fun MiniDropTabs(
    titles: List<String>,
    selected: Int,
    enabled: Boolean = true,
    alert: Int? = null,
    inset: Dp = 14.dp,
    onSelect: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.titleSmall
    val character = with(LocalDensity.current) { style.fontSize.toDp() }
    val shape = RoundedCornerShape(11.dp)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = inset)
        .background(colors.surfaceContainer, RoundedCornerShape(14.dp)).padding(horizontal = 3.dp)) {
        val columns = if (titles.size == 6 && maxWidth / 6 < character * 2 + 12.dp) 3 else titles.size
        val cellWidth = maxWidth / columns
        val offset by animateDpAsState(cellWidth * (selected % columns), tween(180), label = "分类切换")
        Column(Modifier.selectableGroup()) {
            titles.indices.chunked(columns).forEach { row ->
                Box {
                    if (selected in row) {
                        Box(Modifier.matchParentSize().padding(vertical = 4.dp)) {
                            Box(Modifier.offset { IntOffset(offset.roundToPx(), 0) }.width(cellWidth).fillMaxHeight()
                                .shadow(2.dp, shape).background(colors.surfaceContainerHigh, shape))
                        }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        row.forEach { index ->
                            val active = index == selected
                            Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(shape)
                                .selectable(active, enabled = enabled, role = Role.Tab, onClick = { onSelect(index) })
                                .semantics { if (index == alert) stateDescription = "有上传失败的投递" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(titles[index], style = style, modifier = Modifier.padding(vertical = 7.dp),
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                    color = if (active) colors.primary else colors.onSurfaceVariant)
                                if (index == alert) Box(Modifier.align(Alignment.TopEnd)
                                    .padding(top = 8.dp, end = 3.dp).size(6.dp).background(colors.error, CircleShape))
                            }
                        }
                    }
                }
            }
        }
    }
}
