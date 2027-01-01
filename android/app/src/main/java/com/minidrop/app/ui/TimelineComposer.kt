package com.minidrop.app.ui

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloseFullscreen
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.minidrop.app.R
import com.minidrop.app.core.Limits
import androidx.core.content.FileProvider
import java.io.File

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TimelineComposer(
    vm: TimelineViewModel, state: TimelineUiState, picking: String?, onPickFiles: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val input = vm.input.text
    val tooLong = remember(input) { textTooLong(input.toString()) }
    val canSend = !state.sending && !tooLong && (input.isNotBlank() || state.attachments.isNotEmpty())
    var expanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }
    val photos = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(Limits.MAX_FILES), vm::onFilesPicked,
    )
    val context = LocalContext.current
    var pendingPhoto by rememberSaveable { mutableStateOf<File?>(null) }
    var sendAfterCapture by rememberSaveable { mutableStateOf(false) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val photo = pendingPhoto ?: return@rememberLauncherForActivityResult
        pendingPhoto = null
        if (saved) vm.addPhoto(photo, sendAfterCapture) else photo.delete()
    }
    fun takePhoto() {
        val file = vm.preparePhoto() ?: return
        pendingPhoto = file
        sendAfterCapture = state.autoSendPhotos
        try {
            camera.launch(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file))
            return
        } catch (_: ActivityNotFoundException) {
            vm.cameraUnavailable(file)
        } catch (_: SecurityException) {
            vm.cameraUnavailable(file)
        }
        pendingPhoto = null
    }

    @Composable
    fun CameraButton() {
        IconButton(onClick = ::takePhoto, enabled = !state.sending && pendingPhoto == null, modifier = Modifier.size(44.dp)) {
            Box {
                Icon(Icons.Outlined.PhotoCamera, if (state.autoSendPhotos) "拍照并自动发送" else "拍照",
                    Modifier.size(23.dp), tint = colors.primary)
                if (state.autoSendPhotos) Icon(Icons.Filled.ArrowUpward, null,
                    Modifier.align(Alignment.BottomEnd).offset(5.dp, 3.dp).size(14.dp)
                        .background(colors.primary, CircleShape).padding(1.dp), tint = colors.onPrimary)
            }
        }
    }

    @Composable
    fun FileButton() {
        IconButton(onClick = onPickFiles, enabled = !state.sending, modifier = Modifier.size(44.dp)) {
            Icon(Icons.Filled.AttachFile, "添加文件", Modifier.size(23.dp), tint = colors.primary)
        }
    }

    @Composable
    fun PhotoButton() {
        IconButton(onClick = { photos.launch(PickVisualMediaRequest()) },
            enabled = !state.sending, modifier = Modifier.size(44.dp)) {
            Icon(Icons.Outlined.PhotoLibrary, "选择照片或视频", Modifier.size(22.dp), tint = colors.primary)
        }
    }

    @Composable
    fun SendControls() {
        if (input.isEmpty() && !expanded) {
            PhotoButton()
        } else IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(44.dp)) {
            Icon(if (expanded) Icons.Filled.CloseFullscreen else Icons.Filled.OpenInFull,
                if (expanded) "收起输入框" else "放大输入框", Modifier.size(19.dp), tint = colors.onSurfaceVariant)
        }
        if (picking != null) TextButton(onClick = vm::cancelPicking,
            contentPadding = PaddingValues(horizontal = 8.dp)) { Text("取消") }
        else IconButton(onClick = { vm.sendInput(); expanded = false }, enabled = canSend, modifier = Modifier.size(44.dp)) {
            Box(Modifier.size(36.dp).background(if (canSend) colors.primary else colors.surfaceContainer, CircleShape),
                contentAlignment = Alignment.Center) {
                if (state.sending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Icon(Icons.Filled.ArrowUpward, stringResource(R.string.send),
                    modifier = Modifier.size(23.dp), tint = if (canSend) colors.onPrimary else colors.onSurfaceVariant)
            }
        }
    }

    BoxWithConstraints(Modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 9.dp)) {
        val compact = maxHeight < 500.dp
        val expandedHeight = if (compact) (maxHeight * 0.33f).coerceIn(60.dp, 140.dp) else 220.dp
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), shadowElevation = 3.dp,
            border = BorderStroke(0.5.dp, colors.outlineVariant)) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 5.dp)) {
                val feedback = picking ?: state.statusText
                if (feedback.isNotBlank()) Text(feedback, Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (state.attachments.isNotEmpty()) {
                    var showFiles by remember(compact) { mutableStateOf(!compact) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val size = remember(state.attachments) { state.attachments.sumOf { it.file.length() } }
                        Row(Modifier.weight(1f).heightIn(min = 44.dp).clickable(
                            onClickLabel = if (showFiles) "收起附件" else "展开附件",
                            onClick = { showFiles = !showFiles },
                        ), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (showFiles) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = null, modifier = Modifier.size(20.dp))
                            Text("${state.attachments.size} 个附件 · ${formatFileSize(size)}",
                                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton(onClick = vm::clearAttachments, enabled = !state.sending) { Text("清空") }
                    }
                    if (showFiles) Column(Modifier.fillMaxWidth().heightIn(max = if (compact) 48.dp else 96.dp)
                        .verticalScroll(rememberScrollState())) {
                        state.attachments.forEach { file ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                val image = isPreviewImage(file.displayName, null)
                                Row(Modifier.weight(1f).heightIn(min = 42.dp).background(colors.surfaceVariant,
                                    RoundedCornerShape(12.dp)).clickable(enabled = !state.sending, onClickLabel = "预览附件") {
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
                                    Icon(Icons.Filled.Close, "移除附件 ${file.displayName}", Modifier.size(19.dp), tint = colors.onSurfaceVariant)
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
                Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.Bottom) {
                    if (!expanded) {
                        FileButton()
                        CameraButton()
                    }
                    BasicTextField(
                        state = vm.input,
                        modifier = Modifier.weight(1f).align(Alignment.CenterVertically)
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
                            .padding(horizontal = if (expanded) 11.dp else 2.dp, vertical = 10.dp)
                            .heightIn(min = 22.dp, max = when {
                                expanded -> expandedHeight
                                compact -> 56.dp
                                else -> 88.dp
                            }),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp, color = colors.onSurface),
                        lineLimits = if (expanded) TextFieldLineLimits.MultiLine(6, 12) else TextFieldLineLimits.MultiLine(1, 4),
                        cursorBrush = SolidColor(colors.primary),
                        decorator = { inner ->
                            Box {
                                if (input.isEmpty()) Text(stringResource(R.string.input_hint), fontSize = 15.sp,
                                    lineHeight = 22.sp, color = colors.onSurfaceVariant, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                inner()
                            }
                        },
                    )
                    if (!expanded) SendControls()
                }
                if (expanded) {
                    HorizontalDivider(Modifier.padding(horizontal = 9.dp), thickness = 0.5.dp, color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
                        FileButton()
                        PhotoButton()
                        CameraButton()
                        Spacer(Modifier.weight(1f))
                        SendControls()
                    }
                }
            }
        }
    }
}
