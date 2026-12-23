package io.legado.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 回归：换源后章节序号不变时，旧书的朗读进度不能写进新书。
 */
class SpeechProgressTargetTest {

    @Test
    fun sameBookSameChapterAcceptsProgress() {
        assertTrue(
            canSyncSpeechProgressToReader(
                speechBookUrl = "book:1001",
                speechChapterUrl = "chapter:1",
                speechChapterIndex = 3,
                readerBookUrl = "book:1001",
                readerChapterUrl = "chapter:1",
                readerChapterIndex = 3,
            )
        )
    }

    @Test
    fun sameChapterIndexInAnotherBookRejectsProgress() {
        // 换源后序号依旧是 3，但书已经换成另一本，旧回调必须丢弃
        assertFalse(
            canSyncSpeechProgressToReader(
                speechBookUrl = "book:1001",
                speechChapterUrl = "chapter:1",
                speechChapterIndex = 3,
                readerBookUrl = "book:2002",
                readerChapterUrl = "chapter:1",
                readerChapterIndex = 3,
            )
        )
    }

    @Test
    fun sameChapterIndexWithChangedChapterUrlRejectsProgress() {
        assertFalse(
            canSyncSpeechProgressToReader(
                speechBookUrl = "book:1001",
                speechChapterUrl = "chapter:old",
                speechChapterIndex = 3,
                readerBookUrl = "book:1001",
                readerChapterUrl = "chapter:new",
                readerChapterIndex = 3,
            )
        )
    }

    @Test
    fun differentChapterIndexRejectsProgress() {
        assertFalse(
            canSyncSpeechProgressToReader(
                speechBookUrl = "book:1001",
                speechChapterUrl = "chapter:1",
                speechChapterIndex = 2,
                readerBookUrl = "book:1001",
                readerChapterUrl = "chapter:1",
                readerChapterIndex = 3,
            )
        )
    }

    @Test
    fun missingBookIdentityRejectsProgress() {
        assertFalse(
            canSyncSpeechProgressToReader(
                speechBookUrl = "",
                speechChapterUrl = "chapter:1",
                speechChapterIndex = 3,
                readerBookUrl = "book:1001",
                readerChapterUrl = "chapter:1",
                readerChapterIndex = 3,
            )
        )
        assertFalse(
            canSyncSpeechProgressToReader(
                speechBookUrl = "book:1001",
                speechChapterUrl = "chapter:1",
                speechChapterIndex = 3,
                readerBookUrl = null,
                readerChapterUrl = "chapter:1",
                readerChapterIndex = 3,
            )
        )
    }

    @Test
    fun serviceGuardsProgressWithBookAndChapterIdentity() {
        val source = projectFile(
            "src/main/java/io/legado/app/service/BaseReadAloudService.kt"
        ).readText()
        val upTtsProgress = source.substringAfter("fun upTtsProgress(progress: Int)")
            .substringBefore("postEvent(EventBus.TTS_PROGRESS, progress)")
        val guard = source.substringAfter("private fun isProgressTargetCurrent()")
            .substringBefore("\n\n")

        assertTrue(upTtsProgress.contains("isProgressTargetCurrent()"))
        assertFalse(upTtsProgress.contains("textChapter?.chapter?.index == ReadBook.durChapterIndex"))
        assertTrue(guard.contains("canSyncSpeechProgressToReader("))
        assertTrue(guard.contains("speechBookUrl = speechChapter.bookUrl"))
        assertTrue(guard.contains("readerBookUrl = readerChapter?.bookUrl ?: ReadBook.book?.bookUrl"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
