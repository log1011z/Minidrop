package com.minidrop.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LaptopWindows
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.launch
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.CloseFullscreen
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.minidrop.app.core.FileStates
import com.minidrop.app.core.ErrorCodes
import com.minidrop.app.sync.sourceIssue
import com.minidrop.app.data.db.FileEntity
import com.minidrop.app.data.db.TimelineRow
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Surface
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.minidrop.app.R

// Room 会按条通知。同一批后续记录可能插在首条之下，按上次读到的排序位置计算。
internal fun countNewShares(rows: List<TimelineRow>, seen: TimelineRow?): Int {
    if (seen == null) return 0
    val index = rows.indexOfFirst {
        it.createdAt < seen.createdAt || (it.createdAt == seen.createdAt && it.id <= seen.id)
    }
    return if (index < 0) rows.size else index
}

/** 时间线 + 输入栏（§10.4）：只读 Room，刷新/加载更早为显式用户动作。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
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
    var deleteTarget by remember { mutableStateOf<TimelineRow?>(null) }
    val listState = rememberLazyListState()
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
    val searchFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    fun closeSearch() { search = ""; searching = false }
    BackHandler(enabled = searching || filtering) {
        if (searching) closeSearch() else filter = TimelineFilter.ALL
    }
    LaunchedEffect(searching) { if (searching) searchFocus.requestFocus() }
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
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .wrapContentWidth()
            .widthIn(max = 820.dp)
            .imePadding(), // 输入法调起时输入栏浮在键盘上方
        topBar = {
            Column {
                TopAppBar(
                    navigationIcon = {
                        if (searching) IconButton(onClick = ::closeSearch) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "退出搜索")
                        }
                    },
                    title = {
                        if (searching) {
                            BasicTextField(
                                value = search, onValueChange = { search = it }, singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                                modifier = Modifier.fillMaxWidth().focusRequester(searchFocus),
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                decorationBox = { inner ->
                                    Box {
                                        if (search.isEmpty()) Text("搜索正文、文件名或设备", style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                        inner()
                                    }
                                },
                            )
                        } else {
                            Text("MiniDrop", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable(onClickLabel = "回到最新") { scope.launch { listState.animateScrollToItem(0) } })
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    actions = {
                        if (searching) {
                            if (search.isNotBlank()) Text(
                                state.timeline.size.toString() + (if (state.moreLocal) "+ 条" else " 条"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (search.isNotEmpty()) IconButton(onClick = { search = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = "清空搜索")
                            }
                        } else {
                            IconButton(onClick = { searching = true }) {
                                Icon(Icons.Filled.Search, contentDescription = "搜索本地投递")
                            }
                            IconButton(onClick = { if (state.configured) vm.refresh() else onOpenSettings() }, enabled = !state.busy) {
                                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.refresh))
                            }
                            IconButton(onClick = onOpenSettings) {
                                Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.settings))
                            }
                        }
                    },
                )
                MiniDropTabs(remember { TimelineFilter.entries.map { it.title } }, filter.ordinal,
                    alert = if (hasFailures) TimelineFilter.PENDING.ordinal else null,
                ) { filter = TimelineFilter.entries[it] }
                syncIssue?.let { issue ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surface,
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
            BoxWithConstraints(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
                val compact = maxHeight < 500.dp
                val expandedHeight = if (compact) (maxHeight * 0.33f).coerceIn(60.dp, 140.dp) else 220.dp
                Column {
                    val input = vm.input.text
                    val tooLong = remember(input) { textTooLong(input.toString()) }
                    if (state.attachments.isNotEmpty()) {
                        var showFiles by remember(compact) { mutableStateOf(!compact) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            val size = remember(state.attachments) { state.attachments.sumOf { it.file.length() } }
                            Row(Modifier.weight(1f).height(44.dp).clickable(
                                onClickLabel = if (showFiles) "收起附件" else "展开附件",
                                onClick = { showFiles = !showFiles },
                            ), verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (showFiles) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                    contentDescription = null, modifier = Modifier.size(20.dp))
                                Text("${state.attachments.size} 个附件 · ${formatFileSize(size)}",
                                    style = MaterialTheme.typography.labelMedium)
                            }
                            TextButton(onClick = vm::clearAttachments, enabled = !state.sending) { Text("清空附件") }
                        }
                        if (showFiles) Column(Modifier.fillMaxWidth().heightIn(max = if (compact) 48.dp else 96.dp)
                            .verticalScroll(rememberScrollState())) {
                            state.attachments.forEach { file ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    val image = isPreviewImage(file.displayName, null)
                                    Row(Modifier.weight(1f).height(42.dp).background(MaterialTheme.colorScheme.surface,
                                        RoundedCornerShape(7.dp)).clickable(enabled = !state.sending, onClickLabel = "预览附件") {
                                        vm.previewAttachment(file)
                                    }.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        if (image) DraftImage(file.file.absolutePath, file.displayName)
                                        else FileIcon(file.displayName, null)
                                        Text(file.displayName, modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                        Text(formatFileSize(file.file.length()), style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    IconButton(onClick = { vm.removeAttachment(file) }, enabled = !state.sending) {
                                        Icon(Icons.Filled.Close, contentDescription = "移除附件 ${file.displayName}")
                                    }
                                }
                            }
                        }
                    }
                    if (tooLong) Row(Modifier.fillMaxWidth().padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("文字超过 100 KiB 上限", color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = vm::attachText, enabled = !state.sending) { Text("转为文本附件") }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        var expanded by rememberSaveable { mutableStateOf(false) }

                        // 输入框容器：内嵌 + 号与放大按钮
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { pickFiles.launch(arrayOf("*/*")) },
                                    enabled = !state.sending,
                                    modifier = Modifier.size(44.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.Add,
                                        contentDescription = "添加文件",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                BasicTextField(
                                    state = vm.input,
                                    modifier = Modifier
                                        .weight(1f)
                                        .contentReceiver { content ->
                                            // 只提取用户粘贴或由输入法提交的附件，普通文字继续交给输入框。
                                            val uris = linkedSetOf<android.net.Uri>()
                                            val remaining = content.consume { item ->
                                                val uri = item.uri
                                                if (uri?.scheme != "content") false else {
                                                    uris += uri
                                                    true
                                                }
                                            }
                                            if (uris.isNotEmpty()) vm.onFilesPicked(uris.toList())
                                            remaining
                                        }
                                        .padding(vertical = 8.dp)
                                        .heightIn(min = 20.dp, max = when {
                                            expanded -> expandedHeight
                                            compact -> 56.dp
                                            else -> 80.dp
                                        }),
                                    textStyle = LocalTextStyle.current.copy(fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface),
                                    lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = if (expanded) 12 else 4),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    decorator = { inner ->
                                        Box {
                                            if (input.isEmpty()) {
                                                Text(
                                                    stringResource(R.string.input_hint),
                                                    style = LocalTextStyle.current.copy(
                                                        fontSize = 15.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    ),
                                                    maxLines = 1,
                                                )
                                            }
                                            inner()
                                        }
                                    },
                                )
                                IconButton(
                                    onClick = { expanded = !expanded },
                                    modifier = Modifier.size(44.dp),
                                ) {
                                    Icon(
                                        if (expanded) Icons.Filled.CloseFullscreen else Icons.Filled.OpenInFull,
                                        contentDescription = if (expanded) "收起输入框" else "放大输入框",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        if (picking != null) OutlinedButton(
                            onClick = vm::cancelPicking,
                            modifier = Modifier.padding(start = 8.dp).height(46.dp),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                        ) { Text("取消") }
                        else Button(
                            onClick = { vm.sendInput() },
                            enabled = !state.sending && !tooLong && (input.isNotBlank() || state.attachments.isNotEmpty()),
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .height(46.dp),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.send), modifier = Modifier.size(20.dp))
                        }
                    }
                    val feedback = picking ?: state.statusText
                    if (feedback.isNotBlank()) Row(Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
                        Text(
                            feedback,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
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
                contentPadding = PaddingValues(bottom = 8.dp),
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
                        onCopied = vm::notifyCopied,
                        onCancel = vm::cancelDownload,
                        onOpen = vm::openFile,
                        onDownload = vm::downloadFile,
                        onSaveCopy = ::chooseDestination,
                        onReselect = { pickFiles.launch(arrayOf("*/*")) },
                        onShare = vm::shareFile,
                        onShareText = vm::shareText,
                        onOpenSettings = onOpenSettings,
                        onRetryUpload = { vm.retryUpload(row.id) },
                        onDeleteRequest = { deleteTarget = row },
                    )
                }
                if (state.canLoadOlder) item(key = "history", contentType = "footer") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                        OutlinedButton(onClick = vm::loadOlder, enabled = !state.busy) {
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

    deleteTarget?.let { target ->
        val localOnly = target.jobState != null
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(if (localOnly) "移除待发送投递？" else "删除投递？") },
            text = {
                Column {
                    Surface(shape = RoundedCornerShape(7.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            val summary = target.text?.trim()?.takeIf { it.isNotEmpty() }?.substringBefore('\n')
                                ?: target.files.minByOrNull { it.idx }?.name.orEmpty()
                            Text(summary, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                            val count = if (target.files.isEmpty()) "" else "  ·  ${target.files.size} 个附件"
                            Text(target.deviceName + "  ·  " + formatMessageTime(target.createdAt, today = java.time.LocalDate.now()) + count,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                    Text(if (localOnly) "移除本机记录和发送任务，保留原始文件。"
                        else stringResource(R.string.delete_confirm), modifier = Modifier.padding(top = 12.dp))
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.delete(target.id, localOnly); deleteTarget = null }) {
                    Text(if (localOnly) "移除" else stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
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
    onCopied: () -> Unit,
    onCancel: (String) -> Unit,
    onOpen: (String) -> Unit,
    onDownload: (String) -> Unit,
    onSaveCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onShareText: (String) -> Unit,
    onReselect: () -> Unit,
    onOpenSettings: () -> Unit,
    onRetryUpload: () -> Unit,
    onDeleteRequest: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 12.dp, top = 5.dp, bottom = 13.dp)) {
            val context = LocalContext.current
            val local = row.direction == "out"
            val sourceFailure = row.jobErrorCode == ErrorCodes.SOURCE_CHANGED || row.jobErrorCode == ErrorCodes.SOURCE_MISSING
            val largeType = LocalDensity.current.fontScale > 1.3f
            val time = formatMessageTime(row.createdAt, today = java.time.LocalDate.now())
            var menu by remember { mutableStateOf(false) }
            Row(modifier = Modifier.fillMaxWidth().combinedClickable(
                onClickLabel = if (onContext != null) "查看上下文" else "更多操作",
                onClick = onContext ?: { menu = true }, onLongClick = { menu = true }),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(28.dp).background(
                    if (local) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.tertiaryContainer,
                    RoundedCornerShape(7.dp),
                ), contentAlignment = Alignment.Center) {
                    Icon(if (local) Icons.Filled.PhoneAndroid else Icons.Filled.LaptopWindows, null,
                        modifier = Modifier.size(16.dp),
                        tint = if (local) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onTertiaryContainer)
                }
                Column(Modifier.weight(1f).padding(start = 8.dp).padding(vertical = if (largeType) 6.dp else 0.dp)) {
                    Text(markedText(row.deviceName, query),
                        maxLines = if (query.isNotEmpty() && row.deviceName.contains(query, ignoreCase = true)) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    if (largeType) Text(time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!largeType) Text(time, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, end = 4.dp))
                IconButton(onClick = onFavorite, modifier = Modifier.size(40.dp)) {
                    Icon(if (row.favorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                        contentDescription = if (row.favorite) "取消收藏" else "收藏到本机",
                        modifier = Modifier.size(20.dp),
                        tint = if (row.favorite) warmAccent() else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Box {
                    IconButton(onClick = { menu = true }, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Filled.MoreHoriz, contentDescription = "更多操作")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (onContext != null) DropdownMenuItem(
                            text = { Text("查看上下文") }, leadingIcon = { Icon(Icons.Filled.MyLocation, null) },
                            onClick = { menu = false; onContext() },
                        )
                        if (!row.text.isNullOrBlank()) DropdownMenuItem(
                            text = { Text(stringResource(R.string.copy)) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                            onClick = {
                                menu = false
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("MiniDrop", row.text))
                                onCopied()
                            },
                        )
                        if (!row.text.isNullOrBlank()) DropdownMenuItem(
                            text = { Text("分享文字") }, leadingIcon = { Icon(Icons.Filled.Share, null) },
                            onClick = { menu = false; onShareText(row.text) },
                        )
                        if (files.size > 1 && !batchActive && !sourceFailure) DropdownMenuItem(
                            text = { Text("分享全部附件") }, leadingIcon = { Icon(Icons.Filled.Share, null) },
                            onClick = { menu = false; onShareAll() },
                        )
                        if ((!local || batchActive) && files.size > 1) DropdownMenuItem(
                            text = { Text(if (batchActive) "取消批量下载" else "下载全部附件") },
                            leadingIcon = { Icon(if (batchActive) Icons.Filled.Close else Icons.Filled.Download, null) },
                            onClick = { menu = false; onDownloadAll() },
                        )
                        DropdownMenuItem(text = { Text(if (row.jobState == null) "删除投递" else "移除待发送投递", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Filled.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                            onClick = { menu = false; onDeleteRequest() })
                    }
                }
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
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                if (overflowing || expanded) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起" else "展开全文")
                    }
                }
            }
            files.forEach { file ->
                FileCard(file, query, downloads[file.fileId], onOpen, onDownload, onSaveCopy, onShare, onCancel,
                    onReselect = if (row.jobState != null) onReselect else null)
            }
        }
    }
}

@Composable
private fun warmAccent() = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color(0xFFFFCA62) else Color(0xFF985600)

@Composable
private fun FileIcon(name: String, mime: String?) {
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
    onDownload: (String) -> Unit,
    onSaveCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onCancel: (String) -> Unit,
    onReselect: (() -> Unit)?,
) {
    var showMenu by remember(file.fileId) { mutableStateOf(false) }
    val largeType = LocalDensity.current.fontScale > 1.3f
    val image = isPreviewImage(file.name, file.mime)
    val active = percent != null || file.state == FileStates.DOWNLOADING
    val issue = if (onReselect != null) file.sourceIssue() else null
    val ready = if (onReselect != null) issue == null else file.state == FileStates.CACHED || file.usableSource() != null
    val label = when (issue) {
        ErrorCodes.SOURCE_MISSING -> "副本已丢失"
        ErrorCodes.SOURCE_CHANGED -> "副本已修改"
        else -> fileStateText(file)
    }
    val action = when {
        active -> percent?.let { "$it%" } ?: "准备中"
        issue != null -> "重新选择"
        ready -> if (image) "预览" else stringResource(R.string.open)
        file.state == FileStates.FAILED -> stringResource(R.string.retry)
        image -> "下载图片"
        else -> "下载并打开"
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(7.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
    ) {
        Column {
            if (image && issue == null) ImageThumbnail(file) { onOpen(file.fileId) }
            Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).combinedClickable(enabled = !active, role = Role.Button, onClickLabel = action,
                        onLongClickLabel = "更多文件操作", onLongClick = { showMenu = true },
                        onClick = { if (issue != null) onReselect?.invoke() else onOpen(file.fileId) },
                    ).padding(start = 10.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FileIcon(file.name, file.mime)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(markedText(file.name, query), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                            maxLines = if (query.isNotEmpty() && file.name.contains(query, ignoreCase = true)) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis)
                        Text(
                            listOf(formatFileSize(file.size), label).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (issue != null || file.state == FileStates.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (largeType) Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    if (!largeType) Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                if (active) {
                    IconButton(onClick = { onCancel(file.fileId) }, enabled = percent != null) {
                        Icon(Icons.Filled.Close, contentDescription = "取消下载 " + file.name)
                    }
                } else if (issue == null) {
                    IconButton(onClick = { onShare(file.fileId) }) {
                        Icon(Icons.Filled.Share, contentDescription = "分享文件 " + file.name)
                    }
                }
            }
            if (percent != null) LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
            if (showMenu) DropdownMenu(expanded = true, onDismissRequest = { showMenu = false }) {
                val clipboard = LocalContext.current.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                if (!ready && issue == null) DropdownMenuItem(text = { Text("仅下载") }, leadingIcon = { Icon(Icons.Filled.Download, null) },
                    onClick = { showMenu = false; onDownload(file.fileId) })
                if (issue == null) DropdownMenuItem(text = { Text("另存副本…") }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                    onClick = { showMenu = false; onSaveCopy(file.fileId) })
                if (issue == null) DropdownMenuItem(text = { Text("分享文件") }, leadingIcon = { Icon(Icons.Filled.Share, null) },
                    onClick = { showMenu = false; onShare(file.fileId) })
                DropdownMenuItem(text = { Text("复制文件名") }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                    onClick = { showMenu = false; clipboard.setPrimaryClip(ClipData.newPlainText("MiniDrop", file.name)) })
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String = when {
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
