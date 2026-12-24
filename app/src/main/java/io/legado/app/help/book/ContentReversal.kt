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
private val richContentBoundary = Regex(
    "${readerMarkup.pattern}|\\r\\n|\\r|\\n",
    RegexOption.DOT_MATCHES_ALL,
)
private val mirroredSymbols = buildMap {
    "“”‘’【】()<>{}[]（）《》〈〉〖〗〔〕『』「」｛｝≤≥≦≧⊆⊇⊂⊃◢◣◤◥←→↖↗↙↘☜☞꧁꧂╭╮╰╯«»〝〞＜＞［］｢｣"
        .chunked(2).forEach { pair ->
            put(pair[0].code, pair[1].code)
            put(pair[1].code, pair[0].code)
        }
}

private fun mirrorSymbol(codePoint: Int): Int = mirroredSymbols[codePoint] ?: codePoint

/**
 * 内容里是否含阅读器标记(html标签/图片/review等)
 */
internal fun isReaderMarkupContent(content: String): Boolean = readerMarkup.containsMatchIn(content)

/**
 * 渲染行镜像用:单个字形簇换成镜像字符,成对标点互换。
 * 组合音标这类多码点簇整体保留,不能拆散。
 */
internal fun mirrorDisplayCluster(cluster: String): String {
    if (cluster.codePointCount(0, cluster.length) != 1) return cluster
    return String(Character.toChars(mirrorSymbol(cluster.codePointAt(0))))
}

internal fun reverseContentText(
    content: String,
): String = buildString(content.length) {
    val richContent = isReaderMarkupContent(content)
    fun appendReversed(start: Int, end: Int) {
        var textStart = start
        var textEnd = end
        if (richContent && (start == 0 || content[start - 1] == '\n' || content[start - 1] == '\r')) {
            // Keep indentation and trailing whitespace at their respective edges.
            while (textStart < textEnd && content[textStart].isWhitespace()) textStart++
            while (textEnd > textStart && content[textEnd - 1].isWhitespace()) textEnd--
        }
        append(content, start, textStart)
        var position = textEnd
        while (position > textStart) {
            val codePoint = content.codePointBefore(position)
            appendCodePoint(mirrorSymbol(codePoint))
            position -= Character.charCount(codePoint)
        }
        append(content, textEnd, end)
    }
    var start = 0
    // Rich content keeps its markup and paragraph boundaries in place.
    val boundaries = if (richContent) richContentBoundary.findAll(content) else emptySequence()
    for (boundary in boundaries) {
        appendReversed(start, boundary.range.first)
        append(boundary.value)
        start = boundary.range.last + 1
    }
    appendReversed(start, content.length)
}
