package io.legado.app.model.similarity

import io.legado.app.utils.ChineseUtils
import java.util.Locale

data class NormalizedContent(
    val cleanText: String,
    val cleanLength: Int,
    val bodyWithoutTitle: String,
)

data class SplitChapterAggregation(
    val combinedBody: String,
    val combinedClean: String,
    val matchedChapterTitle: String,
    val emptyCleanPartTitles: List<String>,
    val nonEmptyPartCount: Int,
    val totalPartCount: Int,
) {
    /** 多分节匹配中若存在清洗后无正文的分节（如仅含广告或空页），视为缺节转待复核 */
    val hasEmptySplitPart: Boolean
        get() = totalPartCount > 1 && emptyCleanPartTitles.isNotEmpty() && nonEmptyPartCount > 0
}

/**
 * 章节正文清洗管道（纯 JVM，无 Android 依赖）：
 * 1. HTML 标签与常见实体解码；
 * 2. 剥离前两行中与章节名高度重合的重复标题行；
 * 3. 过滤可扩展的常见防盗/站点广告提示行；
 * 4. 繁转简（ChineseUtils.t2s）；
 * 5. 提取有效字符（汉字、字母、数字）统计有效字数。
 */
object ContentNormalizer {

    private val htmlTagRegex = Regex("<[^>]+>")
    private val whitespaceRegex = Regex("[\\s\\u3000\\u00A0\\u200B-\\u200D\\uFEFF]+")
    private val urlLineRegex = Regex("https?://\\S+|www\\.[a-zA-Z0-9-]+\\.[a-zA-Z]{2,}", RegexOption.IGNORE_CASE)

    private const val PAGINATION_SUFFIX = "(?:(?:后面的)?精彩内容|后续内容|全文)?"

    private const val PAGINATION_SEPARATOR = "[，,、：:；;“”\"'「」『』\\s]*"
    private const val PAGINATION_BUTTON =
        "[\\[【（(](?:下一页|下页)[\\]】）)](?:[，,\\s]*(?:请)?继续阅读$PAGINATION_SUFFIX)?"

    /**
     * 整行提示不能越过右括号，提示词后只允许已知的提示结尾，避免短正文被整行丢弃。
     */
    private val standalonePaginationLineRegex = Regex(
        "^[（(\\[【\\s]*(?:本章未完|本节未完|未完待续|精彩内容未完)[^。！？!\\n）)\\]】]{0,24}" +
            "(?:下一页|下页|翻页|继续阅读|点击|精彩继续|敬请期待)$PAGINATION_SUFFIX" +
            "[。！!？?~…\\s]*[）)\\]】\\s]*$"
    )

    val defaultAdPatterns: List<Regex> = listOf(
        // 右括号终止提示。带括号的翻页按钮只在末尾匹配，不能继续吃掉正文开头的「这里」或「进入」。
        Regex(
            "[（(\\[【]?(?:本章未完|本节未完|未完待续|精彩内容未完)" +
                "(?:$PAGINATION_SEPARATOR$PAGINATION_BUTTON|" +
                "(?:$PAGINATION_SEPARATOR" +
                "(?:请点击|点击|请翻页|翻页|请翻到|翻到|请跳转|跳转|请进入|进入|(?:请)?继续阅读$PAGINATION_SUFFIX|" +
                "下一页|下页|此处|这里|下方的?|上方的?|屏幕|页面|按钮|链接|精彩继续|后面更精彩|阅读后续|敬请期待|支持正版|无弹窗|免费阅读))+" +
                "(?:$PAGINATION_SEPARATOR$PAGINATION_BUTTON)?)" +
                "[。！!？?~…]*[）)\\]】]?"
        ),
        Regex("^(?:请记住本站域名|最新章节请访问|手机版阅读网址|天才一秒记住|一秒记住).*"),
        Regex("^(ps|p\\.s\\.|作者有话说|求月票|求订阅|求推荐票|求打赏|感谢.*?(打赏|月票|推荐))[:：\\s].*", RegexOption.IGNORE_CASE),
        Regex("[（(](?:求月票|求订阅|求推荐票|求追读|求收藏|未完待续)[^）)]{0,20}[）)]$"),
        Regex("正在手打中,请稍等片刻.*"),
        Regex("内容更新后,请重新刷新页面.*"),
    )

    fun safeToSimplified(text: String): String {
        if (text.isEmpty()) return text
        return runCatching { ChineseUtils.t2s(text) }.getOrDefault(text)
    }

    fun fullWidthToHalfWidth(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch == '\u3000' -> sb.append(' ')
                ch in '\uFF01'..'\uFF5E' -> sb.append((ch.code - 0xFEE0).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun decodeBasicHtmlEntities(text: String): String {
        if (!text.contains('&')) return text
        return text
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'")
            .replace("&apos;", "'", ignoreCase = true)
    }

    fun extractEffectiveChars(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (isEffectiveChar(ch)) {
                sb.append(ch.lowercaseChar())
            }
        }
        return sb.toString()
    }

    private fun isEffectiveChar(ch: Char): Boolean {
        val code = ch.code
        // CJK Unified Ideographs + Extension A + Compatibility Ideographs
        if (code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF) {
            return true
        }
        return ch.isLetterOrDigit()
    }

    fun normalize(
        rawContent: String,
        chapterTitle: String = "",
        extraAdPatterns: List<Regex> = emptyList(),
        toSimplified: (String) -> String = ::safeToSimplified,
    ): NormalizedContent {
        if (rawContent.isBlank()) {
            return NormalizedContent(cleanText = "", cleanLength = 0, bodyWithoutTitle = "")
        }

        val strippedHtml = decodeBasicHtmlEntities(
            rawContent
                .replace("<br>", "\n", ignoreCase = true)
                .replace("<br/>", "\n", ignoreCase = true)
                .replace("<br />", "\n", ignoreCase = true)
                .replace("</p>", "\n", ignoreCase = true)
                .replace("</div>", "\n", ignoreCase = true)
                .replace(htmlTagRegex, "")
        )

        val rawLines = strippedHtml.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (rawLines.isEmpty()) {
            return NormalizedContent(cleanText = "", cleanLength = 0, bodyWithoutTitle = "")
        }

        val parsedChapterTitle = if (chapterTitle.isNotBlank()) {
            ChapterTitleMatcher.parseChapterTitle(chapterTitle, toSimplified)
        } else {
            null
        }
        val normalizedChapterCore = parsedChapterTitle?.cleanCoreTitle.orEmpty()
        val normalizedFullTitle = if (chapterTitle.isNotBlank()) {
            extractEffectiveChars(toSimplified(fullWidthToHalfWidth(chapterTitle)))
        } else {
            ""
        }

        val adPatterns = if (extraAdPatterns.isEmpty()) defaultAdPatterns else defaultAdPatterns + extraAdPatterns
        val keptLines = ArrayList<String>(rawLines.size)

        rawLines.forEachIndexed { index, line ->
            // 剥离前 2 行中与章节名高度重合的重复标题行
            if (index < 2 && isDuplicateTitleLine(line, parsedChapterTitle, normalizedChapterCore, normalizedFullTitle, toSimplified)) {
                return@forEachIndexed
            }
            val cleanedLine = stripAdFragments(line, adPatterns, toSimplified)
            if (cleanedLine.isNotEmpty()) {
                keptLines.add(cleanedLine)
            }
        }

        val bodyWithoutTitle = keptLines.joinToString("\n")
        val simplified = toSimplified(fullWidthToHalfWidth(bodyWithoutTitle))
        val cleanText = extractEffectiveChars(simplified)
        return NormalizedContent(
            cleanText = cleanText,
            cleanLength = cleanText.length,
            bodyWithoutTitle = bodyWithoutTitle,
        )
    }

    /**
     * 聚合单章或多分节章节的清洗正文，并记录多节中清洗后无有效正文（如仅返回防盗/域名广告）的空节。
     */
    fun aggregateChapterParts(
        parts: List<Pair<String, String>>,
        extraAdPatterns: List<Regex> = emptyList(),
        toSimplified: (String) -> String = ::safeToSimplified,
    ): SplitChapterAggregation {
        val bodyParts = ArrayList<String>(parts.size)
        val cleanParts = ArrayList<String>(parts.size)
        val nonEmptyTitles = ArrayList<String>(parts.size)
        val emptyCleanPartTitles = ArrayList<String>()

        for ((title, rawContent) in parts) {
            val normalized = if (rawContent.isNotBlank()) {
                normalize(rawContent, title, extraAdPatterns, toSimplified)
            } else {
                NormalizedContent(cleanText = "", cleanLength = 0, bodyWithoutTitle = "")
            }
            if (normalized.cleanText.isNotEmpty()) {
                if (normalized.bodyWithoutTitle.isNotEmpty()) {
                    bodyParts.add(normalized.bodyWithoutTitle)
                }
                cleanParts.add(normalized.cleanText)
                nonEmptyTitles.add(title)
            } else {
                emptyCleanPartTitles.add(title)
            }
        }

        val matchedChapterTitle = when {
            parts.size > 1 && nonEmptyTitles.isNotEmpty() && emptyCleanPartTitles.isNotEmpty() ->
                "${nonEmptyTitles.joinToString(" + ")}（缺节: ${emptyCleanPartTitles.joinToString("、")}）"
            else ->
                parts.joinToString(" + ") { it.first }
        }

        return SplitChapterAggregation(
            combinedBody = bodyParts.joinToString("\n"),
            combinedClean = cleanParts.joinToString(""),
            matchedChapterTitle = matchedChapterTitle,
            emptyCleanPartTitles = emptyCleanPartTitles,
            nonEmptyPartCount = nonEmptyTitles.size,
            totalPartCount = parts.size,
        )
    }

    private fun isDuplicateTitleLine(
        line: String,
        parsedChapterTitle: ParsedChapterTitle?,
        normalizedChapterCore: String,
        normalizedFullTitle: String,
        toSimplified: (String) -> String,
    ): Boolean {
        if (line.length > 80) return false
        val simplifiedLine = toSimplified(fullWidthToHalfWidth(line))
        val lineEffective = extractEffectiveChars(simplifiedLine)
        if (lineEffective.isEmpty()) return false
        if (normalizedFullTitle.isNotEmpty() && lineEffective == normalizedFullTitle) return true
        val parsedLine = ChapterTitleMatcher.parseChapterTitle(simplifiedLine) { it }
        if (normalizedChapterCore.isNotEmpty()) {
            if (parsedLine.cleanCoreTitle == normalizedChapterCore) return true
            if (lineEffective == normalizedChapterCore) return true
            if (normalizedChapterCore.length >= 4 &&
                lineEffective.contains(normalizedChapterCore) &&
                lineEffective.length <= normalizedChapterCore.length + 12
            ) {
                return true
            }
        } else if (parsedChapterTitle?.chapterNumber != null &&
            parsedLine.chapterNumber == parsedChapterTitle.chapterNumber &&
            parsedLine.cleanCoreTitle.isEmpty()
        ) {
            return true
        }
        return false
    }

    private fun stripAdFragments(
        line: String,
        adPatterns: List<Regex>,
        toSimplified: (String) -> String,
    ): String {
        val half = fullWidthToHalfWidth(line)
        val compact = whitespaceRegex.replace(half, " ").trim()
        if (compact.isEmpty()) return ""
        // 整行是网址、站点广告或独立分页提示直接剔除
        if (urlLineRegex.containsMatchIn(compact) && compact.length < 80) {
            return ""
        }
        if (standalonePaginationLineRegex.matches(compact)) {
            return ""
        }
        var current = compact
        for (pattern in adPatterns) {
            current = pattern.replace(current, "").trim()
            if (current.isEmpty()) return ""
        }
        // 兼容繁体及简繁混排防盗/站点占位行与分页提示（对原始 compact 的简体副本整体校验，防止混排被半截剥离）
        val simplifiedCompact = toSimplified(compact)
        if (simplifiedCompact != compact) {
            if (standalonePaginationLineRegex.matches(simplifiedCompact)) {
                return ""
            }
            var simplifiedCurrent = simplifiedCompact
            for (pattern in adPatterns) {
                simplifiedCurrent = pattern.replace(simplifiedCurrent, "").trim()
                if (simplifiedCurrent.isEmpty()) return ""
            }
            if (simplifiedCurrent != simplifiedCompact && simplifiedCurrent.length < current.length) {
                return simplifiedCurrent
            }
        }
        return current
    }

    fun normalizePlainTitle(text: String, toSimplified: (String) -> String = ::safeToSimplified): String {
        val half = fullWidthToHalfWidth(toSimplified(text)).lowercase(Locale.ROOT)
        return extractEffectiveChars(half)
    }
}
