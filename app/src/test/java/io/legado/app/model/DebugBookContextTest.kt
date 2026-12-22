package io.legado.app.model

import io.legado.app.constant.BookSourceType
import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookSource
import io.legado.app.model.jsSource.JsSourceBook
import io.legado.app.model.jsSource.JsSourceEngine
import io.legado.app.model.jsSource.JsSourceMarshaller
import io.legado.app.testing.AndroidDebugLogRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class DebugBookContextTest {

    @get:Rule
    val androidDebugLog = AndroidDebugLogRule()

    private val source = BookSource(
        bookSourceUrl = "https://source.example",
        bookSourceName = "调试书源",
        bookSourceType = BookSourceType.audio,
        customOrder = 7,
        mainJs = """
            function getChapters(book) {
                return [{title: String(book.bookUrl), url: "../read/1"}];
            }
            function getContent(chapter, book) {
                return [book.originName, book.bookUrl, chapter.bookUrl,
                        chapter.baseUrl, chapter.url].join("|");
            }
        """.trimIndent(),
    )

    @Test
    fun directTocSuppliesBookIdentityAndResolvesRelativeChapters() {
        val url = "https://book.example/toc/index?id=a::b"
        val direct = requireNotNull(Debug.directBookDebug(source, "++$url"))
        assertNull(direct.chapter)
        val book = direct.book
        assertEquals(source.bookSourceUrl, book.origin)
        assertEquals(source.customOrder, book.originOrder)
        assertEquals(BookType.audio, book.type)
        val json = JsSourceEngine(source).callFunction("getChapters", listOf("book" to book))
        val chapter = JsSourceMarshaller.parseChapters(json, book, source).single()
        assertEquals(url, chapter.title)
        assertEquals(url, chapter.bookUrl)
        assertEquals(url, chapter.baseUrl)
        assertEquals("https://book.example/read/1", chapter.url)
    }

    @Test
    fun directContentPreservesDoubleColonAndPassesContextToScript() = runBlocking {
        val url = "https://[::1]/chapter/1"
        val direct = requireNotNull(Debug.directBookDebug(source, "--$url"))
        val chapter = requireNotNull(direct.chapter)
        assertEquals(url, direct.book.tocUrl)
        assertEquals("调试", chapter.title)
        val content = JsSourceBook.getContentAwait(source, direct.book, chapter, needSave = false)
        assertEquals("调试书源|$url|$url|$url|$url", content)
    }

    @Test
    fun ruleSourceKeepsItsOriginalUrlBases() {
        val rules = BookSource(bookSourceUrl = "https://source.example")
        val toc = requireNotNull(Debug.directBookDebug(rules, "++toc"))
        assertEquals("toc", toc.book.tocUrl)
        assertEquals("", toc.book.bookUrl)
        val content = requireNotNull(Debug.directBookDebug(rules, "--read/1"))
        assertEquals("", content.book.tocUrl)
        assertEquals("read/1", content.chapter?.url)
        assertEquals("", content.chapter?.baseUrl)
        assertEquals("", content.chapter?.bookUrl)
    }

    @Test
    fun normalSearchDetailAndExploreAreNotDirectDebugRequests() {
        assertNull(Debug.directBookDebug(source, "书名"))
        assertNull(Debug.directBookDebug(source, "https://[::1]/book"))
        assertNull(Debug.directBookDebug(source, "分类::https://book.example/list"))
    }
}
