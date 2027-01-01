package com.minidrop.app.webdav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withPermit
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory

enum class DavStatus {
    SUCCESS, ALREADY_EXISTS_OR_CREATED, NOT_FOUND, AUTH_ERROR, RATE_LIMITED, QUOTA_ERROR, SERVER_ERROR, CLIENT_ERROR, NETWORK_ERROR, PROTOCOL_ERROR,
}

data class DavResult(
    val status: DavStatus,
    val httpCode: Int? = null,
    val retryAfter: Long? = null, // 毫秒
    val detail: String? = null,
) {
    val ok: Boolean get() = status == DavStatus.SUCCESS || status == DavStatus.ALREADY_EXISTS_OR_CREATED
}

object ErrorClassifier {
    fun toErrorCode(result: DavResult): String = when (result.status) {
        DavStatus.NETWORK_ERROR -> "NETWORK"
        DavStatus.RATE_LIMITED -> "RATE_LIMIT"
        DavStatus.QUOTA_ERROR -> "QUOTA"
        DavStatus.SERVER_ERROR -> "SERVER"
        DavStatus.AUTH_ERROR -> "AUTH"
        else -> "PROTOCOL"
    }
}

data class DavItem(
    val name: String,
    val isCollection: Boolean,
    val etag: String?,
    val lastModified: Long?,
    val length: Long?,
) {
    val signature: String get() = etag ?: "${lastModified ?: 0}:${length ?: -1}"
}

/** 进程级请求闸门：元数据并发 2、上传串行、按操作类型计数（§3.6）。 */
class RequestGate {
    private val metadata = Semaphore(2)
    private val upload = Mutex()
    private val counts = ConcurrentHashMap<String, Long>()

    suspend fun <T> run(kind: String, uploadKind: Boolean, block: suspend () -> T): T {
        // Android 主线程禁止网络：所有请求统一切换到 IO 线程
        val counted: suspend (T) -> T = { v ->
            counts.merge(kind, 1, Long::plus)
            v
        }
        return if (uploadKind) {
            upload.withLock { withContext(Dispatchers.IO) { counted(block()) } }
        } else {
            metadata.withPermit { withContext(Dispatchers.IO) { counted(block()) } }
        }
    }

    fun snapshot(): Map<String, Long> = counts.toMap()
}

class WebDavClient(
    rootUrl: String,
    account: String,
    passwordProvider: () -> String?,
    timeoutSeconds: Long = 30,
    val gate: RequestGate = RequestGate(),
    useSystemProxy: Boolean = false,
) {
    companion object {
        const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getetag/><D:getlastmodified/><D:getcontentlength/></D:prop></D:propfind>"""
        const val SERVER_PAGE_SIZE = 750
        private val transport = OkHttpClient()

        fun normalizeRootUrl(url: String): String {
            val t = url.trim()
            require(t.startsWith("https://")) { "只允许 HTTPS 根 URL" }
            return if (t.endsWith('/')) t else "$t/"
        }
    }

    private val root = normalizeRootUrl(rootUrl)
    private val http: OkHttpClient = transport.newBuilder()
        .proxy(if (useSystemProxy) null else java.net.Proxy.NO_PROXY)
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
        // 预授权：每个请求直接携带 Basic 凭据，避免 401 挑战重放
        .addInterceptor { chain ->
            val credential = Credentials.basic(account, passwordProvider() ?: "", Charsets.UTF_8)
            chain.proceed(chain.request().newBuilder().header("Authorization", credential).build())
        }
        .build()

    fun absoluteUri(relativePath: String): String {
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return root
        val encoded = segments.joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8")
            .replace("+", "%20") }
        val trailing = if (relativePath.endsWith('/')) "/" else ""
        return root + encoded + trailing
    }

    /** 只读响应头做分类；不关闭响应（由调用方的 use 管理），调用方随后仍可读 body。 */
    private fun classify(response: Response): DavResult {
        val code = response.code
        val retryAfter = response.header("Retry-After")?.let { value ->
            value.toLongOrNull()?.takeIf { it >= 0 }?.let { TimeUnit.SECONDS.toMillis(it) }
                ?: response.headers.getDate("Retry-After")?.let { (it.time - System.currentTimeMillis()).coerceAtLeast(0) }
        }
        return when {
            code in intArrayOf(200, 201, 204, 207) -> DavResult(DavStatus.SUCCESS, code)
            code == 404 -> DavResult(DavStatus.NOT_FOUND, code)
            code == 405 && response.request.method == "MKCOL" -> DavResult(DavStatus.ALREADY_EXISTS_OR_CREATED, code)
            code == 401 || code == 403 -> DavResult(DavStatus.AUTH_ERROR, code)
            code == 507 -> DavResult(DavStatus.QUOTA_ERROR, code)
            code == 429 || (code == 503 && retryAfter != null) -> DavResult(DavStatus.RATE_LIMITED, code, retryAfter)
            code >= 500 -> DavResult(DavStatus.SERVER_ERROR, code)
            else -> DavResult(DavStatus.CLIENT_ERROR, code)
        }
    }

    private fun fromException(e: Exception): DavResult {
        // 递归取最内层异常：真实原因（DNS/代理/连接重置/超时）在内层
        var root: Throwable = e
        while (root.cause != null && root.cause !== root) root = root.cause!!
        val status = when (e) {
            is IOException -> DavStatus.NETWORK_ERROR
            else -> DavStatus.PROTOCOL_ERROR
        }
        return DavResult(status, null, detail = root.javaClass.simpleName + ": " + root.message)
    }

    suspend fun mkCol(relativePath: String): DavResult = gate.run("Mkcol", false) {
        try {
            val req = Request.Builder().url(absoluteUri(relativePath)).method("MKCOL", null).build()
            http.newCall(req).execute().use { resp -> classify(resp) }
        } catch (e: Exception) {
            fromException(e)
        }
    }

    /** 确保目录存在；409（父目录缺失）时逐级创建后重试。 */
    suspend fun ensureDirectory(relativeDir: String): DavResult {
        val first = mkCol(relativeDir)
        if (first.ok || first.status == DavStatus.NOT_FOUND) return first
        if (first.httpCode == 409) {
            var acc = ""
            for (seg in relativeDir.split('/').filter { it.isNotEmpty() }) {
                acc = if (acc.isEmpty()) seg else "$acc/$seg"
                mkCol(acc)
            }
            return mkCol(relativeDir)
        }
        return first
    }

    suspend fun put(relativePath: String, content: ByteArray): DavResult = gate.run("Put", true) {
        try {
            val body = content.toRequestBody("application/octet-stream".toMediaType(), 0, content.size)
            val req = Request.Builder().url(absoluteUri(relativePath)).put(body).build()
            http.newCall(req).execute().use { resp -> classify(resp) }
        } catch (e: Exception) {
            fromException(e)
        }
    }

    /** 从当前位置仅发送一块，输入流由上传任务持有。 */
    suspend fun putFile(
        relativePath: String, input: java.io.InputStream, length: Long, onProgress: (Long) -> Unit,
    ): DavResult = gate.run("Put", true) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = length
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) {
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (total < length) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), length - total).toInt())
                    if (n < 0) throw java.io.EOFException()
                    sink.write(buf, 0, n)
                    total += n
                    onProgress(total)
                }
            }
        }
        val req = Request.Builder().url(absoluteUri(relativePath)).put(body).build()
        val call = http.newCall(req)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(Result.success(try {
                call.execute().use { classify(it) }
            } catch (e: Exception) {
                fromException(e)
            }))
        }
    }

    suspend fun getBytes(relativePath: String, maxBytes: Long = 2L * 1024 * 1024): Pair<DavResult, ByteArray?> =
        gate.run<Pair<DavResult, ByteArray?>>("GetMeta", false) {
            try {
                val req = Request.Builder().url(absoluteUri(relativePath)).get().build()
                http.newCall(req).execute().use { resp ->
                    val classified = classify(resp)
                    if (!classified.ok) return@run classified to null
                    val contentLength = resp.body?.contentLength() ?: -1
                    if (contentLength > maxBytes) return@run classified to null
                    val out = java.io.ByteArrayOutputStream()
                    resp.body?.byteStream()?.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) return@run classified to null
                            out.write(buf, 0, n)
                        }
                    }
                    classified to out.toByteArray()
                }
            } catch (e: Exception) {
                fromException(e) to null
            }
        }

    /** 流式下载到目标流（.part），带 SHA-256 计算与进度。 */
    /** Range 针对单个远端对象，写入位置和进度针对整个本地文件。 */
    suspend fun getToStream(
        relativePath: String, target: java.io.RandomAccessFile, start: Long, size: Long, onProgress: (Long) -> Unit,
    ): DavResult = gate.run("GetFile", false) {
        var offset = target.filePointer - start
        val request = Request.Builder().url(absoluteUri(relativePath))
        if (offset > 0) request.header("Range", "bytes=$offset-")
        val call = http.newCall(request.build())
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(Result.success(try {
                call.execute().use { response ->
                    if (response.code == 206) {
                        val range = response.header("Content-Range")
                        if (offset <= 0 || range != "bytes $offset-${size - 1}/$size")
                            return@use DavResult(DavStatus.PROTOCOL_ERROR, 206)
                    } else {
                        val result = classify(response)
                        if (!result.ok) return@use result
                        if (offset > 0) {
                            // 服务器忽略 Range，保留前面的完整块。
                            target.setLength(start)
                            target.seek(start)
                            offset = 0
                        }
                    }
                    val body = response.body ?: return@use DavResult(DavStatus.PROTOCOL_ERROR)
                    if (body.contentLength() > size - offset) return@use DavResult(DavStatus.PROTOCOL_ERROR)
                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    while (continuation.isActive) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        if (n > size - offset) return@use DavResult(DavStatus.PROTOCOL_ERROR)
                        target.write(buffer, 0, n)
                        offset += n
                        onProgress(start + offset)
                    }
                    if (offset == size) DavResult(DavStatus.SUCCESS, response.code)
                    else DavResult(DavStatus.NETWORK_ERROR, response.code)
                }
            } catch (e: Exception) {
                fromException(e)
            }))
        }
    }

    suspend fun delete(relativePath: String): DavResult = gate.run("Delete", false) {
        try {
            val req = Request.Builder().url(absoluteUri(relativePath)).delete().build()
            val result = http.newCall(req).execute().use { resp -> classify(resp) }
            // DELETE 404 视为成功（幂等收敛）
            if (result.status == DavStatus.NOT_FOUND) DavResult(DavStatus.SUCCESS, result.httpCode) else result
        } catch (e: Exception) {
            fromException(e)
        }
    }

    /** 分页 PROPFIND Depth:1；目录不存在按空集合；聚合全部页。 */
    suspend fun propfindDir(relativeDir: String): Pair<DavResult, List<DavItem>> {
        val items = ArrayList<DavItem>()
        var url = absoluteUri("$relativeDir/").toHttpUrl()
        val visited = mutableSetOf<HttpUrl>()
        while (visited.size < 64 && visited.add(url)) {
            val (result, page) = propfindPage(url)
            if (!result.ok) {
                if (visited.size > 1 && result.status == DavStatus.NOT_FOUND) break
                return result to emptyList()
            }
            items.addAll(page.items)
            val next = page.nextLink
                ?: return DavResult(DavStatus.SUCCESS, 207) to items
            val target = url.resolve(next) ?: break
            // 分页沿用当前账号，只跟随同源的下一页。
            if (target.scheme != url.scheme || target.host != url.host || target.port != url.port ||
                target.username.isNotEmpty() || target.password.isNotEmpty()) break
            url = target
        }
        return DavResult(DavStatus.PROTOCOL_ERROR) to emptyList()
    }

    private suspend fun propfindPage(url: HttpUrl): Pair<DavResult, MultistatusPage> =
        gate.run("Propfind", false) {
            try {
                val body = PROPFIND_BODY.toRequestBody("application/xml".toMediaType())
                val req = Request.Builder().url(url)
                    .header("Depth", "1")
                    .method("PROPFIND", body)
                    .build()
                http.newCall(req).execute().use { resp ->
                    val classified = classify(resp)
                    if (classified.status == DavStatus.NOT_FOUND) return@run classified to MultistatusPage(emptyList(), null)
                    if (!classified.ok) return@run classified to MultistatusPage(emptyList(), null)
                    val bytes = resp.body?.bytes() ?: ByteArray(0)
                    classified to MultistatusParser.parse(bytes)
                }
            } catch (e: Exception) {
                fromException(e) to MultistatusPage(emptyList(), null)
            }
        }
}

data class MultistatusPage(val items: List<DavItem>, val nextLink: String?)

/**
 * PROPFIND 分页适配器 —— M0 回填点。
 * 当前约定：responsedescription 中出现下一页链接时继续；严禁把第一页当作完整集合。
 */
object PropfindPager {
    fun extractNextLink(responseDescription: String?): String? {
        if (responseDescription.isNullOrBlank()) return null
        val idx = responseDescription.indexOf("href=\"", ignoreCase = true)
        if (idx < 0) {
            val t = responseDescription.trim()
            return if (t.startsWith("http", ignoreCase = true) || t.startsWith("/") || t.startsWith("?")) t else null
        }
        val start = idx + 6
        val end = responseDescription.indexOf('"', start)
        return if (end <= start) null else responseDescription.substring(start, end)
    }
}

/** multistatus 解析：SAX 流式，本地名匹配，容忍命名空间前缀差异。 */
object MultistatusParser {
    data class Builder(
        val items: MutableList<DavItem> = ArrayList(),
        var nextLink: String? = null,
        var href: String? = null,
        var etag: String? = null,
        var lastModified: String? = null,
        var length: String? = null,
        var isCollection: Boolean = false,
        var inResponse: Boolean = false,
        var textBuf: StringBuilder? = null,
        var captureTag: String? = null,
    )

    fun parse(xml: ByteArray): MultistatusPage {
        val state = Builder()
        val parser = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Exception) {
            }
        }.newSAXParser()

        val handler = object : org.xml.sax.helpers.DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: org.xml.sax.Attributes?) {
                val name = localName ?: qName ?: return
                when (name) {
                    "response" -> {
                        state.inResponse = true
                        state.href = null; state.etag = null; state.lastModified = null
                        state.length = null; state.isCollection = false
                    }
                    "a" -> if (state.captureTag == "responsedescription") {
                        state.nextLink = state.nextLink ?: attributes?.getValue("href")
                    }
                    "collection" -> if (state.inResponse) state.isCollection = true
                    "href", "getetag", "getlastmodified", "getcontentlength", "responsedescription" -> {
                        state.captureTag = name
                        state.textBuf = StringBuilder()
                    }
                }
            }

            override fun characters(ch: CharArray?, start: Int, length: Int) {
                state.textBuf?.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val name = localName ?: qName ?: return
                if (name != state.captureTag && name != "response") return
                val text = state.textBuf?.toString()
                state.textBuf = null
                state.captureTag = null
                when (name) {
                    "href" -> if (state.inResponse) state.href = text
                    "getetag" -> if (state.inResponse) state.etag = text
                    "getlastmodified" -> if (state.inResponse) state.lastModified = text
                    "getcontentlength" -> if (state.inResponse) state.length = text
                    "responsedescription" -> state.nextLink = state.nextLink ?: PropfindPager.extractNextLink(text)
                    "response" -> {
                        state.inResponse = false
                        val href = state.href
                        if (href != null && href.isNotBlank()) {
                            buildItem(href, state.isCollection, state.etag, state.lastModified, state.length)
                                ?.let { state.items.add(it) }
                        }
                    }
                }
            }
        }
        parser.parse(java.io.ByteArrayInputStream(xml), handler)
        return MultistatusPage(state.items, state.nextLink)
    }

    private fun buildItem(href: String, isCollection: Boolean, etag: String?, lastModified: String?, length: String?): DavItem? {
        val decoded = java.net.URLDecoder.decode(href, "UTF-8")
        val trimmed = decoded.trimEnd('/')
        val lastSeg = trimmed.substringAfterLast('/', "")
        if (lastSeg.isEmpty()) return null
        val mtime = lastModified?.let {
            try {
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.parse(it, java.time.OffsetDateTime::from).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
        val len = length?.toLongOrNull()
        return DavItem(lastSeg, isCollection, etag, mtime, len)
    }
}
