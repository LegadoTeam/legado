package io.legado.app.model

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.help.book.BookHelp
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.utils.defaultSharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class ReadBookSessionTest : ReadBook.CallBack {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val prefs = instrumentation.targetContext.defaultSharedPreferences
    private val savedPrefs = prefs.all
    private val previousBook = ReadBook.book
    private val previousSource = ReadBook.bookSource
    private val previousCallback = ReadBook.callBack
    private val previousPrefetch = ReadBook.preDownloadTask
    private val previousSuccesses = CacheBook.successDownloadSet.toSet()
    private val previousErrors = CacheBook.errorDownloadMap.toMap()
    private var ownsReader = false
    private val requests = LinkedBlockingQueue<String>()
    @Volatile private var responseGate: CountDownLatch? = null
    private val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            val gate = responseGate
            requests.add(session.uri)
            gate?.await(10, SECONDS)
            return newFixedLengthResponse(Response.Status.OK, "text/html",
                "<html><body>Content from ${session.uri}</body></html>")
        }
    }
    private val source = BookSource(bookSourceUrl = "https://session.invalid/${UUID.randomUUID()}",
        bookSourceName = "Session", ruleContent = ContentRule(content = "body@text"))
    private fun book(id: String) = Book(bookUrl = "${source.bookSourceUrl}/$id", name = "Book $id " + UUID.randomUUID(),
        origin = source.bookSourceUrl, totalChapterNum = 3, canUpdate = false)
    private val a = book("A")
    private val b = book("B")

    // Keep the requested chapter outside the layout window. Same index and title mean the
    // old chapter would have exactly the new chapter's filename if paired with the wrong book.
    private fun chapter(book: Book) = BookChapter(bookUrl = book.bookUrl,
        url = "http://127.0.0.1:${server.listeningPort}/${book.bookUrl.last()}", index = 2, title = "Three")

    @Before fun setup() {
        // resetData and unregister cancel the reader's children and may close all cache jobs.
        check(previousPrefetch?.isCompleted != false && CacheBook.cacheBookMap.isEmpty() &&
            listOf(ReadBook, ReadBook.downloadScope).all { scope ->
                scope.coroutineContext[Job]!!.children.none { !it.isCompleted }
            }) { "Reader and download jobs must be idle before this test" }
        ownsReader = true
        prefs.edit().putInt(PreferKey.preDownloadNum, 2).putBoolean(PreferKey.cronet, false)
            .putBoolean(PreferKey.enableReadRecord, false).commit()
        server.start()
        appDb.bookSourceDao.insert(source)
        appDb.bookDao.insert(a, b)
        for (book in listOf(a, b)) {
            val third = chapter(book)
            appDb.bookChapterDao.insert(
                third.copy(url = "${third.url}/0", index = 0, title = "One"),
                third.copy(url = "${third.url}/1", index = 1, title = "Two"),
                third
            )
        }
        instrumentation.runOnMainSync {
            ReadBook.callBack = this
            ReadBook.resetData(a)
            ReadBook.preDownloadTask = null
        }
    }

    private fun assertNoEscapedDownload(book: Book) {
        instrumentation.waitForIdleSync()
        val request = requests.poll(2, SECONDS)
        if (request != null) runBlocking {
            withTimeout(10_000) {
                ReadBook.downloadScope.coroutineContext[Job]!!.children.toList().joinAll()
            }
        }
        assertNull("Request $request wrote into ${book.name}", BookHelp.getContent(book, chapter(book)))
        assertNull("Request escaped its reader session", request)
    }

    @Test fun queuedChapterCannotUseTheNextBooksCacheOrBlockItsOwnLoad() {
        // Dispatchers.Main cannot start the queued lookup until after the book switch.
        instrumentation.runOnMainSync {
            ReadBook.loadContent(2)
            ReadBook.resetData(b)
        }
        assertNoEscapedDownload(b)
        runBlocking { withTimeout(10_000) { ReadBook.loadContentAwait(2) } }
        assertEquals(listOf("/B"), requests.toList())
        assertTrue(BookHelp.getContent(b, chapter(b))?.contains("Content from /B") == true)
    }

    @Test fun reopeningTheSameBookDiscardsQueuedLookups() {
        instrumentation.runOnMainSync {
            ReadBook.loadContent(2)
            ReadBook.resetData(a)
        }
        assertNoEscapedDownload(a)
        runBlocking { withTimeout(10_000) { ReadBook.loadContentAwait(2) } }
        assertEquals(listOf("/A"), requests.toList())
        assertTrue(BookHelp.getContent(a, chapter(a))?.contains("Content from /A") == true)
    }

    @Test fun unregisterCancelsAwaitedChapterWhileServerIsResponding() {
        val gate = CountDownLatch(1)
        responseGate = gate
        runBlocking {
            val load = async(Dispatchers.IO) { ReadBook.loadContentAwait(2) }
            try {
                assertEquals("/A", requests.poll(5, SECONDS))
                instrumentation.runOnMainSync { assertTrue(ReadBook.unregister(this@ReadBookSessionTest)) }
            } finally {
                gate.countDown()
            }
            withTimeout(10_000) { load.join() }
            assertTrue("The pending load must observe cancellation", load.isCancelled)
        }
        assertNoEscapedDownload(a)
    }

    @Test fun reimportingTheSameSourceKeepsThePendingChapterCallback() {
        val gate = CountDownLatch(1)
        responseGate = gate
        val completed = CountDownLatch(1)
        runBlocking {
            val load = async(Dispatchers.IO) { ReadBook.loadContentAwait(2) { completed.countDown() } }
            try {
                assertEquals("/A", requests.poll(5, SECONDS))
                instrumentation.runOnMainSync { ReadBook.bookSource = source.copy() }
            } finally {
                gate.countDown()
            }
            withTimeout(10_000) { load.await() }
        }
        assertEquals(0L, completed.count)
        assertTrue(BookHelp.getContent(a, chapter(a))?.contains("Content from /A") == true)
    }

    @Test fun manualDownloadDeliversOneLayoutAndKeepsTheWaitingReadersCallback() {
        prefs.edit().putInt(PreferKey.preDownloadNum, 0).commit()
        val first = checkNotNull(appDb.bookChapterDao.getChapter(a.bookUrl, 0))
        val layouts = AtomicInteger()
        val callbacks = AtomicInteger()
        instrumentation.runOnMainSync {
            if (ChapterProvider.viewWidth == 0) {
                val display = instrumentation.targetContext.resources.displayMetrics
                ChapterProvider.upViewSize(display.widthPixels, display.heightPixels)
            }
            ReadBook.callBack = object : ReadBook.CallBack by this@ReadBookSessionTest {
                override fun onLayoutPageCompleted(index: Int, page: TextPage) {
                    if (page.chapterIndex == 0 && index == 0) layouts.incrementAndGet()
                }
            }
        }
        val gate = CountDownLatch(1)
        responseGate = gate
        val model = CacheBook.getOrCreate(source, a)
        model.addDownload(0, 0)
        runBlocking {
            val manual = async(Dispatchers.IO) { coroutineScope { model.download(this, Dispatchers.IO) } }
            try {
                assertEquals("/A/0", requests.poll(5, SECONDS))
                val (ticket, owner) = model.downloads.claimRead(0)
                assertFalse("Manual download must already own chapter 0", owner)
                ReadBook.loadContent(0, resetPageOffset = true) { callbacks.incrementAndGet() }
                withTimeout(5_000) { while (ticket.waitingLayoutToken == null) delay(10) }
            } finally {
                gate.countDown()
            }
            withTimeout(10_000) {
                manual.await()
                ReadBook.downloadScope.coroutineContext[Job]!!.children.toList().joinAll()
                ReadBook.coroutineContext[Job]!!.children.toList().joinAll()
            }
        }
        assertTrue(BookHelp.getContent(a, first)?.contains("Content from /A/0") == true)
        assertTrue("Only one HTTP request is expected", requests.isEmpty())
        assertTrue(ReadBook.curTextChapter?.isCompleted == true)
        assertEquals("layouts=${layouts.get()} successes=${callbacks.get()}", 1, layouts.get())
        assertEquals(1, callbacks.get())
    }

    @Test fun manualCacheAfterExitSavesTextWithoutRestartingTheReader() {
        instrumentation.runOnMainSync { assertTrue(ReadBook.unregister(this)) }
        val first = checkNotNull(appDb.bookChapterDao.getChapter(a.bookUrl, 0))
        val model = CacheBook.getOrCreate(source, a)
        model.addDownload(0, 0)
        runBlocking {
            withTimeout(10_000) { coroutineScope { model.download(this, Dispatchers.IO) } }
        }
        instrumentation.waitForIdleSync()
        assertTrue(BookHelp.getContent(a, first)?.contains("Content from /A/0") == true)
        assertNull(ReadBook.curTextChapter)
        assertNull(ReadBook.preDownloadTask)
        assertEquals(listOf("/A/0"), requests.toList())
    }

    @Test fun unregisterCancelsChapterBeforeLookupStarts() {
        instrumentation.runOnMainSync {
            ReadBook.loadContent(2)
            assertTrue(ReadBook.unregister(this))
        }
        assertNoEscapedDownload(a)
    }

    @Test fun queuedPrefetchCannotRestartAfterReaderExit() {
        val gate = CountDownLatch(1)
        ReadBook.executor.execute { gate.await(10, SECONDS) }
        try {
            instrumentation.runOnMainSync {
                ReadBook.skipToPage(0)
                assertTrue(ReadBook.unregister(this))
            }
        } finally {
            gate.countDown()
        }
        ReadBook.executor.submit(Runnable {}).get(5, SECONDS)
        assertNull("Queued prefetch created a new job after exit", ReadBook.preDownloadTask)
    }

    @After fun cleanup() {
        if (!ownsReader) return
        instrumentation.runOnMainSync {
            ReadBook.callBack = this
            ReadBook.unregister(this)
        }
        // Cancellation is asynchronous. Do not let a failed case leave reader jobs for the next one.
        runBlocking {
            withTimeout(10_000) {
                listOf(ReadBook, ReadBook.downloadScope).flatMap { scope ->
                    scope.coroutineContext[Job]!!.children.toList()
                }.joinAll()
            }
        }
        instrumentation.runOnMainSync {
            previousBook?.let { ReadBook.resetData(it) }
            ReadBook.book = previousBook
            ReadBook.bookSource = previousSource
            ReadBook.callBack = previousCallback
            ReadBook.preDownloadTask = previousPrefetch
        }
        for (book in listOf(a, b)) {
            CacheBook.cacheBookMap.remove(book.bookUrl)?.stop()
            for (index in 0..2) {
                val saved = appDb.bookChapterDao.getChapter(book.bookUrl, index) ?: continue
                CacheBook.successDownloadSet.remove(saved.primaryStr())
                CacheBook.errorDownloadMap.remove(saved.primaryStr())
            }
            BookHelp.clearCache(book)
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookDao.delete(book)
        }
        CacheBook.successDownloadSet.addAll(previousSuccesses)
        CacheBook.errorDownloadMap.putAll(previousErrors)
        server.stop()
        appDb.bookSourceDao.delete(source)
        prefs.edit().apply {
            for (key in listOf(PreferKey.preDownloadNum, PreferKey.cronet, PreferKey.enableReadRecord)) {
                when (val old = savedPrefs[key]) {
                    is Int -> putInt(key, old)
                    is Boolean -> putBoolean(key, old)
                    else -> remove(key)
                }
            }
        }.commit()
    }

    override fun upMenuView() = Unit
    override fun loadChapterList(book: Book) = Unit
    override fun upContent(relativePosition: Int, resetPageOffset: Boolean, readPositionVersion: Long?,
        success: (() -> Unit)?) = Unit
    override suspend fun upContentAwait(relativePosition: Int, resetPageOffset: Boolean,
        readPositionVersion: Long?, success: (() -> Unit)?) = Unit
    override fun pageChanged() = Unit
    override fun contentLoadFinish() = Unit
    override fun upPageAnim(upRecorder: Boolean) = Unit
    override fun notifyBookChanged() = Unit
    override fun sureNewProgress(target: ReadBook.ProgressTarget, progress: BookProgress) = Unit
    override fun cancelSelect() = Unit
}
