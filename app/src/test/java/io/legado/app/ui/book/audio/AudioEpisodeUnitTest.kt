package io.legado.app.ui.book.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AudioEpisodeUnitTest {

    @Test
    fun audioAndReadAloudKeepSeparateChineseCountUnits() {
        assertEquals("正在朗读（还剩 %d 章）", chineseString("read_aloud_timer_chapter"))
        assertEquals("正在播放（还剩 %d 集）", chineseString("playing_timer_chapter"))
        assertEquals("%d 章", chineseString("sleep_timer_chapters"))
        assertEquals("听完 %d 集", chineseString("audio_stop_chapters"))
        assertEquals("按集数", chineseString("sleep_timer_by_episode"))
        assertEquals("Chapters", defaultString("sleep_timer_by_episode"))
        assertEquals("第 %1\$d 集 · 共 %2\$d 集", chineseString("audio_chapter_progress"))
        assertEquals("Chapter %1\$d / %2\$d", defaultString("audio_chapter_progress"))
    }

    @Test
    fun audioPlayerUsesEpisodeLabelsWhileReadAloudKeepsChapterLabels() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/AudioPlayActivity.kt"
        ).readText()
        val readAloudDialog = projectFile(
            "src/main/java/io/legado/app/ui/book/read/config/ReadAloudDialog.kt"
        ).readText()
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/widget/dialog/SleepTimerDialog.kt"
        ).readText()
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/AudioPlayViewModel.kt"
        ).readText()

        assertTrue(activity.contains("R.string.audio_stop_chapters"))
        assertTrue(activity.contains("R.string.audio_chapter_progress"))
        assertTrue(activity.contains("AudioPlay.durChapterIndex + 1"))
        assertTrue(activity.contains("binding.tvChapterIndex.visible()"))
        assertTrue(activity.contains("binding.tvChapterIndex.gone()"))
        assertEquals(
            1,
            Regex("AudioPlay\\.upData\\(book, preserveProgress = true\\)")
                .findAll(viewModel).count(),
        )
        assertEquals(
            1,
            Regex("AudioPlay\\.upData\\(book, preserveProgress = false\\)")
                .findAll(viewModel).count(),
        )
        assertTrue(
            Regex(
                "SleepTimerDialog\\.newInstance\\(\\s*" +
                    "AudioPlayService\\.timeMinute,\\s*" +
                    "AudioPlayService\\.chapterToStop,\\s*" +
                    "useEpisodes = true,\\s*\\)"
            ).containsMatchIn(activity)
        )
        assertTrue(
            Regex(
                "SleepTimerDialog\\.newInstance\\(\\s*" +
                    "BaseReadAloudService\\.timeMinute,\\s*" +
                    "BaseReadAloudService\\.chapterToStop,\\s*\\)"
            ).containsMatchIn(readAloudDialog)
        )
        assertTrue(
            Regex(
                "if \\(useEpisodes\\)\\s*R\\.string\\.sleep_timer_by_episode\\s*" +
                    "else R\\.string\\.sleep_timer_by_chapter"
            ).containsMatchIn(dialog)
        )
        assertTrue(
            Regex(
                "if \\(useEpisodes\\)\\s*R\\.string\\.audio_stop_chapters\\s*" +
                    "else R\\.string\\.sleep_timer_chapters"
            ).containsMatchIn(dialog)
        )
    }

    @Test
    fun lyricPlayerWaitsForLayoutBeforeLoading() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/AudioPlayActivity.kt"
        ).readText()
        val upLyric = source.substringAfter("override fun upLyric(lyric: String?)")
            .substringBefore("override fun upLyricP(position: Int)")
        val invisible = upLyric.indexOf("lyricViewX.invisible()")
        val layout = upLyric.indexOf("lyricViewX.doOnLayout")
        val widthGuard = upLyric.indexOf("view.width <= 32.dpToPx()")
        val retry = upLyric.indexOf("view.doOnNextLayout(::loadLyricWhenWide)")
        val load = upLyric.indexOf("lyricViewX.loadLyric(lyricEntries)")
        val visible = upLyric.indexOf("lyricViewX.visible()")

        assertTrue(invisible >= 0)
        assertTrue(layout > invisible)
        assertTrue(widthGuard >= 0)
        assertTrue(retry > widthGuard)
        assertTrue(load > widthGuard)
        assertTrue(visible > load)
        assertTrue(upLyric.indexOf("upLyricP(AudioPlay.durChapterPos)") > load)
    }

    @Test
    fun lyricPlayerHidesEmptyParsedLyricsAndRejectsStaleResults() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/AudioPlayActivity.kt"
        ).readText()
        val upLyric = source.substringAfter("override fun upLyric(lyric: String?)")
            .substringBefore("override fun upLyricP(position: Int)")
        val hide = upLyric.indexOf("lyricViewX.gone()")
        val clearTimeline = upLyric.indexOf("lyricTimes = emptyList()")
        val beginSwitch = upLyric.indexOf("subtitlePager.beginChapterSwitch()")
        val blankLyric = upLyric.indexOf("if (lyric.isNullOrBlank())")
        val background = upLyric.indexOf("withContext(Default)")
        val parse = upLyric.indexOf("LyricUtil.parseLrc(arrayOf(lyric, null))")
        // 过期结果和空歌词是两条独立分支：先丢弃过期结果，再判断本章是否真的没有时间轴
        val stale = upLyric.indexOf("if (oldLyric != lyric) return@launch")
        val emptyParsed = upLyric.indexOf("if (lyricEntries.isNullOrEmpty())")
        val invisible = upLyric.indexOf("lyricViewX.invisible()")
        val layout = upLyric.indexOf("fun loadLyricWhenWide(view: View)")
        val staleLayout = upLyric.indexOf("if (oldLyric != lyric) return", layout)
        val load = upLyric.indexOf("lyricViewX.loadLyric(lyricEntries)")

        // 换章第一件事是停用旧字幕：清掉上一章时间轴、让旧行不可点，再去解析新歌词
        assertTrue(hide >= 0)
        assertTrue(clearTimeline > hide)
        assertTrue(beginSwitch > clearTimeline)
        assertTrue(blankLyric > beginSwitch)
        assertTrue(background > blankLyric)
        assertTrue(parse > background)
        assertTrue(stale > parse)
        assertTrue(emptyParsed > stale)
        assertTrue(invisible > emptyParsed)
        assertTrue(layout > invisible)
        assertTrue(staleLayout > layout)
        assertTrue(load > staleLayout)
        // 三条出口（整章无歌词、解析结果为空、解析成功）都要收尾换章状态
        assertEquals(3, upLyric.countOccurrences("subtitlePager.endChapterSwitch()"))
        assertEquals(3, upLyric.countOccurrences("subtitlePager.setSubtitles("))
        assertTrue(upLyric.contains("setLabel(\"\")"))
    }

    private fun String.countOccurrences(part: String): Int =
        windowed(part.length, 1).count { it == part }

    private fun chineseString(name: String) = stringValue("values-zh", name)

    private fun defaultString(name: String) = stringValue("values", name)

    private fun stringValue(directory: String, name: String): String {
        val document = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(projectFile("src/main/res/$directory/strings.xml"))
        return document.getElementsByTagName("string").let { nodes ->
            (0 until nodes.length)
                .map { nodes.item(it) as Element }
                .single { it.getAttribute("name") == name }
                .textContent
        }
    }

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
