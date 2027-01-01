package com.minidrop.app

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.ExifInterface
import com.minidrop.app.ui.PreviewImages
import com.minidrop.app.ui.ImageGallery
import com.minidrop.app.ui.ImagePreviewContent
import com.minidrop.app.ui.ImagePreviewTarget
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.text.buildAnnotatedString
import com.minidrop.app.ui.searchExcerpt
import com.minidrop.app.ui.highlightMatches
import com.minidrop.app.ui.countNewShares
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.withTransaction
import com.minidrop.app.data.SettingsStore
import com.minidrop.app.data.AppTheme
import com.minidrop.app.data.db.FileEntity
import com.minidrop.app.data.db.MessageEntity
import com.minidrop.app.data.db.UploadJobEntity
import com.minidrop.app.data.db.MiniDropDatabase
import com.minidrop.app.ui.MiniDropTheme
import com.minidrop.app.ui.SettingsScreen
import com.minidrop.app.ui.ShareProgress
import com.minidrop.app.ui.directoryUrl
import com.minidrop.app.ui.TimelineScreen
import com.minidrop.app.ui.TimelineViewModel
import com.minidrop.app.core.FileStates
import com.minidrop.app.core.MessageJson
import com.minidrop.app.core.Ulid
import com.minidrop.app.core.UlidClock
import com.minidrop.app.sync.MaintenanceService
import com.minidrop.app.sync.SyncCoordinator
import com.minidrop.app.sync.UploadPump
import com.minidrop.app.sync.DownloadService
import com.minidrop.app.webdav.WebDavClient
import com.minidrop.app.webdav.DavStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "zh-rCN-w390dp-h844dp-mdpi")
class TimelineTest {
    private lateinit var db: MiniDropDatabase
    private lateinit var app: MiniDropApp

    @Before fun create() = runBlocking {
        app = MiniDropApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(app, RuntimeEnvironment.getApplication())
        db = Room.inMemoryDatabaseBuilder(app, MiniDropDatabase::class.java).build()
        val settings = SettingsStore(app)
        for ((field, service) in mapOf("db" to db, "settings" to settings))
            MiniDropApp::class.java.getDeclaredField(field).apply { isAccessible = true }.set(app, service)
        settings.save(SettingsStore.DEFAULT_ROOT_URL, "demo", "我的手机", 524288000, false)
        MiniDropApp::class.java.getDeclaredField("settingsSnapshot").apply { isAccessible = true }.set(app, settings.current())
        val incoming = MessageEntity("03", "2026-12", "desktop", "办公室电脑",
            "2026-12-27T09:23:00.000Z", "这是下午讨论的资料，带上最新的版本。", "in", "now")
        db.messageDao().upsert(incoming)
        db.messageDao().upsert(incoming.copy(id = "02", deviceName = "我的手机", direction = "out",
            text = "设计参考\nhttps://example.com/design", createdAt = "2026-12-27T09:16:00.000Z"))
        db.messageDao().upsert(incoming.copy(id = "01", text = null, createdAt = "2026-12-27T08:42:00.000Z"))
        val file = FileEntity("a", "03", 0, "设计方案_50%.PDF", 1340000, "application/pdf",
            null, "in", null, null, null, "remote")
        db.fileDao().upsert(file)
        db.fileDao().upsert(file.copy(fileId = "b", idx = 1, name = "进度表.xlsx", size = 86400, mime = null))
        db.fileDao().upsert(file.copy(fileId = "c", messageId = "01", name = "现场照片.JPG", mime = null))
        db.messageDao().addFavorite("02")
    }

    @After fun close() = db.close()

    @Test fun highlightingPreservesOriginalTextAndTreatsPunctuationLiterally() {
        val text = "设计_50%.PDF 和 设计_50%.pdf"
        val result = buildAnnotatedString { append(text); highlightMatches(text, "_50%.pdf") }
        assertEquals(text, result.text)
        assertEquals(listOf("_50%.PDF", "_50%.pdf"), result.spanStyles.map { text.substring(it.start, it.end) })
        assertTrue(buildAnnotatedString { append(text); highlightMatches(text, "") }.spanStyles.isEmpty())
    }

    @Test fun longTextSearchShowsHiddenMatchAndRetainsOriginalLink() {
        val url = "https://example.org/" + "design/".repeat(10) + "PLAN.pdf"
        val content = "会议记录\n".repeat(10) + url
        val text = buildAnnotatedString {
            append(content)
            addLink(androidx.compose.ui.text.LinkAnnotation.Url(url), content.indexOf(url), content.length)
            highlightMatches(content, "plan")
        }
        val excerpt = searchExcerpt(text, "plan")
        assertTrue(excerpt.text.startsWith("… "))
        assertEquals("PLAN", excerpt.spanStyles.single().let { excerpt.text.substring(it.start, it.end) })
        assertEquals(url, (excerpt.getLinkAnnotations(0, excerpt.length).single().item as androidx.compose.ui.text.LinkAnnotation.Url).url)
        assertSame(text, searchExcerpt(text, ""))
        assertSame(text, searchExcerpt(text, "会议"))
        assertEquals(content, text.text)
    }

    @Test fun filtersSearchBeforePageLimitAndFavoritesCascade() = runBlocking {
        val dao = db.messageDao()
        assertEquals("03", dao.timelineFlow(1, "FILES", "_50%.pdf").first().single().id)
        assertTrue(dao.timelineFlow(2, "FILES", "方案_5%").first().isEmpty())
        assertEquals("02", dao.timelineFlow(1, "TEXT", "手机").first().single().id)
        assertEquals("02", dao.timelineFlow(1, "FAVORITES", "DESIGN").first().single().id)
        assertEquals("01", dao.timelineFlow(1, "IMAGES").first().single().id)
        val previous = dao.getById("02")!!
        dao.delete("02")
        dao.upsert(previous)
        assertTrue(dao.timelineFlow(1, "FAVORITES").first().isEmpty())
    }

    @Test fun badgeCountsBatchWritesAndRemovalsEvenWhenFirstIdStaysTheSame() = runBlocking {
        val seen = db.messageDao().timelineFlow(20).first().first()
        val incoming = (23 downTo 4).map { seen.copy(id = it.toString().padStart(2, '0')) }
        assertEquals(0, countNewShares(incoming, null))
        assertEquals(1, countNewShares(listOf(incoming.first(), seen), seen))
        assertEquals(20, countNewShares(incoming + seen, seen))
        assertEquals(1, countNewShares(incoming.take(1), seen))
        assertEquals(0, countNewShares(incoming, incoming.first()))
        assertEquals(0, countNewShares(listOf(seen.copy(createdAt = "2026-11-01")), seen))
    }

    @Test fun olderResultsAndAttachmentsSurvivePaging() = runBlocking {
        val dao = db.messageDao()
        val prototype = dao.getById("03")!!
        db.withTransaction {
            repeat(505) {
                dao.upsert(prototype.copy(id = "new-" + it.toString().padStart(3, '0'), text = "另一条记录"))
            }
        }
        val first = dao.timelineFlow(201).first()
        assertEquals(201, first.size)
        assertTrue(first.all { it.files.isEmpty() })
        assertEquals(508, dao.timelineFlow(600).first().size)
        val old = dao.timelineFlow(1, "FILES", "方案_50%").first().single()
        assertEquals("03", old.id)
        assertEquals(505, dao.timelinePosition(old.createdAt, old.id))
        assertEquals(506, dao.timelinePosition(dao.getById("02")!!.createdAt, "02"))
        assertEquals(setOf("a", "b"), old.files.map { it.fileId }.toSet())
        assertEquals("02", dao.timelineFlow(1, "FAVORITES").first().single().id)
    }

    @Test fun settingsNormalizeDirectoryAndRejectInvalidServers() {
        assertEquals(directoryUrl("https://dav.example.com/drop/"), directoryUrl(" HTTPS://DAV.EXAMPLE.COM:443/drop "))
        assertNotEquals(directoryUrl("https://dav.example.com/drop/"), directoryUrl("https://dav.example.com/Drop/"))
        for (url in listOf("http://example.com", "https://user@host", "https://a?key", "https://a#section", ""))
            assertNull(directoryUrl(url))
    }

    @Test fun appearanceIsSavedOnlyAsALocalPreference() = runBlocking {
        val original = app.settings.current()
        assertEquals(AppTheme.SYSTEM, original.theme)
        assertFalse(original.autoSendPhotos)
        assertFalse(original.useSystemProxy)
        app.settings.save(original.rootUrl, original.account, original.deviceName,
            original.maxFileBytes, original.notifyOnSend, theme = AppTheme.DARK, useSystemProxy = true, autoSendPhotos = true)
        val updated = app.settings.current()
        assertEquals(AppTheme.DARK, updated.theme)
        assertTrue(updated.autoSendPhotos)
        assertTrue(updated.useSystemProxy)
        assertEquals(original.rootUrl, updated.rootUrl)
        assertEquals(original.account, updated.account)
        assertEquals(3L, db.messageDao().count())
    }

    @Test fun proxyIsOptInForWebDav() {
        fun client(useSystemProxy: Boolean): OkHttpClient {
            val dav = WebDavClient("https://example.invalid/", "test", { "" }, useSystemProxy = useSystemProxy)
            return WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.get(dav) as OkHttpClient
        }
        assertSame(java.net.Proxy.NO_PROXY, client(false).proxy)
        assertNull(client(true).proxy)
        assertSame(java.net.ProxySelector.getDefault(), client(true).proxySelector)
    }

    private fun fakeDav(code: Int, body: ByteArray) = fakeDav { _, _ -> code to body }

    private fun fakeDav(retryAfter: String? = null, response: (String, String) -> Pair<Int, ByteArray>): WebDavClient {
        val client = WebDavClient("https://dav.example.com/", "demo", { "demo" })
        val stub = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val (code, body) = response(chain.request().method, url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: ""))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .apply { if (retryAfter != null) header("Retry-After", retryAfter) }
                .body(body.toResponseBody()).build()
        }.build()
        WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }.set(client, stub)
        return client
    }

    private fun listing(name: String, description: String = "") = """
        <D:multistatus xmlns:D="DAV:">
          <D:response><D:href>/items/$name</D:href><D:propstat><D:prop><D:getcontentlength>1</D:getcontentlength></D:prop></D:propstat></D:response>
          <D:responsedescription>$description</D:responsedescription>
        </D:multistatus>
    """.trimIndent().toByteArray()

    @Test fun listingFollowsRelativeLinksInXmlAndPlainText() = runBlocking {
        val requests = mutableListOf<String>()
        val dav = fakeDav { _, url ->
            requests.add(url)
            when (url) {
                "/items/" -> 207 to listing("1.json", "<a href=\"?page=2&amp;source=timeline\">next</a>")
                "/items/?page=2&source=timeline" -> 207 to listing("2.json", "/items/?page=3")
                "/items/?page=3" -> 207 to listing("3.json")
                else -> 404 to byteArrayOf()
            }
        }
        val (result, items) = dav.propfindDir("items")
        assertTrue(result.ok)
        assertEquals(listOf("1.json", "2.json", "3.json"), items.map { it.name })
        assertEquals(3, requests.size)
    }

    @Test fun listingRejectsRepeatedOrUnrelatedPagesWithoutReturningHalfAResult() = runBlocking {
        for (next in listOf("/items/", "https://other.invalid/items/", "https://dav.example.com:9443/items/")) {
            var requests = 0
            val dav = fakeDav { _, _ -> requests++; 207 to listing("1.json", next) }
            val (result, items) = dav.propfindDir("items")
            assertEquals(DavStatus.PROTOCOL_ERROR, result.status)
            assertTrue(items.isEmpty())
            assertEquals(1, requests)
        }
    }

    @Test fun missingContinuationMustNotLookLikeAnEmptyDirectory() = runBlocking {
        val dav = fakeDav { _, path ->
            if (path == "/items/") 207 to listing("1.json", "?page=2") else 404 to byteArrayOf()
        }
        val (result, items) = dav.propfindDir("items")
        assertEquals(DavStatus.PROTOCOL_ERROR, result.status)
        assertTrue(items.isEmpty())
        assertEquals(DavStatus.NOT_FOUND, dav.propfindDir("missing").first.status)
    }

    @Test fun failedFirstScanLeavesHistoryUninitialized() = runBlocking {
        val sync = SyncCoordinator(db, { fakeDav(503, byteArrayOf()) }) { 1000L }
        val refresh = sync.refresh()
        assertTrue(refresh.scanError)
        assertEquals("SERVER", refresh.scanErrorCode)
        assertNull(db.metaDao().get(SyncCoordinator.K_INITIALIZED))
        assertNull(db.metaDao().get(SyncCoordinator.K_LAST_REFRESH))
    }

    @Test fun refreshExplainsAuthenticationAndRateLimits() = runBlocking {
        for ((code, hint) in listOf(401 to "应用密码", 429 to "频繁")) {
            val sync = SyncCoordinator(db, { fakeDav(code, byteArrayOf()) }) { 1000L }
            val reason = com.minidrop.app.ui.transferError(sync.refresh().scanErrorCode)
            assertTrue(reason, reason.contains(hint))
        }
        assertEquals(3L, db.messageDao().count())
    }

    @Test fun retryAfterSupportsSecondsAndHttpDates() = runBlocking {
        val limited = fakeDav("45") { _, _ -> 503 to byteArrayOf() }.getBytes("item").first
        assertEquals(DavStatus.RATE_LIMITED, limited.status)
        assertEquals(45000L, limited.retryAfter)
        val next = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(1)
        val date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(next)
        val dated = fakeDav(date) { _, _ -> 503 to byteArrayOf() }.getBytes("item").first
        assertEquals(DavStatus.RATE_LIMITED, dated.status)
        assertTrue(dated.retryAfter!! in 50000L..60000L)
    }

    @Test fun olderPageFillsTheGapBetweenTwoRefreshes() = runBlocking {
        db.messageDao().deleteAll()
        val start = System.currentTimeMillis()
        val ids = List(55) { Ulid.newUlidAt(start + it) }
        val month = UlidClock.monthOf(ids.first())
        val device = java.util.UUID.randomUUID().toString()
        val fetched = mutableListOf<String>()
        var visible = 20
        var unavailable = true
        val dav = fakeDav { method, path ->
            when {
                method == "PROPFIND" && path == "/items/$month/" -> {
                    val entries = ids.take(visible).joinToString("") {
                        "<D:response><D:href>/items/$month/$it.json</D:href></D:response>"
                    }
                    207 to """<D:multistatus xmlns:D="DAV:">$entries</D:multistatus>""".toByteArray()
                }
                method == "GET" -> {
                    val id = path.substringAfterLast('/').removeSuffix(".json")
                    if (unavailable && id == ids[25]) return@fakeDav 503 to byteArrayOf()
                    fetched += id
                    200 to MessageJson.serialize(MessageJson.Draft(id, device, "手机",
                        com.minidrop.app.data.db.nowUtcString(), "消息 $id", null))
                }
                else -> 404 to byteArrayOf()
            }
        }
        fun sync() = SyncCoordinator(db, { dav }) { 1000L }
        assertEquals(20, sync().refresh().added)
        val cursor = db.metaDao().get(SyncCoordinator.K_CURSOR_BEFORE_ID)
        visible = 55
        assertEquals(20, sync().refresh().added)
        assertEquals(cursor, db.metaDao().get(SyncCoordinator.K_CURSOR_BEFORE_ID))
        val page = sync().loadOlder()
        assertEquals(14, page.added)
        assertEquals(setOf(ids[25]), page.retryIds)
        val pageMonth = db.metaDao().get(SyncCoordinator.K_CURSOR_MONTH)
        val pageBefore = db.metaDao().get(SyncCoordinator.K_CURSOR_BEFORE_ID)
        unavailable = false
        assertEquals(1, sync().loadOlder(page.retryIds).added)
        assertEquals(pageMonth, db.metaDao().get(SyncCoordinator.K_CURSOR_MONTH))
        assertEquals(pageBefore, db.metaDao().get(SyncCoordinator.K_CURSOR_BEFORE_ID))
        assertEquals(55L, db.messageDao().count())
        assertEquals(ids, fetched.sorted())
    }

    @Test fun switchingDatasetWaitsForTransfersAndKeepsHistoryIfSavingFails() = runBlocking {
        val dav = fakeDav(404, ByteArray(0))
        val pump = UploadPump(db, { dav }) { 1000L }
        val sync = SyncCoordinator(db, { dav }) { 1000L }
        for ((field, value) in mapOf("pump" to pump, "sync" to sync))
            MiniDropApp::class.java.getDeclaredField(field).apply { isAccessible = true }.set(app, value)

        pump.mutex.lock()
        assertFalse(app.switchDataset { fail("Cannot change accounts during upload") })
        pump.mutex.unlock()
        sync.mutex.lock()
        assertFalse(app.switchDataset { fail("Cannot change accounts during sync") })
        sync.mutex.unlock()
        try {
            app.switchDataset {
                assertTrue(pump.mutex.isLocked && sync.mutex.isLocked)
                throw java.io.IOException("Save failed")
            }
            fail("Missing save failure")
        } catch (_: java.io.IOException) { }
        assertNotNull(db.messageDao().getById("02"))
        assertFalse(pump.mutex.isLocked || sync.mutex.isLocked)
    }

    @Test fun maintenanceSkipsFreshItemsAndOnlyCountsSuccessfulDeletes() = runBlocking {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(90)
        val fresh = Ulid.newUlidAt(cutoff + 300000L)
        val old = Ulid.newUlidAt(cutoff - 300000L)
        val month = UlidClock.monthOf(old)
        val listing = """<D:multistatus xmlns:D="DAV:">
            <D:response><D:href>/items/$month/$old.json</D:href></D:response>
            <D:response><D:href>/items/$month/$fresh.json</D:href></D:response>
            </D:multistatus>""".toByteArray()
        var deletes = 0
        val requests = mutableListOf<String>()
        val dav = fakeDav { method, path ->
            requests += path
            when {
                method == "PROPFIND" && path == "/items/$month/" -> 207 to listing
                method == "GET" && path.endsWith("/$old.json") -> 200 to "{broken".toByteArray()
                method == "DELETE" -> (if (++deletes == 1) 503 else 204) to ByteArray(0)
                else -> 404 to ByteArray(0)
            }
        }
        val service = MaintenanceService(db, { dav }, { 1000L }, SyncCoordinator(db, { dav }) { 1000L })
        val first = service.maintain()
        assertFalse(first.scanError)
        assertEquals(0, first.processed)
        assertEquals(1, first.failed)
        assertNull(db.metaDao().get(SyncCoordinator.K_LAST_MAINTENANCE))
        val second = service.maintain()
        assertEquals(1, second.processed)
        assertEquals(0, second.failed)
        assertNotNull(db.metaDao().get(SyncCoordinator.K_LAST_MAINTENANCE))
        assertEquals(2, deletes)
        assertTrue(requests.none { it.contains(fresh) })
    }

    @Test fun cancelDuringDownloadPreservesPartAndCanRetryOnServerIgnoringRange() = runBlocking {
        val data = ByteArray(86400) { it.toByte() }
        val dav = fakeDav(200, data)
        val service = DownloadService(app, db, { dav })
        val request = launch {
            val current = coroutineContext[Job]!!
            service.download("b") { if (it > 0) current.cancel() }
        }
        request.join()
        assertTrue(request.isCancelled)
        assertEquals(FileStates.REMOTE, db.fileDao().getById("b")!!.state)
        val part = DownloadService.partialFile(app, "b")
        assertTrue(part.length() in 1L until data.size.toLong())
        val progress = mutableListOf<Int>()
        val result = service.download("b") { progress.add(it) } as DownloadService.Result.Ok
        assertTrue(progress.first() in 1..99)
        assertFalse(part.exists())
        assertEquals(100, progress.last())
        assertEquals(FileStates.CACHED, db.fileDao().getById("b")!!.state)
        assertArrayEquals(data, File(result.cachePath).readBytes())
    }

    @Test fun connectionPoolIsSharedButCredentialsStayWithTheirAccount() = runBlocking {
        val headers = mutableListOf<String?>()
        val names = listOf("first", "第二台")
        val pools = names.map { name ->
            val dav = WebDavClient("https://dav.example.com/", name, { "demo" })
            val field = WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }
            val client = field.get(dav) as OkHttpClient
            val stub = client.newBuilder().addInterceptor { chain ->
                headers.add(chain.request().header("Authorization"))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("ok".toByteArray().toResponseBody()).build()
            }.build()
            field.set(dav, stub)
            assertTrue(dav.getBytes("test").first.ok)
            client.connectionPool
        }
        assertSame(pools.first(), pools.last())
        assertEquals(names.map { okhttp3.Credentials.basic(it, "demo", Charsets.UTF_8) }, headers)
    }

    @Test fun onlyDirectoryCreationAcceptsMethodNotAllowed() = runBlocking {
        val dav = fakeDav(405, byteArrayOf())
        assertTrue(dav.mkCol("items/").ok)
        assertFalse(dav.delete("items/example").ok)
        val result = DownloadService(app, db, { dav }).download("b")
        assertTrue(result is DownloadService.Result.Fail)
        assertEquals(FileStates.FAILED, db.fileDao().getById("b")!!.state)
    }

    @Test fun versionMigrationKeepsLegacyFilesAndFavorites() = runBlocking {
        val sqlite = db.openHelper.writableDatabase
        db.messageDao().addFavorite("03")
        val old = db.fileDao().getById("a")!!
        sqlite.execSQL("ALTER TABLE files RENAME TO files_before")
        sqlite.execSQL("""CREATE TABLE files AS SELECT file_id, message_id, idx, name, size, mime, sha256,
            direction, source_path, source_modified_at, cache_path, state FROM files_before""")
        sqlite.execSQL("DROP TABLE files_before")
        MiniDropDatabase.MIGRATION_2_3.migrate(sqlite)
        MiniDropDatabase.MIGRATION_3_4.migrate(sqlite)
        assertEquals(old, db.fileDao().versions("a").single().file)
        assertEquals(2, db.messageDao().timelineFlow(5, "FAVORITES").first().first { it.id == "03" }.files.size)
    }

    @Test fun favoriteMigrationPreservesExistingMessagesAndFiles() = runBlocking {
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("DROP TABLE favorites")
        MiniDropDatabase.MIGRATION_1_2.migrate(sqlite)
        val dao = db.messageDao()
        assertEquals(3L, dao.count())
        assertEquals(2, db.fileDao().getByMessage("03").size)
        dao.addFavorite("01")
        assertEquals("01", dao.timelineFlow(5, "FAVORITES").first().single().id)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun portraitCameraPhotoIsRotatedForThumbnailAndPreview() {
        val photo = File.createTempFile("camera", ".jpg", app.cacheDir)
        try {
            val pixels = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
            photo.outputStream().use { assertTrue(pixels.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            ExifInterface(photo.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val thumbnail = PreviewImages.load(app, photo.absolutePath, 32)!!
            assertEquals(16, thumbnail.width)
            assertEquals(32, thumbnail.height)
            val preview = PreviewImages.load(app, photo.absolutePath, 2048)!!
            assertEquals(32, preview.width)
            assertEquals(64, preview.height)
        } finally { photo.delete() }
    }

    private fun sampleHistory() = runBlocking {
        val base = java.util.UUID.randomUUID().toString()
        val latest = java.util.UUID.randomUUID().toString()
        listOf("论文初稿", "修订摘要和目录", "补充实验数据").forEachIndexed { i, note ->
            val time = java.time.Instant.now().minusSeconds((2 - i) * 93600L + 600)
            val mid = Ulid.newUlid(time.toEpochMilli())
            val fid = when (i) { 0 -> base; 2 -> latest; else -> java.util.UUID.randomUUID().toString() }
            db.messageDao().upsert(MessageEntity(mid, UlidClock.monthOf(mid), "desktop",
                if (i == 1) "我的手机" else "我的电脑", time.toString(), note, "in", "now"))
            db.fileDao().upsert(FileEntity(fid, mid, 0, "毕业论文.docx", 1900000L + i * 300000, null,
                null, "in", null, null, null, FileStates.REMOTE, base.takeIf { i > 0 }, i + 1))
        }
        db.fileDao().versions(latest)
    }

    @Test fun foldsBeforePagingAndKeepsOldVersionsReachable() = runBlocking {
        val (v3, v2, v1) = sampleHistory().map { it.file }
        val dao = db.messageDao()
        dao.addFavorite(v1.messageId)
        val page = dao.timelineFlow(4).first()
        assertEquals(setOf(v3.messageId, "03", "02", "01"), page.map { it.id }.toSet())
        assertEquals(3, dao.timelineFlow(5, "FILES").first().size)
        assertEquals(v1.messageId, dao.timelineFlow(1, query = "论文初稿").first().single().id)
        assertTrue(dao.timelineFlow(5, "FAVORITES").first().any { it.id == v1.messageId })
        val context = dao.timelineFlow(10, contextId = v1.messageId).first()
        assertTrue(context.any { it.id == v1.messageId })
        assertTrue(context.none { it.id == v2.messageId })
        dao.delete(v3.messageId)
        assertTrue(dao.timelineFlow(5).first().any { it.id == v2.messageId })
        dao.delete(v2.messageId)
        assertTrue(dao.timelineFlow(5).first().single { it.id == v1.messageId }.favorite)
    }

    @Test fun foldedImagesDoNotMatchTheImageFilterOrHideSiblingAttachments() = runBlocking {
        val dao = db.messageDao()
        val files = db.fileDao()
        val photo = files.getById("c")!!
        files.upsert(photo.copy(fileId = "extra", idx = 1, name = "备注.txt"))
        dao.upsert(dao.getById("03")!!.copy(id = "04"))
        files.upsert(photo.copy(fileId = "revision", messageId = "04", versionRoot = "c", versionNumber = 2))
        val original = dao.timelineFlow(5).first().single { it.id == "01" }
        assertEquals("extra", original.files.single().fileId)
        assertEquals("04", dao.timelineFlow(5, "IMAGES").first().single().id)
        assertEquals(2, dao.timelineFlow(5, query = "现场照片").first().single { it.id == "01" }.files.size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(shadows = [HostFileProvider::class])
    fun renderTimeline() {
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val vm = TimelineViewModel(app)
        try {
            vm.input.setTextAndPlaceCursorAtEnd("发到我的手机")
            var settingsOpened = false
            val fontScale = androidx.compose.runtime.mutableFloatStateOf(1f)
            @Composable
            fun FontSizePreview(content: @Composable () -> Unit) {
                // A device font change recreates the UI. Keep separate composition and layout state per size.
                val scale = fontScale.floatValue
                rememberSaveableStateHolder().SaveableStateProvider(scale) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, scale), content = content)
                }
            }
            activity.setContent {
                FontSizePreview { MiniDropTheme { TimelineScreen({ settingsOpened = true }, vm) } }
            }
            val root = activity.findViewById<View>(android.R.id.content)
            val main = shadowOf(Looper.getMainLooper())
            val end = System.currentTimeMillis() + 5000
            do {
                main.idleFor(32, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            } while ((!vm.uiState.value.configured || vm.uiState.value.timeline.size != 3) && System.currentTimeMillis() < end)
            assertEquals(3, vm.uiState.value.timeline.size)

            fun advance(ms: Int) {
                // Give the frame clock individual vsyncs so springs, ripples and popups settle.
                repeat((ms + 15) / 16) { main.idleFor(16, TimeUnit.MILLISECONDS) }
            }
            fun capture(name: String, width: Int = 390, height: Int = 844, sampleX: Int = 15, sampleY: Int = 15,
                        overlay: View? = null): Int {
                root.layoutParams = root.layoutParams.apply { this.width = width; this.height = height }
                advance(400)
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                root.draw(canvas)
                overlay?.let {
                    it.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    it.layout(0, 0, width, height)
                    it.draw(canvas)
                }
                assertNotEquals("Missing content in $name", 0, bitmap.getPixel(width / 2, height / 2))
                if (name.startsWith("android-share")) assertEquals(0, bitmap.getPixel(15, 15))
                else assertNotEquals(0, bitmap.getPixel(15, 15))
                val output = File("build/reports/minidrop-ui/$name.png")
                output.parentFile!!.mkdirs()
                output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val background = bitmap.getPixel(sampleX, sampleY)
                bitmap.recycle()
                return background
            }

            capture("android")
            capture("android-landscape", 844, 390)
            capture("android-tablet", 1180, 780)
            fontScale.floatValue = 2f
            capture("android-large", 320, 700)
            fontScale.floatValue = 1f
            capture("android-narrow", 320, 640)
            fun tap(x: Float, y: Float, target: View = root) {
                val down = SystemClock.uptimeMillis()
                for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    target.dispatchTouchEvent(event)
                    event.recycle()
                    advance(32)
                }
            }
            fun waitUntil(check: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 5000
                while (!check() && System.currentTimeMillis() < deadline) {
                    main.idleFor(32, TimeUnit.MILLISECONDS)
                    Thread.sleep(10)
                }
                assertTrue(check())
            }
            // Interact with the real card, including its child link and file buttons.
            fun gesture(start: Float, end: Float, y: Float, snapshot: String? = null) {
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, x: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    root.dispatchTouchEvent(event)
                    event.recycle()
                    main.idleFor(32, TimeUnit.MILLISECONDS)
                }
                send(MotionEvent.ACTION_DOWN, start)
                if (start == end) {
                    val longPress = android.view.ViewConfiguration.getLongPressTimeout() + 160
                    repeat(longPress / 16) {
                        Thread.sleep(16)
                        main.idleFor(16, TimeUnit.MILLISECONDS)
                    }
                } else for (step in 1..8) send(MotionEvent.ACTION_MOVE, start + (end - start) * step / 8f)
                if (snapshot != null) capture(snapshot)
                send(MotionEvent.ACTION_UP, end)
                main.idleFor(500, TimeUnit.MILLISECONDS)
            }
            root.layoutParams = root.layoutParams.apply { width = 390; height = 844 }
            capture("android")
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            val messages = vm.uiState.value.timeline
            tap(220f, 32f)
            assertEquals(com.minidrop.app.ui.LanActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            fun copied() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            tap(261f, 152f)
            assertEquals(messages.first().text, copied())
            gesture(75f, 215f, 383f, "android-swipe-copy")
            assertEquals(messages[1].text, copied())
            gesture(190f, 160f, 151f)
            assertFalse(vm.uiState.value.timeline.first().favorite)
            gesture(205f, 68f, 151f, "android-swipe-favorite")
            waitUntil { vm.uiState.value.timeline.first().favorite }
            gesture(205f, 68f, 151f)
            waitUntil { !vm.uiState.value.timeline.first().favorite }

            gesture(87f, 87f, 152f)
            assertFalse("Long press must not open the actions sheet",
                org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true)
            tap(90f, 445f)
            capture("android-selection")
            tap(70f, 802f)
            assertEquals(messages[0].text + "\n\n" + messages[1].text, copied())
            assertEquals("发到我的手机", vm.input.text.toString())
            gesture(88f, 88f, 152f)
            tap(275f, 32f)
            capture("android-selection-all")
            tap(336f, 802f)
            advance(320)
            val deletion = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
            assertTrue(deletion.isShowing)
            capture("android-selection-delete", overlay = deletion.window!!.decorView)
            (deletion as androidx.activity.ComponentDialog).onBackPressedDispatcher.onBackPressed()
            advance(300)
            assertEquals(3, vm.uiState.value.timeline.size)
            tap(195f, 802f)
            waitUntil { vm.uiState.value.timeline.count { it.favorite } == 3 }
            gesture(88f, 88f, 152f)
            tap(90f, 572f)
            tap(195f, 802f)
            waitUntil { vm.uiState.value.timeline.filter { it.favorite }.map { it.id } == listOf("02") }
            vm.dismissStatus()
            advance(500)
            tap(266f, 35f)
            advance(350)
            val editorView = ((root as android.view.ViewGroup).getChildAt(0) as android.view.ViewGroup).getChildAt(0)
            val searchEditor = requireNotNull(editorView.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
            assertTrue(searchEditor.commitText("设计", 1))
            waitUntil { vm.uiState.value.query == "设计" && vm.uiState.value.timeline.size == 2 }
            capture("android-search")
            gesture(87f, 87f, 152f)
            activity.onBackPressedDispatcher.onBackPressed()
            main.idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals("设计", vm.uiState.value.query)
            tap(350f, 32f)
            waitUntil { vm.uiState.value.query.isEmpty() && vm.uiState.value.timeline.size == 3 }
            assertEquals("发到我的手机", vm.input.text.toString())
            advance(400)
            tap(343f, 385f)
            advance(650)
            val sheet = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
            assertTrue(sheet.isShowing)
            val menu = sheet.window!!.decorView
            capture("android-actions", overlay = menu)
            tap(110f, 636f, menu)
            advance(250)
            assertEquals("https://example.com/design", copied())
            assertFalse(sheet.isShowing)
            vm.dismissStatus()
            vm.input.setTextAndPlaceCursorAtEnd("")
            capture("android-compose-empty")
            tap(305f, 805f)
            val photos = shadowOf(activity).nextStartedActivityForResult
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, photos.intent.action)
            assertTrue(photos.intent.getBooleanExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, false))
            shadowOf(activity).receiveResult(photos.intent, android.app.Activity.RESULT_CANCELED, null)
            val note = "明天的拍摄安排\n9:30 在展厅见面。\n记得带相机、读卡器和充电器。"
            vm.input.setTextAndPlaceCursorAtEnd(note)
            advance(250)
            tap(303f, root.height - 37f)
            val writing = capture("android-editor", sampleX = 220, sampleY = 703)
            tap(86f, root.height - 37f)
            val morePhotos = shadowOf(activity).nextStartedActivityForResult
            assertEquals(photos.intent.action, morePhotos.intent.action)
            shadowOf(activity).receiveResult(morePhotos.intent, android.app.Activity.RESULT_CANCELED, null)
            activity.onBackPressedDispatcher.onBackPressed()
            val folded = capture("android-editor-folded", sampleX = 220, sampleY = 703)
            assertNotEquals("Expanded editor must give the draft more room", writing, folded)
            assertEquals(note, vm.input.text.toString())
            vm.input.setTextAndPlaceCursorAtEnd("发到我的手机")
            root.layoutParams = root.layoutParams.apply { width = -1; height = -1 }
            var statusCode = 401
            var scans = 0
            val dav = fakeDav { _, _ -> scans++; statusCode to byteArrayOf() }
            MiniDropApp::class.java.getDeclaredField("sync").apply { isAccessible = true }
                .set(app, SyncCoordinator(db, { dav }) { 1000L })
            vm.refresh()
            waitUntil { vm.syncIssue.value?.needsSettings == true && !vm.uiState.value.busy }
            fontScale.floatValue = 2f
            capture("android-sync-auth-large", 320, 700)
            fontScale.floatValue = 1f
            capture("android-sync-auth-narrow", 320, 640)
            capture("android-sync-auth")
            tap(295f, 138f)
            assertTrue(settingsOpened)
            assertNull(vm.syncIssue.value)
            settingsOpened = false
            statusCode = 503
            vm.refresh()
            waitUntil { vm.syncIssue.value?.needsSettings == false && !vm.uiState.value.busy }
            capture("android-sync-retry")
            tap(295f, 138f)
            waitUntil { scans == 3 && vm.syncIssue.value != null }
            advance(150)
            tap(354f, 138f)
            assertNull(vm.syncIssue.value)
            assertEquals(3, vm.uiState.value.timeline.size)
            assertEquals("发到我的手机", vm.input.text.toString())
            tap(root.width * 0.75f, 84f)
            waitUntil { vm.uiState.value.timeline.singleOrNull()?.id == "02" }
            capture("android-favorites")
            tap(65f, 137f)
            waitUntil { vm.uiState.value.timeline.size == 3 }
            capture("android-context")
            assertEquals("发到我的手机", vm.input.text.toString())
            runBlocking {
                db.jobDao().insert(UploadJobEntity("02", "failed", 1, null, 0, 0, "AUTH", null, "now", "now"))
            }
            waitUntil { vm.hasUploadFailures.value }
            // Room may trigger a new layout at the simulated device width after a narrow capture.
            tap(root.width - 36f, 84f)
            waitUntil { vm.uiState.value.timeline.singleOrNull()?.id == "02" }
            fontScale.floatValue = 2f
            root.layoutParams = root.layoutParams.apply { width = 320; height = 700 }
            advance(400)
            tap(255f, 142f)
            waitUntil { vm.uiState.value.filter == com.minidrop.app.ui.TimelineFilter.PENDING }
            capture("android-large-retry", 320, 700)
            fontScale.floatValue = 1f
            capture("android-retry", 320, 640)
            tap(115f, 184f)
            assertTrue("An authentication failure must offer a settings shortcut", settingsOpened)
            val retryTime = System.currentTimeMillis() + 120000
            runBlocking {
                db.jobDao().setState("02", "retry_wait", 1, retryTime, "SERVER", null, "now")
                assertEquals(retryTime, db.jobDao().nextRetryWaitAt(0))
            }
            waitUntil { vm.uiState.value.timeline.singleOrNull()?.jobNextAttemptAt == retryTime && !vm.hasUploadFailures.value }
            capture("android-retry-time", 320, 640)
            runBlocking {
                db.jobDao().delete("02")
                db.messageDao().upsert(db.messageDao().getById("02")!!.copy(id = "04", text = "下午讨论用的资料。"))
                db.fileDao().upsert(FileEntity("lost", "04", 0, "报价清单.pdf", 98304, "application/pdf",
                    null, "out", File(app.filesDir, "missing").path, 0L, null, "pending"))
                db.jobDao().insert(UploadJobEntity("04", "failed", 1, null, 0, 98304, "SOURCE_MISSING",
                    "「报价清单.pdf」的本机副本已丢失，请重新添加到草稿发送", "now", "now"))
            }
            waitUntil { vm.hasUploadFailures.value && vm.uiState.value.timeline.singleOrNull()?.id == "04" }
            capture("android-missing")
            capture("android-missing-narrow", 320, 640)
            tap(260f, 275f)
            val picker = shadowOf(activity).nextStartedActivityForResult
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, picker.intent.action)
            shadowOf(activity).receiveResult(picker.intent, android.app.Activity.RESULT_CANCELED, null)
            assertEquals("发到我的手机", vm.input.text.toString())
            assertEquals("04", vm.uiState.value.timeline.single().id)
            runBlocking { db.messageDao().delete("04") }
            waitUntil { !vm.hasUploadFailures.value && vm.uiState.value.timeline.isEmpty() }
            tap(30f, 84f)
            waitUntil { vm.uiState.value.timeline.size == 3 }
            activity.setContent { MiniDropTheme(darkTheme = true) { TimelineScreen({}, vm) } }
            capture("android-dark")
            @Suppress("UNCHECKED_CAST")
            val ready = MiniDropApp::class.java.getDeclaredField("ready").apply { isAccessible = true }
                .get(app) as kotlinx.coroutines.CompletableDeferred<Unit>
            ready.complete(Unit)
            // Deliver a picture through the same input connection used by an Android keyboard.
            val imageUri = android.net.Uri.parse("content://drafts/分享截图.png")
            val pixels = Bitmap.createBitmap(36, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff227ad9.toInt()) }
            val png = java.io.ByteArrayOutputStream().apply { pixels.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
            pixels.recycle()
            shadowOf(app.contentResolver).registerInputStreamSupplier(imageUri) { png.inputStream() }
            tap(110f, root.height - 35f)
            val compose = ((root as android.view.ViewGroup).getChildAt(0) as android.view.ViewGroup).getChildAt(0)
            val editor = android.view.inputmethod.EditorInfo()
            val connection = requireNotNull(compose.onCreateInputConnection(editor)) { "Missing draft input connection" }
            val image = android.view.inputmethod.InputContentInfo(imageUri,
                android.content.ClipDescription("截图", arrayOf("image/png")), null)
            assertTrue(connection.commitContent(image, 0, null))
            waitUntil { vm.uiState.value.attachments.size == 1 && !vm.uiState.value.sending }
            val pasted = vm.uiState.value.attachments.single()
            assertEquals("分享截图.png", pasted.displayName)
            assertTrue(png.contentEquals(pasted.file.readBytes()))
            assertEquals("发到我的手机", vm.input.text.toString())
            capture("android-pasted-image")
            vm.clearAttachments()
            waitUntil { vm.uiState.value.attachments.isEmpty() }
            val uris = listOf("brief.pdf", "schedule.xlsx").map { android.net.Uri.parse("content://drafts/$it") }
            uris.forEach { uri ->
                shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { "draft".byteInputStream() }
            }
            vm.onFilesPicked(uris)
            waitUntil { vm.uiState.value.attachments.size == 2 && !vm.uiState.value.sending }
            capture("android-composer")
            val originalDraft = vm.uiState.value.attachments
            gesture(88f, 88f, 152f)
            tap(84f, 450f)
            capture("android-selection-dark")
            activity.onBackPressedDispatcher.onBackPressed()
            advance(250)
            assertEquals(originalDraft, vm.uiState.value.attachments)
            assertTrue(originalDraft.all { it.file.exists() })
            assertEquals("发到我的手机", vm.input.text.toString())
            val slow = android.net.Uri.parse("content://drafts/video.mp4")
            val resume = java.util.concurrent.CountDownLatch(1)
            shadowOf(app.contentResolver).registerInputStreamSupplier(slow) {
                resume.await(15, TimeUnit.SECONDS)
                "video".byteInputStream()
            }
            try {
                vm.onFilesPicked(listOf(uris[0], slow))
                waitUntil { vm.pickingFiles.value?.contains("2/2") == true }
                capture("android-cancel-pick")
                tap(341f, root.height - 37f)
            } finally {
                resume.countDown()
            }
            waitUntil { !vm.uiState.value.sending && vm.pickingFiles.value == null }
            assertEquals("已取消添加附件", vm.uiState.value.statusText)
            assertEquals("发到我的手机", vm.input.text.toString())
            assertEquals(originalDraft, vm.uiState.value.attachments)
            assertEquals(originalDraft.map { it.file }.toSet(), File(app.filesDir, "staging").listFiles().orEmpty().toSet())
            // Keep the same viewport for the press and release, including their recompositions.
            root.layoutParams = root.layoutParams.apply { width = 844; height = 390 }
            val collapsed = capture("android-composer-compact", 844, 390, 260, 304)
            tap(70f, 304f)
            val expanded = capture("android-composer-expanded", 844, 390, 260, 304)
            assertNotEquals("Tapping the compact summary must show a file row", collapsed, expanded)
            assertEquals(2, vm.uiState.value.attachments.size)
            vm.clearAttachments()
            waitUntil { vm.uiState.value.attachments.isEmpty() }
            root.layoutParams = root.layoutParams.apply { width = -1; height = -1 }
            var closed = false
            activity.setContent {
                FontSizePreview { SettingsScreen(app) { closed = true } }
            }
            fontScale.floatValue = 2f
            capture("android-settings-large", 320, 700)
            fontScale.floatValue = 1f
            capture("android-settings-narrow", 320, 640)
            capture("android-settings")
            tap(190f, 84f)
            fontScale.floatValue = 2f
            advance(300)
            tap(root.width / 2f, 91f)
            capture("android-preferences-large", 320, 700)
            fontScale.floatValue = 1f
            val light = capture("android-preferences")
            tap(310f, 195f)
            val dark = capture("android-preferences-dark")
            assertNotEquals("Dark preview should repaint immediately", light, dark)
            capture("android-preferences-narrow", 320, 640)
            tap(root.width * 0.83f, 84f)
            capture("android-maintenance", 320, 640)
            tap(root.width / 4f, root.height - 32f)
            assertTrue("Cancel must close preferences", closed)
            assertEquals(AppTheme.SYSTEM, runBlocking { app.settings.current().theme })
            val pages = listOf(0xFF008566.toInt(), 0xFF265C99.toInt()).mapIndexed { index, color ->
                val source = File(app.cacheDir, "photo-$index.png")
                val image = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
                source.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                ImagePreviewTarget(source.path, source.name)
            }
            val gallery = ImageGallery(pages.last(), pages)
            var shared: ImagePreviewTarget? = null
            root.layoutParams = root.layoutParams.apply { width = 390; height = 640 }
            activity.setContent { MiniDropTheme {
                ImagePreviewContent(gallery, {}) { image, share -> if (share) shared = image }
            } }
            waitUntil { capture("android-gallery", 390, 640, 195, 320) == 0xFF265C99.toInt() }
            tap(140f, 615f)
            waitUntil { capture("android-gallery-first", 390, 640, 195, 320) == 0xFF008566.toInt() }
            tap(302f, 24f)
            assertEquals(pages.first(), shared)
            fun swipeLeft() {
                val down = SystemClock.uptimeMillis()
                for (i in 0..10) {
                    val action = when (i) {
                        0 -> MotionEvent.ACTION_DOWN
                        10 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 345f - i * 30f, 320f, 0)
                    root.dispatchTouchEvent(event)
                    event.recycle()
                    main.idleFor(16, TimeUnit.MILLISECONDS)
                }
                advance(600)
            }
            tap(195f, 320f)
            main.idleFor(60, TimeUnit.MILLISECONDS)
            tap(195f, 320f)
            assertEquals("Double tap must enlarge the fitted image", 0xFF008566.toInt(),
                capture("android-gallery-zoomed", 390, 640, 195, 120))
            swipeLeft()
            assertEquals("Dragging a zoomed image should pan instead of changing pages", 0xFF008566.toInt(),
                capture("android-gallery-panned", 390, 640, 195, 320))
            tap(210f, 24f)
            swipeLeft()
            waitUntil { capture("android-gallery-swiped", 390, 640, 195, 320) == 0xFF265C99.toInt() }
            root.layoutParams = root.layoutParams.apply { width = -1; height = -1 }
            activity.setContent { MiniDropTheme { ShareProgress("正在接收第 2 个文件，共 3 个 · 72%", 0.57f, false) {} } }
            capture("android-share", 390, 420)
            var confirmed = false
            var cancelled = false
            activity.setContent { MiniDropTheme {
                ShareProgress("", null, false, onConvert = { confirmed = true }) { cancelled = true }
            } }
            capture("android-share-text", 320, 420)
            assertFalse(confirmed)
            tap(90f, 264f)
            assertTrue(cancelled)
            assertFalse(confirmed)
            tap(195f, 267f)
            assertTrue("Sharing oversized text must wait for an explicit selection", confirmed)

            // Exercise the same version panel and document picker as the attachment menu.
            val send = com.minidrop.app.sync.SendService(app, db, { 5000000 }, { java.util.UUID.randomUUID().toString() }, { "我的手机" }, {})
            val downloads = DownloadService(app, db, { fakeDav(200, ByteArray(2200000) { 2 }) })
            for ((field, service) in mapOf("send" to send, "download" to downloads))
                MiniDropApp::class.java.getDeclaredField(field).apply { isAccessible = true }.set(app, service)
            val versions = sampleHistory()
            val latest = versions.first().file.fileId
            val base = versions.last().file.fileId
            vm.filterBy(com.minidrop.app.ui.TimelineFilter.ALL, "")
            vm.dismissStatus()
            vm.input.setTextAndPlaceCursorAtEnd("")
            activity.setContent { MiniDropTheme { TimelineScreen({}, vm) } }
            waitUntil { vm.uiState.value.timeline.any { row -> row.files.any { it.fileId == latest } } }
            assertEquals(listOf(latest), vm.uiState.value.timeline.flatMap { it.files }
                .filter { it.fileId == base || it.versionRoot == base }.map { it.fileId })
            capture("android-versions-folded-narrow", 320, 700)
            capture("android-versions-folded")
            tap(99f, 253f)
            waitUntil { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true }
            advance(650)
            val versionSheet = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
            assertTrue(versionSheet.isShowing)
            capture("android-versions-expanded", overlay = versionSheet.window!!.decorView)
            versionSheet.dismiss()
            var displayedVersions = 0
            val history = vm.versions(latest)
            val night = androidx.compose.runtime.mutableStateOf(false)
            val narrow = androidx.compose.runtime.mutableStateOf(false)
            fontScale.floatValue = 1f
            vm.input.setTextAndPlaceCursorAtEnd("另一个草稿")
            activity.setContent {
                FontSizePreview {
                    MiniDropTheme(night.value) {
                        androidx.compose.runtime.key(narrow.value, fontScale.floatValue) {
                            androidx.compose.material3.Scaffold { insets ->
                                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().padding(insets)) {
                                    val rows = history.collectAsState(versions).value
                                    androidx.compose.runtime.SideEffect { displayedVersions = rows.size }
                                    com.minidrop.app.ui.FileVersionsContent(vm, rows.first { it.file.fileId == latest }, rows, false) {}
                                }
                            }
                        }
                    }
                }
            }
            capture("android-versions", 390, 540)
            narrow.value = true
            val normalEdge = capture("android-versions-narrow", 320, 700, 300, 100)
            fontScale.floatValue = 2f
            val largeEdge = capture("android-versions-large", 320, 700, 300, 100)
            fontScale.floatValue = 1f
            narrow.value = false
            night.value = true
            capture("android-versions-dark", 390, 540)
            night.value = false
            tap(295f, 163f)
            val versionPicker = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, versionPicker.intent.action)
            assertFalse(versionPicker.intent.getBooleanExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, false))
            val chosen = android.net.Uri.parse("content://drafts/毕业论文.docx")
            shadowOf(app.contentResolver).registerInputStreamSupplier(chosen) { "修改后的正文".byteInputStream() }
            shadowOf(activity).receiveResult(versionPicker.intent, android.app.Activity.RESULT_OK, android.content.Intent().setData(chosen))
            advance(200)
            capture("android-versions-edit", 390, 640)
            tap(247f, 279f)
            advance(300)
            tap(330f, 357f)
            capture("android-versions-restore", 390, 580)
            tap(306f, 217f)
            waitUntil { displayedVersions == 4 }
            capture("android-versions-result", 390, 604)
            val restored = runBlocking { db.fileDao().versions(base).first() }
            assertEquals("从 v2 恢复", restored.note)
            assertEquals(4, restored.file.versionNumber)
            assertEquals(2200000, restored.file.size)
            tap(299f, 163f)
            val returnPicker = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
            shadowOf(activity).receiveResult(returnPicker.intent, android.app.Activity.RESULT_OK, android.content.Intent().setData(chosen))
            advance(300)
            tap(308f, 280f)
            waitUntil { displayedVersions == 5 }
            val returned = runBlocking { db.fileDao().versions(base).first() }
            assertEquals(5, returned.file.versionNumber)
            assertEquals("修改后的正文", File(returned.file.sourcePath!!).readText())
            assertEquals("另一个草稿", vm.input.text.toString())
            assertEquals("The entire narrow file card must be visible", android.graphics.Color.WHITE, normalEdge)
            assertEquals("The card should be visible at 200% font scale", android.graphics.Color.WHITE, largeEdge)

            // Robolectric's MIME map starts empty. Use Android's JPEG mapping for the camera output.
            shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("jpg", "image/jpeg")
            // Return a full JPEG through the same output URI used by an external camera.
            activity.setContent { MiniDropTheme { TimelineScreen({}, vm) } }
            vm.dismissStatus()
            vm.input.setTextAndPlaceCursorAtEnd("保留这份草稿")
            waitUntil { vm.uiState.value.attachments.isEmpty() && !vm.uiState.value.sending }
            capture("android-camera")
            fun cameraResult(accept: Boolean, writePhoto: Boolean = true): File {
                tap(86f, root.height - 37f)
                val request = checkNotNull(shadowOf(activity).nextStartedActivityForResult).intent
                assertEquals(android.provider.MediaStore.ACTION_IMAGE_CAPTURE, request.action)
                @Suppress("DEPRECATION")
                val output = requireNotNull(request.getParcelableExtra<android.net.Uri>(android.provider.MediaStore.EXTRA_OUTPUT))
                assertEquals("content", output.scheme)
                assertEquals(activity.packageName + ".fileprovider", output.authority)
                val file = File(app.filesDir, "staging/${output.lastPathSegment}")
                assertTrue(file.exists())
                if (writePhoto) {
                    val photo = Bitmap.createBitmap(840, 640, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff296ecd.toInt()) }
                    file.outputStream().use { assertTrue(photo.compress(Bitmap.CompressFormat.JPEG, 93, it)) }
                    photo.recycle()
                }
                shadowOf(activity).receiveResult(request,
                    if (accept) android.app.Activity.RESULT_OK else android.app.Activity.RESULT_CANCELED, null)
                advance(180)
                return file
            }
            assertFalse(cameraResult(false).exists())
            assertFalse(cameraResult(true, false).exists())
            val firstShot = cameraResult(true)
            val secondShot = cameraResult(true)
            waitUntil { vm.uiState.value.attachments.size == 2 }
            assertEquals(listOf(firstShot, secondShot), vm.uiState.value.attachments.map { it.file })
            capture("android-camera-draft")
            vm.previewAttachment(vm.uiState.value.attachments.last())
            assertEquals(2, vm.imagePreview.value!!.images.size)
            vm.dismissImagePreview()
            vm.removeAttachment(vm.uiState.value.attachments.last())
            assertFalse(secondShot.exists())
            val prefs = app.settingsSnapshot
            runBlocking { app.settings.save(prefs.rootUrl, prefs.account, prefs.deviceName, prefs.maxFileBytes,
                prefs.notifyOnSend, autoSendPhotos = true) }
            waitUntil { vm.uiState.value.autoSendPhotos }
            capture("android-camera-auto")
            val direct = cameraResult(true)
            waitUntil { vm.uiState.value.timeline.any { row -> row.files.any { it.sourcePath == direct.path } } }
            val sent = vm.uiState.value.timeline.single { row -> row.files.any { it.sourcePath == direct.path } }
            assertEquals("queued", sent.jobState)
            assertNull(sent.text)
            assertEquals("image/jpeg", sent.files.single().mime)
            assertEquals(840, android.graphics.BitmapFactory.decodeFile(direct.path).width)
            assertArrayEquals(firstShot.readBytes(), direct.readBytes())
            assertEquals("保留这份草稿", vm.input.text.toString())
            assertEquals(firstShot, vm.uiState.value.attachments.single().file)
            vm.clearAttachments()
            assertFalse(firstShot.exists())
            assertTrue(direct.exists())

            val lanDark = androidx.compose.runtime.mutableStateOf(false)
            val address = java.net.InetAddress.getByName("127.0.0.1") as java.net.Inet4Address
            activity.setContent {
                MiniDropTheme(lanDark.value) {
                    com.minidrop.app.ui.LanScreen(app.settingsSnapshot, {}) {
                        listOf(com.minidrop.app.sync.LanAdapter("测试热点", address))
                    }
                }
            }
            var scanned: String? = null
            waitUntil {
                if (scanned == null) {
                    capture("android-lan")
                    val shot = android.graphics.BitmapFactory.decodeFile("build/reports/minidrop-ui/android-lan.png")
                    val qrPixels = IntArray(shot.width * shot.height)
                    shot.getPixels(qrPixels, 0, shot.width, 0, 0, shot.width, shot.height)
                    val source = com.google.zxing.RGBLuminanceSource(shot.width, shot.height, qrPixels)
                    val binary = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
                    scanned = try { com.google.zxing.qrcode.QRCodeReader().decode(binary).text }
                        catch (_: com.google.zxing.NotFoundException) { null }
                    shot.recycle()
                }
                scanned != null
            }
            assertTrue(scanned!!.startsWith("http://127.0.0.1:"))
            lanDark.value = true
            capture("android-lan-dark", 320, 700)
            val browser = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
            val addressUrl = requireNotNull(scanned)
            fun browse(path: String) = browser.newCall(okhttp3.Request.Builder().url(addressUrl + path).build()).execute()
            tap(235f, 461f)
            val lanPicker = checkNotNull(shadowOf(activity).nextStartedActivityForResult).intent
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, lanPicker.action)
            assertTrue(lanPicker.getBooleanExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, false))
            val source = android.net.Uri.parse("content://drafts/资料.txt")
            shadowOf(app.contentResolver).registerInputStreamSupplier(source) { "来自手机".byteInputStream() }
            shadowOf(activity).receiveResult(lanPicker, android.app.Activity.RESULT_OK, android.content.Intent().setData(source))
            waitUntil { browse("/files").use { it.body!!.string().contains("资料.txt") } }
            browse("/get/1").use { assertEquals("来自手机", it.body!!.string()) }
            val upload = okhttp3.Request.Builder().url("$addressUrl/send").header("X-File-Name", android.net.Uri.encode("回复.txt"))
                .post("来自电脑".toRequestBody()).build()
            browser.newCall(upload).execute().use { assertEquals(201, it.code) }
            lanDark.value = false
            capture("android-lan-received")
            activity.setContent {
                MiniDropTheme { com.minidrop.app.ui.LanScreen(app.settingsSnapshot, {}) { emptyList() } }
            }
            advance(480)
            capture("android-lan-offline")
        } finally {
            vm.viewModelScope.cancel()
            controller.pause().stop().destroy()
        }
    }
}
