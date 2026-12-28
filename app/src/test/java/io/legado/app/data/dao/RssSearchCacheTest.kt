package io.legado.app.data.dao

import io.legado.app.data.entities.RssArticle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RssSearchCacheTest {
    private val result = RssArticle(
        origin = "https://example.com",
        link = "https://example.com/post/1",
        sort = "搜索",
        title = "A",
        variable = """{"id":"1"}""",
    )
    private val cached = result.copy(
        sort = RSS_SEARCH_CACHE_SORT,
        description = "body",
        variable = """{"id":"1","fromBody":"extra"}""",
    )

    @Test
    fun reopeningAfterReadKeepsContentAndExtraRuleVariables() {
        assertTrue(cached.matchesSearchResult(result.copy(read = true)))
        assertFalse(cached.copy(sort = "搜索").matchesSearchResult(result))
        assertFalse(cached.matchesSearchResult(result.copy(origin = "https://other.example")))
        assertFalse(cached.matchesSearchResult(result.copy(link = "https://example.com/post/2")))
    }

    @Test
    fun changedResultAtTheSameLinkInvalidatesTheOldBody() {
        assertFalse(cached.matchesSearchResult(result.copy(title = "B")))
        assertFalse(cached.matchesSearchResult(result.copy(description = "new body")))
        assertFalse(cached.matchesSearchResult(result.copy(variable = """{"id":"2"}""")))
    }
}
