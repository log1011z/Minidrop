package com.minidrop.app.sync

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.minidrop.app.core.Limits
import com.minidrop.app.core.MessageJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** 分享/文件选择共用的 staging 复制（§5.5：content:// 只能读一次，先复制再入队）。 */
object Staging {

    sealed class CopyResult {
        data class Ok(val files: List<StagedFile>) : CopyResult()
        data class TooLarge(val text: String) : CopyResult()
        data class Failed(val text: String) : CopyResult()
    }

    internal fun sizeError(name: String, maxBytes: Long): String {
        val limit = if (maxBytes >= 1024 * 1024) "${maxBytes / (1024 * 1024)} MB" else "$maxBytes B"
        return "超过单文件上限 $limit · $name"
    }

    suspend fun fromText(context: Context, text: String, maxBytes: Long): CopyResult = withContext(Dispatchers.IO) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > maxBytes) return@withContext CopyResult.TooLarge("文字大小已超过单文件上限")
        val folder = File(context.filesDir, "staging")
        val file = File(folder, java.util.UUID.randomUUID().toString())
        try {
            folder.mkdirs()
            file.writeBytes(bytes)
            val time = java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", java.util.Locale.ROOT))
            CopyResult.Ok(listOf(StagedFile(file, "文字-$time.txt")))
        } catch (_: java.io.IOException) {
            file.delete()
            CopyResult.Failed("无法创建文本附件，已保留原文")
        }
    }

    /**
     * 把选中的 content:// 全部复制到 filesDir/staging/<uuid>；
     * 任一失败/超限即清除已复制文件并返回失败，绝不产生半条消息。
     */
    suspend fun copyAll(
        context: Context,
        uris: List<Uri>,
        maxBytes: Long,
        isCancelled: () -> Boolean = { false },
        onProgress: (index: Int, total: Int, percent: Int?) -> Unit,
    ): CopyResult {
        if (uris.size > Limits.MAX_FILES) return CopyResult.Failed("一次最多 ${Limits.MAX_FILES} 个文件")
        val staged = ArrayList<StagedFile>(uris.size)
        var completed = false
        var target: File? = null
        var currentName: String? = null
        try {
            val result = withContext(Dispatchers.IO) {
                val stagingDir = File(context.filesDir, "staging").apply { mkdirs() }
                for ((index, uri) in uris.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (isCancelled()) throw CancellationException("Share cancelled")
                    val displayName = queryDisplayName(context, uri)?.takeIf { it.isNotBlank() }
                        ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                        ?: "file-${index + 1}"
                    currentName = displayName
                    if (!MessageJson.isValidFileName(displayName)) {
                        return@withContext CopyResult.Failed("请修改文件名后重试 · $displayName")
                    }
                    val size = querySize(context, uri)
                    if (size != null && size > maxBytes) {
                        return@withContext CopyResult.TooLarge(sizeError(displayName, maxBytes))
                    }
                    val knownSize = size?.takeIf { it > 0 }
                    withContext(Dispatchers.Main) { onProgress(index, uris.size, knownSize?.let { 0 }) }
                    val output = File(stagingDir, java.util.UUID.randomUUID().toString())
                    target = output
                    val input = context.contentResolver.openInputStream(uri)
                        ?: return@withContext CopyResult.Failed("无法读取 · $displayName")
                    input.use {
                        output.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            var reportedAt = android.os.SystemClock.elapsedRealtime()
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (isCancelled()) throw CancellationException("Share cancelled")
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                total += n
                                if (total > maxBytes) {
                                    return@withContext CopyResult.TooLarge(sizeError(displayName, maxBytes))
                                }
                                out.write(buf, 0, n)
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (knownSize != null && now - reportedAt >= 100) {
                                    val percent = (100.0 * total / knownSize).toInt().coerceAtMost(100)
                                    withContext(Dispatchers.Main) { onProgress(index, uris.size, percent) }
                                    reportedAt = now
                                }
                            }
                        }
                    }
                    staged.add(StagedFile(output, displayName))
                    target = null
                }
                CopyResult.Ok(staged)
            }
            completed = result is CopyResult.Ok
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return CopyResult.Failed(currentName?.let { "无法读取 · $it" } ?: "接收失败，请确认来源应用允许读取文件")
        } finally {
            if (!completed) {
                target?.delete()
                cleanup(staged)
            }
        }
    }

    fun cleanup(staged: List<StagedFile>) {
        staged.forEach { try { it.file.delete() } catch (_: Exception) {} }
    }

    fun queryDisplayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
        }
    } catch (_: Exception) {
        null
    }

    fun querySize(context: Context, uri: Uri): Long? = try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst() && idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
        }
    } catch (_: Exception) {
        null
    }
}
