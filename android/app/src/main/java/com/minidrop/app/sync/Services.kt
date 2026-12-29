package com.minidrop.app.sync

import android.content.Context
import androidx.room.withTransaction
import com.minidrop.app.core.ErrorCodes
import com.minidrop.app.core.FileStates
import com.minidrop.app.core.JobStates
import com.minidrop.app.core.Limits
import com.minidrop.app.core.MessageJson
import com.minidrop.app.core.RemotePaths
import com.minidrop.app.core.Ulid
import com.minidrop.app.core.UlidClock
import com.minidrop.app.data.db.FileEntity
import com.minidrop.app.data.db.JobDao
import com.minidrop.app.data.db.MetaDao
import com.minidrop.app.data.db.MetaEntity
import com.minidrop.app.data.db.MiniDropDatabase
import com.minidrop.app.data.db.MessageEntity
import com.minidrop.app.data.db.RejectedDao
import com.minidrop.app.data.db.nowUtcString
import com.minidrop.app.webdav.DavStatus
import com.minidrop.app.webdav.ErrorClassifier
import com.minidrop.app.webdav.WebDavClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File


sealed class SendResult {
    data class Ok(val messageId: String) : SendResult()
    data class Fail(val text: String) : SendResult()
}

/** 入队（§5.1）：校验 → 生成 ULID/UUID → 单事务写 messages+files+queued job → 唤醒 pump。 */
class SendService(
    private val context: Context,
    private val db: MiniDropDatabase,
    private val maxFileBytes: () -> Long,
    private val deviceId: suspend () -> String,
    private val deviceName: suspend () -> String,
    private val trigger: () -> Unit,
    private val awaitReady: suspend () -> Unit = {},
) {
    suspend fun enqueueText(text: String): SendResult {
        if (text.isBlank()) return SendResult.Fail("内容为空")
        if (text.toByteArray(Charsets.UTF_8).size > Limits.MAX_TEXT_BYTES) {
            return SendResult.Fail("文字太长，请缩短后重试")
        }
        return enqueue(text, emptyList())
    }

    /** 系统分享中用户确认转为 TXT 后，将原文和其他附件一次入队。 */
    suspend fun enqueueTextFile(text: String, files: List<StagedFile>): SendResult {
        val attachment = when (val result = Staging.fromText(context, text, maxFileBytes())) {
            is Staging.CopyResult.Failed -> return SendResult.Fail(result.text)
            is Staging.CopyResult.TooLarge -> return SendResult.Fail(result.text)
            is Staging.CopyResult.Ok -> result.files
        }
        var queued = false
        try {
            val result = enqueueFiles(attachment + files, null)
            queued = result is SendResult.Ok
            return result
        } finally {
            if (!queued) Staging.cleanup(attachment)
        }
    }

    suspend fun enqueueFiles(files: List<StagedFile>, text: String?): SendResult {
        awaitReady()
        if (files.isEmpty()) return SendResult.Fail("没有文件")
        if (files.size > Limits.MAX_FILES) return SendResult.Fail("一次最多 ${Limits.MAX_FILES} 个文件")
        if (text != null && text.toByteArray(Charsets.UTF_8).size > Limits.MAX_TEXT_BYTES) {
            return SendResult.Fail("文字太长，请缩短后重试")
        }
        val maxBytes = maxFileBytes()
        for (f in files) {
            if (!MessageJson.isValidFileName(f.displayName)) return SendResult.Fail("文件名不支持，请改名后重试")
            if (f.file.length() > maxBytes) {
                return SendResult.Fail(Staging.sizeError(f.displayName, maxBytes))
            }
            if (!f.file.canRead()) return SendResult.Fail("文件不可读：" + f.displayName)
        }
        return enqueue(text?.takeIf { it.isNotBlank() }, files)
    }

    private suspend fun enqueue(text: String?, files: List<StagedFile>): SendResult {
        awaitReady()
        val id = Ulid.newUlid()
        val month = UlidClock.monthOf(id)
        val now = nowUtcString()
        val bytesTotal = files.sumOf { it.file.length() }
        val devId = deviceId()
        val devName = deviceName()

        db.withTransaction {
            db.messageDao().upsert(
                MessageEntity(
                    id = id, remoteMonth = month, deviceId = devId, deviceName = devName,
                    createdAt = now, text = text, direction = "out", receivedAt = now,
                ),
            )
            files.forEachIndexed { i, f ->
                db.fileDao().upsert(
                    FileEntity(
                        fileId = java.util.UUID.randomUUID().toString(),
                        messageId = id, idx = i, name = f.displayName,
                        size = f.file.length(),
                        mime = com.minidrop.app.core.MimeTypes.fromName(f.displayName),
                        sha256 = null,
                        direction = "out", sourcePath = f.file.absolutePath,
                        sourceModifiedAt = f.file.lastModified(), cachePath = null,
                        state = FileStates.PENDING,
                    ),
                )
            }
            db.jobDao().insert(
                com.minidrop.app.data.db.UploadJobEntity(
                    messageId = id, state = JobStates.QUEUED, attempts = 0, nextAttemptAt = null,
                    bytesDone = 0, bytesTotal = bytesTotal, errorCode = null, errorMessage = null,
                    enqueuedAt = now, updatedAt = now,
                ),
            )
        }
        trigger()
        return SendResult.Ok(id)
    }
}

data class StagedFile(val file: File, val displayName: String)

internal fun FileEntity.sourceIssue(): String? {
    val source = sourcePath?.let(::File)
    return when {
        source == null || !source.isFile -> ErrorCodes.SOURCE_MISSING
        source.length() != size || source.lastModified() != sourceModifiedAt -> ErrorCodes.SOURCE_CHANGED
        else -> null
    }
}

/**
 * 上传泵（§5.2–5.4）：由唯一 UploadPumpWorker 调用；SQLite 是唯一队列真相源。
 */
class UploadPump(
    private val db: MiniDropDatabase,
    private val dav: () -> WebDavClient,
    private val maxFileBytes: () -> Long,
) {
    internal val mutex = Mutex()

    suspend fun drain(): Int = mutex.withLock {
        var processed = 0
        while (true) {
            val job = db.jobDao().claimNext(System.currentTimeMillis()) ?: break
            processed++
            processClaimed(job.messageId)
        }
        processed
    }

    private suspend fun processClaimed(messageId: String) {
        val msg = db.messageDao().getById(messageId) ?: run {
            db.jobDao().delete(messageId)
            return
        }
        val files = db.fileDao().getByMessage(messageId)
        val job = db.jobDao().getById(messageId) ?: return

        try {
            uploadJob(msg, files, job)
        } catch (_: kotlinx.coroutines.CancellationException) {
            db.fileDao().setStateBulk(messageId, FileStates.UPLOADING, FileStates.PENDING)
            db.jobDao().setState(messageId, JobStates.QUEUED, job.attempts, null, null, null, nowUtcString())
            throw kotlinx.coroutines.CancellationException("cancelled")
        } catch (_: Exception) {
            db.jobDao().setState(messageId, JobStates.FAILED, job.attempts + 1, null, ErrorCodes.PROTOCOL, "内部错误", nowUtcString())
        }
    }

    private suspend fun uploadJob(
        msg: MessageEntity,
        files: List<FileEntity>,
        job: com.minidrop.app.data.db.UploadJobEntity,
    ) {
        val client = dav()

        val mk = client.ensureDirectory(RemotePaths.itemsMonthDir(msg.remoteMonth))
        if (!mk.ok) {
            classifyFailure(job, mk, "月份目录创建失败")
            return
        }

        suspend fun checkSource(file: FileEntity): Boolean {
            val code = file.sourceIssue() ?: return true
            val reason = if (code == ErrorCodes.SOURCE_MISSING) "已丢失" else "已修改"
            failJob(job.messageId, job.attempts, code, "「${file.name}」的本机副本$reason，请重新添加到草稿发送")
            return false
        }

        var completed = files.filter { it.state == FileStates.UPLOADED }.sumOf { it.size }
        if (completed != job.bytesDone) db.jobDao().setProgress(job.messageId, completed, nowUtcString())
        for (file in files) {
            if (file.state == FileStates.UPLOADED) continue

            if (!checkSource(file)) return
            val f = File(file.sourcePath!!)

            db.fileDao().setState(file.fileId, FileStates.UPLOADING)
            var lastUpdate = -250L
            val (put, sha) = client.putFile(RemotePaths.filePath(file.fileId), f) { pos ->
                // OkHttp 在 IO 线程写入，每秒最多通知界面四次。
                val now = android.os.SystemClock.elapsedRealtime()
                if (pos < file.size && now - lastUpdate >= 250) {
                    db.jobDao().setInFlightProgress(job.messageId, completed + pos)
                    lastUpdate = now
                }
            }
            if (put.ok && sha != null) {
                db.fileDao().setUploaded(file.fileId, sha)
                completed += file.size
                db.jobDao().setProgress(job.messageId, completed, nowUtcString())
            } else {
                db.fileDao().setState(file.fileId, FileStates.PENDING)
                db.jobDao().setProgress(job.messageId, completed, nowUtcString())
                classifyFailure(job, put, "上传失败，请稍后重试")
                return
            }
        }

        // 发布前再核对源文件（前后核对，Android 只核 size 与 mtime）
        for (file in files) if (!checkSource(file)) return

        val draft = MessageJson.Draft(
            id = msg.id,
            deviceId = msg.deviceId,
            deviceName = msg.deviceName,
            createdAt = msg.createdAt,
            text = msg.text,
            files = db.fileDao().getByMessage(msg.id).map {
                MessageJson.DraftFile(it.fileId, it.name, it.size, it.mime, it.sha256)
            },
        )
        val putJson = client.put(RemotePaths.messagePath(msg.remoteMonth, msg.id), MessageJson.serialize(draft))
        if (putJson.ok) {
            db.jobDao().delete(job.messageId)
            return
        }
        classifyFailure(job, putJson, "上传失败，请稍后重试")
    }

    private suspend fun classifyFailure(job: com.minidrop.app.data.db.UploadJobEntity, result: com.minidrop.app.webdav.DavResult, detail: String) {
        val code = ErrorClassifier.toErrorCode(result)
        if (ErrorCodes.isTransient(code)) {
            toRetryWait(job.messageId, job.attempts, code, result.retryAfter, result.detail)
        } else {
            failJob(job.messageId, job.attempts, code, detail)
        }
    }

    private suspend fun toRetryWait(
        messageId: String,
        attempts: Int,
        code: String,
        retryAfterMs: Long?,
        detail: String?,
    ) {
        val nextAttempts = attempts + 1
        if (nextAttempts >= ErrorCodes.MAX_TRANSIENT_ATTEMPTS) {
            failJob(messageId, attempts, code, "连续失败达到上限")
            return
        }
        val local = ErrorCodes.BACKOFF[(attempts).coerceIn(0, ErrorCodes.BACKOFF.size - 1)]
        val delayMs = retryAfterMs?.takeIf { it > local } ?: local
        db.jobDao().setState(
            messageId, JobStates.RETRY_WAIT, nextAttempts,
            System.currentTimeMillis() + delayMs, code, detail, nowUtcString(),
        )
    }

    private suspend fun failJob(messageId: String, attempts: Int, code: String, detail: String) {
        db.jobDao().setState(messageId, JobStates.FAILED, attempts + 1, null, code, detail, nowUtcString())
    }
}

/** 删除整条消息（§7.1）：墓碑 commit → 本地删 → 文件 → 最后 item。 */
class DeleteService(
    private val db: MiniDropDatabase,
    private val dav: () -> WebDavClient,
    private val deviceId: suspend () -> String,
    private val coordinator: SyncCoordinator,
) {
    sealed class Result {
        object Ok : Result()
        data class Fail(val text: String) : Result()
    }

    suspend fun delete(messageId: String, localOnly: Boolean = false): Result {
        // 读取任务和删除放在同一事务，避免用户确认期间上传任务已发布。
        val localResult = db.withTransaction {
            val job = db.jobDao().getById(messageId)
            when {
                job?.state == JobStates.UPLOADING -> Result.Fail("正在上传，请稍后再删除")
                job != null -> {
                    db.messageDao().delete(messageId)
                    Result.Ok
                }
                localOnly -> Result.Fail("投递状态已改变，请重新确认删除")
                else -> null
            }
        }
        if (localResult != null) return localResult
        val msg = db.messageDao().getById(messageId) ?: return Result.Ok

        val client = dav()
        val mkTomb = client.ensureDirectory(RemotePaths.tombstonesMonthDir(msg.remoteMonth))
        if (!mkTomb.ok) return Result.Fail("删除失败，请检查网络")

        val tombstone = MessageJson.serializeTombstone(msg.id, nowUtcString(), deviceId())
        val put = client.put(RemotePaths.tombstonePath(msg.remoteMonth, msg.id), tombstone)
        if (!put.ok) return Result.Fail("删除失败，请检查网络")

        val fileRows = db.fileDao().getByMessage(messageId)
        coordinator.deleteLocal(messageId)

        var allFilesOk = true
        for (f in fileRows) {
            val del = client.delete(RemotePaths.filePath(f.fileId))
            if (!del.ok) allFilesOk = false
        }
        if (allFilesOk) {
            client.delete(RemotePaths.messagePath(msg.remoteMonth, msg.id))
        }
        return Result.Ok
    }
}

/** 文件下载与打开（§8）：用户动作触发；.part + SHA-256 校验 + 原子改名。 */
class DownloadService(
    private val context: Context,
    private val db: MiniDropDatabase,
    private val dav: () -> WebDavClient,
    private val downloadTreeUri: () -> String? = { null }, // SAF 下载目录；null = 应用私有目录
) {
    sealed class Result {
        data class Ok(val cachePath: String) : Result()
        data class Fail(val text: String?, val remoteStatus: DavStatus? = null) : Result()
    }

    private fun downloadError(status: DavStatus) = Result.Fail(when (status) {
        DavStatus.AUTH_ERROR -> "账号或应用密码不可用"
        DavStatus.NOT_FOUND -> "云端找不到附件，请刷新投递箱"
        DavStatus.RATE_LIMITED -> "下载请求过于频繁，请稍后再试"
        DavStatus.QUOTA_ERROR -> "账户空间或流量不足"
        DavStatus.SERVER_ERROR -> "服务器暂时不可用，请稍后重试"
        DavStatus.NETWORK_ERROR -> "下载中断，请检查网络后重试"
        else -> "下载失败，请重试"
    }, status)

    suspend fun download(fileId: String, onProgress: (Int) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        val file = db.fileDao().getById(fileId) ?: return@withContext Result.Fail("文件不存在")
        if (file.state == FileStates.CACHED && !file.cachePath.isNullOrEmpty()) {
            return@withContext Result.Ok(file.cachePath)
        }

        // SAF 下载目录模式：文件落在用户选择的目录，文件管理器可见
        val treeUri = downloadTreeUri()
            ?.takeIf { SafeDownloads.isPersisted(context, it) }
            ?.let { android.net.Uri.parse(it) }
        var lastPercent = -1
        fun progress(total: Long) {
            if (total > file.size) throw com.minidrop.app.core.DownloadSizeExceeded()
            val percent = (total * 100.0 / file.size.coerceAtLeast(1)).toInt()
            if (lastPercent != percent) {
                lastPercent = percent
                onProgress(percent)
            }
        }
        try {
            db.fileDao().setState(fileId, FileStates.DOWNLOADING)
            if (treeUri != null) downloadToSaf(fileId, file, treeUri, ::progress)
            else downloadToPrivate(fileId, file, ::progress)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                if (db.fileDao().getById(fileId)?.state == FileStates.DOWNLOADING)
                    db.fileDao().setState(fileId, FileStates.REMOTE)
            }
            throw e
        }
    }

    private suspend fun downloadToSaf(fileId: String, file: com.minidrop.app.data.db.FileEntity, treeUri: android.net.Uri, progress: (Long) -> Unit): Result {
        SafeDownloads.cleanupStaleParts(context, treeUri)
        var documentUri: android.net.Uri? = null
        val mime = file.mime?.takeIf { it != "application/octet-stream" }
            ?: com.minidrop.app.core.MimeTypes.fromName(file.name)
            ?: "application/octet-stream"
        return try {
            // 1) 先建临时文档（.minidrop-part）：校验通过前不以最终名示人，崩溃残留也不像完整文件
            val tempUri = SafeDownloads.createDocument(
                context, treeUri, file.name + ".minidrop-part", mime,
            ) ?: run {
                db.fileDao().setState(fileId, FileStates.FAILED)
                return Result.Fail("下载目录不可用，请到设置中重新选择")
            }
            documentUri = tempUri

            // 2) 流式写入 + 边下边算 SHA-256 + 实时字节上限
            var total = 0L
            val sink = context.contentResolver.openOutputStream(tempUri, "w")
                ?: run {
                    SafeDownloads.delete(context, tempUri)
                    db.fileDao().setState(fileId, FileStates.FAILED)
                    return Result.Fail("下载目录不可用，请到设置中重新选择")
                }
            val (result, sha) = sink.use { out ->
                dav().getToStream(RemotePaths.filePath(fileId), out) {
                    total = it
                    progress(it)
                }
            }
            if (!result.ok) {
                SafeDownloads.delete(context, tempUri)
                db.fileDao().setState(fileId, FileStates.FAILED)
                return downloadError(result.status)
            }

            // 3) 校验大小与 SHA-256，全部通过才改为最终名称
            if (total != file.size || (file.sha256 != null && file.sha256 != sha)) {
                SafeDownloads.delete(context, tempUri)
                db.fileDao().setState(fileId, FileStates.FAILED)
                return Result.Fail("文件校验失败，请重试")
            }
            val finalUri = SafeDownloads.renameDocument(context, tempUri, file.name)
            documentUri = finalUri
            withContext(NonCancellable) {
                db.fileDao().setCachePath(fileId, finalUri.toString(), FileStates.CACHED)
            }
            Result.Ok(finalUri.toString())
        } catch (_: com.minidrop.app.core.DownloadSizeExceeded) {
            documentUri?.let { SafeDownloads.delete(context, it) }
            db.fileDao().setState(fileId, FileStates.FAILED)
            Result.Fail("文件超过预期大小")
        } catch (e: CancellationException) {
            documentUri?.let { SafeDownloads.delete(context, it) }
            throw e
        } catch (_: Exception) {
            documentUri?.let { SafeDownloads.delete(context, it) }
            db.fileDao().setState(fileId, FileStates.FAILED)
            Result.Fail("下载失败，请重试")
        }
    }

    private suspend fun downloadToPrivate(fileId: String, file: com.minidrop.app.data.db.FileEntity, progress: (Long) -> Unit): Result {
        val dir = File(context.filesDir, "downloads").apply { mkdirs() }
        val part = File(dir, "$fileId.part")

        return try {
            val (result, sha) = part.outputStream().use {
                dav().getToStream(RemotePaths.filePath(fileId), it, progress)
            }
            if (!result.ok) {
                part.delete()
                db.fileDao().setState(fileId, FileStates.FAILED)
                return downloadError(result.status)
            }
            if (part.length() != file.size || (file.sha256 != null && sha != file.sha256)) {
                part.delete()
                db.fileDao().setState(fileId, FileStates.FAILED)
                return Result.Fail("文件校验失败，请重试")
            }
            val finalPath = File(dir, buildCacheName(fileId, file.name))
            if (!part.renameTo(finalPath)) {
                part.delete()
                db.fileDao().setState(fileId, FileStates.FAILED)
                return Result.Fail("下载失败，请重试")
            }
            withContext(NonCancellable) {
                db.fileDao().setCachePath(fileId, finalPath.absolutePath, FileStates.CACHED)
            }
            Result.Ok(finalPath.absolutePath)
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (_: Exception) {
            part.delete()
            db.fileDao().setState(fileId, FileStates.FAILED)
            Result.Fail("下载失败，请重试")
        }
    }

    private fun isCachePresent(cachePath: String?): Boolean {
        if (cachePath == null) return false
        return if (cachePath.startsWith("content:")) {
            SafeDownloads.exists(context, android.net.Uri.parse(cachePath))
        } else {
            File(cachePath).exists()
        }
    }

    /** cached 但文件丢失 → 回到 remote。 */
    suspend fun ensureCacheConsistency(fileId: String) {
        val file = db.fileDao().getById(fileId) ?: return
        if (file.state == FileStates.CACHED && !isCachePresent(file.cachePath)) {
            db.fileDao().setState(fileId, FileStates.REMOTE)
        }
    }

    companion object {
        fun buildCacheName(fileId: String, displayName: String): String {
            val ext = displayName.substringAfterLast('.', "")
            val safe = if (ext.isNotEmpty() && ext.length <= 10 && ext.all { it.isLetterOrDigit() }) ".$ext" else ".bin"
            return "$fileId$safe"
        }
    }
}

/** 远端维护（§12）：设置页手动触发；只扫 90 天边界及更老月份；单次 ≤ 100 条。 */
class MaintenanceService(
    private val db: MiniDropDatabase,
    private val dav: () -> WebDavClient,
    private val maxFileBytes: () -> Long,
    private val coordinator: SyncCoordinator,
) {
    suspend fun maintain(): MaintainOutcome = coordinator.mutex.withLock {
        runCore()
    }

    /** 刷新完成后的受限维护（已在刷新互斥作用域内调用，不再取锁）。 */
    suspend fun maybeRunAfterRefresh() {
        val meta = db.metaDao().get(SyncCoordinator.K_LAST_MAINTENANCE)
        val last = meta?.let {
            try {
                java.time.Instant.parse(it).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        } ?: 0L
        if (System.currentTimeMillis() - last < 7L * 24 * 3600 * 1000) return
        runCore()
    }

    private suspend fun runCore(): MaintainOutcome {
        val client = dav()
        val cutoffMonth = UlidClock.expiryMonth()
        var budget = 100
        var processed = 0
        var scanError = false
        var failed = 0
        var month = cutoffMonth

        for (i in 0 until 12) {
            if (budget <= 0) break
            val scan = try {
                coordinator.scanMonth(month)
            } catch (_: SyncException) {
                scanError = true
                break
            }
            val tombIds = scan.tombstones.map { it.id }.toHashSet()

            // 1) R∩T 收敛
            for (item in scan.items.filter { it.id in tombIds }) {
                if (budget <= 0) break
                if (coordinator.converge(month, item.id)) processed++ else failed++
                budget--
            }

            // 2) R−T 过期项：GET item → 删文件 → 删 item；损坏 JSON 只删 item（可能孤儿）
            for (item in scan.items.filter { it.id !in tombIds && UlidClock.isExpired(it.id) }) {
                if (budget <= 0) break
                budget--
                val itemPath = RemotePaths.messagePath(month, item.id)
                val (res, content) = client.getBytes(itemPath, Limits.MAX_JSON_BYTES)
                if (res.status == DavStatus.NOT_FOUND) continue
                if (!res.ok || content == null) {
                    failed++
                    continue
                }
                val parsed = MessageJson.parse(content, item.id, maxFileBytes())
                if (parsed.ok && parsed.message != null) {
                    var allDeleted = true
                    for (f in parsed.message.files) {
                        if (!client.delete(RemotePaths.filePath(f.id)).ok) allDeleted = false
                    }
                    if (!allDeleted) {
                        failed++
                        continue
                    }
                }
                if (client.delete(itemPath).ok) processed++ else failed++
            }

            month = UlidClock.previousMonth(month)
        }

        if (!scanError && failed == 0) {
            db.metaDao().upsert(
                MetaEntity(SyncCoordinator.K_LAST_MAINTENANCE, nowUtcString()),
            )
        }
        return MaintainOutcome(processed, scanError, failed)
    }
}

/** 启动恢复与本地清理（§4.3 末、§12.1）：零网络。 */
class StartupRecovery(
    private val context: Context,
    private val db: MiniDropDatabase,
) {
    suspend fun recover(): Int {
        val jobs = db.jobDao().recoverUploading(nowUtcString())
        db.fileDao().setStateBulkAllUploading(FileStates.PENDING)
        db.fileDao().recoverDownloads()
        return jobs
    }

    /** 本地清理：90 天生命周期（按 ULID 时间戳）、孤儿 .part（48h）。 */
    suspend fun localCleanup(): Int {
        val nowMs = System.currentTimeMillis()
        val cutoffMonth = UlidClock.expiryMonth(nowMs)
        var removed = 0

        for (id in db.messageDao().idsInMonthsUpTo(cutoffMonth)) {
            // Pending/retry/failed shares remain recoverable even past message retention.
            if (db.jobDao().getById(id) != null) continue
            if (UlidClock.isExpired(id, nowMs)) {
                val files = db.fileDao().getByMessage(id)
                db.messageDao().delete(id) // 外键级联 files/jobs
                for (f in files) f.cachePath?.let { p -> try { File(p).delete() } catch (_: Exception) {} }
                removed++
            }
        }

        val staging = File(context.filesDir, "staging")
        if (staging.exists()) {
            val cutoff = nowMs - 48L * 3600 * 1000
            val referenced = db.fileDao().referencedSourcePaths().map { File(it).absolutePath }.toHashSet()
            staging.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff && f.absolutePath !in referenced) {
                    try { f.delete() } catch (_: Exception) {}
                }
            }
        }
        return removed
    }
}
