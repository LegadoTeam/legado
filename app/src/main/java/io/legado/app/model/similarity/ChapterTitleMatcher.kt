package io.legado.app.model.similarity

data class ParsedChapterTitle(
    val rawTitle: String,
    val chapterNumber: Int?,
    val cleanCoreTitle: String,
    val splitPartIndex: Int? = null,
    val splitPartTotal: Int? = null,
    val splitPartIsChinese: Boolean = false,
) {
    fun toCacheKey(
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): String {
        val core = cleanCoreTitle.ifEmpty {
            if (chapterNumber != null) {
                ""
            } else {
                ContentNormalizer.fullWidthToHalfWidth(toSimplified(rawTitle)).trim()
            }
        }
        val splitTag = if (splitPartIndex != null) {
            val style = if (splitPartIsChinese) "cn" else "num"
            "$style:$splitPartIndex/${splitPartTotal ?: ""}"
        } else {
            ""
        }
        return "v2|num=${chapterNumber ?: ""}|core=$core|part=$splitTag"
    }
}

enum class AuthorMatchLevel(val score: Int) {
    NONE(0),
    PARTIAL(1),
    EXACT(2),
}

data class ChapterCandidate(
    val index: Int,
    val title: String,
    val url: String,
    val isVolume: Boolean = false,
)

data class ChapterMatchResult(
    val chapters: List<ChapterCandidate>,
    val granularityMismatch: Boolean = false,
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

    fun matchAuthorLevel(
        candidateAuthor: String?,
        benchmarkAuthor: String?,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): AuthorMatchLevel {
        if (benchmarkAuthor.isNullOrBlank() || candidateAuthor.isNullOrBlank()) {
            return AuthorMatchLevel.NONE
        }
        val normCandidate = normalizeAuthor(candidateAuthor, toSimplified)
        val normBenchmark = normalizeAuthor(benchmarkAuthor, toSimplified)
        if (normCandidate.isEmpty() || normBenchmark.isEmpty()) return AuthorMatchLevel.NONE
        return when {
            normCandidate == normBenchmark -> AuthorMatchLevel.EXACT
            normCandidate.contains(normBenchmark) || normBenchmark.contains(normCandidate) ->
                AuthorMatchLevel.PARTIAL
            else -> AuthorMatchLevel.NONE
        }
    }

    fun isAuthorMatch(
        candidateAuthor: String?,
        benchmarkAuthor: String?,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): Boolean {
        return matchAuthorLevel(candidateAuthor, benchmarkAuthor, toSimplified) != AuthorMatchLevel.NONE
    }

    /**
     * 按规范化书名精确过滤，并按作者精确匹配 > 部分匹配 > 无匹配的优先级截取候选书。
     */
    fun <T> selectCandidateBooks(
        candidates: List<T>,
        benchmarkBookName: String,
        benchmarkAuthor: String,
        maxCandidates: Int = 2,
        bookNameSelector: (T) -> String,
        authorSelector: (T) -> String?,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): List<T> {
        if (candidates.isEmpty() || maxCandidates <= 0) return emptyList()
        val normBenchmarkBook = normalizeBookTitle(benchmarkBookName, toSimplified)
        if (normBenchmarkBook.isEmpty()) return emptyList()
        val exactTitleBooks = candidates.filter {
            normalizeBookTitle(bookNameSelector(it), toSimplified) == normBenchmarkBook
        }
        if (exactTitleBooks.isEmpty()) return emptyList()
        val normBenchmarkAuthor = normalizeAuthor(benchmarkAuthor, toSimplified)
        val sorted = if (normBenchmarkAuthor.isNotEmpty()) {
            exactTitleBooks.sortedByDescending {
                matchAuthorLevel(authorSelector(it), benchmarkAuthor, toSimplified).score
            }
        } else {
            exactTitleBooks
        }
        return sorted.take(maxCandidates)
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
            if (chapterNumber != null || rest.isNotEmpty()) {
                working = rest
            }
        }

        // 先连续剥离尾部非分页括号附注（例如 "(1/2)（求月票）" 先剥 "（求月票）"），再提取分页标记
        repeat(3) {
            val match = trailingBracketRegex.find(working) ?: return@repeat
            working = working.substring(0, match.range.first).trim()
        }

        var splitIndex: Int? = null
        var splitTotal: Int? = null
        var splitIsChinese = false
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
                splitIsChinese = splitIndex != null
            }
            working = working.substring(0, splitMatch.range.first).trim()
        }

        // 若剥离分页标记后仍残留括号附注，再清一轮
        repeat(2) {
            val match = trailingBracketRegex.find(working) ?: return@repeat
            working = working.substring(0, match.range.first).trim()
        }

        val cleanCoreTitle = ContentNormalizer.extractEffectiveChars(working)
        return ParsedChapterTitle(
            rawTitle = title,
            chapterNumber = chapterNumber,
            cleanCoreTitle = cleanCoreTitle,
            splitPartIndex = splitIndex,
            splitPartTotal = splitTotal,
            splitPartIsChinese = splitIsChinese,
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
        return matchTargetChaptersWithInfo(chapters, benchmarkTitle, toSimplified).chapters
    }

    /**
     * 三级匹配目标章节并返回单节/整章粒度是否不匹配，便于调用方将缺乏可比性的结果保留待复核。
     */
    fun matchTargetChaptersWithInfo(
        chapters: List<ChapterCandidate>,
        benchmarkTitle: String,
        toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
    ): ChapterMatchResult {
        val readable = chapters.filterNot { it.isVolume && it.url.startsWith(it.title) }
        if (readable.isEmpty()) return ChapterMatchResult(emptyList())

        val target = parseChapterTitle(benchmarkTitle, toSimplified)
        val parsedList = readable.map { it to parseChapterTitle(it.title, toSimplified) }

        // L1: 核心标题精确匹配
        if (target.cleanCoreTitle.isNotEmpty()) {
            val exactMatches = parsedList.filter { (_, parsed) ->
                parsed.cleanCoreTitle == target.cleanCoreTitle
            }
            if (exactMatches.isNotEmpty()) {
                val selected = selectBestMatchGroup(exactMatches, target)
                if (selected.chapters.isNotEmpty()) return selected
                // 当基准为单节且 L1 已命中同章号（或基准无章号）的分节集合但缺少目标分节时，
                // 不再跌落至 L2 模糊包含匹配，避免误命中其他无关完整章节。
                val hasAuthoritativeChapterHit = target.chapterNumber == null ||
                    exactMatches.any { it.second.chapterNumber == target.chapterNumber }
                if (hasAuthoritativeChapterHit) return ChapterMatchResult(emptyList())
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
                val selected = selectBestMatchGroup(topMatches, target)
                if (selected.chapters.isNotEmpty()) return selected
                // 若 L2 仅命中了其他章号且分节不匹配，继续跌落 L3 按章号兜底
                val hasAuthoritativeChapterHit = target.chapterNumber == null ||
                    topMatches.any { it.second.chapterNumber == target.chapterNumber }
                if (hasAuthoritativeChapterHit) return ChapterMatchResult(emptyList())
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

        return ChapterMatchResult(emptyList())
    }

    private fun selectBestMatchGroup(
        matches: List<Pair<ChapterCandidate, ParsedChapterTitle>>,
        target: ParsedChapterTitle,
    ): ChapterMatchResult {
        if (matches.isEmpty()) return ChapterMatchResult(emptyList())

        // 单节基准（如「第7章 归途(1/3)」或「第7章 归途（下）」）：匹配对应单节，不拼接多节
        if (target.splitPartIndex != null) {
            return selectSingleSplitPart(matches, target)
        }

        // 完整章节基准：若基准包含章号且存在同章号候选，先限定在同章号集合内选择，避免被其他章号的同名分节抢占
        val pool = if (target.chapterNumber != null) {
            val sameNumber = matches.filter { it.second.chapterNumber == target.chapterNumber }
            if (sameNumber.isNotEmpty()) sameNumber else matches
        } else {
            matches
        }

        // 完整章节优先匹配未分拆的完整章节（目录靠后者优先于顶部“最新章节”重复区）
        val unsplitMatches = pool.filter { it.second.splitPartIndex == null }
        if (unsplitMatches.isNotEmpty()) {
            val bestUnsplit = unsplitMatches.sortedWith(
                compareByDescending<Pair<ChapterCandidate, ParsedChapterTitle>> {
                    target.chapterNumber != null && it.second.chapterNumber == target.chapterNumber
                }.thenByDescending { it.first.index }
            ).first()
            return ChapterMatchResult(listOf(bestUnsplit.first), granularityMismatch = false)
        }

        // 仅存在分拆子章 (1/N)/(2/N) 或 (上)/(中)/(下) 时，按同核心标题、同章号、同分节样式/总数聚合成连续相邻组
        val splitCandidates = pool.filter { it.second.splitPartIndex != null }
            .sortedBy { it.first.index }
        if (splitCandidates.isNotEmpty()) {
            val groups = ArrayList<MutableList<Pair<ChapterCandidate, ParsedChapterTitle>>>()
            for (entry in splitCandidates) {
                val lastGroup = groups.lastOrNull()
                if (lastGroup != null &&
                    lastGroup.last().second.cleanCoreTitle == entry.second.cleanCoreTitle &&
                    lastGroup.last().second.chapterNumber == entry.second.chapterNumber &&
                    lastGroup.last().second.splitPartTotal == entry.second.splitPartTotal &&
                    lastGroup.last().second.splitPartIsChinese == entry.second.splitPartIsChinese &&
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
                val firstParsed = bestGroup.first().second
                val expectedTotal = firstParsed.splitPartTotal ?: 3
                val selectedEntries = bestGroup
                    .sortedBy { it.second.splitPartIndex }
                    .take(minOf(expectedTotal, 3))
                val isIncomplete = if (firstParsed.splitPartIsChinese) {
                    selectedEntries.size < 2
                } else {
                    firstParsed.splitPartTotal != null && selectedEntries.size < firstParsed.splitPartTotal
                }
                return ChapterMatchResult(
                    chapters = selectedEntries.map { it.first },
                    granularityMismatch = isIncomplete,
                )
            }
        }

        return ChapterMatchResult(listOf(pool.maxBy { it.first.index }.first), granularityMismatch = false)
    }

    private fun selectSingleSplitPart(
        matches: List<Pair<ChapterCandidate, ParsedChapterTitle>>,
        target: ParsedChapterTitle,
    ): ChapterMatchResult {
        val pool = if (target.chapterNumber != null) {
            val sameNumber = matches.filter { it.second.chapterNumber == target.chapterNumber }
            if (sameNumber.isNotEmpty()) sameNumber else matches
        } else {
            matches
        }

        val hasChineseMiddleByChapter = pool
            .filter { it.second.splitPartIsChinese && it.second.splitPartIndex == 2 }
            .mapTo(HashSet()) { it.second.chapterNumber to it.second.cleanCoreTitle }

        val splitMatches = pool.mapNotNull { entry ->
            val parsed = entry.second
            val rank = splitPartMatchRank(
                candidate = parsed,
                target = target,
                candidateHasChineseMiddle = (parsed.chapterNumber to parsed.cleanCoreTitle) in hasChineseMiddleByChapter,
            )
            if (rank > 0) entry to rank else null
        }
        if (splitMatches.isNotEmpty()) {
            val best = splitMatches.sortedWith(
                compareByDescending<Pair<Pair<ChapterCandidate, ParsedChapterTitle>, Int>> { (entry, _) ->
                    target.chapterNumber != null && entry.second.chapterNumber == target.chapterNumber
                }.thenByDescending { (_, rank) -> rank }
                    .thenByDescending { (entry, _) -> entry.first.index }
            ).first().first
            return ChapterMatchResult(listOf(best.first), granularityMismatch = false)
        }

        // 若候选站点未拆节，回退到同章完整章节并标记单节/整章粒度不一致，由上层在不通过时保留待复核
        val unsplitMatches = pool.filter { it.second.splitPartIndex == null }
        if (unsplitMatches.isNotEmpty()) {
            val bestUnsplit = unsplitMatches.sortedWith(
                compareByDescending<Pair<ChapterCandidate, ParsedChapterTitle>> {
                    target.chapterNumber != null && it.second.chapterNumber == target.chapterNumber
                }.thenByDescending { it.first.index }
            ).first()
            return ChapterMatchResult(listOf(bestUnsplit.first), granularityMismatch = true)
        }
        return ChapterMatchResult(emptyList())
    }

    /**
     * 计算单节分拆匹配度：0 不匹配，1 兼容匹配（如 (上)/(下) 与 (1/2)/(2/2)），2 同序号匹配，3 完全匹配。
     */
    private fun splitPartMatchRank(
        candidate: ParsedChapterTitle,
        target: ParsedChapterTitle,
        candidateHasChineseMiddle: Boolean,
    ): Int {
        val candIdx = candidate.splitPartIndex ?: return 0
        val targetIdx = target.splitPartIndex ?: return 0
        if (candIdx == targetIdx) {
            return when {
                candidate.splitPartIsChinese == target.splitPartIsChinese &&
                    candidate.splitPartTotal == target.splitPartTotal -> 3
                candidate.splitPartTotal == target.splitPartTotal -> 2
                else -> 1
            }
        }
        // 兼容两段式（上/下）与（1/2 / 2/2）：parseChapterTitle 将“下”编码为 3/3
        val targetIsChineseLast = target.splitPartIsChinese && targetIdx == 3
        val candIsTwoPartLast = !candidate.splitPartIsChinese && candIdx == 2 && candidate.splitPartTotal == 2
        if (targetIsChineseLast && candIsTwoPartLast) return 1

        val candIsChineseLast = candidate.splitPartIsChinese && candIdx == 3 && !candidateHasChineseMiddle
        val targetIsTwoPartLast = !target.splitPartIsChinese && targetIdx == 2 && target.splitPartTotal == 2
        if (candIsChineseLast && targetIsTwoPartLast) return 1

        return 0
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
