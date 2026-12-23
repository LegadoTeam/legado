package io.legado.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudSpeechUnitsTest {

    @Test
    fun `cross page word stays in first unit until next punctuation`() {
        val text = "他在养老院里住了很久，后来搬走了。"
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 3, 100),
            pageSplit = false,
            smartCrossPageSplit = true,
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
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 5, 100),
            pageSplit = false,
            smartCrossPageSplit = true,
        )
        assertEquals(2, units.size)
        assertEquals("他说完了。" to 0, units[0].text to units[0].chapterPosition)
        assertEquals("接下来继续读下去，没有停顿。" to 5, units[1].text to units[1].chapterPosition)
    }

    @Test
    fun `paragraph without punctuation is not split mid word`() {
        val text = "他在养老院长大的"
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 3, 100),
            pageSplit = false,
            smartCrossPageSplit = true,
        )
        assertEquals(1, units.size)
        assertEquals(text to 0, units[0].text to units[0].chapterPosition)
    }

    @Test
    fun `decimal dot is not mistaken for a sentence boundary`() {
        val text = "价格是3.14元，很便宜。"
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 4, 100),
            pageSplit = false,
            smartCrossPageSplit = true,
        )
        assertEquals(2, units.size)
        assertEquals("价格是3.14元，", units[0].text)
        assertEquals("很便宜。", units[1].text)
    }

    @Test
    fun `ellipsis is kept together as one boundary`() {
        val text = "等他回来……然后就出发了。"
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 4, 100),
            pageSplit = false,
            smartCrossPageSplit = true,
        )
        assertEquals(2, units.size)
        assertEquals("等他回来……", units[0].text)
        assertEquals("然后就出发了。", units[1].text)
    }

    @Test
    fun `natural paragraphs keep their chapter offsets`() {
        val text = "第一段内容。\n第二段跨页，继续。\n第三段结束。"
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 4, 100),
            pageSplit = false,
            smartCrossPageSplit = false,
        )
        assertEquals(3, units.size)
        assertEquals("第一段内容。" to 0, units[0].text to units[0].chapterPosition)
        assertEquals("第二段跨页，继续。" to 7, units[1].text to units[1].chapterPosition)
        assertEquals("第三段结束。" to 17, units[2].text to units[2].chapterPosition)
    }

    @Test
    fun `page split keeps legacy per page segmentation`() {
        val text = "第一页内容\n第二页内容\n"
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 6),
            pageSplit = true,
            smartCrossPageSplit = false,
        )
        assertEquals(2, units.size)
        assertEquals("第一页内容" to 0, units[0].text to units[0].chapterPosition)
        assertEquals("第二页内容" to 6, units[1].text to units[1].chapterPosition)
    }

    @Test
    fun `multiple page crossings inside one paragraph each turn at punctuation`() {
        val text = "他住进养老院，每天散步，后来搬去了别处。"
        // Page 1 ends after 养, page 2 ends after 每天散
        val units = splitReadAloudSpeechText(
            text = text,
            pageStarts = listOf(0, 3, 10, 100),
            pageSplit = false,
            smartCrossPageSplit = true,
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
}
