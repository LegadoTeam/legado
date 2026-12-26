package io.legado.app.ui.book.read

import android.content.Intent
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.TextFile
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
 * - 普通动画 -> 墨水屏:监听器挂上
 * - 墨水屏 -> 普通动画:监听器摘除,进度条隐藏
 */
@RunWith(AndroidJUnit4::class)
class AutoPageCountdownListenerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = context.defaultSharedPreferences
    private val savedPreferences = preferences.all.toList().toTypedArray()
    private lateinit var file: File
    private lateinit var book: Book
    private var scenario: ActivityScenario<ReadBookActivity>? = null

    @Before
    fun setUp() {
        savedPreferences.forEach { (key, _) -> preferences.edit().remove(key).commit() }
        assertTrue(
            preferences.edit()
                .putString(PreferKey.themeMode, "0")
                .commit()
        )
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
        scenario?.close()
        scenario = null
        instrumentation.waitForIdleSync()
        if (ReadBook.book?.bookUrl == book.bookUrl) {
            ReadBook.book = null
        }
        TextFile.clear()
        if (::book.isInitialized) appDb.bookDao.delete(book)
        if (::file.isInitialized) file.delete()
        val editor = preferences.edit()
        savedPreferences.forEach { (key, value) ->
            if (key == null) return@forEach
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is String -> editor.putString(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
            }
        }
        assertTrue(editor.commit())
    }

    private fun launchReader(): ReadBookActivity {
        scenario = ActivityScenario.launch(
            Intent(context, ReadBookActivity::class.java)
                .putExtra("bookUrl", book.bookUrl)
                .putExtra("inBookshelf", true)
        )
        var activity: ReadBookActivity? = null
        scenario!!.onActivity { activity = it }
        instrumentation.waitForIdleSync()
        return activity!!
    }

    private fun readView(activity: ReadBookActivity) =
        activity.findViewById<io.legado.app.ui.book.read.page.ReadView>(R.id.read_view)

    private fun switchAnim(activity: ReadBookActivity, anim: Int) {
        ReadBook.book?.setPageAnim(anim)
        activity.upPageAnim(false)
        instrumentation.waitForIdleSync()
    }

    private fun countdownBar(activity: ReadBookActivity): View {
        val view = readView(activity)
        return view.curPage.findViewById(R.id.pb_auto_page_countdown)
    }

    @Test
    fun switchingToEInkWhileAutoPageRunningAttachesListener() {
        val activity = launchReader()
        val view = readView(activity)
        switchAnim(activity, PageAnim.coverPageAnim)
        assertTrue(view.pageDelegate is CoverPageDelegate)
        activity.autoPage()
        assertTrue(view.isAutoPage)
        assertNull(view.autoPager.countdownListener)
        assertEquals(View.GONE, countdownBar(activity).visibility)

        // 运行中切到墨水屏:监听器挂上,倒计时条走起
        switchAnim(activity, PageAnim.eInkPageAnim)
        assertTrue(view.pageDelegate is NoAnimPageDelegate)
        assertTrue(view.isAutoPage)
        assertNotNull(view.autoPager.countdownListener)
        assertEquals(View.VISIBLE, countdownBar(activity).visibility)
    }

    @Test
    fun switchingAwayFromEInkWhileAutoPageRunningDetachesListener() {
        val activity = launchReader()
        val view = readView(activity)
        switchAnim(activity, PageAnim.eInkPageAnim)
        activity.autoPage()
        assertTrue(view.isAutoPage)
        assertNotNull(view.autoPager.countdownListener)

        // 运行中切到普通动画:监听器摘除,倒计时条隐藏
        switchAnim(activity, PageAnim.slidePageAnim)
        assertFalse(view.pageDelegate is NoAnimPageDelegate)
        assertTrue(view.isAutoPage)
        assertNull(view.autoPager.countdownListener)
        assertEquals(View.GONE, countdownBar(activity).visibility)
    }
}
