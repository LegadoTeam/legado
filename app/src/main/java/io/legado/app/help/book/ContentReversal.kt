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
private val richContentBoundary = Regex("${readerMarkup.pattern}|\\r\\n|\\r|\\n", RegexOption.DOT_MATCHES_ALL)
private val lineBoundary = Regex("\\r\\n|\\r|\\n")
private val mirroredSymbols = buildMap {
    "“”‘’【】()<>{}[]（）《》〈〉〖〗〔〕『』「」｛｝≤≥≦≧⊆⊇⊂⊃◢◣◤◥←→↖↗↙↘☜☞꧁꧂╭╮╰╯«»〝〞＜＞［］｢｣"
        .chunked(2).forEach { pair ->
            put(pair[0].code, pair[1].code)
            put(pair[1].code, pair[0].code)
        }
}

internal fun reverseContentText(content: String): String = buildString(content.length) {
    val richContent = readerMarkup.containsMatchIn(content)
    fun appendReversed(start: Int, end: Int) {
        var textStart = start
        var textEnd = end
        if (start == 0 || content[start - 1] == '\n' || content[start - 1] == '\r') {
            // Keep line/paragraph indentation at the edge instead of moving it to
            // the other end of the line; rich text also keeps it away from review bubbles.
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
    // Rich content keeps paragraph boundaries too, so its review/image remains
    // attached to the same paragraph. Plain text also keeps paragraph order:
    // only the characters inside each line are mirrored, so the lines never
    // swap top-to-bottom when reversed.
    val boundaries = if (richContent) richContentBoundary.findAll(content)
        else lineBoundary.findAll(content)
    for (markup in boundaries) {
        appendReversed(start, markup.range.first)
        append(markup.value)
        start = markup.range.last + 1
    }
    appendReversed(start, content.length)
}
