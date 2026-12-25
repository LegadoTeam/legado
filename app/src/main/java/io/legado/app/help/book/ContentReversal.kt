package io.legado.app.help.book

import io.legado.app.constant.AppPattern

// Keep reader markup in place: moving a paragraph's trailing review image would
// attach its click action to other text. In particular, never rewrite src JSON.
private val readerMarkup = Regex(
    "${AppPattern.useHtmlRegex.pattern}|${AppPattern.imgPattern.pattern()}|" +
        "\\[newpage\\]|<!--[\\s\\S]*?-->|</?[a-zA-Z](?:[^<>\"']|\"[^\"]*\"|'[^']*')*>|" +
        "&(?:#\\d+|#x[\\da-fA-F]+|[a-zA-Z][a-zA-Z0-9]*);",
    RegexOption.DOT_MATCHES_ALL,
)
private val lineBoundary = Regex("\\r\\n|\\r|\\n")
private val richContentBoundary = Regex("${readerMarkup.pattern}|${lineBoundary.pattern}", RegexOption.DOT_MATCHES_ALL)
private val mirroredSymbols = buildMap {
    "“”‘’【】()<>{}[]（）《》〈〉〖〗〔〕『』「」｛｝≤≥≦≧⊆⊇⊂⊃◢◣◤◥←→↖↗↙↘☜☞꧁꧂╭╮╰╯«»〝〞＜＞［］｢｣"
        .chunked(2).forEach { pair ->
            put(pair[0].code, pair[1].code)
            put(pair[1].code, pair[0].code)
        }
}

internal fun reverseContentText(
    content: String,
    mirrorPlainTextByLine: Boolean = false,
): String = buildString(content.length) {
    val richContent = readerMarkup.containsMatchIn(content)
    val preserveLineOrder = richContent || mirrorPlainTextByLine
    fun appendReversed(start: Int, end: Int) {
        var textStart = start
        var textEnd = end
        if (preserveLineOrder && (start == 0 || content[start - 1] == '\n' || content[start - 1] == '\r')) {
            // Keep indentation and trailing whitespace at their respective edges.
            while (textStart < textEnd && content[textStart].isWhitespace()) textStart++
            while (textEnd > textStart && content[textEnd - 1].isWhitespace()) textEnd--
        }
        append(content, start, textStart)
        var position = textEnd
        while (position > textStart) {
            val codePoint = content.codePointBefore(position)
            appendCodePoint(mirroredSymbols[codePoint] ?: codePoint)
            position -= Character.charCount(codePoint)
        }
        append(content, textEnd, end)
    }
    var start = 0
    // Rich content keeps its markup and paragraph boundaries in place.
    val boundaries = when {
        richContent -> richContentBoundary.findAll(content)
        preserveLineOrder -> lineBoundary.findAll(content)
        else -> emptySequence()
    }
    for (boundary in boundaries) {
        appendReversed(start, boundary.range.first)
        append(boundary.value)
        start = boundary.range.last + 1
    }
    appendReversed(start, content.length)
}
