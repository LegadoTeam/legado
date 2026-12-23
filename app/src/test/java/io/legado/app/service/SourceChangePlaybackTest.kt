package io.legado.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 换源回归：暂停时换源不能变成自动续播，旧书的发声任务必须先作废。
 */
class SourceChangePlaybackTest {

    @Test
    fun stoppedServiceIsNotRestartedAfterSourceChange() {
        assertNull(resolveSourceChangePlayback(isRun = false, isPlaying = false))
    }

    @Test
    fun pausedServiceKeepsPauseStateAfterSourceChange() {
        // 暂停时服务仍在运行(isRun=true, pause=true)，不能按 isRun 直接续播
        val playback = resolveSourceChangePlayback(isRun = true, isPlaying = false)

        assertNotNull(playback)
        assertFalse(playback!!.play)
    }

    @Test
    fun playingServiceResumesAfterSourceChange() {
        val playback = resolveSourceChangePlayback(isRun = true, isPlaying = true)

        assertNotNull(playback)
        assertTrue(playback!!.play)
    }

    @Test
    fun immersiveChangeToDropsOldQueueBeforeRebuildingAndKeepsPlayState() {
        val changeTo = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt"
        ).readText()
            .substringAfter("override fun changeTo(")
            .substringBefore("override fun onSleepTimerMinute")

        assertTrue(changeTo.contains("isPlaying = BaseReadAloudService.isPlay()"))
        assertTrue(changeTo.contains("ReadAloud.stop(this)"))
        assertTrue(changeTo.contains("play = it.play"))
        assertFalse(changeTo.contains("play = true"))
        // 旧队列在新书内容重建之前就作废
        assertTrue(changeTo.indexOf("ReadAloud.stop(this)") < changeTo.indexOf("ReadBook.loadContent"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
