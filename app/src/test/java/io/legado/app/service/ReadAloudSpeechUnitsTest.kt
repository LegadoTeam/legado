package io.legado.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudSpeechUnitsTest {

    private fun systemChunks(
        text: String,
        pageStarts: List<Int>,
        limit: Int = 4000,
        mode: SystemSpeechPunctuation = SystemSpeechPunctuation.AUTO,
    ) = buildList {
        for (unit in splitReadAloudSpeechText(text)) {
            var start = 0
            while (start < unit.text.length) {
                val end = unit.systemSpeechChunkEnd(start, limit, pageStarts, mode)
                assertTrue(end > start && end - start <= limit)
                add(ReadAloudSpeechUnit(unit.text.substring(start, end), unit.chapterPosition + start))
                start = end
            }
        }
    }

    @Test
    fun `explicit modes keep numbers titles and quoted punctuation together`() {
        val first = "\"Dr. Lin paid 1,234.56 at example.com?!\""
        val second = " He waited, e.g. until noon..."
        val third = "她说，明天见。”"
        val text = first + second + third
        val sentence = systemChunks(text, emptyList(), mode = SystemSpeechPunctuation.SENTENCE)
        val comma = systemChunks(text, emptyList(), mode = SystemSpeechPunctuation.COMMA)
        assertEquals(listOf(first, second, third), sentence.map { it.text })
        assertEquals(
            listOf(first, " He waited,", " e.g. until noon...", "她说，", "明天见。”"),
            comma.map { it.text },
        )
        assertEquals(text, comma.joinToString("") { it.text })
        sentence.zipWithNext().forEach { (left, right) ->
            assertEquals(left.chapterPosition + left.text.length, right.chapterPosition)
        }
        assertEquals(listOf(text), systemChunks(text, emptyList()).map { it.text })
        val trailing = "第一句。后一段，  \uFFFC"
        assertEquals(listOf("第一句。", "后一段，  \uFFFC"),
            systemChunks(trailing, emptyList(), mode = SystemSpeechPunctuation.COMMA).map { it.text })
        assertEquals(SystemSpeechPunctuation.AUTO, SystemSpeechPunctuation.fromPreference(null))
        assertEquals(SystemSpeechPunctuation.AUTO, SystemSpeechPunctuation.fromPreference("unknown"))
    }

    @Test
    fun `configured chunks resume at the exact offset and respect the engine limit`() {
        val unit = ReadAloudSpeechUnit("上次。？！\uFFFC后来，继续。", 37)
        val start = unit.text.indexOf('。')
        val end = unit.systemSpeechChunkEnd(start, 4000, listOf(0, 39), SystemSpeechPunctuation.COMMA)
        assertEquals("。？！\uFFFC后来，", unit.text.substring(start, end))
        assertEquals(unit.chapterPosition + unit.text.indexOf('继'), unit.chapterPosition + end)

        val text = "甲".repeat(6) + "😀乙，丙。"
        val chunks = systemChunks(text, emptyList(), limit = 7, mode = SystemSpeechPunctuation.COMMA)
        assertEquals(listOf("甲".repeat(6), "😀乙，", "丙。"), chunks.map { it.text })
        assertEquals(listOf(0, 6, 10), chunks.map { it.chapterPosition })
        assertEquals(listOf("Value .75 is valid.", " Done."), systemChunks(
            "Value .75 is valid. Done.", emptyList(), mode = SystemSpeechPunctuation.SENTENCE,
        ).map { it.text })
        assertEquals(listOf("共１，２３４．５６元，", "继续。"), systemChunks(
            "共１，２３４．５６元，继续。", emptyList(), mode = SystemSpeechPunctuation.COMMA,
        ).map { it.text })
    }

    @Test
    fun `whole paragraphs keep multi-voice context across pages and stop at newlines`() {
        val mode = SystemSpeechPunctuation.fromPreference("paragraph")
        assertEquals(SystemSpeechPunctuation.PARAGRAPH, mode)
        val quote = "“First sentence. Second sentence.” Narration (a note. More detail)."
        val next = "Next paragraph."
        val pages = listOf(0, quote.indexOf("sentence"), quote.indexOf("note"))
        val text = "$quote\n$next"
        assertTrue(systemChunks(text, pages).size > 2)
        assertEquals(
            listOf(ReadAloudSpeechUnit(quote, 0), ReadAloudSpeechUnit(next, quote.length + 1)),
            systemChunks(text, pages, mode = mode)
        )
        val unit = ReadAloudSpeechUnit(quote, 0)
        val start = quote.indexOf("Second")
        assertEquals(quote.length, unit.systemSpeechChunkEnd(start, 4000, pages, mode))
    }

    @Test
    fun `whole paragraphs still respect the engine limit without breaking surrogate pairs`() {
        val chunks = systemChunks(
            "甲".repeat(6) + "😀乙，丙。", listOf(0, 2, 8), limit = 7,
            mode = SystemSpeechPunctuation.PARAGRAPH
        )
        assertEquals(listOf("甲".repeat(6), "😀乙，丙。"), chunks.map { it.text })
        assertEquals(listOf(0, 6), chunks.map { it.chapterPosition })
    }

    @Test
    fun `cross page word stays in first unit until next punctuation`() {
        val text = "他在养老院里住了很久，后来搬走了。"
        val units = systemChunks(
            text = text,
            pageStarts = listOf(0, 3, 100),
        )
        assertEquals(2, units.size)
        assertEquals("他在养老院里住了很久，" to 0, units[0].text to units[0].chapterPosition)
        assertEquals("后来搬走了。" to 11, units[1].text to units[1].chapterPosition)
        assertTrue(units[0].text.contains("养老院"))
        assertEquals(text, units.joinToString("") { it.text })
    }

    @Test
    fun `punctuation at end of previous page cuts right at page boundary`() {
        val text = "他说完了。接下来继续读下去，没有停顿。"
        val units = systemChunks(
            text = text,
            pageStarts = listOf(0, 5, 100),
        )
        assertEquals(2, units.size)
        assertEquals("他说完了。" to 0, units[0].text to units[0].chapterPosition)
        assertEquals("接下来继续读下去，没有停顿。" to 5, units[1].text to units[1].chapterPosition)
    }

    @Test
    fun `paragraph without punctuation is not split mid word`() {
        val text = "他在养老院长大的"
        val units = systemChunks(
            text = text,
            pageStarts = listOf(0, 3, 100),
        )
        assertEquals(1, units.size)
        assertEquals(text to 0, units[0].text to units[0].chapterPosition)
    }

    @Test
    fun `decimal dot is not mistaken for a sentence boundary`() {
        val text = "价格是3.14元，很便宜。"
        val units = systemChunks(
            text = text,
            pageStarts = listOf(0, 4, 100),
        )
        assertEquals(2, units.size)
        assertEquals("价格是3.14元，", units[0].text)
        assertEquals("很便宜。", units[1].text)
    }

    @Test
    fun `ellipsis is kept together as one boundary`() {
        val text = "等他回来……然后就出发了。"
        val units = systemChunks(
            text = text,
            pageStarts = listOf(0, 4, 100),
        )
        assertEquals(2, units.size)
        assertEquals("等他回来……", units[0].text)
        assertEquals("然后就出发了。", units[1].text)
    }

    @Test
    fun `natural paragraphs keep their chapter offsets`() {
        val text = "第一段内容。\n第二段跨页，继续。\n第三段结束。"
        val units = splitReadAloudSpeechText(text)
        assertEquals(3, units.size)
        assertEquals("第一段内容。" to 0, units[0].text to units[0].chapterPosition)
        assertEquals("第二段跨页，继续。" to 7, units[1].text to units[1].chapterPosition)
        assertEquals("第三段结束。" to 17, units[2].text to units[2].chapterPosition)
    }

    @Test
    fun `page split keeps legacy per page segmentation`() {
        val text = "第一页内容\n第二页内容\n"
        val units = splitReadAloudSpeechText(text, listOf(0, 6))
        assertEquals(2, units.size)
        assertEquals("第一页内容" to 0, units[0].text to units[0].chapterPosition)
        assertEquals("第二页内容" to 6, units[1].text to units[1].chapterPosition)
    }

    @Test
    fun `multiple page crossings inside one paragraph each turn at punctuation`() {
        val text = "他住进养老院，每天散步，后来搬去了别处。"
        // Page 1 ends after 养, page 2 ends after 每天散
        val units = systemChunks(
            text = text,
            pageStarts = listOf(0, 3, 10, 100),
        )
        assertEquals(3, units.size)
        assertEquals("他住进养老院，", units[0].text)
        assertEquals("每天散步，", units[1].text)
        assertEquals("后来搬去了别处。", units[2].text)
        assertEquals(text, units.joinToString("") { it.text })
        assertEquals(0, units[0].chapterPosition)
        assertEquals("他住进养老院，".length, units[1].chapterPosition)
        assertEquals("他住进养老院，每天散步，".length, units[2].chapterPosition)
    }

    @Test
    fun lineBreaksSelectTheNextRealParagraph() {
        val text = "\n第一段\n\n第二段\n第三段\n第四段"
        val units = splitReadAloudSpeechText(text)
        assertEquals(0, units.speechUnitIndexAt(0))
        for (offset in text.indexOf('\n', 1)..text.indexOf("第二段")) {
            val unit = units[units.speechUnitIndexAt(offset)]
            assertEquals("第二段", unit.text)
            assertEquals(text.indexOf("第二段"), unit.chapterPosition)
        }
        assertEquals(2, units.speechUnitIndexAt(text.indexOf("第三段") + 1))
    }

    @Test
    fun numericSeparatorsAtTheEndOfAPageStayInsideTheNumber() {
        val text = "共计1,234.56元，明天付。"
        for (boundary in listOf(text.indexOf(',') + 1, text.indexOf('.') + 1)) {
            assertEquals(listOf("共计1,234.56元，", "明天付。"),
                systemChunks(text, listOf(0, boundary)).map { it.text })
        }
    }

    @Test
    fun ellipsisAndClosingQuoteStayTogetherAcrossEveryPageBoundary() {
        for (ellipsis in listOf("……", "...")) {
            val first = "他说：“等等$ellipsis”"
            val text = first + "然后出发。"
            for (boundary in first.indexOf(ellipsis)..first.length) {
                val calls = systemChunks(text, listOf(0, boundary))
                assertEquals(listOf(first, "然后出发。"), calls.map { it.text })
                assertEquals(first.length, calls.last().chapterPosition)
            }
        }
    }

    @Test
    fun pageSplitsKeepAdjacentOffsetsButBlankLinesStillOccupySpace() {
        val text = "甲乙丙丁\n\n戊己"
        val pages = splitReadAloudSpeechText(text, listOf(0, 2, 6))
        assertEquals(listOf("甲乙", "丙丁", "戊己"), pages.map { it.text })
        assertEquals(listOf(0, 2, 6), pages.map { it.chapterPosition })
        assertEquals(1, pages.speechUnitIndexAt(2))
        assertEquals(2, pages.speechUnitIndexAt(4))
    }

    @Test
    fun httpKeepsNaturalParagraphsAndDoesNotPrefetchATruncatedTail() {
        val first = "他在养老院，住了很久。"
        val second = "新的旅程。"
        val text = "$first\n\n$second"
        val shared = splitReadAloudSpeechText(text)
        assertEquals(listOf(first, second), shared.map { it.text })
        assertEquals(shared.map { it.text }, httpPrefetchTexts(text, includeTail = true))
        assertEquals(listOf(first), httpPrefetchTexts(text.dropLast(2), includeTail = false))
        assertTrue(httpPrefetchTexts(first.take(4), includeTail = false).isEmpty())
        assertEquals(3, systemChunks(text, listOf(0, 3)).size)
        assertEquals(text.indexOf(second), shared.last().chapterPosition)
    }

    @Test
    fun longParagraphsObeyTheEngineLimitAndPreserveOffsetsAfterAPageTurn() {
        val text = "开头。\n" + "甲".repeat(3999) + "😀" + "乙".repeat(3500) + "，继续。"
        val calls = systemChunks(text, listOf(0, 50, 5000))
        assertEquals(listOf(0, 4, 4003, text.indexOf('继')), calls.map { it.chapterPosition })
        assertEquals(text.replace("\n", ""), calls.joinToString("") { it.text })
    }
}
