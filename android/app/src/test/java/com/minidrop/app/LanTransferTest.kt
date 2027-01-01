package com.minidrop.app

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver
import android.net.Uri
import com.minidrop.app.sync.LanTransfer
import com.minidrop.app.sync.LanReceipt
import com.minidrop.app.sync.StagedFile
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], shadows = [HostFileProvider::class])
class LanTransferTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()

    @Test fun browserReceivesOnlyExplicitFilesAndCanSendFilesBack() {
        val incoming = LinkedBlockingQueue<LanReceipt>()
        LanTransfer(app, loopback, 420000, null, {}, { incoming.add(it) }).use { session ->
            val file = File(app.cacheDir, "个人资料.txt").apply { writeText("来自手机") }
            session.share(1, StagedFile(file, "给电脑的文件.txt"))
            fun get(suffix: String) = client.newCall(Request.Builder().url(session.url + suffix).build()).execute()
            get("").use { assertTrue(it.body!!.string().contains("局域网直传")) }
            get("/files").use {
                val json = it.body!!.string()
                assertTrue(json.contains("给电脑的文件.txt"))
                assertFalse(json.contains("个人资料"))
            }
            get("/get/1").use { assertEquals("来自手机", it.body!!.string()) }
            session.remove(1)
            get("/get/1").use { assertEquals(404, it.code) }
            val bytes = ByteArray(380000) { it.toByte() }
            fun upload(name: String, content: ByteArray) = client.newCall(Request.Builder().url(session.url + "/send")
                .header("X-File-Name", Uri.encode(name)).post(content.toRequestBody()).build()).execute().use { it.code }
            assertEquals(201, upload("来自电脑.txt", bytes))
            val received = requireNotNull(incoming.poll(2, TimeUnit.SECONDS))
            assertEquals("来自电脑.txt", received.name)
            assertArrayEquals(bytes, File(app.filesDir, "downloads/${received.uri.lastPathSegment}").readBytes())
            assertEquals(400, upload("../bad", byteArrayOf()))
            assertTrue(incoming.isEmpty())
        }
    }

    @Test @Config(sdk = [35])
    fun android15PublishesCompleteFileInDownloads() {
        val saved = java.io.ByteArrayOutputStream()
        val uri = Uri.parse("content://media/external/downloads/12")
        val calls = LinkedBlockingQueue<ContentValues>()
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?) = null
            override fun insert(collection: Uri, values: ContentValues?): Uri {
                calls.add(ContentValues(values!!))
                return uri
            }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
                calls.add(ContentValues(values!!))
                return 1
            }
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        ShadowContentResolver.registerProviderInternal("media", provider)
        shadowOf(app.contentResolver).registerOutputStream(uri, saved)
        val incoming = LinkedBlockingQueue<LanReceipt>()
        LanTransfer(app, loopback, 1024, null, {}, { incoming.add(it) }).use { server ->
            val request = Request.Builder().url(server.url + "/send")
                .header("X-File-Name", Uri.encode("日程.txt")).post("会议资料".toRequestBody()).build()
            client.newCall(request).execute().use { assertEquals(201, it.code) }
            assertEquals(uri, incoming.single().uri)
            val created = calls.remove()
            assertEquals("日程.txt", created.getAsString("_display_name"))
            assertEquals("Download/MiniDrop", created.getAsString("relative_path"))
            assertEquals(1, created.getAsInteger("is_pending"))
            assertEquals(0, calls.remove().getAsInteger("is_pending"))
            assertEquals("会议资料", saved.toString("UTF-8"))
        }
    }

    @Test fun closeDropsIncompleteUpload() {
        val events = LinkedBlockingQueue<String>()
        val server = LanTransfer(app, loopback, 1024, null, { events.add(it) }, { events.add("completed") })
        val url = Uri.parse(server.url)
        Socket(loopback, url.port).use { client ->
            val request = "POST ${url.path}/send HTTP/1.1\r\nHost: ${url.authority}\r\nX-File-Name: test.txt\r\nContent-Length: 50\r\n\r\n123"
            client.getOutputStream().write(request.toByteArray())
            assertNotNull(events.poll(3, TimeUnit.SECONDS))
            server.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            val staging = File(app.filesDir, "staging")
            while (staging.listFiles().orEmpty().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(staging.listFiles().orEmpty().isEmpty())
            assertFalse(events.contains("completed"))
        }
    }
}
