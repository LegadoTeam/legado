package io.legado.app.ui.book.read

import android.content.Intent
import android.os.SystemClock
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.TextFile
import io.legado.app.ui.book.read.config.ClickActionConfigDialog
import io.legado.app.ui.book.read.page.AutoPager
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.delegate.CoverPageDelegate
import io.legado.app.ui.book.read.page.delegate.NoAnimPageDelegate
import io.legado.app.utils.defaultSharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 回归:自动翻页运行中切换翻页动画时,倒计时进度条监听器必须同步。
 * - 普通动画 -> 墨水屏:监听器挂上,进度条立即显示
 * - 墨水屏 -> 普通动画:监听器摘除,进度条隐藏,自动翻页继续
 * - 单页书自然到书末:统一走 autoPageStop 清理,进度条与监听器不残留
 *
 * 注意:自动翻页(动画模式)持续 postInvalidate,消息队列不会空闲,
 * 因此一律用 runOnMainSync 驱动,不用会先 waitForIdleSync 的 onActivity。
 */
@RunWith(AndroidJUnit4::class)
class AutoPageCountdownListenerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = context.defaultSharedPreferences
    private val savedThemeMode = preferences.getString(PreferKey.themeMode, null)
    private val savedAutoReadSpeed = preferences.getInt(PreferKey.autoReadSpeed, -1)
    private lateinit var file: File
    private lateinit var book: Book
    private var scenario: ActivityScenario<ReadBookActivity>? = null

    @Before
    fun setUp() {
        // 只改用到的偏好,原值在 tearDown 完整恢复;autoReadSpeed 静态缓存同步写入
        assertTrue(
            preferences.edit()
                .putString(PreferKey.themeMode, "0")
                .putInt(PreferKey.autoReadSpeed, 600)
                .commit()
        )
        ReadBookConfig.autoReadSpeed = 600
        file = File.createTempFile("auto-page-countdown-", ".txt", context.cacheDir)
        file.writeText((0 until 500).joinToString("\n") {
            "Line $it: deterministic local reader text for auto page countdown testing."
        })
        book = Book(bookUrl = file.absolutePath, originName = file.name, name = file.name,
            charset = "UTF-8", type = BookType.local or BookType.text, totalChapterNum = 1)
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = book.bookUrl, url = "countdown-chapter",
            title = "Auto page countdown fixture", start = 0L, end = file.length()))
    }

    @After
    fun tearDown() {
        try {
            main {
                val a = resumedActivity()
                if (a?.readerView?.isAutoPage == true) a.autoPageStop()
            }
        } catch (_: Throwable) {
            // Activity 可能已销毁
        }
        scenario?.close()
        scenario = null
        TextFile.clear()
        if (::book.isInitialized) appDb.bookDao.delete(book)
        if (::file.isInitialized) file.delete()
        if (savedAutoReadSpeed == -1) {
            ReadBookConfig.autoReadSpeed = 10
            preferences.edit().remove(PreferKey.autoReadSpeed).commit()
        } else {
            ReadBookConfig.autoReadSpeed = savedAutoReadSpeed
            preferences.edit().putInt(PreferKey.autoReadSpeed, savedAutoReadSpeed).commit()
        }
        val editor = preferences.edit()
        if (savedThemeMode == null) editor.remove(PreferKey.themeMode)
        else editor.putString(PreferKey.themeMode, savedThemeMode)
        assertTrue(editor.commit())
    }

    private fun resumedActivity(): ReadBookActivity? {
        return ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<ReadBookActivity>()
            .firstOrNull()
    }

    /** 只在主线程执行,不等待整个消息队列空闲(自动翻页重绘期间也能返回) */
    private fun main(block: () -> Unit) {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                block()
            } catch (t: Throwable) {
                error = t
            }
        }
        error?.let { throw it }
    }

    private fun launchReader(): ReadBookActivity {
        scenario = ActivityScenario.launch(
            Intent(context, ReadBookActivity::class.java)
                .putExtra("bookUrl", book.bookUrl)
                .putExtra("inBookshelf", true)
        )
        // 关闭点击区域首次引导并限时等排版完成(不限制像素高度,短章节页高可能很小)
        awaitReader("reader layout ready") { activity ->
            activity.supportFragmentManager.fragments
                .filterIsInstance<ClickActionConfigDialog>()
                .forEach { it.view?.findViewById<View>(R.id.iv_close)?.performClick() }
            val page = activity.readerView.curPage.textPage
            ReadBook.book?.bookUrl == book.bookUrl && activity.bottomDialog == 0 &&
                !page.isMsgPage && page.text.isNotBlank() && page.height > 0 &&
                ReadBook.curTextChapter?.isCompleted == true
        }
        var found: ReadBookActivity? = null
        main { found = resumedActivity() }
        return found!!
    }

    private fun awaitReader(description: String, condition: (ReadBookActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        do {
            var ready = false
            main {
                val activity = resumedActivity() ?: return@main
                ready = condition(activity)
            }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Reader did not reach expected state: $description")
    }

    private val ReadBookActivity.readerView: ReadView
        get() = findViewById(R.id.read_view)

    private fun countdownBar(activity: ReadBookActivity): View {
        return activity.readerView.curPage.findViewById(R.id.pb_auto_page_countdown)
    }

    /** 切换动画在主线程做;upPageAnim 内部是协程,用限时等待确认 delegate 与监听器状态落地 */
    private fun switchAnim(anim: Int) {
        main {
            val activity = resumedActivity() ?: return@main
            ReadBook.book?.setPageAnim(anim)
            activity.upPageAnim(false)
        }
        awaitReader("page delegate switched to $anim") { a ->
            val view = a.readerView
            val delegateOk = when (anim) {
                PageAnim.eInkPageAnim -> view.pageDelegate is NoAnimPageDelegate
                PageAnim.coverPageAnim -> view.pageDelegate is CoverPageDelegate
                else -> view.pageDelegate !is NoAnimPageDelegate && view.pageDelegate !is CoverPageDelegate
            }
            // 自动翻页运行时才校验监听器同步;未运行时墨水屏下本就无监听器
            val listenerOk = if (view.isAutoPage) {
                (view.autoPager.countdownListener != null) == (anim == PageAnim.eInkPageAnim)
            } else {
                view.autoPager.countdownListener == null
            }
            delegateOk && listenerOk && ReadBook.pageAnim() == anim
        }
    }

    private fun withReader(description: String, assertion: (ReadBookActivity) -> Unit) {
        var error: Throwable? = null
        main {
            try {
                val a = resumedActivity() ?: throw AssertionError("ReadBookActivity not RESUMED")
                assertion(a)
            } catch (t: Throwable) {
                error = t
            }
        }
        error?.let {
            throw AssertionError("assertion failed in $description: ${it.message}", it)
        }
    }

    @Test
    fun switchingToEInkWhileAutoPageRunningAttachesListenerAndShowsBar() {
        launchReader()
        switchAnim(PageAnim.coverPageAnim)
        main { resumedActivity()?.autoPage() }
        awaitReader("auto page started") { it.readerView.isAutoPage }
        withReader("initial cover auto page") { a ->
            assertTrue(a.readerView.isAutoPage)
            assertNull(a.readerView.autoPager.countdownListener)
            assertEquals(View.GONE, countdownBar(a).visibility)
        }

        // 运行中切到墨水屏:监听器挂上,进度条立即显示(不等首个 tick)
        switchAnim(PageAnim.eInkPageAnim)
        withReader("after switching to eInk") { a ->
            val view = a.readerView
            assertTrue(view.pageDelegate is NoAnimPageDelegate)
            assertTrue(view.isAutoPage)
            assertNotNull(view.autoPager.countdownListener)
            assertEquals(View.VISIBLE, countdownBar(a).visibility)
        }
    }

    @Test
    fun switchingAwayFromEInkWhileAutoPageRunningDetachesListener() {
        launchReader()
        switchAnim(PageAnim.eInkPageAnim)
        main { resumedActivity()?.autoPage() }
        awaitReader("auto page started") { it.readerView.isAutoPage }
        awaitReader("countdown listener attached") { it.readerView.autoPager.countdownListener != null }
        withReader("before switching away") { a ->
            assertNotNull(a.readerView.autoPager.countdownListener)
        }

        // 运行中切到普通动画:监听器摘除,进度条隐藏,自动翻页继续运行
        switchAnim(PageAnim.slidePageAnim)
        withReader("after switching to slide") { a ->
            val view = a.readerView
            assertFalse(view.pageDelegate is NoAnimPageDelegate)
            assertTrue(view.isAutoPage)
            assertNull(view.autoPager.countdownListener)
            assertEquals(View.GONE, countdownBar(a).visibility)
        }
    }

    @Test
    fun bookEndStopsThroughAutoPageStopAndClearsCountdown() {
        // 单页书,短间隔(1 秒)快速自然翻到书末
        assertTrue(preferences.edit().putInt(PreferKey.autoReadSpeed, 1).commit())
        ReadBookConfig.autoReadSpeed = 1
        file.writeText("Only one short page of text for book end testing.")
        appDb.bookChapterDao.update(BookChapter(bookUrl = book.bookUrl, url = "countdown-chapter",
            title = "Auto page countdown fixture", start = 0L, end = file.length()))
        appDb.bookDao.update(book.copy(totalChapterNum = 1))

        launchReader()
        switchAnim(PageAnim.eInkPageAnim)
        main { resumedActivity()?.autoPage() }
        awaitReader("auto page started") { it.readerView.isAutoPage }

        // 自然翻完单页到书末:必须走 autoPageStop 完整清理
        awaitReader("auto page stopped at book end") { !it.readerView.isAutoPage }
        awaitReader("countdown bar hidden after book end") {
            countdownBar(it).visibility == View.GONE
        }
        awaitReader("listener cleared after book end") {
            it.readerView.autoPager.countdownListener == null
        }
        // 等一个 tick 周期,确认停止后进度条不复现(reset 不再发进度)
        SystemClock.sleep(1500)
        withReader("after extra tick cycle at book end") { a ->
            assertEquals(View.GONE, countdownBar(a).visibility)
            assertNull(a.readerView.autoPager.countdownListener)
            assertFalse(a.readerView.isAutoPage)
        }
    }

    private val autoPagerProgressField = AutoPager::class.java.getDeclaredField("progress")
        .apply { isAccessible = true }

    @Test
    fun restartAfterStopInAnimatedModeStartsScrollFromZero() {
        launchReader()
        switchAnim(PageAnim.coverPageAnim)
        // 3 秒滚一屏,走过一小段后立即停止
        assertTrue(preferences.edit().putInt(PreferKey.autoReadSpeed, 3).commit())
        main {
            ReadBookConfig.autoReadSpeed = 3
            resumedActivity()?.autoPage()
        }
        awaitReader("auto page started") { it.readerView.isAutoPage }
        awaitReader("scrolled part of screen") {
            it.readerView.isAutoPage && autoPagerProgressField.getInt(it.readerView.autoPager) > 0
        }
        main { resumedActivity()?.autoPageStop() }
        awaitReader("auto page stopped") { !it.readerView.isAutoPage }

        // 同一页重开:必须在零进度开始,不沿用上次滚动量
        var progressOnRestart = -1
        main {
            val a = resumedActivity() ?: throw AssertionError("activity not resumed")
            a.autoPage()
            progressOnRestart = autoPagerProgressField.getInt(a.readerView.autoPager)
        }
        assertEquals(0, progressOnRestart)
        withReader("auto page restarted") { assertTrue(it.readerView.isAutoPage) }
    }
}
