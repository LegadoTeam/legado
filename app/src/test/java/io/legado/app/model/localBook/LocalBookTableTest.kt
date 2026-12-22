package io.legado.app.model.localBook

import io.legado.app.utils.HtmlFormatter
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalBookTableTest {
    @Test
    fun plainTextCacheKeepsCellOrderEmptyCellsCaptionAndInlineText() {
        val body = Jsoup.parse(
            """
            <p>上文</p>
            <table><caption>说明</caption>
            <tr><th>列1</th><th>列2</th></tr>
            <tr><td><strong>A</strong></td><td><a href="#b">B</a></td></tr>
            <tr><td></td><td>C</td></tr>
            </table>
            <p>下文</p>
            """.trimIndent()
        ).body()
        LocalBookTable.preserve(body.select("table"))
        // The closing paragraph can leave a final newline and full-width indentation.
        // Keep internal empty lines visible to the row-order assertion.
        val lines = HtmlFormatter.formatKeepImg(body.outerHtml()).trimEnd().lines().map { it.trim() }
        assertEquals(listOf("上文", "说明", "┃列1┃列2┃", "│A│B│", "││C│", "下文"), lines)
        assertEquals(LocalBookTable.Row(listOf("列1", "列2"), true), LocalBookTable.parse(lines[2]))
        assertEquals(LocalBookTable.Row(listOf("", "C"), false), LocalBookTable.parse(lines[4]))
    }

    @Test
    fun complexTablesStayOnTheExistingImageAndTextPath() {
        for (cell in listOf(
            """<td rowspan="2">A</td>""", """<td colspan="2">A</td>""",
            """<td><img src="a.jpg"/></td>""", "<td><p>A</p><p>B</p></td>",
            "<td>A<hr>B</td>", "<td><p>A</p>B</td>", "<td>A\\nB</td>",
            "<td>${"大".repeat(4096)}</td>",
            "<td><table><tr><td>x</td><td>y</td></tr></table></td>", "<td>A│B</td>"
        )) {
            val body = Jsoup.parse("<table><tr>$cell<td>B</td></tr></table>").body()
            val original = body.outerHtml()
            LocalBookTable.preserve(body.select("table"))
            assertEquals(original, body.outerHtml())
        }
    }

    @Test
    fun onlySourceRowsCanTurnIntoGridsAndIdenticalProseWinsTies() {
        val body = Jsoup.parse(
            """<p>│A│B│</p><table><tr><td>A</td><td>B</td></tr>
               <tr><th>C</th><th>D</th></tr></table>
               <table role="PRESENTATION"><tr><td>E</td><td>F</td></tr></table>"""
        ).body()
        val source = LocalBookTable.preserve(body.select("table"))
        assertEquals(listOf("│A│B│", "┃C┃D┃"), source)
        val paragraphs = listOf("　│A│B│", "　│A│B│", "　┃C┃D┃", "　│X│Y│")
        assertEquals(setOf("　┃C┃D┃"), LocalBookTable.verifiedRows(paragraphs, "　") { source })
        assertEquals(emptySet<String>(), LocalBookTable.verifiedRows(paragraphs, "　") { emptyList() })
        assertEquals(emptySet<String>(), LocalBookTable.verifiedRows(listOf("正文"), "") {
            error("Plain chapters must not open the book again")
        })
    }

    @Test
    fun mobiSourceMatchesTheEscapedTextUsedByBothKindleFormats() {
        val body = Jsoup.parse("<table><tr><td>A &amp; B</td><td>C</td></tr></table>").body()
        val source = LocalBookTable.preserve(body.select("table"), keepEntities = true)
        assertEquals(listOf("│A &amp; B│C│"), source)
        assertEquals(source.single(), HtmlFormatter.formatKeepImg(body.outerHtml()).trim())
    }

    @Test
    fun sourceMetadataIsReloadedOnlyOnCacheMiss() {
        val cache = LocalBookTable.Sources()
        var loads = 0
        fun rows() = cache.rows("chapter") {
            loads++
            cache.remember("chapter", listOf("│A│B│"))
        }
        assertEquals(listOf("│A│B│"), rows())
        assertEquals(listOf("│A│B│"), rows())
        assertEquals(1, loads)
        cache.clear()
        assertEquals(listOf("│A│B│"), rows())
        assertEquals(2, loads)
    }

    @Test
    fun plainParagraphsAndDamagedRowsAreNotParsedAsTables() {
        for (text in listOf("A│B", "│A│", "│A│B", "┃A┃B│", "│".repeat(10))) {
            assertNull(LocalBookTable.parse(text))
        }
    }
}
