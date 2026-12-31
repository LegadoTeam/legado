package io.legado.app.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceCheckState
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.config.SourceConfig
import io.legado.app.model.jsSource.JsSourceUpsert
import io.legado.app.ui.book.source.edit.clearMovedBookSourceState
import io.legado.app.ui.book.source.edit.saveEditedBookSource
import io.legado.app.utils.GSON
import io.legado.app.web.mcp.McpSourceStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BookSourceCheckStateTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "source-check-${UUID.randomUUID()}"
    private var database: AppDatabase? = null
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory(),
    )

    private fun open(): AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, name)
        .addMigrations(*DatabaseMigrations.migrations).allowMainThreadQueries().build()
        .also { database = it }

    @After fun cleanUp() {
        database?.close()
        context.deleteDatabase(name)
    }

    @Test fun largeScriptsSurviveReplacementSelectionAndOrderedBackupReads() {
        val dao = open().bookSourceDao
        val key = "https://large.invalid"
        // Exactly 3 MiB in UTF-8, with both Chinese and emoji split across 512 KiB boundaries.
        val script = "/*" + "中📖".repeat((3 * 1024 * 1024 - 5) / 7) + "*/\n"
        assertEquals(3 * 1024 * 1024, script.toByteArray().size)
        val large = BookSource(bookSourceUrl = key, bookSourceName = "脚本", customOrder = 2, mainJs = script)
        val first = BookSource(bookSourceUrl = "https://first.invalid", bookSourceName = "First", customOrder = 1)
        val last = BookSource(bookSourceUrl = "https://last.invalid", bookSourceName = "Last", customOrder = 3)
        dao.insert(last, large, first)
        assertTrue(dao.getBookSourcePart(key)!!.hasJs)
        assertTrue(dao.hasJsSource(key))
        assertTrue(dao.getMainJs(key) == script)
        assertTrue(dao.getBookSource(key)?.mainJs == script)
        assertTrue(dao.getBookSourceAddBook(key)?.mainJs == script)

        val library = script + "var answer = 42;"
        val rule = ContentRule(content = "正文📖", nextContentUrl = "a.next@href")
        dao.insert(large.copy(
            bookSourceName = "规则", enabled = false, mainJs = null, jsLib = library,
            header = "", loginUrl = null, ruleContent = rule
        ))
        assertFalse(dao.hasJsSource(key))
        assertTrue(dao.getBookSourceAddBook(key) == null)
        val saved = checkNotNull(dao.getBookSource(key))
        assertFalse(dao.getBookSourcePart(key)!!.hasJs)
        assertEquals("规则", saved.bookSourceName)
        assertTrue(saved.mainJs == null)
        assertTrue(saved.jsLib == library)
        assertEquals("", saved.header)
        assertNull(saved.loginUrl)
        assertEquals(rule, saved.ruleContent)

        val selected = dao.getBookSources(listOf(key, first.bookSourceUrl)).associateBy { it.bookSourceUrl }
        assertEquals(setOf(key, first.bookSourceUrl), selected.keys)
        assertTrue(selected[key]?.jsLib == library)
        val all = dao.all
        assertEquals(listOf(first.bookSourceUrl, key, last.bookSourceUrl), all.map { it.bookSourceUrl })
        assertTrue(all[1].jsLib == library)
        assertTrue(dao.search("规则").single().jsLib == library)
        dao.enable(key, false)
        assertNull(dao.getBookSourceAddBook(key))
        assertTrue(dao.allDisabled.single().jsLib == library)
    }

    @Test fun mcpReplacementOfAnOversizedSourcePreservesItsUserSettings() = runBlocking {
        val url = "https://$name.invalid"
        val dao = appDb.bookSourceDao
        val original = BookSource(
            bookSourceUrl = url, bookSourceName = "Original", bookSourceGroup = "收藏",
            enabled = false, enabledExplore = false, customOrder = 37, weight = 12, respondTime = 96,
            jsLib = "/*" + "中".repeat(800_000) + "*/",
        )
        try {
            dao.insert(original)
            val replacement = """{"bookSourceUrl":"$url","bookSourceName":"Updated","searchUrl":"/search"}"""
            val saved = McpSourceStore.saveDeclarative(replacement)
            val read = checkNotNull(dao.getBookSource(url))
            assertEquals("Updated", read.bookSourceName)
            assertEquals("/search", read.searchUrl)
            assertNull(read.jsLib)
            assertFalse(read.enabled)
            assertFalse(read.enabledExplore)
            assertEquals("收藏", read.bookSourceGroup)
            assertEquals(37, read.customOrder)
            assertEquals(12, read.weight)
            assertEquals(96L, read.respondTime)
            assertEquals(saved.lastUpdateTime, McpSourceStore.saveDeclarative(replacement).lastUpdateTime)
        } finally {
            dao.delete(url)
        }
    }

    @Test fun sourceReplacementAtEitherAddressInvalidatesOnlyTheStaleEdit() {
        val db = open()
        val a = BookSource(bookSourceUrl = "https://old.invalid", bookSourceName = "Original")
        val b = BookSource(bookSourceUrl = "https://other.invalid", bookSourceName = "Other")
        val old = db.saveEditedBookSource(null, a, null)
        val target = db.saveEditedBookSource(null, b, null)
        val moved = a.copy(bookSourceUrl = b.bookSourceUrl)
        // A previously vacant destination has been occupied since the initial lookup.
        assertThrows(NoStackTraceException::class.java) { db.saveEditedBookSource(old, moved, null) }
        val replaced = db.saveEditedBookSource(target, b.copy(searchUrl = "/replacement"), null)
        assertThrows(NoStackTraceException::class.java) { db.saveEditedBookSource(old, moved, target) }

        db.bookSourceDao.insert(a.copy(searchUrl = "/reimport"))
        assertThrows(NoStackTraceException::class.java) { db.saveEditedBookSource(old, moved, replaced) }
        assertThrows(NoStackTraceException::class.java) { db.saveEditedBookSource(old, a, null) }
        assertEquals("/reimport", db.bookSourceDao.getBookSource(a.bookSourceUrl)?.searchUrl)
        assertEquals("/replacement", db.bookSourceDao.getBookSource(b.bookSourceUrl)?.searchUrl)
    }

    @Test fun checkingASourceDoesNotBlockEditingOrLoseTheNewResponseTime() {
        val db = open()
        val a = BookSource(bookSourceUrl = "https://check.invalid", bookSourceName = "Original")
        val opened = db.saveEditedBookSource(null, a, null)
        val checked = db.bookSourceDao.beginCheck(listOf(opened)).single()
        assertTrue(db.bookSourceDao.completeCheck(checked, true, "ok", 12L))
        val running = db.bookSourceDao.beginCheck(listOf(checked)).single()
        assertNotEquals(checked.checkRevision, running.checkRevision)
        val saved = db.saveEditedBookSource(opened, a.copy(bookSourceName = "Renamed"), null)
        assertEquals(12L, saved.respondTime)
        assertEquals("Renamed", saved.bookSourceName)
        assertFalse(db.bookSourceDao.completeCheck(running, false, "late", 33L))
    }

    @Test fun confirmedMoveRequiresUnchangedSettingsEvenWithoutRevisionChange() {
        val db = open()
        val a = BookSource(bookSourceUrl = "https://old.invalid", bookSourceName = "Original")
        val b = BookSource(bookSourceUrl = "https://other.invalid", bookSourceName = "Other")
        val old = db.saveEditedBookSource(null, a, null)
        val target = db.saveEditedBookSource(null, b, null)
        val moved = a.copy(bookSourceUrl = b.bookSourceUrl)
        db.bookSourceDao.enableExplore(b.bookSourceUrl, !target.enabledExplore)
        val updated = checkNotNull(db.bookSourceDao.getBookSourcePart(b.bookSourceUrl))
        assertEquals(target.sourceRevision, updated.sourceRevision)
        assertThrows(NoStackTraceException::class.java) { db.saveEditedBookSource(old, moved, target) }
        val saved = db.saveEditedBookSource(old, moved, updated)
        assertNull(db.bookSourceDao.getBookSource(a.bookSourceUrl))
        assertEquals(a.bookSourceName, saved.bookSourceName)
    }

    @Test fun rejectedEditRollsBackBothSourcesAndTheirData() {
        val db = open()
        val a = BookSource(bookSourceUrl = "https://a.invalid", bookSourceName = "A")
        val b = BookSource(bookSourceUrl = "https://b.invalid", bookSourceName = "B")
        val sources = listOf(a, b)
        db.bookSourceDao.insert(a, b)
        val states = sources.associate { source ->
            source.bookSourceUrl to checkNotNull(db.bookSourceDao.getCheckState(source.bookSourceUrl))
        }
        for (source in sources) {
            val url = source.bookSourceUrl
            db.cacheDao.insert(Cache(key = "v_${url}_token", value = source.bookSourceName))
            db.searchBookDao.insert(SearchBook(bookUrl = "$url/book", origin = url))
        }
        // 拒绝最后一次写入，验证 REPLACE 和级联删除也会一起回滚。
        db.openHelper.writableDatabase.execSQL(
            """CREATE TRIGGER reject_edit BEFORE INSERT ON book_source_check_states
                BEGIN SELECT RAISE(ABORT, 'reject edited state'); END"""
        )
        for (target in sources) {
            val edited = a.copy(bookSourceUrl = target.bookSourceUrl, bookSourceName = "Edited")
            val error = assertThrows(android.database.sqlite.SQLiteException::class.java) {
                db.saveEditedBookSource(
                    db.bookSourceDao.getBookSourcePart(a.bookSourceUrl), edited,
                    db.bookSourceDao.getBookSourcePart(target.bookSourceUrl)
                )
            }
            assertTrue(error.message.orEmpty().contains("reject edited state"))
            for (source in sources) {
                val url = source.bookSourceUrl
                assertEquals(source.bookSourceName, db.bookSourceDao.getBookSource(url)?.bookSourceName)
                assertEquals(states[url], db.bookSourceDao.getCheckState(url))
                assertEquals(source.bookSourceName, db.cacheDao.get("v_${url}_token")?.value)
                assertEquals(url, db.searchBookDao.getSearchBook("$url/book")?.origin)
            }
        }
    }

    @Test fun editingInPlaceKeepsVariablesAndMovingCleansOnlyOldAddress() {
        val db = open()
        val old = "https://source.invalid"
        val new = "$old/book"
        val original = BookSource(bookSourceUrl = old, bookSourceName = "Original")
        val created = db.saveEditedBookSource(null, original, null)
        db.cacheDao.insert(Cache(key = "sourceVariable_$old", value = "original"),
            Cache(key = "sourceVariable_$new", value = "target"))
        val renamed = db.saveEditedBookSource(created, original.copy(bookSourceName = "Renamed"), null)
        assertEquals("Renamed", db.bookSourceDao.getBookSource(old)?.bookSourceName)
        assertEquals("original", db.cacheDao.get("sourceVariable_$old")?.value)

        db.saveEditedBookSource(renamed, original.copy(bookSourceUrl = new, bookSourceName = "Moved"), null)
        assertNull(db.bookSourceDao.getBookSource(old))
        assertNull(db.bookSourceDao.getCheckState(old))
        assertNull(db.cacheDao.get("sourceVariable_$old"))
        assertEquals("Moved", db.bookSourceDao.getBookSource(new)?.bookSourceName)
        assertNotNull(db.bookSourceDao.getCheckState(new))
        assertEquals("target", db.cacheDao.get("sourceVariable_$new")?.value)
    }

    @Test fun onlyMovingABookSourceClearsItsVotes() {
        val url = "https://$name.invalid"
        try {
            SourceConfig.setBookScore(url, "Title", "Author", 1)
            clearMovedBookSourceState(url, url)
            assertEquals(1, SourceConfig.getBookScore(url, "Title", "Author"))
            assertEquals(1, SourceConfig.getSourceScore(url))

            clearMovedBookSourceState(url, "$url/moved")
            assertEquals(0, SourceConfig.getBookScore(url, "Title", "Author"))
            assertEquals(0, SourceConfig.getSourceScore(url))
        } finally {
            SourceConfig.removeSource(url)
        }
    }

    @Test fun savingScriptsAndDeclarativeRulesAtTheSameAddressKeepsVotes() = runBlocking {
        val url = "https://$name.invalid"
        val js = """
            var config = { bookSourceUrl: "$url", bookSourceName: "Script" };
            function search(key, page) { return []; }
            function getChapters(book) { return []; }
            function getContent(chapter, book) { return "content"; }
        """.trimIndent()
        try {
            appDb.bookSourceDao.insert(BookSource(bookSourceUrl = url, bookSourceName = "Original"))
            SourceConfig.setBookScore(url, "Title", "Author", 1)
            JsSourceUpsert.save(js, url)
            assertEquals("Script", appDb.bookSourceDao.getBookSource(url)?.bookSourceName)
            assertEquals(1, SourceConfig.getBookScore(url, "Title", "Author"))
            McpSourceStore.saveDeclarative("""{"bookSourceUrl":"$url","bookSourceName":"Rules"}""")
            assertEquals("Rules", appDb.bookSourceDao.getBookSource(url)?.bookSourceName)
            assertEquals(1, SourceConfig.getSourceScore(url))
            assertEquals(1, SourceConfig.getBookScore(url, "Title", "Author"))
        } finally {
            appDb.bookSourceDao.delete(url)
            SourceConfig.removeSource(url)
        }
    }

    @Test fun movingABookSourceKeepsLoginAndVariablesForTheFeedAtItsOldAddress() {
        val db = open()
        val url = "https://shared.invalid"
        val book = BookSource(bookSourceUrl = url, bookSourceName = "Book")
        val opened = db.saveEditedBookSource(null, book, null)
        db.rssSourceDao.insert(RssSource(sourceUrl = url, sourceName = "Feed"))
        val keys = listOf("v_${url}_token", "userInfo_$url", "loginHeader_$url",
            "sourceVariable_$url", "infoMap_$url")
        keys.forEach { db.cacheDao.insert(Cache(it, it)) }

        db.saveEditedBookSource(opened, book.copy(bookSourceUrl = "$url/moved"), null)

        assertNull(db.bookSourceDao.getBookSource(url))
        assertEquals("Feed", db.rssSourceDao.getByKey(url)?.sourceName)
        keys.forEach { assertEquals(it, db.cacheDao.get(it)?.value) }

        db.rssSourceDao.delete(url)
        db.cacheDao.deleteSourceVariables(url)
        keys.forEach { assertNull(it, db.cacheDao.get(it)) }
    }

    @Test fun deletingSourceVariablesKeepsOtherBookAndRssSources() {
        val db = open()
        val deleted = "https://example.org/a_b%20"
        val book = "${deleted}_book"
        val feed = "${deleted}_feed"
        db.bookSourceDao.insert(BookSource(bookSourceUrl = book, bookSourceName = "Book"))
        db.rssSourceDao.insert(RssSource(sourceUrl = feed, sourceName = "Feed"))
        val ownKeys = listOf("v_${deleted}_token", "v_${deleted}_session_cookie",
            "userInfo_$deleted", "loginHeader_$deleted", "sourceVariable_$deleted", "infoMap_$deleted")
        val otherKeys = listOf(
            "v_${deleted}/book_token", "v_${deleted}2_token", "v_${book}_token", "v_${feed}_cookie",
            "v_https://example.org/aXb%20_token", "v_https://example.org/a_bExtra20_token",
            "v_https://example.org/A_b%20_token", "vX${deleted}_token", "sourceVariable_$book"
        )
        (ownKeys + otherKeys).forEach { db.cacheDao.insert(Cache(key = it, value = it)) }

        db.cacheDao.deleteSourceVariables(deleted)

        ownKeys.forEach { assertNull(it, db.cacheDao.get(it)) }
        otherKeys.forEach { assertEquals(it, it, db.cacheDao.get(it)?.value) }
        db.rssSourceDao.delete(feed)
        db.cacheDao.deleteSourceVariables(feed)
        assertNull(db.cacheDao.get("v_${feed}_cookie"))
        assertNotNull(db.cacheDao.get("v_${book}_token"))
    }

    @Test fun completedAndInterruptedEntriesSurviveDatabaseReopen() {
        val dao = open().bookSourceDao
        val sources = (0..3).map { BookSource(bookSourceUrl = "https://check/$it", bookSourceName = "Source $it") }
        dao.insert(*sources.toTypedArray())
        val queue = dao.beginCheck(dao.allPart)
        assertTrue(dao.completeCheck(queue[0], true, "", 12))
        assertTrue(dao.completeCheck(queue[1], false, "搜索失效", 45))
        assertTrue(dao.completeCheck(queue[2], BookSourceCheckState.UNCHECKABLE, "源地址不是http链接", 0))
        database!!.close()
        val reopened = open().bookSourceDao
        assertEquals(listOf("PASSED", "FAILED", "UNCHECKABLE", "NEEDS_CHECK"), queue.map { reopened.getCheckState(it.bookSourceUrl)!!.status })
        assertEquals("搜索失效", reopened.getCheckState(queue[1].bookSourceUrl)!!.detail)
        assertEquals("源地址不是http链接", reopened.getCheckState(queue[2].bookSourceUrl)!!.detail)
        assertEquals(0L, reopened.getCheckState(queue[3].bookSourceUrl)!!.checkedAt)
    }

    @Test fun editedDeletedImportedAndRestartedChecksRejectOldResults() {
        val dao = open().bookSourceDao
        val source = BookSource(bookSourceUrl = "https://check/source", bookSourceName = "Source", lastUpdateTime = 1)
        dao.insert(source)
        var queued = dao.beginCheck(dao.allPart).single()
        dao.update(source.copy(searchUrl = "https://changed", lastUpdateTime = 1))
        assertFalse(dao.completeCheck(queued, true, "stale edit", 1))
        assertEquals("NEEDS_CHECK", dao.getCheckState(source.bookSourceUrl)!!.status)
        queued = dao.beginCheck(dao.allPart).single()
        dao.delete(source)
        assertNull(dao.getCheckState(source.bookSourceUrl))
        dao.insert(source)
        assertFalse(dao.completeCheck(queued, true, "stale deletion", 1))
        queued = dao.beginCheck(dao.allPart).single()
        dao.insert(source)
        assertFalse(dao.completeCheck(queued, true, "stale import", 1))
        queued = dao.beginCheck(dao.allPart).single()
        val next = dao.beginCheck(dao.allPart).single()
        assertFalse(dao.completeCheck(queued, true, "stale session", 1))
        assertTrue(dao.completeCheck(next, true, "", 1))
        assertFalse(dao.completeCheck(next, false, "duplicate callback", 1))
    }

    @Test fun statusDoesNotPolluteSourceAndRankingDoesNotInvalidateRules() {
        val dao = open().bookSourceDao
        val source = BookSource(bookSourceUrl = "https://check/source", bookSourceName = "Source",
            bookSourceGroup = "小说,自定义", bookSourceComment = "User comment")
        dao.insert(source)
        val queued = dao.beginCheck(dao.allPart).single()
        assertTrue(dao.completeCheck(queued, false, "网络超时", 50))
        val current = dao.getBookSource(source.bookSourceUrl)!!
        assertEquals(source.bookSourceGroup, current.bookSourceGroup)
        assertEquals(source.bookSourceComment, current.bookSourceComment)
        assertFalse(GSON.toJson(current).contains("FAILED"))
        dao.update(current.copy(weight = 50, customOrder = 3))
        assertEquals("FAILED", dao.getCheckState(source.bookSourceUrl)!!.status)
        assertEquals("FAILED", dao.getBookSourcePart(source.bookSourceUrl)!!.checkStatus)
        dao.insert(current) // Import/restore deliberately requires a fresh device check.
        assertEquals("NEEDS_CHECK", dao.getCheckState(source.bookSourceUrl)!!.status)
    }

    @Test fun upgradeFrom104PreservesSourcesAndHistoryAndInitializesUnknownStatus() {
        helper.createDatabase(name, 104).apply {
            execSQL("""INSERT INTO book_sources(bookSourceUrl, bookSourceName, bookSourceType,
                lastUpdateTime, respondTime, weight) VALUES('https://old', 'Old', 0, 0, 0, 0)""")
            execSQL("INSERT INTO readRecord(deviceId, bookName, readTime) VALUES('local', 'Old book', 123)")
            close()
        }
        val db = open()
        assertEquals("Old", db.bookSourceDao.getBookSource("https://old")!!.bookSourceName)
        assertEquals("NEEDS_CHECK", db.bookSourceDao.getBookSourcePart("https://old")!!.checkStatus)
        assertFalse(db.bookSourceDao.getCheckState("https://old")!!.sourceRevision.isEmpty())
        db.openHelper.readableDatabase.query("SELECT readTime, lastChapterIndex FROM readRecord").use {
            assertTrue(it.moveToFirst())
            assertEquals(123L, it.getLong(0))
            assertEquals(-1, it.getInt(1))
        }
    }

    @Test fun upgradeFrom105PreservesExistingChapterSnapshot() {
        helper.createDatabase(name, 104).apply {
            DatabaseMigrations.migrations.single { it.startVersion == 104 && it.endVersion == 105 }.migrate(this)
            execSQL("""INSERT INTO readRecord(deviceId, bookName, readTime, lastChapterTitle,
                lastChapterIndex, lastChapterPos, coverUrl) VALUES('local', 'Snapshot', 99, 'Chapter 7', 6, 25, 'cover')""")
            version = 105
            close()
        }
        open().openHelper.readableDatabase.query("SELECT lastChapterTitle, lastChapterPos, coverUrl FROM readRecord").use {
            assertTrue(it.moveToFirst())
            assertEquals("Chapter 7", it.getString(0))
            assertEquals(25, it.getInt(1))
            assertEquals("cover", it.getString(2))
        }
    }
}
