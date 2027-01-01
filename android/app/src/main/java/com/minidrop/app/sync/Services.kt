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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    suspend fun enqueueFiles(files: List<StagedFile>, text: String?, versionOf: String? = null): SendResult {
        awaitReady()
        if (files.isEmpty()) return SendResult.Fail("没有文件")
        if (versionOf != null && files.size != 1) return SendResult.Fail("回传新版只能选择一个文件")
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
        return enqueue(text?.takeIf { it.isNotBlank() }, files, versionOf)
    }

    private suspend fun enqueue(text: String?, files: List<StagedFile>, versionOf: String? = null): SendResult {
        awaitReady()
        val id = Ulid.newUlid()
        val month = UlidClock.monthOf(id)
        val now = nowUtcString()
        val bytesTotal = files.sumOf { it.file.length() }
        val devId = deviceId()
        val devName = deviceName()

        val result = db.withTransaction {
            var root: String? = null
            var number = 1
            if (versionOf != null) {
                val history = db.fileDao().versions(versionOf)
                val source = history.firstOrNull { it.file.fileId == versionOf }
                    ?: return@withTransaction SendResult.Fail("原文件已删除或过期")
                if (source.jobState != null) return@withTransaction SendResult.Fail("请先完成原文件的投递")
                if (history.first().file.versionNumber == Int.MAX_VALUE) return@withTransaction SendResult.Fail("版本号已达上限")
                root = source.file.versionRoot ?: source.file.fileId
                number = history.first().file.versionNumber + 1
            }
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
                        state = FileStates.PENDING, versionRoot = root, versionNumber = number,
                        chunkSize = if (f.file.length() > Limits.CHUNK_SIZE) Limits.CHUNK_SIZE else 0,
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
            SendResult.Ok(id)
        }
        if (result is SendResult.Ok) trigger()
        return result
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
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                db.fileDao().setStateBulk(messageId, FileStates.UPLOADING, FileStates.PENDING)
                db.jobDao().setState(messageId, JobStates.QUEUED, job.attempts, null, null, null, nowUtcString())
            }
            throw e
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

        var completed = files.sumOf { if (it.state == FileStates.UPLOADED) it.size else it.uploadedBytes }
        if (completed != job.bytesDone) db.jobDao().setProgress(job.messageId, completed, nowUtcString())
        for (file in files) {
            if (file.state == FileStates.UPLOADED) continue

            if (!checkSource(file)) return
            val f = File(file.sourcePath!!)

            db.fileDao().setState(file.fileId, FileStates.UPLOADING)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var lastUpdate = -250L
            java.security.DigestInputStream(f.inputStream(), digest).use { input ->
                var offset = file.uploadedBytes
                if (offset > 0) {
                    // 整文件摘要要包含已传前缀，只在本机读取，不重复 PUT。
                    var remaining = offset
                    val buffer = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (n < 0) throw java.io.EOFException()
                        remaining -= n
                    }
                }
                do {
                    val length = if (file.chunkSize == 0) file.size else minOf(file.chunkSize.toLong(), file.size - offset)
                    val path = RemotePaths.partPath(file.fileId, offset, file.chunkSize)
                    val put = client.putFile(path, input, length) { pos ->
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (pos < length && now - lastUpdate >= 250) {
                            db.jobDao().setInFlightProgress(job.messageId, completed + pos)
                            lastUpdate = now
                        }
                    }
                    if (!put.ok) {
                        db.fileDao().setState(file.fileId, FileStates.PENDING)
                        db.jobDao().setProgress(job.messageId, completed, nowUtcString())
                        classifyFailure(job, put, "上传失败，请稍后重试")
                        return
                    }
                    offset += length
                    completed += length
                    if (offset < file.size) db.fileDao().saveCheckpoint(file.fileId, offset)
                    else db.fileDao().setUploaded(file.fileId, digest.digest().joinToString("") { "%02x".format(it) })
                    db.jobDao().setProgress(job.messageId, completed, nowUtcString())
                } while (offset < file.size)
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
                MessageJson.DraftFile(it.fileId, it.name, it.size, it.mime, it.sha256, it.versionRoot, it.versionNumber, it.chunkSize)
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
        for (f in fileRows) for (path in RemotePaths.fileParts(f.fileId, f.size, f.chunkSize)) {
            val del = client.delete(path)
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
        DavStatus.NETWORK_ERROR -> "下载中断，重试可继续下载"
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
        val dir = File(context.filesDir, "downloads").apply { mkdirs() }
        val part = partialFile(context, fileId).apply { parentFile?.mkdirs() }
        try {
            db.fileDao().setState(fileId, FileStates.DOWNLOADING)
            val error = fetchCopy(file, part, progressReporter(file, onProgress))
            if (error != null) {
                db.fileDao().setState(fileId, FileStates.FAILED)
                return@withContext error
            }
            withContext(NonCancellable) {
                val path: String
                var modified: Long? = null
                if (treeUri != null) {
                    val uri = SafeDownloads.saveFile(context, treeUri, part, file.name, file.mime)
                    path = uri.toString()
                    modified = SafeDownloads.lastModified(context, uri)
                    part.delete()
                } else {
                    val target = File(dir, buildCacheName(fileId, file.name))
                    if (!part.renameTo(target)) throw java.io.IOException("rename failed")
                    path = target.absolutePath
                }
                db.fileDao().setCachePath(fileId, path, FileStates.CACHED, modified)
                Result.Ok(path)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                if (db.fileDao().getById(fileId)?.state == FileStates.DOWNLOADING)
                    db.fileDao().setState(fileId, FileStates.REMOTE)
            }
            throw e
        } catch (_: Exception) {
            db.fileDao().setState(fileId, FileStates.FAILED)
            Result.Fail(if (treeUri != null) "下载目录不可用，请到设置中重新选择" else "下载失败，请重试")
        } finally {
            if (part.length() == 0L) part.delete()
        }
    }

    private fun progressReporter(file: FileEntity, onProgress: (Int) -> Unit): (Long) -> Unit {
        var lastPercent = -1
        return { total ->
            val percent = (total * 100.0 / file.size.coerceAtLeast(1)).toInt()
            if (lastPercent != percent) {
                lastPercent = percent
                onProgress(percent)
            }
        }
    }

    // 本地下载件可被其他应用编辑。恢复时重新读取云端原件，独立暂存后再投递。
    suspend fun restoreVersion(
        fileId: String, send: SendService, maxBytes: Long, onProgress: (Int) -> Unit = {},
    ): SendResult = withContext(Dispatchers.IO) {
        val file = db.fileDao().getById(fileId) ?: return@withContext SendResult.Fail("文件已删除或过期")
        if (file.size > maxBytes) return@withContext SendResult.Fail(Staging.sizeError(file.name, maxBytes))
        val dir = File(context.filesDir, "staging").apply { mkdirs() }
        val target = File(dir, java.util.UUID.randomUUID().toString())
        var queued = false
        try {
            val error = fetchCopy(file, target, progressReporter(file, onProgress))
            if (error != null) return@withContext SendResult.Fail(error.text ?: "下载失败，请重试")
            withContext(NonCancellable) {
                val result = send.enqueueFiles(listOf(StagedFile(target, file.name)), "从 v${file.versionNumber} 恢复", fileId)
                queued = result is SendResult.Ok
                result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SendResult.Fail("恢复失败，请重试")
        } finally {
            if (!queued) target.delete()
        }
    }

    private suspend fun fetchCopy(file: FileEntity, target: File, progress: (Long) -> Unit): Result.Fail? {
        val client = dav()
        java.io.RandomAccessFile(target, "rw").use { output ->
            if (output.length() > file.size) output.setLength(0)
            output.seek(output.length())
            if (output.filePointer > 0) progress(output.filePointer)
            while (output.filePointer < file.size || file.size == 0L) {
                val start = if (file.chunkSize == 0) 0L else output.filePointer / file.chunkSize * file.chunkSize
                val size = if (file.chunkSize == 0) file.size else minOf(file.chunkSize.toLong(), file.size - start)
                val path = RemotePaths.partPath(file.fileId, start, file.chunkSize)
                val result = client.getToStream(path, output, start, size, progress)
                if (!result.ok) {
                    if (result.status == DavStatus.PROTOCOL_ERROR || result.httpCode == 416) output.setLength(start)
                    return downloadError(result.status)
                }
                if (file.size == 0L) break
            }
        }
        if (target.length() != file.size || (file.sha256 != null && sha256(target) != file.sha256)) {
            target.delete()
            return Result.Fail("文件校验失败，请重试")
        }
        return null
    }

    private suspend fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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
        fun partialFile(context: Context, fileId: String) = File(context.filesDir, "staging/download-$fileId.part")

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
                    for (f in parsed.message.files) for (path in RemotePaths.fileParts(f.id, f.size, f.chunkSize)) {
                        if (!client.delete(path).ok) allDeleted = false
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
