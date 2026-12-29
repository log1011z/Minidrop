package com.minidrop.app

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd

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
        app.settings.save(original.rootUrl, original.account, original.deviceName,
            original.maxFileBytes, original.notifyOnSend, theme = AppTheme.DARK)
        val updated = app.settings.current()
        assertEquals(AppTheme.DARK, updated.theme)
        assertEquals(original.rootUrl, updated.rootUrl)
        assertEquals(original.account, updated.account)
        assertEquals(3L, db.messageDao().count())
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

    @Test fun cancelDuringDownloadRemovesPartAndAllowsRetry() = runBlocking {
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
        assertFalse(File(app.filesDir, "downloads/b.part").exists())
        val progress = mutableListOf<Int>()
        val result = service.download("b") { progress.add(it) } as DownloadService.Result.Ok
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun renderTimeline() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val vm = TimelineViewModel(app)
        try {
            vm.input.setTextAndPlaceCursorAtEnd("发到我的手机")
            var settingsOpened = false
            val fontScale = androidx.compose.runtime.mutableFloatStateOf(1f)
            activity.setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, fontScale.floatValue)
                ) { MiniDropTheme { TimelineScreen({ settingsOpened = true }, vm) } }
            }
            val root = activity.findViewById<View>(android.R.id.content)
            val main = shadowOf(Looper.getMainLooper())
            val end = System.currentTimeMillis() + 5000
            do {
                main.idleFor(32, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
            } while ((!vm.uiState.value.configured || vm.uiState.value.timeline.size != 3) && System.currentTimeMillis() < end)
            assertEquals(3, vm.uiState.value.timeline.size)

            fun capture(name: String, width: Int = 390, height: Int = 844, sampleX: Int = 15, sampleY: Int = 15): Int {
                main.idleFor(400, TimeUnit.MILLISECONDS)
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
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
            fun tap(x: Float, y: Float) {
                val down = SystemClock.uptimeMillis()
                for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    root.dispatchTouchEvent(event)
                    event.recycle()
                    main.idleFor(32, TimeUnit.MILLISECONDS)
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
                tap(350f, 785f)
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
            val collapsed = capture("android-composer-compact", 844, 390, 260, 278)
            tap(70f, 278f)
            val expanded = capture("android-composer-expanded", 844, 390, 260, 278)
            assertNotEquals("Tapping the compact summary must show a file row", collapsed, expanded)
            assertEquals(2, vm.uiState.value.attachments.size)
            vm.clearAttachments()
            waitUntil { vm.uiState.value.attachments.isEmpty() }
            root.layoutParams = root.layoutParams.apply { width = -1; height = -1 }
            var closed = false
            activity.setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, fontScale.floatValue)
                ) { SettingsScreen(app) { closed = true } }
            }
            fontScale.floatValue = 2f
            capture("android-settings-large", 320, 700)
            fontScale.floatValue = 1f
            capture("android-settings-narrow", 320, 640)
            capture("android-settings")
            tap(190f, 84f)
            fontScale.floatValue = 2f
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
                main.idleFor(600, TimeUnit.MILLISECONDS)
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
        } finally {
            vm.viewModelScope.cancel()
            controller.pause().stop().destroy()
        }
    }
}
