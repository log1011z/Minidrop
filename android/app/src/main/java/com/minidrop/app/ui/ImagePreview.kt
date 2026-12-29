package com.minidrop.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material3.IconButton
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.minidrop.app.data.db.FileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.io.File

data class ImagePreviewTarget(val path: String, val name: String, val mime: String? = null)

class ImageGallery(val selected: ImagePreviewTarget, local: List<ImagePreviewTarget>) {
    val images = if (selected in local) local else listOf(selected)
    val initialIndex = images.indexOf(selected)
}

internal fun FileEntity.localImage() = localPath()?.let { ImagePreviewTarget(it, name, mime) }

internal fun isPreviewImage(name: String, mime: String?): Boolean =
    mime?.startsWith("image/", ignoreCase = true) == true ||
        name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")

internal object PreviewImages {
    private val cache = object : android.util.LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun load(context: Context, path: String, maxPixels: Int): Bitmap? {
        val key = "$path:$maxPixels:" + if (path.startsWith("content:")) "" else File(path).lastModified()
        cache.get(key)?.let { return it }
        return try {
            fun stream() = if (path.startsWith("content:")) context.contentResolver.openInputStream(Uri.parse(path)) else File(path).inputStream()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            stream()?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxPixels) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = stream()?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
            val orientation = if (bounds.outMimeType == "image/jpeg" || bounds.outMimeType == "image/heif") {
                try {
                    stream()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
                } catch (_: java.io.IOException) { null }
            } else null
            orient(bitmap, orientation).also { cache.put(key, it) }
        } catch (_: Exception) { null }
    }

    private fun orient(image: Bitmap, orientation: Int?): Bitmap {
        val transform = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { transform.setRotate(90f); transform.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { transform.setRotate(270f); transform.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(270f)
            else -> return image
        }
        return Bitmap.createBitmap(image, 0, 0, image.width, image.height, transform, true)
    }
}

@Composable
internal fun DraftImage(path: String, name: String) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { PreviewImages.load(context, path, 96) }
    }
    if (bitmap != null) Image(bitmap!!.asImageBitmap(), "预览 $name", Modifier.size(28.dp),
        contentScale = ContentScale.Crop)
    else Icon(Icons.Filled.Image, "预览 $name", modifier = Modifier.size(24.dp),
        tint = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun ImageThumbnail(file: FileEntity, onClick: () -> Unit) {
    val path = file.localImage()?.path
    val context = LocalContext.current
    var loaded by remember(path, file.state) { mutableStateOf(false) }
    val bitmap by produceState<Bitmap?>(null, path, file.state) {
        value = path?.let { withContext(Dispatchers.IO) { PreviewImages.load(context, it, 512) } }
        loaded = true
    }
    Box(Modifier.fillMaxWidth().height(if (path == null) 96.dp else 180.dp)
        .clickable(enabled = file.state != "downloading", onClick = onClick), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap!!.asImageBitmap(), contentDescription = "预览 ${file.name}",
            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.CloudDownload, null, tint = MaterialTheme.colorScheme.primary)
            Text(if (file.state == "downloading") "正在下载图片…" else if (path == null) "点击加载图片"
                else if (!loaded) "正在加载图片…" else "无法生成缩略图，点击预览",
                modifier = Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ImagePreviewDialog(
    gallery: ImageGallery, onDismiss: () -> Unit, usePreview: (ImagePreviewTarget, Boolean) -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ImagePreviewContent(gallery, onDismiss, usePreview)
    }
}

@Composable
internal fun ImagePreviewContent(
    gallery: ImageGallery, onDismiss: () -> Unit, usePreview: (ImagePreviewTarget, Boolean) -> Unit,
) {
    val pager = rememberPagerState(initialPage = gallery.initialIndex) { gallery.images.size }
    val scope = rememberCoroutineScope()
    val current = gallery.images[pager.currentPage]
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    fun fit() {
        scale = 1f
        offset = Offset.Zero
    }
    fun move(delta: Int) {
        fit()
        val next = (pager.currentPage + delta).coerceIn(gallery.images.indices)
        scope.launch { pager.animateScrollToPage(next) }
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF181A1E)).systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(current.name, color = Color.White, modifier = Modifier.weight(1f), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            if (scale > 1f) IconButton(onClick = ::fit) {
                Icon(Icons.Filled.FitScreen, "适应屏幕", tint = Color.White)
            }
            IconButton(onClick = { usePreview(current, false) }) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, "使用其他应用打开", tint = Color.White)
            }
            IconButton(onClick = { usePreview(current, true) }) {
                Icon(Icons.Filled.Share, "分享原图", tint = Color.White)
            }
            IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "关闭", tint = Color.White) }
        }
        HorizontalPager(state = pager, userScrollEnabled = scale == 1f,
            modifier = Modifier.weight(1f).fillMaxWidth()) { index ->
            val target = gallery.images[index]
            var loaded by remember(target.path) { mutableStateOf(false) }
            val bitmap by produceState<Bitmap?>(null, target.path) {
                value = withContext(Dispatchers.IO) { PreviewImages.load(context, target.path, 2048) }
                loaded = true
            }
            fun transform(size: androidx.compose.ui.unit.IntSize, pivot: Offset, pan: Offset, zoom: Float) {
                val image = bitmap ?: return
                val fit = minOf(size.width.toFloat() / image.width, size.height.toFloat() / image.height)
                val nextScale = (scale * zoom).coerceIn(1f, 5f)
                val center = Offset(size.width / 2f, size.height / 2f)
                val point = pivot - center
                val next = point + (offset - point) * (nextScale / scale) + pan
                val maxX = ((image.width * fit * nextScale - size.width) / 2).coerceAtLeast(0f)
                val maxY = ((image.height * fit * nextScale - size.height) / 2).coerceAtLeast(0f)
                offset = Offset(next.x.coerceIn(-maxX, maxX), next.y.coerceIn(-maxY, maxY))
                scale = nextScale
            }
            Box(Modifier.fillMaxSize().clipToBounds()
                .pointerInput(target.path) {
                    detectTapGestures(onDoubleTap = { point ->
                        if (scale > 1f) fit() else transform(size, point, Offset.Zero, 2f)
                    })
                }
                .pointerInput(target.path) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            // 原始比例下单指滑动交给分页，放大或双指操作时交给图片。
                            if (event.changes.size > 1 || scale > 1f) {
                                val center = event.calculateCentroid(useCurrent = false)
                                if (center != Offset.Unspecified)
                                    transform(size, center, event.calculatePan(), event.calculateZoom())
                                event.changes.forEach { if (it.pressed && it.position != it.previousPosition) it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }, contentAlignment = Alignment.Center) {
                if (bitmap != null) Image(bitmap!!.asImageBitmap(), target.name,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                    }, contentScale = ContentScale.Fit)
                else if (loaded) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("无法预览此图片", color = Color.White)
                    TextButton(onClick = { usePreview(target, false) }) { Text("使用其他应用打开", color = Color.White) }
                } else Text("正在加载图片…", color = Color.White)
            }
        }
        if (gallery.images.size > 1) Row(Modifier.align(Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { move(-1) }, enabled = pager.currentPage > 0) {
                Icon(Icons.Filled.ChevronLeft, "上一张", tint = Color.White.copy(alpha = if (pager.currentPage > 0) 1f else 0.35f))
            }
            Text("${pager.currentPage + 1} / ${gallery.images.size}", color = Color.White,
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 14.dp))
            IconButton(onClick = { move(1) }, enabled = pager.currentPage < gallery.images.lastIndex) {
                Icon(Icons.Filled.ChevronRight, "下一张",
                    tint = Color.White.copy(alpha = if (pager.currentPage < gallery.images.lastIndex) 1f else 0.35f))
            }
        }
    }
}
