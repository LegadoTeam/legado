package io.legado.app.ui.book.read

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import androidx.recyclerview.widget.LinearLayoutManager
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
import io.legado.app.help.EnhancedProgressSync
import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.TextFile
import io.legado.app.ui.book.info.recordBookInfoNavigation
import io.legado.app.ui.book.read.config.ClickActionConfigDialog
import io.legado.app.ui.book.read.config.MoreConfigDialog
import io.legado.app.ui.book.read.page.ContentTextView
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.delegate.CoverPageDelegate
import io.legado.app.ui.book.read.page.delegate.SimulationPageDelegate
import io.legado.app.ui.book.read.page.entities.PageDirection
import io.legado.app.utils.canvasrecorder.CanvasRecorderFactory
import io.legado.app.utils.defaultSharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class MouseWheelScrollTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = context.defaultSharedPreferences
    private val dependencies = listOf(
        PreferKey.mouseWheelPage to PreferKey.mouseWheelScrollSpeed,
        PreferKey.volumeKeyPage to PreferKey.volumeKeyPageOnPlay,
        PreferKey.pullToToggleBookmark to PreferKey.pullBookmarkDistance,
        PreferKey.textSelectAble to PreferKey.longPressSelectParagraph,
        PreferKey.showReadTitleAddition to PreferKey.showReadTitleChapterNameOnly
    )
    private val savedPreferences = (dependencies.flatMap { (parent, child) -> listOf(parent, child) } +
        listOf(PreferKey.simulationCancelOnReverse, PreferKey.pageTouchSlop))
        .associateWith { preferences.all[it] }
    private lateinit var file: File
    private lateinit var book: Book
    private var scenario: ActivityScenario<ReadBookActivity>? = null
    // This is the offset used by ContentTextView.drawPage, not a duplicate speed calculation.
    private val pageOffset = ContentTextView::class.java.getDeclaredField("pageOffset")
        .apply { isAccessible = true }

    @Before
    fun setUp() {
        assertTrue(preferences.edit().putBoolean(PreferKey.mouseWheelPage, true)
            .remove(PreferKey.mouseWheelScrollSpeed).commit())
        file = File.createTempFile("mouse-wheel-", ".txt", context.cacheDir)
        file.writeText((0 until 300).joinToString("\n") {
            "Line $it: deterministic local reader text for mouse wheel scrolling."
        })
        book = Book(bookUrl = file.absolutePath, originName = file.name, name = file.name,
            charset = "UTF-8", type = BookType.local or BookType.text, totalChapterNum = 1)
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = book.bookUrl, url = "wheel-chapter",
            title = "Mouse wheel fixture", start = 0L, end = file.length()))
    }

    @After
    fun tearDown() {
        scenario?.close()
        TextFile.clear()
        if (::book.isInitialized) appDb.bookDao.delete(book)
        if (::file.isInitialized) file.delete()
        val editor = preferences.edit()
        savedPreferences.forEach { (key, value) ->
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
            }
        }
        assertTrue(editor.commit())
    }

    @Test
    fun bookInfoDistinguishesAnUnchangedEntryFromAChapterOrBookmarkJump() {
        book.totalChapterNum = 16
        book.durChapterIndex = 14
        book.durChapterPos = 32
        withReaderProgressMarker(book) {
            assertFalse(recordBookInfoNavigation(book, 14, 32))
            assertFalse(EnhancedProgressSync.hasPendingChange(book))
            assertTrue(recordBookInfoNavigation(book, 14, 8))
            assertTrue(EnhancedProgressSync.hasPendingChange(book, 14, 8))
            assertTrue(recordBookInfoNavigation(book, 7, 0))
            assertTrue(EnhancedProgressSync.hasPendingChange(book, 7, 0))
        }
    }

    @Test
    fun restoringScrollDoesNotRecordMovementButSearchCaptureAfterScrollingDoes() {
        launchReader(PageAnim.scrollPageAnim)
        withReaderProgressMarker(book) {
            scenario!!.onActivity { activity ->
                val view = activity.readerView
                val page = view.curPage
                val target = page.textPage.lines.drop(1).first { it.charSize > 1 }
                val restored = target.chapterPosition + 1
                ReadBook.durChapterPos = restored
                page.setContent(page.textPage, resetPageOffset = true, chapterPosition = restored)
                assertEquals(target.chapterPosition, view.getReadPosition()?.second?.chapterPosition)
                view.updateScrollReadPosition()
                assertEquals(restored, ReadBook.durChapterPos)
                assertFalse(EnhancedProgressSync.hasPendingChange(book))

                page.scroll(-(page.textPage.height / 3).toInt())
                val visible = checkNotNull(view.getReadPosition()).second.chapterPosition
                assertTrue(visible > restored)
                // Search captures the scroll position before the activity pauses.
                view.updateScrollReadPosition()
                view.updateScrollReadPosition()
                assertTrue(EnhancedProgressSync.hasPendingChange(book, 0, visible))
            }
        }
    }

    @Test
    fun highlightJumpRecordsTheResolvedAnchorInsteadOfTheOriginalOffset() {
        launchReader(PageAnim.coverPageAnim)
        withReaderProgressMarker(book) {
            val target = "Line 12:"
            scenario!!.onActivity {
                ReadBook.openChapter(0, 1, highlightLayoutTitleLength = 0, highlightAnchorText = target)
            }
            awaitReader {
                ReadBook.curTextChapter?.isCompleted == true &&
                    EnhancedProgressSync.hasPendingChange(book, 0, ReadBook.durChapterPos)
            }
            val chapter = checkNotNull(ReadBook.curTextChapter)
            val offset = chapter.pages.flatMap { it.lines }.first { target in it.text }.let {
                it.chapterPosition + it.text.indexOf(target)
            }
            assertTrue(offset > 1)
            assertEquals(offset, ReadBook.durChapterPos)
        }
    }

    @Test
    fun defaultHalfAndDoubleSpeedMoveRealContentAndSwitchStopsMovement() {
        launchReader(PageAnim.scrollPageAnim)
        assertEquals(100, AppConfig.mouseWheelScrollSpeed)
        assertScrollDelta(-50) { dispatchScroll(it, -1f) }
        setSpeed(50)
        assertScrollDelta(-25) { dispatchScroll(it, -1f) }
        setSpeed(200)
        assertScrollDelta(-100) { dispatchScroll(it, -1f) }
        assertScrollDelta(100) { dispatchScroll(it, 1f) }
        assertTrue(preferences.edit().putBoolean(PreferKey.mouseWheelPage, false).commit())
        assertScrollDelta(0) { dispatchScroll(it, -1f) }
        assertTrue(preferences.edit().putBoolean(PreferKey.mouseWheelPage, true).commit())
        assertScrollDelta(-100) { dispatchScroll(it, -1f) }
        setSpeed(1)
        assertScrollDelta(-5) { dispatchScroll(it, -1f) }
        setSpeed(500)
        assertScrollDelta(-200) { dispatchScroll(it, -1f) }
    }

    @Test
    fun rotaryUsesScrollAxisAndInvalidOrHorizontalEventsDoNotMoveContent() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        launchReader(PageAnim.scrollPageAnim)
        assertScrollDelta(-50) { dispatchScroll(it, -1f) }
        setSpeed(200)
        assertScrollDelta(-100) {
            dispatchScroll(it, -1f, InputDevice.SOURCE_ROTARY_ENCODER, MotionEvent.AXIS_SCROLL)
        }
        assertScrollDelta(0) { activity ->
            dispatchScroll(activity, 0f)
            dispatchScroll(activity, -1f, axis = MotionEvent.AXIS_HSCROLL)
            dispatchScroll(activity, Float.NaN)
            dispatchScroll(activity, Float.POSITIVE_INFINITY)
            dispatchScroll(activity, -1f, InputDevice.SOURCE_ROTARY_ENCODER, MotionEvent.AXIS_VSCROLL)
        }
        assertTrue(preferences.edit().putBoolean(PreferKey.mouseWheelPage, false).commit())
        assertScrollDelta(0) {
            dispatchScroll(it, -1f, InputDevice.SOURCE_ROTARY_ENCODER, MotionEvent.AXIS_SCROLL)
        }
    }

    @Test
    fun pagedModeKeepsOnePagePerDebouncedBurstAtDifferentSpeeds() {
        launchReader(PageAnim.noAnim)
        listOf(50, 100, 200, 400).forEach { speed ->
            setSpeed(speed)
            val before = currentPage()
            scenario!!.onActivity { activity ->
                repeat(3) { dispatchScroll(activity, -1f) }
                assertEquals("Wheel paging remains delayed", before,
                    activity.readerView.curPage.textPage.index)
            }
            awaitReader { it.readerView.curPage.textPage.index == before + 1 }
            SystemClock.sleep(350)
            assertEquals("Speed $speed must not multiply page turns", before + 1, currentPage())
        }
        val before = currentPage()
        scenario!!.onActivity {
            dispatchScroll(it, 0f)
            dispatchScroll(it, -1f, axis = MotionEvent.AXIS_HSCROLL)
            dispatchScroll(it, Float.NaN)
        }
        SystemClock.sleep(350)
        assertEquals("Ignored axes must not accidentally turn backwards", before, currentPage())
        scenario!!.onActivity { dispatchScroll(it, 1f) }
        awaitReader { it.readerView.curPage.textPage.index == before - 1 }
    }

    @Test
    fun simulationCanCancelReversedSwipesWithoutChangingOtherPageTurns() {
        val key = PreferKey.simulationCancelOnReverse
        assertTrue(preferences.edit().remove(key).remove(PreferKey.pageTouchSlop).commit())
        launchReader(PageAnim.simulationPageAnim)
        scenario!!.onActivity { assertTrue(it.readerView.pageDelegate is SimulationPageDelegate) }
        assertFalse(AppConfig.simulationCancelOnReverse)
        val first = currentPage()
        swipePage(first + 1, PageDirection.NEXT, .8f, .6f, .3f)
        // By default a reversal past the start of the curl switches to the opposite page.
        swipePage(first, PageDirection.PREV, .8f, .6f, .3f, .85f)

        scenario!!.onActivity {
            MoreConfigDialog().showNow(it.supportFragmentManager, "mouse-wheel-settings")
        }
        awaitReader { preferenceFragment(it)?.isResumed == true }
        scenario!!.onActivity {
            val fragment = checkNotNull(preferenceFragment(it))
            fragment.scrollToPreference(key)
        }
        awaitReader { settingRow(it, key)?.isShown == true }
        scenario!!.onActivity {
            assertTrue(checkNotNull(settingRow(it, key)).performClick())
            assertTrue(AppConfig.simulationCancelOnReverse)
        }
        screenshot("simulation-cancel-on-reverse") { settingRow(it, key) }
        scenario!!.onActivity {
            (it.supportFragmentManager.findFragmentByTag("mouse-wheel-settings")
                as MoreConfigDialog).dismissNow()
        }
        awaitReader { it.bottomDialog == 0 && !it.readerView.curPage.textPage.isMsgPage }
        swipePage(first + 1, PageDirection.NEXT, .8f, .6f, .3f, .301f)
        val position = ReadBook.durChapterPos
        // Reverse across the origin, then reverse short of it. Neither may turn a page.
        swipePage(first + 1, PageDirection.NEXT, .8f, .6f, .3f, .85f)
        swipePage(first + 1, PageDirection.PREV, .2f, .4f, .7f, .15f)
        swipePage(first + 1, PageDirection.NEXT, .8f, .6f, .3f, .48f, .48f, .48f)
        swipePage(first + 1, PageDirection.NEXT, .8f, .6f, .3f, finish = MotionEvent.ACTION_CANCEL)
        assertEquals(position, ReadBook.durChapterPos)
        swipePage(first, PageDirection.PREV, .2f, .4f, .7f)
        scenario!!.onActivity {
            checkNotNull(ReadBook.book).setPageAnim(PageAnim.coverPageAnim)
            it.readerView.upPageAnim()
            assertTrue(it.readerView.pageDelegate is CoverPageDelegate)
        }
        swipePage(first + 1, PageDirection.NEXT, .8f, .6f, .3f)
        swipePage(first, PageDirection.PREV, .8f, .6f, .3f, .85f)
    }

    private fun swipePage(
        expectedPage: Int, direction: PageDirection,
        vararg fractions: Float, finish: Int = MotionEvent.ACTION_UP
    ) {
        scenario!!.onActivity { activity ->
            val view = activity.readerView
            val delegate = checkNotNull(view.pageDelegate)
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, fraction: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    view.width * fraction, view.height * .55f, 0)
                try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, fractions.first())
            for (fraction in fractions.drop(1)) send(MotionEvent.ACTION_MOVE, fraction)
            assertTrue(delegate.isMoved)
            assertEquals(direction, delegate.mDirection)
            send(finish, fractions.last())
            assertTrue(delegate.isStarted)
        }
        awaitReader { it.readerView.pageDelegate?.isRunning == false }
        assertEquals(book.bookUrl, ReadBook.book?.bookUrl)
        assertEquals(0, ReadBook.durChapterIndex)
        assertEquals(expectedPage, currentPage())
    }

    @SuppressLint("RestrictedApi")
    @Test
    fun readerSettingsGroupControlsAndKeepDependentValuesWhenDisabled() {
        assertTrue(preferences.edit()
            .putInt(PreferKey.mouseWheelScrollSpeed, 170)
            .putBoolean(PreferKey.volumeKeyPageOnPlay, true)
            .putInt(PreferKey.pullBookmarkDistance, 82)
            .putBoolean(PreferKey.longPressSelectParagraph, true)
            .putBoolean(PreferKey.showReadTitleChapterNameOnly, true)
            .commit())
        val saved = preferences.all
        launchReader(PageAnim.scrollPageAnim)
        scenario!!.onActivity {
            MoreConfigDialog().showNow(it.supportFragmentManager, "mouse-wheel-settings")
        }
        awaitReader { preferenceFragment(it)?.isResumed == true }
        scenario!!.onActivity { activity ->
            val fragment = preferenceFragment(activity)!!
            val screen = fragment.preferenceScreen
            val rows = (0 until screen.preferenceCount).map { screen.getPreference(it) }
            val keys = rows.mapNotNull { it.key }
            assertEquals(if (CanvasRecorderFactory.isSupport) 43 else 42, keys.size)
            assertEquals(keys.distinct(), keys)
            val sections = mapOf(
                PreferKey.screenOrientation to R.string.reader_settings_display,
                PreferKey.doublePageHorizontal to R.string.reader_settings_layout,
                PreferKey.mouseWheelPage to R.string.reader_settings_page_turn,
                PreferKey.pullToToggleBookmark to R.string.reader_settings_gestures,
                PreferKey.simulationCancelOnReverse to R.string.reader_settings_gestures,
                "customReaderMenu" to R.string.reader_settings_menus,
                PreferKey.autoChangeSource to R.string.other
            )
            val headings = rows.filterIsInstance<PreferenceCategory>()
            assertEquals(
                sections.values.distinct().map { activity.getString(it) },
                headings.map { it.title.toString() }
            )
            for ((key, title) in sections) {
                val index = rows.indexOfFirst { it.key == key }
                assertTrue(key, index > 0)
                val heading = rows.take(index).last { it is PreferenceCategory }
                assertEquals(key, activity.getString(title), heading.title.toString())
            }
            for ((key, dependentKey) in dependencies) {
                val parent = screen.findPreference<SwitchPreferenceCompat>(key)!!
                val child = screen.findPreference<Preference>(dependentKey)!!
                assertEquals(dependentKey, key, child.dependency)
                val checked = parent.isChecked
                try {
                    parent.isChecked = true
                    assertTrue(dependentKey, child.isEnabled)
                    parent.isChecked = false
                    assertFalse(dependentKey, child.isEnabled)
                    assertEquals(dependentKey, saved[dependentKey], preferences.all[dependentKey])
                    parent.isChecked = true
                    assertTrue(dependentKey, child.isEnabled)
                    assertEquals(dependentKey, saved[dependentKey], preferences.all[dependentKey])
                } finally {
                    parent.isChecked = checked
                }
            }
            val pageTurn = headings.single {
                it.title.toString() == activity.getString(R.string.reader_settings_page_turn)
            }
            val adapter = fragment.listView.adapter as PreferenceGroupAdapter
            val headingIndex = adapter.getPreferenceAdapterPosition(pageTurn)
            assertTrue(headingIndex >= 0)
            (fragment.listView.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(headingIndex, 0)
        }
        awaitReader { speedSeekBar(it)?.isShown == true }
        screenshot("reader-settings-page-turn")
    }

    @Test
    fun nativeSpeedControlPersistsAcrossRecreationAndFollowsTheWheelSwitch() {
        launchReader(PageAnim.scrollPageAnim)
        scenario!!.onActivity {
            MoreConfigDialog().showNow(it.supportFragmentManager, "mouse-wheel-settings")
        }
        awaitReader { preferenceFragment(it) != null }
        scenario!!.onActivity {
            preferenceFragment(it)!!.scrollToPreference(PreferKey.mouseWheelScrollSpeed)
        }
        awaitReader { speedSeekBar(it)?.isShown == true }
        scenario!!.onActivity { activity ->
            val fragment = preferenceFragment(activity)!!
            val speed = fragment.findPreference<SeekBarPreference>(PreferKey.mouseWheelScrollSpeed)!!
            assertEquals(10, speed.min)
            assertEquals(400, speed.max)
            assertEquals(100, speed.value)
            val seekBar = speedSeekBar(activity)!!
            repeat(10) {
                assertTrue(seekBar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
            }
            assertEquals(200, speed.value)
            assertEquals(200, AppConfig.mouseWheelScrollSpeed)
        }
        screenshot("mouse-wheel-speed-settings")
        scenario!!.recreate()
        awaitReader { preferenceFragment(it) != null }
        scenario!!.onActivity {
            preferenceFragment(it)!!.scrollToPreference(PreferKey.mouseWheelScrollSpeed)
        }
        awaitReader { speedSeekBar(it)?.isShown == true }
        scenario!!.onActivity { activity ->
            val fragment = preferenceFragment(activity)!!
            val speed = fragment.findPreference<SeekBarPreference>(PreferKey.mouseWheelScrollSpeed)!!
            assertEquals(200, speed.value)
            assertEquals(200, AppConfig.mouseWheelScrollSpeed)
            val enabled = fragment.findPreference<SwitchPreferenceCompat>(PreferKey.mouseWheelPage)!!
            enabled.isChecked = false
            assertFalse(speed.isEnabled)
            assertFalse(AppConfig.mouseWheelPage)
            enabled.isChecked = true
            assertTrue(speed.isEnabled)
            (activity.supportFragmentManager.findFragmentByTag("mouse-wheel-settings")
                as MoreConfigDialog).dismissNow()
        }
        awaitReader { it.bottomDialog == 0 && !it.readerView.curPage.textPage.isMsgPage }
        assertScrollDelta(-100) { dispatchScroll(it, -1f) }
    }

    private fun launchReader(pageAnim: Int) {
        book.setPageAnim(pageAnim)
        appDb.bookDao.update(book)
        scenario = ActivityScenario.launch(Intent(context, ReadBookActivity::class.java)
            .putExtra("bookUrl", book.bookUrl))
        scenario!!.onActivity { activity ->
            activity.supportFragmentManager.fragments.filterIsInstance<ClickActionConfigDialog>()
                .forEach { it.view?.findViewById<View>(R.id.iv_close)?.performClick() }
        }
        awaitReader {
            val page = it.readerView.curPage.textPage
            ReadBook.book?.bookUrl == book.bookUrl && ReadBook.curTextChapter?.isCompleted == true &&
                !page.isMsgPage && page.lineSize > 0 && page.height > 400 && it.bottomDialog == 0
        }
        scenario!!.onActivity { assertEquals(pageAnim == PageAnim.scrollPageAnim, it.isScroll) }
    }

    private val ReadBookActivity.readerView: ReadView
        get() = findViewById(R.id.read_view)

    private fun setSpeed(speed: Int) {
        assertTrue(preferences.edit().putInt(PreferKey.mouseWheelScrollSpeed, speed).commit())
    }

    private fun assertScrollDelta(expected: Int, input: (ReadBookActivity) -> Unit) {
        scenario!!.onActivity { activity ->
            val page = activity.readerView.curPage
            val text = page.findViewById<ContentTextView>(R.id.content_text_view)
            val beforeOffset = pageOffset.getInt(text)
            val beforePage = page.textPage.index
            input(activity)
            assertEquals("Rendered content displacement", expected, pageOffset.getInt(text) - beforeOffset)
            assertEquals("Small wheel movements stay within the current page", beforePage, page.textPage.index)
        }
    }

    private fun dispatchScroll(activity: ReadBookActivity, value: Float,
        source: Int = InputDevice.SOURCE_MOUSE, axis: Int = MotionEvent.AXIS_VSCROLL) {
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coordinates = MotionEvent.PointerCoords().apply {
            x = activity.readerView.width / 2f
            y = activity.readerView.height / 2f
            setAxisValue(axis, value)
        }
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1,
            arrayOf(properties), arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0, source, 0)
        try { activity.dispatchGenericMotionEvent(event) }
        finally { event.recycle() }
    }

    private fun currentPage(): Int {
        var index = -1
        scenario!!.onActivity { index = it.readerView.curPage.textPage.index }
        return index
    }

    private fun preferenceFragment(activity: ReadBookActivity): MoreConfigDialog.ReadPreferenceFragment? =
        (activity.supportFragmentManager.findFragmentByTag("mouse-wheel-settings") as? MoreConfigDialog)
            ?.childFragmentManager?.findFragmentByTag("readPreferenceFragment")
            as? MoreConfigDialog.ReadPreferenceFragment

    @SuppressLint("RestrictedApi")
    private fun settingRow(activity: ReadBookActivity, key: String): View? {
        val fragment = preferenceFragment(activity) ?: return null
        val recycler = fragment.listView
        val adapter = recycler.adapter as? PreferenceGroupAdapter ?: return null
        val position = adapter.getPreferenceAdapterPosition(key)
        return recycler.findViewHolderForAdapterPosition(position)?.itemView
    }

    private fun speedSeekBar(activity: ReadBookActivity): SeekBar? =
        settingRow(activity, PreferKey.mouseWheelScrollSpeed)?.findViewById(androidx.preference.R.id.seekbar)

    private fun awaitReader(condition: (ReadBookActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        do {
            var ready = false
            scenario!!.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Reader did not reach the expected wheel test state")
    }

    private fun screenshot(name: String, anchor: (ReadBookActivity) -> View? = ::speedSeekBar) {
        // Changing dependent preferences animates their rows. isShown can be true
        // while RecyclerView is still binding or the new row has zero alpha.
        awaitReader { activity ->
            val list = preferenceFragment(activity)?.listView ?: return@awaitReader false
            val bar = anchor(activity) ?: return@awaitReader false
            val row = list.findContainingItemView(bar) ?: return@awaitReader false
            val visible = Rect()
            list.hasWindowFocus() && !list.isLayoutRequested && !list.hasPendingAdapterUpdates() &&
                !list.isAnimating && row.alpha == 1f && bar.getGlobalVisibleRect(visible) &&
                visible.height() == bar.height
        }
        val rendered = CountDownLatch(1)
        scenario!!.onActivity { activity ->
            val bar = checkNotNull(anchor(activity))
            val root = bar.rootView
            if (Build.VERSION.SDK_INT >= 29 && root.isHardwareAccelerated) {
                root.viewTreeObserver.registerFrameCommitCallback { rendered.countDown() }
                bar.invalidate()
            } else {
                root.postOnAnimation { root.postOnAnimation { rendered.countDown() } }
            }
        }
        assertTrue("Reader settings frame was not drawn", rendered.await(5, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
}
