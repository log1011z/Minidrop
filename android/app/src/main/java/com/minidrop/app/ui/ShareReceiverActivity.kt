package com.minidrop.app.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.minidrop.app.MiniDropApp
import com.minidrop.app.core.Limits
import com.minidrop.app.sync.Staging
import com.minidrop.app.sync.SendResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/**
 * 分享接收（§10.3）：SEND / SEND_MULTIPLE。
 * content:// 可能只允许读取一次 → 先全部复制到 filesDir/staging/<uuid>，
 * 全部成功后原子入队；任一失败都不创建半条消息。复制期间显示进度与取消。
 */
class ShareReceiverActivity : ComponentActivity() {

    private var progress by mutableStateOf<Float?>(null)
    private var progressText by mutableStateOf("正在接收分享…")
    private var committing by mutableStateOf(false)
    @Volatile
    private var cancelled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as MiniDropApp

        val payload = SharePayload.from(intent)
        val text = payload.text
        val uris = payload.uris

        if (uris.isEmpty() && text.isNullOrBlank()) {
            toast("分享内容为空或无法读取")
            finish()
            return
        }
        val asFile = text?.let(::textTooLong) == true
        if (uris.size > Limits.MAX_FILES || asFile && uris.size == Limits.MAX_FILES) {
            toast("一次最多 ${Limits.MAX_FILES} 个文件")
            finish()
            return
        }

        var ask by mutableStateOf(asFile)
        val confirm = {
            if (ask) {
                ask = false
                receive(app, payload, asFile = true)
            }
        }
        setContent {
            MiniDropTheme {
                ShareProgress(progressText, progress, committing, onConvert = confirm.takeIf { ask }) {
                    cancelled = true
                    finish()
                }
            }
        }
        if (!asFile) receive(app, payload, asFile = false)
    }

    private fun receive(app: MiniDropApp, payload: SharePayload, asFile: Boolean) {
        val (text, uris) = payload
        lifecycleScope.launch {
            var staged = emptyList<com.minidrop.app.sync.StagedFile>()
            var enqueued = false
            try {
                app.awaitReady()
                if (uris.isNotEmpty()) {
                    when (val copied = Staging.copyAll(app, uris, app.settingsSnapshot.maxFileBytes,
                        isCancelled = { cancelled },
                    ) { index, total, percent ->
                        progressText = "正在接收第 ${index + 1} 个文件，共 $total 个" + (percent?.let { " · $it%" } ?: "")
                        progress = percent?.let { (index + it / 100f) / total }
                    }) {
                        is Staging.CopyResult.Ok -> staged = copied.files
                        is Staging.CopyResult.TooLarge -> { toast(copied.text); return@launch }
                        is Staging.CopyResult.Failed -> { toast(copied.text); return@launch }
                    }
                }

                if (cancelled) return@launch
                committing = true
                progress = null
                progressText = "正在加入发送队列…"
                // Once committing starts, cancellation must not delete files owned by a queued job.
                val result = withContext(NonCancellable) {
                    val send = when {
                        asFile -> app.send.enqueueTextFile(requireNotNull(text), staged)
                        staged.isEmpty() -> app.send.enqueueText(text.orEmpty())
                        else -> app.send.enqueueFiles(staged, text)
                    }
                    enqueued = send is SendResult.Ok
                    send
                }
                when (result) {
                    is SendResult.Ok -> {
                        toast(getString(if (app.settingsSnapshot.isConfigured) com.minidrop.app.R.string.joined_minidrop
                            else com.minidrop.app.R.string.queued_offline))
                    }
                    is SendResult.Fail -> toast(result.text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast("接收文件失败")
            } finally {
                if (!enqueued) Staging.cleanup(staged)
                finish()
            }
        }
    }

    private fun toast(text: String) {
        runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

}

@Composable
internal fun ShareProgress(
    status: String, progress: Float?, committing: Boolean,
    onConvert: (() -> Unit)? = null, onCancel: () -> Unit,
) {
    BackHandler { if (!committing) onCancel() }
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.padding(22.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.UploadFile, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text("分享到 MiniDrop", style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 10.dp))
                }
                Text(if (onConvert == null) status else "文字超过 100 KiB。转为 TXT 附件可保留原文和换行。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
                if (onConvert == null) {
                    if (progress == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                }
                Row(Modifier.align(Alignment.End).padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onCancel, enabled = !committing) { Text(if (onConvert == null) "取消分享" else "取消") }
                    if (onConvert != null) Button(onClick = onConvert, shape = RoundedCornerShape(8.dp)) { Text("转为 TXT 并发送") }
                }
            }
        }
    }
}
