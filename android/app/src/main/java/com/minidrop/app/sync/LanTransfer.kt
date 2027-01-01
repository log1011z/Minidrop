package com.minidrop.app.sync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.minidrop.app.core.MessageJson
import com.minidrop.app.core.MimeTypes
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

internal data class LanReceipt(val name: String, val size: Long, val uri: Uri)
internal data class LanAdapter(val name: String, val address: Inet4Address)

/** 临时网页只使用所选网络和手动添加的文件。结束会话时关闭等待中的请求。 */
internal class LanTransfer(
    private val context: Context,
    address: Inet4Address,
    private val limit: Long,
    private val tree: String?,
    private val status: (String) -> Unit,
    private val received: (LanReceipt) -> Unit,
) : Closeable {
    private val server = ServerSocket(0, 8, address)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val shares = ConcurrentHashMap<Int, StagedFile>()
    private val host = "${address.hostAddress}:${server.localPort}"
    private val route = "/${SecureRandom().nextInt(90000000) + 10000000}"
    val url = "http://$host$route"

    init {
        scope.launch {
            try {
                while (isActive) {
                    val socket = server.accept()
                    clients.add(socket)
                    if (!isActive) { socket.close(); break }
                    launch {
                        try {
                            socket.use { handle(it) }
                        } catch (_: IOException) {
                            if (isActive) status("传输中断，请检查连接或下载目录后重试")
                        } catch (_: SecurityException) {
                            status("不能写入下载目录，请在设置中重新选择")
                        } catch (_: IllegalArgumentException) {
                            status("文件名或下载目录不可用")
                        } finally {
                            clients.remove(socket)
                        }
                    }
                }
            } catch (_: IOException) {
                if (isActive) status("网络已断开，请刷新地址")
            }
        }
    }

    fun share(id: Int, file: StagedFile) { shares[id] = file }
    fun remove(id: Int) { shares.remove(id) }

    private fun handle(socket: Socket) {
        socket.soTimeout = 30000
        val input = socket.getInputStream().buffered()
        val output = socket.getOutputStream()
        val header = StringBuilder()
        while (header.length < 8192) {
            val b = input.read()
            if (b < 0) return
            header.append(b.toChar())
            if (b == 10 && header.endsWith("\r\n\r\n")) break
        }
        if (header.length >= 8192) return
        val lines = header.toString().split("\r\n")
        val request = lines.first().split(' ')
        val fields = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        if (fields["host"] != host || request.size != 3) return output.reply(400)
        val path = request[1].trimEnd('/')
        val get = request[0] == "GET"
        when {
            get && path == route -> {
                val page = context.assets.open("index.html").use { it.readBytes() }
                output.reply(200, page.size.toLong(), "text/html; charset=utf-8")
                output.write(page)
                status("对方已打开直传页")
            }
            get && path == "$route/files" -> {
                val bytes = buildJsonObject {
                    put("limit", limit)
                    putJsonArray("files") {
                        shares.toSortedMap().forEach { (id, item) ->
                            addJsonObject {
                                put("id", id)
                                put("name", item.displayName)
                                put("size", item.file.length())
                            }
                        }
                    }
                }.toString().toByteArray()
                output.reply(200, bytes.size.toLong(), "application/json")
                output.write(bytes)
            }
            get && path.startsWith("$route/get/") -> {
                val id = path.removePrefix("$route/get/").toIntOrNull() ?: return output.reply(404)
                val item = shares[id] ?: return output.reply(404)
                item.file.inputStream().use { source ->
                    val length = item.file.length()
                    output.reply(200, length, name = item.displayName)
                    transfer(source, output, length, "正在发送 ${item.displayName}")
                }
                status("已发送 ${item.displayName}")
            }
            request[0] == "POST" && path == "$route/send" -> {
                val name = URLDecoder.decode(fields["x-file-name"].orEmpty(), "UTF-8")
                val size = fields["content-length"]?.toLongOrNull()
                if (name.isBlank() || name == "." || name == ".." || !MessageJson.isValidFileName(name) ||
                    size == null || size < 0 || "transfer-encoding" in fields) return output.reply(400)
                if (size > limit) return output.reply(413)
                val dir = File(context.filesDir, "staging").apply { mkdirs() }
                val part = File.createTempFile("lan-", ".part", dir)
                try {
                    if (fields["expect"] == "100-continue") output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                    part.outputStream().use { target -> transfer(input, target, size, "正在接收 $name") }
                    if (server.isClosed) return
                    val uri = save(part, name)
                    received(LanReceipt(name, size, uri))
                    status("已接收 $name")
                    output.reply(201)
                } finally {
                    part.delete()
                }
            }
            else -> output.reply(404)
        }
    }

    private fun transfer(source: InputStream, destination: OutputStream, length: Long, title: String) {
        status(title)
        val buf = ByteArray(64 * 1024)
        var done = 0L
        var last = -1
        while (done < length) {
            val n = source.read(buf, 0, minOf(buf.size.toLong(), length - done).toInt())
            if (n < 0) throw EOFException()
            destination.write(buf, 0, n)
            done += n
            val percent = (done * 100.0 / length).toInt()
            if (percent != last) status("$title  ·  $percent%")
            last = percent
        }
    }

    private fun OutputStream.reply(code: Int, length: Long = 0, type: String = "application/octet-stream", name: String? = null) {
        val reason = when (code) { 200 -> "OK"; 201 -> "Created"; 400 -> "Bad Request"; 413 -> "Too Large"; else -> "Not Found" }
        val disposition = name?.let { "Content-Disposition: attachment; filename*=UTF-8''${Uri.encode(it)}\r\n" }.orEmpty()
        write(("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: $length\r\n" +
            "${disposition}Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray())
    }

    private fun save(part: File, name: String): Uri {
        val type = MimeTypes.fromName(name) ?: "application/octet-stream"
        if (tree != null && SafeDownloads.isPersisted(context, tree))
            return SafeDownloads.saveFile(context, Uri.parse(tree), part, name, type)
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MiniDrop")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException()
            try {
                val destination = resolver.openOutputStream(uri) ?: throw IOException()
                destination.use { out -> part.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (resolver.update(uri, values, null, null) <= 0) throw IOException()
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        val dir = File(context.filesDir, "downloads").apply { mkdirs() }
        val file = File(dir, DownloadService.buildCacheName(java.util.UUID.randomUUID().toString(), name))
        if (!part.renameTo(file)) throw IOException()
        return FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file, name)
    }

    override fun close() {
        scope.cancel()
        server.close()
        clients.forEach { it.close() }
    }

    companion object {
        fun adapters(): List<LanAdapter> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") }
            .flatMap { network ->
                network.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress || it.isLinkLocalAddress || it.hostAddress?.startsWith("100.") == true &&
                        (it.address[1].toInt() and 255) in 64..127 }
                    .map { LanAdapter(network.name, it) }
            }.sortedByDescending { it.name.startsWith("wlan") }
    }
}
