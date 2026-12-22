package io.legado.app.help

import io.legado.app.data.entities.BookProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class EnhancedProgressSyncTest {
    private val local = BookProgress("book", "author", 7, 20, 300, null)

    @Test
    fun backtrackingByChapterOrPositionCanReplaceAnOlderCloudPosition() {
        val laterChapter = local.copy(durChapterIndex = 14, durChapterTime = 100)
        val laterPage = local.copy(durChapterPos = 30, durChapterTime = 100)
        for (cloud in listOf(laterChapter, laterPage)) {
            assertEquals(ProgressResult.Uploaded, progressDecision(local, cloud, 200, 300))
        }
    }

    @Test
    fun reopeningOrPausingIsNotAnEditAndAnotherDeviceMayHaveReadBackwards() {
        val olderChapter = local.copy(durChapterIndex = 2, durChapterTime = 250)
        for (pending in listOf(null, 200L, 250L, 400L)) {
            assertEquals(ProgressResult.Cloud(olderChapter), progressDecision(local, olderChapter, pending, 300))
        }
        val legacy = olderChapter.copy(durChapterTime = 0)
        assertEquals(ProgressResult.Cloud(legacy), progressDecision(local, legacy, 200, 300))
        val slowDevice = olderChapter.copy(durChapterTime = 1)
        assertEquals(ProgressResult.Cloud(slowDevice), progressDecision(local, slowDevice, 200, 300, 250))
    }

    @Test
    fun unchangedPositionDoesNotUploadAndMissingFileCanBeCreated() {
        assertEquals(ProgressResult.Unchanged, progressDecision(local, local.copy(durChapterTime = 1), 200, 300))
        assertEquals(ProgressResult.Uploaded, progressDecision(local, null, null, 300))
    }
}
