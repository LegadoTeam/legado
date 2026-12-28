package io.legado.app.service

import io.legado.app.ui.book.read.paragraph.ParagraphItem
import io.legado.app.ui.book.read.paragraph.ParagraphPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 回归：段落朗读模式下拖动沉浸页进度条，第一段必须是被拖动的那一段，
 * 而不是沿用拖动前的旧游标；未指定位置时也不能从页首重读。
 */
class ParagraphSeekPositionTest {

    @Test
    fun explicitPageAndOffsetResolveToChapterPosition() {
        assertEquals(
            1200,
            resolveParagraphPlaybackPosition(
                pageStartPosition = 1000,
                pageIndex = 3,
                startPos = 200,
                currentPageIndex = 3,
                currentPosition = 42,
            )
        )
    }

    @Test
    fun explicitPageChangeResolvesToChapterPosition() {
        assertEquals(
            4000,
            resolveParagraphPlaybackPosition(
                pageStartPosition = 4000,
                pageIndex = 7,
                startPos = 0,
                currentPageIndex = 3,
                currentPosition = 42,
            )
        )
    }

    @Test
    fun unspecifiedPositionKeepsCurrentCursor() {
        // 通知栏恢复播放这类调用不带页码/偏移，不能退化成从页首朗读
        assertEquals(
            42,
            resolveParagraphPlaybackPosition(
                pageStartPosition = 1000,
                pageIndex = 3,
                startPos = 0,
                currentPageIndex = 3,
                currentPosition = 42,
            )
        )
    }

    @Test
    fun missingPageStartFallsBackToCurrentCursor() {
        assertEquals(
            42,
            resolveParagraphPlaybackPosition(
                pageStartPosition = null,
                pageIndex = 8,
                startPos = 10,
                currentPageIndex = 3,
                currentPosition = 42,
            )
        )
    }

    @Test
    fun negativeOffsetIsClamped() {
        assertEquals(
            0,
            resolveParagraphPlaybackPosition(
                pageStartPosition = 0,
                pageIndex = 1,
                startPos = -30,
                currentPageIndex = 0,
                currentPosition = 900,
            )
        )
    }

    @Test
    fun draggedParagraphBecomesTheFirstPlayedItem() {
        val items = listOf(
            ParagraphItem(id = "p0", text = "第一段文字", chapterPosition = 0),
            ParagraphItem(id = "p1", text = "第二段文字", chapterPosition = 6),
            ParagraphItem(id = "p2", text = "第三段文字", chapterPosition = 12),
        )
        val dragged = items[2]

        val resolved = ParagraphPosition.findItemIndex(items, dragged.chapterPosition)

        assertEquals(2, resolved)
        assertEquals("p2", items[resolved].id)
    }

    @Test
    fun paragraphModeSeekUsesParagraphPositionDirectly() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt"
        ).readText()
        val seek = activity.substringAfter("private fun seekToParagraphIndex(index: Int)")
            .substringBefore("private val clearLyricSnap")

        assertTrue(seek.contains("if (AppConfig.paragraphReadMode)"))
        assertTrue(seek.contains("ReadAloud.playParagraph(this, position)"))
        // 段落模式下不能再去算页码/页内偏移，那条路径会沿用旧游标
        val paragraphBranch = seek.substringAfter("if (AppConfig.paragraphReadMode)")
            .substringBefore("val pageIndex")
        assertTrue(!paragraphBranch.contains("getPageIndexByCharIndex"))
    }

    @Test
    fun serviceTranslatesPageOffsetToParagraphPosition() {
        val source = projectFile(
            "src/main/java/io/legado/app/service/BaseReadAloudService.kt"
        ).readText()
        val newReadAloud = source.substringAfter("private fun newReadAloud(")
            .substringBefore("abstract fun upSpeechRate")

        assertTrue(newReadAloud.contains("resolveParagraphPlaybackPosition("))
        assertTrue(newReadAloud.contains("pageStartPosition = ReadBook.curTextChapter?.getReadLength(pageIndex)"))
        assertTrue(newReadAloud.contains("currentPageIndex = ReadBook.durPageIndex"))
        assertTrue(newReadAloud.contains("currentPosition = ReadBook.durChapterPos"))
        // 旧实现直接传 durChapterPos，段落模式会忽略页码与页内偏移
        assertTrue(!newReadAloud.contains("newParagraphReadAloud(play, ReadBook.durChapterPos, null)"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
