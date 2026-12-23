package io.legado.app.service

import io.legado.app.ui.book.read.page.entities.TextChapter

/** A contiguous text span spoken as one TTS utterance, anchored in chapter coordinates. */
internal data class ReadAloudSpeechUnit(
    val text: String,
    val chapterPosition: Int,
)

/**
 * Punctuation that can end a spoken part without cutting a word.
 * Closing quotes/brackets are handled separately after the main punctuation.
 */
internal fun isSpeechBoundaryPunctuation(ch: Char): Boolean = when (ch) {
    '。', '！', '？', '；', '，', '、', '：', '…',
    '.', '!', '?', ';', ',', ':',
    '”', '’', '）', ')', '》', '〉', '」', '』', '】',
    '—', '　', ' ' -> true

    else -> false
}

private fun isClosingQuoteOrBracket(ch: Char): Boolean = when (ch) {
    '”', '’', '）', ')', '》', '〉', '」', '』', '】' -> true
    else -> false
}

private fun isDecimalDot(text: String, index: Int): Boolean {
    if (text[index] != '.') return false
    val before = index > 0 && text[index - 1].isDigit()
    val after = index + 1 < text.length && text[index + 1].isDigit()
    return before && after
}

/**
 * Find the exclusive cut position after the first suitable punctuation at or after [from],
 * bounded by [limit]. Returns null when only a mid-word split would be possible.
 */
internal fun findSpeechPunctuationCut(text: String, from: Int, limit: Int): Int? {
    val end = limit.coerceAtMost(text.length)
    var i = from.coerceAtLeast(0)
    while (i < end) {
        val ch = text[i]
        if (isSpeechBoundaryPunctuation(ch) && !isDecimalDot(text, i)) {
            var cut = i + 1
            // Keep an ellipsis ("……" / "...") together as one boundary.
            while (cut < end && (text[cut] == '…' || isDecimalDot(text, cut))) cut++
            while (cut < end && isClosingQuoteOrBracket(text[cut])) cut++
            return cut
        }
        i++
    }
    return null
}

/**
 * Split chapter [text] into speech units.
 *
 * When [pageSplit] is true, keep the legacy per-page segmentation (the user explicitly asked
 * for page-by-page reading). Otherwise, keep natural paragraphs intact so words like
 * 「养/老院」 are never cut at a visual page break; when [smartCrossPageSplit] is enabled,
 * split a cross-page paragraph at the first punctuation on/after the page break so the page
 * turns as soon as that part finishes rather than after the entire natural paragraph.
 *
 * @param text chapter text produced by getNeedReadAloud(0, false, 0)
 * @param pageStarts chapter offsets of every visual page
 */
internal fun splitReadAloudSpeechText(
    text: String,
    pageStarts: List<Int>,
    pageSplit: Boolean,
    smartCrossPageSplit: Boolean,
): List<ReadAloudSpeechUnit> {
    if (text.isEmpty()) return emptyList()
    val segments = text.split('\n')
    var segmentStart = 0
    val natural = ArrayList<ReadAloudSpeechUnit>(segments.size)
    for (segment in segments) {
        if (segment.isNotEmpty()) {
            natural.add(ReadAloudSpeechUnit(segment, segmentStart))
        }
        // Each '\n' in the chapter text occupies one character position.
        segmentStart += segment.length + 1
    }
    if (pageSplit || !smartCrossPageSplit || pageStarts.size < 2) return natural

    val units = ArrayList<ReadAloudSpeechUnit>(natural.size + pageStarts.size)
    for (paragraph in natural) {
        val paraStart = paragraph.chapterPosition
        val paraEnd = paraStart + paragraph.text.length
        var cursor = paraStart
        val cuts = ArrayList<Int>()
        for (boundary in pageStarts) {
            if (boundary <= cursor || boundary >= paraEnd) continue
            val cut = if (isSpeechBoundaryPunctuation(text[boundary - 1])) {
                // The previous page already ends with punctuation: turn right at the boundary.
                boundary
            } else {
                findSpeechPunctuationCut(text, boundary, paraEnd)
            }
            if (cut != null && cut > cursor && cut < paraEnd) {
                cuts.add(cut)
                cursor = cut
            }
        }
        if (cuts.isEmpty()) {
            units.add(paragraph)
        } else {
            var partStart = paraStart
            for (cut in cuts) {
                units.add(ReadAloudSpeechUnit(text.substring(partStart, cut), partStart))
                partStart = cut
            }
            if (partStart < paraEnd) {
                units.add(ReadAloudSpeechUnit(text.substring(partStart, paraEnd), partStart))
            }
        }
    }
    return units
}

internal fun buildReadAloudSpeechUnits(
    chapter: TextChapter,
    pageSplit: Boolean,
    smartCrossPageSplit: Boolean,
): List<ReadAloudSpeechUnit> {
    if (pageSplit) {
        val texts = chapter.getNeedReadAloud(0, true, 0)
            .split('\n')
            .filter { it.isNotEmpty() }
        val paragraphPositions = chapter.getParagraphs(true).map { it.chapterPosition }
        return texts.mapIndexed { index, text ->
            ReadAloudSpeechUnit(text, paragraphPositions.getOrNull(index) ?: 0)
        }
    }
    return splitReadAloudSpeechText(
        text = chapter.getNeedReadAloud(0, false, 0),
        pageStarts = chapter.pages.map { it.chapterPosition },
        pageSplit = false,
        smartCrossPageSplit = smartCrossPageSplit,
    )
}
