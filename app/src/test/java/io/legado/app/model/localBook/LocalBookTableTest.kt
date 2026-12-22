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
        val lines = HtmlFormatter.formatKeepImg(body.outerHtml()).lines().map { it.trim() }
        assertEquals(listOf("上文", "说明", "┃列1┃列2┃", "│A│B│", "││C│", "下文"), lines)
        assertEquals(LocalBookTable.Row(listOf("列1", "列2"), true), LocalBookTable.parse(lines[2]))
        assertEquals(LocalBookTable.Row(listOf("", "C"), false), LocalBookTable.parse(lines[4]))
    }

    @Test
    fun complexTablesStayOnTheExistingImageAndTextPath() {
        for (cell in listOf(
            """<td rowspan="2">A</td>""", """<td colspan="2">A</td>""",
            """<td><img src="a.jpg"/></td>""", "<td><p>A</p><p>B</p></td>",
            "<td><table><tr><td>x</td><td>y</td></tr></table></td>", "<td>A│B</td>"
        )) {
            val body = Jsoup.parse("<table><tr>$cell<td>B</td></tr></table>").body()
            val original = body.outerHtml()
            LocalBookTable.preserve(body.select("table"))
            assertEquals(original, body.outerHtml())
        }
    }

    @Test
    fun plainParagraphsAndDamagedRowsAreNotParsedAsTables() {
        for (text in listOf("A│B", "│A│", "│A│B", "┃A┃B│", "│".repeat(10))) {
            assertNull(LocalBookTable.parse(text))
        }
    }
}
