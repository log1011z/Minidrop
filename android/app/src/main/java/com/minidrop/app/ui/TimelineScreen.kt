package com.minidrop.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.LaptopWindows
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.minidrop.app.R
import com.minidrop.app.core.ErrorCodes
import com.minidrop.app.core.FileStates
import com.minidrop.app.data.db.FileEntity
import com.minidrop.app.data.db.TimelineRow
import com.minidrop.app.sync.sourceIssue
import kotlinx.coroutines.launch

// Room 会按条通知。同一批后续记录可能插在首条之下，按上次读到的排序位置计算。
internal fun countNewShares(rows: List<TimelineRow>, seen: TimelineRow?): Int {
    if (seen == null) return 0
    val index = rows.indexOfFirst {
        it.createdAt < seen.createdAt || (it.createdAt == seen.createdAt && it.id <= seen.id)
    }
    return if (index < 0) rows.size else index
}

/** 时间线 + 输入栏（§10.4）：只读 Room，刷新/加载更早为显式用户动作。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimelineScreen(
    onOpenSettings: () -> Unit,
    vm: TimelineViewModel = viewModel(),
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val picking by vm.pickingFiles.collectAsStateWithLifecycle()
    val imagePreview by vm.imagePreview.collectAsStateWithLifecycle()
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val batches by vm.batches.collectAsStateWithLifecycle()
    val hasFailures by vm.hasUploadFailures.collectAsStateWithLifecycle()
    val syncIssue by vm.syncIssue.collectAsStateWithLifecycle()
    imagePreview?.let { ImagePreviewDialog(it, vm::dismissImagePreview, vm::usePreview) }
    var versionId by rememberSaveable { mutableStateOf<String?>(null) }
    var startVersion by rememberSaveable { mutableStateOf(false) }
    versionId?.let { id ->
        FileVersionsSheet(vm, id, startVersion) { versionId = null }
    }
    var deleteTargets by remember { mutableStateOf<List<TimelineRow>?>(null) }
    val listState = rememberLazyListState()
    val feedbackBusy = state.busy || state.sending || downloads.isNotEmpty() || batches.isNotEmpty()
    LaunchedEffect(state.statusText, feedbackBusy) {
        if (!feedbackBusy && state.statusText.isNotBlank()) {
            kotlinx.coroutines.delay(4500)
            vm.dismissStatus()
        }
    }
    val scope = rememberCoroutineScope()
    val showTop by remember { derivedStateOf { listState.firstVisibleItemIndex > 1 } }
    var searching by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(TimelineFilter.ALL) }
    var contextId by remember { mutableStateOf<String?>(null) }
    val filtering = search.isNotBlank() || filter != TimelineFilter.ALL
    val atTop by remember { derivedStateOf { !listState.canScrollBackward } }
    val head = state.timeline.firstOrNull()
    var lastSeen by remember(state.filter, state.query) { mutableStateOf<TimelineRow?>(null) }
    val newItems = remember(state.timeline, lastSeen) { countNewShares(state.timeline, lastSeen) }
    LaunchedEffect(head?.id, atTop, state.filter, state.query) {
        // LazyColumn 会保留原来可见的第一条，只有在列表顶部才跟随新投递。
        val followedHead = state.configured && newItems > 0 &&
            listState.firstVisibleItemIndex == newItems && listState.firstVisibleItemScrollOffset == 0
        if (lastSeen == null || head == null || atTop || followedHead) {
            lastSeen = head
            if (newItems > 0) listState.scrollToItem(0)
        }
    }
    val focus = LocalFocusManager.current
    var selectedIds by rememberSaveable(filter, search) { mutableStateOf(listOf<String>()) }
    val selected = remember(selectedIds, state.timeline) {
        if (selectedIds.isEmpty()) emptyList() else {
            val ids = selectedIds.toSet()
            state.timeline.filter { it.id in ids }
        }
    }
    val selecting = selected.isNotEmpty()
    fun clearSelection() { selectedIds = emptyList() }
    fun select(row: TimelineRow) {
        if (!selecting) focus.clearFocus()
        selectedIds = if (row.id in selectedIds) selectedIds - row.id else selectedIds + row.id
    }
    val keyboard = LocalSoftwareKeyboardController.current

    fun closeSearch() { search = ""; searching = false }
    BackHandler(enabled = selecting || searching || filtering) {
        when {
            selecting -> clearSelection()
            searching -> closeSearch()
            else -> filter = TimelineFilter.ALL
        }
    }
    LaunchedEffect(search, filter) {
        if (filtering) contextId = null
        if (search.isNotBlank()) kotlinx.coroutines.delay(160)
        if (vm.filterBy(filter, search)) listState.scrollToItem(0)
    }
    fun showContext(row: TimelineRow) {
        keyboard?.hide()
        scope.launch {
            vm.showContext(row)
            closeSearch()
            filter = TimelineFilter.ALL
            contextId = row.id
        }
    }
    LaunchedEffect(contextId, state.filter, state.query) {
        val id = contextId ?: return@LaunchedEffect
        if (state.filter != TimelineFilter.ALL || state.query.isNotEmpty()) return@LaunchedEffect
        val index = state.timeline.indexOfFirst { it.id == id }
        if (index >= 0) {
            val header = if (state.configured) 0 else 1
            listState.scrollToItem(index + header, -listState.layoutInfo.viewportSize.height / 4)
            kotlinx.coroutines.delay(2500)
        }
        contextId = null
    }

    val pickFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> vm.onFilesPicked(uris) }
    var copyId by rememberSaveable { mutableStateOf<String?>(null) }
    val saveCopy = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        copyId?.let { vm.saveCopy(it, result.data?.data?.takeIf { result.resultCode == android.app.Activity.RESULT_OK }) }
        copyId = null
    }
    fun chooseDestination(id: String) {
        scope.launch {
            val intent = vm.prepareCopy(id) ?: return@launch
            copyId = id
            saveCopy.launch(intent)
        }
    }

    Scaffold(
        containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier
            .fillMaxSize()
            .miniDropBackground()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .wrapContentWidth()
            .widthIn(max = 820.dp)
            .imePadding(), // 输入法调起时输入栏浮在键盘上方
        topBar = {
            Column(Modifier.statusBarsPadding()) {
                TimelineHeader(
                    search = if (searching) search else null,
                    onQuery = { if (it == null) closeSearch() else { searching = true; search = it } },
                    results = state.timeline.size.toString() + if (state.moreLocal) "+ 条" else " 条",
                    selected = selected.size, allSelected = selected.size == state.timeline.size,
                    onSelectAll = {
                        selectedIds = if (selected.size == state.timeline.size) emptyList() else state.timeline.map { it.id }
                    },
                    onCancel = ::clearSelection,
                    busy = state.busy, onRefresh = { if (state.configured) vm.refresh() else onOpenSettings() },
                    onOpenSettings = onOpenSettings, onTop = { scope.launch { listState.animateScrollToItem(0) } },
                )
                MiniDropTabs(remember { TimelineFilter.entries.map { it.title } }, filter.ordinal,
                    alert = if (hasFailures) TimelineFilter.PENDING.ordinal else null,
                ) {
                    if (filter.ordinal == it) scope.launch { listState.animateScrollToItem(0) }
                    else filter = TimelineFilter.entries[it]
                }
                syncIssue?.let { issue ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp),
                        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        val stacked = LocalDensity.current.fontScale > 1.3f
                        val resolve: @Composable () -> Unit = {
                            TextButton(onClick = {
                                when {
                                    issue.needsSettings -> { vm.dismissSyncIssue(); onOpenSettings() }
                                    issue.loadingOlder -> vm.loadOlderPage(issue.retryIds)
                                    else -> vm.refresh()
                                }
                            }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                Text(issue.actionText)
                            }
                        }
                        Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.WarningAmber, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                            Column(Modifier.weight(1f)) {
                                Text(issue.hint, Modifier.padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
                                    style = MaterialTheme.typography.bodySmall)
                                if (stacked) resolve()
                            }
                            if (!stacked) resolve()
                            IconButton(onClick = vm::dismissSyncIssue) {
                                Icon(Icons.Filled.Close, "关闭同步提示", Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        },
        bottomBar = {
            if (selecting) {
                SelectionBar(
                    rows = selected,
                    sharing = selected.any { row -> row.id in batches || row.files.any { it.fileId in downloads } },
                    onCopy = { vm.copyText(selected.selectionText()); clearSelection() },
                    onFavorite = { vm.toggleFavorites(selected); clearSelection() },
                    onShare = { vm.shareSelection(selected); clearSelection() },
                    onDownload = { vm.downloadSelection(selected); clearSelection() },
                    onDelete = { deleteTargets = selected },
                )
            } else TimelineComposer(vm, state, picking, onPickFiles = { pickFiles.launch(arrayOf("*/*")) })
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.busy,
            onRefresh = { if (state.configured) vm.refresh() else onOpenSettings() },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp),
            ) {
                if (!state.configured && state.timeline.isNotEmpty()) {
                    item(key = "configuration", contentType = "notice") {
                        TextButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                            Text("连接 WebDAV 以同步其他设备")
                        }
                    }
                }
                if (state.timeline.isEmpty()) item(key = "empty", contentType = "notice") {
                    Column(Modifier.fillMaxWidth().padding(vertical = 50.dp, horizontal = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(if (filtering) Icons.Filled.Search else Icons.Filled.Inbox, contentDescription = null,
                            modifier = Modifier.size(42.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(when {
                            search.isNotBlank() -> "没有匹配的投递"
                            filter == TimelineFilter.FAVORITES -> "还没有收藏"
                            filter == TimelineFilter.PENDING -> "没有待发送的投递"
                            filtering -> "这个分类还没有投递"
                            !state.configured -> "连接你的设备"
                            else -> "开始第一次投递"
                        }, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                        when {
                            filtering -> TextButton(onClick = { closeSearch(); filter = TimelineFilter.ALL }) { Text("查看全部") }
                            !state.configured -> TextButton(onClick = onOpenSettings) { Text("打开 WebDAV 设置") }
                            else -> Text("分享一个文件，或写点什么", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                items(state.timeline, key = { it.id },
                    contentType = { if (it.files.isEmpty()) "text" else "files" },
                ) { row ->
                    SwipeActions(
                        enabled = !selecting, favorite = row.favorite,
                        onCopy = row.text?.takeIf { it.isNotBlank() }?.let { { vm.copyText(it) } },
                        onFavorite = { vm.toggleFavorite(row) },
                    ) {
                        MessageCard(
                            row = row,
                            query = state.query,
                            files = row.files.sortedBy { it.idx },
                            highlighted = contextId == row.id,
                            onContext = if (filtering) ({ showContext(row) }) else null,
                            downloads = downloads,
                            batchActive = row.id in batches,
                            onDownloadAll = { vm.downloadAll(row) },
                            onShareAll = { vm.downloadAll(row, share = true) },
                            onFavorite = { vm.toggleFavorite(row) },
                            onCopy = vm::copyText,
                            selecting = selecting, selected = row.id in selectedIds, onSelect = { select(row) },
                            onCancel = vm::cancelDownload,
                            onOpen = vm::openFile,
                            onVersions = { id, compose -> startVersion = compose; versionId = id },
                            onDownload = vm::downloadFile,
                            onSaveCopy = ::chooseDestination,
                            onReselect = { pickFiles.launch(arrayOf("*/*")) },
                            onShare = vm::shareFile,
                            onShareText = vm::shareText,
                            onOpenSettings = onOpenSettings,
                            onRetryUpload = { vm.retryUpload(row.id) },
                            onDeleteRequest = { deleteTargets = listOf(row) },
                        )
                    }
                }
                if (state.canLoadOlder) item(key = "history", contentType = "footer") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                        TextButton(onClick = vm::loadOlder, enabled = !state.busy) {
                            Text(if (state.moreLocal) "加载更多本地记录" else stringResource(R.string.load_older))
                        }
                    }
                }
            }
            if (newItems > 0) {
                FilledTonalButton(
                    onClick = { scope.launch { listState.animateScrollToItem(0) } },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                ) {
                    Icon(Icons.Filled.ArrowUpward, null, modifier = Modifier.size(17.dp))
                    Text("$newItems 条新投递", modifier = Modifier.padding(start = 6.dp))
                }
            } else if (showTop) {
                FilledTonalIconButton(
                    onClick = { scope.launch { listState.animateScrollToItem(0) } },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp),
                ) { Icon(Icons.Filled.ArrowUpward, contentDescription = "回到最新") }
            }
        }
    }

    deleteTargets?.let { targets ->
        val target = targets.singleOrNull()
        val pending = targets.count { it.jobState != null }
        val published = targets.size - pending
        val localOnly = published == 0
        val folded = targets.sumOf { it.foldedIds?.split(',')?.size ?: 0 }
        AlertDialog(
            onDismissRequest = { deleteTargets = null },
            title = { Text(when {
                localOnly -> "移除 $pending 条待发投递？"
                target != null -> "删除投递？"
                else -> "删除选中的 ${targets.size} 条投递？"
            }) },
            text = {
                Column {
                    if (target != null) Surface(shape = RoundedCornerShape(7.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            val summary = target.text?.trim()?.takeIf { it.isNotEmpty() }?.substringBefore('\n')
                                ?: target.files.minByOrNull { it.idx }?.name.orEmpty()
                            Text(summary, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                            val count = if (target.files.isEmpty()) "" else "  ·  ${target.files.size + folded} 个附件"
                            Text(target.deviceName + "  ·  " + formatMessageTime(target.createdAt, today = java.time.LocalDate.now()) + count,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                    if (published > 0) Text(if (target != null) stringResource(R.string.delete_confirm)
                        else "$published 条已发布的投递及其附件将从所有设备删除，无法恢复。",
                        modifier = Modifier.padding(top = if (target == null) 0.dp else 12.dp))
                    if (pending > 0) Text("$pending 条待发投递只会移除本机记录和发送任务，保留原始文件。")
                    if (folded > 0) Text("其中包含 $folded 个已折叠的旧版。")
                }
            },
            confirmButton = {
                TextButton(enabled = !state.busy, onClick = {
                    vm.delete(targets)
                    clearSelection()
                    deleteTargets = null
                }) {
                    Text(if (localOnly) "移除" else stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargets = null }) { Text("取消") }
            },
        )
    }
}

internal fun AnnotatedString.Builder.highlightMatches(text: String, query: String) {
    if (query.isEmpty()) return
    val style = SpanStyle(background = Color(0x58FFB500))
    var offset = 0
    repeat(256) {
        val start = text.indexOf(query, offset, ignoreCase = true)
        if (start == -1) return
        offset = start + query.length
        addStyle(style, start, offset)
    }
}

internal fun searchExcerpt(text: AnnotatedString, query: String): AnnotatedString {
    if (query.isEmpty()) return text
    val match = text.text.indexOf(query, ignoreCase = true)
    if (match < 0 || (match <= 32 && text.text.take(match).count { it == '\n' } < 3)) return text
    var start = maxOf(match - 22, text.text.lastIndexOf('\n', match) + 1)
    if (start > 0 && text[start].isLowSurrogate()) start--
    return buildAnnotatedString {
        append("… ")
        append(text.subSequence(start, text.length))
    }
}

@Composable
private fun markedText(text: String, query: String) = remember(text, query) {
    buildAnnotatedString { append(text); highlightMatches(text, query) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageCard(
    row: TimelineRow,
    query: String,
    files: List<FileEntity>,
    highlighted: Boolean,
    onContext: (() -> Unit)?,
    downloads: Map<String, Int>,
    batchActive: Boolean,
    onDownloadAll: () -> Unit,
    onShareAll: () -> Unit,
    onFavorite: () -> Unit,
    onCopy: (String) -> Unit,
    selecting: Boolean,
    selected: Boolean,
    onSelect: () -> Unit,
    onCancel: (String) -> Unit,
    onOpen: (String) -> Unit,
    onVersions: (String, Boolean) -> Unit,
    onDownload: (String) -> Unit,
    onSaveCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onShareText: (String) -> Unit,
    onReselect: () -> Unit,
    onOpenSettings: () -> Unit,
    onRetryUpload: () -> Unit,
    onDeleteRequest: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) colors.primaryContainer else colors.surface,
        contentColor = colors.onSurface,
        border = if (selected || highlighted) BorderStroke(1.5.dp, colors.primary)
            else BorderStroke(0.5.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        BoxWithConstraints {
            val narrow = maxWidth < 336.dp
            val inner = if (selecting) Modifier.clearAndSetSemantics { } else Modifier
            Column(inner.padding(start = 14.dp, end = 12.dp, top = 7.dp, bottom = 14.dp)) {
                val context = LocalContext.current
                val local = row.direction == "out"
                val sourceFailure = row.jobErrorCode == ErrorCodes.SOURCE_CHANGED || row.jobErrorCode == ErrorCodes.SOURCE_MISSING
                val largeType = LocalDensity.current.fontScale > 1.3f
                val time = formatMessageTime(row.createdAt, today = java.time.LocalDate.now())
                var menu by remember { mutableStateOf(false) }
                Box(Modifier.fillMaxWidth()) {
                    val stackTime = narrow || LocalDensity.current.fontScale > 1.1f
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).combinedClickable(
                        enabled = !selecting, onClickLabel = if (onContext != null) "查看上下文" else "更多操作",
                        onClick = onContext ?: { menu = true }, onLongClickLabel = "多选", onLongClick = onSelect),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(32.dp).background(
                            if (selected) colors.surface else if (local) colors.primaryContainer else colors.tertiaryContainer,
                            RoundedCornerShape(10.dp),
                        ), contentAlignment = Alignment.Center) {
                            Icon(if (local) Icons.Filled.PhoneAndroid else Icons.Filled.LaptopWindows, null,
                                modifier = Modifier.size(18.dp), tint = if (local) colors.primary else colors.onTertiaryContainer)
                        }
                        Column(Modifier.weight(1f).padding(start = 9.dp, top = 4.dp, bottom = 4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(markedText(row.deviceName, query), modifier = Modifier.weight(1f, fill = false),
                                    maxLines = if (query.isNotEmpty() && row.deviceName.contains(query, ignoreCase = true)) Int.MAX_VALUE else 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleSmall, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                if (!stackTime) Text(time, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1, color = colors.onSurfaceVariant)
                            }
                            if (stackTime) Text(time, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        if (selecting) {
                            Icon(if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                null, Modifier.padding(horizontal = 8.dp).size(24.dp),
                                tint = if (selected) colors.primary else colors.outline)
                        } else {
                            if (!row.text.isNullOrBlank() && !largeType) IconButton(onClick = { onCopy(row.text) }, modifier = Modifier.size(42.dp)) {
                                Icon(Icons.Filled.ContentCopy, stringResource(R.string.copy), Modifier.size(18.dp),
                                    tint = colors.onSurfaceVariant)
                            }
                            IconButton(onClick = onFavorite, modifier = Modifier.size(42.dp)) {
                                Icon(if (row.favorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                                    contentDescription = if (row.favorite) "取消收藏" else "收藏到本机",
                                    modifier = Modifier.size(22.dp),
                                    tint = if (row.favorite) warmAccent() else colors.onSurfaceVariant)
                            }
                            IconButton(onClick = { menu = true }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Filled.MoreHoriz, contentDescription = "更多操作", tint = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (menu) ActionSheet(row.deviceName, time, onDismiss = { menu = false }) {
                    SheetAction(Icons.Outlined.Checklist, "多选", "长按设备名") { menu = false; onSelect() }
                    if (onContext != null) SheetAction(Icons.Filled.MyLocation, "查看上下文") { menu = false; onContext() }
                    if (!row.text.isNullOrBlank()) {
                        SheetAction(Icons.Filled.ContentCopy, stringResource(R.string.copy), "右滑") { menu = false; onCopy(row.text) }
                        val urls = remember(row.text) { messageLinks(row.text).map { it.url }.distinct() }
                        if (urls.isNotEmpty() && urls.singleOrNull() != row.text) {
                            SheetAction(Icons.Filled.Link, if (urls.size == 1) "复制链接" else "复制全部链接") {
                                menu = false
                                onCopy(urls.joinToString("\n"))
                            }
                        }
                        SheetAction(Icons.Outlined.IosShare, "分享文字") { menu = false; onShareText(row.text) }
                    }
                    SheetAction(if (row.favorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                        if (row.favorite) "取消收藏" else "收藏到本机", "左滑") { menu = false; onFavorite() }
                    if (files.size > 1 && !batchActive && !sourceFailure) {
                        SheetAction(Icons.Outlined.IosShare, "分享全部附件") { menu = false; onShareAll() }
                    }
                    if (batchActive || (!local && files.size > 1)) {
                        SheetAction(if (batchActive) Icons.Filled.Close else Icons.Filled.Download,
                            if (batchActive) "取消批量下载" else "下载全部附件") { menu = false; onDownloadAll() }
                    }
                    SheetAction(Icons.Filled.DeleteOutline, if (row.jobState == null) "删除投递" else "移除待发送投递",
                        destructive = true) { menu = false; onDeleteRequest() }
                }
                val separateStatus = largeType && (row.jobState == "failed" || row.jobState == "retry_wait")
                if (separateStatus) StatusText(row, Modifier)
                if (row.jobState != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!separateStatus) StatusText(row, if (row.jobState == "retry_wait") Modifier.weight(1f) else Modifier)
                    if (row.jobState == "uploading" && (row.jobBytesTotal ?: 0) > 0) {
                        LinearProgressIndicator(
                            progress = { ((row.jobBytesDone ?: 0).toFloat() / row.jobBytesTotal!!).coerceIn(0f, 1f) },
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                        )
                    }
                    if ((row.jobState == "failed" && !sourceFailure) || row.jobState == "retry_wait") {
                        if (row.jobState == "failed" && row.jobErrorCode == "AUTH")
                            TextButton(onClick = onOpenSettings, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("检查设置") }
                        TextButton(onClick = onRetryUpload, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text(if (row.jobState == "retry_wait") "立即重试" else stringResource(R.string.retry))
                        }
                    }
                }
                if (row.jobState == "failed") {
                    val detail = if (sourceFailure) row.jobErrorMessage else null
                    Text(detail ?: transferError(row.jobErrorCode), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (!row.text.isNullOrBlank()) {
                    var expanded by rememberSaveable(row.id) { mutableStateOf(false) }
                    var overflowing by rememberSaveable(row.id, row.text) { mutableStateOf(false) }
                    val uriHandler = LocalUriHandler.current
                    val linkColor = MaterialTheme.colorScheme.primary
                    val linkedText = remember(row.text, query, linkColor, uriHandler) {
                        buildAnnotatedString {
                            var offset = 0
                            messageLinks(row.text).forEach { link ->
                                append(row.text.substring(offset, link.start))
                                withLink(LinkAnnotation.Url(link.url,
                                    styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                                    linkInteractionListener = {
                                        runCatching { uriHandler.openUri(link.url) }.onFailure {
                                            android.widget.Toast.makeText(context, "无法打开链接", android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                )) { append(row.text.substring(link.start, link.end)) }
                                offset = link.end
                            }
                            append(row.text.substring(offset))
                            highlightMatches(row.text, query)
                        }
                    }
                    val visibleText = remember(linkedText, query, expanded, overflowing) {
                        if (overflowing && !expanded) searchExcerpt(linkedText, query) else linkedText
                    }
                    SelectionContainer {
                        Text(
                            visibleText,
                            maxLines = if (expanded) Int.MAX_VALUE else 5,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { if (!expanded && visibleText === linkedText) overflowing = it.hasVisualOverflow },
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 23.sp),
                            modifier = Modifier.padding(top = 4.dp, end = 2.dp),
                        )
                    }
                    if (overflowing || expanded) {
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "收起" else "展开全文")
                        }
                    }
                }
                if (files.isNotEmpty()) Column(Modifier.padding(top = if (row.text.isNullOrBlank()) 5.dp else 11.dp)
                    .clip(MaterialTheme.shapes.small).background(colors.surfaceVariant)) {
                    files.forEachIndexed { index, file ->
                        if (index > 0) HorizontalDivider(Modifier.padding(start = 56.dp), thickness = 0.5.dp, color = colors.outlineVariant)
                        FileCard(file, query, downloads[file.fileId], onOpen, onVersions, onDownload, onSaveCopy, onShare, onCancel, onCopy, selecting,
                            onReselect = if (row.jobState != null) onReselect else null,
                            stackAction = largeType || (file.versionNumber > 1 && narrow))
                    }
                }
            }
            if (selecting) {
                val label = row.text?.take(100) ?: files.firstOrNull()?.name.orEmpty()
                Box(Modifier.matchParentSize().toggleable(value = selected, role = Role.Checkbox, onValueChange = { onSelect() })
                    .semantics { contentDescription = "${row.deviceName}，$label" })
            }
        }
    }
}

@Composable
private fun warmAccent() = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color(0xFFFFCA62) else Color(0xFFBE7400)

@Composable
internal fun FileIcon(name: String, mime: String?) {
    val colors = MaterialTheme.colorScheme
    val extension = name.substringAfterLast('.', "").lowercase()
    val (icon, color) = when {
        isPreviewImage(name, mime) -> Icons.Filled.Image to colors.primary
        extension == "pdf" -> Icons.Filled.PictureAsPdf to colors.error
        extension in listOf("xls", "xlsx", "csv") -> Icons.Filled.TableChart to colors.onTertiaryContainer
        extension in listOf("zip", "rar", "7z", "gz") -> Icons.Filled.FolderZip to warmAccent()
        extension in listOf("mp4", "avi", "mov", "mkv") -> Icons.Filled.Movie to colors.primary
        extension in listOf("wav", "mp3", "flac") -> Icons.Filled.MusicNote to colors.primary
        else -> Icons.AutoMirrored.Filled.InsertDriveFile to colors.primary
    }
    Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(24.dp))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileCard(
    file: FileEntity,
    query: String,
    percent: Int?,
    onOpen: (String) -> Unit,
    onVersions: (String, Boolean) -> Unit,
    onDownload: (String) -> Unit,
    onSaveCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onCancel: (String) -> Unit,
    onCopy: (String) -> Unit,
    selecting: Boolean,
    onReselect: (() -> Unit)?,
    stackAction: Boolean,
) {
    var showMenu by remember(file.fileId) { mutableStateOf(false) }
    val image = isPreviewImage(file.name, file.mime)
    val active = percent != null || file.state == FileStates.DOWNLOADING
    val issue = if (onReselect != null) file.sourceIssue() else null
    val ready = if (onReselect != null) issue == null else file.state == FileStates.CACHED || file.usableSource() != null
    val context = LocalContext.current
    val partial = remember(file.fileId, ready, active, file.state) {
        if (ready || active || issue != null) 0L
        else com.minidrop.app.sync.DownloadService.partialFile(context, file.fileId).length()
    }
    val label = when (issue) {
        ErrorCodes.SOURCE_MISSING -> "副本已丢失"
        ErrorCodes.SOURCE_CHANGED -> "副本已修改"
        else -> if (partial > 0) "已下载 ${formatFileSize(partial)}" else fileStateText(file)
    }
    val action = when {
        active -> percent?.let { "$it%" } ?: "准备中"
        issue != null -> "重新选择"
        ready -> if (image) "预览" else stringResource(R.string.open)
        partial > 0 -> "继续下载"
        file.state == FileStates.FAILED -> stringResource(R.string.retry)
        image -> "下载图片"
        else -> "下载并打开"
    }
    Column(Modifier.fillMaxWidth()) {
        if (image && ready && issue == null) ImageThumbnail(file) { onOpen(file.fileId) }
        Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).combinedClickable(enabled = !active, role = Role.Button, onClickLabel = action,
                    onLongClickLabel = "更多文件操作", onLongClick = { showMenu = true },
                    onClick = { if (issue != null) onReselect?.invoke() else onOpen(file.fileId) },
                ).padding(start = 10.dp, end = 2.dp, top = 11.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(36.dp).background(MaterialTheme.colorScheme.surface, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center) { FileIcon(file.name, file.mime) }
                Column(Modifier.weight(1f).padding(start = 10.dp, end = 6.dp)) {
                    Text(markedText(file.name, query), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (query.isNotEmpty() && file.name.contains(query, ignoreCase = true)) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (file.versionNumber > 1) {
                            Row(Modifier.padding(end = 5.dp).clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer)
                                .clickable(!selecting, role = Role.Button, onClickLabel = "展开版本历史") { onVersions(file.fileId, false) }
                                .padding(start = 6.dp, end = 3.dp, top = 2.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text("v${file.versionNumber}", style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                                Icon(Icons.Filled.KeyboardArrowDown, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Text(
                            listOf(formatFileSize(file.size), label).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (issue != null || file.state == FileStates.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (stackAction && !selecting) Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                if (!stackAction && !selecting) Text(action, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.background(MaterialTheme.colorScheme.primaryContainer,
                        RoundedCornerShape(16.dp)).padding(horizontal = 10.dp, vertical = 6.dp))
            }
            if (active && !selecting) {
                IconButton(onClick = { onCancel(file.fileId) }, enabled = percent != null) {
                    Icon(Icons.Filled.Pause, contentDescription = "暂停下载 " + file.name)
                }
            } else if (issue == null && !selecting) {
                IconButton(onClick = { onShare(file.fileId) }, modifier = Modifier.size(42.dp)) {
                    Icon(Icons.Outlined.IosShare, contentDescription = "分享文件 " + file.name,
                        modifier = Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (percent != null) LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
        if (showMenu) ActionSheet(file.name, formatFileSize(file.size), onDismiss = { showMenu = false }) {
            SheetAction(Icons.Filled.History, "版本历史", "v${file.versionNumber}") {
                showMenu = false; onVersions(file.fileId, false)
            }
            if (onReselect == null) SheetAction(Icons.Filled.Upload, "回传新版") {
                showMenu = false; onVersions(file.fileId, true)
            }
            if (!ready && issue == null) SheetAction(Icons.Filled.Download, "仅下载") {
                showMenu = false; onDownload(file.fileId)
            }
            if (issue == null) {
                SheetAction(Icons.Filled.SaveAlt, "另存副本…") { showMenu = false; onSaveCopy(file.fileId) }
                SheetAction(Icons.Outlined.IosShare, "分享文件") { showMenu = false; onShare(file.fileId) }
            }
            SheetAction(Icons.Filled.ContentCopy, "复制文件名") { showMenu = false; onCopy(file.name) }
        }
    }
}

internal fun formatFileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.getDefault(), "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024L -> String.format(java.util.Locale.getDefault(), "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
private fun StatusText(row: TimelineRow, modifier: Modifier) {
    if (row.jobState == null) return
    val text = when (row.jobState) {
        "queued" -> "排队中"
        "uploading" -> if ((row.jobBytesTotal ?: 0) > 0) {
            "正在上传 ${(row.jobBytesDone ?: 0) * 100 / row.jobBytesTotal!!}%"
        } else {
            "正在上传…"
        }
        "retry_wait" -> retryHint(row.jobNextAttemptAt)
        "failed" -> "上传失败"
        else -> ""
    }
    Text(text, modifier = modifier, style = MaterialTheme.typography.labelMedium,
        color = when (row.jobState) {
            "failed" -> MaterialTheme.colorScheme.error
            "retry_wait" -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.primary
        })
}

private fun fileStateText(f: FileEntity): String = when (f.state) {
    FileStates.REMOTE -> "云端"
    FileStates.DOWNLOADING -> "正在下载…"
    FileStates.CACHED -> "已下载"
    FileStates.FAILED -> "下载失败"
    else -> ""
}
