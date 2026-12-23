package io.legado.app.service

import io.legado.app.ui.book.read.page.entities.TextChapter

/** One natural paragraph or explicit page fragment, in the original chapter coordinates. */
internal data class ReadAloudSpeechUnit(
    val text: String,
    val chapterPosition: Int,
)

private fun isSpeechBoundaryPunctuation(ch: Char): Boolean = when (ch) {
    '。', '！', '？', '；', '，', '、', '：', '…',
    '.', '!', '?', ';', ',', ':',
    '—', '　', ' ' -> true
    else -> isClosingQuoteOrBracket(ch)
}

private fun isClosingQuoteOrBracket(ch: Char): Boolean = when (ch) {
    '”', '’', '）', ')', '》', '〉', '」', '』', '】' -> true
    else -> false
}

private fun isNumberSeparator(text: String, index: Int): Boolean {
    if (text[index] !in ".,:") return false
    return index > 0 && index < text.lastIndex &&
        text[index - 1].isDigit() && text[index + 1].isDigit()
}

/** Only the system TTS queue subdivides a paragraph. Its cursor advances on the final chunk. */
internal fun ReadAloudSpeechUnit.systemSpeechChunkEnd(
    start: Int,
    limit: Int,
    pageStarts: List<Int>,
): Int {
    val end = speechChunkEnd(text, start, limit)
    // Starting on a new page does not require another turn until the following page.
    val page = pageStarts.binarySearch(chapterPosition + start)
    val nextPage = if (page < 0) -page - 1 else page + 1
    val boundary = (pageStarts.getOrNull(nextPage) ?: return end) - chapterPosition
    if (boundary <= start || boundary >= end) return end

    // Include the previous page's last character in the same punctuation and decimal checks.
    for (i in boundary - 1 until end) {
        val ch = text[i]
        if (!isSpeechBoundaryPunctuation(ch) || isNumberSeparator(text, i)) continue
        var cut = i + 1
        if (ch == '…' || ch == '.') {
            while (cut < end && text[cut] == ch) cut++
        }
        while (cut < end && isClosingQuoteOrBracket(text[cut])) cut++
        return cut
    }
    return end
}

/** A newline or empty paragraph selects the next piece of speech, never an unrelated final one. */
internal fun List<ReadAloudSpeechUnit>.speechUnitIndexAt(position: Int): Int {
    val index = indexOfFirst { position < it.chapterPosition + it.text.length }
    return if (index < 0) lastIndex else index
}

/** Page breaks add no characters to the chapter. Only original line breaks occupy an offset. */
internal fun splitReadAloudSpeechText(
    text: String,
    pageStarts: List<Int> = emptyList(),
): List<ReadAloudSpeechUnit> = buildList {
    var page = 0
    var start = 0
    while (start < text.length) {
        val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        while (page < pageStarts.size && pageStarts[page] < end) {
            val boundary = pageStarts[page++]
            if (boundary <= start) continue
            add(ReadAloudSpeechUnit(text.substring(start, boundary), start))
            start = boundary
        }
        if (start < end) add(ReadAloudSpeechUnit(text.substring(start, end), start))
        start = end + 1
    }
}

internal fun buildReadAloudSpeechUnits(
    chapter: TextChapter,
    pageSplit: Boolean,
): List<ReadAloudSpeechUnit> = splitReadAloudSpeechText(
    text = chapter.getNeedReadAloud(0, false, 0),
    pageStarts = if (pageSplit) chapter.pages.map { it.chapterPosition } else emptyList(),
)
