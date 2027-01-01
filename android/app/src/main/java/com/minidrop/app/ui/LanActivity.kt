package com.minidrop.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.minidrop.app.MiniDropApp
import com.minidrop.app.core.MimeTypes
import com.minidrop.app.data.MiniDropSettings
import com.minidrop.app.sync.*
import kotlinx.coroutines.*
import java.io.IOException

class LanActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val app = application as MiniDropApp
        setContent {
            MiniDropTheme {
                LanScreen(app.settingsSnapshot, ::finish)
            }
        }
    }
}

@Composable
internal fun LanScreen(
    settings: MiniDropSettings,
    onFinish: () -> Unit,
    networks: () -> List<LanAdapter> = { LanTransfer.adapters() },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var adapters by remember { mutableStateOf(emptyList<LanAdapter>()) }
    var selected by remember { mutableStateOf<LanAdapter?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var server by remember { mutableStateOf<LanTransfer?>(null) }
    var status by remember { mutableStateOf("正在获取网络地址…") }
    var adding by remember { mutableStateOf(false) }
    val shared = remember { mutableStateMapOf<Int, StagedFile>() }
    val inbox = remember { mutableStateListOf<LanReceipt>() }
    var nextId by remember { mutableIntStateOf(0) }

    LaunchedEffect(generation) {
        adapters = withContext(Dispatchers.IO) {
            try { networks() } catch (_: IOException) { emptyList() }
        }
        if (selected !in adapters) selected = adapters.firstOrNull()
        if (selected == null) status = "未找到局域网，请连接 Wi-Fi 或热点再刷新"
    }
    LaunchedEffect(selected, generation) {
        val address = selected?.address ?: return@LaunchedEffect
        val ui = this
        var active: LanTransfer? = null
        try {
            withContext(Dispatchers.IO) {
                LanTransfer(context, address, settings.maxFileBytes, settings.downloadTreeUri,
                    status = { text -> ui.launch { status = text } },
                    received = { item -> ui.launch { inbox.add(0, item) } },
                ).use { session ->
                    withContext(Dispatchers.Main.immediate) {
                        shared.forEach { (id, file) -> session.share(id, file) }
                        active = session
                        server = session
                        status = "等待连接"
                    }
                    awaitCancellation()
                }
            }
        } catch (_: IOException) {
            status = "无法使用此网络，请更换网络或刷新地址"
        } catch (_: SecurityException) {
            status = "请允许 MiniDrop 访问本地网络"
        } finally {
            if (server === active) server = null
        }
    }
    DisposableEffect(Unit) {
        onDispose { Staging.cleanup(shared.values.toList()) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            adding = true
            try {
                when (val result = Staging.copyAll(context, uris, settings.maxFileBytes) { index, total, percent ->
                    status = "正在添加 ${index + 1}/$total" + (percent?.let { " · $it%" } ?: "")
                }) {
                    is Staging.CopyResult.Ok -> {
                        result.files.forEach { file ->
                            val id = ++nextId
                            shared[id] = file
                            server?.share(id, file)
                        }
                        status = "已添加 ${result.files.size} 个文件，对方刷新网页即可下载"
                    }
                    is Staging.CopyResult.Failed -> status = result.text
                    is Staging.CopyResult.TooLarge -> status = result.text
                }
            } finally { adding = false }
        }
    }

    fun useFile(item: LanReceipt, share: Boolean) {
        val type = MimeTypes.fromName(item.name) ?: "application/octet-stream"
        val intent = if (share) {
            val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, item.uri)
                .apply { clipData = ClipData.newRawUri(item.name, item.uri) }
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Intent.createChooser(send, "分享文件")
        } else Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, type)
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: android.content.ActivityNotFoundException) { status = "没有可打开该文件的应用" }
    }

    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().miniDropBackground().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolbarButton(Icons.AutoMirrored.Filled.ArrowBack, "结束直传", onClick = onFinish)
            Text("局域网直传", Modifier.padding(start = 9.dp).weight(1f), fontWeight = FontWeight.Bold,
                color = colors.onSurface, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ToolbarButton(Icons.Filled.Refresh, "重新获取网络地址") { generation++ }
        }
        Column(Modifier.widthIn(max = 580.dp).fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (adapters.size > 1) {
                        var show by remember { mutableStateOf(false) }
                        Box {
                            TextButton(onClick = { show = true }) {
                                Text(selected?.address?.hostAddress.orEmpty())
                                Icon(Icons.Filled.ArrowDropDown, "切换网络")
                            }
                            DropdownMenu(show, { show = false }) {
                                adapters.forEach { adapter ->
                                    DropdownMenuItem(text = { Text("${adapter.name}  ·  ${adapter.address.hostAddress}") },
                                        onClick = { selected = adapter; show = false })
                                }
                            }
                        }
                    }
                    val url = server?.url
                    if (url != null) {
                        Text("扫码或在浏览器打开", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        val bitmap = remember(url) {
                            val code = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 400, 400)
                            val pixels = IntArray(400 * 400) { if (code[it % 400, it / 400]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
                            Bitmap.createBitmap(pixels, 400, 400, Bitmap.Config.ARGB_8888).asImageBitmap()
                        }
                        Image(bitmap, "直传二维码", Modifier.padding(vertical = 10.dp).size(155.dp)
                            .background(Color.White, RoundedCornerShape(12.dp)).padding(4.dp), filterQuality = FilterQuality.None)
                        Text(url, color = colors.primary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        FilledTonalButton(onClick = {
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("MiniDrop", url))
                            status = "已复制临时地址"
                        }, modifier = Modifier.padding(top = 6.dp)) { Text("复制临时地址") }
                    } else {
                        Icon(Icons.Filled.WifiOff, null, Modifier.size(30.dp), tint = colors.onSurfaceVariant)
                        Text(status, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Text("仅在可信网络使用，退出后地址失效。校园网若隔离设备，请改连同一个手机热点。",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
            Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("共享给对方", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = server != null && !adding) {
                            Text(if (adding) "正在添加" else "添加文件")
                        }
                    }
                    if (shared.isEmpty()) Text("添加后，对方刷新网页即可下载。", style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                    shared.forEach { (id, file) ->
                        LanFileRow(file.displayName, file.file.length()) {
                            IconButton(onClick = {
                                server?.remove(id)
                                shared.remove(id)
                                file.file.delete()
                                status = "已取消共享"
                            }) { Icon(Icons.Filled.Close, "移除 ${file.displayName}") }
                        }
                    }
                }
            }
            Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("本次接收", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    val hasFolder = remember(settings.downloadTreeUri) { SafeDownloads.isPersisted(context, settings.downloadTreeUri) }
                    val hint = when {
                        hasFolder -> "文件将保存到已选择的下载目录。"
                        Build.VERSION.SDK_INT >= 29 -> "文件将保存到“下载 / MiniDrop”。"
                        else -> "文件保存在应用内，退出前可点分享另存。"
                    }
                    Text(hint, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    inbox.forEach { item ->
                        LanFileRow(item.name, item.size) {
                            TextButton(onClick = { useFile(item, false) }) { Text("打开") }
                            IconButton(onClick = { useFile(item, true) }) { Icon(Icons.Outlined.IosShare, "分享 ${item.name}") }
                        }
                    }
                }
            }
        }
        Row(Modifier.padding(start = 19.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (server == null) "直传未开启" else status, Modifier.weight(1f), maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            TextButton(onClick = onFinish) { Text("结束直传") }
        }
    }
}

@Composable
private fun LanFileRow(name: String, size: Long, actions: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(formatFileSize(size), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        actions()
    }
}
