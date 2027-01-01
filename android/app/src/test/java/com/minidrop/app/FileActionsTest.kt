package com.minidrop.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.minidrop.app.core.FileStates
import com.minidrop.app.data.SettingsStore
import com.minidrop.app.data.db.MiniDropDatabase
import com.minidrop.app.sync.DeleteService
import com.minidrop.app.sync.DownloadService
import com.minidrop.app.sync.SyncCoordinator
import com.minidrop.app.sync.SendResult
import com.minidrop.app.sync.SendService
import com.minidrop.app.sync.StagedFile
import com.minidrop.app.ui.TimelineViewModel
import com.minidrop.app.ui.SharePayload
import com.minidrop.app.webdav.WebDavClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], shadows = [HostFileProvider::class])
class FileActionsTest {
    private lateinit var db: MiniDropDatabase
    private lateinit var vm: TimelineViewModel
    private lateinit var app: MiniDropApp
    private lateinit var fileId: String
    private var gets = 0
    private var responseCode = 200
    private var beforeResponse: () -> Unit = {}
    private val content = "download content".toByteArray()

    @Before fun setup() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        app = MiniDropApp()
        android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", android.content.Context::class.java)
            .apply { isAccessible = true }.invoke(app, RuntimeEnvironment.getApplication())
        db = Room.inMemoryDatabaseBuilder(app, MiniDropDatabase::class.java).build()
        val dav = WebDavClient("https://test.invalid/MiniDrop/", "test", { "test" })
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            gets++
            beforeResponse()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(responseCode).message("test").body(content.toResponseBody()).build()
        }.build()
        WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(dav, transport)
        val send = SendService(app, db, { 1024 }, { UUID.randomUUID().toString() }, { "Android" }, {})
        val delete = DeleteService(db, { dav }, { UUID.randomUUID().toString() }, SyncCoordinator(db, { dav }) { 1024L })
        for ((name, value) in mapOf("db" to db, "settings" to SettingsStore(app), "delete" to delete,
            "download" to DownloadService(app, db, { dav }))) {
            MiniDropApp::class.java.getDeclaredField(name).apply { isAccessible = true }.set(app, value)
        }
        val source = File(app.cacheDir, "document.txt").apply { writeBytes(content) }
        val id = (send.enqueueFiles(listOf(StagedFile(source, "document.txt")), null) as SendResult.Ok).messageId
        val row = db.fileDao().getByMessage(id).single()
        fileId = row.fileId
        db.fileDao().upsert(row.copy(state = FileStates.REMOTE, sourcePath = null, mime = "text/plain"))
        vm = TimelineViewModel(app)
    }

    @After fun close() {
        vm.viewModelScope.cancel()
        db.close()
        Dispatchers.resetMain()
    }

    private suspend fun awaitAction() {
        val active = TimelineViewModel::class.java.getDeclaredField("activeFileActions")
            .apply { isAccessible = true }.get(vm) as Map<*, *>
        withTimeout(5000) { while (active.isNotEmpty()) delay(10) }
    }

    @Test fun textSharePreservesLinksAndLineBreaks() {
        val text = "设计稿\nhttps://example.com/design?q=50%25"
        vm.shareText(text)
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val intent = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals(text, intent.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test fun downloadOnlyCachesWithoutOpeningAnExternalApp() = runBlocking {
        vm.downloadFile(fileId)
        awaitAction()
        assertEquals(FileStates.CACHED, db.fileDao().getById(fileId)?.state)
        assertNull(shadowOf(app).nextStartedActivity)
        vm.openFile(fileId)
        awaitAction()
        assertEquals(Intent.ACTION_VIEW, shadowOf(app).nextStartedActivity.action)
        assertEquals(1, gets)
    }

    private suspend fun batchRow(): com.minidrop.app.data.db.TimelineRow {
        val file = db.fileDao().getById(fileId)!!
        db.fileDao().upsert(file.copy(fileId = UUID.randomUUID().toString(), idx = 1, name = "second.txt"))
        return db.messageDao().timelineFlow(1).first().single().copy(direction = "in")
    }

    @Test fun bulkDeletionHonorsTheConfirmedLocalOrPublishedState() = runBlocking {
        val dao = db.messageDao()
        val first = dao.timelineFlow(1).first().single()
        // While a local confirmation is displayed a pending upload can complete.
        db.jobDao().delete(first.id)
        val localId = com.minidrop.app.core.Ulid.newUlid()
        dao.upsert(dao.getById(first.id)!!.copy(id = localId))
        db.jobDao().insert(com.minidrop.app.data.db.UploadJobEntity(localId, "queued", 0, null, 0, 0, null, null, "now", "now"))
        val local = dao.timelineFlow(5, "PENDING").first().single()
        vm.delete(listOf(first, local))
        withTimeout(5000) { while (dao.getById(localId) != null) delay(10) }
        assertNotNull(dao.getById(first.id))
        assertEquals(0, gets)
        withTimeout(5000) { vm.uiState.first { !it.busy && it.statusText.startsWith("已删除 1/2") } }
        val otherId = com.minidrop.app.core.Ulid.newUlid()
        dao.upsert(dao.getById(first.id)!!.copy(id = otherId))
        vm.delete(dao.timelineFlow(5).first())
        withTimeout(5000) { while (dao.count() != 0L) delay(10) }
        assertTrue(gets >= 2)
    }

    @Test fun selectionDownloadsFilesAcrossPublishedCardsWithoutOpeningThem() = runBlocking {
        val dao = db.messageDao()
        val first = db.fileDao().getById(fileId)!!
        db.jobDao().delete(first.messageId)
        val second = dao.getById(first.messageId)!!.copy(id = "another")
        dao.upsert(second)
        db.fileDao().upsert(first.copy(fileId = UUID.randomUUID().toString(), messageId = second.id, name = "other.txt"))
        val selected = dao.timelineFlow(5).first()
        vm.downloadSelection(selected)
        vm.batches.value[first.messageId]?.join()
        assertEquals(2, gets)
        assertTrue(dao.timelineFlow(5).first().flatMap { it.files }.all { it.state == FileStates.CACHED })
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun batchSkipsCachedFilesAndRetriesOnlyFailures() = runBlocking {
        val row = batchRow()
        beforeResponse = { responseCode = if (gets == 1) 503 else 200 }
        vm.downloadAll(row)
        vm.batches.value[row.id]?.join()
        assertEquals(2, gets)
        assertEquals(1, db.fileDao().getByMessage(row.id).count { it.state == FileStates.CACHED })
        vm.downloadAll(row)
        vm.batches.value[row.id]?.join()
        assertEquals(3, gets)
        assertTrue(db.fileDao().getByMessage(row.id).all { it.state == FileStates.CACHED })
        assertTrue(vm.batches.value.isEmpty())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun saveCopyPreparesOriginalOnceAndKeepsTheChosenDocumentSeparate() = runBlocking {
        val picker = requireNotNull(vm.prepareCopy(fileId))
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker.action)
        assertEquals("document.txt", picker.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("text/plain", picker.type)
        assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE))
        val destination = Uri.parse("content://chosen-folder/独立副本.txt")
        val output = java.io.ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(destination, output)
        vm.saveCopy(fileId, null).join()
        assertEquals(0, output.size())
        assertNotNull(vm.prepareCopy(fileId))
        vm.saveCopy(fileId, destination).join()
        val cached = db.fileDao().getById(fileId)!!.cachePath!!
        assertNotEquals(destination.toString(), cached)
        assertTrue(File(cached).delete())
        assertTrue(content.contentEquals(output.toByteArray()))
        assertEquals(1, gets)
    }

    @Test fun failedDownloadDoesNotCreateAnEmptyDocument() = runBlocking {
        responseCode = 503
        assertNull(vm.prepareCopy(fileId))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun shareBatchWaitsForAllFilesAndGrantsReadInAttachmentOrder() = runBlocking {
        val row = batchRow()
        val second = row.files.single { it.idx == 1 }
        db.fileDao().upsert(second.copy(name = "第二个.pdf", mime = "application/pdf"))
        beforeResponse = { responseCode = if (gets == 1) 503 else 200 }
        vm.downloadAll(row, share = true)
        vm.batches.value[row.id]?.join()
        assertNull(shadowOf(app).nextStartedActivity)
        vm.downloadAll(row, share = true)
        vm.batches.value[row.id]?.join()
        assertEquals(3, gets)
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val intent = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND_MULTIPLE, intent.action)
        assertEquals("*/*", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        @Suppress("DEPRECATION")
        val streams = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals(2, streams.size)
        assertEquals(listOf("document.txt", "第二个.pdf"), streams.map { it.getQueryParameter("displayName") })
        assertEquals(streams, List(2) { intent.clipData!!.getItemAt(it).uri })
        assertTrue(streams.all { it.scheme == "content" })
    }

    @Test fun sharingSeveralMessagesKeepsOrderTextAndCachedFiles() = runBlocking {
        val original = db.messageDao().timelineFlow(1).first().single().copy(text = "会议记录")
        val second = db.messageDao().getById(original.id)!!.copy(id = "next", text = "设计图\n第二版")
        db.messageDao().upsert(second)
        db.fileDao().upsert(original.files.single().copy(fileId = UUID.randomUUID().toString(), messageId = second.id, name = "note.txt"))
        val next = db.messageDao().timelineFlow(2).first().single { it.id == second.id }
        vm.shareSelection(listOf(next, original))
        vm.batches.value[original.id]?.join()
        @Suppress("DEPRECATION")
        val share = shadowOf(app).nextStartedActivity.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND_MULTIPLE, share.action)
        val payload = SharePayload.from(share)
        assertEquals("设计图\n第二版\n\n会议记录", payload.text)
        assertEquals(listOf("note.txt", "document.txt"), payload.uris.map { it.getQueryParameter("displayName") })
        assertEquals(2, gets)
        assertTrue(vm.batches.value.isEmpty())

        vm.shareSelection(listOf(original, next.copy(files = emptyList())))
        vm.batches.value[original.id]?.join()
        @Suppress("DEPRECATION")
        val single = shadowOf(app).nextStartedActivity.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, single.action)
        assertEquals(1, SharePayload.from(single).uris.size)
        assertEquals("会议记录\n\n设计图\n第二版", single.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(2, gets)
    }

    @Test fun sharingMixedMessageSkipsItsFoldedAttachment() = runBlocking {
        val original = batchRow()
        val dao = db.messageDao()
        val revision = dao.getById(original.id)!!.copy(id = "revision")
        dao.upsert(revision)
        val file = original.files.single { it.fileId == fileId }
        db.fileDao().upsert(file.copy(fileId = UUID.randomUUID().toString(), messageId = revision.id,
            versionRoot = fileId, versionNumber = 2))
        // batchRow 从本机发送队列创建投递，发布前不应折叠。
        assertEquals(2, dao.timelineFlow(5, "PENDING").first().single().files.size)
        db.jobDao().delete(original.id)
        val mixed = dao.timelineFlow(5).first().single { it.id == original.id }
        assertEquals("second.txt", mixed.files.single().name)
        vm.shareSelection(listOf(mixed))
        vm.batches.value[mixed.id]?.join()
        @Suppress("DEPRECATION")
        val shared = shadowOf(app).nextStartedActivity.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("second.txt", SharePayload.from(shared).uris.single().getQueryParameter("displayName"))
        assertEquals(1, gets)
        assertEquals(FileStates.REMOTE, db.fileDao().getById(fileId)?.state)
    }

    @Test fun sharingAcrossRowsCannotSendAPartialSelection() = runBlocking {
        val row = db.messageDao().timelineFlow(1).first().single()
        val second = db.messageDao().getById(row.id)!!.copy(id = "other")
        db.messageDao().upsert(second)
        db.fileDao().upsert(row.files.single().copy(fileId = UUID.randomUUID().toString(), messageId = second.id))
        val rows = db.messageDao().timelineFlow(2).first()
        beforeResponse = { responseCode = if (gets == 2) 503 else 200 }
        vm.shareSelection(rows)
        vm.batches.value[row.id]?.join()
        assertEquals(2, gets)
        assertTrue(vm.batches.value.isEmpty())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun cancellingBatchDoesNotStartNextFile() = runBlocking {
        val row = batchRow()
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        beforeResponse = {
            started.complete(Unit)
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        vm.downloadAll(row)
        withTimeout(5000) { started.await() }
        val job = vm.batches.value.getValue(row.id)
        vm.downloadAll(row)
        release.countDown()
        withTimeout(5000) { job.join() }
        assertTrue(job.isCancelled)
        assertTrue(vm.batches.value.isEmpty())
        assertEquals(1, gets)
        assertTrue(db.fileDao().getByMessage(row.id).all { it.state == FileStates.REMOTE })
    }

    @Test fun oneClickDownloadsAndOpensThenSharesCachedFile() = runBlocking {
        vm.openFile(fileId)
        awaitAction()
        assertEquals(FileStates.CACHED, db.fileDao().getById(fileId)?.state)
        val shadow = shadowOf(app)
        val opened = shadow.nextStartedActivity
        assertNotNull(opened)
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("text/plain", opened.type)
        assertEquals("content", opened.data?.scheme)
        assertEquals(FileStates.CACHED, db.fileDao().getById(fileId)?.state)
        assertEquals(1, gets)
        vm.shareFile(fileId)
        awaitAction()
        val chooser = shadow.nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val shared = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, shared.action)
        assertEquals("text/plain", shared.type)
        assertTrue(shared.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        @Suppress("DEPRECATION")
        val uri = shared.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertEquals(opened.data, uri)
        assertEquals(uri, shared.clipData?.getItemAt(0)?.uri)
        assertEquals(1, gets)
    }

    @Test fun downloadErrorsPointToSettingsOrRefreshAndDismissOnRetry() = runBlocking {
        responseCode = 401
        vm.downloadFile(fileId)
        awaitAction()
        assertEquals("检查设置", vm.syncIssue.value?.actionText)
        responseCode = 404
        vm.downloadFile(fileId)
        awaitAction()
        assertEquals("刷新", vm.syncIssue.value?.actionText)
        assertTrue(vm.syncIssue.value!!.hint.contains("找不到附件"))
        responseCode = 200
        vm.downloadFile(fileId)
        awaitAction()
        assertNull(vm.syncIssue.value)
        assertEquals(FileStates.CACHED, db.fileDao().getById(fileId)!!.state)
    }

    @Test fun failedDownloadDoesNotLaunchAnAppAndCanBeRetried() = runBlocking {
        responseCode = 503
        vm.openFile(fileId)
        awaitAction()
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(FileStates.FAILED, db.fileDao().getById(fileId)?.state)
        responseCode = 200
        vm.openFile(fileId)
        awaitAction()
        assertEquals(Intent.ACTION_VIEW, shadowOf(app).nextStartedActivity.action)
    }

    @Test fun openingAnImageFromHistoryShowsItImmediatelyAfterDownload() = runBlocking {
        val file = db.fileDao().getById(fileId)!!
        db.fileDao().upsert(file.copy(name = "v2.png", mime = "image/png"))
        vm.openVersion(fileId)
        awaitAction()
        assertEquals("v2.png", vm.imagePreview.value?.selected?.name)
        assertEquals(1, gets)
    }

    @Test fun identifiesDownloadsEditedInTheSystemFolderWithoutReadingTheContent() = runBlocking {
        val uri = Uri.parse("content://documents/edited.txt")
        val file = db.fileDao().getById(fileId)!!.copy(cachePath = uri.toString(), cacheModifiedAt = 100L)
        fun metadata(size: Long, modified: Long) {
            val provider = object : androidx.core.content.FileProvider() {
                override fun query(
                    uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
                ) = android.database.MatrixCursor(arrayOf(android.provider.OpenableColumns.SIZE,
                    android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)).apply { addRow(arrayOf(size, modified)) }
            }
            org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("documents", provider)
        }
        metadata(file.size, 100L)
        assertNull(vm.editedDownload(file))
        metadata(file.size, 200L)
        assertEquals(uri, vm.editedDownload(file))
        metadata(file.size + 3, 100L)
        assertEquals(uri, vm.editedDownload(file.copy(cacheModifiedAt = null)))
        assertEquals(0, gets)
    }

    @Test fun imageDownloadWaitsForNextTapBeforeOpeningBuiltInPreview() = runBlocking {
        val file = db.fileDao().getById(fileId)!!
        db.fileDao().upsert(file.copy(name = "photo.png", mime = "image/png"))
        vm.openFile(fileId)
        awaitAction()
        assertNull(vm.imagePreview.value)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(FileStates.CACHED, db.fileDao().getById(fileId)?.state)
        vm.openFile(fileId)
        awaitAction()
        assertEquals("photo.png", vm.imagePreview.value?.selected?.name)
        assertEquals(db.fileDao().getById(fileId)?.cachePath, vm.imagePreview.value?.selected?.path)
        assertNull(shadowOf(app).nextStartedActivity)
        vm.dismissImagePreview()
        assertNull(vm.imagePreview.value)
        vm.openFile(fileId)
        awaitAction()
        assertEquals(1, gets)
    }

    @Test fun inspectStagedDocumentBeforeSending() {
        val draft = File(app.cacheDir, "staged-file").apply { writeBytes(content) }
        vm.previewAttachment(StagedFile(draft, "会议记录.txt"))
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals("content", intent.data?.scheme)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(draft.isFile)
        assertNull(vm.imagePreview.value)
        assertEquals(0, gets)
    }

    @Test fun galleryKeepsAttachmentOrderAndSkipsDocumentsAndCloudImages() = runBlocking {
        val first = File(app.cacheDir, "one.png").apply { writeBytes(content) }
        val second = File(app.cacheDir, "two.jpg").apply { writeBytes(content) }
        val original = db.fileDao().getById(fileId)!!
        val photo = original.copy(idx = 1, name = first.name, fileId = "one", sourcePath = first.path,
            sourceModifiedAt = first.lastModified(), state = FileStates.PENDING, mime = "image/png")
        db.fileDao().upsert(photo)
        db.fileDao().upsert(photo.copy(idx = 2, name = "cloud.png", fileId = "cloud", sourcePath = null))
        db.fileDao().upsert(photo.copy(idx = 3, name = second.name, fileId = "two", sourcePath = null,
            state = FileStates.CACHED, cachePath = second.path, mime = "image/jpeg"))
        vm.openFile("two")
        awaitAction()
        val gallery = vm.imagePreview.value!!
        assertEquals(1, gallery.initialIndex)
        assertEquals(listOf(first.path, second.path), gallery.images.map { it.path })
        vm.usePreview(gallery.images.first(), share = false)
        assertEquals("image/png", shadowOf(app).nextStartedActivity.type)
        assertEquals(0, gets)
    }

    @Test fun changedOrMissingPendingSourceDoesNotShareOpenOrDownload() = runBlocking {
        val source = File(app.cacheDir, "待发.txt").apply { writeBytes(content) }
        val file = db.fileDao().getById(fileId)!!.copy(state = FileStates.PENDING, sourcePath = source.path,
            sourceModifiedAt = source.lastModified())
        db.fileDao().upsert(file)
        source.appendText("已修改")
        vm.shareFile(fileId)
        awaitAction()
        assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(source.delete())
        vm.openFile(fileId)
        awaitAction()
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(FileStates.PENDING, db.fileDao().getById(fileId)?.state)
        assertEquals(0, gets)
    }

    @Test fun outgoingImagePreviewsSourceWithoutDownloading() = runBlocking {
        val source = File(app.cacheDir, "source.png").apply { writeBytes(content) }
        val file = db.fileDao().getById(fileId)!!
        db.fileDao().upsert(file.copy(name = "source.png", mime = "image/png", sourcePath = source.path,
            sourceModifiedAt = source.lastModified(), state = FileStates.PENDING))
        vm.openFile(fileId)
        awaitAction()
        assertEquals(source.path, vm.imagePreview.value?.selected?.path)
        vm.usePreview(vm.imagePreview.value!!.selected, share = true)
        val chooser = shadowOf(app).nextStartedActivity
        @Suppress("DEPRECATION")
        val intent = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("image/png", intent.type)
        vm.usePreview(vm.imagePreview.value!!.selected, share = false)
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals(intent.clipData!!.getItemAt(0).uri, opened.data)
        assertEquals(0, gets)
    }
}

// Android FileProvider uses '/' for canonical containment checks, which cannot match Windows
// host paths under Robolectric. These tests exercise downloads and outgoing intents, not the provider.
@Implements(value = androidx.core.content.FileProvider::class, isInAndroidSdk = false)
class HostFileProvider {
    companion object {
        @JvmStatic
        @Implementation
        fun getUriForFile(context: android.content.Context, authority: String, file: File): Uri {
            check(file.exists())
            return Uri.Builder().scheme("content").authority(authority).appendPath("downloads").appendPath(file.name).build()
        }
    }
}
