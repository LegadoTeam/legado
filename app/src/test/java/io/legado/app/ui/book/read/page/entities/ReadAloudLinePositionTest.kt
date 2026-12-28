package io.legado.app.ui.book.read.page.entities

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadAloudLinePositionTest {

    @Test
    fun htmlHeadingNewlinesDoNotShiftFollowingParagraph() {
        val lineTexts = listOf(
            "本期导读\n",
            "\n",
            "正文第一句。\n",
            "正文第二句。\n"
        )
        val linePositions = IntArray(lineTexts.size)
        var contentLength = 0
        lineTexts.forEachIndexed { index, line ->
            linePositions[index] = contentLength
            contentLength += line.length
        }
        val pageText = lineTexts.joinToString("")
        val bodyStart = pageText.indexOf("正文第一句")

        assertEquals(
            2,
            findReadAloudLineIndex(
                lineCount = linePositions.size,
                contentLength = contentLength,
                position = bodyStart
            ) { linePositions[it] }
        )
    }

    @Test
    fun pageRelativeRangesIncludeSeparatorsActuallyStoredBetweenLines() {
        val linePositions = intArrayOf(0, 6, 14)
        val pageText = "intro\nheading\nparagraph"

        assertEquals(
            0,
            findReadAloudLineIndex(linePositions.size, pageText.length, 5) { linePositions[it] }
        )
        assertEquals(
            1,
            findReadAloudLineIndex(linePositions.size, pageText.length, 13) { linePositions[it] }
        )
        assertEquals(
            2,
            findReadAloudLineIndex(linePositions.size, pageText.length, 14) { linePositions[it] }
        )
        assertEquals(
            -1,
            findReadAloudLineIndex(linePositions.size, pageText.length, pageText.length) {
                linePositions[it]
            }
        )
    }

    @Test
    fun multipleHtmlHeadingSeparatorsDoNotAccumulateOffsets() {
        val lineTexts = (1..4).flatMap { level ->
            listOf("h$level 标题\n", "\n", "h$level 后的正文。\n")
        }
        val linePositions = IntArray(lineTexts.size)
        var contentLength = 0
        lineTexts.forEachIndexed { index, line ->
            linePositions[index] = contentLength
            contentLength += line.length
        }
        val pageText = lineTexts.joinToString("")

        for (level in 1..4) {
            val bodyStart = pageText.indexOf("h$level 后的正文")
            assertEquals(
                "Body after h$level uses its stored line offset",
                (level - 1) * 3 + 2,
                findReadAloudLineIndex(linePositions.size, contentLength, bodyStart) {
                    linePositions[it]
                }
            )
        }
    }

    @Test
    fun softWrappedPlainTextUsesAdjacentLineStarts() {
        val linePositions = intArrayOf(0, 8, 18)
        val pageText = "wrapped paragraph\nfinal line"

        for (position in pageText.indices) {
            val expected = when {
                position < 8 -> 0
                position < 18 -> 1
                else -> 2
            }
            assertEquals(
                "Position $position",
                expected,
                findReadAloudLineIndex(linePositions.size, pageText.length, position) {
                    linePositions[it]
                }
            )
        }
    }

    @Test
    fun invalidOffsetsAndEmptyPagesDoNotSelectALine() {
        val linePositions = intArrayOf(0, 4)
        for (position in listOf(-1, 10, 11)) {
            assertEquals(
                -1,
                findReadAloudLineIndex(linePositions.size, 10, position) { linePositions[it] }
            )
        }
        assertEquals(-1, findReadAloudLineIndex(0, 0, 0) { error("No line exists") })
        assertEquals(-1, findReadAloudLineIndex(0, 10, 0) { error("No line exists") })
    }

    @Test
    fun zeroLengthLinesDoNotCaptureFollowingText() {
        val linePositions = intArrayOf(0, 0, 3, 3, 8)

        assertEquals(1, findReadAloudLineIndex(linePositions.size, 11, 0) { linePositions[it] })
        assertEquals(3, findReadAloudLineIndex(linePositions.size, 11, 3) { linePositions[it] })
        assertEquals(4, findReadAloudLineIndex(linePositions.size, 11, 8) { linePositions[it] })
        assertEquals(4, findReadAloudLineIndex(linePositions.size, 11, 10) { linePositions[it] })
    }

    @Test
    fun unicodeOffsetsUseStoredUtf16Lengths() {
        val lineTexts = listOf("标题😀\n", "正文🌍。")
        val linePositions = intArrayOf(0, lineTexts[0].length)
        val contentLength = lineTexts.sumOf { it.length }

        assertEquals(
            0,
            findReadAloudLineIndex(linePositions.size, contentLength, linePositions[1] - 1) {
                linePositions[it]
            }
        )
        assertEquals(
            1,
            findReadAloudLineIndex(linePositions.size, contentLength, linePositions[1]) {
                linePositions[it]
            }
        )
        assertEquals(
            1,
            findReadAloudLineIndex(linePositions.size, contentLength, contentLength - 1) {
                linePositions[it]
            }
        )
    }
}
