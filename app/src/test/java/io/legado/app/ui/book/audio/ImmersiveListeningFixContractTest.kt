package io.legado.app.ui.book.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 沉浸听书本轮修复的源码契约校验：
 * - 空队列兜底走主线程处理器按会话守卫推进，不在被取消的协程里 stop/delay；
 * - 字幕映射保留原始段落下标，纯占位段剔除、标题/章首入口行保留；
 * - 进度条拖动中不回写、同值不重绘；
 * - 用户滑动字幕期间不打断手势归位。
 */
class ImmersiveListeningFixContractTest {

    @Test
    fun `empty speech queue advances chapter on handler without cancelling self coroutine`() {
        val service = readProjectFile("src/main/java/io/legado/app/service/TTSReadAloudService.kt")
        val block = service.substringAfter("if (!isAddedText && isCurrentPlayback(sessionId))")
            .substringBefore("}.onError")
        val noComments = block.lines()
            .filter { !it.trimStart().startsWith("//") }
            .joinToString("\n")

        assertTrue(block.contains("callbackHandler.post {"))
        assertTrue(noComments.contains("playStop()"))
        assertTrue(noComments.contains("if (chapterHasReadableText) nextChapter(auto = true) else stopSelf()"))
        assertFalse(noComments.contains("delay("))
    }

    @Test
    fun `chapter readability flag is computed from speech content`() {
        val base = readProjectFile("src/main/java/io/legado/app/service/BaseReadAloudService.kt")
        assertTrue(base.contains("internal var chapterHasReadableText = false"))
        assertTrue(base.contains("chapterHasReadableText = contentList.any {"))
        assertTrue(base.contains("it.isNotBlank() && !it.matches(AppPattern.notReadAloudRegex)"))
    }

    @Test
    fun `subtitle rows drop pure placeholders but keep first and title entries`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        assertTrue(activity.contains("private fun buildSubtitleRows(paragraphs: List<TextParagraph>)"))
        assertTrue(activity.contains("val purePlaceholder = cleaned.isBlank() && paragraph.textLines.all {"))
        assertTrue(activity.contains("it.isImage || it.isHtml || it.isTableRow || it.isReviewTitle"))
        assertTrue(activity.contains("val keep = !purePlaceholder || index == 0 || isTitle"))
        assertTrue(activity.contains("SubtitleRow(index, cleaned, isEntry = index == 0 || isTitle)"))
    }

    @Test
    fun `progress bar ignores drag-time writes and skips identical redraw`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        assertTrue(activity.contains("if (!adjustProgress)"))
        assertTrue(activity.contains("binding.playerProgress.progress != percent"))
        assertTrue(activity.contains("binding.tvDurTime.text.toString() != percentText"))
    }

    @Test
    fun `subtitle pager carries entry flags and suppresses highlight when stopped`() {
        val pager = readProjectFile("src/main/java/io/legado/app/ui/book/audio/AudioSubtitlePager.kt")

        assertTrue(pager.contains("fun setSubtitles(newLines: List<String>, newEntryFlags: List<Boolean> = emptyList())"))
        assertTrue(pager.contains("fun setActiveIndex(index: Int, scrollToActive: Boolean = false, showHighlight: Boolean = true)"))
        assertTrue(pager.contains("entryFlags.getOrNull(position) == true"))
    }

    @Test
    fun `cover lyric keeps user touch active until idle settle`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        assertTrue(activity.contains("lyricTouchActive = true"))
        assertTrue(activity.contains("private val settleLyricAfterTouch = Runnable"))
        assertTrue(activity.contains("else if (!lyricTouchActive)"))
    }

    private fun readProjectFile(pathInApp: String): String {
        val candidates = listOf(File(pathInApp), File("app/$pathInApp"))
        return candidates.first { it.isFile }.readText()
    }
}
