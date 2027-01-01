package com.minidrop.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.minidrop.app.MiniDropApp
import com.minidrop.app.R
import com.minidrop.app.core.ErrorCodes
import com.minidrop.app.core.FileStates
import com.minidrop.app.core.Limits
import com.minidrop.app.data.db.FileEntity
import com.minidrop.app.data.db.TimelineRow
import com.minidrop.app.sync.SafeDownloads
import com.minidrop.app.sync.SendResult
import com.minidrop.app.sync.StagedFile
import com.minidrop.app.sync.Staging
import com.minidrop.app.sync.UploadPumpWorker
import com.minidrop.app.sync.sourceIssue
import com.minidrop.app.webdav.DavStatus
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TimelineFilter(val title: String) {
    ALL("全部"), TEXT("文字"), FILES("文件"), IMAGES("图片"), FAVORITES("收藏"), PENDING("待发")
}

internal fun transferError(code: String?) = when (code) {
    ErrorCodes.AUTH -> "账号或应用密码不可用"
    ErrorCodes.SOURCE_MISSING -> "原文件不存在或已移动"
    ErrorCodes.SOURCE_CHANGED -> "原文件已更改，请重新添加"
    ErrorCodes.FILE_TOO_LARGE -> "附件超过单文件上限"
    ErrorCodes.QUOTA -> "账号空间或流量不足"
    ErrorCodes.PROTOCOL -> "请检查 WebDAV 目录和访问权限"
    ErrorCodes.RATE_LIMIT -> "请求过于频繁，请稍后再试"
    ErrorCodes.SERVER -> "服务器暂时不可用"
    else -> "请检查网络后重试"
}

internal data class SyncIssue(
    val code: String?, val loadingOlder: Boolean, val retryIds: Set<String>? = null, val fileError: String? = null,
) {
    val needsSettings get() = code == ErrorCodes.AUTH || code == ErrorCodes.PROTOCOL
    val actionText get() = if (needsSettings) "检查设置" else if (fileError != null) "刷新" else "重试"
    val hint get() = fileError ?: if (code == null && retryIds != null) "${retryIds.size} 条历史投递暂时无法读取"
        else (if (needsSettings) "" else if (loadingOlder) "加载失败，" else "刷新失败，") + transferError(code)
}

internal fun List<TimelineRow>.selectionText(): String =
    mapNotNull { it.text?.takeIf(String::isNotBlank) }.joinToString("\n\n")

private const val PAGE_SIZE = 200

private data class TimelineQuery(
    val filter: TimelineFilter = TimelineFilter.ALL,
    val query: String = "",
    val limit: Int = PAGE_SIZE,
    val contextId: String = "",
)

data class TimelineUiState(
    val timeline: List<TimelineRow> = emptyList(),
    val filter: TimelineFilter = TimelineFilter.ALL,
    val query: String = "",
    val busy: Boolean = false,
    val sending: Boolean = false,
    val attachments: List<StagedFile> = emptyList(),
    val statusText: String = "",
    val configured: Boolean = false,
    val autoSendPhotos: Boolean = false,
    val canLoadOlder: Boolean = false,
    val moreLocal: Boolean = false,
)

class TimelineViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx get() = getApplication<MiniDropApp>()

    val input = TextFieldState()
    private val busy = MutableStateFlow(false)
    private val sending = MutableStateFlow(false)
    private val attachments = MutableStateFlow<List<StagedFile>>(emptyList())
    private var pickJob: Job? = null
    private val copyProgress = MutableStateFlow<String?>(null)
    val pickingFiles: StateFlow<String?> = copyProgress
    private var cleared = false
    private val status = MutableStateFlow("")
    private val canLoadOlder = MutableStateFlow(true)
    private val issue = MutableStateFlow<SyncIssue?>(null)
    internal val syncIssue: StateFlow<SyncIssue?> = issue
    fun dismissSyncIssue() { issue.value = null }

    private val selection = MutableStateFlow(TimelineQuery())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val timelineFlow = selection.flatMapLatest { selected ->
        ctx.db.messageDao().timelineFlow(selected.limit + 1, selected.filter.name, selected.query, selected.contextId)
            .map { selected to it }
    }
    val hasUploadFailures = ctx.db.jobDao().hasFailures()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    private val historyInitialized = ctx.db.metaDao().flagFlow(com.minidrop.app.sync.SyncCoordinator.K_INITIALIZED)

    fun filterBy(filter: TimelineFilter, text: String): Boolean {
        val current = selection.value
        val query = text.trim()
        if (current.filter == filter && current.query == query) return false
        if (issue.value?.loadingOlder == true) dismissSyncIssue()
        if (!busy.value && !sending.value) status.value = ""
        selection.value = TimelineQuery(filter, query)
        return true
    }

    fun toggleFavorite(row: TimelineRow) = toggleFavorites(listOf(row))

    fun toggleFavorites(rows: List<TimelineRow>) {
        val remove = rows.all { it.favorite }
        viewModelScope.launch {
            val dao = ctx.db.messageDao()
            ctx.db.withTransaction {
                for (row in rows) {
                    if (remove) dao.removeFavorite(row.id) else if (!row.favorite) dao.addFavorite(row.id)
                }
            }
            status.value = if (remove) "已取消收藏" else "已收藏到本机，仍按 90 天保留"
        }
    }

    suspend fun showContext(row: TimelineRow) {
        val index = ctx.db.messageDao().timelinePosition(row.createdAt, row.id)
        selection.value = TimelineQuery(limit = maxOf(PAGE_SIZE, index + 20), contextId = row.id)
    }

    // 配置状态实时订阅：设置页保存后回到时间线立即生效
    val uiState: StateFlow<TimelineUiState> = combine(
        timelineFlow, historyInitialized, combine(sending, attachments) { active, files -> active to files },
        busy, combine(status, ctx.settings.settings, canLoadOlder) { s, c, l -> Triple(s, c, l) },
    ) { (selected, timeline), initialized, (isSending, draftFiles), isBusy, (statusText, settings, loadOlder) ->
        val more = timeline.size > selected.limit
        TimelineUiState(
            timeline = if (more) timeline.take(selected.limit) else timeline,
            filter = selected.filter,
            query = selected.query,
            busy = isBusy,
            sending = isSending,
            attachments = draftFiles,
            statusText = statusText,
            configured = settings.isConfigured,
            autoSendPhotos = settings.autoSendPhotos,
            moreLocal = more,
            canLoadOlder = more || (settings.isConfigured && loadOlder && selected.filter == TimelineFilter.ALL &&
                selected.query.isEmpty() && (timeline.isNotEmpty() || initialized)),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TimelineUiState())


    fun attachText() {
        if (sending.value) return
        if (attachments.value.size >= Limits.MAX_FILES) {
            status.value = "一次最多 ${Limits.MAX_FILES} 个附件，请先移除一个"
            return
        }
        val text = input.text.toString()
        if (!textTooLong(text)) return
        sending.value = true
        viewModelScope.launch {
            try {
                ctx.awaitReady()
                withContext(NonCancellable) {
                    when (val result = Staging.fromText(ctx, text, ctx.settingsSnapshot.maxFileBytes)) {
                        is Staging.CopyResult.Failed -> status.value = result.text
                        is Staging.CopyResult.TooLarge -> status.value = result.text
                        is Staging.CopyResult.Ok -> {
                            attachments.value = attachments.value + result.files
                            if (input.text.contentEquals(text)) input.clearText()
                            status.value = "文字已转为 TXT 附件，点击发送即可投递"
                        }
                    }
                }
            } finally {
                sending.value = false
                if (cleared) clearAttachments()
            }
        }
    }

    fun sendInput() = send(input.text.toString(), attachments.value)

    private fun send(text: String, submitted: List<StagedFile>) {
        if (sending.value) return
        if (text.isBlank() && submitted.isEmpty()) return
        sending.value = true
        viewModelScope.launch {
            try {
                // Once committing starts, the queued job owns its files even if the screen closes.
                withContext(NonCancellable) {
                    val result = if (submitted.isEmpty()) ctx.send.enqueueText(text)
                        else ctx.send.enqueueFiles(submitted, text)
                    when (result) {
                        is com.minidrop.app.sync.SendResult.Ok -> {
                            if (input.text.contentEquals(text)) input.clearText()
                            attachments.value = attachments.value - submitted.toSet()
                            status.value = ctx.getString(if (ctx.settingsSnapshot.isConfigured) R.string.joined_minidrop
                                else R.string.queued_offline)
                        }
                        is com.minidrop.app.sync.SendResult.Fail -> status.value = result.text
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                status.value = "发送失败，请重试"
            } finally {
                sending.value = false
                if (cleared) clearAttachments()
            }
        }
    }

    internal fun versions(fileId: String) = ctx.db.fileDao().observeVersions(fileId)

    internal suspend fun editedDownload(file: FileEntity): Uri? = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val uri = file.cachePath?.takeIf { it.startsWith("content:") }?.let(Uri::parse) ?: return@withContext null
        val size = Staging.querySize(ctx, uri)
        val edited = size != null && size != file.size || file.cacheModifiedAt != null &&
            SafeDownloads.lastModified(ctx, uri)?.let { it != file.cacheModifiedAt } == true
        uri.takeIf { edited }
    }

    internal suspend fun sendVersion(
        file: FileEntity, uri: Uri?, note: String, keepName: Boolean, onProgress: (Int) -> Unit,
    ): SendResult {
        val limit = ctx.settingsSnapshot.maxFileBytes
        selection.update { it.copy(contextId = "") }
        if (uri == null) {
            if (!ctx.settingsSnapshot.isConfigured) return SendResult.Fail("请先连接 WebDAV 再恢复")
            return ctx.download.restoreVersion(file.fileId, ctx.send, limit, onProgress)
        }
        val staged = when (val copy = Staging.copyAll(ctx, listOf(uri), limit) { _, _, percent -> onProgress(percent ?: 0) }) {
            is Staging.CopyResult.Ok -> copy.files
            is Staging.CopyResult.Failed -> return SendResult.Fail(copy.text)
            is Staging.CopyResult.TooLarge -> return SendResult.Fail(copy.text)
        }
        var queued = false
        try {
            return withContext(NonCancellable) {
                val files = if (keepName) listOf(staged.single().copy(displayName = file.name)) else staged
                val result = ctx.send.enqueueFiles(files, note.trim(), file.fileId)
                queued = result is SendResult.Ok
                result
            }
        } finally {
            if (!queued) Staging.cleanup(staged)
        }
    }

    private suspend fun refreshLatest() {
        selection.update { it.copy(contextId = "") }
        dismissSyncIssue()
        status.value = "正在刷新…"
        val outcome = ctx.sync.refresh()
        canLoadOlder.value = true
        issue.value = outcome.scanErrorCode?.let { SyncIssue(it, false) }
        status.value = when {
            outcome.failed > 0 -> "已获取 ${outcome.added} 条，${outcome.failed} 条暂时无法读取"
            outcome.added > 0 -> "已刷新，新增 ${outcome.added} 条"
            outcome.scanError -> ""
            else -> ctx.getString(R.string.already_latest)
        }
    }

    fun refresh() {
        if (busy.value) return
        busy.value = true
        viewModelScope.launch {
            try {
                refreshLatest()
            } finally {
                busy.value = false
            }
        }
    }

    fun loadOlder() = loadOlderPage(null)

    fun loadOlderPage(retryIds: Set<String>?) {
        if (busy.value) return
        if (retryIds == null && uiState.value.moreLocal) {
            selection.value = selection.value.copy(limit = selection.value.limit + PAGE_SIZE)
            return
        }
        if (!uiState.value.canLoadOlder) return
        busy.value = true
        viewModelScope.launch {
            dismissSyncIssue()
            status.value = if (retryIds == null) "正在加载更早…" else "正在重试…"
            try {
                if (ctx.db.metaDao().get(com.minidrop.app.sync.SyncCoordinator.K_INITIALIZED) != "1") {
                    refreshLatest()
                    return@launch
                }
                val outcome = ctx.sync.loadOlder(retryIds)
                if (selection.value.filter == TimelineFilter.ALL && selection.value.query.isEmpty() &&
                    (outcome.scanError || outcome.failed > 0)) {
                    issue.value = SyncIssue(outcome.scanErrorCode, true, outcome.retryIds.takeIf { it.isNotEmpty() })
                }
                canLoadOlder.value = !outcome.noMore || outcome.scanError || outcome.failed > 0
                if (outcome.added > 0) selection.value = selection.value.copy(limit = selection.value.limit + outcome.added)
                status.value = when {
                    outcome.added > 0 -> "已加载 ${outcome.added} 条"
                    issue.value != null -> ""
                    retryIds != null -> "没有可补充的记录"
                    outcome.noMore -> ctx.getString(R.string.no_more_history)
                    else -> "已是本地最早"
                }
            } finally {
                busy.value = false
            }
        }
    }

    fun cancelPicking() { pickJob?.cancel() }

    internal fun preparePhoto(): File? {
        if (sending.value) return null
        if (attachments.value.size >= Limits.MAX_FILES) {
            status.value = "一次最多 ${Limits.MAX_FILES} 个附件，请先移除一个"
            return null
        }
        return try {
            val dir = File(ctx.filesDir, "staging").apply { mkdirs() }
            File.createTempFile("camera-", ".jpg", dir)
        } catch (_: java.io.IOException) {
            status.value = "无法创建照片，请检查可用空间"
            null
        }
    }

    internal fun cameraUnavailable(file: File) {
        file.delete()
        status.value = "无法打开相机，请从相册选择照片"
    }

    internal fun addPhoto(file: File, autoSend: Boolean) {
        val time = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
        val photo = StagedFile(file, "照片-$time.jpg")
        val limit = ctx.settingsSnapshot.maxFileBytes
        val size = file.length()
        if (size == 0L || size > limit) {
            file.delete()
            status.value = if (size == 0L) "未收到照片，请重新拍摄" else Staging.sizeError(photo.displayName, limit)
            return
        }
        attachments.value += photo
        status.value = ""
        if (autoSend) send("", listOf(photo))
    }

    /** Copy selected files into the composer; sending commits text and attachments together. */
    fun onFilesPicked(uris: List<android.net.Uri>) {
        if (uris.isEmpty() || sending.value) return
        if (attachments.value.size + uris.size > Limits.MAX_FILES) {
            status.value = "一次最多 ${Limits.MAX_FILES} 个附件，已保留原有选择"
            return
        }
        sending.value = true
        viewModelScope.launch {
            pickJob = coroutineContext[Job]
            copyProgress.value = "正在接收所选文件…"
            try {
                ctx.awaitReady()
                when (val result = Staging.copyAll(
                    ctx, uris, ctx.settingsSnapshot.maxFileBytes,
                ) { index, total, percent ->
                    copyProgress.value = "正在添加附件 ${index + 1}/$total" + (percent?.let { " · $it%" } ?: "…")
                }) {
                    is Staging.CopyResult.TooLarge -> status.value = result.text
                    is Staging.CopyResult.Failed -> status.value = result.text
                    is Staging.CopyResult.Ok -> {
                        attachments.value = attachments.value + result.files
                        status.value = ""
                    }
                }
            } catch (e: CancellationException) {
                status.value = "已取消添加附件"
                throw e
            } finally {
                pickJob = null
                copyProgress.value = null
                sending.value = false
                if (cleared) clearAttachments()
            }
        }
    }

    fun removeAttachment(file: StagedFile) {
        if (sending.value) return
        attachments.value = attachments.value - file
        Staging.cleanup(listOf(file))
    }

    fun clearAttachments() {
        if (sending.value) return
        Staging.cleanup(attachments.value)
        attachments.value = emptyList()
    }

    override fun onCleared() {
        cleared = true
        if (!sending.value) clearAttachments()
        super.onCleared()
    }

    fun retryUpload(messageId: String) {
        viewModelScope.launch {
            if (ctx.db.jobDao().retryFromTimeline(messageId, com.minidrop.app.data.db.nowUtcString()) > 0) {
                UploadPumpWorker.enqueueNow(ctx)
                status.value = "已重新排队"
            }
        }
    }

    fun delete(rows: List<TimelineRow>) {
        if (busy.value || rows.isEmpty()) return
        busy.value = true
        viewModelScope.launch {
            var removed = 0
            var error: String? = null
            try {
                for ((index, row) in rows.withIndex()) {
                    if (rows.size > 1) status.value = "正在删除 ${index + 1}/${rows.size}"
                    batchJobs.value[row.id]?.cancel()
                    ctx.db.fileDao().getByMessage(row.id).forEach { activeFileActions[it.fileId]?.cancel() }
                    when (val result = ctx.delete.delete(row.id, localOnly = row.jobState != null)) {
                        is com.minidrop.app.sync.DeleteService.Result.Ok -> removed++
                        is com.minidrop.app.sync.DeleteService.Result.Fail -> error = result.text
                    }
                }
                status.value = when {
                    rows.size == 1 -> error ?: "已删除"
                    error == null -> "已删除 $removed 条投递"
                    else -> "已删除 $removed/${rows.size} 条，$error"
                }
            } finally {
                busy.value = false
            }
        }
    }

    fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        try {
            ctx.startActivity(Intent.createChooser(intent, "分享文字").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: android.content.ActivityNotFoundException) {
            status.value = "没有可分享文字的应用"
        }
    }

    private enum class FileAction { DOWNLOAD, OPEN, OPEN_VERSION, SHARE }

    fun downloadFile(fileId: String) { viewModelScope.launch { useFile(fileId, FileAction.DOWNLOAD) } }
    fun openFile(fileId: String) { viewModelScope.launch { useFile(fileId, FileAction.OPEN) } }
    fun openVersion(fileId: String) { viewModelScope.launch { useFile(fileId, FileAction.OPEN_VERSION) } }
    fun shareFile(fileId: String) { viewModelScope.launch { useFile(fileId, FileAction.SHARE) } }

    suspend fun prepareCopy(fileId: String): Intent? {
        if (!useFile(fileId, FileAction.DOWNLOAD)) return null
        val file = ctx.db.fileDao().getById(fileId) ?: return null
        return Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeFor(file.name, file.mime)).putExtra(Intent.EXTRA_TITLE, file.name)
    }

    fun saveCopy(fileId: String, target: Uri?) = viewModelScope.launch {
        if (target == null) {
            status.value = "已取消另存"
            return@launch
        }
        status.value = "正在保存副本…"
        try {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                val path = ctx.db.fileDao().getById(fileId)?.localPath() ?: throw java.io.FileNotFoundException()
                require(target.toString() != path)
                val resolver = ctx.contentResolver
                val source = if (path.startsWith("content:")) resolver.openInputStream(Uri.parse(path)) else File(path).inputStream()
                requireNotNull(source).use { input ->
                    requireNotNull(resolver.openOutputStream(target)).use { output -> input.copyTo(output) }
                }
            }
            status.value = "已保存副本"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            status.value = "保存失败，请检查文件和目标目录"
        }
    }

    private val batchJobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    val batches: StateFlow<Map<String, Job>> get() = batchJobs

    fun downloadAll(row: TimelineRow, share: Boolean = false) {
        batchJobs.value[row.id]?.let { it.cancel(); return }
        if ((!share && row.direction == "out") || row.files.size < 2) return
        prepareBatch(listOf(row), share)
    }

    fun downloadSelection(rows: List<TimelineRow>) {
        val withFiles = rows.filter { it.jobState == null && it.files.isNotEmpty() }
        if (withFiles.isNotEmpty() && withFiles.none { it.id in batchJobs.value })
            prepareBatch(withFiles, share = false)
    }

    fun shareSelection(rows: List<TimelineRow>) {
        val text = rows.selectionText()
        val withFiles = rows.filter { it.files.isNotEmpty() }
        if (withFiles.isEmpty()) {
            if (text.isNotBlank()) shareText(text)
        } else if (withFiles.none { it.id in batchJobs.value }) {
            prepareBatch(withFiles, share = true, text = text)
        }
    }

    private fun prepareBatch(rows: List<TimelineRow>, share: Boolean, text: String? = null) {
        viewModelScope.launch {
            if (issue.value?.fileError != null) dismissSyncIssue()
            val job = coroutineContext[Job]!!
            batchJobs.update { it + rows.associate { row -> row.id to job } }
            val files = rows.flatMap { row -> row.files.sortedBy { it.idx } }
            var ready = 0
            val total = files.size
            try {
                files.forEachIndexed { index, file ->
                    status.value = if (share) "正在准备分享 ${index + 1}/$total" else "正在下载附件 ${index + 1}/$total"
                    if (useFile(file.fileId, FileAction.DOWNLOAD)) ready++
                }
                if (share && ready == total) {
                    val downloaded = files.mapNotNull { ctx.db.fileDao().getById(it.fileId) }
                    if (downloaded.size == total) shareAttachments(downloaded, text)
                    else status.value = "附件已变更，请重新选择"
                } else status.value = if (ready == total) "$ready 个附件已在本机"
                    else "已完成 $ready/$total 个附件，可重试未完成的下载"
            } catch (e: CancellationException) {
                status.value = "已取消批量下载，$ready 个附件可用"
                throw e
            } finally {
                batchJobs.update { it.filterValues { active -> active !== job } }
            }
        }
    }

    private val activeFileActions = mutableMapOf<String, Job>()

    fun cancelDownload(fileId: String) {
        activeFileActions[fileId]?.cancel()
        status.value = "下载已暂停，可继续下载"
    }

    private val progress = MutableStateFlow<Map<String, Int>>(emptyMap())
    val downloads: StateFlow<Map<String, Int>> = progress
    private val preview = MutableStateFlow<ImageGallery?>(null)
    val imagePreview: StateFlow<ImageGallery?> = preview
    fun dismissImagePreview() { preview.value = null }

    fun previewAttachment(item: StagedFile) {
        if (!item.file.isFile) {
            status.value = "找不到附件，请重新添加"
            return
        }
        if (isPreviewImage(item.displayName, null)) {
            val images = attachments.value.filter { isPreviewImage(it.displayName, null) && it.file.isFile }
                .map { ImagePreviewTarget(it.file.absolutePath, it.displayName) }
            preview.value = ImageGallery(ImagePreviewTarget(item.file.absolutePath, item.displayName), images)
        } else openLocalFile(item.file.absolutePath, item.displayName, null, false)
    }

    fun usePreview(image: ImagePreviewTarget, share: Boolean) {
        openLocalFile(image.path, image.name, image.mime, share)
    }

    private fun mimeFor(name: String, contentType: String?) =
        contentType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: com.minidrop.app.core.MimeTypes.fromName(name) ?: "application/octet-stream"

    private fun fileUri(path: String, name: String): Uri = if (path.startsWith("content:")) Uri.parse(path)
        else androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", File(path), name)

    private fun shareAttachments(files: List<FileEntity>, text: String?) {
        try {
            val uris = files.mapTo(ArrayList()) { file ->
                fileUri(requireNotNull(file.localPath()), file.name)
            }
            val types = files.map { mimeFor(it.name, it.mime) }.distinct()
            val common = types.singleOrNull() ?: if (types.all { it.startsWith("image/") }) "image/*" else "*/*"
            val clip = ClipData("MiniDrop", types.toTypedArray(), ClipData.Item(uris.first()))
            for (uri in uris.drop(1)) clip.addItem(ClipData.Item(uri))
            val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.single())
                else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            intent.type = common
            intent.clipData = clip
            if (!text.isNullOrBlank()) intent.putExtra(Intent.EXTRA_TEXT, text)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(intent, "分享投递").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            status.value = "${uris.size} 个附件已就绪"
        } catch (_: Exception) {
            status.value = "无法分享附件，请重试"
        }
    }

    private fun openLocalFile(path: String, name: String, contentType: String?, share: Boolean) {
        val mime = mimeFor(name, contentType)
        try {
            val uri = fileUri(path, name)
            val intent = if (share) {
                val send = Intent(Intent.ACTION_SEND)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .apply { clipData = android.content.ClipData.newRawUri(name, uri) }
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                Intent.createChooser(send, "分享文件")
            } else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            status.value = if (share) "无法分享该文件" else "没有关联应用可以打开该文件"
            preview.value = null
        }
    }

    private suspend fun useFile(fileId: String, action: FileAction): Boolean {
        if (fileId in activeFileActions) return false
        val share = action == FileAction.SHARE
        activeFileActions[fileId] = coroutineContext[Job]!!
        try {
            withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.download.ensureCacheConsistency(fileId) }
            val existing = ctx.db.fileDao().getById(fileId) ?: return false
            val source = existing.usableSource()
            val changed = action == FileAction.OPEN_VERSION && existing.state == FileStates.CACHED && editedDownload(existing) != null
            if (changed) ctx.db.fileDao().setState(fileId, FileStates.REMOTE)
            if (source == null && (changed || existing.state != FileStates.CACHED)) {
                if (existing.state == FileStates.PENDING || existing.state == FileStates.UPLOADING ||
                    existing.state == FileStates.UPLOADED && ctx.db.jobDao().getById(existing.messageId) != null) {
                    status.value = "「${existing.name}」的本机副本不可用，请重新添加"
                    return false
                }
                if (issue.value?.fileError != null && existing.messageId !in batchJobs.value) dismissSyncIssue()
                progress.update { it + (fileId to 0) }
                val result = ctx.download.download(fileId) { percent ->
                    progress.update { it + (fileId to percent) }
                }
                when (result) {
                    is com.minidrop.app.sync.DownloadService.Result.Ok -> {
                        status.value = "下载完成"
                        // The updated cache row refreshes the inline thumbnail. Opening needs a new tap.
                        if (!share && action != FileAction.OPEN_VERSION && isPreviewImage(existing.name, existing.mime)) return true
                    }
                    is com.minidrop.app.sync.DownloadService.Result.Fail -> {
                        if ((result.remoteStatus == DavStatus.AUTH_ERROR || result.remoteStatus == DavStatus.NOT_FOUND) &&
                            issue.value?.retryIds == null) {
                            val code = if (result.remoteStatus == DavStatus.AUTH_ERROR) ErrorCodes.AUTH else null
                            issue.value = SyncIssue(code, false, fileError = result.text)
                            status.value = ""
                        } else result.text?.let { status.value = it }
                        return false
                    }
                }
            } else if (action == FileAction.DOWNLOAD) status.value = "文件已在本机"
            if (action == FileAction.DOWNLOAD) return true
            val file = ctx.db.fileDao().getById(fileId) ?: return false
            val path = source ?: file.cachePath ?: return false
            if (!share && isPreviewImage(file.name, file.mime)) {
                val hidden = uiState.value.timeline.firstOrNull { it.id == file.messageId }?.foldedIds?.split(',').orEmpty()
                val images = ctx.db.fileDao().getByMessage(file.messageId).sortedBy { it.idx }
                    .filter { it.fileId !in hidden && isPreviewImage(it.name, it.mime) }.mapNotNull { it.localImage() }
                preview.value = ImageGallery(ImagePreviewTarget(path, file.name, file.mime), images)
                return true
            }
            openLocalFile(path, file.name, file.mime, share)
            return true
        } finally {
            activeFileActions.remove(fileId)
            progress.update { it - fileId }
        }
    }

    fun copyText(text: String) {
        if (text.isBlank()) return
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("MiniDrop", text))
        status.value = "已复制"
    }

    fun dismissStatus() { status.value = "" }
}

internal fun FileEntity.usableSource(): String? = sourcePath?.takeIf { sourceIssue() == null }

internal fun FileEntity.localPath(): String? = usableSource()
    ?: cachePath?.takeIf { it.startsWith("content:") || File(it).isFile }

internal fun textTooLong(value: String) = value.length > Limits.MAX_TEXT_BYTES / 3 &&
    value.toByteArray(Charsets.UTF_8).size > Limits.MAX_TEXT_BYTES
