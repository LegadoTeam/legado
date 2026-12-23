package io.legado.app.ui.book.audio

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 段落下标 -> 进度条百分比：第 N 段结束时显示该段占全章的百分比(1 基)。
 */
internal fun paragraphProgressPercent(index: Int, count: Int): Int {
    if (index < 0 || count <= 0) return 0
    val clamped = index.coerceAtMost(count - 1)
    return ((clamped + 1) * 100f / count).roundToInt().coerceIn(1, 100)
}

/**
 * 进度条百分比 -> 段落下标，与 [paragraphProgressPercent] 共用同一套换算。
 * 取回显百分比最接近的段落，保证「拖动到 50%」与「显示 50%」指的是同一段，
 * 不会出现松手选中下一段后回显跳到 75% 的情况。
 */
internal fun paragraphIndexAtPercent(percent: Int, count: Int): Int {
    if (count <= 0) return 0
    val target = percent.coerceIn(0, 100)
    if (target <= 0) return 0
    var best = 0
    var bestDiff = Int.MAX_VALUE
    for (index in 0 until count) {
        val diff = abs(paragraphProgressPercent(index, count) - target)
        if (diff < bestDiff) {
            bestDiff = diff
            best = index
            if (diff == 0) break
        }
    }
    return best
}
