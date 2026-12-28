package io.legado.app.model.localBook

import io.legado.app.utils.HtmlFormatter
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalBookTableTest {
    @Test
    fun inlineDisplayTablesKeepCellBoundariesAndSourceVerificationAlongsideHtmlTables() {
        for (keepEntities in listOf(false, true)) {
            val body = Jsoup.parse(
                """
                <p>上文</p>
                <div style="border:1px solid; DISPLAY : TABLE ;">
                  <div style=" display:table-row">
                    <span style="display: table-cell"><strong>1&#x2009;000</strong></span>
                    <span style="display:table-cell; text-align:right">kg</span>
                  </div>
                  <div style="display:table-row">
                    <div style="display:table-cell"></div><div style="display:table-cell">C</div>
                  </div>
                </div>
                <table><tr><td>D</td><td>E</td></tr></table>
                <p>││C│</p><p>下文</p>
                """.trimIndent()
            ).body()
            val source = LocalBookTable.preserve(body.select(LocalBookTable.CANDIDATES), keepEntities)
            assertEquals(listOf("│1000│kg│", "││C│", "│D│E│"), source)
            val lines = HtmlFormatter.formatKeepImg(body.outerHtml()).trim().lines().map { it.trim() }
            assertEquals(listOf("上文") + source + listOf("││C│", "下文"), lines)
            assertEquals(setOf("│1000│kg│", "│D│E│"), LocalBookTable.verifiedRows(lines, "") { source })
        }
    }

    @Test
    fun ambiguousOrUnsupportedInlineTablesLeaveTheWholeDomIntact() {
        val cell = """<span style="display:table-cell">A</span>"""
        val row = """<div style="display:table-row">$cell$cell</div>"""
        val table = """<div style="display:table">$row</div>"""
        val html = "<table><tr><td>A</td><td>B</td></tr></table>"
        for (markup in listOf(
            table.replaceFirst("display:table", "--display:table"),
            table.replaceFirst("display:table", "display:inline-table"),
            table.replaceFirst("display:table", "display:table;display:block"),
            table.replaceFirst("display:table", "content:';display:table;'"),
            table.replaceFirst("display:table", "/*;display:table;*/"),
            table.replaceFirst("<div", "<div role=\"presentation\""),
            table.replace(row, "正文$row"),
            table.replace("table-row", "table-row-group"),
            table.replace(row, row + row.replaceFirst(cell, "")),
            table.replace(row, row + row.replaceFirst(cell, "正文$cell")),
            table.replaceFirst("table-cell", "block"),
            table.replaceFirst(">A<", ">A<br>B<"),
            table.replaceFirst(">A<", "><img src=\"cover.png\"><"),
            table.replaceFirst(">A<", ">A│B<"),
            table.replaceFirst(">A<", ">$cell<"),
            table.replaceFirst(">A<", ">$table<"),
            table.replaceFirst(">A<", ">$html<"),
            html.replaceFirst(">A<", ">$table<")
        )) {
            val body = Jsoup.parse(markup).body()
            val original = body.outerHtml()
            val source = LocalBookTable.preserve(body.select(LocalBookTable.CANDIDATES))
            assertEquals(markup, emptyList<String>(), source)
            assertEquals(markup, original, body.outerHtml())
        }
    }

    @Test
    fun formattedNumbersKeepTheirGridWithoutMatchingIdenticalProse() {
        for (keepEntities in listOf(false, true)) {
            val body = Jsoup.parse(
                """<table><tr><th>Value</th><th>Unit</th></tr>
                    <tr><td><p>1&#x2009;000</p></td><td>k&#x200C;g&#x200D;</td></tr></table>"""
            ).body()
            val source = LocalBookTable.preserve(body.select("table"), keepEntities)
            val lines = HtmlFormatter.formatKeepImg(body.outerHtml()).trim().lines().map { it.trim() }
            assertEquals(listOf("┃Value┃Unit┃", "│1000│kg│"), lines)
            assertEquals(lines, source)
            assertEquals(lines.toSet(), LocalBookTable.verifiedRows(lines, "") { source })
            assertEquals(setOf(lines.first()), LocalBookTable.verifiedRows(lines + lines.last(), "") { source })
        }
    }

    @Test
    fun escapedEntityNamesRemainLiteralCellText() {
        for (keepEntities in listOf(false, true)) {
            val body = Jsoup.parse("<table><tr><td>&amp;thinsp;</td><td>A</td></tr></table>").body()
            val expected = if (keepEntities) "│&amp;thinsp;│A│" else "│&thinsp;│A│"
            assertEquals(listOf(expected), LocalBookTable.preserve(body.select("table"), keepEntities))
        }
    }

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
    fun fullWidthCellsKeepOneCopyOfTheirTextAndRequireSourceVerification() {
        val body = Jsoup.parse(
            """<table><tr><th colspan="3">规格</th></tr>
               <tr><td>A</td><td>B</td><td>C</td></tr>
               <tr><td colspan="3">分组</td></tr>
               <tr><td colspan="3"></td></tr></table>
               <p>│分组│</p><p>┃正文┃</p>"""
        ).body()
        val source = LocalBookTable.preserve(body.select("table"))
        assertEquals(listOf("┃规格┃", "│A│B│C│", "│分组│", "││"), source)
        val lines = HtmlFormatter.formatKeepImg(body.outerHtml()).trimEnd().lines().map { it.trim() }
        assertEquals(source + listOf("│分组│", "┃正文┃"), lines)
        assertEquals(setOf("┃规格┃", "│A│B│C│", "││"), LocalBookTable.verifiedRows(lines, "") { source })
        assertNull(LocalBookTable.parse("┃规格┃"))
        assertEquals(LocalBookTable.Row(listOf("规格"), true),
            LocalBookTable.parse("　┃规格┃", indent = 1, allowFullSpan = true))
        assertEquals(LocalBookTable.Row(listOf(""), false), LocalBookTable.parse("││", allowFullSpan = true))
    }

    @Test
    fun unsupportedSpansLeaveTheWholeTableUntouched() {
        val row = "<tr><td>A</td><td>B</td><td>C</td></tr>"
        val title = """<tr><th colspan="3">标题</th></tr>"""
        for (rows in listOf(
            title, row + "<tr><td>missing</td></tr>",
            row + """<tr><td colspan="2">short</td></tr>""",
            row + """<tr><td colspan="4">wide</td></tr>""",
            row + """<tr><td colspan="2">partial</td><td>C</td></tr>""",
            row + """<tr><td colspan="3" rowspan="2">vertical</td></tr>""",
            title + row + "<tr><td>A</td><td>B</td></tr>"
        )) {
            val body = Jsoup.parse("<table>$rows</table>").body()
            val original = body.outerHtml()
            assertEquals(emptyList<String>(), LocalBookTable.preserve(body.select("table")))
            assertEquals(original, body.outerHtml())
        }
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
        val body = Jsoup.parse(
            """<table><tr><th colspan="2">X &amp; Y</th></tr><tr><td>A &amp; B</td><td>C</td></tr></table>"""
        ).body()
        val source = LocalBookTable.preserve(body.select("table"), keepEntities = true)
        assertEquals(listOf("┃X &amp; Y┃", "│A &amp; B│C│"), source)
        assertEquals(source, HtmlFormatter.formatKeepImg(body.outerHtml()).trimEnd().lines().map { it.trim() })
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
