package io.legado.app.ui.book.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 沉浸听书本轮修复的源码契约校验：
 * - 空队列兜底走主线程处理器按会话守卫推进，中间静音章照常往后走，仅单章循环空转才终止；
 * - 字幕映射保留原始段落下标，纯占位段剔除、标题/章首入口行保留；
 * - 停止/结束位置失效时沿用同章上次有效段，不回顶；
 * - 进度条拖动中不回写、同值不重绘；
 * - 入口行按压波纹与当前朗读位置高亮分开处理。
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
        assertTrue(noComments.contains("nextChapter(auto = true)"))
        // 仅单章循环且本章无可读内容才 stopSelf，其余照常推进
        assertTrue(noComments.contains("!shouldStopOnEmptyChapter()"))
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
    fun `empty blank chapter stops only after a full silent round`() {
        val service = readProjectFile("src/main/java/io/legado/app/service/TTSReadAloudService.kt")
        val base = readProjectFile("src/main/java/io/legado/app/service/BaseReadAloudService.kt")
        assertTrue(service.contains("private fun shouldStopOnEmptyChapter(): Boolean"))
        assertTrue(service.contains("SINGLE_LOOP) return true"))
        assertTrue(service.contains("consecutiveSilentChapters >= chapterCount"))
        assertTrue(base.contains("consecutiveSilentChapters = if (chapterHasReadableText) 0 else consecutiveSilentChapters + 1"))
    }

    @Test
    fun `subtitle rows drop pure placeholders but keep first and title entries`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        assertTrue(activity.contains("private fun buildSubtitleRows(paragraphs: List<TextParagraph>)"))
        assertTrue(activity.contains("val purePlaceholder = cleaned.isBlank() && paragraph.textLines.all {"))
        assertTrue(activity.contains("it.isImage || it.isHtml || it.isTableRow || it.isReviewTitle"))
        assertTrue(activity.contains("val keep = !purePlaceholder || index == 0 || isTitle"))
        assertTrue(activity.contains("SubtitleRow(index, cleaned, isEntry = isTitle || cleaned.isBlank())"))
    }

    @Test
    fun `progress bar ignores drag-time writes and skips identical redraw`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        assertTrue(activity.contains("if (!adjustProgress)"))
        assertTrue(activity.contains("binding.playerProgress.progress != percent"))
        assertTrue(activity.contains("binding.tvDurTime.text.toString() != percentText"))
    }

    @Test
    fun `stopped chapter keeps last valid paragraph instead of snapping to top`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        // 位置失效（停止/结束）不回退到第 0 段
        assertTrue(activity.contains("if (pos < 0) {"))
        assertTrue(activity.contains("lastValidParagraph in paragraphs.indices"))
        // 进度条、圆形、列表共用同一锚点
        assertTrue(activity.contains("val anchorRaw = when {"))
        assertTrue(activity.contains("val barAnchor = when {"))
        assertTrue(activity.contains("val percent = paragraphPercent(barAnchor)"))
        // 跳转目标段立即记为有效段，不等刷新回调
        assertTrue(activity.contains("lastValidParagraph = index"))
        // 跳转过渡期进度条/百分比独立冻结，不借歌词 snap 定时器
        assertTrue(activity.contains("private var barSeekPending = false"))
        assertTrue(activity.contains("val snapping = lyricSnapPending"))
        assertTrue(activity.contains("!snapping) lastValidParagraph = currentSpeechParagraph"))
        // 圆形歌词与完整列表共用同一锚点，停止/结束/切页后归位到上次有效段
        assertTrue(activity.contains("private var anchorParagraph = -1"))
        assertTrue(activity.contains("anchorParagraph = barAnchor"))
        // 未位移松手回显共用锚点，停止态当前段 -1 不参与百分比计算
        assertTrue(activity.contains("anchorParagraph.takeIf { it in currentParagraphs.indices }"))
    }

    @Test
    fun `subtitle pager carries entry flags and suppresses highlight when stopped`() {
        val pager = readProjectFile("src/main/java/io/legado/app/ui/book/audio/AudioSubtitlePager.kt")

        assertTrue(pager.contains("fun setSubtitles(newLines: List<String>, newEntryFlags: List<Boolean> = emptyList())"))
        assertTrue(pager.contains("fun setActiveIndex("))
        assertTrue(pager.contains("scrollToActive: Boolean = false,"))
        assertTrue(pager.contains("showHighlight: Boolean = true,"))
        assertTrue(pager.contains("smoothOnAutoChange: Boolean = false,"))
        assertTrue(pager.contains("entryFlags.getOrNull(position) == true"))
        // 入口/空白行不点亮高亮，但列表仍要滚动定位到该行
        assertTrue(pager.contains("val blankRow = lines[index].isBlank()"))
        assertTrue(pager.contains("scrollIfRequested(scrollToActive, smoothOnAutoChange)"))
    }

    @Test
    fun `ripple foreground and current-location highlight are split by entry row`() {
        val pager = readProjectFile("src/main/java/io/legado/app/ui/book/audio/AudioSubtitlePager.kt")

        assertTrue(pager.contains("private var entry = false"))
        assertTrue(pager.contains("foreground = if (entry) null else rippleForeground"))
        assertTrue(pager.contains("val lit = active && !entry"))
    }

    @Test
    fun `lyric entries use continuous display index and click maps back to raw`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        // 歌词条目按显示行号编码，不再用跳号的原始段下标做时间戳
        assertTrue(activity.contains("rows.forEachIndexed { display, row ->"))
        assertTrue(activity.contains("display / 60,"))
        assertTrue(activity.contains("display % 60,"))
        // 点击条目起播时经映射换回原始段下标
        assertTrue(activity.contains("val display = (time / 1000L).toInt().coerceIn(0, displayToRaw.lastIndex)"))
        assertTrue(activity.contains("val raw = displayToRaw.getOrNull(display) ?: return true"))
        // 归位统一走显示行号
        assertTrue(activity.contains("val anchorDisplay = rawToDisplay.getOrNull(current)?.takeIf { it >= 0 } ?: return"))
        // 切回封面仅归位到当前锚点，不再在 onPageChanged 里重载歌词
        assertTrue(activity.contains("lyricViewX.post { forceLyricToCurrent() }"))
        // 浮层拖拽的起点/边界/位移都按显示行号算，最后才映射回原始段算百分比
        assertTrue(activity.contains("val lastDisplay = displayToRaw.lastIndex.coerceAtLeast(0)"))
        assertTrue(activity.contains("paragraphPercent(rawDisplayIndex(dragLineIndex))"))
    }

    @Test
    fun `chapter switch after service stopped cold-starts playback instead of relying on guard`() {
        val activity = readProjectFile("src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt")

        // 上下张都先按服务是否在跑分流：在跑走原 prev/next，销毁后走冷启动 helper
        assertTrue(activity.contains("if (BaseReadAloudService.isRun)"))
        assertTrue(activity.contains("ReadAloud.nextChapter(this)"))
        assertTrue(activity.contains("ReadAloud.prevChapter(this)"))
        // 冷启动 helper：记录待播目标（书籍身份 + 章号）→ 开章 → 有效性校验通过后恢复跟随并起播
        assertTrue(activity.contains("private var pendingStartBookUrl: String? = null"))
        assertTrue(activity.contains("private var pendingStartChapter = -1"))
        assertTrue(activity.contains("private fun playChapterFromStart(targetIndex: Int)"))
        assertTrue(activity.contains("pendingStartBookUrl = ReadBook.book?.bookUrl"))
        assertTrue(activity.contains("pendingStartChapter = targetIndex"))
        assertTrue(activity.contains("ReadBook.openChapter(targetIndex, 0, navigation = true, success = {"))
        assertTrue(activity.contains("private fun startPendingSpeechIfStillValid(targetIndex: Int)"))
        // 起播前校验：页面未销毁、目标未被新切章取代、书籍身份与当前章仍是目标章
        assertTrue(activity.contains("if (isFinishing || isDestroyed) return"))
        assertTrue(activity.contains("pendingStartChapter != targetIndex"))
        assertTrue(activity.contains("pendingStartBookUrl != ReadBook.book?.bookUrl"))
        assertTrue(activity.contains("ReadBook.durChapterIndex != targetIndex"))
        assertTrue(activity.contains("ReadAloud.restoreReadAloudFollow()"))
        assertTrue(activity.contains("ReadAloud.play(this, play = true, pageIndex = 0, startPos = 0)"))
        // 预取在途被去重时，正文就绪事件兜底回到同一收口
        assertTrue(activity.contains("EventBus.TEXT_CHAPTER_READY"))
        assertTrue(activity.contains("startPendingSpeechIfStillValid(chapter.chapter.index)"))
        // 作废 helper：暂停/停止/退出/目录选章/换源/段落跳转取代原目标时清空待播
        assertTrue(activity.contains("private fun clearPendingStart()"))
        assertTrue(activity.contains("state == Status.PAUSE || state == Status.STOP"))
        // 越界点击先返回、不动待办：只有接受了有效新目标才替换待播
        assertTrue(activity.contains("if (target >= ReadBook.simulatedChapterSize) return@setOnClickListener"))
        assertTrue(activity.contains("if (target < 0) return@setOnClickListener"))
        // 同一目标的正文就绪兜底回调重入时，已发令就不再重复起播
        assertTrue(activity.contains("private var pendingStartLaunched = false"))
        assertTrue(activity.contains("if (pendingStartLaunched) return"))
        assertTrue(activity.contains("pendingStartLaunched = true"))
    }

    private fun readProjectFile(pathInApp: String): String {
        val candidates = listOf(File(pathInApp), File("app/$pathInApp"))
        return candidates.first { it.isFile }.readText()
    }
}
