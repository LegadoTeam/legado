package io.legado.app.data

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.RssArticle
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.RssStar
import io.legado.app.exception.NoStackTraceException
import io.legado.app.ui.rss.source.edit.saveEditedRssSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RssSourceEditStateTest {
    private lateinit var db: AppDatabase
    private val old = RssSource(sourceUrl = "https://rss.invalid/old", sourceName = "Original")
    private val target = RssSource(sourceUrl = "https://rss.invalid/new", sourceName = "Target")
    private val edited = old.copy(sourceUrl = target.sourceUrl, sourceName = "Edited")

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java,
        ).build()
        seed(old)
    }

    @After
    fun close() = db.close()

    @Test
    fun replacedFeedCannotBeDeletedOrOverwrittenByAnEarlierEditor() {
        db.rssSourceDao.insert(target)
        assertThrows(NoStackTraceException::class.java) { db.saveEditedRssSource(old, edited, null) }
        val replacement = target.copy(jsLib = "const replacement = true")
        db.rssSourceDao.insert(replacement)
        assertThrows(NoStackTraceException::class.java) { db.saveEditedRssSource(old, edited, target) }
        db.rssSourceDao.insert(old.copy(ruleArticles = "article"))
        assertThrows(NoStackTraceException::class.java) { db.saveEditedRssSource(old, edited, replacement) }
        assertThrows(NoStackTraceException::class.java) { db.saveEditedRssSource(old, old, null) }
        assertEquals("article", db.rssSourceDao.getByKey(old.sourceUrl)?.ruleArticles)
        assertEquals(replacement.jsLib, db.rssSourceDao.getByKey(target.sourceUrl)?.jsLib)
        assertUnchanged(old)
    }

    @Test
    fun confirmedMoveReplacesOnlyTheExpectedTarget() {
        db.rssSourceDao.insert(target)
        db.saveEditedRssSource(old, edited, target)
        assertNull(db.rssSourceDao.getByKey(old.sourceUrl))
        assertEquals(edited.sourceName, db.rssSourceDao.getByKey(target.sourceUrl)?.sourceName)
        assertEquals(old.sourceName, db.rssStarDao.get(target.sourceUrl, "star")?.title)
    }

    @Test
    fun duplicateStarRollsBackBothSources() {
        seed(target, articleLink = "other-article")
        assertThrows(SQLiteConstraintException::class.java) {
            db.saveEditedRssSource(old, edited, target)
        }
        assertUnchanged(old)
        assertUnchanged(target, articleLink = "other-article")
    }

    @Test
    fun duplicateArticleInSameCategoryRollsBackStarMove() {
        seed(target, starLink = "other-star")
        assertThrows(SQLiteConstraintException::class.java) {
            db.saveEditedRssSource(old, edited, target)
        }
        assertUnchanged(old)
        assertUnchanged(target, starLink = "other-star")
        assertNull(db.rssStarDao.get(target.sourceUrl, "star"))
    }

    @Test
    fun changedUrlMovesStarsAndArticlesAndClearsOldVariables() {
        db.saveEditedRssSource(old, edited, null)
        assertNull(db.rssSourceDao.getByKey(old.sourceUrl))
        assertNull(db.rssStarDao.get(old.sourceUrl, "star"))
        assertNull(db.rssArticleDao.get(old.sourceUrl, "article", "news"))
        assertNull(db.cacheDao.get("sourceVariable_${old.sourceUrl}"))
        assertEquals(edited.sourceName, db.rssSourceDao.getByKey(target.sourceUrl)?.sourceName)
        assertEquals(old.sourceName, db.rssStarDao.get(target.sourceUrl, "star")?.title)
        assertEquals(old.sourceName, db.rssArticleDao.get(target.sourceUrl, "article", "news")?.title)
    }

    @Test
    fun movingAFeedKeepsLoginAndVariablesForTheBookSourceAtItsOldAddress() {
        val url = old.sourceUrl
        db.bookSourceDao.insert(BookSource(bookSourceUrl = url, bookSourceName = "Book"))
        val keys = listOf("v_${url}_token", "userInfo_$url", "loginHeader_$url", "infoMap_$url")
        keys.forEach { db.cacheDao.insert(Cache(it, it)) }

        db.saveEditedRssSource(old, edited, null)

        assertNull(db.rssSourceDao.getByKey(url))
        assertEquals("Book", db.bookSourceDao.getBookSource(url)?.bookSourceName)
        assertEquals(old.sourceName, db.cacheDao.get("sourceVariable_$url")?.value)
        keys.forEach { assertEquals(it, db.cacheDao.get(it)?.value) }
        assertEquals(old.sourceName, db.rssStarDao.get(target.sourceUrl, "star")?.title)
        assertEquals(old.sourceName, db.rssArticleDao.get(target.sourceUrl, "article", "news")?.title)
    }

    @Test
    fun sameUrlUpdatesSourceAndKeepsRelatedData() {
        db.saveEditedRssSource(old, old.copy(ruleTitle = "h2"), null)
        assertEquals("h2", db.rssSourceDao.getByKey(old.sourceUrl)?.ruleTitle)
        assertUnchanged(old)
    }

    @Test
    fun newSourceLeavesExistingDataAlone() {
        db.saveEditedRssSource(null, target, null)
        assertEquals(target.sourceName, db.rssSourceDao.getByKey(target.sourceUrl)?.sourceName)
        assertUnchanged(old)
    }

    private fun seed(source: RssSource, starLink: String = "star", articleLink: String = "article") {
        val url = source.sourceUrl
        db.rssSourceDao.insert(source)
        db.rssStarDao.insert(RssStar(origin = url, link = starLink, title = source.sourceName))
        db.rssArticleDao.insert(
            RssArticle(origin = url, link = articleLink, sort = "news", title = source.sourceName)
        )
        db.cacheDao.insert(Cache("sourceVariable_$url", source.sourceName))
    }

    private fun assertUnchanged(
        source: RssSource, starLink: String = "star", articleLink: String = "article",
    ) {
        val url = source.sourceUrl
        assertEquals(source.sourceName, db.rssSourceDao.getByKey(url)?.sourceName)
        assertEquals(source.sourceName, db.rssStarDao.get(url, starLink)?.title)
        assertEquals(source.sourceName, db.rssArticleDao.get(url, articleLink, "news")?.title)
        assertEquals(source.sourceName, db.cacheDao.get("sourceVariable_$url")?.value)
    }
}
