package com.minidrop.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.minidrop.app.core.Limits
import com.minidrop.app.data.db.TimelineRow
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActionSheet(title: String, description: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.background, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { Box(Modifier.padding(top = 9.dp).size(36.dp, 4.dp).background(colors.outline, RoundedCornerShape(2.dp))) },
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 18.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 6.dp, end = 8.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                ToolbarButton(Icons.Filled.Close, "关闭菜单", onClick = onDismiss)
            }
            Column(Modifier.clip(MaterialTheme.shapes.medium).background(colors.surface)) { content() }
        }
    }
}

@Composable
internal fun SheetAction(icon: ImageVector, label: String, hint: String? = null, destructive: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val color = if (destructive) colors.error else colors.onSurface
    if (destructive) HorizontalDivider(color = colors.outlineVariant)
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = if (destructive) color else colors.primary)
        Text(label, Modifier.weight(1f).padding(start = 14.dp), color = color, style = MaterialTheme.typography.bodyLarge)
        if (hint != null && LocalDensity.current.fontScale <= 1.3f)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun SelectionBar(
    rows: List<TimelineRow>, sharing: Boolean,
    onCopy: () -> Unit, onFavorite: () -> Unit, onShare: () -> Unit,
    onDownload: () -> Unit, onDelete: () -> Unit,
) {
    val hasText = rows.any { !it.text.isNullOrBlank() }
    val tooLong = remember(rows) { textTooLong(rows.selectionText()) }
    val files = rows.sumOf { it.files.size }
    val remove = rows.all { it.favorite }
    val warning = when {
        tooLong -> "合并文字超过 100 KiB，请减少选择"
        files > Limits.MAX_FILES -> "一次最多分享 ${Limits.MAX_FILES} 个附件"
        else -> null
    }
    Surface(Modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp),
        shape = MaterialTheme.shapes.large, shadowElevation = 3.dp) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (files > 0) Text("$files 个附件 · ${formatFileSize(rows.sumOf { row -> row.files.sumOf { it.size } })}",
                Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (warning != null) Text(warning, Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Row(Modifier.fillMaxWidth().padding(4.dp)) {
                SelectionAction(Icons.Filled.ContentCopy, "复制", hasText && !tooLong, onCopy)
                SelectionAction(Icons.Filled.Download, "下载", !sharing && rows.any { it.jobState == null && it.files.isNotEmpty() }, onDownload)
                SelectionAction(if (remove) Icons.Filled.Star else Icons.Filled.StarBorder,
                    if (remove) "取消收藏" else "收藏", true, onFavorite)
                SelectionAction(Icons.Outlined.IosShare, if (sharing) "准备中" else "分享",
                    !sharing && warning == null && (hasText || files > 0), onShare)
                SelectionAction(Icons.Filled.DeleteOutline, "删除", true, onDelete, destructive = true)
            }
        }
    }
}

@Composable
private fun RowScope.SelectionAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit, destructive: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val color = if (!enabled) colors.onSurfaceVariant.copy(alpha = .5f) else if (destructive) colors.error else colors.primary
    val iconsOnly = LocalDensity.current.fontScale > 1.3f
    Column(Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
        .clickable(enabled, role = Role.Button, onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, if (iconsOnly) label else null, Modifier.size(21.dp), color)
        if (!iconsOnly) Text(label, Modifier.padding(top = 3.dp), color, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

@Composable
internal fun SwipeActions(
    enabled: Boolean, favorite: Boolean, onCopy: (() -> Unit)?, onFavorite: () -> Unit, content: @Composable () -> Unit,
) {
    val threshold = with(LocalDensity.current) { 72.dp.toPx() }
    val haptic = LocalHapticFeedback.current
    val copy by rememberUpdatedState(onCopy)
    val toggle by rememberUpdatedState(onFavorite)
    var drag by remember(enabled) { mutableFloatStateOf(0f) }
    val offset by animateFloatAsState(drag, if (drag == 0f) spring(dampingRatio = 1f) else snap(), label = "投递滑动")
    val shape = RoundedCornerShape(18.dp)
    val swipe = if (!enabled) Modifier else Modifier.pointerInput(threshold) {
        detectHorizontalDragGestures(
            onDragCancel = { drag = 0f },
            onDragEnd = {
                if (drag >= threshold) copy?.invoke() else if (drag <= -threshold) toggle()
                drag = 0f
            },
        ) { change, dx ->
            change.consume()
            val limit = threshold * 1.35f
            val next = (drag + dx).coerceIn(-limit, if (copy == null) 0f else limit)
            if (abs(next) >= threshold && abs(drag) < threshold) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            drag = next
        }
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp).clip(shape).then(swipe)) {
        if (abs(offset) >= 1f) {
            val right = offset > 0
            val color = if (right) Color(0xFF076ADB) else Color(0xFFB46700)
            val label = if (right) "复制" else if (favorite) "取消收藏" else "收藏"
            Box(Modifier.matchParentSize().background(color.copy(alpha = if (abs(offset) >= threshold) 1f else .65f)),
                contentAlignment = if (right) Alignment.CenterStart else Alignment.CenterEnd) {
                val width = with(LocalDensity.current) { abs(offset).coerceAtLeast(threshold).toDp() }
                Column(Modifier.width(width), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(if (right) Icons.Filled.ContentCopy else if (favorite) Icons.Filled.StarBorder else Icons.Filled.Star,
                        null, Modifier.size(20.dp), tint = Color.White)
                    if (LocalDensity.current.fontScale <= 1.3f) Text(label, color = Color.White,
                        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
        }
        Box(Modifier.offset { IntOffset(offset.roundToInt(), 0) }) { content() }
    }
}
