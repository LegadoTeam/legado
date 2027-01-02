package io.legado.app.ui.rss.article

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.RssArticle
import io.legado.app.data.entities.RssReadRecord
import io.legado.app.data.entities.RssSource
import io.legado.app.ui.rss.read.ReadRssActivity
import io.legado.app.ui.rss.read.ReadRssViewModel
import io.legado.app.ui.widget.TitleBar
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.getCompatColor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RssSearchUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = context.defaultSharedPreferences
    private val settings = listOf(PreferKey.cronet, PreferKey.enableRssReadRecord)
        .associateWith { preferences.all[it] as? Boolean }
    private val requests = CopyOnWriteArrayList<String>()
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val finished = CountDownLatch(1)
    private val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            val key = session.uri.substringAfterLast('/')
            val page = session.parameters["page"]?.firstOrNull() ?: "1"
            requests += "$key/$page"
            if (session.uri.startsWith("/post/")) {
                return newFixedLengthResponse(Response.Status.OK, "text/html", "<article>fresh-$key</article>")
            }
            if (key == "slow" || key == "pending" && page == "2") {
                started.countDown()
                release.await(20, TimeUnit.SECONDS)
                finished.countDown()
            }
            val ids = when {
                key == "empty" -> emptyList()
                key == "short" && page == "1" -> listOf(1)
                key == "short" -> (2..30).toList()
                page == "1" -> (1..30).toList() + 30
                page == "2" -> listOf(1, 31, 30)
                else -> listOf(1, 30)
            }
            val html = ids.joinToString("") { "<a href='/post/$it'>$key-$it</a>" }
            return newFixedLengthResponse(Response.Status.OK, "text/html", "<body>$html</body>")
        }
    }
    private lateinit var source: RssSource
    private lateinit var scenario: ActivityScenario<RssSortActivity>

    private fun launch(nextPage: String? = null, contentRule: String? = null, initialKey: String? = null) {
        preferences.edit().putBoolean(PreferKey.cronet, false)
            .putBoolean(PreferKey.enableRssReadRecord, true).commit()
        server.start()
        val url = "http://127.0.0.1:${server.listeningPort}"
        source = RssSource(
            sourceUrl = url, sourceName = "RSS fixture", sortUrl = "搜索::$url/feed",
            searchUrl = "$url/{{key}}?page={{page}}", ruleNextPage = nextPage,
            ruleArticles = "tag.a", ruleTitle = "text", ruleLink = "href",
            ruleDescription = if (contentRule == null) "text" else null, ruleContent = contentRule,
        )
        appDb.rssSourceDao.insert(source)
        scenario = ActivityScenario.launch(Intent(context, RssSortActivity::class.java).apply {
            putExtra("sourceUrl", url)
            putExtra("key", initialKey)
        })
        awaitPage(initialKey, initialKey ?: "feed", 30)
    }

    @After
    fun tearDown() {
        release.countDown()
        if (::scenario.isInitialized) scenario.close()
        server.stop()
        if (::source.isInitialized) {
            appDb.rssArticleDao.delete(source.sourceUrl)
            appDb.rssReadRecordDao.deleteRecordsByOrigin(source.sourceUrl)
            appDb.rssSourceDao.delete(source)
        }
        preferences.edit().apply {
            settings.forEach { (key, value) ->
                if (value == null) remove(key) else putBoolean(key, value)
            }
        }.commit()
    }

    @Test
    fun coldStartWithKeywordLoadsSearchBeforeTheSameNamedCategory() {
        launch(initialKey = "direct")
        assertEquals(listOf("direct/1"), requests.toList())
        scenario.onActivity {
            assertEquals("direct", it.search.query.toString())
            it.onBackPressedDispatcher.onBackPressed()
        }
        awaitPage(null, "feed", 30)
    }

    @Test
    fun footerLaidOutBeforeResultsDoesNotAnchorTheListAtTheEnd() {
        launch("PAGE", initialKey = "B")
        awaitListLayout()
        scenario.onActivity {
            // 重建时已有搜索结果，已读状态查询返回前，列表里只有加载页脚。
            requireNotNull(it.visiblePage?.articles).setItems(emptyList())
        }
        awaitListLayout(footerOnly = true)
        appDb.rssReadRecordDao.insertRecord(RssReadRecord(record = post(1), origin = source.sourceUrl))
        awaitPage("B", "B", 30, firstRead = true)
        awaitListLayout()
        scenario.onActivity {
            val list = requireNotNull(it.visiblePage).requireView().findViewById<RecyclerView>(R.id.recycler_view)
            assertFalse(list.canScrollVertically(-1))
        }
        assertEquals(listOf("B/1"), requests.toList())
    }

    @Test
    fun emptyViewportDoesNotPageAndReachingBottomLoadsOnce() {
        launch("PAGE", initialKey = "B")
        awaitListLayout()
        var collapsed = false
        scenario.onActivity { activity ->
            val fragment = requireNotNull(activity.visiblePage)
            val model = ViewModelProvider(fragment)[RssArticlesViewModel::class.java]
            val list = fragment.requireView().findViewById<RecyclerView>(R.id.recycler_view)
            val listener = object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy == 0 && recyclerView.height == 0 && !recyclerView.canScrollVertically(1)) {
                        collapsed = true
                    }
                }
            }
            list.addOnScrollListener(listener)
            val bottom = list.bottom
            val paddingBottom = list.paddingBottom
            try {
                list.setPadding(list.paddingLeft, 0, list.paddingRight, 0)
                list.layout(list.left, list.top, list.right, list.top)
            } finally {
                list.setPadding(list.paddingLeft, 0, list.paddingRight, paddingBottom)
                list.layout(list.left, list.top, list.right, bottom)
                list.removeOnScrollListener(listener)
            }
            assertTrue("No empty layout callback", collapsed)
            assertFalse("Unexpected page during layout: $requests", model.isLoading)
        }
        awaitListLayout()
        assertEquals(listOf("B/1"), requests.toList())
        scenario.onActivity {
            val list = requireNotNull(it.visiblePage).requireView().findViewById<RecyclerView>(R.id.recycler_view)
            list.scrollBy(0, list.height * 50)
        }
        awaitPage("B", "B", 31, page = 2)
        assertEquals(listOf("B/1", "B/2"), requests.toList())
    }

    @Test
    fun oneRowPageAutomaticallyFillsViewport() {
        launch("PAGE")
        submit("short")
        awaitPage("short", "short", 30, page = 2)
        assertEquals(listOf("short/1", "short/2"), requests.filter { it.startsWith("short/") })
    }

    private fun awaitListLayout(footerOnly: Boolean = false) {
        val deadline = SystemClock.uptimeMillis() + 15000
        do {
            var ready = false
            scenario.onActivity {
                val list = it.visiblePage?.view?.findViewById<RecyclerView>(R.id.recycler_view)
                if (list == null || list.isLayoutRequested || list.hasPendingAdapterUpdates()) return@onActivity
                ready = if (footerOnly) {
                    list.adapter?.itemCount == 1 && list.layoutManager?.childCount == 1 &&
                        !list.canScrollVertically(1)
                } else {
                    list.canScrollVertically(1)
                }
            }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("List did not settle. footerOnly=$footerOnly requests=$requests")
    }

    @Test
    fun laterQueryAndEmptyResultsIgnoreSlowRequestAndSameNamedCategory() {
        launch("PAGE")
        submit("slow")
        assertTrue(started.await(15, TimeUnit.SECONDS))
        submit("B")
        awaitPage("B", "B", 30)
        release.countDown()
        assertTrue(finished.await(15, TimeUnit.SECONDS))
        scenario.recreate()
        awaitPage("B", "B", 30)
        awaitListLayout()
        assertFalse("Unexpected next page: $requests", requests.contains("B/2"))
        nextPage()
        awaitPage("B", "B", 31, page = 2)
        submit("empty")
        awaitPage("empty", "empty", 0)
        scenario.onActivity { it.search.setQuery("", false) }
        awaitPage(null, "feed", 30)
        scenario.recreate()
        awaitPage(null, "feed", 30)
        assertEquals("feed-1", appDb.rssArticleDao.get(source.sourceUrl, post(1), "搜索")?.title)
    }

    @Test
    fun clearWhileLoadingNextPagePreservesTheOriginalCategory() {
        launch("PAGE")
        submit("pending")
        awaitPage("pending", "pending", 30)
        nextPage()
        assertTrue(started.await(15, TimeUnit.SECONDS))
        scenario.onActivity {
            it.findViewById<TitleBar>(R.id.title_bar).menu.performIdentifierAction(R.id.menu_clear, 0)
        }
        awaitPage(null, "feed", 30)
        release.countDown()
        assertTrue(finished.await(15, TimeUnit.SECONDS))
        scenario.recreate()
        awaitPage(null, "feed", 30)
        assertNull(appDb.rssArticleDao.get(source.sourceUrl, post(31), "搜索"))
    }

    @Test
    fun pageCursorAndDuplicatesAreLimitedToOneQuery() {
        launch("PAGE")
        submit("A")
        awaitPage("A", "A", 30)
        nextPage()
        awaitPage("A", "A", 31, page = 2)
        submit("B")
        awaitPage("B", "B", 30)
        nextPage()
        awaitPage("B", "B", 31, page = 2)
        nextPage()
        awaitPage("B", "B", 31, page = 3)
        nextPage(expectEnd = true)
        submit("empty")
        awaitPage("empty", "empty", 0)
        nextPage(expectEnd = true)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        awaitPage(null, "feed", 30)
        assertEquals(listOf("A/1", "A/2", "B/1", "B/2", "B/3", "empty/1"),
            requests.filterNot { it.startsWith("feed/") })
    }

    @Test
    fun openedArticleKeepsItsOwnHistoryCacheAfterRecreation() {
        launch()
        submit("B")
        awaitPage("B", "B", 30)
        scenario.recreate()
        awaitPage("B", "B", 30)
        val intent = openFirstArticle()
        val record = requireNotNull(appDb.rssReadRecordDao.getRecord(post(1), source.sourceUrl))
        assertFalse(record.sort == "搜索")
        assertEquals(record.sort, intent.getStringExtra("sort"))
        assertEquals("B-1", appDb.rssArticleDao.get(source.sourceUrl, post(1), record.sort)?.description)
        assertNull(appDb.rssArticleDao.get(source.sourceUrl, post(2), record.sort))
        assertEquals("feed-1", appDb.rssArticleDao.get(source.sourceUrl, post(1), "搜索")?.title)
        assertEquals("feed-1", appDb.rssArticleDao.getByLink(source.sourceUrl, post(1))?.title)
    }

    @Test
    fun disablingHistoryHidesReadStateInCategoryAndSearchWithoutErasingIt() {
        launch()
        val records = appDb.rssReadRecordDao
        records.insertRecord(RssReadRecord(record = post(1), origin = source.sourceUrl))
        awaitPage(null, "feed", 30, firstRead = true)

        preferences.edit().putBoolean(PreferKey.enableRssReadRecord, false).commit()
        scenario.recreate()
        awaitPage(null, "feed", 30, firstRead = false)
        submit("B")
        awaitPage("B", "B", 30, firstRead = false)
        assertTrue(records.getRecord(post(1), source.sourceUrl) != null)

        preferences.edit().putBoolean(PreferKey.enableRssReadRecord, true).commit()
        scenario.recreate()
        awaitPage("B", "B", 30, firstRead = true)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        awaitPage(null, "feed", 30, firstRead = true)
    }

    @Test
    fun returningDuringPendingReadDiffRestoresHistoryWithoutAnotherSearch() {
        launch(initialKey = "B")
        appDb.rssReadRecordDao.insertRecord(RssReadRecord(record = post(1), origin = source.sourceUrl))
        awaitPage("B", "B", 30, firstRead = true)
        scenario.onActivity { activity ->
            val page = requireNotNull(activity.visiblePage)
            val adapter = requireNotNull(page.articles)
            val current = adapter.getItems()
            // 重建已读记录已写入、列表还没提交差异的瞬间。同一主线程回调内暂停，
            // 保证差异不能抢先提交，不依赖机器速度或休眠时长。
            adapter.setItems(current.map { it.copy(read = false) })
            adapter.setItems(current, object : DiffUtil.ItemCallback<RssArticle>() {
                override fun areItemsTheSame(oldItem: RssArticle, newItem: RssArticle) =
                    oldItem.link == newItem.link

                override fun areContentsTheSame(oldItem: RssArticle, newItem: RssArticle) =
                    oldItem.read == newItem.read
            }, true)
            assertTrue(adapter.hasPendingDiff)
            val manager = page.parentFragmentManager
            manager.beginTransaction().setMaxLifecycle(page, Lifecycle.State.STARTED).commitNow()
            assertFalse(requireNotNull(adapter.getItem(0)).read)
            manager.beginTransaction().setMaxLifecycle(page, Lifecycle.State.RESUMED).commitNow()
        }
        awaitPage("B", "B", 30, firstRead = true)
        awaitListLayout()
        scenario.onActivity { activity ->
            val list = requireNotNull(activity.visiblePage).requireView()
                .findViewById<RecyclerView>(R.id.recycler_view)
            val row = requireNotNull(list.findViewHolderForAdapterPosition(0)).itemView
            val title = row.findViewById<TextView>(R.id.tv_title)
            assertEquals("B-1", title.text.toString())
            assertEquals(activity.getCompatColor(R.color.tv_text_summary), title.currentTextColor)
        }
        assertEquals(listOf("B/1"), requests.toList())
    }

    @Test
    fun searchAndCategoryShareReadStateForTheSameLinkAcrossSources() {
        launch()
        val otherOrigin = "${source.sourceUrl}/other"
        val records = appDb.rssReadRecordDao
        try {
            records.insertRecord(RssReadRecord(record = post(1), origin = otherOrigin))
            awaitPage(null, "feed", 30, firstRead = true)
            submit("B")
            awaitPage("B", "B", 30, firstRead = true)
            records.deleteRecordsByOrigin(otherOrigin)
            awaitPage("B", "B", 30, firstRead = false)
            openFirstArticle()
            awaitPage("B", "B", 30, firstRead = true)
        } finally {
            records.deleteRecordsByOrigin(otherOrigin)
        }
    }

    @Test
    fun reopeningKeepsRuleContentAndRefreshingWritesOnlyToTheOpenedSort() {
        launch(contentRule = "article@text")
        submit("B")
        awaitPage("B", "B", 30)
        val dao = appDb.rssArticleDao
        val sort = requireNotNull(openFirstArticle().getStringExtra("sort"))
        val initial = requireNotNull(dao.get(source.sourceUrl, post(1), sort))
        assertNull(initial.description)
        // 模拟首次读取的正文规则回写正文和新变量，内存列表中仍只有原始条目。
        val variable = """{"fromBody":"search"}"""
        dao.insert(initial.copy(description = "cached", variable = variable))
        val intent = openFirstArticle()
        val cached = requireNotNull(dao.get(source.sourceUrl, post(1), sort))
        assertEquals("cached", cached.description)
        assertEquals(variable, cached.variable)
        ActivityScenario.launch<ReadRssActivity>(intent).use { reader ->
            awaitContent(reader, "cached")
            reader.onActivity {
                it.findViewById<TitleBar>(R.id.title_bar).menu.performIdentifierAction(R.id.menu_rss_refresh, 0)
            }
            awaitContent(reader, "fresh-1")
            val refreshed = requireNotNull(dao.get(source.sourceUrl, post(1), sort))
            assertEquals("fresh-1", refreshed.description)
            assertEquals(variable, refreshed.variable)
            assertNull(requireNotNull(dao.get(source.sourceUrl, post(1), "搜索")).description)
        }
    }

    private fun awaitContent(reader: ActivityScenario<ReadRssActivity>, expected: String) {
        val deadline = SystemClock.uptimeMillis() + 15000
        var actual: String? = null
        var menuReady = false
        do {
            reader.onActivity {
                actual = ViewModelProvider(it)[ReadRssViewModel::class.java].contentLiveData.value
                menuReady = it.findViewById<TitleBar>(R.id.title_bar).menu.findItem(R.id.menu_rss_refresh) != null
            }
            if (actual == expected && menuReady) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Expected $expected, got $actual. requests=$requests")
    }

    private fun openFirstArticle(): Intent {
        val opened = ArrayBlockingQueue<Intent>(1)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className != ReadRssActivity::class.java.name) return null
                opened.offer(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            scenario.onActivity {
                val fragment = requireNotNull(it.visiblePage)
                fragment.readRss(requireNotNull(fragment.articles?.getItem(0)))
            }
            return requireNotNull(opened.poll(15, TimeUnit.SECONDS))
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun post(id: Int) = "${source.sourceUrl}/post/$id"

    private val RssSortActivity.search
        get() = findViewById<TitleBar>(R.id.title_bar).menu.findItem(R.id.menu_search).actionView as SearchView

    private val RssSortActivity.visiblePage
        get() = supportFragmentManager.fragments.filterIsInstance<RssArticlesFragment>()
            .singleOrNull { it.lifecycle.currentState == Lifecycle.State.RESUMED }

    private val RssArticlesFragment.articles
        get() = view?.findViewById<RecyclerView>(R.id.recycler_view)?.adapter as? BaseRssArticlesAdapter<*>

    private fun submit(key: String) {
        scenario.onActivity {
            it.search.isIconified = false
            it.search.setQuery(key, true)
        }
    }

    private fun nextPage(expectEnd: Boolean = false) {
        scenario.onActivity {
            val model = ViewModelProvider(requireNotNull(it.visiblePage))[RssArticlesViewModel::class.java]
            assertTrue(model.loadMore(source))
            if (expectEnd) assertFalse(model.isLoading)
        }
    }

    private fun awaitPage(key: String?, prefix: String, size: Int, page: Int = 1, firstRead: Boolean? = null) {
        val expected = (1..size).map { "$prefix-$it" }
        val deadline = SystemClock.uptimeMillis() + 15000
        var state = ""
        do {
            var matched = false
            scenario.onActivity {
                val fragment = it.visiblePage ?: return@onActivity
                val model = ViewModelProvider(fragment)[RssArticlesViewModel::class.java]
                val items = fragment.articles?.getItems()
                val titles = items?.map { item -> item.title }
                val read = items?.firstOrNull()?.read
                val result = model.loadResultLiveData.value
                state = "query=${model.searchKey} page=${model.page} read=$read titles=$titles result=$result"
                matched = model.searchKey == key && model.page == page && !model.isLoading &&
                    result is RssArticlesLoadResult.Success && model.isLatestResult(result) &&
                    (firstRead == null || read == firstRead) &&
                    titles == expected && it.findViewById<TitleBar>(R.id.title_bar)
                        .menu.findItem(R.id.menu_search)?.isVisible == true
            }
            if (matched) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Waiting for $key page $page. $state requests=$requests")
    }
}
