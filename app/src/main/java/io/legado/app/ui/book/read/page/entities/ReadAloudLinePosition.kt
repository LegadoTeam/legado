package io.legado.app.ui.book.read.page.entities

/**
 * Finds the display line containing a page-relative UTF-16 text offset.
 * Stored line positions are nondecreasing and already include actual separators.
 */
internal inline fun findReadAloudLineIndex(
    lineCount: Int,
    contentLength: Int,
    position: Int,
    linePosition: (Int) -> Int
): Int {
    if (position < 0 || position >= contentLength) return -1
    for (index in 0 until lineCount) {
        val start = linePosition(index)
        val end = if (index + 1 < lineCount) linePosition(index + 1) else contentLength
        if (position >= start && position < end) return index
    }
    return -1
}
