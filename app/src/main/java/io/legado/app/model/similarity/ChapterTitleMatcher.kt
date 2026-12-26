package io.legado.app.model.similarity

data class ParsedChapterTitle(
    val rawTitle: String,
    val chapterNumber: Int?,
    val cleanCoreTitle: String,
    val splitPartIndex: Int? = null,
    val splitPartTotal: Int? = null,
)

data class ChapterCandidate(
    val index: Int,
    val title: String,
    val url: String,
    val isVolume: Boolean = false,
)

/**
 * 书名、作者及章节标题智能归一化与三级匹配引擎（无 Android 依赖）。
 */
object ChapterTitleMatcher {

    // 前置卷名剥离：第一卷 / 第12卷 / 卷三（避免误把卷号当章号）
    private val leadingVolumeRegex = Regex(
        "^\\s*(?:第\\s*[0-9零〇一二两三四五六七八九十百千万]+\\s*卷|卷\\s*[0-9零〇一二两三四五六七八九十百千万]+)[\\s:：,\\-—]*",
        RegexOption.IGNORE_CASE,
    )

    // 匹配前缀章号：第217章 / 第二百一十七回 / 217. / 217、 / [217] / Chapter 217
    private val prefixChapterNumRegex = Regex(
        "^\\s*(?:(?:第\\s*([0-9零〇一二两三四五六七八九十百千万]+)\\s*[章节回篇幕集部話话])|(?:chapter\\s*([0-9]+))|(?:\\[\\s*([0-9]+)\\s*\\])|(?:([0-9]{1,5})\\s*[\\.、：:，,\\-\\s]+))\\s*",
        RegexOption.IGNORE_CASE,
    )

    // 匹配末尾分页标记：(1/2) / （2/3） / [1/2] / (上)/(中)/(下)
    private val splitPartRegex = Regex(
        "(?:[（(\\[【]\\s*([1-9])\\s*/\\s*([2-9])\\s*[）)\\]】]|[（(\\[【]\\s*([上中下])\\s*[）)\\]】])\\s*$"
    )

    // 匹配尾部括号附加语（不含分页 1/2 标记）：（求月票） / 【修】 / （二合一） / (4k) 等
    private val trailingBracketRegex = Regex(
        "[（(\\[【][^（）()\\[\\]【】]{0,20}(?:月票|订阅|推荐|求|追读|加更|补更|二合一|三合一|合章|大章|修|改|感谢|打赏|k|K|字)[^（）()\\[\\]【】]{0,10}[）)\\]】]\\s*$"
    )

    fun normalizeBookTitle(
        title: String,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): String {
        return ContentNormalizer.normalizePlainTitle(title, toSimplified)
    }

    fun normalizeAuthor(
        author: String,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): String {
        val cleaned = author.trim()
            .removePrefix("作者：")
            .removePrefix("作者:")
            .removePrefix("著：")
            .removePrefix("著:")
        return ContentNormalizer.normalizePlainTitle(cleaned, toSimplified)
    }

    fun isBookTitleMatch(
        candidateName: String,
        benchmarkBookName: String,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): Boolean {
        val normCandidate = normalizeBookTitle(candidateName, toSimplified)
        val normBenchmark = normalizeBookTitle(benchmarkBookName, toSimplified)
        return normBenchmark.isNotEmpty() && normCandidate == normBenchmark
    }

    fun isAuthorMatch(
        candidateAuthor: String?,
        benchmarkAuthor: String?,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): Boolean {
        if (benchmarkAuthor.isNullOrBlank() || candidateAuthor.isNullOrBlank()) return false
        val normCandidate = normalizeAuthor(candidateAuthor, toSimplified)
        val normBenchmark = normalizeAuthor(benchmarkAuthor, toSimplified)
        if (normCandidate.isEmpty() || normBenchmark.isEmpty()) return false
        return normCandidate == normBenchmark ||
            normCandidate.contains(normBenchmark) ||
            normBenchmark.contains(normCandidate)
    }

    fun parseChapterTitle(
        title: String,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): ParsedChapterTitle {
        val simplified = ContentNormalizer.fullWidthToHalfWidth(toSimplified(title)).trim()
        var working = simplified

        // 若存在“第一卷 第217章 ...”结构，先剥离卷前缀再解析章号
        val volumeMatch = leadingVolumeRegex.find(working)
        if (volumeMatch != null) {
            val afterVolume = working.substring(volumeMatch.range.last + 1).trim()
            if (afterVolume.isNotEmpty()) {
                working = afterVolume
            }
        }

        var chapterNumber: Int? = null
        val prefixMatch = prefixChapterNumRegex.find(working)
        if (prefixMatch != null) {
            val numStr = prefixMatch.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
            chapterNumber = numStr?.let(::parseChineseOrArabicNumber)
            val rest = working.substring(prefixMatch.range.last + 1).trim()
            if (rest.isNotEmpty()) {
                working = rest
            }
        }

        // 先连续剥离尾部非分页括号附注（例如 "(1/2)（求月票）" 先剥 "（求月票）"），再提取分页标记
        repeat(3) {
            val match = trailingBracketRegex.find(working) ?: return@repeat
            val stripped = working.substring(0, match.range.first).trim()
            if (stripped.isNotEmpty()) {
                working = stripped
            }
        }

        var splitIndex: Int? = null
        var splitTotal: Int? = null
        val splitMatch = splitPartRegex.find(working)
        if (splitMatch != null) {
            val numIdx = splitMatch.groupValues[1]
            val numTotal = splitMatch.groupValues[2]
            val cnPart = splitMatch.groupValues[3]
            if (numIdx.isNotEmpty()) {
                splitIndex = numIdx.toIntOrNull()
                splitTotal = numTotal.toIntOrNull()
            } else if (cnPart.isNotEmpty()) {
                splitIndex = when (cnPart) {
                    "上" -> 1
                    "中" -> 2
                    "下" -> 3
                    else -> null
                }
                splitTotal = 3
            }
            working = working.substring(0, splitMatch.range.first).trim()
        }

        // 若剥离分页标记后仍残留括号附注，再清一轮
        repeat(2) {
            val match = trailingBracketRegex.find(working) ?: return@repeat
            val stripped = working.substring(0, match.range.first).trim()
            if (stripped.isNotEmpty()) {
                working = stripped
            }
        }

        val cleanCoreTitle = ContentNormalizer.extractEffectiveChars(working)
        return ParsedChapterTitle(
            rawTitle = title,
            chapterNumber = chapterNumber,
            cleanCoreTitle = cleanCoreTitle,
            splitPartIndex = splitIndex,
            splitPartTotal = splitTotal,
        )
    }

    /**
     * 三级匹配目标章节：
     * L1: 核心标题精确匹配（支持连续 (1/N) 分拆子章，最多 3 节）；
     * L2: 核心标题长度 >= 4 时相互包含或 2-gram 相似度 >= 0.80；
     * L3: 输入包含明确章号且 L1/L2 未命中时按章号兜底。
     */
    fun matchTargetChapters(
        chapters: List<ChapterCandidate>,
        benchmarkTitle: String,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): List<ChapterCandidate> {
        val readable = chapters.filterNot { it.isVolume && it.url.startsWith(it.title) }
        if (readable.isEmpty()) return emptyList()

        val target = parseChapterTitle(benchmarkTitle, toSimplified)
        val parsedList = readable.map { it to parseChapterTitle(it.title, toSimplified) }

        // L1: 核心标题精确匹配
        if (target.cleanCoreTitle.isNotEmpty()) {
            val exactMatches = parsedList.filter { (_, parsed) ->
                parsed.cleanCoreTitle == target.cleanCoreTitle
            }
            if (exactMatches.isNotEmpty()) {
                return selectBestMatchGroup(exactMatches, target)
            }
        }

        // L2: 核心标题包含或高 bigram 相似度匹配
        if (target.cleanCoreTitle.length >= 4) {
            val fuzzyMatches = parsedList.mapNotNull { pair ->
                val (_, parsed) = pair
                if (parsed.cleanCoreTitle.length < 4) return@mapNotNull null
                val contains = parsed.cleanCoreTitle.contains(target.cleanCoreTitle) ||
                    target.cleanCoreTitle.contains(parsed.cleanCoreTitle)
                val sim = if (contains) {
                    val shorter = minOf(parsed.cleanCoreTitle.length, target.cleanCoreTitle.length)
                    val longer = maxOf(parsed.cleanCoreTitle.length, target.cleanCoreTitle.length)
                    // 防止过短标题意外被极长串包含，同时容忍合章（如两章拼一起）
                    if (shorter.toFloat() / longer >= 0.35f) 0.90f else 0f
                } else {
                    bigramDice(target.cleanCoreTitle, parsed.cleanCoreTitle)
                }
                if (sim >= 0.80f) pair to sim else null
            }
            if (fuzzyMatches.isNotEmpty()) {
                val bestScore = fuzzyMatches.maxOf { it.second }
                val topMatches = fuzzyMatches.filter { it.second >= bestScore - 0.05f }.map { it.first }
                return selectBestMatchGroup(topMatches, target)
            }
        }

        // L3: 仅当输入包含明确章号时兜底
        val targetNum = target.chapterNumber
        if (targetNum != null) {
            val numberMatches = parsedList.filter { (_, parsed) ->
                parsed.chapterNumber == targetNum
            }
            if (numberMatches.isNotEmpty()) {
                return selectBestMatchGroup(numberMatches, target)
            }
        }

        return emptyList()
    }

    private fun selectBestMatchGroup(
        matches: List<Pair<ChapterCandidate, ParsedChapterTitle>>,
        target: ParsedChapterTitle,
    ): List<ChapterCandidate> {
        // 如果存在分拆子章 (1/N)/(2/N) 或 (上)/(中)/(下)，按目录位置聚合成连续相邻组并按 splitPartIndex 去重
        val splitCandidates = matches.filter { it.second.splitPartIndex != null }
            .sortedBy { it.first.index }
        if (splitCandidates.isNotEmpty()) {
            val groups = ArrayList<MutableList<Pair<ChapterCandidate, ParsedChapterTitle>>>()
            for (entry in splitCandidates) {
                val lastGroup = groups.lastOrNull()
                if (lastGroup != null &&
                    lastGroup.last().second.cleanCoreTitle == entry.second.cleanCoreTitle &&
                    entry.first.index - lastGroup.last().first.index <= 2 &&
                    lastGroup.none { it.second.splitPartIndex == entry.second.splitPartIndex }
                ) {
                    lastGroup.add(entry)
                } else {
                    groups.add(mutableListOf(entry))
                }
            }
            val bestGroup = groups.sortedWith(
                compareByDescending<List<Pair<ChapterCandidate, ParsedChapterTitle>>> { grp ->
                    target.chapterNumber != null && grp.any { it.second.chapterNumber == target.chapterNumber }
                }.thenByDescending { it.size }
                    .thenByDescending { it.first().first.index } // 目录末尾正文区通常优先于顶部“最新章节”重复区
            ).firstOrNull()
            if (!bestGroup.isNullOrEmpty()) {
                val expectedTotal = bestGroup.first().second.splitPartTotal ?: 3
                return bestGroup
                    .sortedBy { it.second.splitPartIndex }
                    .take(minOf(expectedTotal, 3))
                    .map { it.first }
            }
        }

        // 若有多个候选，优先章号一致者
        if (target.chapterNumber != null) {
            matches.firstOrNull { it.second.chapterNumber == target.chapterNumber }?.let {
                return listOf(it.first)
            }
        }
        return listOf(matches.first().first)
    }

    internal fun bigramDice(a: String, b: String): Float {
        if (a.length < 2 || b.length < 2) return if (a == b) 1f else 0f
        val setA = HashSet<String>(a.length)
        for (i in 0 until a.length - 1) setA.add(a.substring(i, i + 2))
        val setB = HashSet<String>(b.length)
        for (i in 0 until b.length - 1) setB.add(b.substring(i, i + 2))
        var inter = 0
        for (item in setA) {
            if (item in setB) inter++
        }
        return (2f * inter) / (setA.size + setB.size)
    }

    internal fun parseChineseOrArabicNumber(raw: String): Int? {
        raw.toIntOrNull()?.let { return it }
        if (raw.isEmpty()) return null
        val digitMap = mapOf(
            '零' to 0, '〇' to 0,
            '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        val unitMap = mapOf('十' to 10, '百' to 100, '千' to 1000, '万' to 10000)

        // 纯汉字位值写法，例如 "二一七"
        if (raw.all { it in digitMap }) {
            var acc = 0
            for (ch in raw) {
                acc = acc * 10 + digitMap.getValue(ch)
            }
            return acc
        }

        var result = 0
        var section = 0
        var number = 0
        for (ch in raw) {
            val digit = digitMap[ch]
            if (digit != null) {
                number = digit
            } else {
                val unit = unitMap[ch] ?: return null
                if (unit == 10000) {
                    section = (section + number) * unit
                    result += section
                    section = 0
                    number = 0
                } else {
                    val effective = if (number == 0 && unit == 10) 1 else number
                    section += effective * unit
                    number = 0
                }
            }
        }
        return result + section + number
    }
}
