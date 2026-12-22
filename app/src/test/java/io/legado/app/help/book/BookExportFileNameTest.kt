package io.legado.app.help.book

import com.script.rhino.RhinoScriptEngine
import io.legado.app.data.entities.Book
import io.legado.app.help.webDavExportUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BookExportFileNameTest {

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun cleansEachDirectoryAndFileWithoutChangingNormalPunctuation() {
        assertEquals("chapter", normalizeExportFileName("..", fallback = "chapter"))
        assertEquals("book.txt", normalizeExportFileName("\u0000 . \u007F", ".txt"))
        assertEquals("前 后.txt", normalizeExportFileName(" 前 \r\n\t\u2028 后... ", "txt"))
        assertEquals("a b#%+.[2].epub", normalizeExportFileName("a b#%+.[2]", "epub"))
        assertEquals("CON_.txt", normalizeExportFileName("CON", "txt"))
        assertEquals("lPt9_.v1.pdf", normalizeExportFileName("lPt9.v1", "pdf"))
        assertEquals("COM10", normalizeExportFileName("COM10"))

        val folder = File(temporary.root, normalizeExportFileName("../书_作\\者")).resolve("images")
            .resolve(normalizeExportFileName("..", fallback = "chapter"))
        assertTrue(folder.mkdirs())
        assertEquals(File(temporary.root, "_书_作_者/images/chapter").canonicalFile, folder.canonicalFile)
        val bookmark = File(temporary.root, normalizeExportFileName("bookmark-书/名 作\u0000者", "json"))
        bookmark.writeText("[]")
        assertEquals("[]", File(temporary.root, "bookmark-书_名 作者.json").readText())
    }

    @Test
    fun webDavExportEncodesTheFileNameOnceWithoutChangingTheDirectory() {
        val directory = "https://dav.example/dav/a%20b/books/"
        val fileName = "书#1+2 %2F,{} [1].epub"
        val url = webDavExportUrl(directory, fileName).toHttpUrl()
        assertEquals(listOf("dav", "a b", "books", fileName), url.pathSegments)
        assertNull(url.fragment)
        assertNull(url.query)
    }

    @Test
    fun longUnicodeExportsKeepVolumeAndExtensionWithoutClobberingSimilarNames() {
        val title = "📚".repeat(50) + "甲" + "书".repeat(50)
        val book = Book(name = title, author = "作者")
        val first = book.getExportFileName("epub", 1, null)
        val second = book.getExportFileName("epub", 2, null)
        val other = book.copy(name = title.replace('甲', '乙')).getExportFileName("epub", 1, null)
        assertTrue(first.endsWith(" [1].epub"))
        assertTrue(second.endsWith(" [2].epub"))
        assertEquals(first, book.getExportFileName("epub", 1, null))
        listOf(first, second, other).forEach { name ->
            assertTrue(name.encodeToByteArray().size <= 200)
            assertFalse(name.contains('\uFFFD'))
            assertTrue(File(temporary.root, name).createNewFile())
        }
    }

    @Test
    fun `normalizes reserved characters in ordinary default export name`() {
        assertEquals(
            "书_名 作者：作_者.txt",
            normalizeExportFileName("书/名 作者：作|者", "txt"),
        )
    }

    @Test
    fun `normalizes reserved characters in custom script export name`() {
        assertEquals(
            "分类_书_名_.epub",
            normalizeExportFileName("分类:书*名?", "epub"),
        )
    }

    @Test
    fun `normalizes reserved characters in split default export name`() {
        assertEquals(
            "书_名 作者：作_者 [2].epub",
            normalizeExportFileName("书/名 作者：作|者 [2]", "epub"),
        )
    }

    @Test
    fun `rejects null undefined and blank script results`() {
        assertNull(parseExportFileNameResult(RhinoScriptEngine.eval("null")))
        assertNull(parseExportFileNameResult(RhinoScriptEngine.eval("undefined")))
        assertNull(parseExportFileNameResult(""))
        assertNull(parseExportFileNameResult("   "))
    }

    @Test
    fun `keeps non-blank script result for normalization`() {
        assertEquals("分类:书名", parseExportFileNameResult("分类:书名"))
        assertEquals("0", parseExportFileNameResult(0))
        assertEquals("false", parseExportFileNameResult(false))
    }

    @Test
    fun `split export falls back when script result is empty`() {
        val book = Book(name = "书/名", author = "作|者")
        val expected = "书_名 作者：作_者 [2].epub"

        listOf("null", "undefined", "''", "'   '", "'..'", "'\\u0000'").forEach { script ->
            assertEquals(expected, book.getExportFileName("epub", 2, script))
        }
    }

    @Test
    fun `split export keeps valid custom result and normalizes it`() {
        val book = Book(name = "书/名", author = "作|者")

        assertEquals(
            "书_名_作_者_2.epub",
            book.getExportFileName("epub", 2, "name + ':' + author + ':' + epubIndex"),
        )
    }

    @Test
    fun `export rule validation rejects empty results`() {
        assertFalse(tryParesExportFileName("null"))
        assertFalse(tryParesExportFileName("undefined"))
        assertFalse(tryParesExportFileName("''"))
        assertFalse(tryParesExportFileName("'   '"))
        assertTrue(tryParesExportFileName("name + ' ' + author"))
    }

    @Test
    fun `both export overloads normalize defaults scripts and failure fallbacks`() {
        val source = File(
            repositoryRoot,
            "app/src/main/java/io/legado/app/help/book/BookExtensions.kt",
        ).readText()

        assertTrue(
            source.contains(
                "val default = normalizeExportFileName(\"\$name 作者：\${getRealAuthor()}\", suffix)",
            ),
        )
        assertTrue(source.contains("\"\$name 作者：\${getRealAuthor()} [\${epubIndex}]\","))
        assertEquals(
            2,
            source.countOccurrences(
                "val customName = parseExportFileNameResult(RhinoScriptEngine.eval(jsStr, bindings))",
            ),
        )
        assertEquals(2, source.countOccurrences("?: return@runCatching default"))
        assertEquals(2, source.countOccurrences("normalizeExportFileName(customName, suffix)"))
        assertEquals(2, source.countOccurrences("}.getOrDefault(default)"))
    }

    private fun String.countOccurrences(value: String): Int {
        return split(value).size - 1
    }

    private val repositoryRoot: File by lazy {
        val userDir = requireNotNull(System.getProperty("user.dir"))
        generateSequence(File(userDir)) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
    }
}
