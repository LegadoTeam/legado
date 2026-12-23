package io.legado.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 换源回归：暂停时换源不能变成自动续播，旧书的发声任务必须先作废，
 * 重建后的服务必须真的停在暂停状态，首次点击播放才走播放。
 */
class SourceChangePlaybackTest {

    @Test
    fun stoppedServiceIsNotRestartedAfterSourceChange() {
        assertEquals(
            SourceChangeResume.None,
            resolveSourceChangeResume(isRun = false, isPlaying = false)
        )
    }

    @Test
    fun pausedServiceKeepsPauseStateAfterSourceChange() {
        // 暂停时服务仍在运行(isRun=true, pause=true)，不能按 isRun 直接续播
        assertEquals(
            SourceChangeResume.Pause,
            resolveSourceChangeResume(isRun = true, isPlaying = false)
        )
    }

    @Test
    fun playingServiceResumesAfterSourceChange() {
        assertEquals(
            SourceChangeResume.Play,
            resolveSourceChangeResume(isRun = true, isPlaying = true)
        )
    }

    @Test
    fun repeatedSourceChangesKeepTheOriginalPlayState() {
        var resume = resolveSourceChangeResume(isRun = true, isPlaying = true)
        repeat(3) {
            assertEquals(SourceChangeResume.Play, resume)
            resume = resolveSourceChangeResume(isRun = true, isPlaying = true)
        }
        resume = resolveSourceChangeResume(isRun = true, isPlaying = false)
        repeat(3) {
            assertEquals(SourceChangeResume.Pause, resume)
            resume = resolveSourceChangeResume(isRun = true, isPlaying = false)
        }
    }

    @Test
    fun pausedResumeMapsToPreparedButSilentPlayback() {
        // play=false 只重建游标，服务必须报告暂停，首次点击播放才不会变成暂停
        val resume = resolveSourceChangeResume(isRun = true, isPlaying = false)

        assertFalse(resume == SourceChangeResume.Play)
        assertTrue(resume == SourceChangeResume.Pause)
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
        assertTrue(changeTo.contains("play = resume == SourceChangeResume.Play"))
        assertFalse(changeTo.contains("play = true"))
        assertTrue(changeTo.contains("if (resume != SourceChangeResume.None)"))
        // 旧队列在新书内容重建之前就作废
        assertTrue(changeTo.indexOf("ReadAloud.stop(this)") < changeTo.indexOf("ReadBook.loadContent"))
    }

    @Test
    fun preparedButSilentPlaybackReportsPausedState() {
        val source = projectFile(
            "src/main/java/io/legado/app/service/BaseReadAloudService.kt"
        ).readText()
        val newReadAloud = source.substringAfter("private fun newReadAloud(")
            .substringBefore("abstract fun upSpeechRate")
        val prepare = source.substringAfter("private fun preparePausedPlayback()")
            .substringBefore("abstract fun playStop()")

        // play=false 不能再只标记 pageChanged
        assertTrue(newReadAloud.contains("if (play) play() else preparePausedPlayback()"))
        assertTrue(prepare.contains("pause = true"))
        assertTrue(prepare.contains("PlaybackStateCompat.STATE_PAUSED"))
        assertTrue(prepare.contains("postEvent(EventBus.ALOUD_STATE, Status.PAUSE)"))
        assertTrue(prepare.contains("pageChanged = true"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
