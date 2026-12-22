package io.legado.app.ui.book.read.page.entities

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.data.entities.BookChapter
import io.legado.app.ui.book.read.page.entities.column.TextColumn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadAloudCrossPageHighlightTest {
    private fun page() = TextPage(index = 1, text = "后半段\n下一段", title = "").apply {
        addLine(TextLine(text = "后半段", paragraphNum = 1, chapterPosition = 3, isParagraphEnd = true))
        addLine(TextLine(text = "下一段", paragraphNum = 2, chapterPosition = 7,
            pagePosition = 4, isParagraphEnd = true))
    }

    private fun chapter(vararg pages: TextPage): TextChapter {
        val chapter = TextChapter(BookChapter(), 0, "", 1, false, false, false, null)
        // Populate the same page collection that the layout normally produces.
        val field = TextChapter::class.java.getDeclaredField("textPages").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(chapter) as MutableList<TextPage>).addAll(pages.toList())
        chapter.isCompleted = true
        return chapter
    }

    @Test
    fun paragraphStartingOnPreviousPageHighlightsItsContinuationOnly() {
        val page = page()
        page.upPageAloudSpan(-3, 3)
        assertTrue(page.lines[0].isReadAloud)
        assertFalse(page.lines[1].isReadAloud)
        assertTrue(page.hasReadAloudSpan)
    }

    @Test
    fun movingToNextParagraphClearsThePreviousHighlight() {
        val page = page()
        page.upPageAloudSpan(-3, 3)
        page.upPageAloudSpan(4)
        assertEquals(listOf(false, true), page.lines.map { it.isReadAloud })
        page.removePageAloudSpan()
        assertEquals(listOf(false, false), page.lines.map { it.isReadAloud })
        assertFalse(page.hasReadAloudSpan)
    }

    @Test
    fun pagesAfterTheParagraphAreNotHighlighted() {
        val page = page()
        page.upPageAloudSpan(4)
        page.upPageAloudSpan(-1)
        assertFalse(page.hasReadAloudSpan)
        page.upPageAloudSpan(-4, 3)
        assertFalse(page.hasReadAloudSpan)
        page.upPageAloudSpan(-3, 0)
        assertFalse(page.hasReadAloudSpan)
        page.upPageAloudSpan(4, 4)
        assertFalse(page.hasReadAloudSpan)
        page.upPageAloudSpan(4)
        page.upPageAloudSpan(page.text.length)
        assertFalse(page.hasReadAloudSpan)
        page.upPageAloudSpan(-10, -2)
        assertEquals(listOf(false, false), page.lines.map { it.isReadAloud })
        assertFalse(page.hasReadAloudSpan)
    }

    @Test
    fun paragraphMayContinueThroughAnEntirePage() {
        val page = TextPage(index = 1, text = "中间页", title = "").apply {
            addLine(TextLine(text = "中间页", paragraphNum = 1, chapterPosition = 3))
        }
        page.upPageAloudSpan(-3, 10)
        assertTrue(page.lines.single().isReadAloud)
    }

    @Test
    fun speechPositionHighlightsWholeParagraphOnBothPagesAndClearsOldPages() {
        val first = TextPage(text = "前半段", title = "").apply {
            addLine(TextLine(text = "前半段", paragraphNum = 1, chapterPosition = 0))
        }
        val second = page()
        val chapter = chapter(first, second)
        val changed = mutableListOf<Int>()
        chapter.upParagraphAloudSpan(4) { changed.add(it.index) }
        assertEquals(listOf(0, 1), changed)
        assertTrue(first.lines.single().isReadAloud)
        assertEquals(listOf(true, false), second.lines.map { it.isReadAloud })
        chapter.upParagraphAloudSpan(1) { error("Same paragraph must not redraw") }
        first.removePageAloudSpan()
        changed.clear()
        chapter.upParagraphAloudSpan(2) { changed.add(it.index) }
        assertEquals(listOf(0), changed)
        chapter.upParagraphAloudSpan(8)
        assertFalse(first.hasReadAloudSpan)
        assertEquals(listOf(false, true), second.lines.map { it.isReadAloud })
        chapter.upParagraphAloudSpan(-1)
        assertFalse(second.hasReadAloudSpan)
    }

    @Test
    fun htmlParagraphAtPreviousEndAndUtf16SelectionUseHalfOpenRanges() {
        val glyphs = listOf("甲", "😀", "乙").map { TextColumn(0f, 1f, it) }
        val page = TextPage(text = "题\n甲😀乙", title = "").apply {
            addLine(TextLine(text = "题\n", paragraphNum = 1, isHtml = true, isParagraphEnd = true))
            addLine(TextLine(text = "甲😀乙", paragraphNum = 2, isHtml = true, chapterPosition = 2,
                pagePosition = 2, isParagraphEnd = true).apply { glyphs.forEach(::addColumn) })
        }
        val chapter = chapter(page)
        chapter.upParagraphAloudSpan(2)
        assertEquals(listOf(false, true), page.lines.map { it.isReadAloud })
        assertTrue(glyphs.all { it.isReadAloud })
        chapter.upParagraphAloudSpan(5)
        assertEquals(listOf(false, false, true), glyphs.map { it.isReadAloud })
        assertTrue(page.upPageAloudSpan(3, 5))
        assertEquals(listOf(false, true, false), glyphs.map { it.isReadAloud })
        assertFalse(page.upPageAloudSpan(3, 5))
        page.upPageAloudSpan(2, 3)
        assertEquals(listOf(true, false, false), glyphs.map { it.isReadAloud })
        chapter.upParagraphAloudSpan(page.text.length)
        assertFalse(page.hasReadAloudSpan)
        assertTrue(glyphs.none { it.isReadAloud })
    }
}
