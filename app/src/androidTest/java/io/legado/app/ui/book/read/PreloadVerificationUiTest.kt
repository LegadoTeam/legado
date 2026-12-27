package io.legado.app.ui.book.read

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.LocalConfig
import io.legado.app.model.CacheBook
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.browser.WebViewActivity
import io.legado.app.utils.defaultSharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PreloadVerificationUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefs = context.defaultSharedPreferences
    private val savedPrefs = listOf(PreferKey.preDownloadNum, PreferKey.cronet, PreferKey.blockSourceNavigation)
        .associateWith { prefs.all[it] }
    private val savedHelp = listOf("readHelpVersion", "readMenuHelpVersion").associateWith { LocalConfig.all[it] }
    private val id = UUID.randomUUID().toString()
    private val source = BookSource(bookSourceUrl = "https://verification.invalid/$id", bookSourceName = "Local fixture")
    private val book = Book(bookUrl = "${source.bookSourceUrl}/book", tocUrl = "${source.bookSourceUrl}/toc",
        name = "Verification $id", author = "Fixture", origin = source.bookSourceUrl, totalChapterNum = 2,
        canUpdate = false).apply { setPageAnim(PageAnim.noAnim); setUseReplaceRule(false) }
    private lateinit var next: BookChapter
    private lateinit var scenario: ActivityScenario<ReadBookActivity>
    private val releaseNext = CountDownLatch(1)
    private val requests = AtomicInteger()
    private val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            val html = when (session.uri) {
                "/1" -> {
                    check(releaseNext.await(30, TimeUnit.SECONDS))
                    "Open the local verification page"
                }
                "/verify" -> if (requests.incrementAndGet() == 1) {
                    "<html><head><title>Local check</title><meta name='viewport' content='width=device-width'>" +
                        "</head><body><h2>Chapter two</h2>Confirm to continue reading.</body></html>"
                } else "<p>Verified chapter two.</p>"
                else -> return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "missing")
            }
            return newFixedLengthResponse(Response.Status.OK, "text/html", html)
                .apply { addHeader("Cache-Control", "no-store") }
        }
    }

    @Before fun openReader() {
        // Adjacent chapters load even with longer-range prefetch disabled.
        prefs.edit().putInt(PreferKey.preDownloadNum, 0).putBoolean(PreferKey.cronet, false)
            .putBoolean(PreferKey.blockSourceNavigation, false).commit()
        LocalConfig.edit().putInt("readHelpVersion", 1).putInt("readMenuHelpVersion", 1).commit()
        server.start()
        val base = "http://127.0.0.1:${server.listeningPort}"
        source.getContentRule().content = "@js:java.startBrowserAwait('$base/verify', 'Verify').body()"
        val current = BookChapter(bookUrl = book.bookUrl, url = "$base/0", index = 0, title = "One")
        next = BookChapter(bookUrl = book.bookUrl, url = "$base/1", index = 1, title = "Two")
        appDb.bookSourceDao.insert(source)
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(current, next)
        BookHelp.saveText(book, current, "Cached chapter one.")
        scenario = ActivityScenario.launch(Intent(context, ReadBookActivity::class.java)
            .putExtra("bookUrl", book.bookUrl).putExtra("inBookshelf", true))
        awaitReader(0, "Cached chapter one")
        releaseNext.countDown()
        var page: WebViewActivity? = null
        await("local verification page") {
            page = verification()
            val web = page?.findViewById<ViewGroup>(R.id.web_view_container)?.getChildAt(0) as? WebView
            page?.hasWindowFocus() == true && web != null && web.title == "Local check" && web.progress == 100
        }
        // Stay on the same page beyond two cancellation polls before giving any input.
        SystemClock.sleep(2200)
        await("verification still foreground") { verification() === page && page?.hasWindowFocus() == true }
        assertEquals(1, requests.get())
        assertNull(BookHelp.getContent(book, next))
    }

    @Test fun confirmResumesAdjacentDownloadAndDisplaysChapter() {
        screenshot("reader-preload-verification")
        onView(withId(R.id.menu_ok)).perform(click())
        awaitReader(0, "Cached chapter one")
        await("prefetched chapter") { ReadBook.nextTextChapter?.isCompleted == true }
        assertEquals(2, requests.get())
        assertTrue(BookHelp.getContent(book, next)?.contains("Verified chapter two") == true)
        scenario.onActivity { assertTrue(ReadBook.moveToNextChapter(true)) }
        awaitReader(1, "Verified chapter two")
        screenshot("reader-preload-verified-chapter")
    }

    @Test fun backDismissesVerificationWithoutSaving() {
        pressBack()
        await("download released") { CacheBook.cacheBookMap[book.bookUrl]?.isRun() != true }
        awaitReader(0, "Cached chapter one")
        assertEquals(1, requests.get())
        assertNull(BookHelp.getContent(book, next))
    }

    private fun verification() = ActivityLifecycleMonitorRegistry.getInstance()
        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<WebViewActivity>().singleOrNull {
            it.intent.getStringExtra("sourceOrigin") == source.bookSourceUrl &&
                it.intent.getStringExtra("verificationResultKey") != null && !it.isFinishing
        }

    private fun awaitReader(index: Int, text: String) = await("reader chapter $index") {
        val reader = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<ReadBookActivity>().singleOrNull() ?: return@await false
        val page = reader.findViewById<ReadView>(R.id.read_view).curPage.textPage
        reader.isInitFinish && reader.hasWindowFocus() && ReadBook.book?.bookUrl == book.bookUrl &&
            ReadBook.durChapterIndex == index && page.textChapter === ReadBook.curTextChapter &&
            page.textChapter.isCompleted && !page.isMsgPage && page.text.contains(text)
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for $description, verification requests=${requests.get()}")
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    @After fun tearDown() {
        releaseNext.countDown()
        instrumentation.runOnMainSync { verification()?.finish() }
        if (::scenario.isInitialized) scenario.close()
        server.stop()
        CacheBook.cacheBookMap.remove(book.bookUrl)?.stop()
        if (::next.isInitialized) {
            BookHelp.delContent(book, next)
            CacheBook.successDownloadSet.remove(next.primaryStr())
            CacheBook.errorDownloadMap.remove(next.primaryStr())
        }
        BookHelp.clearCache(book)
        appDb.bookChapterDao.delByBook(book.bookUrl)
        appDb.bookDao.delete(book)
        appDb.bookSourceDao.delete(source)
        for ((store, values) in listOf(prefs to savedPrefs, LocalConfig to savedHelp)) {
            store.edit().apply {
                values.forEach { (key, value) ->
                    when (value) {
                        null -> remove(key)
                        is Int -> putInt(key, value)
                        is Boolean -> putBoolean(key, value)
                    }
                }
            }.commit()
        }
    }
}
