package io.legado.app.service

import io.legado.app.constant.AppPattern
import io.legado.app.ui.book.read.page.entities.TextChapter

/** One natural paragraph or explicit page fragment, in the original chapter coordinates. */
internal data class ReadAloudSpeechUnit(
    val text: String,
    val chapterPosition: Int,
)

internal enum class SystemSpeechPunctuation(val value: String) {
    AUTO("auto"),
    SENTENCE("sentence"),
    COMMA("comma"),
    PARAGRAPH("paragraph");

    companion object {
        fun fromPreference(value: String?) = entries.firstOrNull { it.value == value } ?: AUTO
    }
}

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

private fun String.isConfiguredNumberSeparator(index: Int, mark: Char): Boolean {
    if (getOrNull(index + 1)?.isDigit() != true) return false
    val previous = getOrNull(index - 1)
    if (previous?.isDigit() == true) return mark in ".,．，"
    // Also keep a leading decimal dot, such as .75 or -.75, with the number.
    return mark in ".．" && (previous == null || previous.isWhitespace() || previous in "+-−")
}

private const val sentenceMarks = "。！？．.!?…"
private const val clauseMarks = sentenceMarks + "，,"
private const val asciiClosingMarks = "\"')]}"
private val englishTitles = setOf("mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st")

private fun Char.isEnglishLetter() = this in 'A'..'Z' || this in 'a'..'z'

private fun String.isEnglishAbbreviation(period: Int): Boolean {
    if (getOrNull(period - 1)?.isEnglishLetter() != true) return false
    if (getOrNull(period + 1)?.isEnglishLetter() == true) return true
    var next = period + 1
    while (next < length && this[next].isWhitespace()) next++
    val nextWordInitial = getOrNull(next) ?: return false
    if (!nextWordInitial.isEnglishLetter()) return false
    // Keep dotted abbreviations and initials together, even when resuming inside them.
    if (getOrNull(period - 2) == '.' && getOrNull(period - 3)?.isEnglishLetter() == true) return true
    var start = period - 1
    while (start > 0 && this[start - 1].isEnglishLetter()) start--
    return (period - start == 1 && nextWordInitial.isUpperCase()) ||
        substring(start, period).lowercase() in englishTitles
}

private fun String.configuredPunctuationEnd(
    start: Int,
    end: Int,
    mode: SystemSpeechPunctuation,
): Int? {
    val marks = if (mode == SystemSpeechPunctuation.COMMA) clauseMarks else sentenceMarks
    // Match regions without copying the rest of the paragraph for each short phrase.
    val silent = AppPattern.notReadAloudRegex.toPattern().matcher(this)
    var next = start
    while (next < end) {
        val index = next++
        val mark = this[index]
        if (mark !in marks || isConfiguredNumberSeparator(index, mark)) continue
        if (mark == '.' && isEnglishAbbreviation(index)) continue
        while (next < end) {
            val ch = this[next]
            if (ch !in marks && ch !in asciiClosingMarks && !isClosingQuoteOrBracket(ch)) break
            next++
        }
        // Do not create an utterance containing only punctuation or layout placeholders.
        if (silent.region(start, next).matches()) continue
        if (next < end && end == length && silent.region(next, end).matches()) {
            return end
        }
        return next
    }
    return null
}

/** Only the system TTS queue subdivides a paragraph. Its cursor advances on the final chunk. */
internal fun ReadAloudSpeechUnit.systemSpeechChunkEnd(
    start: Int,
    limit: Int,
    pageStarts: List<Int>,
    punctuation: SystemSpeechPunctuation = SystemSpeechPunctuation.AUTO,
): Int {
    // Multi-voice engines may match both ends of a quote across several sentences and pages.
    if (punctuation == SystemSpeechPunctuation.PARAGRAPH) return speechChunkEnd(text, start, limit)
    if (punctuation != SystemSpeechPunctuation.AUTO) {
        val maxEnd = start + (text.length - start).coerceAtMost(limit)
        return text.configuredPunctuationEnd(start, maxEnd, punctuation) ?: speechChunkEnd(text, start, limit)
    }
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
