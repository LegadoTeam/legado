package io.legado.app.ui.book.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 回归：进度条百分比与段落下标必须共用同一套换算，
 * 拖动到 50% 时选中并回显的必须是同一个段落。
 */
class ParagraphProgressPolicyTest {

    @Test
    fun fourParagraphsRoundTripThroughPercent() {
        assertEquals(25, paragraphProgressPercent(0, 4))
        assertEquals(50, paragraphProgressPercent(1, 4))
        assertEquals(75, paragraphProgressPercent(2, 4))
        assertEquals(100, paragraphProgressPercent(3, 4))

        assertEquals(0, paragraphIndexAtPercent(0, 4))
        assertEquals(0, paragraphIndexAtPercent(25, 4))
        assertEquals(1, paragraphIndexAtPercent(50, 4))
        assertEquals(2, paragraphIndexAtPercent(75, 4))
        assertEquals(3, paragraphIndexAtPercent(100, 4))
    }

    @Test
    fun threeParagraphsRoundTripThroughPercent() {
        assertEquals(33, paragraphProgressPercent(0, 3))
        assertEquals(67, paragraphProgressPercent(1, 3))
        assertEquals(100, paragraphProgressPercent(2, 3))

        assertEquals(0, paragraphIndexAtPercent(33, 3))
        assertEquals(1, paragraphIndexAtPercent(67, 3))
        assertEquals(2, paragraphIndexAtPercent(100, 3))
    }

    @Test
    fun draggedPercentAlwaysResolvesToTheParagraphItDisplays() {
        for (count in 1..130) {
            for (index in 0 until count) {
                val percent = paragraphProgressPercent(index, count)
                val resolved = paragraphIndexAtPercent(percent, count)
                assertEquals(
                    "count=$count index=$index percent=$percent",
                    percent,
                    paragraphProgressPercent(resolved, count)
                )
            }
        }
    }

    @Test
    fun emptyOrInvalidChapterFallsBackToFirstParagraph() {
        assertEquals(0, paragraphProgressPercent(-1, 4))
        assertEquals(0, paragraphProgressPercent(0, 0))
        assertEquals(0, paragraphIndexAtPercent(50, 0))
        assertEquals(0, paragraphIndexAtPercent(-10, 4))
        assertEquals(0, paragraphIndexAtPercent(0, 4))
    }

    @Test
    fun percentBeyondChapterEndClampsToLastParagraph() {
        assertEquals(3, paragraphIndexAtPercent(100, 4))
        assertEquals(3, paragraphIndexAtPercent(140, 4))
        // 200 段时第 199、200 段都显示 100%，拉到最右端必须落到最后一段
        assertEquals(100, paragraphProgressPercent(198, 200))
        assertEquals(100, paragraphProgressPercent(199, 200))
        assertEquals(199, paragraphIndexAtPercent(100, 200))
        assertEquals(999, paragraphIndexAtPercent(100, 1000))
        // 1000 段时 100% 附近的取样仍要回显 100，而不是退回到较早的段
        assertEquals(
            100,
            paragraphProgressPercent(paragraphIndexAtPercent(100, 1000), 1000)
        )
    }

    @Test
    fun unMovedSliderKeepsCurrentParagraph() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt"
        ).readText()
        val stopTracking = activity.substringAfter("override fun onStopTrackingTouch(seekBar: SeekBar)")
            .substringBefore("upSpeedDisplay()")

        // 段落数超过 100 时多段共用同一百分比，没移动滑块不能跳到别的段
        assertTrue(activity.contains("private var dragStartProgress = -1"))
        assertTrue(stopTracking.contains("if (seekBar.progress == dragStartProgress)"))
        assertTrue(stopTracking.contains("if (seekBar.progress != percent) seekBar.progress = percent"))
    }

    @Test
    fun displayAndSeekShareOneConversion() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/book/audio/ImmersiveListenActivity.kt"
        ).readText()
        val percentFun = activity.substringAfter("private fun paragraphPercent(index: Int)")
            .substringBefore("private fun positionLyric()")
        val seek = activity.substringAfter("private fun seekToParagraph(percent: Int)")
            .substringBefore("private fun seekToParagraphIndex(index: Int)")

        assertTrue(percentFun.contains("paragraphProgressPercent(index, currentParagraphs.size)"))
        assertTrue(seek.contains("paragraphIndexAtPercent(percent, currentParagraphs.size)"))
        // 旧的 0 基直接换算会把 50% 算成第 3 段，必须去掉
        assertTrue(!seek.contains("percent / 100f * currentParagraphs.size"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
