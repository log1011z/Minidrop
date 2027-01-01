package com.minidrop.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.minidrop.app.data.db.FileVersionRow
import com.minidrop.app.sync.SendResult
import com.minidrop.app.sync.Staging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileVersionsSheet(vm: TimelineViewModel, fileId: String, compose: Boolean, close: () -> Unit) {
    val rows by remember(fileId) { vm.versions(fileId) }.collectAsStateWithLifecycle(initialValue = null)
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.background, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { Box(Modifier.padding(top = 9.dp).size(36.dp, 4.dp).background(colors.outline, RoundedCornerShape(2.dp))) },
    ) {
        val history = rows
        val current = history?.firstOrNull { it.file.fileId == fileId }
        when {
            history == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(24.dp))
            current == null -> Text("文件已删除或过期", Modifier.padding(24.dp))
            else -> FileVersionsContent(vm, current, history, compose, close)
        }
    }
}

@Composable
internal fun FileVersionsContent(
    vm: TimelineViewModel, current: FileVersionRow, history: List<FileVersionRow>, compose: Boolean, close: () -> Unit,
) {
    val file = current.file
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val large = LocalDensity.current.fontScale > 1.25f
    val next = history.first().file.versionNumber.toLong() + 1
    val latest = history.firstOrNull { it.jobState == null }
    val numbers = history.filter { it.jobState == null }.groupingBy { it.file.versionNumber }.eachCount()
    var initialReturn by rememberSaveable { mutableStateOf(compose) }
    var edited by remember { mutableStateOf<Uri?>(null) }
    var picked by rememberSaveable { mutableStateOf<Uri?>(null) }
    var restoreId by rememberSaveable { mutableStateOf<String?>(null) }
    val restoring = history.firstOrNull { it.file.fileId == restoreId }
    var note by rememberSaveable { mutableStateOf("") }
    var task by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val editing = picked != null || restoring != null
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            picked = uri
            error = null
        }
    }
    fun choose() = picker.launch(arrayOf("*/*"))
    fun startReturn() {
        if (edited != null) picked = edited else choose()
    }

    LaunchedEffect(file.fileId, file.cachePath) {
        edited = vm.editedDownload(file)
        if (initialReturn && current.jobState == null) {
            initialReturn = false
            startReturn()
        }
    }
    LaunchedEffect(editing) { if (editing) scroll.scrollToItem(0) }
    val pickedDescription by produceState("", picked) {
        val uri = picked ?: return@produceState
        value = withContext(Dispatchers.IO) {
            val name = Staging.queryDisplayName(context, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "已选文件"
            val size = Staging.querySize(context, uri)?.let { formatFileSize(it) }
            listOfNotNull(name, size).joinToString(" · ")
        }
    }

    fun reset() {
        picked = null
        restoreId = null
        note = ""
        error = null
    }
    fun submit() {
        if (task != null || !editing) return
        progress = 0
        error = null
        task = scope.launch {
            try {
                val result = vm.sendVersion(restoring?.file ?: file, picked, note, picked == edited) { progress = it }
                when (result) {
                    is SendResult.Ok -> {
                        if (picked != null && picked == edited) edited = null
                        reset()
                    }
                    is SendResult.Fail -> error = result.text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "无法创建新版，请重试"
            } finally {
                task = null
            }
        }
    }

    LazyColumn(
        Modifier.fillMaxWidth().imePadding(), state = scroll, contentPadding = PaddingValues(horizontal = 14.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth().padding(start = 5.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("文件版本", Modifier.weight(1f), style = type.titleMedium, fontWeight = FontWeight.Bold)
                ToolbarButton(Icons.Filled.Close, "关闭版本历史", onClick = close)
            }
            Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(42.dp).background(colors.primaryContainer, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center) { FileIcon(file.name, file.mime) }
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(file.name, fontWeight = FontWeight.Bold, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("所选 v${file.versionNumber}  ·  ${formatFileSize(file.size)}", color = colors.onSurfaceVariant, style = type.bodySmall)
                        }
                    }
                    Column(Modifier.fillMaxWidth().padding(top = 13.dp).clip(MaterialTheme.shapes.medium)
                        .background(colors.primaryContainer.copy(alpha = .68f)).padding(12.dp)) {
                        when {
                            task != null -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (restoring != null) "正在读取 v${restoring.file.versionNumber}…" else "正在准备文件…",
                                        Modifier.weight(1f), style = type.titleSmall)
                                    TextButton(onClick = { task?.cancel() }) { Text("取消") }
                                }
                                if (progress > 0) LinearProgressIndicator({ progress / 100f }, Modifier.fillMaxWidth())
                                else LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            editing -> {
                                Text(if (restoring != null) "将 v${restoring.file.versionNumber} 恢复为 v$next？" else "回传为 v$next",
                                    style = type.titleSmall, fontWeight = FontWeight.Bold)
                                if (restoring == null) {
                                    Text(pickedDescription, Modifier.padding(top = 3.dp), style = type.bodySmall,
                                        color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    OutlinedTextField(note, { if (it.length <= 40) note = it }, Modifier.fillMaxWidth().padding(top = 6.dp),
                                        singleLine = true, label = { Text("版本备注（选填）") }, shape = MaterialTheme.shapes.small,
                                        textStyle = type.bodyMedium, colors = OutlinedTextFieldDefaults.colors(
                                            focusedContainerColor = colors.surface, unfocusedContainerColor = colors.surface))
                                } else {
                                    Text("将重新下载此版本，保留现有版本和本机文件。", Modifier.padding(top = 5.dp),
                                        style = type.bodySmall, color = colors.onSurfaceVariant)
                                }
                                if (large && restoring == null) TextButton(onClick = ::choose) { Text("另选文件") }
                                Row(Modifier.fillMaxWidth().padding(top = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (!large && restoring == null) TextButton(onClick = ::choose, contentPadding = PaddingValues(4.dp)) { Text("另选文件") }
                                    Spacer(Modifier.weight(1f))
                                    TextButton(onClick = ::reset, contentPadding = PaddingValues(5.dp)) { Text("取消") }
                                    Button(onClick = ::submit, shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 13.dp)) {
                                        Text(if (restoring != null) "创建 v$next" else "回传 v$next")
                                    }
                                }
                            }
                            current.jobState != null -> Text("投递完成后即可回传", style = type.bodyMedium)
                            else -> {
                                val details = @Composable { modifier: Modifier ->
                                    Column(modifier) {
                                        Text(if (edited == null) "添加新版" else "本机已修改", style = type.titleSmall, color = colors.primary,
                                            fontWeight = FontWeight.SemiBold)
                                        Text(if (edited == null) "选择文件作为 v$next" else "基于 v${file.versionNumber}，保留旧版",
                                            style = type.bodySmall, color = colors.onSurfaceVariant)
                                    }
                                }
                                val action = @Composable { modifier: Modifier ->
                                    Button(onClick = ::startReturn, modifier = modifier, shape = MaterialTheme.shapes.small,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                        Icon(Icons.Filled.Upload, null, Modifier.size(18.dp))
                                        Text(if (edited == null) "回传新版" else "回传修改", Modifier.padding(start = 5.dp))
                                    }
                                }
                                if (large) {
                                    details(Modifier)
                                    action(Modifier.fillMaxWidth().padding(top = 6.dp))
                                } else Row(verticalAlignment = Alignment.CenterVertically) {
                                    details(Modifier.weight(1f).padding(end = 8.dp))
                                    action(Modifier)
                                }
                            }
                        }
                        error?.let { Text(it, Modifier.padding(top = 6.dp), style = type.bodySmall, color = colors.error) }
                    }
                }
            }
        }
        item {
            Surface(Modifier.fillMaxWidth().padding(top = 12.dp), shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
                Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("版本历史", Modifier.weight(1f), style = type.titleSmall, fontWeight = FontWeight.Bold)
                    Text("${history.size} 个版本", style = type.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        itemsIndexed(history, key = { _, row -> row.file.fileId }) { index, row ->
            val last = index == history.lastIndex
            Surface(shape = if (last) RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp) else RectangleShape) {
                Column(Modifier.padding(horizontal = 14.dp).padding(bottom = if (last) 6.dp else 0.dp)) {
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 48.dp), color = colors.outlineVariant, thickness = .5.dp)
                    VersionItem(row, row == latest, (numbers[row.file.versionNumber] ?: 0) > 1, !editing,
                        open = { close(); vm.openVersion(row.file.fileId) }, restore = { restoreId = row.file.fileId })
                }
            }
        }
        item {
            val missing = history.distinctBy { it.file.versionNumber }.size < history.first().file.versionNumber
            Box(Modifier.fillMaxWidth().padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                Text(if (missing) "仅显示已同步的版本，可在投递箱加载更早记录。每版保留 90 天" else "每个版本从投递日起保留 90 天",
                    style = type.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun VersionItem(
    row: FileVersionRow, latest: Boolean, parallel: Boolean, enabled: Boolean, open: () -> Unit, restore: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val file = row.file
    val badge = when (row.jobState) {
        "failed" -> "发送失败"
        "uploading" -> "上传中"
        "retry_wait" -> "待重试"
        "queued" -> "待发送"
        else -> if (parallel) "同版号" else if (latest) "● 最新" else ""
    }
    val title = row.note?.trim()?.takeIf { it.isNotEmpty() } ?: file.name
    val time = formatMessageTime(row.createdAt, today = LocalDate.now())
    val large = LocalDensity.current.fontScale > 1.3f
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(MaterialTheme.shapes.small)
            .clickable(enabled && row.jobState == null, role = Role.Button, onClickLabel = "打开此版本", onClick = open)
            .padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.defaultMinSize(minWidth = 38.dp, minHeight = 36.dp)
                .background(if (latest) colors.primaryContainer else colors.surfaceVariant, RoundedCornerShape(10.dp))
                .padding(horizontal = 5.dp), contentAlignment = Alignment.Center) {
                Text("v${file.versionNumber}", style = type.titleSmall, fontWeight = FontWeight.Bold,
                    color = if (latest) colors.primary else colors.onSurfaceVariant)
            }
            Column(Modifier.weight(1f).padding(start = 10.dp, end = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f, fill = false), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = type.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (badge.isNotEmpty()) Text(badge, Modifier.padding(start = 7.dp), style = type.labelSmall,
                        color = when {
                            row.jobState == "failed" -> colors.error
                            latest -> colors.onTertiaryContainer
                            else -> colors.onSurfaceVariant
                        })
                }
                Text("${row.deviceName}  ·  $time  ·  ${formatFileSize(file.size)}", Modifier.padding(top = 4.dp),
                    style = type.bodySmall, color = colors.onSurfaceVariant, maxLines = if (large) 4 else 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (row.jobState == null && (!latest || parallel)) {
            TextButton(onClick = restore, enabled = enabled, shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp),
                colors = ButtonDefaults.textButtonColors(containerColor = colors.surfaceVariant)) {
                Text("恢复", style = type.labelLarge)
            }
        }
    }
}
