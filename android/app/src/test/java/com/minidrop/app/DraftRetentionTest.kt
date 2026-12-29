package com.minidrop.app

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd

import android.app.Application
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.minidrop.app.core.Limits
import com.minidrop.app.data.SettingsStore
import com.minidrop.app.data.db.MiniDropDatabase
import com.minidrop.app.sync.SendService
import com.minidrop.app.sync.StagedFile
import android.net.Uri
import org.robolectric.Shadows.shadowOf
import java.io.File
import com.minidrop.app.ui.TimelineViewModel
import com.minidrop.app.ui.textTooLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import okhttp3.ResponseBody.Companion.toResponseBody

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class DraftRetentionTest {
    private lateinit var db: MiniDropDatabase
    private lateinit var vm: TimelineViewModel
    private lateinit var app: MiniDropApp
    private val ready = CompletableDeferred<Unit>()

    @Before fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        // Attach the real application without starting recovery or background network work.
        app = MiniDropApp()
        android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", android.content.Context::class.java)
            .apply { isAccessible = true }.invoke(app, RuntimeEnvironment.getApplication())
        db = Room.inMemoryDatabaseBuilder(app, MiniDropDatabase::class.java).build()
        val send = SendService(app, db, { 1024 }, { UUID.randomUUID().toString() }, { "Android" }, {}, { ready.await() })
        for ((name, value) in mapOf("db" to db, "settings" to SettingsStore(app), "send" to send)) {
            MiniDropApp::class.java.getDeclaredField(name).apply { isAccessible = true }.set(app, value)
        }
        vm = TimelineViewModel(app)
        @Suppress("UNCHECKED_CAST")
        val appReady = MiniDropApp::class.java.getDeclaredField("ready").apply { isAccessible = true }.get(app) as CompletableDeferred<Unit>
        appReady.complete(Unit)
    }

    @After fun close() {
        vm.viewModelScope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> state(name: String): MutableStateFlow<T> =
        TimelineViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private suspend fun awaitIdle() = withTimeout(5000) { state<Boolean>("sending").first { !it } }

    @Test fun longTextConvertsToAnUnsentUtf8Attachment() = runBlocking {
        val limit = "中".repeat(Limits.MAX_TEXT_BYTES / 3) + "a"
        assertFalse(textTooLong(limit))
        val text = "$limit\n第二行😀\r\n"
        assertTrue(textTooLong(text))
        vm.input.setTextAndPlaceCursorAtEnd(text)
        vm.attachText()
        awaitIdle()
        val file = state<List<StagedFile>>("attachments").value.single()
        assertTrue(file.displayName.endsWith(".txt"))
        assertArrayEquals(text.toByteArray(), file.file.readBytes())
        assertEquals("", vm.input.text.toString())
        assertEquals(0L, db.messageDao().count())
        vm.removeAttachment(file)
        assertFalse(file.file.exists())
    }

    @Test fun sharedLongTextAndOriginalFileEnterTheSameQueueItem() = runBlocking {
        val send = SendService(app, db, { 1024L * 1024 }, { UUID.randomUUID().toString() }, { "Android" }, {})
        val text = "文字和图片\r\n".repeat(9000)
        assertTrue(textTooLong(text))
        val file = File(app.cacheDir, "original.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
        val result = send.enqueueTextFile(text, listOf(StagedFile(file, file.name))) as com.minidrop.app.sync.SendResult.Ok
        val files = db.fileDao().getByMessage(result.messageId).sortedBy { it.idx }
        assertEquals(1L, db.messageDao().count())
        assertNull(db.messageDao().getById(result.messageId)!!.text)
        assertEquals(2, files.size)
        assertTrue(files.first().name.endsWith(".txt"))
        assertEquals(text, File(files.first().sourcePath!!).readText())
        assertEquals(file.absolutePath, files.last().sourcePath)
    }

    @Test fun invalidTextPreservesDraft() = runBlocking {
        val text = "a".repeat(Limits.MAX_TEXT_BYTES + 1)
        vm.input.setTextAndPlaceCursorAtEnd(text)
        vm.sendInput()
        awaitIdle()
        assertEquals(text, vm.input.text.toString())
        assertEquals(0L, db.messageDao().count())
    }

    @Test fun successfulSendClearsOnlySubmittedDraft() = runBlocking {
        ready.complete(Unit)
        vm.input.setTextAndPlaceCursorAtEnd("submitted")
        vm.sendInput()
        awaitIdle()
        assertEquals("", vm.input.text.toString())
        assertEquals("submitted", db.messageDao().timelinePage(1, 0).single().text)
    }

    @Test fun editingWhileSendWaitsPreservesNewDraftAndPreventsDuplicateSend() = runBlocking {
        vm.input.setTextAndPlaceCursorAtEnd("first draft")
        vm.sendInput()
        assertEquals("first draft", vm.input.text.toString())
        vm.input.setTextAndPlaceCursorAtEnd("next draft")
        vm.sendInput()
        ready.complete(Unit)
        awaitIdle()
        assertEquals("next draft", vm.input.text.toString())
        assertEquals(1L, db.messageDao().count())
        assertEquals("first draft", db.messageDao().timelinePage(1, 0).single().text)
    }

    @Test fun initializationFailureKeepsDraftAndAllowsRetry() = runBlocking {
        vm.input.setTextAndPlaceCursorAtEnd("keep me")
        vm.sendInput()
        ready.completeExceptionally(IllegalStateException("test failure"))
        awaitIdle()
        assertEquals("keep me", vm.input.text.toString())
        assertEquals("发送失败，请重试", state<String>("status").value)
        assertEquals(0L, db.messageDao().count())
    }

    private suspend fun pickAttachment(): StagedFile {
        val source = File(app.cacheDir, "caption-file.txt").apply { writeText("attachment") }
        val uri = Uri.parse("content://shared/caption-file.txt")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { source.inputStream() }
        vm.onFilesPicked(listOf(uri))
        awaitIdle()
        return state<List<StagedFile>>("attachments").value.last()
    }

    @Test fun imageDownloadShowsThumbnailAndOnlyNextTapOpensPreview() = runBlocking {
        ready.complete(Unit)
        val source = File(app.cacheDir, "incoming.png")
        val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        source.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        val bytes = source.readBytes()
        val result = app.send.enqueueFiles(listOf(StagedFile(source, "incoming.png")), null) as com.minidrop.app.sync.SendResult.Ok
        val row = db.fileDao().getByMessage(result.messageId).single()
        db.fileDao().upsert(row.copy(sourcePath = null, state = "remote"))
        val client = com.minidrop.app.webdav.WebDavClient("https://test.invalid/MiniDrop/", "test", { "test" })
        var requests = 0
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(bytes.toResponseBody()).build()
        }.build()
        com.minidrop.app.webdav.WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(client, http)
        MiniDropApp::class.java.getDeclaredField("download").apply { isAccessible = true }
            .set(app, com.minidrop.app.sync.DownloadService(app, db, { client }))
        suspend fun waitFileAction() {
            withTimeout(5000) {
                val active = TimelineViewModel::class.java.getDeclaredField("activeFileActions")
                    .apply { isAccessible = true }.get(vm) as Map<*, *>
                while (active.isNotEmpty()) delay(10)
            }
        }
        vm.downloadFile(row.fileId)
        waitFileAction()
        assertNull(vm.imagePreview.value)
        val downloaded = db.fileDao().getById(row.fileId)!!
        assertEquals("cached", downloaded.state)
        assertNotNull(com.minidrop.app.ui.PreviewImages.load(app, downloaded.cachePath!!, 512))
        vm.openFile(row.fileId)
        waitFileAction()
        assertEquals(downloaded.cachePath, vm.imagePreview.value?.selected?.path)
        assertEquals(1, requests)
    }

    @Test fun fileSelectionWaitsForSendAndIncludesCaption() = runBlocking {
        ready.complete(Unit)
        val attachment = pickAttachment()
        assertEquals(0L, db.messageDao().count())
        vm.input.setTextAndPlaceCursorAtEnd("文件说明")
        vm.sendInput()
        awaitIdle()
        val message = db.messageDao().timelinePage(1, 0).single()
        assertEquals("文件说明", message.text)
        assertEquals(attachment.file.absolutePath, db.fileDao().getByMessage(message.id).single().sourcePath)
        assertTrue(state<List<StagedFile>>("attachments").value.isEmpty())
        assertTrue(attachment.file.exists())
    }

    @Test fun attachmentOnlyCanSendWhileRefreshIsBusy() = runBlocking {
        ready.complete(Unit)
        pickAttachment()
        state<Boolean>("busy").value = true
        vm.sendInput()
        awaitIdle()
        assertEquals(1L, db.messageDao().count())
        assertTrue(state<Boolean>("busy").value)
        assertTrue(state<List<StagedFile>>("attachments").value.isEmpty())
    }

    @Test fun failedCaptionKeepsAttachmentsAndRemovingOneDoesNotSend() = runBlocking {
        ready.complete(Unit)
        val attachment = pickAttachment()
        vm.input.setTextAndPlaceCursorAtEnd("a".repeat(Limits.MAX_TEXT_BYTES + 1))
        vm.sendInput()
        awaitIdle()
        assertEquals(listOf(attachment), state<List<StagedFile>>("attachments").value)
        assertTrue(attachment.file.exists())
        vm.removeAttachment(attachment)
        assertFalse(attachment.file.exists())
        assertTrue(state<List<StagedFile>>("attachments").value.isEmpty())
        assertEquals(0L, db.messageDao().count())
    }

    @Test fun timelineRetryQueuesFailedJobsWithoutInterruptingActiveUpload() = runBlocking {
        ready.complete(Unit)
        vm.input.setTextAndPlaceCursorAtEnd("retry")
        vm.sendInput()
        awaitIdle()
        val id = db.messageDao().timelinePage(1, 0).single().id
        val queued = db.jobDao().getById(id)!!
        for (state in listOf("failed", "retry_wait")) {
            db.jobDao().insert(queued.copy(state = state, attempts = 5, nextAttemptAt = Long.MAX_VALUE, errorCode = "NETWORK"))
            assertEquals(1, db.jobDao().retryFromTimeline(id, "now"))
            assertEquals("queued", db.jobDao().getById(id)?.state)
            assertNull(db.jobDao().getById(id)?.nextAttemptAt)
            assertEquals(0, db.jobDao().getById(id)?.attempts)
            assertEquals(0, db.jobDao().retryFromTimeline(id, "now"))
        }
        db.jobDao().insert(queued.copy(state = "uploading"))
        assertEquals(0, db.jobDao().retryFromTimeline(id, "now"))
        assertEquals("uploading", db.jobDao().getById(id)?.state)
    }
}
