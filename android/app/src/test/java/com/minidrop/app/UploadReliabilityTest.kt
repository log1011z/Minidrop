package com.minidrop.app

import android.app.Application
import androidx.room.Room
import com.minidrop.app.core.JobStates
import com.minidrop.app.core.Limits
import com.minidrop.app.core.MessageJson
import com.minidrop.app.core.Ulid
import com.minidrop.app.core.UlidClock
import com.minidrop.app.data.db.MiniDropDatabase
import com.minidrop.app.data.db.nowUtcString
import com.minidrop.app.sync.*
import com.minidrop.app.webdav.WebDavClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class UploadReliabilityTest {
    private lateinit var db: MiniDropDatabase
    private lateinit var send: SendService
    private val sources = mutableListOf<File>()
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, MiniDropDatabase::class.java).build()
        send = SendService(context, db, { 1024 }, { UUID.randomUUID().toString() }, { "Android" }, {})
    }

    @After fun close() { db.close(); sources.forEach { it.delete() } }

    private fun source(old: Boolean = false): File =
        File(File(context.filesDir, "staging").apply { mkdirs() }, UUID.randomUUID().toString()).apply {
            writeText("shared file $name")
            if (old) assertTrue(setLastModified(System.currentTimeMillis() - 49L * 3600 * 1000))
            sources.add(this)
        }

    @Test fun cleanupPreservesSourcesForEveryOutstandingJobState() = runBlocking {
        for (state in listOf(JobStates.QUEUED, JobStates.UPLOADING, JobStates.RETRY_WAIT, JobStates.FAILED)) {
            val file = source(old = true)
            val result = send.enqueueFiles(listOf(StagedFile(file, "shared.txt")), null) as SendResult.Ok
            db.jobDao().insert(db.jobDao().getById(result.messageId)!!.copy(state = state))
            StartupRecovery(context, db).localCleanup()
            assertTrue("Source lost for $state", file.exists())
            assertNotNull(db.jobDao().getById(result.messageId))
        }
    }

    @Test fun cleanupRemovesOnlyOldOrphansAndPreservesPublishedSources() = runBlocking {
        val referenced = source(old = true)
        val result = send.enqueueFiles(listOf(StagedFile(referenced, "shared.txt")), null) as SendResult.Ok
        db.jobDao().delete(result.messageId)
        val orphan = source(old = true)
        val fresh = source()
        StartupRecovery(context, db).localCleanup()
        assertTrue(referenced.exists())
        assertFalse(orphan.exists())
        assertTrue(fresh.exists())
    }

    @Test fun messageRetentionDoesNotRemovePendingUpload() = runBlocking {
        val file = source(old = true)
        val result = send.enqueueFiles(listOf(StagedFile(file, "shared.txt")), null) as SendResult.Ok
        val id = Ulid.newUlid(System.currentTimeMillis() - 100L * 24 * 3600 * 1000)
        val message = db.messageDao().getById(result.messageId)!!
        val row = db.fileDao().getByMessage(result.messageId).single()
        val job = db.jobDao().getById(result.messageId)!!
        db.messageDao().delete(result.messageId)
        db.messageDao().upsert(message.copy(id = id, remoteMonth = UlidClock.monthOf(id)))
        db.fileDao().upsert(row.copy(messageId = id))
        db.jobDao().insert(job.copy(messageId = id))
        StartupRecovery(context, db).localCleanup()
        assertNotNull(db.jobDao().getById(id))
        assertTrue(file.exists())
    }

    @Test fun deletingQueuedDraftIsOfflineAndNeverDeletesTheSource() = runBlocking {
        val local = source()
        val id = (send.enqueueFiles(listOf(StagedFile(local, "资料.txt")), "附件") as SendResult.Ok).messageId
        val sync = SyncCoordinator(db, { error("unexpected WebDAV access") }) { 1024 }
        val delete = DeleteService(db, { error("unexpected WebDAV access") }, { "test" }, sync)
        assertEquals(DeleteService.Result.Ok, delete.delete(id, localOnly = true))
        assertNull(db.messageDao().getById(id))
        assertNull(db.jobDao().getById(id))
        assertTrue(db.fileDao().getByMessage(id).isEmpty())
        assertTrue(local.exists())
    }

    @Test fun localDeleteCannotTurnIntoRemoteDeleteDuringUpload() = runBlocking {
        val id = (send.enqueueText("待发送") as SendResult.Ok).messageId
        val sync = SyncCoordinator(db, { error("unexpected WebDAV access") }) { 1024 }
        val delete = DeleteService(db, { error("unexpected WebDAV access") }, { "test" }, sync)
        db.jobDao().claimNext(System.currentTimeMillis())
        assertTrue(delete.delete(id, localOnly = true) is DeleteService.Result.Fail)
        assertNotNull(db.jobDao().getById(id))
        db.jobDao().delete(id)
        assertTrue(delete.delete(id, localOnly = true) is DeleteService.Result.Fail)
        assertNotNull(db.messageDao().getById(id))
    }

    @Test fun uploadReportsPartialProgressAndResetsItOnFailedPut() = runBlocking {
        val file = source().apply { writeBytes(ByteArray(160 * 1024)) }
        val sender = SendService(context, db, { 500000 }, { UUID.randomUUID().toString() }, { "Android" }, {})
        val id = (sender.enqueueFiles(listOf(StagedFile(file, "文档.pdf")), null) as SendResult.Ok).messageId
        val dav = WebDavClient("https://test.invalid/", "test", { "demo" })
        var progress = 0L
        val stub = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val code = if (request.method == "PUT") {
                request.body!!.writeTo(Buffer())
                progress = runBlocking { db.jobDao().getById(id)!!.bytesDone }
                503
            } else 201
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .body(byteArrayOf().toResponseBody()).build()
        }.build()
        WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(dav, stub)
        UploadPump(db, { dav }, { 500000 }).drain()
        assertTrue(progress in 1 until file.length())
        val waiting = db.jobDao().getById(id)!!
        assertEquals(JobStates.RETRY_WAIT, waiting.state)
        assertEquals(0L, waiting.bytesDone)
    }

    @Test fun chunkedTransferRetriesOnlyMissingPartsAndPublishesWholeFileHash() = runBlocking {
        val data = ByteArray(Limits.CHUNK_SIZE + 16384) { (it * 17).toByte() }
        val file = source().apply { writeBytes(data) }
        val sender = SendService(context, db, { 20000000L }, { UUID.randomUUID().toString() }, { "Android" }, {})
        val id = (sender.enqueueFiles(listOf(StagedFile(file, "资料.bin")), null) as SendResult.Ok).messageId
        val row = db.fileDao().getByMessage(id).single()
        val client = WebDavClient("https://test.invalid/", "test", { "test" })
        val prefix = "/files/${row.fileId}.part"
        val objects = mutableMapOf<String, ByteArray>()
        val requests = mutableListOf<String>()
        var range: String? = null
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests.add("${request.method} $path")
            var code = 201
            var response = byteArrayOf()
            val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
            when (request.method) {
                "PUT" -> {
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    if (path == prefix + "1" && requests.count { it == "PUT $path" } == 1) code = 503
                    else objects[path] = buffer.readByteArray()
                }
                "GET" -> {
                    val payload = objects.getValue(path)
                    range = request.header("Range")
                    if (range == null) {
                        code = 200
                        response = payload
                    } else {
                        code = 206
                        val size = payload.size
                        builder.header("Content-Range", "bytes 459-${size - 1}/$size")
                        response = payload.copyOfRange(459, size)
                    }
                }
                "DELETE" -> { objects.remove(path); code = 204 }
            }
            builder.code(code).body(response.toResponseBody()).build()
        }.build()
        WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(client, http)
        UploadPump(db, { client }) { 20000000L }.drain()
        assertEquals(Limits.CHUNK_SIZE.toLong(), db.fileDao().getById(row.fileId)!!.uploadedBytes)
        assertEquals(Limits.CHUNK_SIZE.toLong(), db.jobDao().getById(id)!!.bytesDone)
        assertTrue(objects.keys.none { it.endsWith(".json") })
        db.jobDao().requeue(id, nowUtcString())
        UploadPump(db, { client }) { 20000000L }.drain()
        assertNull(db.jobDao().getById(id))
        assertEquals(1, requests.count { it == "PUT ${prefix}0" })
        assertEquals(2, requests.count { it == "PUT ${prefix}1" })
        val json = objects.entries.single { it.key.endsWith(".json") }.value
        val message = MessageJson.parse(json, id).message!!
        assertEquals(Limits.CHUNK_SIZE, message.files.single().chunkSize)
        val checksum = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        assertEquals(checksum, message.files.single().sha256)
        db.messageDao().delete(id)
        val sync = SyncCoordinator(db, { client }) { 20000000L }
        sync.insertIncoming(message)
        val part = DownloadService.partialFile(context, row.fileId)
        part.outputStream().use { it.write(data, 0, Limits.CHUNK_SIZE + 459) }
        val downloads = DownloadService(context, db, { client })
        val result = downloads.download(row.fileId) as DownloadService.Result.Ok
        assertEquals("bytes=459-", range)
        assertFalse(requests.contains("GET ${prefix}0"))
        assertTrue(data.contentEquals(File(result.cachePath).readBytes()))
        assertFalse(part.exists())
        val delete = DeleteService(db, { client }, { UUID.randomUUID().toString() }, sync)
        assertEquals(DeleteService.Result.Ok, delete.delete(id))
        assertTrue(objects.keys.none { it.startsWith(prefix) })
    }

    @Test fun pendingFailureNamesTheAffectedAttachmentAndResumesWithRestoredFile() = runBlocking {
        val first = source()
        val second = source()
        val id = (send.enqueueFiles(listOf(StagedFile(first, "说明.txt"), StagedFile(second, "清单.pdf")), null) as SendResult.Ok).messageId
        val dav = WebDavClient("https://test.invalid/MiniDrop/", "test", { "test" })
        val uploads = mutableListOf<String>()
        val stub = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.method == "PUT") {
                request.body!!.writeTo(Buffer())
                uploads.add(request.url.encodedPath)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(201).message("test")
                .body(byteArrayOf().toResponseBody()).build()
        }.build()
        WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(dav, stub)
        val pump = UploadPump(db, { dav }, { 1024 })
        val moved = File(second.parentFile, "moved").also { sources.add(it) }
        assertTrue(second.renameTo(moved))
        pump.drain()
        val failed = db.messageDao().timelineFlow(5, "PENDING").first().single()
        assertEquals("SOURCE_MISSING", failed.jobErrorCode)
        assertTrue(failed.jobErrorMessage!!.contains("清单.pdf"))
        assertEquals(1, uploads.size)
        assertTrue(moved.renameTo(second))
        db.jobDao().retryFromTimeline(id, nowUtcString())
        pump.drain()
        assertNull(db.jobDao().getById(id))
        assertEquals(3, uploads.distinct().size)
        assertEquals(3, uploads.size)
        assertTrue(uploads.last().endsWith(".json"))
    }

    @Test fun pendingFilterAndFailureBadgeReflectTheQueue() = runBlocking {
        val id = (send.enqueueText("待发记录") as SendResult.Ok).messageId
        val job = db.jobDao().getById(id)!!
        assertEquals(id, db.messageDao().timelineFlow(5, "PENDING", "记录").first().single().id)
        assertFalse(db.jobDao().hasFailures().first())
        db.jobDao().insert(job.copy(state = JobStates.FAILED))
        assertTrue(db.jobDao().hasFailures().first())
        db.jobDao().retryFromTimeline(id, nowUtcString())
        assertFalse(db.jobDao().hasFailures().first())
        db.jobDao().delete(id)
        assertTrue(db.messageDao().timelineFlow(5, "PENDING").first().isEmpty())
        assertNotNull(db.messageDao().getById(id))
    }

    @Test fun historySurvivesSyncAndRestoreIgnoresEditsAndIndependentNames() = runBlocking {
        val objects = mutableMapOf<String, ByteArray>()
        val client = WebDavClient("https://test.invalid/MiniDrop/", "test", { "test" })
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            if (request.method == "PUT") {
                val buffer = Buffer()
                request.body!!.writeTo(buffer)
                objects[path] = buffer.readByteArray()
            }
            val get = request.method == "GET"
            val code = if (!get) 201 else if (path in objects) 200 else 404
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .body((objects[path] ?: byteArrayOf()).toResponseBody()).build()
        }.build()
        WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(client, transport)
        val pump = UploadPump(db, { client }, { 1024 })
        val downloads = DownloadService(context, db, { client })
        val files = db.fileDao()
        fun attachment(value: Int) = StagedFile(source().apply { writeText(value.toString()) }, "报告.txt")
        suspend fun publish(number: Int, parent: String? = null): com.minidrop.app.data.db.FileEntity {
            val sent = send.enqueueFiles(listOf(attachment(number)), "改动 $number", parent) as SendResult.Ok
            pump.drain()
            assertNull(db.jobDao().getById(sent.messageId))
            return files.getByMessage(sent.messageId).single()
        }
        val original = send.enqueueFiles(listOf(attachment(1), attachment(9)), null) as SendResult.Ok
        val (v1, unrelated) = files.getByMessage(original.messageId)
        assertTrue(send.enqueueFiles(listOf(attachment(2)), null, v1.fileId) is SendResult.Fail)
        pump.drain()
        val v2 = publish(2, v1.fileId)
        val v3 = publish(3, v2.fileId)
        assertEquals(1, files.versions(unrelated.fileId).size)
        suspend fun visible() = db.messageDao().timelineFlow(10).first().flatMap { it.files }.map { it.fileId }.toSet()
        assertEquals(setOf(v3.fileId, unrelated.fileId), visible())
        val edited = File(v2.sourcePath!!).apply { writeText("本地编辑") }
        val restored = downloads.restoreVersion(v2.fileId, send, 1024) as SendResult.Ok
        val v4 = files.getByMessage(restored.messageId).single()
        assertEquals("本地编辑", edited.readText())
        assertEquals(v1.fileId, v4.versionRoot)
        assertEquals("2", File(v4.sourcePath!!).readText())
        assertEquals(JobStates.QUEUED, files.versions(v1.fileId).first().jobState)
        assertEquals(setOf(v4.fileId, v3.fileId, unrelated.fileId), visible())
        pump.drain()
        assertEquals(setOf(v4.fileId, unrelated.fileId), visible())
        assertEquals("2", objects["/MiniDrop/files/${v4.fileId}"]!!.decodeToString())
        assertEquals("3", objects["/MiniDrop/files/${v3.fileId}"]!!.decodeToString())

        // 从空数据库倒序导入，验证另一台设备仅靠消息即可重建版本历史。
        val rows = files.observeVersions(v4.fileId).first()
        assertEquals(listOf(4, 3, 2, 1), rows.map { it.file.versionNumber })
        rows.forEach { db.messageDao().delete(it.file.messageId) }
        val sync = SyncCoordinator(db, { client }) { 1024 }
        for (row in rows) {
            val id = row.file.messageId
            val json = objects.entries.single { it.key.endsWith("/$id.json") }.value
            sync.insertIncoming(MessageJson.parse(json, id).message!!)
        }
        assertEquals("从 v2 恢复", files.versions(v1.fileId).first().note)
        assertEquals(setOf(v4.fileId, unrelated.fileId), visible())
        db.messageDao().delete(v1.messageId)
        assertEquals(listOf(4, 3, 2), files.versions(v2.fileId).map { it.file.versionNumber })
        assertEquals(setOf(v4.fileId), visible())
        objects.remove("/MiniDrop/files/${v2.fileId}")
        assertTrue(downloads.restoreVersion(v2.fileId, send, 1024) is SendResult.Fail)
        assertEquals(3, files.versions(v2.fileId).size)
    }

    @Test fun firstMultiFileUploadPublishesChecksums() = runBlocking { checkPublishedChecksums(false) }

    @Test fun retryingMessagePublicationRetainsChecksumsWithoutReuploadingFiles() = runBlocking {
        checkPublishedChecksums(true)
    }

    private suspend fun checkPublishedChecksums(failFirstPublication: Boolean) {
        val first = source()
        val second = source()
        val result = send.enqueueFiles(listOf(StagedFile(first, "first.txt"), StagedFile(second, "second.txt")), null) as SendResult.Ok
        val puts = mutableMapOf<String, ByteArray>()
        var filePuts = 0
        var jsonPuts = 0
        val client = WebDavClient("https://test.invalid/MiniDrop/", "test", { "test" })
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            var status = 201
            if (request.method == "PUT") {
                val buffer = Buffer()
                request.body!!.writeTo(buffer)
                puts[request.url.encodedPath] = buffer.readByteArray()
                if (request.url.encodedPath.endsWith(".json")) {
                    jsonPuts++
                    if (failFirstPublication && jsonPuts == 1) status = 503
                } else filePuts++
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("test")
                .body(ByteArray(0).toResponseBody()).build()
        }.build()
        WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(client, transport)
        val pump = UploadPump(db, { client }, { 1024 })
        pump.drain()
        if (failFirstPublication) {
            assertEquals(JobStates.RETRY_WAIT, db.jobDao().getById(result.messageId)!!.state)
            db.jobDao().requeue(result.messageId, nowUtcString())
            pump.drain()
        }
        assertNull(db.jobDao().getById(result.messageId))
        assertEquals(2, filePuts)
        val json = puts.entries.single { it.key.endsWith(".json") }.value
        val published = MessageJson.parse(json, result.messageId)
        assertTrue(published.ok)
        val expected = listOf(first, second).map { file ->
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        }
        assertEquals(expected, published.message!!.files.map { it.sha256 })
        assertEquals(expected, db.fileDao().getByMessage(result.messageId).map { it.sha256 })
    }
}
