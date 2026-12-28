package io.legado.app.service

import io.legado.app.constant.AppPattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TtsPageFollowTest {

    @Test
    fun `speech page catches up without moving backward`() {
        assertEquals(0, pendingSpeechPageMoves(0, 0))
        assertEquals(1, pendingSpeechPageMoves(0, 1))
        assertEquals(2, pendingSpeechPageMoves(0, 2))
        assertEquals(0, pendingSpeechPageMoves(2, 1))
        assertEquals(0, pendingSpeechPageMoves(0, -1))
        assertEquals(0, pendingSpeechPageMoves(-1, 2))
    }

    @Test
    fun `returning to the speech page does not replay detached page turns`() {
        val follow = SpeechFollowState()
        var visible = 0
        fun onRange(page: Int) {
            if (follow.shouldSyncSpeechNavigation()) {
                visible += pendingSpeechPageMoves(visible, page)
            }
        }
        follow.detachForManualNavigation()
        onRange(2)
        assertEquals(0, visible)
        visible = 2
        follow.restoreForNewSpeechSession()
        onRange(2)
        assertEquals(2, visible)
        onRange(3)
        assertEquals(3, visible)
    }

    @Test
    fun `callbacks follow the queued paragraph after a skipped punctuation suffix`() {
        val text = "甲。\n……\n！\n乙，继续。"
        val units = splitReadAloudSpeechText(text)
        assertTrue(!units.first().text.matches(AppPattern.notReadAloudRegex))
        assertTrue(units.first().text.drop(1).matches(AppPattern.notReadAloudRegex))
        val position = text.indexOf('乙')
        val start = "Legado:7:3:2:$position:false"
        val index = requireNotNull(speechCallbackIndex(start, 0, units.size))
        assertEquals(3, index)
        assertEquals(position, units[index].chapterPosition)
        assertEquals(index, speechCallbackIndex("Legado:7:3:3:${position + 2}:true", index, units.size))
        assertNull(speechCallbackIndex("Legado:7:0:2:0:true", index, units.size))
        assertNull(speechCallbackIndex("Legado:7:4:1:20:true", index, units.size))
    }

    @Test
    fun `app log records only the first tts start and range callbacks`() {
        val service = listOf(
            File("src/main/java/io/legado/app/service/TTSReadAloudService.kt"),
            File("app/src/main/java/io/legado/app/service/TTSReadAloudService.kt")
        ).first(File::isFile).readText()

        assertTrue(service.contains("AppConfig.recordLog && !startCallbackLogged"))
        assertTrue(service.contains("AppConfig.recordLog && !rangeCallbackLogged"))
        assertTrue(service.contains("AppLog.putDebug(\"\$TAG \$msg\")"))
    }

    @Test
    fun `stale tts callbacks cannot mutate a newer playback session`() {
        val service = listOf(
            File("src/main/java/io/legado/app/service/TTSReadAloudService.kt"),
            File("app/src/main/java/io/legado/app/service/TTSReadAloudService.kt")
        ).first(File::isFile).readText()

        assertTrue(service.contains("private val playbackSessionId = AtomicLong()"))
        assertTrue(service.contains("speakCurrent("))
        assertTrue(service.contains("TextToSpeech.QUEUE_FLUSH"))
        assertTrue(service.contains("utteranceId(sessionId, index, position, last, text.length)"))
        assertTrue(service.contains("callbackHandler.post"))
        assertTrue(service.contains("if (sessionId != playbackSessionId.get()) return"))
        val posted = service.substringAfter("private fun dispatchCurrentCallback")
            .substringAfter("callbackHandler.post")
        val guard = posted.indexOf("if (sessionId != playbackSessionId.get()) return@post")
        val cursor = posted.indexOf("nowSpeak = index")
        assertTrue(guard >= 0 && posted.indexOf("speechCallbackIndex(") > guard)
        assertTrue(posted.indexOf("paragraphStartPos = 0") in (guard + 1) until cursor)
        assertTrue(posted.indexOf("block()") > cursor)
        assertTrue(
            service.substringAfter("private fun dispatchCurrentCallback")
                .contains("synchronized(this)")
        )
        assertTrue(service.contains("private fun speakCurrent("))
        assertTrue(service.contains("synchronized(this)"))
    }
}
