package io.legado.app.ui.book.source

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.widget.Spinner
import androidx.core.net.toUri
import androidx.appcompat.widget.SearchView
import androidx.test.core.app.ActivityScenario
import androidx.recyclerview.widget.RecyclerView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.openActionBarOverflowOrOptionsMenu
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.databinding.ItemBookSourceBinding
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.AppConfig
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.BackupConfig
import io.legado.app.help.storage.Restore
import io.legado.app.model.CheckSource
import io.legado.app.model.Debug
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.book.source.manage.BookSourceAdapter
import io.legado.app.ui.widget.recycler.scroller.FastScrollRecyclerView
import io.legado.app.ui.widget.TitleBar
import io.legado.app.utils.defaultSharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class BookSourceCheckUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val id = UUID.randomUUID().toString()
    private val group = "Check UI $id"
    private val sources = (0..2).map { BookSource(
        bookSourceUrl = "https://check.invalid/$id/$it", bookSourceName = "Check fixture $it",
        bookSourceGroup = if (it < 2) group else "Other $id", bookSourceComment = "Original comment",
    ) }
    private val savedHelp = LocalConfig.all["bookSourceHelpVersion"]
    private val preferences = context.defaultSharedPreferences
    private val savedShowStatus = preferences.all[PreferKey.showSourceCheckStatus] as? Boolean
    private val savedShowBookshelfCount = preferences.all[PreferKey.showSourceBookshelfCount] as? Boolean
    private val savedBlockNavigation = preferences.all[PreferKey.blockSourceNavigation] as? Boolean
    private val savedIgnore = HashMap(BackupConfig.ignoreConfig)
    private val savedLastBackup = LocalConfig.lastBackup
    private var archive: File? = null
    private var scenario: ActivityScenario<BookSourceActivity>? = null
    private val savedFlags = listOf(CheckSource.checkDomain, CheckSource.checkSearch,
        CheckSource.checkDiscovery, CheckSource.checkInfo, CheckSource.checkCategory, CheckSource.checkContent)

    @Before fun setup() {
        preferences.edit().remove(PreferKey.showSourceCheckStatus).commit()
        preferences.edit().remove(PreferKey.showSourceBookshelfCount).commit()
        preferences.edit().remove(PreferKey.blockSourceNavigation).commit()
        LocalConfig.edit().putInt("bookSourceHelpVersion", 1).commit()
        appDb.bookSourceDao.insert(*sources.toTypedArray())
        scenario = ActivityScenario.launch(BookSourceActivity::class.java)
    }

    @After fun cleanup() {
        Debug.currentCheckSession()?.let { CheckSource.stop(context, it) }
        waitUntil { !Debug.isChecking }
        scenario?.close()
        archive?.parentFile?.deleteRecursively()
        appDb.bookSourceDao.delete(*sources.toTypedArray())
        LocalConfig.edit().apply {
            if (savedHelp is Int) putInt("bookSourceHelpVersion", savedHelp) else remove("bookSourceHelpVersion")
        }.commit()
        preferences.edit().apply {
            if (savedShowStatus == null) remove(PreferKey.showSourceCheckStatus)
            else putBoolean(PreferKey.showSourceCheckStatus, savedShowStatus)
            if (savedShowBookshelfCount == null) remove(PreferKey.showSourceBookshelfCount)
            else putBoolean(PreferKey.showSourceBookshelfCount, savedShowBookshelfCount)
            if (savedBlockNavigation == null) remove(PreferKey.blockSourceNavigation)
            else putBoolean(PreferKey.blockSourceNavigation, savedBlockNavigation)
        }.commit()
        BackupConfig.ignoreConfig.clear()
        BackupConfig.ignoreConfig.putAll(savedIgnore)
        LocalConfig.lastBackup = savedLastBackup
        CheckSource.checkDomain = savedFlags[0]
        CheckSource.checkSearch = savedFlags[1]
        CheckSource.checkDiscovery = savedFlags[2]
        CheckSource.checkInfo = savedFlags[3]
        CheckSource.checkCategory = savedFlags[4]
        CheckSource.checkContent = savedFlags[5]
    }

    @Test fun bookshelfCountsTrackCurrentSourcesAndShelfChangesWithoutLosingSelection() {
        val books = (0..4).map { index -> Book(
            bookUrl = "https://count.invalid/$id/$index", name = "Count $id $index",
            origin = sources[if (index == 2) 1 else 0].bookSourceUrl,
            type = BookType.text or when (index) {
                3 -> BookType.notShelf
                4 -> BookType.local
                else -> 0
            }
        ) }
        try {
            scenario!!.onActivity { it.findViewById<SearchView>(R.id.search_view).setQuery("group:$group", false) }
            awaitItems(sources.take(2).map { it.bookSourceUrl })
            scenario!!.onActivity {
                it.findViewById<TitleBar>(R.id.title_bar).menu
                    .performIdentifierAction(R.id.menu_show_source_bookshelf_count, 0)
            }
            instrumentation.waitForIdleSync()
            awaitBookshelfCounts(0, 0)
            scenario!!.onActivity {
                val list = it.findViewById<RecyclerView>(R.id.recycler_view)
                ItemBookSourceBinding.bind(list.findViewHolderForAdapterPosition(0)!!.itemView).cbBookSource.performClick()
            }
            appDb.bookDao.insert(*books.toTypedArray())
            awaitBookshelfCounts(2, 1)
            screenshot("source-bookshelf-two-and-one")
            books[0].origin = sources[1].bookSourceUrl
            appDb.bookDao.update(books[0])
            awaitBookshelfCounts(1, 2)
            appDb.bookDao.delete(books[1])
            awaitBookshelfCounts(0, 2)
            scenario!!.onActivity {
                val adapter = it.findViewById<RecyclerView>(R.id.recycler_view).adapter as BookSourceAdapter
                assertEquals(listOf(sources[0].bookSourceUrl), adapter.selection.map { source -> source.bookSourceUrl })
                assertEquals(sources.take(2).map { source -> source.bookSourceUrl }, adapter.getItems().map { source -> source.bookSourceUrl })
            }
            books[3].type = BookType.text
            appDb.bookDao.update(books[3])
            awaitBookshelfCounts(1, 2)
            books[2].type = BookType.text or BookType.notShelf
            appDb.bookDao.update(books[2])
            awaitBookshelfCounts(1, 1)
            scenario!!.onActivity { it.findViewById<SearchView>(R.id.search_view).setQuery(sources[0].bookSourceUrl, false) }
            awaitItems(listOf(sources[0].bookSourceUrl))
            scenario!!.recreate()
            awaitItems(listOf(sources[0].bookSourceUrl))
            awaitBookshelfCounts(1)
            appDb.bookDao.delete(books[3])
            awaitBookshelfCounts(0)
            screenshot("source-bookshelf-zero-filtered-recreated")
        } finally {
            appDb.bookDao.delete(*books.toTypedArray())
        }
    }

    private fun awaitBookshelfCounts(vararg expected: Int) = waitUntil {
        var matches = false
        scenario!!.onActivity { activity ->
            val list = activity.findViewById<RecyclerView>(R.id.recycler_view)
            matches = expected.indices.all { index ->
                val row = list.findViewHolderForAdapterPosition(index)?.itemView
                row != null && ItemBookSourceBinding.bind(row).tvBookshelfCount.text.toString() ==
                    context.getString(R.string.source_bookshelf_count, expected[index])
            } && !list.hasPendingAdapterUpdates() && !list.isComputingLayout
        }
        matches
    }

    @Test fun statusFilterIntersectsGroupAndSurvivesRecreation() {
        val dao = appDb.bookSourceDao
        val queued = dao.beginCheck(sources.map { dao.getBookSourcePart(it.bookSourceUrl)!! })
        dao.completeCheck(queued[0], true, "", 1)
        dao.completeCheck(queued[2], true, "", 1)
        toggleStatus()
        scenario!!.onActivity {
            it.findViewById<SearchView>(R.id.search_view).setQuery("group:$group", false)
            it.findViewById<Spinner>(R.id.check_status_filter).setSelection(2)
        }
        awaitItems(listOf(sources[0].bookSourceUrl))
        screenshot("source-check-filter")
        scenario!!.recreate()
        awaitItems(listOf(sources[0].bookSourceUrl))
        scenario!!.onActivity { it.findViewById<Spinner>(R.id.check_status_filter).setSelection(1) }
        awaitItems(listOf(sources[1].bookSourceUrl))
        screenshot("source-check-filter-needed")
        toggleStatus()
        awaitItems(sources.take(2).map { it.bookSourceUrl })
        assertStatusVisibility(false)
        screenshot("source-check-hidden")
        scenario!!.recreate()
        awaitItems(sources.take(2).map { it.bookSourceUrl })
        assertStatusVisibility(false)
    }

    @Test fun defaultOffStatusAndNavigationTogglesAreIncludedInRealSettingsBackup(): Unit = runBlocking {
        scenario!!.onActivity {
            it.findViewById<SearchView>(R.id.search_view).setQuery("group:$group", false)
        }
        awaitItems(sources.take(2).map { it.bookSourceUrl })
        assertFalse(AppConfig.showSourceCheckStatus)
        assertFalse(AppConfig.showSourceBookshelfCount)
        assertFalse(AppConfig.blockSourceNavigation)
        scenario!!.onActivity {
            val menu = it.findViewById<TitleBar>(R.id.title_bar).menu
            val ids = (0 until menu.size()).map { index -> menu.getItem(index).itemId }
            val importQr = ids.indexOf(R.id.menu_import_qr)
            assertEquals(importQr + 1, ids.indexOf(R.id.menu_similarity_filter))
            assertEquals(importQr + 2, ids.indexOf(R.id.menu_book_source_blacklist))
            assertEquals(importQr + 3, ids.indexOf(R.id.menu_group_sources_by_domain))
            val navigation = ids.indexOf(R.id.menu_block_source_navigation)
            assertEquals(ids.indexOf(R.id.menu_show_source_check_status) + 2, navigation)
            assertEquals(navigation + 1, ids.indexOf(R.id.menu_help))
            assertNotNull(menu.findItem(R.id.menu_block_source_navigation).icon)
        }
        openActionBarOverflowOrOptionsMenu(context)
        onView(withId(R.id.recycler_view)).inRoot(isPlatformPopup()).perform(object : ViewAction {
            override fun getConstraints() = isAssignableFrom(RecyclerView::class.java)
            override fun getDescription() = "Scroll the overflow menu to its final settings"
            override fun perform(uiController: UiController, view: View) {
                val recycler = view as RecyclerView
                recycler.scrollToPosition(checkNotNull(recycler.adapter).itemCount - 1)
                uiController.loopMainThreadUntilIdle()
            }
        })
        val navigationItem = onView(withText(R.string.block_source_navigation)).inRoot(isPlatformPopup())
        navigationItem.check(matches(isDisplayed()))
        checkNotNull(instrumentation.uiAutomation.takeScreenshot()).useBitmap { bitmap ->
            val directory = File(context.getExternalFilesDir(null), "ui-regression").apply { mkdirs() }
            File(directory, "source-navigation-menu.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        navigationItem.perform(click())
        scenario!!.onActivity {
            assertTrue(it.findViewById<TitleBar>(R.id.title_bar).menu
                .findItem(R.id.menu_block_source_navigation).isChecked)
        }
        assertTrue(AppConfig.blockSourceNavigation)
        assertStatusVisibility(false)
        screenshot("source-check-default-hidden")
        toggleStatus()
        assertTrue(AppConfig.showSourceCheckStatus)
        waitUntil {
            var visible = false
            scenario!!.onActivity {
                val recycler = it.findViewById<FastScrollRecyclerView>(R.id.recycler_view)
                visible = recycler.childCount == 2 && (0 until recycler.childCount).all { index ->
                    ItemBookSourceBinding.bind(recycler.getChildAt(index)).ivDebugText.visibility == View.VISIBLE
                }
            }
            visible
        }
        assertStatusVisibility(true)
        screenshot("source-check-shown")
        scenario!!.close()
        scenario = null
        BackupConfig.contentKeys.forEach {
            BackupConfig.ignoreConfig[it] = it != BackupConfig.settingContentKey
        }
        val backup = Backup.backupForLanTransferLocked(context).also { archive = it }
        ZipFile(backup).use { zip ->
            val entry = checkNotNull(zip.getEntry("config.xml"))
            val xml = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            assertTrue(xml.contains("name=\"showSourceCheckStatus\" value=\"true\""))
            assertTrue(xml.contains("name=\"blockSourceNavigation\" value=\"true\""))
        }
        AppConfig.showSourceCheckStatus = false
        AppConfig.blockSourceNavigation = false
        Restore.restoreOrThrow(context, backup.toUri(), lanTransfer = true)
        assertTrue(AppConfig.showSourceCheckStatus)
        assertTrue(AppConfig.blockSourceNavigation)
        scenario = ActivityScenario.launch(BookSourceActivity::class.java)
        scenario!!.onActivity {
            assertEquals(View.VISIBLE, it.findViewById<Spinner>(R.id.check_status_filter).visibility)
            assertTrue(it.findViewById<TitleBar>(R.id.title_bar).menu
                .findItem(R.id.menu_block_source_navigation).isChecked)
        }
    }

    private fun toggleStatus() {
        scenario!!.onActivity {
            it.findViewById<TitleBar>(R.id.title_bar).menu
                .performIdentifierAction(R.id.menu_show_source_check_status, 0)
        }
        instrumentation.waitForIdleSync()
    }

    private fun assertStatusVisibility(shown: Boolean) {
        instrumentation.waitForIdleSync()
        scenario!!.onActivity {
            val visibility = if (shown) View.VISIBLE else View.GONE
            assertEquals(visibility, it.findViewById<Spinner>(R.id.check_status_filter).visibility)
            val recycler = it.findViewById<FastScrollRecyclerView>(R.id.recycler_view)
            for (index in 0 until recycler.childCount) {
                assertEquals(visibility, ItemBookSourceBinding.bind(recycler.getChildAt(index)).ivDebugText.visibility)
            }
            assertEquals(shown, it.findViewById<TitleBar>(R.id.title_bar).menu
                .findItem(R.id.menu_show_source_check_status).isChecked)
        }
    }

    @Test fun realServicePersistsFailureAndSuccessWithoutChangingGroups() = runBlocking {
        CheckSource.checkDomain = false
        CheckSource.checkDiscovery = false
        CheckSource.checkInfo = false
        CheckSource.checkCategory = false
        CheckSource.checkContent = false
        CheckSource.checkSearch = true // Missing search rule fails without a network request.
        val dao = appDb.bookSourceDao
        val url = sources[0].bookSourceUrl
        var session = Debug.tryStartCheckSession()!!
        CheckSource.start(context, listOf(dao.getBookSourcePart(url)!!), session)
        waitUntil { !Debug.isChecking(session) }
        assertEquals("FAILED", dao.getCheckState(url)!!.status)
        assertEquals(group, dao.getBookSource(url)!!.bookSourceGroup)
        assertEquals("Original comment", dao.getBookSource(url)!!.bookSourceComment)
        CheckSource.checkSearch = false
        session = Debug.tryStartCheckSession()!!
        CheckSource.start(context, listOf(dao.getBookSourcePart(url)!!), session)
        waitUntil { !Debug.isChecking(session) }
        assertEquals("PASSED", dao.getCheckState(url)!!.status)
    }

    @Test fun nonHttpDomainIsUncheckableAfterOtherChecksPass() = runBlocking {
        val source = BookSource(
            bookSourceUrl = "local://check-$id",
            bookSourceName = "Local check fixture",
            bookSourceGroup = group,
            bookSourceComment = "Original comment",
            mainJs = "function search(key, page) { return [{ name: 'fixture', bookUrl: 'fixture' }]; }",
        )
        val dao = appDb.bookSourceDao
        dao.insert(source)
        try {
            CheckSource.checkDomain = true
            CheckSource.checkSearch = true
            CheckSource.checkDiscovery = false
            CheckSource.checkInfo = false
            CheckSource.checkCategory = false
            CheckSource.checkContent = false
            val session = Debug.tryStartCheckSession()!!
            CheckSource.start(context, listOf(dao.getBookSourcePart(source.bookSourceUrl)!!), session)
            waitUntil { !Debug.isChecking(session) }
            assertEquals("UNCHECKABLE", dao.getCheckState(source.bookSourceUrl)!!.status)
            assertEquals(source.bookSourceGroup, dao.getBookSource(source.bookSourceUrl)!!.bookSourceGroup)
            assertEquals(source.bookSourceComment, dao.getBookSource(source.bookSourceUrl)!!.bookSourceComment)
            source.mainJs = "function search(key, page) { return []; }"
            dao.update(source)
            val failedSession = Debug.tryStartCheckSession()!!
            CheckSource.start(context, listOf(dao.getBookSourcePart(source.bookSourceUrl)!!), failedSession)
            waitUntil { !Debug.isChecking(failedSession) }
            assertEquals("FAILED", dao.getCheckState(source.bookSourceUrl)!!.status)
        } finally {
            dao.delete(source)
        }
    }

    private fun awaitItems(expected: List<String>) = waitUntil {
        var actual = emptyList<String>()
        var rendered = false
        scenario!!.onActivity {
            val recycler = it.findViewById<FastScrollRecyclerView>(R.id.recycler_view)
            val adapter = recycler.adapter as BookSourceAdapter
            actual = adapter.getItems().map { source -> source.bookSourceUrl }
            rendered = !recycler.isComputingLayout && !recycler.hasPendingAdapterUpdates() &&
                !recycler.isLayoutRequested && recycler.itemAnimator?.isRunning != true &&
                recycler.childCount == expected.size && (0 until recycler.childCount).all { index ->
                    val child = recycler.getChildAt(index)
                    val position = recycler.getChildAdapterPosition(child)
                    val source = adapter.getItem(position)
                    source?.bookSourceUrl == expected.getOrNull(index) &&
                        ItemBookSourceBinding.bind(child).cbBookSource.text.toString() ==
                        source?.getDisPlayNameGroup()
                }
        }
        actual == expected && rendered
    }

    private fun waitUntil(predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(50)
        }
        assertTrue("Condition did not become true", predicate())
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val frameCommitted = CountDownLatch(1)
        lateinit var bitmap: Bitmap
        scenario!!.onActivity { activity ->
            val decor = activity.window.decorView
            assertTrue("Screenshot requires the hardware-rendered window", decor.isHardwareAccelerated)
            bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            // A settled View hierarchy does not mean RenderThread has submitted its new frame.
            decor.viewTreeObserver.registerFrameCommitCallback { frameCommitted.countDown() }
            decor.postInvalidateOnAnimation()
        }
        assertTrue("Filtered frame was not committed", frameCommitted.await(5, TimeUnit.SECONDS))
        val copied = CountDownLatch(1)
        var copyResult = PixelCopy.ERROR_UNKNOWN
        scenario!!.onActivity { activity ->
            // Read the submitted window buffer, not a possibly older compositor screenshot.
            PixelCopy.request(activity.window, bitmap, { result ->
                copyResult = result
                copied.countDown()
            }, Handler(Looper.getMainLooper()))
        }
        val directory = File(context.getExternalFilesDir(null), "ui-regression").apply { mkdirs() }
        bitmap.useBitmap {
            assertTrue("Filtered frame was not copied", copied.await(5, TimeUnit.SECONDS))
            assertEquals("Unable to capture the rendered window", PixelCopy.SUCCESS, copyResult)
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private inline fun Bitmap.useBitmap(block: (Bitmap) -> Unit) {
        try { block(this) } finally { recycle() }
    }
}
