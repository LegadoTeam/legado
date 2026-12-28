package io.legado.app.service

import io.legado.app.model.AudioPlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 回归：沉浸听书的播放模式在非末章也要生效，随机模式不能退化成顺序播放。
 */
class ImmersiveAutoAdvanceChapterTest {

    @Test
    fun sequentialModeFallsBackToDefaultNextChapter() {
        assertNull(
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.LIST_END_STOP,
                currentIndex = 2,
                chapterCount = 10,
            )
        )
        assertNull(resolveImmersiveAutoAdvanceChapter(playMode = null, currentIndex = 2, chapterCount = 10))
    }

    @Test
    fun singleLoopRepeatsCurrentChapter() {
        assertEquals(
            4,
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.SINGLE_LOOP,
                currentIndex = 4,
                chapterCount = 10,
            )
        )
    }

    @Test
    fun listLoopWrapsOnlyAtTheLastChapter() {
        assertNull(
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.LIST_LOOP,
                currentIndex = 8,
                chapterCount = 10,
            )
        )
        assertEquals(
            0,
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.LIST_LOOP,
                currentIndex = 9,
                chapterCount = 10,
            )
        )
    }

    @Test
    fun randomModePicksChapterBeforeTheLastChapter() {
        // 非末章结束：仍按随机选章，不能只走到顺序播放
        assertEquals(
            7,
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.RANDOM,
                currentIndex = 2,
                chapterCount = 10,
            ) { 7 }
        )
    }

    @Test
    fun randomModeNeverRepeatsCurrentChapter() {
        assertEquals(
            3,
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.RANDOM,
                currentIndex = 2,
                chapterCount = 10,
            ) { 2 }
        )
        // 末章抽回自己时同样要换一章，而不是停在原地
        assertEquals(
            0,
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.RANDOM,
                currentIndex = 9,
                chapterCount = 10,
            ) { 9 }
        )
        assertEquals(
            5,
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.RANDOM,
                currentIndex = 4,
                chapterCount = 10,
            ) { 99 }
        )
    }

    @Test
    fun singleChapterRandomModeStopsInsteadOfRepeating() {
        assertNull(
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.RANDOM,
                currentIndex = 0,
                chapterCount = 1,
            ) { 0 }
        )
    }

    @Test
    fun emptyChapterListHasNoTarget() {
        assertNull(
            resolveImmersiveAutoAdvanceChapter(
                playMode = AudioPlay.PlayMode.LIST_LOOP,
                currentIndex = 0,
                chapterCount = 0,
            )
        )
    }

    @Test
    fun serviceUsesPlayModePolicyForImmersiveAutoAdvance() {
        val source = projectFile(
            "src/main/java/io/legado/app/service/BaseReadAloudService.kt"
        ).readText()
        val nextChapter = source.substringAfter("open fun nextChapter(auto: Boolean = false)")
            .substringBefore("private fun speechChapterIndex()")

        assertTrue(nextChapter.contains("resolveImmersiveAutoAdvanceChapter("))
        assertTrue(nextChapter.contains("playMode = ImmersiveListenState.playMode"))
        assertTrue(nextChapter.contains("if (chapterCount > 0 && target != null)"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
