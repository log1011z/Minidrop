package com.minidrop.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.minidrop.app.MiniDropApp
import com.minidrop.app.core.RemotePaths
import com.minidrop.app.data.AppTheme
import com.minidrop.app.sync.SafeDownloads
import com.minidrop.app.webdav.DavStatus
import com.minidrop.app.webdav.WebDavClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as MiniDropApp
        enableEdgeToEdge()
        setContent {
            var ready by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { app.awaitReady(); ready = true }
            if (ready) SettingsScreen(app) { finish() }
        }
    }
}

@Composable
private fun SettingsSection(icon: ImageVector, title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(31.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center) {
                    Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                }
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 10.dp))
            }
            content()
        }
    }
}

@Composable
private fun SettingsToggle(title: String, detail: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, change).heightIn(min = 54.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun SettingsScreen(app: MiniDropApp, onFinish: () -> Unit) {
    var theme by rememberSaveable { mutableStateOf(app.settingsSnapshot.theme) }
    MiniDropTheme(theme.isDark()) {
        SettingsForm(app, theme, { theme = it }, onFinish)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsForm(app: MiniDropApp, theme: AppTheme, onTheme: (AppTheme) -> Unit, onFinish: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var page by rememberSaveable { mutableIntStateOf(0) }
    val scroll = rememberScrollState()
    LaunchedEffect(page) { scroll.scrollTo(0) }
    val original = remember { app.settingsSnapshot }
    val originalPassword = remember { app.passwordSnapshot.orEmpty() }
    var rootUrl by rememberSaveable { mutableStateOf(original.rootUrl) }
    var account by rememberSaveable { mutableStateOf(original.account) }
    var password by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var deviceName by rememberSaveable { mutableStateOf(original.deviceName) }
    var maxFileMb by rememberSaveable { mutableStateOf((original.maxFileBytes / (1024 * 1024)).toString()) }
    var downloadTree by rememberSaveable { mutableStateOf(original.downloadTreeUri) }
    var useSystemProxy by rememberSaveable { mutableStateOf(original.useSystemProxy) }
    var autoSendPhotos by rememberSaveable { mutableStateOf(original.autoSendPhotos) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var confirmSwitch by remember { mutableStateOf(false) }
    var confirmCleanup by remember { mutableStateOf(false) }
    val server = remember(rootUrl) { directoryUrl(rootUrl) }
    val previous = remember { directoryUrl(original.rootUrl) }
    val normalized = server?.toString() ?: rootUrl.trim()
    val datasetChanged = account.trim() != original.account || server != previous
    val switching = original.isConfigured && datasetChanged
    val reusePassword = server != null && previous != null && server.host == previous.host &&
        server.port == previous.port && account.trim() == original.account && originalPassword.isNotEmpty()
    val credential = if (password.isEmpty() && reusePassword) originalPassword else password
    val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) downloadTree = uri.toString()
    }

    fun fail(message: String) { status = message; error = true }
    fun runAction(message: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = false
        status = message
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { fail("操作失败，请检查连接或目录权限") }
            finally { busy = false }
        }
    }

    fun save() = runAction("正在保存…") {
        val mb = maxFileMb.toLongOrNull()
        if (mb == null || mb !in 1L..Long.MAX_VALUE / (1024 * 1024)) {
            page = 1
            return@runAction fail("请填写有效的单文件上限")
        }
        if (deviceName.isBlank()) {
            page = 1
            return@runAction fail("请填写设备名称")
        }
        val connectionChanged = datasetChanged || credential != originalPassword
        if (connectionChanged) {
            status = "正在测试连接…"
            testConnection(normalized, account.trim(), credential, useSystemProxy)?.let {
                page = 0
                return@runAction fail(it)
            }
        }
        suspend fun persist() {
            if (downloadTree != original.downloadTreeUri) {
                downloadTree?.let {
                    context.contentResolver.takePersistableUriPermission(Uri.parse(it),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            }
            app.settings.save(normalized, account.trim(), deviceName.trim(), mb * 1024 * 1024,
                original.notifyOnSend, downloadTree, password.takeIf { it.isNotBlank() }, theme,
                useSystemProxy = useSystemProxy, autoSendPhotos = autoSendPhotos)
        }
        if (switching) {
            if (!app.switchDataset { persist() }) return@runAction fail("请等待同步和传输完成后再切换账号")
        } else {
            persist()
            if (connectionChanged) app.refreshCredentials()
        }
        onFinish()
    }

    BackHandler(enabled = busy) { }
    Scaffold(
        containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.fillMaxSize().miniDropBackground()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .wrapContentWidth().widthIn(max = 680.dp).imePadding(),
        topBar = {
            Column(Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).padding(horizontal = 9.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ToolbarButton(Icons.AutoMirrored.Filled.ArrowBack, "返回", !busy, onFinish)
                    Text("设置", Modifier.padding(start = 6.dp), fontWeight = FontWeight.Bold, fontSize = 24.sp)
                }
                val tabs = if (LocalDensity.current.fontScale > 1.3f) listOf("连接", "偏好", "维护")
                    else listOf("连接", "偏好设置", "数据维护")
                MiniDropTabs(tabs, page, enabled = !busy) {
                    if (it != page) {
                        focus.clearFocus()
                        reveal = false
                        status = ""
                        page = it
                    }
                }
            }
        },
        bottomBar = {
            Surface(Modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 9.dp),
                shape = MaterialTheme.shapes.large, shadowElevation = 3.dp) {
                Column(Modifier.fillMaxWidth()) {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (status.isNotBlank()) Text(status, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    Row(Modifier.fillMaxWidth().padding(7.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (page == 0) OutlinedButton(
                            enabled = !busy, shape = RoundedCornerShape(14.dp), modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            onClick = {
                                runAction("正在测试连接…") {
                                    val problem = testConnection(normalized, account.trim(), credential, useSystemProxy)
                                    if (problem == null) status = "连接成功" else fail(problem)
                                }
                            },
                        ) { Text("测试连接") }
                        else OutlinedButton(onClick = onFinish, enabled = !busy,
                            shape = RoundedCornerShape(14.dp), modifier = Modifier.weight(1f).heightIn(min = 44.dp)) { Text("取消") }
                        Button(enabled = !busy, shape = RoundedCornerShape(14.dp), modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                            onClick = { if (switching) confirmSwitch = true else save() }) { Text("保存") }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(scroll).padding(horizontal = 14.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (page == 0) SettingsSection(Icons.Filled.CloudQueue, "WebDAV 连接") {
                Text("在需要同步的设备上使用同一个 HTTPS 目录。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(rootUrl, { rootUrl = it.trim(); status = "" }, label = { Text("服务器地址") },
                    modifier = Modifier.fillMaxWidth(), maxLines = 3, enabled = !busy,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next))
                OutlinedTextField(account, { account = it; status = "" }, label = { Text("账号") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next))
                OutlinedTextField(password, { password = it; status = "" },
                    label = { Text(if (reusePassword && password.isEmpty()) "应用密码（已保存）" else "应用密码") },
                    placeholder = { if (reusePassword) Text("留空保持不变") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { reveal = !reveal }, enabled = !busy) {
                            Icon(if (reveal) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                if (reveal) "隐藏应用密码" else "显示应用密码")
                        }
                    })
                Text("坚果云用户可在网页版的「安全选项」中生成应用密码。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                SettingsToggle("使用系统代理", if (useSystemProxy) "WebDAV 使用系统的代理设置" else "直接连接 WebDAV",
                    useSystemProxy, !busy) { useSystemProxy = it }
            }
            if (page == 1) SettingsSection(Icons.Filled.Palette, "外观") {
                if (LocalDensity.current.fontScale > 1.3f) Column(Modifier.selectableGroup()) {
                    AppTheme.entries.forEach { choice ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = choice == theme, enabled = !busy, role = Role.RadioButton,
                            onClick = { onTheme(choice) },
                        ), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = choice == theme, onClick = null, enabled = !busy)
                            Text(choice.label, modifier = Modifier.padding(start = 12.dp))
                        }
                    }
                } else MiniDropTabs(AppTheme.entries.map { it.label }, theme.ordinal, enabled = !busy,
                    inset = 0.dp) { onTheme(AppTheme.entries[it]) }
            }
            if (page == 1) SettingsSection(Icons.Filled.FolderOpen, "设备与文件") {
                OutlinedTextField(deviceName, { deviceName = it.take(32) }, label = { Text("设备名称") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy)
                OutlinedTextField(maxFileMb, { maxFileMb = it.filter(Char::isDigit) },
                    label = { Text("单文件上限 (MB)") }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    enabled = !busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("下载目录", style = MaterialTheme.typography.bodyMedium)
                        Text(downloadTree?.let { SafeDownloads.treeDisplayName(it) ?: "已选择目录" } ?: "应用私有目录",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { pickTree.launch(null) }, enabled = !busy) { Text("选择目录") }
                }
                if (downloadTree != null) TextButton(onClick = { downloadTree = null }, enabled = !busy) { Text("恢复应用私有目录") }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingsToggle("拍照后自动发送", if (autoSendPhotos) "只发送刚拍的照片，保留现有草稿" else "拍照后先添加到草稿，可继续拍摄",
                    autoSendPhotos, !busy) { autoSendPhotos = it }
            }
            if (page == 2) SettingsSection(Icons.Filled.Storage, "数据维护") {
                Text("远端投递和附件保留 90 天，收藏也会到期。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!original.isConfigured || datasetChanged) Text("请先保存 WebDAV 连接，再清理远端记录。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(enabled = !busy && original.isConfigured && !datasetChanged,
                    onClick = { confirmCleanup = true }) { Text("清理过期投递") }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("清除连续读取失败的标记，下次刷新时重新尝试。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(enabled = !busy, onClick = {
                    runAction("正在重置…") {
                        app.db.rejectedDao().clearQuarantine()
                        status = "已清除失败标记，下次刷新时将重试"
                    }
                }) { Text("重试异常记录") }
            }
        }
    }

    if (confirmSwitch || confirmCleanup) {
        fun dismiss() { confirmSwitch = false; confirmCleanup = false }
        AlertDialog(onDismissRequest = ::dismiss,
            title = { Text(if (confirmSwitch) "切换到新的投递箱？" else "清理过期投递？") },
            text = {
                Column {
                    Text(account.trim(), fontWeight = FontWeight.SemiBold)
                    Text(normalized, style = MaterialTheme.typography.bodySmall)
                    Text(if (confirmSwitch) "将清空本机投递记录、待发送队列、收藏和同步进度。原始文件和原账号的远端记录会保留。"
                         else "清理此账号中已满 90 天的远端投递和附件，包括收藏。此操作无法撤销。",
                         modifier = Modifier.padding(top = 12.dp))
                }
            },
            dismissButton = { TextButton(onClick = ::dismiss) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    if (confirmSwitch) save()
                    else runAction("正在清理…") {
                        val result = app.maintenance.maintain()
                        when {
                            result.scanError -> fail("已清理 ${result.processed} 条，扫描中断，请重试")
                            result.failed > 0 -> fail("已清理 ${result.processed} 条，${result.failed} 条失败，请重试")
                            else -> status = "已清理 ${result.processed} 条远端记录"
                        }
                    }
                    dismiss()
                }) { Text(if (confirmSwitch) "切换并保存" else "清理", color = MaterialTheme.colorScheme.error) }
            })
    }
}

internal fun directoryUrl(url: String) = (url.trim().trimEnd('/') + "/").toHttpUrlOrNull()?.takeIf {
    it.isHttps && it.query == null && it.fragment == null && it.username.isEmpty() && it.password.isEmpty()
}

private suspend fun testConnection(url: String, account: String, password: String, useSystemProxy: Boolean): String? {
    if (directoryUrl(url) == null) return "请填写有效的 HTTPS 目录地址"
    if (account.isBlank() || password.isBlank()) return "请填写账号和应用密码"
    val client = WebDavClient(url, account, { password }, timeoutSeconds = 15, useSystemProxy = useSystemProxy)
    val (response, _) = client.propfindDir("")
    if (response.status == DavStatus.AUTH_ERROR) return "账号或应用密码不可用"
    if (!response.ok && response.status != DavStatus.NOT_FOUND) return "服务不可达，请检查地址和网络"
    if (response.status == DavStatus.NOT_FOUND && !client.mkCol("").ok) return "无法创建根目录，请检查写入权限"
    for (dir in listOf(RemotePaths.ITEMS_ROOT, RemotePaths.TOMBSTONES_ROOT, RemotePaths.FILES_ROOT)) {
        val mk = client.mkCol(dir)
        if (!mk.ok && mk.httpCode != 405) return "无法创建目录 $dir"
    }
    return null
}
