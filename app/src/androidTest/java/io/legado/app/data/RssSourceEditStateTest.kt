package io.legado.app.data

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.RssArticle
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.RssStar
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
    fun duplicateStarRollsBackBothSources() {
        seed(target, articleLink = "other-article")
        assertThrows(SQLiteConstraintException::class.java) {
            db.saveEditedRssSource(old.sourceUrl, edited)
        }
        assertUnchanged(old)
        assertUnchanged(target, articleLink = "other-article")
    }

    @Test
    fun duplicateArticleInSameCategoryRollsBackStarMove() {
        seed(target, starLink = "other-star")
        assertThrows(SQLiteConstraintException::class.java) {
            db.saveEditedRssSource(old.sourceUrl, edited)
        }
        assertUnchanged(old)
        assertUnchanged(target, starLink = "other-star")
        assertNull(db.rssStarDao.get(target.sourceUrl, "star"))
    }

    @Test
    fun changedUrlMovesStarsAndArticlesAndClearsOldVariables() {
        db.saveEditedRssSource(old.sourceUrl, edited)
        assertNull(db.rssSourceDao.getByKey(old.sourceUrl))
        assertNull(db.rssStarDao.get(old.sourceUrl, "star"))
        assertNull(db.rssArticleDao.get(old.sourceUrl, "article", "news"))
        assertNull(db.cacheDao.get("sourceVariable_${old.sourceUrl}"))
        assertEquals(edited.sourceName, db.rssSourceDao.getByKey(target.sourceUrl)?.sourceName)
        assertEquals(old.sourceName, db.rssStarDao.get(target.sourceUrl, "star")?.title)
        assertEquals(old.sourceName, db.rssArticleDao.get(target.sourceUrl, "article", "news")?.title)
    }

    @Test
    fun sameUrlUpdatesSourceAndKeepsRelatedData() {
        db.saveEditedRssSource(old.sourceUrl, old.copy(ruleTitle = "h2"))
        assertEquals("h2", db.rssSourceDao.getByKey(old.sourceUrl)?.ruleTitle)
        assertUnchanged(old)
    }

    @Test
    fun newSourceLeavesExistingDataAlone() {
        db.saveEditedRssSource(null, target)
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
