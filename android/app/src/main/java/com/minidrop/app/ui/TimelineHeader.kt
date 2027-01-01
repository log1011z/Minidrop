package com.minidrop.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.minidrop.app.R

@Composable
internal fun ToolbarButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled, modifier = Modifier.size(46.dp)) {
        Box(Modifier.size(36.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.86f), CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
internal fun TimelineHeader(
    search: String?, onQuery: (String?) -> Unit, results: String,
    selected: Int, allSelected: Boolean, onSelectAll: () -> Unit, onCancel: () -> Unit,
    busy: Boolean, onRefresh: () -> Unit, onOpenSettings: () -> Unit, onTop: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val large = LocalDensity.current.fontScale > 1.3f
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).padding(start = 16.dp, end = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        when {
            selected > 0 -> {
                Text("已选 $selected 条", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = onSelectAll, contentPadding = PaddingValues(6.dp)) {
                    Text(if (allSelected) "取消全选" else "全选")
                }
                TextButton(onClick = onCancel, contentPadding = PaddingValues(6.dp)) { Text("完成") }
            }
            search != null -> {
                val focus = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                LaunchedEffect(Unit) { focus.requestFocus() }
                Row(Modifier.weight(1f).heightIn(min = 44.dp).background(colors.surface, RoundedCornerShape(15.dp))
                    .padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Search, null, Modifier.size(20.dp), colors.onSurfaceVariant)
                    BasicTextField(
                        value = search, onValueChange = onQuery, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                        modifier = Modifier.weight(1f).focusRequester(focus).padding(horizontal = 8.dp, vertical = 9.dp),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        decorationBox = { inner ->
                            Box {
                                if (search.isEmpty()) Text(if (large) "搜索" else "搜索正文、文件名或设备",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                inner()
                            }
                        },
                    )
                    if (search.isNotBlank() && !large) {
                        Text(results, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                    if (search.isNotEmpty()) IconButton(onClick = { onQuery(""); focus.requestFocus(); keyboard?.show() },
                        modifier = Modifier.size(44.dp)) {
                        Icon(Icons.Filled.Cancel, "清空搜索", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    }
                }
                TextButton(onClick = { onQuery(null) }, contentPadding = PaddingValues(6.dp)) { Text("取消") }
            }
            else -> {
                BoxWithConstraints(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).heightIn(min = 46.dp)
                    .clickable(onClickLabel = "回到最新", onClick = onTop), contentAlignment = Alignment.CenterStart) {
                    val compact = large || maxWidth < (42 + 82 * LocalDensity.current.fontScale).dp
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!compact) {
                            MiniDropLogo()
                            Spacer(Modifier.width(10.dp))
                        }
                        Text("投递箱", fontSize = if (compact) 22.sp else 26.sp, fontWeight = FontWeight.Bold,
                            lineHeight = if (compact) 28.sp else 34.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                ToolbarButton(Icons.Outlined.Devices, "局域网直传") {
                    context.startActivity(android.content.Intent(context, LanActivity::class.java))
                }
                ToolbarButton(Icons.Filled.Search, "搜索本地投递") { onQuery("") }
                ToolbarButton(Icons.Filled.Refresh, stringResource(R.string.refresh), !busy, onRefresh)
                ToolbarButton(Icons.Outlined.Settings, stringResource(R.string.settings), onClick = onOpenSettings)
            }
        }
    }
}
