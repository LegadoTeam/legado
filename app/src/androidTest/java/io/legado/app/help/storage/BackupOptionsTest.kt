package io.legado.app.help.storage

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.SystemClock
import android.widget.Checkable
import cn.hutool.crypto.digest.DigestUtil
import androidx.appcompat.widget.PopupMenu
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.preference.Preference
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.AppWebDav
import io.legado.app.help.EnhancedProgressSync
import io.legado.app.help.ProgressResult
import io.legado.app.help.book.cacheLocalUri
import io.legado.app.help.book.getArchiveUri
import io.legado.app.help.book.getLocalUri
import io.legado.app.help.book.isLocalModified
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.model.localBook.RestoredLocalBooks
import io.legado.app.ui.about.AboutActivity
import io.legado.app.ui.about.AboutFragment
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.ReadBookViewModel
import io.legado.app.ui.config.BackupConfigFragment
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.config.ConfigTag
import io.legado.app.utils.GSON
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.externalCache
import io.legado.app.utils.externalFiles
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class BackupOptionsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext.applicationContext
    private val preferences = context.defaultSharedPreferences
    private val savedPreferences = HashMap(preferences.all)
    private val savedLocal = HashMap(LocalConfig.all)
    private val savedIgnore = HashMap(BackupConfig.ignoreConfig)
    private val ignoreFile = File(context.filesDir, "restoreIgnore.json")
    private val savedIgnoreFile = ignoreFile.readBytes()
    private val directory = File(context.cacheDir, "backup-options-${UUID.randomUUID()}")
    private val book = Book(bookUrl = "backup-options:${UUID.randomUUID()}", name = "Backup options", author = "Test", durChapterIndex = 7)
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var upload: ByteArray? = null
    @Volatile private var failUpload = false
    @Volatile private var failAuthorization = false
    @Volatile private var progressResponse: (() -> NanoHTTPD.Response)? = null
    @Volatile private var listedFile = "Backup%20options_Test.json"
    @Volatile private var putCondition: String? = null
    @Volatile private var conflict = false
    private var scenario: ActivityScenario<ConfigActivity>? = null
    private val defaultArchive = File(context.externalFiles, "backup.zip")
    private var savedDefaultArchive: ByteArray? = null
    private val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            requests += "${session.method} ${session.uri}"
            if (failAuthorization) return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "text/plain", "invalid credentials")
            if (session.method == Method.GET && session.uri.contains("/bookProgress/")) {
                progressResponse?.let { return it() }
            }
            if (session.method == Method.PROPFIND && session.uri.endsWith("/bookProgress/") &&
                progressResponse != null
            ) {
                session.parseBody(HashMap())
                return newFixedLengthResponse(Response.Status.OK, "application/xml",
                    """<d:multistatus xmlns:d="DAV:"><d:response>
                    <d:href>/bookProgress/$listedFile</d:href>
                    <d:propstat><d:prop><d:getlastmodified>Wed, 21 Oct 2015 07:28:00 GMT</d:getlastmodified>
                    </d:prop></d:propstat></d:response></d:multistatus>""")
            }
            val files = HashMap<String, String>()
            session.parseBody(files)
            if (session.method == Method.PUT) {
                putCondition = session.headers["if-match"] ?: session.headers["if-none-match"]
                if (conflict) return newFixedLengthResponse(Response.Status.PRECONDITION_FAILED,
                    "text/plain", "changed during sync")
                upload = files["content"]?.let { File(it).readBytes() }
                return newFixedLengthResponse(if (failUpload) Response.Status.INTERNAL_ERROR else Response.Status.CREATED,
                    "text/plain", "upload")
            }
            return newFixedLengthResponse(Response.Status.OK, "application/xml",
                """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"/>""")
        }
    }

    @Before fun setUp() {
        directory.mkdirs()
        savedDefaultArchive = defaultArchive.takeIf { it.exists() }?.readBytes()
        server.start()
        preferences.edit().putString(PreferKey.backupPath, directory.path)
            .putBoolean(PreferKey.autoBackup, true).putBoolean(PreferKey.autoBackupWebDav, false)
            .putInt(PreferKey.autoBackupIntervalDays, 7).putBoolean(PreferKey.onlyLatestBackup, true)
            .putString(PreferKey.webDavUrl, "http://127.0.0.1:${server.listeningPort}/")
            .putString(PreferKey.webDavDir, "").putString(PreferKey.webDavAccount, "test")
            .putString(PreferKey.webDavPassword, "test").commit()
        LocalConfig.edit().putInt("backupHelpVersion", 1).putLong("lastBackup", 0).commit()
        BackupConfig.contentKeys.forEach { BackupConfig.ignoreConfig[it] = true }
        listOf(BackupConfig.bookshelfContentKey, BackupConfig.settingContentKey, BackupConfig.backgroundContentKey)
            .forEach { BackupConfig.ignoreConfig[it] = false }
        appDb.bookDao.insert(book)
        runBlocking(Dispatchers.IO) { AppWebDav.upConfig() }
        assertTrue("The fake WebDav must be configured before checking for zero requests", AppWebDav.isOk)
        requests.clear()
    }

    @After fun tearDown() {
        scenario?.close()
        appDb.bookDao.delete(book)
        preferences.edit().clear().apply { savedPreferences.forEach { (key, value) -> putValue(key, value) } }.commit()
        LocalConfig.edit().clear().apply { savedLocal.forEach { (key, value) -> putValue(key, value) } }.commit()
        BackupConfig.ignoreConfig.clear()
        BackupConfig.ignoreConfig.putAll(savedIgnore)
        ignoreFile.writeBytes(savedIgnoreFile)
        runBlocking(Dispatchers.IO) { AppWebDav.upConfig() }
        server.stop()
        directory.deleteRecursively()
        savedDefaultArchive?.let { defaultArchive.writeBytes(it) } ?: defaultArchive.delete()
    }

    @Test fun enhancedSyncOnlyPushesNavigationAndKeepsTheRealReadingTime() {
        preferences.edit().putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, true).commit()
        val sync = EnhancedProgressSync()
        val cloud = BookProgress(book).copy(durChapterIndex = 14, durChapterTime = 1)
        progressResponse = {
            NanoHTTPD.newFixedLengthResponse(GSON.toJson(cloud)).apply { addHeader("ETag", "\"v1\"") }
        }
        val prompted = CountDownLatch(1)
        sync.sync(book, 7, 0, { if (it == cloud) prompted.countDown() }, null, null) { true }
        assertTrue(prompted.await(10, TimeUnit.SECONDS))
        assertNull(upload)

        sync.moved(book, 7, 0)
        assertTrue(EnhancedProgressSync.hasPendingChange(book))
        assertFalse(EnhancedProgressSync.hasPendingChange(book.copy(bookUrl = "other-source")))
        book.durChapterTime = Long.MAX_VALUE // saveRead's recency must not become the edit time
        val sent = CountDownLatch(1)
        sync.sync(book, 7, 0, null, { sent.countDown() }, null) { true }
        assertTrue(sent.await(10, TimeUnit.SECONDS))
        val saved = GSON.fromJson(String(checkNotNull(upload)), BookProgress::class.java)
        assertEquals(7, saved.durChapterIndex)
        assertTrue(saved.durChapterTime in 2L..System.currentTimeMillis())
        assertEquals("\"v1\"", putCondition)
        assertFalse(EnhancedProgressSync.hasPendingChange(book))

        sync.moved(book, 7, 3)
        sync.accepted(book)
        assertFalse(EnhancedProgressSync.hasPendingChange(book))
    }

    @Test fun enhancedSyncWaitsForThePreviousChapterLayoutAndRetainsTheTurnTime() {
        preferences.edit().putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, true).commit()
        val sync = EnhancedProgressSync()
        val cloud = BookProgress(book).copy(durChapterIndex = 14, durChapterTime = 1)
        progressResponse = {
            NanoHTTPD.newFixedLengthResponse(GSON.toJson(cloud)).apply { addHeader("ETag", "\"v1\"") }
        }
        val time = System.currentTimeMillis() - 10000
        sync.moved(book, 7, Int.MAX_VALUE, time)
        sync.sync(book, 7, Int.MAX_VALUE, null, null, null) { true }
        assertFalse(sync.resolveChapterEnd(book, 6, 30))
        assertTrue(sync.resolveChapterEnd(book, 7, 40))
        assertFalse(sync.resolveChapterEnd(book, 7, 50))
        assertFalse(sync.resolvePosition(book, 7, 41, 30))
        assertTrue(sync.resolvePosition(book, 7, 40, 30))
        val sent = CountDownLatch(1)
        sync.sync(book, 7, 30, null, { sent.countDown() }, null) { true }
        assertTrue(sent.await(10, TimeUnit.SECONDS))
        val saved = GSON.fromJson(String(checkNotNull(upload)), BookProgress::class.java)
        assertEquals(30, saved.durChapterPos)
        assertFalse(sync.resolvePosition(book, 7, 30, 20))
        assertEquals(time, saved.durChapterTime)
        assertEquals(1, requests.count { it.startsWith("GET ") })
        assertEquals(1, requests.count { it.startsWith("PUT ") })
    }

    @Test fun enhancedSyncDistinguishesMissingFromFailedOrStaleGets() = runBlocking(Dispatchers.IO) {
        val local = BookProgress(book)
        for (status in listOf(NanoHTTPD.Response.Status.BAD_REQUEST, NanoHTTPD.Response.Status.INTERNAL_ERROR,
                NanoHTTPD.Response.Status.OK)) {
            progressResponse = { NanoHTTPD.newFixedLengthResponse(status, "application/json", "{}") }
            assertTrue(runCatching { AppWebDav.syncEnhancedProgress(local, null) { true } }.isFailure)
        }
        val missing = NanoHTTPD.Response.Status.NOT_FOUND
        val active = AtomicBoolean(true)
        progressResponse = {
            active.set(false) // The reader moved while the GET was in flight.
            NanoHTTPD.newFixedLengthResponse(missing, "text/plain", "missing")
        }
        assertNull(AppWebDav.syncEnhancedProgress(local, null) { active.get() })
        assertNull(upload)
        progressResponse = {
            preferences.edit().putString(PreferKey.webDavAccount, "changed").commit()
            NanoHTTPD.newFixedLengthResponse(missing, "text/plain", "missing")
        }
        assertNull(AppWebDav.syncEnhancedProgress(local, null) { true })
        assertNull(upload)
        preferences.edit().putString(PreferKey.webDavAccount, "test").commit()
        progressResponse = { NanoHTTPD.newFixedLengthResponse(missing, "text/plain", "missing") }
        assertEquals(ProgressResult.Uploaded, AppWebDav.syncEnhancedProgress(local, null) { true })
        assertEquals("*", putCondition)
        preferences.edit().remove(PreferKey.webDavPassword).commit()
        assertNull(AppWebDav.syncEnhancedProgress(local, null) { true })
        assertEquals(1, requests.count { it.startsWith("PUT ") })
    }

    @Test fun enhancedSyncDoesNotReplaceBacktrackingWithALateStartupDownload() = runBlocking(Dispatchers.IO) {
        preferences.edit().putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, true).commit()
        val sync = EnhancedProgressSync.shared
        val local = book.copy(durChapterTime = 300, syncTime = 0)
        appDb.bookDao.update(local)
        val cloud = BookProgress(book).copy(durChapterIndex = 14, durChapterTime = 400)
        fun latest() = checkNotNull(appDb.bookDao.getBook(book.bookUrl))
        progressResponse = { NanoHTTPD.newFixedLengthResponse(GSON.toJson(cloud)) }
        sync.moved(book, 7, 0)
        AppWebDav.downloadAllBookProgress()
        assertFalse(requests.any { it.startsWith("GET ") })
        sync.accepted(book)
        progressResponse = {
            // A new position may be saved within the same millisecond.
            appDb.bookDao.update(local.copy(durChapterIndex = 6))
            NanoHTTPD.newFixedLengthResponse(GSON.toJson(cloud))
        }
        AppWebDav.downloadAllBookProgress()
        assertEquals(6, latest().durChapterIndex)
        progressResponse = { NanoHTTPD.newFixedLengthResponse(GSON.toJson(cloud.copy(durChapterTime = 200))) }
        AppWebDav.downloadAllBookProgress()
        assertEquals(6, latest().durChapterIndex)
        progressResponse = { NanoHTTPD.newFixedLengthResponse(GSON.toJson(cloud)) }
        AppWebDav.downloadAllBookProgress()
        assertEquals(cloud, BookProgress(latest()))
        assertEquals(3, requests.count { it.startsWith("GET ") })
    }

    @Test fun enhancedSyncRejectsInvalidCoordinatesBeforeAnyWrite() = runBlocking(Dispatchers.IO) {
        val time = System.currentTimeMillis()
        val local = BookProgress(book).copy(durChapterTime = time)
        progressResponse = {
            NanoHTTPD.newFixedLengthResponse(
                """{"name":"Backup options","author":"Test","durChapterIndex":1.5,"durChapterPos":0,"durChapterTime":1}"""
            )
        }
        assertTrue(runCatching { AppWebDav.syncEnhancedProgress(local, time) { true } }.isFailure)
        assertFalse(requests.any { it.startsWith("PUT ") })
    }

    @Test fun startupDownloadDiscardsOrdinarySyncResponseAfterModeChange() = runBlocking(Dispatchers.IO) {
        preferences.edit().putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, false).commit()
        val local = book.copy(name = "Ordinary", syncTime = 0)
        appDb.bookDao.update(local)
        listedFile = "Ordinary_Test.json"
        val newer = BookProgress(local).copy(durChapterIndex = 14)
        progressResponse = {
            preferences.edit().putBoolean(PreferKey.syncBookProgressPlus, true).commit()
            NanoHTTPD.newFixedLengthResponse(GSON.toJson(newer))
        }
        AppWebDav.downloadAllBookProgress()
        assertEquals(1, requests.count { it.startsWith("GET ") })
        assertEquals(BookProgress(local), BookProgress(checkNotNull(appDb.bookDao.getBook(local.bookUrl))))
    }

    @Test fun ordinaryReaderSyncRejectsLateResponsesAndConfirmationsAfterChangingBooks() {
        preferences.edit().putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, false)
            .putBoolean(PreferKey.paragraphReadMode, false).commit()
        LocalConfig.edit().putInt("readMenuHelpVersion", 1).putInt("readHelpVersion", 1).commit()
        fun localBook(name: String): Book {
            val file = File.createTempFile(name, ".txt", directory)
            val text = "A paragraph for $name.\n"
            file.writeText(text.repeat(3))
            val length = text.toByteArray().size.toLong()
            val local = Book(bookUrl = file.path, originName = file.name, name = file.name,
                type = BookType.local or BookType.text, charset = "UTF-8",
                totalChapterNum = 3, durChapterIndex = 1)
            appDb.bookDao.insert(local)
            appDb.bookChapterDao.insert(*(0..2).map {
                BookChapter(bookUrl = local.bookUrl, url = "chapter-$it", title = "Chapter $it",
                    index = it, start = it * length, end = (it + 1) * length)
            }.toTypedArray())
            return local
        }
        val first = localBook("dav-first")
        val second = localBook("dav-second")
        fun readerIntent(target: Book) = Intent(context, ReadBookActivity::class.java)
            .putExtra("bookUrl", target.bookUrl).putExtra("chapterChanged", true)
        val started = CountDownLatch(1)
        val reply = CountDownLatch(1)
        val reader = ActivityScenario.launch<ReadBookActivity>(readerIntent(first))
        try {
            fun awaitChapter(target: Book, index: Int) = await {
                val chapter = ReadBook.curTextChapter
                ReadBook.book?.bookUrl == target.bookUrl && ReadBook.durChapterIndex == index &&
                    chapter?.chapter?.bookUrl == target.bookUrl && chapter.chapter.index == index &&
                    chapter.isCompleted
            }
            fun requestProgress(): Job {
                lateinit var request: Job
                reader.onActivity { activity ->
                    val model = ViewModelProvider(activity)[ReadBookViewModel::class.java]
                    val scope = checkNotNull(model.viewModelScope.coroutineContext[Job])
                    val before = scope.children.toSet()
                    val menu = PopupMenu(activity, activity.window.decorView).menu
                    activity.onCompatOptionsItemSelected(menu.add(0, R.id.menu_get_progress, 0, "Sync"))
                    // Join the actual GET and main-thread result callback before asserting no change.
                    request = scope.children.single { it !in before }
                }
                return request
            }
            fun finish(request: Job) {
                runBlocking { withTimeout(10_000) { request.join() } }
                assertFalse(request.isCancelled)
            }
            fun cloud(target: Book, index: Int) =
                NanoHTTPD.newFixedLengthResponse(GSON.toJson(BookProgress(target).copy(durChapterIndex = index)))

            awaitChapter(first, 1)
            progressResponse = {
                started.countDown()
                check(reply.await(10, TimeUnit.SECONDS))
                cloud(first, 2)
            }
            val delayed = requestProgress()
            assertTrue(started.await(10, TimeUnit.SECONDS))
            reader.onActivity { instrumentation.callActivityOnNewIntent(it, readerIntent(second)) }
            awaitChapter(second, 1)
            reply.countDown()
            finish(delayed)
            assertEquals(1, ReadBook.durChapterIndex)

            progressResponse = { cloud(second, 0) }
            finish(requestProgress())
            onView(withText(R.string.current_progress_exceeds_cloud)).inRoot(isDialog()).check(matches(isDisplayed()))
            reader.onActivity { instrumentation.callActivityOnNewIntent(it, readerIntent(first)) }
            awaitChapter(first, 1)
            onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
            assertEquals(1, ReadBook.durChapterIndex)

            // A book can change either before the shortcut displays its dialog or before OK.
            fun pendingPrompt(): () -> Unit {
                val received = CountDownLatch(1)
                lateinit var show: () -> Unit
                reader.onActivity { activity ->
                    ReadBook.syncProgress(newProgressAction = { target, progress ->
                        show = { activity.sureNewProgress(target, progress) }
                        received.countDown()
                    })
                }
                assertTrue(received.await(10, TimeUnit.SECONDS))
                return show
            }
            progressResponse = { cloud(first, 2) }
            val delayedPrompt = pendingPrompt()
            val prompt = pendingPrompt()
            reader.onActivity { prompt() }
            onView(withText(R.string.cloud_progress_exceeds_current)).inRoot(isDialog()).check(matches(isDisplayed()))
            reader.onActivity { instrumentation.callActivityOnNewIntent(it, readerIntent(second)) }
            awaitChapter(second, 1)
            onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
            assertEquals(1, ReadBook.durChapterIndex)
            reader.onActivity { delayedPrompt() }
            onView(withText(R.string.cloud_progress_exceeds_current)).check(doesNotExist())

            // A confirmed earlier chapter and a newer automatic position must still work.
            progressResponse = { cloud(second, 0) }
            finish(requestProgress())
            onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
            awaitChapter(second, 0)
            progressResponse = { cloud(second, 2) }
            finish(requestProgress())
            awaitChapter(second, 2)
            assertEquals(6, requests.count { it.startsWith("GET ") && it.contains("/bookProgress/") })
        } finally {
            reply.countDown()
            reader.close()
            listOf(first, second).forEach {
                appDb.bookChapterDao.delByBook(it.bookUrl)
                appDb.bookDao.delete(it)
            }
        }
    }

    @Test fun enhancedSyncRejectsObsoleteLayoutCallbacks() {
        preferences.edit().putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, true).commit()
        val sync = EnhancedProgressSync()
        val deferred = checkNotNull(sync.deferredMove(book))
        sync.accepted(book)
        deferred(7, 4)
        assertFalse(EnhancedProgressSync.hasPendingChange(book))
        val previous = checkNotNull(sync.deferredMove(book))
        sync.moved(book, 6, Int.MAX_VALUE)
        previous(7, 4)
        assertTrue(sync.resolveChapterEnd(book, 6, 8))
        sync.accepted(book)
        val switched = checkNotNull(sync.deferredMove(book))
        preferences.edit().putString(PreferKey.webDavAccount, "changed").commit()
        switched(7, 4)
        assertFalse(EnhancedProgressSync.hasPendingChange(book))
        preferences.edit().putString(PreferKey.webDavAccount, "test").commit()
        assertFalse(EnhancedProgressSync.hasPendingChange(book))
        checkNotNull(sync.deferredMove(book))(7, 4)
        assertTrue(EnhancedProgressSync.hasPendingChange(book))
    }

    @Test fun enhancedSyncNeverRetriesAConflictingWriteWithoutTheValidator() = runBlocking(Dispatchers.IO) {
        preferences.edit().putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, true).commit()
        val cloud = BookProgress(book).copy(durChapterIndex = 14, durChapterTime = 1)
        progressResponse = {
            NanoHTTPD.newFixedLengthResponse(GSON.toJson(cloud)).apply { addHeader("ETag", "\"old\"") }
        }
        conflict = true
        val time = System.currentTimeMillis()
        val local = BookProgress(book).copy(durChapterTime = time)
        EnhancedProgressSync().moved(book, local.durChapterIndex, local.durChapterPos, time)
        val failure = runCatching { AppWebDav.syncEnhancedProgress(local, time) { true } }.exceptionOrNull()
        assertEquals(412, (failure as? io.legado.app.lib.webdav.WebDavException)?.responseCode)
        assertEquals("\"old\"", putCondition)
        assertEquals(1, requests.count { it.startsWith("PUT ") })
        assertNull(upload)
        assertTrue(EnhancedProgressSync.hasPendingChange(book))
    }

    @Test fun manualChoiceConfirmsBeforeCreatingLocalAndWebDavArchives() {
        defaultArchive.delete()
        preferences.edit().remove(PreferKey.backupPath).commit()
        launchSettings()
        clickPreference("web_dav_backup")
        onView(withText(R.string.backup_local_only)).check(matches(isDisplayed()))
        onView(withText(R.string.backup_local_webdav)).check(matches(isDisplayed()))
        screenshot("backup-manual-destinations")
        assertFalse(defaultArchive.exists())
        assertEquals(0L, LocalConfig.lastBackup)
        assertTrue(requests.isEmpty())
        pressBack()
        assertFalse(defaultArchive.exists())
        clickPreference("web_dav_backup")
        onView(withText(R.string.backup_local_only)).perform(click())
        await { LocalConfig.lastBackup > 0 }
        assertArchive(defaultArchive)
        assertTrue("Local choice must not check, upload or sync backgrounds: $requests", requests.isEmpty())
        clickPreference("web_dav_backup")
        onView(withText(R.string.backup_local_webdav)).perform(click())
        await { upload != null && !File(Backup.zipFilePath).exists() }
        assertTrue(requests.any { it.startsWith("PUT /backup") })
        val received = File(directory, "received.zip").apply { writeBytes(checkNotNull(upload)) }
        assertArchive(received)
        assertArrayEquals(defaultArchive.readBytes(), received.readBytes())
    }

    @Test fun defaultLogExportSurvivesBackupCleanupWithoutChangingTheSelectedFolder() {
        preferences.edit().remove(PreferKey.backupPath).putBoolean(PreferKey.recordLog, true).commit()
        val logs = File(context.externalCache, "logs").apply { mkdirs() }
        val marker = File.createTempFile("export-", ".txt", logs)
        val content = UUID.randomUUID().toString()
        val existing = context.externalFiles.listFiles().orEmpty().toSet()
        fun exports(folder: File) = folder.listFiles().orEmpty().filter {
            it !in existing && it.name.startsWith("logs-") && it.extension == "zip"
        }
        fun readMarker(file: File) = ZipFile(file).use { zip ->
            val entry = checkNotNull(zip.getEntry("logs/${marker.name}"))
            zip.getInputStream(entry).bufferedReader().use { it.readText() }
        }
        fun awaitExport(folder: File): File {
            await {
                val file = exports(folder).singleOrNull() ?: return@await false
                // The destination becomes visible before the ZIP has finished copying.
                runCatching { readMarker(file) }.getOrNull() == content
            }
            return exports(folder).single()
        }
        try {
            marker.writeText(content)
            ActivityScenario.launch(AboutActivity::class.java).use { about ->
                fun saveLogs() = about.onActivity { activity ->
                    val fragment = activity.supportFragmentManager
                        .findFragmentById(R.id.fl_fragment) as AboutFragment
                    fragment.onPreferenceTreeClick(checkNotNull(fragment.findPreference<Preference>("saveLog")))
                }
                saveLogs()
                onView(withText(R.string.default_path)).inRoot(isDialog()).perform(click())
                val saved = awaitExport(context.externalFiles)
                assertFalse(preferences.contains(PreferKey.backupPath))
                val temporary = File(Backup.backupPath, marker.name)
                temporary.parentFile!!.mkdirs()
                temporary.writeText(content)
                Backup.clearCache()
                assertFalse(temporary.exists())
                assertEquals(content, readMarker(saved))

                runBlocking { Backup.backupLocked(context, null, uploadWebDav = false) }
                assertArchive(defaultArchive)
                ZipFile(defaultArchive).use { backup ->
                    assertFalse(backup.entries().asSequence().any {
                        it.name.startsWith("logs/") || it.name == "logcat.txt" || it.name == saved.name
                    })
                }
                assertEquals(content, marker.readText())
                assertFalse(File(context.externalFiles, "logs/${marker.name}").exists())
                assertFalse(File(context.externalFiles, "logcat.txt").exists())
                assertEquals(content, readMarker(saved))

                AppConfig.backupPath = directory.absolutePath
                saveLogs()
                awaitExport(directory)
                assertEquals(listOf(saved), exports(context.externalFiles))
            }
        } finally {
            marker.delete()
            exports(context.externalFiles).filter {
                runCatching { readMarker(it) }.getOrNull() == content
            }.forEach { it.delete() }
        }
    }

    @Test fun settingsDialogKeepsTargetsIntervalAndEnablementAndMovesPasswordAboveActualPath() {
        preferences.edit().remove(PreferKey.autoBackup).remove(PreferKey.autoBackupWebDav)
            .remove(PreferKey.autoBackupIntervalDays).remove(PreferKey.backupPath).commit()
        launchSettings()
        scenario!!.onActivity { activity ->
            val fragment = activity.supportFragmentManager.findFragmentByTag(ConfigTag.BACKUP_CONFIG) as BackupConfigFragment
            val password = checkNotNull(fragment.findPreference<Preference>("localPassword"))
            val path = checkNotNull(fragment.findPreference<Preference>(PreferKey.backupPath))
            assertSame(password.parent, path.parent)
            assertEquals(context.getString(R.string.backup_restore), password.parent!!.title)
            assertTrue(password.order < path.order)
            assertTrue(path.summary.toString().contains(context.externalFiles.absolutePath))
        }
        clickPreference("localPassword")
        onView(withId(R.id.edit_view)).perform(replaceText("backup-options-password"), closeSoftKeyboard())
        onView(withText(R.string.ok)).perform(click())
        assertEquals("backup-options-password", LocalConfig.password)
        assertFalse(preferences.contains("password"))
        scenario!!.onActivity { activity ->
            (activity.supportFragmentManager.findFragmentByTag(ConfigTag.BACKUP_CONFIG) as BackupConfigFragment)
                .scrollToPreference(PreferKey.backupPath)
        }
        instrumentation.waitForIdleSync()
        onView(withText(containsString(context.externalFiles.absolutePath))).check(matches(isCompletelyDisplayed()))
        screenshot("backup-password-and-default-directory")
        clickPreference(PreferKey.backupPath)
        onView(withText(R.string.default_path)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(containsString(context.externalFiles.absolutePath))).inRoot(isDialog())
            .check(doesNotExist())
        screenshot("backup-default-directory-selector")
        onView(withText(R.string.default_path)).inRoot(isDialog()).perform(click())
        onView(withText(containsString(context.externalFiles.absolutePath))).check(matches(isCompletelyDisplayed()))
        clickPreference(PreferKey.autoBackup)
        assertTrue(AppConfig.autoBackup)
        assertTrue(AppConfig.autoBackupWebDav)
        assertEquals(1, AppConfig.autoBackupIntervalDays)
        screenshot("backup-auto-defaults")
        onView(withId(R.id.local_only)).perform(click())
        onView(withId(R.id.interval_days)).perform(replaceText("0"), closeSoftKeyboard())
        onView(withText(R.string.ok)).perform(click())
        onView(withId(R.id.interval_days)).check(matches(isDisplayed()))
        assertEquals(1, AppConfig.autoBackupIntervalDays)
        onView(withId(R.id.interval_days)).perform(replaceText("7"), closeSoftKeyboard())
        onView(withText(R.string.ok)).perform(click())
        assertFalse(AppConfig.autoBackupWebDav)
        assertEquals(7, AppConfig.autoBackupIntervalDays)
        scenario!!.recreate()
        clickPreference(PreferKey.autoBackup)
        screenshot("backup-auto-local-seven-days")
        onView(withId(R.id.enabled)).perform(click())
        onView(withText(R.string.ok)).perform(click())
        assertFalse(AppConfig.autoBackup)
        clickPreference(PreferKey.autoBackup)
        onView(withId(R.id.enabled)).perform(click())
        onView(withId(R.id.local_webdav)).perform(click())
        onView(withText(R.string.cancel)).perform(click())
        assertFalse(AppConfig.autoBackup)
        assertFalse(AppConfig.autoBackupWebDav)
        assertEquals(7, AppConfig.autoBackupIntervalDays)
        assertTrue(requests.isEmpty())
    }

    @Test fun failedZipGenerationAndSavingElsewhereKeepTheLastDefaultBackup() = runBlocking(Dispatchers.IO) {
        Backup.backupLocked(context, null, uploadWebDav = false)
        assertArchive(defaultArchive)
        val previous = defaultArchive.readBytes()
        val working = File(Backup.zipFilePath)
        assertTrue(working.mkdir())
        val sentinel = File(working, "keep.txt").apply { writeText("unrelated") }
        try {
            LocalConfig.lastBackup = 123
            assertTrue(runCatching { Backup.backupLocked(context, null, uploadWebDav = false) }.isFailure)
            assertEquals(123L, LocalConfig.lastBackup)
            assertArrayEquals(previous, defaultArchive.readBytes())
            assertEquals("unrelated", sentinel.readText())
        } finally {
            sentinel.delete()
            working.delete()
        }
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        assertArrayEquals(previous, defaultArchive.readBytes())
        assertArchive(File(directory, "backup.zip"))
        book.durChapterIndex = 8
        appDb.bookDao.update(book)
        Backup.backupLocked(context, null, uploadWebDav = false)
        assertArchive(defaultArchive, expectedChapter = 8)
        assertTrue(requests.isEmpty())
    }

    @Test fun automaticLocalBackupRespectsIntervalAndFailuresDoNotAdvanceSuccessTime() = runBlocking(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        LocalConfig.lastBackup = now - TimeUnit.DAYS.toMillis(7) + 1
        assertFalse(Backup.shouldBackup(now))
        assertTrue(Backup.shouldBackup(now + 1))
        LocalConfig.lastBackup = now - TimeUnit.DAYS.toMillis(6)
        Backup.autoBackupLocked(context)
        assertFalse(File(directory, "backup.zip").exists())
        LocalConfig.lastBackup = now - TimeUnit.DAYS.toMillis(8)
        preferences.edit().putBoolean(PreferKey.autoBackup, false).commit()
        Backup.autoBackupLocked(context)
        assertFalse(File(directory, "backup.zip").exists())
        preferences.edit().putBoolean(PreferKey.autoBackup, true).commit()
        Backup.autoBackupLocked(context)
        assertArchive(File(directory, "backup.zip"))
        val firstSuccess = LocalConfig.lastBackup
        assertTrue(firstSuccess >= now)
        Backup.autoBackupLocked(context)
        assertEquals(firstSuccess, LocalConfig.lastBackup)
        assertTrue("Automatic local mode must make zero WebDav requests: $requests", requests.isEmpty())

        val blocked = File(directory, "not-a-directory").apply { writeText("keep me") }
        preferences.edit().putString(PreferKey.backupPath, blocked.path).commit()
        LocalConfig.lastBackup = 123
        assertTrue(runCatching { Backup.autoBackupLocked(context) }.isFailure)
        assertEquals(123L, LocalConfig.lastBackup)
        assertEquals("keep me", blocked.readText())
        preferences.edit().putString(PreferKey.backupPath, directory.path)
            .putBoolean(PreferKey.autoBackupWebDav, true).commit()
        failUpload = true
        assertTrue(runCatching { Backup.autoBackupLocked(context) }.isFailure)
        assertArchive(File(directory, "backup.zip"))
        assertEquals("A failed cloud upload must remain due for retry", 123L, LocalConfig.lastBackup)
        assertTrue(requests.any { it.startsWith("PUT /backup") })
    }

    @Test fun selectedCloudBackupDoesNotReportSuccessWithoutAuthorization() = runBlocking(Dispatchers.IO) {
        failAuthorization = true
        AppWebDav.upConfig()
        assertFalse(AppWebDav.isOk)
        requests.clear()
        LocalConfig.lastBackup = 123
        assertTrue(runCatching { Backup.backupLocked(context, directory.path, uploadWebDav = true) }.isFailure)
        assertArchive(File(directory, "backup.zip"))
        assertEquals(123L, LocalConfig.lastBackup)
        assertFalse(requests.any { it.startsWith("PUT ") })
        preferences.edit().remove(PreferKey.webDavAccount).remove(PreferKey.webDavPassword).commit()
        AppWebDav.upConfig()
        assertTrue(runCatching { Backup.backupLocked(context, directory.path, uploadWebDav = true) }.isFailure)
        assertEquals(123L, LocalConfig.lastBackup)
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        assertTrue(LocalConfig.lastBackup > 123)
        assertTrue(requests.isEmpty())
    }

    @Test fun actualArchiveRestoresAllHistoryOptionsAndBothFallbackImages() = runBlocking(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val day = File(context.externalFiles, "covers/history-day-$id.png")
        val night = File(context.externalFiles, "covers/history-night-$id.png")
        try {
            for ((file, color) in listOf(day to android.graphics.Color.RED, night to android.graphics.Color.BLUE)) {
                file.parentFile!!.mkdirs()
                Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(color)
                    file.outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) }
                    recycle()
                }
            }
            val dayBytes = day.readBytes()
            val nightBytes = night.readBytes()
            BackupConfig.ignoreConfig[BackupConfig.otherCoverContentKey] = false
            preferences.edit().putBoolean("enableReadRecord", false)
                .putBoolean("readRecordSimpleLayout", false).putBoolean("readRecordUseDays", true)
                .putBoolean("readRecordShowSeconds", false).putBoolean("readRecordFixedCard", false)
                // The archive must be portable across application package names and storage roots.
                .putString(PreferKey.readRecordCover, "/old-install/covers/${day.name}")
                .putString(PreferKey.readRecordCoverDark, "/old-install/covers/${night.name}").commit()
            LocalConfig.edit().putInt("readRecordSort", 2).commit()
            Backup.backupLocked(context, directory.path, uploadWebDav = false)
            val archive = File(directory, "backup.zip")
            ZipFile(archive).use { zip ->
                assertArrayEquals(dayBytes, zip.getInputStream(zip.getEntry("covers/${day.name}")).use { it.readBytes() })
                assertArrayEquals(nightBytes, zip.getInputStream(zip.getEntry("covers/${night.name}")).use { it.readBytes() })
            }
            day.delete()
            night.delete()
            preferences.edit().putBoolean("enableReadRecord", true)
                .putBoolean("readRecordSimpleLayout", true).putBoolean("readRecordUseDays", false)
                .putBoolean("readRecordShowSeconds", true).putBoolean("readRecordFixedCard", true)
                .remove(PreferKey.readRecordCover).remove(PreferKey.readRecordCoverDark).commit()
            LocalConfig.edit().putInt("readRecordSort", 0).commit()
            Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
            assertFalse(AppConfig.enableReadRecord)
            assertFalse(AppConfig.readRecordSimpleLayout)
            assertTrue(AppConfig.readRecordUseDays)
            assertFalse(AppConfig.readRecordShowSeconds)
            assertFalse(AppConfig.readRecordFixedCard)
            assertEquals(2, LocalConfig.getInt("readRecordSort", -1))
            assertEquals(day.path, preferences.getString(PreferKey.readRecordCover, null))
            assertEquals(night.path, preferences.getString(PreferKey.readRecordCoverDark, null))
            assertArrayEquals(dayBytes, day.readBytes())
            assertArrayEquals(nightBytes, night.readBytes())
            val legacy = File(directory, "legacy-history")
            writePreferenceSnapshot(context, legacy.path, "config") { }
            Restore.restoreLocked(legacy.path)
            assertTrue(AppConfig.readRecordFixedCard)
            assertFalse(preferences.contains(PreferKey.readRecordCover))
            assertFalse(preferences.contains(PreferKey.readRecordCoverDark))
        } finally {
            day.delete()
            night.delete()
        }
    }

    @Test fun localReadingFontsAreOptInAndCanBeBackedUpAlone() {
        val key = BackupConfig.readingFontContentKey
        val name = "reading-${UUID.randomUUID()}.ttf"
        val font = File(context.externalFiles, "font/$name")
        val invalid = File(font.parentFile, "invalid-$name")
        val outside = File(directory, "outside-$name")
        val archive = File(directory, "backup.zip")
        try {
            val source = File("/system/fonts").listFiles().orEmpty().first { it.extension == "ttf" }
            source.copyTo(font)
            source.copyTo(outside)
            invalid.writeText("invalid")
            preferences.edit().putString(PreferKey.fontFolder, directory.path).commit()
            BackupConfig.ignoreConfig.remove(key)
            assertFalse(BackupConfig.contentIsEnabled(key))
            runBlocking { Backup.backupLocked(context, directory.path, uploadWebDav = false) }
            ZipFile(archive).use { zip ->
                assertNull(zip.getEntry(readingFontManifest))
                assertNull(zip.getEntry("font/$name"))
            }

            BackupConfig.contentKeys.filterNot { it == key }.forEach { BackupConfig.ignoreConfig[it] = true }
            launchSettings()
            clickPreference(PreferKey.backupContent)
            val item = onData(equalTo<Any>(context.getString(R.string.backup_content_reading_fonts))).inRoot(isDialog())
            item.check { view, error ->
                if (error != null) throw error
                assertFalse((view as Checkable).isChecked)
            }
            item.perform(click())
            screenshot("backup-local-reading-fonts")
            pressBack()
            assertTrue(BackupConfig.contentIsEnabled(key))
            scenario!!.close()
            scenario = null

            runBlocking(Dispatchers.IO) {
                Backup.backupLocked(context, directory.path, uploadWebDav = false)
                ZipFile(archive).use { zip ->
                    assertNotNull(zip.getEntry(readingFontManifest))
                    assertNotNull(zip.getEntry("font/$name"))
                    assertNull(zip.getEntry("font/${invalid.name}"))
                    assertNull(zip.getEntry("font/${outside.name}"))
                    assertNull(zip.getEntry("config.xml"))
                    assertNull(zip.getEntry("bookshelf.json"))
                }
                assertTrue(font.delete())
                BackupConfig.ignoreConfig[key] = true
                BackupConfig.ignoreConfig["readConfig"] = true
                Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
                assertFalse(font.exists())
                BackupConfig.ignoreConfig["readConfig"] = false
                Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
                assertArrayEquals(source.readBytes(), font.readBytes())
                assertFalse(BackupConfig.contentIsEnabled(key))
            }
        } finally {
            font.delete()
            invalid.delete()
        }
    }

    @Test fun onlyManagedShelfFilesAreIncludedAfterLocalOptIn() = runBlocking(Dispatchers.IO) {
        val root = checkNotNull(LocalBookStorage.externalDir).apply { mkdirs() }
        val privateRoot = LocalBookStorage.legacyDir.apply { mkdirs() }
        val id = UUID.randomUUID()
        val managed = root.resolve("local-$id.txt").apply { writeText("managed") }
        val legacy = privateRoot.resolve("private-$id.txt").apply { writeText("legacy") }
        val migrated = privateRoot.resolve("moved-$id.txt").apply { writeText("moved") }
        val hidden = root.resolve("hidden-$id.txt").apply { writeText("not on shelf") }
        val missing = privateRoot.resolve("old-shelf-$id.txt")
        val other = directory.resolve(managed.name).apply { writeText("custom folder") }
        val sources = listOf(managed, legacy, migrated, hidden, missing, other)
        val entries = sources.mapIndexed { index, file ->
            Book(bookUrl = file.path, originName = file.name, name = "local-$index-$id",
                type = BookType.text or BookType.local or (if (file == hidden) BookType.notShelf else 0))
        }
        val archive = directory.resolve("backup.zip")
        val key = BackupConfig.localBookContentKey
        try {
            appDb.bookDao.insert(*entries.toTypedArray())
            entries.last().cacheLocalUri(managed.toUri())
            assertEquals(1 to 0, LocalBookStorage.moveLegacyBooks(arrayOf(migrated)))
            BackupConfig.ignoreConfig.remove(key)
            assertFalse(BackupConfig.contentIsEnabled(key))
            Backup.backupLocked(context, directory.path, uploadWebDav = false)
            ZipFile(archive).use { zip -> assertFalse(zip.entries().asSequence().any { it.name.startsWith("localBooks/") }) }
            BackupConfig.ignoreConfig[key] = false
            BackupConfig.ignoreConfig[BackupConfig.bookshelfContentKey] = true
            Backup.backupLocked(context, directory.path, uploadWebDav = false)
            ZipFile(archive).use { zip -> assertFalse(zip.entries().asSequence().any { it.name.startsWith("localBooks/") }) }
            BackupConfig.ignoreConfig[BackupConfig.bookshelfContentKey] = false
            Backup.backupLocked(context, directory.path, uploadWebDav = false)
            fun assertPayloads(file: File) = ZipFile(file).use { zip ->
                val config = zip.getInputStream(zip.getEntry("config.xml")).bufferedReader().use { it.readText() }
                assertFalse(config.contains(key))
                entries.forEachIndexed { index, item ->
                    val sha = DigestUtil.sha256Hex(item.bookUrl.toByteArray())
                    val payload = zip.getEntry("localBooks/$sha.bin")
                    if (index >= 3) assertNull(payload) else {
                        val expected = listOf("managed", "legacy", "moved")[index]
                        assertEquals(expected, zip.getInputStream(checkNotNull(payload)).bufferedReader().use { it.readText() })
                    }
                }
            }
            assertPayloads(archive)
            val transfer = Backup.backupForLanTransferLocked(context)
            try {
                assertPayloads(transfer)
                assertTrue(LanBackupTransfer.validateBackupArchive(transfer) > 0)
            } finally { transfer.parentFile!!.deleteRecursively() }
            val before = archive.readBytes()
            for (file in listOf(managed, legacy)) {
                val contents = file.readBytes()
                assertTrue(file.delete())
                assertTrue(runCatching { Backup.backupLocked(context, directory.path, uploadWebDav = false) }.isFailure)
                assertArrayEquals(before, archive.readBytes())
                file.writeBytes(contents)
            }
            managed.writeText("")
            assertTrue(runCatching { Backup.backupLocked(context, directory.path, uploadWebDav = false) }.isFailure)
            assertArrayEquals(before, archive.readBytes())
            managed.writeText("managed")
            root.resolve(migrated.name).writeText("edited after migration")
            assertTrue(runCatching { Backup.backupLocked(context, directory.path, uploadWebDav = false) }.isFailure)
            assertArrayEquals(before, archive.readBytes())
            assertTrue(requests.isEmpty())
            assertFalse(File(Backup.backupPath, "localBooks").exists())
        } finally {
            entries.forEach { it.removeLocalUriCache() }
            appDb.bookDao.delete(*entries.toTypedArray())
            sources.forEach { it.delete() }
            root.resolve(migrated.name).delete()
        }
    }

    @Test fun restoreAcrossDevicesReusesVerifiedFileAndProtectsConflicts() = runBlocking(Dispatchers.IO) {
        val root = checkNotNull(LocalBookStorage.externalDir).apply { mkdirs() }
        val id = UUID.randomUUID().toString()
        val conflict = root.resolve("story-$id.txt").apply { writeText("unrelated") }
        val saved = Book(bookUrl = "/data/user/31/old.app/files/books/${conflict.name}",
            originName = conflict.name, name = "restored-$id", type = BookType.local or BookType.text,
            durChapterIndex = 3)
        val sha = DigestUtil.sha256Hex(saved.bookUrl.toByteArray())
        val input = directory.resolve("incoming.zip")
        ZipOutputStream(input.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("bookshelf.json"))
            zip.write(GSON.toJson(listOf(saved)).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("localBooks/$sha.bin"))
            zip.write("book body".toByteArray())
            zip.closeEntry()
        }
        var installed: File? = null
        try {
            BackupConfig.ignoreConfig["localBook"] = true
            Restore.restoreOrThrow(context, input.toUri())
            assertFalse(appDb.bookDao.has(saved.bookUrl))
            assertFalse(RestoredLocalBooks.hasMapping(saved))
            BackupConfig.ignoreConfig["localBook"] = false
            saved.cacheLocalUri(conflict.toUri())
            Restore.restoreOrThrow(context, input.toUri())
            val actual = checkNotNull(appDb.bookDao.getBook(saved.bookUrl))
            assertEquals(saved.originName, actual.originName)
            assertEquals(3, actual.durChapterIndex)
            val copy = File(checkNotNull(actual.getLocalUri().path))
            installed = copy
            assertNotEquals(conflict, copy)
            assertEquals(root, copy.parentFile)
            assertEquals("book body", copy.readText())
            assertEquals("unrelated", conflict.readText())
            actual.cacheLocalUri(conflict.toUri())
            assertEquals(copy.path, actual.getLocalUri().path)
            actual.removeLocalUriCache()
            assertEquals(copy.path, actual.getLocalUri().path)
            assertEquals(saved.bookUrl, LocalBook.importFile(copy.toUri()).bookUrl)
            Restore.restoreOrThrow(context, input.toUri(), lanTransfer = true)
            assertEquals(copy.path, actual.getLocalUri().path)
            assertFalse(File(Backup.backupPath, "localBooks").exists())
            BackupConfig.ignoreConfig[BackupConfig.localBookContentKey] = false
            Backup.backupLocked(context, directory.path, uploadWebDav = false)
            ZipFile(directory.resolve("backup.zip")).use { zip ->
                val entry = checkNotNull(zip.getEntry("localBooks/$sha.bin"))
                assertEquals("book body", zip.getInputStream(entry).bufferedReader().use { it.readText() })
            }
            copy.writeText("replacement")
            val archive = directory.resolve("backup.zip")
            val before = archive.readBytes()
            assertTrue(runCatching { Backup.backupLocked(context, directory.path, uploadWebDav = false) }.isFailure)
            assertArrayEquals(before, archive.readBytes())
            LocalBook.deleteBook(actual, true)
            assertEquals("replacement", copy.readText())
            assertEquals("unrelated", conflict.readText())
            assertTrue(requests.isEmpty())
            Restore.restoreOrThrow(context, input.toUri())
            val recovered = checkNotNull(RestoredLocalBooks.verifiedFile(saved))
            try {
                assertNotEquals(copy, recovered)
                assertEquals("book body", recovered.readText())
                LocalBook.deleteBook(actual, true)
                assertFalse(recovered.exists())
                assertEquals("replacement", copy.readText())
                assertEquals("unrelated", conflict.readText())
            } finally { recovered.delete() }
        } finally {
            saved.removeLocalUriCache()
            appDb.bookDao.delete(saved)
            installed?.delete()
            conflict.delete()
        }
    }

    @Test fun shelfOnlyRestoreCannotClaimAnotherBooksRetainedCopy() = runBlocking(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val saved = Book(bookUrl = "/old/$id.txt", originName = "$id.txt", name = "book-$id",
            type = BookType.local or BookType.text)
        val other = saved.copy(name = "other-$id")
        val separate = saved.copy(bookUrl = "/another/$id.txt", name = "separate-$id")
        val shelf = directory.resolve("bookshelf.json")
        val payloads = directory.resolve("localBooks")
        fun payload(item: Book) = payloads.resolve("${RestoredLocalBooks.id(item)}.bin")
        BackupConfig.ignoreConfig["localBook"] = false
        shelf.writeText(GSON.toJson(listOf(saved)))
        payloads.mkdirs()
        payload(saved).writeText("original")
        Restore.restoreLocked(directory.path)
        val file = checkNotNull(RestoredLocalBooks.verifiedFile(saved))
        try {
            assertTrue(payload(saved).delete())
            assertTrue(payloads.delete())
            shelf.writeText(GSON.toJson(listOf(other)))
            assertTrue(runCatching { Restore.restoreLocked(directory.path) }.isFailure)
            assertEquals(saved.name, appDb.bookDao.getBook(saved.bookUrl)?.name)
            assertEquals(file, RestoredLocalBooks.verifiedFile(saved))

            val renamed = saved.copy(name = "renamed-$id")
            appDb.bookDao.update(renamed)
            shelf.writeText(GSON.toJson(listOf(renamed)))
            Restore.restoreLocked(directory.path)
            assertEquals(file, RestoredLocalBooks.verifiedFile(renamed))

            appDb.bookDao.delete(renamed)
            LocalBook.deleteBook(renamed, false)
            payloads.mkdirs()
            payload(separate).writeText("other file")
            shelf.writeText(GSON.toJson(listOf(separate, other)))
            assertTrue(runCatching { Restore.restoreLocked(directory.path) }.isFailure)
            assertFalse(appDb.bookDao.has(other.bookUrl))
            assertFalse(RestoredLocalBooks.hasMapping(separate))
            assertEquals("original", file.readText())

            payload(saved).writeText("original")
            shelf.writeText(GSON.toJson(listOf(saved)))
            Restore.restoreLocked(directory.path)
            assertEquals(file, RestoredLocalBooks.verifiedFile(saved))
        } finally {
            saved.removeLocalUriCache()
            appDb.bookDao.delete(saved, separate)
            file.delete()
        }
        Unit
    }

    @Test fun restoredTextUsesSavedTocAndReimportOwnsItsFile() = runBlocking(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val original = directory.resolve("manual-$id.txt").apply { writeText("new direct import") }
        val saved = Book(bookUrl = original.path, originName = original.name, name = "test-$id",
            type = BookType.local or BookType.text, charset = "ISO-8859-1",
            tocUrl = "^PART [0-9]+$", latestChapterTime = 1_700_000_000_000L)
        val payload = directory.resolve("localBooks/${RestoredLocalBooks.id(saved)}.bin")
        payload.parentFile!!.mkdirs()
        payload.writeText("PART 1\nCafé\nPART 2\nNext\n", Charsets.ISO_8859_1)
        directory.resolve("bookshelf.json").writeText(GSON.toJson(listOf(saved)))
        BackupConfig.ignoreConfig["localBook"] = false
        val copies = mutableListOf<File>()
        val conflicts = saved.copy(bookUrl = "original:$id")
        var retained: Book? = null
        try {
            appDb.bookDao.insert(conflicts)
            assertTrue(runCatching { Restore.restoreLocked(directory.path) }.isFailure)
            assertTrue(appDb.bookDao.has(conflicts.bookUrl))
            assertFalse(RestoredLocalBooks.hasMapping(saved))
            appDb.bookDao.delete(conflicts)
            appDb.bookDao.insert(saved)
            appDb.bookChapterDao.insert(BookChapter(bookUrl = saved.bookUrl, url = "stale", title = "stale"))
            for (other in listOf(
                saved.copy(name = "other-$id"),
                saved.copy(author = "other-$id"),
                saved.copy(type = BookType.text, origin = "https://example.invalid")
            )) {
                appDb.bookDao.update(other)
                assertTrue(runCatching { Restore.restoreLocked(directory.path) }.isFailure)
                val preserved = checkNotNull(appDb.bookDao.getBook(saved.bookUrl))
                assertEquals(other.name, preserved.name)
                assertEquals(other.author, preserved.author)
                assertEquals(other.origin, preserved.origin)
                assertEquals(1, appDb.bookChapterDao.getChapterCount(saved.bookUrl))
                assertFalse(RestoredLocalBooks.hasMapping(saved))
            }
            appDb.bookDao.update(saved)
            Restore.restoreLocked(directory.path)
            assertEquals(0, appDb.bookChapterDao.getChapterCount(saved.bookUrl))
            val restored = checkNotNull(appDb.bookDao.getBook(saved.bookUrl))
            val copy = checkNotNull(RestoredLocalBooks.verifiedFile(restored)).also(copies::add)
            assertFalse(restored.isLocalModified())
            val chapters = LocalBook.getChapterList(restored)
            assertEquals(saved.tocUrl, restored.tocUrl)
            assertEquals(saved.charset, restored.charset)
            assertEquals(listOf("PART 1", "PART 2"), chapters.map { it.title })
            assertTrue(LocalBook.getContent(restored, chapters.first()).orEmpty().contains("Café"))
            AppConfig.defaultBookTreeUri = directory.toUri().toString()
            directory.resolve("other.zip").writeText("unrelated")
            val archived = restored.copy(type = restored.type or BookType.archive,
                origin = "${BookType.localTag}::other.zip")
            assertNull(archived.getArchiveUri())
            appDb.bookDao.delete(restored)
            LocalBook.deleteBook(restored, false)
            val direct = LocalBook.importFile(copy.toUri())
            retained = direct
            assertEquals(copy.path, direct.bookUrl)
            Restore.restoreLocked(directory.path)
            val second = checkNotNull(RestoredLocalBooks.verifiedFile(saved)).also(copies::add)
            assertNotEquals(copy, second)
            assertEquals(copy.path, direct.getLocalUri().path)
            appDb.bookDao.delete(saved)
            LocalBook.deleteBook(saved, true)
            assertTrue(copy.exists())
            assertFalse(second.exists())
            Restore.restoreLocked(directory.path)
            val third = checkNotNull(RestoredLocalBooks.verifiedFile(saved)).also(copies::add)
            assertTrue(RestoredLocalBooks.hasMapping(saved))
            val reimport = LocalBook.importFile(original.toUri())
            assertTrue(third.isFile)
            assertEquals(original.path, reimport.getLocalUri().path)
            assertFalse(RestoredLocalBooks.hasMapping(reimport))
            reimport.removeLocalUriCache()
            assertEquals("new direct import", LocalBook.getBookInputStream(reimport).bufferedReader().use { it.readText() })
        } finally {
            appDb.bookChapterDao.delByBook(saved.bookUrl)
            appDb.bookDao.delete(saved, conflicts)
            retained?.let { appDb.bookDao.delete(it) }
            saved.removeLocalUriCache()
            copies.forEach { it.delete() }
        }
    }

    @Test fun invalidBookPayloadCleansExtractionAndDoesNotChangeTheShelf() = runBlocking(Dispatchers.IO) {
        val saved = Book(bookUrl = "/old/${UUID.randomUUID()}.txt", originName = "unavailable.txt",
            name = UUID.randomUUID().toString(), type = BookType.local or BookType.text)
        val input = directory.resolve("broken.zip")
        ZipOutputStream(input.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("bookshelf.json"))
            zip.write(GSON.toJson(listOf(saved)).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("localBooks/${RestoredLocalBooks.id(saved)}.bin"))
            zip.closeEntry()
        }
        BackupConfig.ignoreConfig["localBook"] = false
        assertTrue(runCatching { Restore.restoreOrThrow(context, input.toUri()) }.isFailure)
        assertFalse(File(Backup.backupPath, "localBooks").exists())
        assertFalse(RestoredLocalBooks.hasMapping(saved))
        assertFalse(appDb.bookDao.has(saved.bookUrl))
    }

    private fun readArchivedSettings(archive: File): Map<String, *> {
        ZipFile(archive).use { zip ->
            zip.getInputStream(zip.getEntry("config.xml")).use { input ->
                File(directory, "config.xml").outputStream().use { input.copyTo(it) }
            }
        }
        return checkNotNull(readPreferenceSnapshot(context, directory.path, "config"))
    }

    private fun localReadingAndCoverSettings(): Map<String, Any> = mapOf(
        PreferKey.mangaRightToLeft to true,
        PreferKey.showReadTitleChapterNameOnly to true,
        PreferKey.coverTitleAdaptive to false,
        PreferKey.coverCustomFontSize to true,
        PreferKey.coverFont to File("/system/fonts").listFiles().orEmpty().first { it.extension == "ttf" }.path,
        PreferKey.readRecordCover to "light.png",
        PreferKey.readRecordCoverDark to "dark.png",
    )

    @Test fun filteredReadingAndCoverSettingsKeepLocalValuesAcrossDevices() = runBlocking(Dispatchers.IO) {
        val local = localReadingAndCoverSettings()
        preferences.edit().apply { local.forEach { (key, value) -> putValue(key, value) } }.commit()
        BackupConfig.ignoreConfig["readConfig"] = true
        BackupConfig.ignoreConfig["coverConfig"] = true
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        val archive = File(directory, "backup.zip")
        ZipFile(archive).use { zip ->
            val xml = zip.getInputStream(zip.getEntry("config.xml")).bufferedReader().use { it.readText() }
            assertTrue(xml.contains(BackupConfig.ignoreConfigBackupKey))
            assertFalse(xml.contains(BackupConfig.lanReadConfigFilteredKey))
            assertFalse(xml.contains(BackupConfig.lanCoverConfigFilteredKey))
            local.keys.forEach { assertFalse(xml.contains("name=\"$it\"")) }
        }

        BackupConfig.ignoreConfig["readConfig"] = false
        BackupConfig.ignoreConfig["coverConfig"] = false
        preferences.edit().putInt(PreferKey.autoBackupIntervalDays, 1).commit()
        Restore.restoreOrThrow(context, archive.toUri())
        assertEquals(7, AppConfig.autoBackupIntervalDays)
        assertEquals(false, BackupConfig.ignoreConfig["readConfig"])
        assertEquals(false, BackupConfig.ignoreConfig["coverConfig"])
        assertEquals(local, preferences.all.filterKeys { it in local })
    }

    @Test fun lanTransferPreservesLocalValuesOnlyForFilteredGroups() = runBlocking(Dispatchers.IO) {
        val local = localReadingAndCoverSettings()
        val reading = setOf(PreferKey.mangaRightToLeft, PreferKey.showReadTitleChapterNameOnly)
        for ((read, cover) in listOf(true to true, true to false, false to true, false to false)) {
            BackupConfig.ignoreConfig["readConfig"] = read
            BackupConfig.ignoreConfig["coverConfig"] = cover
            // Every key is absent in the archive, either filtered out or unset on the sender.
            preferences.edit().apply {
                local.forEach { (key, value) ->
                    val filtered = if (key in reading) read else cover
                    if (filtered) putValue(key, value) else remove(key)
                }
                putInt(PreferKey.autoBackupIntervalDays, 7)
            }.commit()
            val archive = Backup.backupForLanTransferLocked(context)
            try {
                val config = readArchivedSettings(archive)
                assertEquals(read, config[BackupConfig.lanReadConfigFilteredKey])
                assertEquals(cover, config[BackupConfig.lanCoverConfigFilteredKey])
                assertFalse(BackupConfig.ignoreConfigBackupKey in config)
                assertTrue(local.keys.none { it in config })

                BackupConfig.ignoreConfig.remove("readConfig")
                BackupConfig.ignoreConfig.remove("coverConfig")
                preferences.edit().apply {
                    local.forEach { (key, value) -> putValue(key, value) }
                    putInt(PreferKey.autoBackupIntervalDays, 1)
                }.commit()
                Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
                assertEquals(7, AppConfig.autoBackupIntervalDays)
                val restored = preferences.all
                assertEquals(read, restored[PreferKey.mangaRightToLeft])
                assertEquals(read, restored[PreferKey.showReadTitleChapterNameOnly])
                assertEquals(!cover, restored[PreferKey.coverTitleAdaptive])
                assertEquals(cover, restored[PreferKey.coverCustomFontSize])
                for (key in listOf(PreferKey.coverFont, PreferKey.readRecordCover, PreferKey.readRecordCoverDark)) {
                    assertEquals(key, if (cover) local[key] else null, restored[key])
                }
                assertFalse(preferences.contains(BackupConfig.lanReadConfigFilteredKey))
                assertFalse(preferences.contains(BackupConfig.lanCoverConfigFilteredKey))
                assertFalse("readConfig" in BackupConfig.ignoreConfig)
                assertFalse("coverConfig" in BackupConfig.ignoreConfig)
            } finally {
                archive.parentFile!!.deleteRecursively()
            }
        }
    }

    @Test fun excludedMangaAnimationKeepsBothLocalStorageFormats() = runBlocking(Dispatchers.IO) {
        val reverse = PreferKey.mangaIReaderPrefix + PreferKey.iReaderPageTurnReverse
        BackupConfig.ignoreConfig["readConfig"] = true
        AppConfig.mangaPageAnim = PageAnim.ireaderPageAnim
        preferences.edit().putBoolean(reverse, false).commit()
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        val archive = File(directory, "backup.zip")
        ZipFile(archive).use { zip ->
            val xml = zip.getInputStream(zip.getEntry("config.xml")).bufferedReader().use { it.readText() }
            assertTrue(xml.contains(BackupConfig.ignoreConfigBackupKey))
            assertFalse(xml.contains(BackupConfig.lanReadConfigFilteredKey))
            for (key in listOf(PreferKey.mangaPageAnim, PreferKey.disableMangaPageAnim, reverse)) {
                assertFalse(xml.contains(key))
            }
        }

        BackupConfig.ignoreConfig["readConfig"] = false
        for (legacy in listOf(false, true)) {
            preferences.edit().remove(PreferKey.mangaPageAnim).remove(PreferKey.disableMangaPageAnim)
                .putBoolean(reverse, true).apply {
                    if (legacy) putBoolean(PreferKey.disableMangaPageAnim, true)
                    else putInt(PreferKey.mangaPageAnim, PageAnim.noAnim)
                }.commit()
            Restore.restoreOrThrow(context, archive.toUri())
            assertEquals(PageAnim.noAnim, AppConfig.mangaPageAnim)
            assertEquals(legacy, preferences.contains(PreferKey.disableMangaPageAnim))
            assertEquals(!legacy, preferences.contains(PreferKey.mangaPageAnim))
            assertTrue(preferences.getBoolean(reverse, false))
        }
    }

    @Test fun lanTransferKeepsLegacyNoAnimationWithAndWithoutReadFilter() = runBlocking(Dispatchers.IO) {
        val legacy = PreferKey.disableMangaPageAnim
        val marker = BackupConfig.lanReadConfigFilteredKey
        for (filtered in listOf(true, false)) {
            preferences.edit().remove(PreferKey.mangaPageAnim).putBoolean(legacy, true).commit()
            BackupConfig.ignoreConfig["readConfig"] = filtered
            val archive = Backup.backupForLanTransferLocked(context)
            try {
                val config = readArchivedSettings(archive)
                assertEquals(filtered, config[marker])
                assertFalse(BackupConfig.ignoreConfigBackupKey in config)
                assertFalse(PreferKey.mangaPageAnim in config)
                assertEquals(!filtered, legacy in config)

                BackupConfig.ignoreConfig.remove("readConfig")
                assertEquals(PageAnim.noAnim, AppConfig.mangaPageAnim)
                Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
                assertEquals(PageAnim.noAnim, AppConfig.mangaPageAnim)
                assertTrue(preferences.getBoolean(legacy, false))
                assertFalse(preferences.contains(marker))
                assertFalse("readConfig" in BackupConfig.ignoreConfig)
            } finally {
                archive.parentFile!!.deleteRecursively()
            }
        }
    }

    @Test fun lanFiltersSkipDefaultsButRestoreExplicitValues() = runBlocking(Dispatchers.IO) {
        val source = File(directory, "lan-settings")
        val marker = BackupConfig.lanReadConfigFilteredKey
        val reverse = PreferKey.mangaIReaderPrefix + PreferKey.iReaderPageTurnReverse
        writePreferenceSnapshot(context, source.path, "config") {
            putBoolean(marker, true)
            putBoolean(BackupConfig.lanCoverConfigFilteredKey, true)
            putBoolean(PreferKey.disableMangaPageAnim, true)
            putBoolean(PreferKey.coverTitleAdaptive, true)
        }
        AppConfig.mangaPageAnim = PageAnim.ireaderPageAnim
        BackupConfig.ignoreConfig["readConfig"] = true
        Restore.restoreLocked(source.path, lanTransfer = true)
        assertEquals(PageAnim.ireaderPageAnim, AppConfig.mangaPageAnim)
        assertFalse(preferences.contains(PreferKey.disableMangaPageAnim))

        BackupConfig.ignoreConfig["readConfig"] = false
        BackupConfig.ignoreConfig["coverConfig"] = false
        preferences.edit().putBoolean(reverse, true)
            .putBoolean(PreferKey.coverTitleAdaptive, false)
            .putBoolean(PreferKey.coverCustomFontSize, true)
            .putBoolean(PreferKey.mangaRightToLeft, true)
            .putBoolean(PreferKey.showReadTitleChapterNameOnly, true).commit()
        Restore.restoreLocked(source.path, lanTransfer = true)
        assertEquals(PageAnim.noAnim, AppConfig.mangaPageAnim)
        assertFalse(preferences.contains(PreferKey.mangaPageAnim))
        assertTrue(preferences.getBoolean(reverse, false))
        assertTrue(AppConfig.mangaRightToLeft)
        assertTrue(AppConfig.showReadTitleChapterNameOnly)
        assertTrue(preferences.getBoolean(PreferKey.coverTitleAdaptive, false))
        assertTrue(preferences.getBoolean(PreferKey.coverCustomFontSize, false))

        writePreferenceSnapshot(context, source.path, "config") {
            putBoolean(marker, true)
            putBoolean(BackupConfig.lanCoverConfigFilteredKey, true)
        }
        Restore.restoreLocked(source.path)
        assertEquals(PageAnim.scrollPageAnim, AppConfig.mangaPageAnim)
        assertFalse(AppConfig.mangaRightToLeft)
        assertFalse(AppConfig.showReadTitleChapterNameOnly)
        assertFalse(preferences.getBoolean(PreferKey.coverCustomFontSize, true))
        AppConfig.mangaPageAnim = PageAnim.noAnim
        writePreferenceSnapshot(context, source.path, "config") {
            putString(BackupConfig.ignoreConfigBackupKey, """{"readConfig":true}""")
        }
        Restore.restoreLocked(source.path, lanTransfer = true)
        assertEquals(PageAnim.scrollPageAnim, AppConfig.mangaPageAnim)
    }

    @Test fun mangaAnimationRestoresExplicitValuesAndUnsetDefaultsUnlessIgnored() = runBlocking(Dispatchers.IO) {
        val prefix = PreferKey.mangaIReaderPrefix
        val effect = prefix + PreferKey.iReaderPageTurnEffect
        val reverse = prefix + PreferKey.iReaderPageTurnReverse
        BackupConfig.ignoreConfig["readConfig"] = false
        AppConfig.mangaPageAnim = PageAnim.ireaderPageAnim
        preferences.edit().putString(effect, "2").remove(reverse).commit()
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        val archive = File(directory, "backup.zip")

        AppConfig.mangaPageAnim = PageAnim.noAnim
        preferences.edit().putString(effect, "1").putBoolean(reverse, true).commit()
        BackupConfig.ignoreConfig["readConfig"] = true
        Restore.restoreOrThrow(context, archive.toUri())
        assertEquals(PageAnim.noAnim, AppConfig.mangaPageAnim)
        assertEquals("1", preferences.getString(effect, null))
        assertTrue(preferences.getBoolean(reverse, false))

        BackupConfig.ignoreConfig["readConfig"] = false
        Restore.restoreOrThrow(context, archive.toUri())
        assertEquals(PageAnim.ireaderPageAnim, AppConfig.mangaPageAnim)
        assertEquals("2", preferences.getString(effect, null))
        assertFalse(preferences.getBoolean(reverse, false))
        assertFalse(preferences.contains(PreferKey.disableMangaPageAnim))
    }

    @Test fun legacyMangaSwitchOverridesLocalModeEvenWithSourceIgnoreRecord() = runBlocking(Dispatchers.IO) {
        val source = File(directory, "legacy-manga")
        val reverse = PreferKey.mangaIReaderPrefix + PreferKey.iReaderPageTurnReverse
        writePreferenceSnapshot(context, source.path, "config") {
            putString(BackupConfig.ignoreConfigBackupKey, """{"readConfig":true}""")
            putBoolean(PreferKey.disableMangaPageAnim, true)
        }
        AppConfig.mangaPageAnim = PageAnim.ireaderPageAnim
        preferences.edit().putBoolean(reverse, true).commit()
        BackupConfig.ignoreConfig["readConfig"] = true
        Restore.restoreLocked(source.path)
        assertEquals(PageAnim.ireaderPageAnim, AppConfig.mangaPageAnim)
        assertFalse(preferences.contains(PreferKey.disableMangaPageAnim))

        BackupConfig.ignoreConfig["readConfig"] = false
        Restore.restoreLocked(source.path)
        assertFalse(preferences.contains(PreferKey.mangaPageAnim))
        assertEquals(PageAnim.noAnim, AppConfig.mangaPageAnim)
        assertTrue(preferences.getBoolean(reverse, false))

        writePreferenceSnapshot(context, source.path, "config") {}
        Restore.restoreLocked(source.path)
        assertEquals(PageAnim.scrollPageAnim, AppConfig.mangaPageAnim)
        assertFalse(preferences.contains(PreferKey.disableMangaPageAnim))
        AppConfig.mangaPageAnim = PageAnim.noAnim
        Restore.restoreLocked(source.path)
        assertEquals(PageAnim.scrollPageAnim, AppConfig.mangaPageAnim)
        assertFalse(preferences.contains(PreferKey.mangaPageAnim))
    }

    @Test fun onlyExplicitlyFilteredMissingSettingsSkipLegacyDefaults() = runBlocking(Dispatchers.IO) {
        val source = File(directory, "partial")
        BackupConfig.ignoreConfig["readConfig"] = false
        BackupConfig.ignoreConfig["coverConfig"] = false
        writePreferenceSnapshot(context, source.path, "config") {
            putString(BackupConfig.ignoreConfigBackupKey, """{"readConfig":true,"coverConfig":"true"}""")
            putBoolean(PreferKey.showReadTitleChapterNameOnly, false)
        }
        preferences.edit().putBoolean(PreferKey.mangaRightToLeft, true)
            .putBoolean(PreferKey.showReadTitleChapterNameOnly, true)
            .putBoolean(PreferKey.coverTitleAdaptive, false).commit()
        Restore.restoreLocked(source.path)
        assertTrue(AppConfig.mangaRightToLeft)
        assertFalse(AppConfig.showReadTitleChapterNameOnly)
        assertTrue(preferences.getBoolean(PreferKey.coverTitleAdaptive, false))

        Restore.restoreLocked(source.path, lanTransfer = true)
        assertFalse("LAN transfers do not use the backup ignore list", AppConfig.mangaRightToLeft)

        preferences.edit().putBoolean(PreferKey.mangaRightToLeft, true).commit()
        writePreferenceSnapshot(context, source.path, "config") {}
        Restore.restoreLocked(source.path)
        assertFalse(AppConfig.mangaRightToLeft)

        val local = localReadingAndCoverSettings()
        preferences.edit().apply { local.forEach { (key, value) -> putValue(key, value) } }.commit()
        Restore.restoreLocked(source.path, lanTransfer = true)
        assertFalse(AppConfig.mangaRightToLeft)
        assertFalse(AppConfig.showReadTitleChapterNameOnly)
        assertTrue(preferences.getBoolean(PreferKey.coverTitleAdaptive, false))
        assertFalse(preferences.getBoolean(PreferKey.coverCustomFontSize, true))
        assertFalse(preferences.contains(PreferKey.coverFont))
        assertFalse(preferences.contains(PreferKey.readRecordCover))
        assertFalse(preferences.contains(PreferKey.readRecordCoverDark))
    }

    @Test fun ignoreSelectionRestoresOrdinaryOptionsOnly() {
        fun restore(json: String?) = BackupConfig.restoreIgnoreConfig(BackupConfig.parseIgnoreSelection(json))
        val config = BackupConfig.ignoreConfig
        val local = listOf(
            BackupConfig.localBookContentKey, BackupConfig.readingFontContentKey,
            BackupConfig.cookieContentKey, BackupConfig.runtimeSourceCacheContentKey,
            "localBook", "ignoreCookies", "ignoreSourceVariables"
        )
        local.forEach { config[it] = true }
        config["readConfig"] = true
        val snapshot = BackupConfig.ignoreSelectionJson()
        val saved = GSON.fromJsonObject<Map<String, Boolean>>(snapshot).getOrThrow()
        assertTrue(local.none { it in saved })
        assertTrue(BackupConfig.contentKeys.none { it in saved })
        config["readConfig"] = false
        restore(snapshot)
        assertFalse(BackupConfig.ignoreReadConfig)
        config.remove("readConfig")
        restore(snapshot)
        assertTrue(BackupConfig.ignoreReadConfig)

        val expected = HashMap(config)
        val legacy = local.associateWith { false } + ("unknown" to true)
        restore(GSON.toJson(legacy))
        restore("""{"readConfig":"false"}""")
        restore("invalid")
        restore(null)
        assertEquals(expected, config)
        restore("""{"readConfig":false}""")
        assertTrue(BackupConfig.ignoreReadConfig)
        config.remove("readConfig")
        restore("""{"readConfig":"false"}""")
        assertFalse("Reject non-boolean settings", config.containsKey("readConfig"))
        restore("""{"readConfig":false}""")
        assertEquals(false, config["readConfig"])
        assertTrue(local.all { config[it] == true })
    }

    @Test fun backupContentDialogRestoresCheckedAndUncheckedItemsFromSettings() {
        BackupConfig.ignoreConfig["localBook"] = false
        BackupConfig.ignoreConfig[BackupConfig.readRecordCoverContentKey] = false
        launchSettings()
        clickPreference(PreferKey.backupContent)
        onView(withText(R.string.backup_content_local_books)).inRoot(isDialog()).perform(click())
        onView(withText(R.string.backup_content_bookshelf)).inRoot(isDialog()).perform(click())
        onView(withText(R.string.backup_content_annotations)).inRoot(isDialog()).perform(click())
        pressBack()
        scenario!!.close()
        scenario = null

        runBlocking(Dispatchers.IO) {
            Backup.backupLocked(context, directory.path, uploadWebDav = false)
            val archive = File(directory, "backup.zip")
            ZipFile(archive).use { zip ->
                assertNull(zip.getEntry("bookshelf.json"))
                assertNotNull(zip.getEntry("highlightRule.json"))
                val config = zip.getInputStream(zip.getEntry("config.xml")).bufferedReader().use { it.readText() }
                assertTrue(config.contains(BackupConfig.ignoreConfigBackupKey))
                assertFalse(config.contains(BackupConfig.readingFontContentKey))
                assertFalse(config.contains(BackupConfig.cookieContentKey))
                assertFalse(config.contains(BackupConfig.runtimeSourceCacheContentKey))
                assertFalse(config.contains(BackupConfig.localBookContentKey))
            }
            BackupConfig.ignoreConfig[BackupConfig.bookshelfContentKey] = false
            BackupConfig.ignoreConfig[BackupConfig.annotationContentKey] = true
            BackupConfig.ignoreConfig.remove(BackupConfig.readRecordCoverContentKey)
            BackupConfig.ignoreConfig[BackupConfig.cookieContentKey] = false
            BackupConfig.ignoreConfig[BackupConfig.localBookContentKey] = true
            BackupConfig.ignoreConfig["localBook"] = true
            BackupConfig.saveIgnoreConfig()
            Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
        }
        assertTrue(BackupConfig.ignoreLocalBook)
        assertTrue(BackupConfig.contentIsEnabled(BackupConfig.cookieContentKey))
        assertFalse(BackupConfig.contentIsEnabled(BackupConfig.localBookContentKey))
        assertTrue(BackupConfig.contentIsEnabled(BackupConfig.readRecordCoverContentKey))
        assertEquals(BackupConfig.ignoreConfig, GSON.fromJsonObject<Map<String, Boolean>>(ignoreFile.readText()).getOrThrow())
        launchSettings()
        clickPreference(PreferKey.backupContent)
        onView(withText(R.string.backup_content_bookshelf)).inRoot(isDialog()).check { view, error ->
            if (error != null) throw error
            assertFalse((view as Checkable).isChecked)
        }
        onView(withText(R.string.backup_content_annotations)).inRoot(isDialog()).check { view, error ->
            if (error != null) throw error
            assertTrue((view as Checkable).isChecked)
        }
        screenshot("backup-content-restored")
        pressBack()
    }

    @Test fun restoringDisabledShelfRequiresFreshOptInForLocalFiles() {
        val root = checkNotNull(LocalBookStorage.externalDir).apply { mkdirs() }
        val file = root.resolve("opt-in-${UUID.randomUUID()}.txt")
        val local = Book(bookUrl = file.path, originName = file.name, name = file.nameWithoutExtension,
            type = BookType.local or BookType.text)
        fun checkLocalOption(enabled: Boolean) {
            onView(withText(R.string.backup_content_local_books)).inRoot(isDialog()).check { view, error ->
                if (error != null) throw error
                assertEquals(enabled, checkNotNull(view).isEnabled)
                assertFalse((view as Checkable).isChecked)
            }
        }
        fun checkBackup(includeFile: Boolean) = runBlocking(Dispatchers.IO) {
            Backup.backupLocked(context, directory.path, uploadWebDav = false)
            ZipFile(directory.resolve("backup.zip")).use { zip ->
                assertNotNull(zip.getEntry("bookshelf.json"))
                val payload = zip.getEntry("localBooks/${RestoredLocalBooks.id(local)}.bin")
                if (includeFile) {
                    assertArrayEquals(file.readBytes(), zip.getInputStream(checkNotNull(payload)).use { it.readBytes() })
                } else {
                    assertFalse(zip.entries().asSequence().any { it.name.startsWith("localBooks/") })
                }
            }
        }
        try {
            file.writeText("local book")
            appDb.bookDao.insert(local)
            BackupConfig.ignoreConfig[BackupConfig.localBookContentKey] = false
            runBlocking(Dispatchers.IO) {
                writePreferenceSnapshot(context, directory.path, "config") {
                    putBoolean("backupContent.backupBookshelf", false)
                }
                Restore.restoreLocked(directory.path)
            }
            launchSettings()
            clickPreference(PreferKey.backupContent)
            checkLocalOption(enabled = false)
            screenshot("backup-local-disabled")
            onView(withText(R.string.backup_content_bookshelf)).inRoot(isDialog()).perform(click())
            checkLocalOption(enabled = true)
            pressBack()
            assertFalse(BackupConfig.contentIsEnabled(BackupConfig.localBookContentKey))
            clickPreference(PreferKey.backupContent)
            checkLocalOption(enabled = true)
            checkBackup(includeFile = false)
            onView(withText(R.string.backup_content_local_books)).inRoot(isDialog()).perform(click())
            pressBack()
            checkBackup(includeFile = true)
        } finally {
            local.removeLocalUriCache()
            appDb.bookDao.delete(local)
            file.delete()
        }
    }

    @Test fun backupContentRequiresSettingsAndOnlyKnownBooleanOptionsAreRestored() = runBlocking(Dispatchers.IO) {
        BackupConfig.ignoreConfig[BackupConfig.settingContentKey] = true
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        ZipFile(File(directory, "backup.zip")).use { assertNull(it.getEntry("config.xml")) }
        val expected = HashMap(BackupConfig.ignoreConfig)
        writePreferenceSnapshot(context, directory.path, "config") {
            putBoolean("backupContent.backupBookshelf", false)
            putString("backupContent.backupBackgrounds", "false")
            putBoolean("backupContent.backupCookies", true)
            putBoolean("backupContent.backupSourceVariables", true)
            putBoolean("backupContent.backupReadingFonts", true)
            putBoolean("backupContent.localBook", true)
            putBoolean("backupContent.backupLocalBooks", true)
            putBoolean("backupContent.unknown", true)
        }
        Restore.restoreLocked(directory.path)
        expected[BackupConfig.bookshelfContentKey] = true
        assertEquals(expected, BackupConfig.ignoreConfig)
        assertFalse(preferences.all.keys.any { it.startsWith("backupContent.") })
    }

    @Test fun archiveWithEmptyLegacySettingsRestoresDefaultsAndKeepsLocalPassword() = runBlocking(Dispatchers.IO) {
        val archive = File(directory, "legacy-settings.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("config.xml"))
            zip.write("<map/>".toByteArray())
            zip.closeEntry()
        }
        LocalConfig.password = "existing-local-password"
        preferences.edit().putBoolean(PreferKey.autoBackup, false)
            .putInt(PreferKey.autoBackupIntervalDays, 7).commit()

        Restore.restoreOrThrow(context, archive.toUri())

        assertTrue(AppConfig.autoBackup)
        assertEquals(1, AppConfig.autoBackupIntervalDays)
        assertEquals("existing-local-password", LocalConfig.password)
    }

    @Test fun actualArchiveRestoresExplicitAutoSettingsAndLegacyMissingKeysUseDefaults() = runBlocking(Dispatchers.IO) {
        preferences.edit().putBoolean(PreferKey.autoBackup, false).commit()
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        val archive = File(directory, "backup.zip")
        assertArchive(archive)
        preferences.edit().putBoolean(PreferKey.autoBackup, true).putBoolean(PreferKey.autoBackupWebDav, true)
            .putInt(PreferKey.autoBackupIntervalDays, 1).commit()
        Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
        assertFalse(AppConfig.autoBackup)
        assertFalse(AppConfig.autoBackupWebDav)
        assertEquals(7, AppConfig.autoBackupIntervalDays)
        val legacy = File(directory, "legacy").apply { mkdirs() }
        BackupConfig.ignoreConfig[BackupConfig.readingFontContentKey] = false
        val selection = HashMap(BackupConfig.ignoreConfig)
        Restore.restoreLocked(legacy.path)
        assertFalse("A backup without settings must leave them alone", AppConfig.autoBackup)
        assertEquals(7, AppConfig.autoBackupIntervalDays)
        writePreferenceSnapshot(context, legacy.path, "config") { }
        Restore.restoreLocked(legacy.path)
        assertEquals(selection, BackupConfig.ignoreConfig)
        assertTrue(AppConfig.autoBackup)
        assertTrue(AppConfig.autoBackupWebDav)
        assertEquals(1, AppConfig.autoBackupIntervalDays)
        assertTrue(requests.isEmpty())
    }

    @Test fun webAccessSettingsStayOnThisDeviceAcrossBackupAndLegacyRestore() = runBlocking(Dispatchers.IO) {
        val local = mapOf(
            PreferKey.jsSourceApiTokenRequired to true,
            PreferKey.webDangerousOps to false,
            PreferKey.webTokenMirror to false
        )
        preferences.edit().apply { local.forEach { (key, value) -> putBoolean(key, value) } }.commit()
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        ZipFile(File(directory, "backup.zip")).use { zip ->
            val config = zip.getInputStream(zip.getEntry("config.xml")).bufferedReader().use { it.readText() }
            local.keys.forEach { assertFalse("Archive must omit $it", config.contains(it)) }
        }
        val legacy = File(directory, "legacy")
        writePreferenceSnapshot(context, legacy.path, "config") {
            local.forEach { (key, value) -> putBoolean(key, !value) }
            putBoolean(PreferKey.autoBackup, false)
        }
        Restore.restoreLocked(legacy.path)
        assertFalse(AppConfig.autoBackup)
        local.forEach { (key, value) -> assertEquals(key, value, preferences.all[key]) }
    }

    @Test fun actualArchivePreservesReaderControlsIncludingExplicitFalse() = runBlocking(Dispatchers.IO) {
        val values = linkedMapOf<String, Any>(
            PreferKey.readPaddingLargeControls to true,
            PreferKey.readAloudControlsRealtime to false,
            PreferKey.readAloudControlsPause to false,
            PreferKey.readAloudControlsImmersive to false,
            PreferKey.readAloudControlsPosition to false,
            PreferKey.readAloudControlsAutoHide to true,
            PreferKey.readAloudControlsDrag to true,
            PreferKey.readAloudControlsDock to true,
            PreferKey.readAloudControlsButtonSlide to true,
            PreferKey.readAloudControlsWidth to 185,
            PreferKey.readAloudControlsSize to 60,
            PreferKey.readAloudControlsOpacity to 75,
            PreferKey.readAloudControlsThreshold to 250,
            PreferKey.readAloudControlsX to .25f,
            PreferKey.readAloudControlsY to .65f,
        )
        preferences.edit().apply { values.forEach { (key, value) -> putValue(key, value) } }.commit()
        values.keys.forEach { assertTrue(BackupConfig.keyIsNotIgnore(it)) }
        Backup.backupLocked(context, directory.path, uploadWebDav = false)
        val archive = File(directory, "backup.zip")
        ZipFile(archive).use { zip ->
            val config = zip.getInputStream(zip.getEntry("config.xml")).bufferedReader().use { it.readText() }
            values.keys.forEach { assertTrue("Archive contains $it", config.contains(it)) }
        }
        preferences.edit().apply { values.keys.forEach { remove(it) } }.commit()
        Restore.restoreOrThrow(context, archive.toUri(), lanTransfer = true)
        values.forEach { (key, value) -> assertEquals("Restored $key with its original type", value, preferences.all[key]) }
        assertTrue(requests.isEmpty())
    }

    private fun launchSettings() {
        scenario = ActivityScenario.launch(Intent(context, ConfigActivity::class.java)
            .putExtra("configTag", ConfigTag.BACKUP_CONFIG))
    }

    private fun clickPreference(key: String) {
        var title = ""
        scenario!!.onActivity { activity ->
            val fragment = activity.supportFragmentManager.findFragmentByTag(ConfigTag.BACKUP_CONFIG) as BackupConfigFragment
            title = checkNotNull(fragment.findPreference<Preference>(key)).title.toString()
            fragment.scrollToPreference(key)
        }
        instrumentation.waitForIdleSync()
        screenshot("backup-before-click-$key")
        onView(withText(title)).perform(click())
    }

    private fun assertArchive(file: File, expectedChapter: Int = 7) {
        assertTrue("Actual archive missing: $file", file.isFile && file.length() > 0)
        ZipFile(file).use { zip ->
            val books = zip.getInputStream(checkNotNull(zip.getEntry("bookshelf.json"))).bufferedReader().use {
                GSON.fromJsonArray<Book>(it.readText()).getOrThrow()
            }
            assertEquals(expectedChapter, books.single { it.bookUrl == book.bookUrl }.durChapterIndex)
            assertNotNull(zip.getEntry("config.xml"))
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue("The real backup did not finish", condition())
        instrumentation.waitForIdleSync()
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val rendered = CountDownLatch(1)
        scenario!!.onActivity {
            val decor = it.window.decorView
            decor.postOnAnimation { decor.postOnAnimation { rendered.countDown() } }
        }
        assertTrue(rendered.await(5, TimeUnit.SECONDS))
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }
}

private fun SharedPreferences.Editor.putValue(key: String, value: Any?) {
    when (value) {
        is Boolean -> putBoolean(key, value)
        is Int -> putInt(key, value)
        is Long -> putLong(key, value)
        is Float -> putFloat(key, value)
        is String -> putString(key, value)
        is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
    }
}
