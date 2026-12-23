package io.legado.app.service

import io.legado.app.model.ReadAloudManualPagePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CrossPageAloudHighlightRegressionTest {

    @Test
    fun `whole natural paragraph is highlighted even when speech is split at punctuation`() {
        val activity = projectFile("src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt")
        val chapter = projectFile("src/main/java/io/legado/app/ui/book/read/page/entities/TextChapter.kt")
        val highlight = activity.substringAfter("private fun updateCrossPageAloudHighlight()")
            .substringBefore("private fun restoreAloudFollowOnVisiblePage")

        // Highlight follows natural paragraphs, never the punctuation-based speech units.
        assertTrue(highlight.contains("chapter.upParagraphAloudSpan(chapterStart)"))
        assertFalse(highlight.contains("upPageAloudSpan"))
        assertTrue(chapter.contains("val paragraphs = getParagraphs(false)"))
        assertTrue(chapter.contains("paragraph.firstLine.textPage !== paragraph.lastLine.textPage"))
    }

    @Test
    fun `speech driven page turn neither interrupts speech nor restarts from new page`() {
        val tts = projectFile("src/main/java/io/legado/app/service/TTSReadAloudService.kt")
        val pageMove = tts.substringAfter("private fun moveToSpeechPage(position: Int)")
            .substringBefore("private fun utterancePosition")

        assertTrue(pageMove.contains("ReadBook.moveToNextPage(syncReadAloudFollow = true)"))
        assertTrue(pageMove.contains("pendingSpeechPageMoves(ReadBook.durPageIndex, targetPageIndex)"))
        assertTrue(pageMove.contains("!ReadAloud.followReadAloudPosition"))
        assertTrue(pageMove.contains("speech.chapter.bookUrl != visible.chapter.bookUrl"))
        assertTrue(pageMove.contains("speech.chapter.url != visible.chapter.url"))
        assertFalse(pageMove.contains("playStop()"))
        assertFalse(pageMove.contains("QUEUE_FLUSH"))
        assertFalse(
            ReadAloudManualPagePolicy.shouldRestartFromVisiblePage(
                isReadAloudRunning = true,
                speechDrivenNavigation = true,
                followManualPageTurns = false,
                followingReadAloudPosition = true,
            )
        )
    }

    private fun projectFile(pathInApp: String): String {
        return sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first { it.isFile }
            .readText()
    }
}
