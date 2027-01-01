package io.legado.app.help.ai

import com.google.gson.Gson
import com.google.gson.JsonObject

/**
 * 前文章节片段，用于在提示词中提供紧邻前文上下文。
 */
data class PreviousChapterExcerpt(
    val index: Int,
    val title: String,
    val content: String,
)

/**
 * 待校对或已校对的文本分片，同时记录该分片与前一片段在原文中的原始分隔符（如 `"\n"` 或 `""`），
 * 合并时按原始边界拼回，确保单段拆分或重试拆分不引入多余换行。
 */
data class ProofreadChunk(
    val content: String,
    val separatorBefore: String = "",
)

/**
 * 断流续写拼接结果：若首尾出现无法可靠判定的重复片段，标记 [hasAmbiguousOverlap] 交由上层中止自动覆盖。
 */
data class ContinuationMergeResult(
    val merged: String,
    val hasAmbiguousOverlap: Boolean = false,
)

/**
 * AI 单次校对解析结果。
 */
data class ParsedProofreadResponse(
    val proofreadContent: String,
    val changeSummary: String,
    val contextDelta: BookContextDelta,
    val thinkingContent: String = "",
    val wasTruncated: Boolean = false,
    val emptyMarkedContent: Boolean = false,
)

/**
 * 实验性补丁模式下的单段落记录，保留该段前原有的精确换行分隔符。
 */
data class NumberedParagraph(
    val index: Int,
    val text: String,
    val separatorBefore: String,
)

/**
 * 按段落编号拆分后的文档结构，保证零修改还原时与原文逐字一致（含首尾空白与空行）。
 */
data class NumberedParagraphDocument(
    val paragraphs: List<NumberedParagraph>,
    val trailingSeparator: String,
)

/**
 * 实验性补丁模式的解析与本地应用结果。
 */
data class PatchApplyResult(
    val success: Boolean,
    val content: String = "",
    val changeSummary: String = "",
    val contextDelta: BookContextDelta = BookContextDelta(),
    val thinkingContent: String = "",
    val appliedEditCount: Int = 0,
    val reordered: Boolean = false,
    val errorReason: String = "",
)

/**
 * AI 校对协议工具：负责 URL 规范化、提示词构建、长章分段与结构化响应解析。
 * 纯 Kotlin 实现，不依赖 Android 运行时，便于单元测试覆盖。
 */
object AiProofreadProtocol {
    const val CONTENT_START = "<<<PROOFREAD_CONTENT>>>"
    const val CONTENT_END = "<<<END_PROOFREAD_CONTENT>>>"
    const val PATCH_START = "<<<PATCH_JSON>>>"
    const val PATCH_END = "<<<END_PATCH_JSON>>>"
    const val SUMMARY_START = "<<<CHANGE_SUMMARY>>>"
    const val SUMMARY_END = "<<<END_CHANGE_SUMMARY>>>"
    const val CONTEXT_START = "<<<CONTEXT_UPDATE>>>"
    const val CONTEXT_END = "<<<END_CONTEXT_UPDATE>>>"
    const val DEFAULT_MAX_CHUNK_CHARS = 4000
    const val CHUNK_TAIL_TOLERANCE_RATIO = 0.15
    const val MAX_CHUNK_TAIL_TOLERANCE_CHARS = 600

    private val gson = Gson()
    private val thinkBlockRegex = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)

    /**
     * 规范化 OpenAI 兼容接口地址：
     * - 已包含 `/chat/completions` 直接返回
     * - 以 `/v1` 结尾则补全 `/chat/completions`
     * - 其他基础域名则补全 `/v1/chat/completions`
     */
    fun normalizeChatCompletionsUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return AiProofreadConfig.DEFAULT_API_URL
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed
            trimmed.endsWith("/v1") -> "$trimmed/chat/completions"
            trimmed.contains("/v1/") -> "$trimmed/chat/completions"
            else -> "$trimmed/v1/chat/completions"
        }
    }

    /**
     * 规范化 OpenAI 兼容模型列表接口地址（`/v1/models`）。
     */
    fun normalizeModelsUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return normalizeModelsUrl(AiProofreadConfig.DEFAULT_API_URL)
        return when {
            trimmed.endsWith("/models") -> trimmed
            trimmed.endsWith("/chat/completions") ->
                trimmed.removeSuffix("/chat/completions") + "/models"
            trimmed.endsWith("/completions") ->
                trimmed.removeSuffix("/completions") + "/models"
            trimmed.endsWith("/v1") -> "$trimmed/models"
            trimmed.contains("/v1/") -> trimmed.substringBefore("/v1/") + "/v1/models"
            else -> "$trimmed/v1/models"
        }
    }

    /**
     * 构建 System Prompt，明确要求结合前文设定校对错字、漏字、句意残缺与段落/句子乱序，
     * 并严格禁止无故扩写、删减或改变原作者文风。
     */
    fun buildSystemPrompt(
        autoExtractContext: Boolean,
        customPrompt: String = "",
    ): String {
        val sb = StringBuilder()
        sb.appendLine("你是一位严谨的中文小说专业校对编辑。你的任务是结合前文背景与人物/关系/地点/物品设定，对当前章节正文进行精准校对。")
        sb.appendLine()
        sb.appendLine("【校对范围】")
        sb.appendLine("1. 错别字与 OCR 误识别：修正形近字、音近字、明显错字，以及与前文不一致的人名、称呼、地名、门派/机构名、物品/功法名。")
        sb.appendLine("2. 漏字与多字：补全明显缺失的字词或标点，删除因抓取/排版错误产生的多余乱码或重复字词。")
        sb.appendLine("3. 句意不完整：修复语句断裂、主谓残缺或明显截断导致的病句，使其自然通顺。")
        sb.appendLine("4. 结构与顺序错乱：若某段内部句子顺序被打乱、段落错位拼接、或同一句/段异常重复，结合上下文逻辑恢复正确顺序与分段。")
        sb.appendLine()
        sb.appendLine("【严格约束】")
        sb.appendLine("- 必须忠实于原作剧情与作者文风，禁止无故润色、扩写、改写或删减原本通顺的句子。")
        sb.appendLine("- 如果原文某段没有明显错误，必须原样保留。")
        sb.appendLine("- 保持清晰的段落换行，不要在正文中输出标题行或额外解释。")
        if (customPrompt.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("【用户附加要求】")
            sb.appendLine(customPrompt.trim())
        }
        sb.appendLine()
        sb.appendLine("【输出格式要求】")
        sb.appendLine("请严格按照以下标记区块输出，不要省略标记：")
        sb.appendLine(CONTENT_START)
        sb.appendLine("（这里放校对后的完整章节正文，直接输出正文段落）")
        sb.appendLine(CONTENT_END)
        sb.appendLine(SUMMARY_START)
        sb.appendLine("（逐条具体列出每一处修改，格式如：- [错字] “原文” -> “校对后”；只要正文有改动就必须列出对应修改点，严禁有改动却写“未发现明显错误”；仅当正文一字未改时才写“未发现明显错误”）")
        sb.appendLine(SUMMARY_END)
        if (autoExtractContext) {
            sb.appendLine(CONTEXT_START)
            sb.appendLine("{\"characters\":[\"仅填本章新出现或设定有补充的人物：身份/称呼\"],\"relationships\":[\"人物A与人物B：关系\"],\"locations\":[\"地点名：说明\"],\"items\":[\"物品/功法/专有名词：说明\"],\"plotSummary\":\"本章关键剧情一两句话概要\"}")
            sb.appendLine(CONTEXT_END)
        }
        return sb.toString().trim()
    }

    /**
     * 构建 User Prompt，整合书籍信息、已沉淀前文档案、书籍备忘录、前 N 章原文片段与当前待校对章节。
     */
    fun buildUserPrompt(
        bookName: String,
        author: String,
        chapterTitle: String,
        chapterContent: String,
        bookContext: BookProofreadContext?,
        bookMemo: String?,
        previousChapters: List<PreviousChapterExcerpt>,
        chunkIndex: Int = 0,
        totalChunks: Int = 1,
    ): String {
        val sb = StringBuilder()
        sb.append("《").append(bookName).append("》")
        if (author.isNotBlank()) {
            sb.append(" 作者：").append(author)
        }
        sb.appendLine()
        sb.append("当前章节：").append(chapterTitle)
        if (totalChunks > 1) {
            sb.append("（第 ").append(chunkIndex + 1).append('/').append(totalChunks).append(" 段）")
        }
        sb.appendLine()

        val contextText = bookContext?.toPromptTextForChapter(chapterContent).orEmpty()
        if (contextText.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== 已记录的前文设定（人物、关系、地址、物品与概要） ===")
            sb.appendLine(contextText)
        }

        if (!bookMemo.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("=== 读者书籍备忘录 ===")
            sb.appendLine(bookMemo.trim().take(1500))
        }

        if (previousChapters.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("=== 紧邻前文内容参考（仅作上下文参考，勿输出到校对正文中） ===")
            previousChapters.forEach { prev ->
                sb.appendLine("--- ${prev.title} ---")
                sb.appendLine(prev.content.trim())
            }
        }

        sb.appendLine()
        sb.appendLine("=== 待校对的当前章节正文 ===")
        sb.append(chapterContent)
        return sb.toString()
    }

    /**
     * 流式接收过程中的宽松预览解析，仅用于界面实时展示，不用于最终落盘校验。
     */
    fun parseStreamPreview(
        rawResponse: String,
        extraThinking: String = "",
    ): Pair<String, String> {
        val parsed = parseResponse(
            rawResponse = rawResponse,
            fallbackOriginal = "",
            extraThinking = extraThinking,
            finishReason = null,
            streamEndedCleanly = true,
        )
        return parsed.proofreadContent to parsed.thinkingContent
    }

    /**
     * 解析 AI 返回的完整结构化文本；保留 `<think>` 块与接口返回的思考过程，
     * 并结合 finish_reason、流完整性和正文起止标记判断结果是否被截断。
     */
    fun parseResponse(
        rawResponse: String,
        fallbackOriginal: String,
        extraThinking: String = "",
        finishReason: String? = null,
        streamEndedCleanly: Boolean = true,
    ): ParsedProofreadResponse {
        val inlineThinking = thinkBlockRegex.findAll(rawResponse)
            .map { match ->
                match.value
                    .replace(Regex("^</?think>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("</think>$", RegexOption.IGNORE_CASE), "")
                    .trim()
            }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")

        val combinedThinking = listOf(extraThinking.trim(), inlineThinking)
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n\n")

        val cleanedRaw = thinkBlockRegex.replace(rawResponse, "")
        val cleanedTrimmed = cleanedRaw.trim()
        val lengthCut = finishReason.equals("length", ignoreCase = true)
        if (cleanedTrimmed.isEmpty()) {
            return ParsedProofreadResponse(
                proofreadContent = fallbackOriginal,
                changeSummary = "",
                contextDelta = BookContextDelta(),
                thinkingContent = combinedThinking,
                wasTruncated = lengthCut || !streamEndedCleanly,
            )
        }

        val hasContentStart = cleanedRaw.contains(CONTENT_START)
        val hasContentEnd = cleanedRaw.contains(CONTENT_END)
        val extractedContent = extractBlock(cleanedRaw, CONTENT_START, CONTENT_END)
        val extractedSummary = extractBlock(cleanedRaw, SUMMARY_START, SUMMARY_END)
            ?.trim()
            .orEmpty()
            .ifBlank {
                if (hasContentEnd) extractFallbackSummary(cleanedRaw, CONTENT_END) else ""
            }
        val extractedContextJson = extractBlock(cleanedRaw, CONTEXT_START, CONTEXT_END).orEmpty().trim()

        val emptyMarkedContent = hasContentStart && extractedContent.isNullOrBlank()
        val finalContent = when {
            hasContentStart -> if (emptyMarkedContent) {
                ""
            } else {
                stripFramingNewlines(extractedContent.orEmpty(), hasContentEnd, fallbackOriginal)
            }
            else -> extractUnmarkedContent(cleanedRaw, rawResponse, fallbackOriginal)
        }

        val incompleteMarkers = (hasContentStart && !hasContentEnd) || (!hasContentStart && hasContentEnd)
        val delta = parseContextDelta(extractedContextJson)
        return ParsedProofreadResponse(
            proofreadContent = finalContent,
            changeSummary = extractedSummary,
            contextDelta = delta,
            thinkingContent = combinedThinking,
            wasTruncated = incompleteMarkers || emptyMarkedContent || lengthCut || !streamEndedCleanly,
            emptyMarkedContent = emptyMarkedContent,
        )
    }

    internal fun extractBlock(text: String, startTag: String, endTag: String): String? {
        val start = text.indexOf(startTag)
        if (start < 0) return null
        val bodyStart = start + startTag.length
        val end = text.indexOf(endTag, bodyStart)
        return if (end >= 0) {
            text.substring(bodyStart, end)
        } else {
            // 如果模型在结尾漏掉了结束标记，尽量截取到下一个区块开始或文本末尾
            val nextMarker = listOf(CONTENT_START, SUMMARY_START, CONTEXT_START)
                .map { text.indexOf(it, bodyStart) }
                .filter { it >= 0 }
                .minOrNull()
            if (nextMarker != null) {
                text.substring(bodyStart, nextMarker)
            } else {
                text.substring(bodyStart)
            }
        }
    }

    /**
     * 仅剥离协议标记紧邻的至多一层外框换行，完整保留正文段首全角空格、缩进及末尾原有换行；
     * 当起止标记紧贴正文（无起始外框换行）且原文以换行结尾时，不得误删正文自带的末尾换行。
     */
    private fun stripFramingNewlines(
        raw: String,
        hasEndMarker: Boolean,
        fallbackOriginal: String,
    ): String {
        val hadLeadingFramingNewline = raw.startsWith("\r\n") || raw.startsWith("\n")
        var result = when {
            raw.startsWith("\r\n") -> raw.substring(2)
            raw.startsWith("\n") -> raw.substring(1)
            else -> raw
        }
        if (hasEndMarker) {
            val shouldStripTrailing = hadLeadingFramingNewline ||
                !fallbackOriginal.endsWith("\n") ||
                result.endsWith("\r\n\r\n") ||
                result.endsWith("\n\n")
            if (shouldStripTrailing) {
                result = when {
                    result.endsWith("\r\n") -> result.substring(0, result.length - 2)
                    result.endsWith("\n") -> result.substring(0, result.length - 1)
                    else -> result
                }
            }
        }
        return result
    }

    /**
     * 无区块标记回退时保留正文首尾全角缩进与末尾换行，仅在被 Markdown 代码块包裹时剥离外围围栏。
     */
    private fun extractUnmarkedContent(
        cleanedRaw: String,
        rawResponse: String,
        fallbackOriginal: String,
    ): String {
        if (cleanedRaw.isBlank()) return fallbackOriginal
        val stripped = if (cleanedRaw.trimStart().startsWith("```")) {
            stripCodeFence(cleanedRaw)
        } else if (
            rawResponse.contains("<think>", ignoreCase = true) &&
            !fallbackOriginal.startsWith("\n") &&
            !fallbackOriginal.startsWith("\r\n")
        ) {
            when {
                cleanedRaw.startsWith("\r\n") -> cleanedRaw.substring(2)
                cleanedRaw.startsWith("\n") -> cleanedRaw.substring(1)
                else -> cleanedRaw
            }
        } else {
            cleanedRaw
        }
        return stripped.ifBlank { fallbackOriginal }
    }

    internal fun parseContextDelta(rawJson: String): BookContextDelta {
        if (rawJson.isBlank()) return BookContextDelta()
        val jsonCandidate = stripCodeFence(rawJson)
        val startBrace = jsonCandidate.indexOf('{')
        val endBrace = jsonCandidate.lastIndexOf('}')
        if (startBrace < 0 || endBrace <= startBrace) return BookContextDelta()
        val slice = jsonCandidate.substring(startBrace, endBrace + 1)
        return runCatching {
            val obj = gson.fromJson(slice, JsonObject::class.java) ?: return BookContextDelta()
            BookContextDelta(
                characters = readStringList(obj, "characters"),
                relationships = readStringList(obj, "relationships"),
                locations = readStringList(obj, "locations"),
                items = readStringList(obj, "items"),
                plotSummary = obj.get("plotSummary")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty(),
            )
        }.getOrDefault(BookContextDelta())
    }

    private fun readStringList(obj: JsonObject, key: String): List<String> {
        val elem = obj.get(key) ?: return emptyList()
        if (!elem.isJsonArray) return emptyList()
        return elem.asJsonArray.mapNotNull { item ->
            item.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    private fun stripCodeFence(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewLine = trimmed.indexOf('\n')
        if (firstNewLine < 0) return trimmed
        val body = trimmed.substring(firstNewLine + 1)
        return body.removeSuffix("```").trim()
    }

    /**
     * 当单章字数超过单次安全输出上限（默认 4000 字）时，优先按段落换行、其次按句末标点拆分，
     * 严格避开 UTF-16 代理对边界并记录每处切点的原始分隔符，避免超长单段拆分丢字或凭空多出换行。
     * 开启 [allowSoftTolerance] 时：
     * 1. 剩余字数超出上限不超过 15%（最多 600 字，如 4000 上限下 ≤ 4600 字）时合并整发，避免切出短尾巴；
     * 2. 必须拆分时按所需段数尽量均分，避免前重后轻。
     */
    fun splitChapterIntoProofreadChunks(
        content: String,
        maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
        allowSoftTolerance: Boolean = true,
    ): List<ProofreadChunk> {
        if (maxChunkChars <= 0 || content.length <= maxChunkChars) {
            return listOf(ProofreadChunk(content = content, separatorBefore = ""))
        }
        val tailTolerance = if (allowSoftTolerance) {
            (maxChunkChars * CHUNK_TAIL_TOLERANCE_RATIO).toInt()
                .coerceIn(0, MAX_CHUNK_TAIL_TOLERANCE_CHARS)
        } else {
            0
        }
        val softLimit = maxChunkChars + tailTolerance
        if (content.length <= softLimit) {
            return listOf(ProofreadChunk(content = content, separatorBefore = ""))
        }
        val chunks = ArrayList<ProofreadChunk>()
        var start = 0
        val len = content.length
        var pendingSeparator = ""
        while (start < len) {
            val remaining = len - start
            if (remaining <= softLimit) {
                chunks.add(ProofreadChunk(content.substring(start), pendingSeparator))
                break
            }
            val targetLimit = if (allowSoftTolerance) {
                val chunksNeeded = ((remaining + maxChunkChars - 1) / maxChunkChars).coerceAtLeast(2)
                val balancedTarget = (remaining + chunksNeeded - 1) / chunksNeeded
                balancedTarget.coerceIn((maxChunkChars / 2).coerceAtLeast(1), maxChunkChars)
            } else {
                maxChunkChars
            }
            val rawLimit = (start + targetLimit).coerceAtMost(len)
            val safeLimit = adjustCutForSurrogatePair(content, rawLimit, start)
            val minCut = start + (targetLimit / 2)
            val (pieceEnd, nextSeparator, nextStart) = findBestSplitPoint(content, start, minCut, safeLimit)
            chunks.add(ProofreadChunk(content.substring(start, pieceEnd), pendingSeparator))
            pendingSeparator = nextSeparator
            start = nextStart
        }
        return chunks
    }

    /**
     * 按各分片记录的原始边界分隔符拼接校对结果，保证逐段原样返回时与原文逐字一致。
     */
    fun joinProofreadChunks(chunks: List<ProofreadChunk>): String = buildString {
        chunks.forEachIndexed { index, chunk ->
            if (index > 0) append(chunk.separatorBefore)
            append(chunk.content)
        }
    }

    /**
     * 兼容调用入口：仅返回分段文本列表。
     */
    fun splitChapterIntoChunks(
        content: String,
        maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
        allowSoftTolerance: Boolean = true,
    ): List<String> = splitChapterIntoProofreadChunks(content, maxChunkChars, allowSoftTolerance).map { it.content }

    /**
     * 当长段（> [minChunkChars] 字）触发 finish_reason=length 时，避开 UTF-16 代理对二分拆小重试，
     * 并保留原始边界分隔符。短章（<= [minChunkChars]）返回 null，交由上层直接判失败以保留截断拦截保护。
     */
    internal fun splitChunkInHalf(
        chunk: ProofreadChunk,
        minChunkChars: Int = 800,
    ): List<ProofreadChunk>? {
        val text = chunk.content
        if (text.length <= minChunkChars) return null
        val rawMid = (text.length / 2).coerceAtLeast(1)
        val safeMid = adjustCutForSurrogatePair(text, rawMid, 0)
        if (safeMid <= 0 || safeMid >= text.length) return null
        val minCut = (text.length / 4).coerceAtLeast(1)
        val (pieceEnd, innerSeparator, nextStart) = findBestSplitPoint(text, 0, minCut, safeMid)
        if (pieceEnd <= 0 || nextStart >= text.length) return null
        val first = text.substring(0, pieceEnd)
        val second = text.substring(nextStart)
        if (first.isEmpty() || second.isEmpty()) return null
        return listOf(
            ProofreadChunk(content = first, separatorBefore = chunk.separatorBefore),
            ProofreadChunk(content = second, separatorBefore = innerSeparator),
        )
    }

    internal fun splitChunkInHalf(
        chunk: String,
        minChunkChars: Int = 800,
    ): List<String>? = splitChunkInHalf(ProofreadChunk(chunk), minChunkChars)?.map { it.content }

    /**
     * 避开 UTF-16 代理对（高代理 + 低代理）切分：若切点落在代理对中间，优先向前退 1 个代码单元，
     * 确保生僻字/扩展区汉字/Emoji 完整保留在同一分片内。
     */
    private fun adjustCutForSurrogatePair(text: String, proposedCut: Int, start: Int): Int {
        var cut = proposedCut.coerceIn(start + 1, text.length)
        if (cut < text.length && cut > 0 &&
            Character.isHighSurrogate(text[cut - 1]) &&
            Character.isLowSurrogate(text[cut])
        ) {
            cut = if (cut - 1 > start) cut - 1 else (cut + 1).coerceAtMost(text.length)
        }
        return cut
    }

    private data class SplitPoint(
        val pieceEnd: Int,
        val separator: String,
        val nextStart: Int,
    )

    /**
     * 在 `[minCut, safeLimit]` 范围内依次优先选择：段落换行边界 -> 句末标点 -> 代理对安全的硬切点。
     */
    private fun findBestSplitPoint(
        text: String,
        start: Int,
        minCut: Int,
        safeLimit: Int,
    ): SplitPoint {
        val effectiveMin = minCut.coerceIn(start + 1, safeLimit)
        // 0. 若上限切点恰好紧贴段落换行（如 2200 字后紧跟 \n　　），直接以该换行作为边界分隔符
        if (safeLimit > start && safeLimit < text.length && (text[safeLimit] == '\n' || text[safeLimit] == '\r')) {
            var sepEnd = safeLimit
            while (sepEnd < text.length && (text[sepEnd] == '\r' || text[sepEnd] == '\n')) {
                sepEnd++
            }
            if (sepEnd < text.length) {
                return SplitPoint(
                    pieceEnd = safeLimit,
                    separator = text.substring(safeLimit, sepEnd),
                    nextStart = sepEnd,
                )
            }
        }
        // 1. 优先在段落换行处切分，并记录完整的连续换行作为分隔符
        for (i in safeLimit downTo effectiveMin) {
            if (text[i - 1] == '\n') {
                var sepStart = i - 1
                while (sepStart > start && (text[sepStart - 1] == '\r' || text[sepStart - 1] == '\n')) {
                    sepStart--
                }
                var sepEnd = i
                while (sepEnd < text.length && (text[sepEnd] == '\r' || text[sepEnd] == '\n')) {
                    sepEnd++
                }
                if (sepStart > start && sepEnd < text.length) {
                    return SplitPoint(
                        pieceEnd = sepStart,
                        separator = text.substring(sepStart, sepEnd),
                        nextStart = sepEnd,
                    )
                }
            }
        }
        // 2. 其次在句末标点处切分（不额外插入换行）
        for (i in safeLimit downTo effectiveMin) {
            val ch = text[i - 1]
            if (ch == '。' || ch == '！' || ch == '？' || ch == '；' || ch == '.' || ch == '!' || ch == '?') {
                val safeCut = adjustCutForSurrogatePair(text, i, start)
                if (safeCut > start && safeCut < text.length) {
                    return SplitPoint(pieceEnd = safeCut, separator = "", nextStart = safeCut)
                }
            }
        }
        // 3. 兜底使用已校验 UTF-16 代理对安全的切点（不插入换行）
        return SplitPoint(pieceEnd = safeLimit, separator = "", nextStart = safeLimit)
    }

    /**
     * 计算校对前后的字数与段落变更统计，供 UI 展示。
     */
    fun buildDiffSummaryLine(original: String, proofread: String): String {
        val origParas = original.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val newParas = proofread.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val changedParas = countChangedParagraphs(origParas, newParas)
        val charDelta = proofread.length - original.length
        val deltaText = when {
            charDelta > 0 -> "+$charDelta"
            else -> charDelta.toString()
        }
        return "原文 ${original.length} 字 → 校对后 ${proofread.length} 字（$deltaText），变动段落约 $changedParas 处"
    }

    private fun countChangedParagraphs(orig: List<String>, updated: List<String>): Int {
        val origSet = orig.toHashSet()
        val updatedSet = updated.toHashSet()
        val removed = orig.count { it !in updatedSet }
        val added = updated.count { it !in origSet }
        return maxOf(removed, added)
    }

    /**
     * 提取接口地址的主机名用于发送前向读者展示目标。
     */
    fun formatTargetHost(apiUrl: String): String {
        val normalized = normalizeChatCompletionsUrl(apiUrl)
        return runCatching {
            val uri = java.net.URI(normalized)
            val host = uri.host.orEmpty()
            if (uri.port > 0) "$host:${uri.port}" else host
        }.getOrDefault(normalized).ifBlank { normalized }
    }

    /**
     * 严格检测单段校对结果是否被截断或断流：
     * - 任意长度章节，只要触发 finish_reason=length、中途 EOF 断流、或正文起止标记不完整，均判定为截断；
     * - 即使标记完整，只要输出字数异常骤降（不足原文 72%，涵盖短章），也判定为截断。
     */
    fun isLikelyTruncated(originalChunk: String, parsed: ParsedProofreadResponse): Boolean {
        if (parsed.wasTruncated) return true
        val origLen = originalChunk.trim().length
        val outLen = parsed.proofreadContent.trim().length
        if (origLen == 0) return false
        if (outLen == 0) return true
        if (origLen >= 10 && outLen < (origLen * 0.72).toInt()) return true
        return false
    }

    /**
     * 当模型漏写 `<<<CHANGE_SUMMARY>>>` 标记但已在正文/补丁结束标记后直接输出修改说明时，
     * 安全提取结束标记至 `<<<CONTEXT_UPDATE>>>`（或文本末尾）之间的可读说明文本。
     */
    internal fun extractFallbackSummary(cleanedRaw: String, afterTag: String): String {
        val endIdx = cleanedRaw.indexOf(afterTag)
        if (endIdx < 0) return ""
        val afterStart = endIdx + afterTag.length
        val contextStart = cleanedRaw.indexOf(CONTEXT_START, afterStart)
        val rawSlice = if (contextStart >= 0) {
            cleanedRaw.substring(afterStart, contextStart)
        } else {
            cleanedRaw.substring(afterStart)
        }
        val withoutMarkers = rawSlice
            .replace(SUMMARY_START, "")
            .replace(SUMMARY_END, "")
            .replace(CONTEXT_END, "")
            .trim()
        if (withoutMarkers.isEmpty()) return ""
        val unfenced = stripCodeFence(withoutMarkers).trim()
        if (unfenced.isEmpty() || unfenced.startsWith("{")) return ""
        val lines = unfenced.lines().map { it.trimEnd() }.dropWhile { it.isBlank() }.toMutableList()
        if (lines.isNotEmpty()) {
            val firstNormalized = lines.first()
                .trim()
                .trimStart('#', '*', '-', '•', ' ')
                .trimEnd(':', '：', '*', ' ')
                .lowercase()
            if (firstNormalized in SUMMARY_HEADING_LABELS) {
                lines.removeAt(0)
            }
        }
        val result = lines.dropWhile { it.isBlank() }.joinToString("\n").trim()
        return if (result.isEmpty() || result.startsWith("{")) "" else result
    }

    private val SUMMARY_HEADING_LABELS = setOf(
        "修改说明",
        "修改摘要",
        "变更说明",
        "校对说明",
        "修改记录",
        "change summary",
        "changes",
    )

    private val NO_CHANGE_PLACEHOLDERS = setOf(
        "未发现明显错误",
        "未发现明显错漏",
        "未发现错误",
        "无明显错误",
        "无明显错漏",
        "无明显错漏，未作修改",
        "无明显错漏,未作修改",
        "未作修改",
        "无修改",
        "无需修改",
        "没有明显错误",
        "没有修改",
        "无改动",
        "无需改动",
        "正文无修改",
        "no changes",
        "no obvious errors",
    )

    /**
     * 判断 AI 返回的修改说明是否仅为“无修改”占位语。
     */
    fun isNoChangePlaceholder(summary: String): Boolean {
        val normalized = summary.trim()
            .removePrefix("-").removePrefix("•").removePrefix("*").trim()
            .trimEnd('。', '.', '！', '!', '；', ';', '，', ',')
            .lowercase()
        if (normalized.isEmpty()) return true
        return normalized in NO_CHANGE_PLACEHOLDERS
    }

    /**
     * 当 AI 未详细列出修改点但正文存在改动时，在本地按段落生成简明“原文 -> 校对后”对比清单。
     */
    fun buildLocalDiffDetails(
        original: String,
        proofread: String,
        maxItems: Int = 12,
    ): String {
        val origParas = original.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val newParas = proofread.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val details = ArrayList<String>()
        if (origParas.size == newParas.size) {
            for (i in origParas.indices) {
                if (origParas[i] != newParas[i]) {
                    details.add(formatParagraphDiff(origParas[i], newParas[i]))
                    if (details.size >= maxItems) break
                }
            }
        } else {
            val origSet = origParas.toHashSet()
            val newSet = newParas.toHashSet()
            val removed = origParas.filter { it !in newSet }
            val added = newParas.filter { it !in origSet }
            val pairCount = minOf(removed.size, added.size, maxItems)
            for (i in 0 until pairCount) {
                details.add(formatParagraphDiff(removed[i], added[i]))
            }
            if (details.size < maxItems && removed.size > pairCount) {
                details.add("- [段落删减/合并] 共减少 ${removed.size - pairCount} 段")
            } else if (details.size < maxItems && added.size > pairCount) {
                details.add("- [段落拆分/新增] 共增加 ${added.size - pairCount} 段")
            }
        }
        if (details.isEmpty()) {
            return if (original != proofread) {
                "（AI 未返回详细说明，以下为本地自动对比摘要）\n- [排版/空白] 调整了段落换行或首尾空白"
            } else {
                ""
            }
        }
        val header = "（AI 未返回详细说明，以下为本地自动对比摘要）"
        return (listOf(header) + details).joinToString("\n")
    }

    private fun formatParagraphDiff(before: String, after: String): String {
        var prefixLen = 0
        val minLen = minOf(before.length, after.length)
        while (prefixLen < minLen && before[prefixLen] == after[prefixLen]) {
            prefixLen++
        }
        var suffixLen = 0
        while (suffixLen < minLen - prefixLen &&
            before[before.length - 1 - suffixLen] == after[after.length - 1 - suffixLen]
        ) {
            suffixLen++
        }
        val context = 6
        val startBefore = (prefixLen - context).coerceAtLeast(0)
        val endBefore = (before.length - suffixLen + context).coerceAtMost(before.length)
        val startAfter = (prefixLen - context).coerceAtLeast(0)
        val endAfter = (after.length - suffixLen + context).coerceAtMost(after.length)

        val snipBefore = clipSnippet(before, startBefore, endBefore)
        val snipAfter = clipSnippet(after, startAfter, endAfter)
        return "- [自动对比] “$snipBefore” -> “$snipAfter”"
    }

    private fun clipSnippet(text: String, start: Int, end: Int, maxLen: Int = 36): String {
        val raw = text.substring(start, end.coerceAtLeast(start))
        val clipped = if (raw.length > maxLen) raw.take(maxLen) + "…" else raw
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < text.length && !clipped.endsWith("…")) "…" else ""
        return "$prefix$clipped$suffix"
    }

    /**
     * 构建断流续写提示词：当流式传输因网络中断（如 Software caused connection abort）而中途断开时，
     * 携带已接收的助手输出作为上一轮消息，要求模型从断点紧接输出剩余内容与结束标记。
     */
    fun buildContinueUserPrompt(
        partialResponse: String,
        requireContextBlock: Boolean,
        isLengthLimit: Boolean = false,
    ): String {
        val tailAnchor = partialResponse.takeLast(120)
        val closingMarkers = buildString {
            append(CONTENT_END)
            append("、")
            append(SUMMARY_START)
            append("…")
            append(SUMMARY_END)
            if (requireContextBlock) {
                append("、")
                append(CONTEXT_START)
                append("…")
                append(CONTEXT_END)
            }
        }
        val reasonLine = if (isLengthLimit) {
            "上一段输出因达到单次输出长度上限（finish_reason=length）在以下位置截断："
        } else {
            "上一段输出因网络连接中断在以下位置戛然而止："
        }
        return buildString {
            appendLine(reasonLine)
            appendLine("```")
            appendLine(tailAnchor)
            appendLine("```")
            appendLine("请严格紧接断点继续输出剩余部分：")
            appendLine("1. 不要重复已经输出的内容，也不要重新输出 $CONTENT_START。")
            appendLine("2. 直接从中断处续写剩余校对正文，并补全后续未完成的区块与结束标记（$closingMarkers）。")
        }.trim()
    }

    /**
     * 拼接断流前已接收内容与续写内容，仅安全剥离重复的协议起始标记；
     * 若正文首尾出现相同片段：
     * - 若原文中本身就存在成对重复（`overlap + overlap`），保留完整拼接不误删；
     * - 否则无法可靠判定是模型重复输出还是正文固有叠词，标记 [ContinuationMergeResult.hasAmbiguousOverlap] 由上层保留原文并中止自动覆盖。
     */
    fun mergeStreamContinuationChecked(
        existing: String,
        continuation: String,
        originalChunk: String? = null,
    ): ContinuationMergeResult {
        if (existing.isEmpty()) return ContinuationMergeResult(continuation)
        if (continuation.isEmpty()) return ContinuationMergeResult(existing)

        var next = continuation
        if (existing.contains(CONTENT_START)) {
            val trimmedNext = next.trimStart()
            if (trimmedNext.startsWith(CONTENT_START)) {
                next = trimmedNext.removePrefix(CONTENT_START).removePrefix("\r\n").removePrefix("\n")
            }
        }
        if (next.isEmpty()) return ContinuationMergeResult(existing)

        val overlap = findBoundaryOverlap(existing, next)
        if (overlap != null) {
            val isLegitimateDoubledAtBreak = originalChunk != null &&
                isLegitimateDoubledAtBreakPoint(existing, next, overlap, originalChunk)
            return ContinuationMergeResult(
                merged = existing + next,
                hasAmbiguousOverlap = !isLegitimateDoubledAtBreak,
            )
        }
        return ContinuationMergeResult(merged = existing + next, hasAmbiguousOverlap = false)
    }

    /**
     * 仅在当前断点紧邻上下文（左右锚点）核验原文是否真实存在 `overlap + overlap` 成对叠词，
     * 避免章节其他位置恰好出现相同叠词时误放行续写重复片段。
     */
    private fun isLegitimateDoubledAtBreakPoint(
        existing: String,
        next: String,
        overlap: String,
        originalChunk: String,
    ): Boolean {
        val existingBody = if (existing.contains(CONTENT_START)) {
            val afterStart = existing.substringAfter(CONTENT_START)
            when {
                afterStart.startsWith("\r\n") -> afterStart.substring(2)
                afterStart.startsWith("\n") -> afterStart.substring(1)
                else -> afterStart
            }
        } else {
            existing
        }
        var nextBody = next.substringBefore(CONTENT_END)
        if (next.contains(CONTENT_END) && !originalChunk.endsWith("\n")) {
            nextBody = when {
                nextBody.endsWith("\r\n") -> nextBody.substring(0, nextBody.length - 2)
                nextBody.endsWith("\n") -> nextBody.substring(0, nextBody.length - 1)
                else -> nextBody
            }
        }
        val exactMatch = existingBody.endsWith(overlap) && nextBody.startsWith(overlap)
        val trimmedExistingBody = existingBody.trimEnd()
        val trimmedNextBody = nextBody.trimStart('\r', '\n', ' ', '\t')
        val leftBase = if (exactMatch) {
            existingBody.dropLast(overlap.length)
        } else {
            trimmedExistingBody.dropLast(overlap.length)
        }
        val rightBase = if (exactMatch) {
            nextBody.drop(overlap.length)
        } else {
            trimmedNextBody.drop(overlap.length)
        }
        val leftAnchor = leftBase.takeLast(minOf(16, leftBase.length))
        val rightAnchor = rightBase.take(minOf(16, rightBase.length))
        if (exactMatch) {
            val expected = leftAnchor + overlap + overlap + rightAnchor
            return originalChunk.contains(expected)
        }
        val betweenWs = existingBody.substring(trimmedExistingBody.length) +
            nextBody.substring(0, nextBody.length - trimmedNextBody.length)
        return originalChunk.contains(leftAnchor + overlap + betweenWs + overlap + rightAnchor)
    }

    fun mergeStreamContinuation(
        existing: String,
        continuation: String,
        originalChunk: String? = null,
    ): String = mergeStreamContinuationChecked(existing, continuation, originalChunk).merged

    private fun findBoundaryOverlap(existing: String, next: String): String? {
        val maxOverlap = minOf(existing.length, next.length, 160)
        for (len in maxOverlap downTo 4) {
            val candidate = next.substring(0, len)
            if (existing.endsWith(candidate)) {
                return candidate
            }
        }
        val existingTrimEnd = existing.trimEnd()
        val nextTrimStart = next.trimStart('\r', '\n', ' ', '\t')
        val maxTrimmedOverlap = minOf(existingTrimEnd.length, nextTrimStart.length, 160)
        for (len in maxTrimmedOverlap downTo 4) {
            val candidate = nextTrimStart.substring(0, len)
            if (existingTrimEnd.endsWith(candidate)) {
                return candidate
            }
        }
        return null
    }

    /**
     * 将章节原文拆分为带编号的非空段落，并精确记录每段前后的换行分隔符，
     * 确保无修改还原时与原文逐字一致（保留段首缩进、空行与末尾换行）。
     */
    fun splitIntoNumberedParagraphs(content: String): NumberedParagraphDocument {
        val paragraphs = ArrayList<NumberedParagraph>()
        val len = content.length
        var pos = 0
        val sepBuf = StringBuilder()
        while (pos < len) {
            var lineEnd = pos
            while (lineEnd < len && content[lineEnd] != '\n' && content[lineEnd] != '\r') {
                lineEnd++
            }
            val lineText = content.substring(pos, lineEnd)
            var nlEnd = lineEnd
            if (nlEnd < len && content[nlEnd] == '\r') nlEnd++
            if (nlEnd < len && content[nlEnd] == '\n') nlEnd++
            val lineBreak = content.substring(lineEnd, nlEnd)

            if (lineText.isNotEmpty()) {
                paragraphs.add(
                    NumberedParagraph(
                        index = paragraphs.size,
                        text = lineText,
                        separatorBefore = sepBuf.toString(),
                    )
                )
                sepBuf.setLength(0)
                sepBuf.append(lineBreak)
            } else {
                sepBuf.append(lineBreak)
            }
            pos = nlEnd
        }
        return NumberedParagraphDocument(
            paragraphs = paragraphs,
            trailingSeparator = sepBuf.toString(),
        )
    }

    /**
     * 实验性局部补丁与段落纠序模式系统提示词：仅输出 JSON 补丁，不整章复述原文。
     */
    fun buildPatchSystemPrompt(
        customPrompt: String = "",
        includeContextExtraction: Boolean = true,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("你是一位专业的中文网络小说与出版级文本校对编辑（当前为实验性局部补丁模式）。")
        sb.appendLine("输入正文已按非空段落从 [0] 开始编号。请不要整章复述原文，仅输出需要修改的局部替换与（仅在确实错序时的）段落重排。")
        sb.appendLine()
        sb.appendLine("校对原则：")
        sb.appendLine("1. 忠于原文：只修正明显的错别字、漏字/多字、标点错误、明显语病、人名/称谓前后不一致，以及爬取导致的乱码或段落顺序错乱；禁止改写文风、扩写或删减剧情。")
        sb.appendLine("2. 精确定位：每条修改必须给出原始段落编号 p、原文中唯一出现的精确子串 find（尽量带 2~6 字上下文避免同段多处匹配）和替换文本 replace。")
        sb.appendLine("3. 段落纠序：仅当章节段落明显错乱时才输出 order 数组；order 必须是 0 到 N-1 的完整排列，不得遗漏或重复编号。顺序正常时省略 order 或输出 null。")
        sb.appendLine("4. edits 中的 p 始终指向重排前的原始段落编号；若整章无需修改，输出 \"edits\":[]。")
        if (customPrompt.isNotBlank()) {
            sb.appendLine("5. 读者补充校对要求：${customPrompt.trim()}")
        }
        sb.appendLine()
        sb.appendLine("严格按照以下区块标记输出（禁止输出 Markdown 代码块包裹标记）：")
        sb.appendLine(PATCH_START)
        sb.appendLine("{\"order\":null,\"edits\":[{\"p\":0,\"find\":\"原文错字片段\",\"replace\":\"修正后片段\"}]}")
        sb.appendLine(PATCH_END)
        sb.appendLine(SUMMARY_START)
        sb.appendLine("逐条简要列出本次修改；若未作修改请写“无明显错漏，未作修改”。")
        sb.appendLine(SUMMARY_END)
        if (includeContextExtraction) {
            sb.appendLine(CONTEXT_START)
            sb.appendLine("{\"characters\":[],\"relationships\":[],\"locations\":[],\"items\":[],\"plotSummary\":\"\"}")
            sb.appendLine(CONTEXT_END)
        }
        return sb.toString().trim()
    }

    /**
     * 实验性局部补丁模式用户提示词：按 [0] [1] ... 编号展示待校对段落。
     */
    fun buildPatchUserPrompt(
        bookName: String,
        author: String,
        chapterTitle: String,
        chapterContent: String,
        existingContext: BookProofreadContext?,
        bookMemo: String?,
        previousChapters: List<PreviousChapterExcerpt>,
    ): String {
        val doc = splitIntoNumberedParagraphs(chapterContent)
        val sb = StringBuilder()
        sb.appendLine("书名：$bookName")
        if (author.isNotBlank()) { sb.appendLine("作者：$author") }
        sb.appendLine("当前章节：$chapterTitle（共 ${doc.paragraphs.size} 段，编号 0~${(doc.paragraphs.size - 1).coerceAtLeast(0)}）")

        val contextBlock = existingContext?.toPromptTextForChapter(chapterContent).orEmpty()
        if (contextBlock.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== 本书已积累的前文档案（人物/关系/地点/物品/剧情） ===")
            sb.appendLine(contextBlock)
        }

        if (!bookMemo.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("=== 读者书籍备忘录 ===")
            sb.appendLine(bookMemo.trim().take(1500))
        }

        if (previousChapters.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("=== 紧邻前文内容参考（仅作上下文参考，勿输出到补丁中） ===")
            previousChapters.forEach { prev ->
                sb.appendLine("--- ${prev.title} ---")
                sb.appendLine(prev.content.trim())
            }
        }

        sb.appendLine()
        sb.appendLine("=== 待校对的当前章节（按段落编号） ===")
        doc.paragraphs.forEach { p ->
            sb.append('[').append(p.index).append("] ").appendLine(p.text)
        }
        return sb.toString().trimEnd()
    }

    /**
     * 严格解析并应用实验性补丁响应；任何格式错误、索引越界、非完整排列或片段无法唯一匹配都返回失败，
     * 供引擎自动无损回退到标准全文校对模式。
     */
    fun parseAndApplyPatchResponse(
        rawResponse: String,
        originalContent: String,
        extraThinking: String = "",
        finishReason: String? = null,
        streamEndedCleanly: Boolean = true,
    ): PatchApplyResult {
        val inlineThinking = thinkBlockRegex.findAll(rawResponse)
            .map { match ->
                match.value
                    .replace(Regex("^</?think>", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("</think>$", RegexOption.IGNORE_CASE), "")
                    .trim()
            }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
        val combinedThinking = listOf(extraThinking.trim(), inlineThinking)
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n\n")

        if (!streamEndedCleanly || finishReason.equals("length", ignoreCase = true)) {
            return PatchApplyResult(
                success = false,
                thinkingContent = combinedThinking,
                errorReason = if (finishReason.equals("length", ignoreCase = true)) "输出触发长度上限" else "流式响应中断",
            )
        }

        val cleanedRaw = thinkBlockRegex.replace(rawResponse, "")
        if (!cleanedRaw.contains(PATCH_START) || !cleanedRaw.contains(PATCH_END)) {
            return PatchApplyResult(
                success = false,
                thinkingContent = combinedThinking,
                errorReason = "缺少补丁起止标记",
            )
        }
        val patchJsonRaw = extractBlock(cleanedRaw, PATCH_START, PATCH_END).orEmpty().trim()
        val patchJson = stripCodeFence(patchJsonRaw)
        if (patchJson.isBlank()) {
            return PatchApplyResult(
                success = false,
                thinkingContent = combinedThinking,
                errorReason = "补丁内容为空",
            )
        }

        val obj = runCatching { gson.fromJson(patchJson, JsonObject::class.java) }.getOrNull()
            ?: return PatchApplyResult(
                success = false,
                thinkingContent = combinedThinking,
                errorReason = "补丁 JSON 解析失败",
            )

        val doc = splitIntoNumberedParagraphs(originalContent)
        val paragraphCount = doc.paragraphs.size
        if (paragraphCount == 0) {
            return PatchApplyResult(
                success = false,
                thinkingContent = combinedThinking,
                errorReason = "章节无可编号段落",
            )
        }

        val updatedTexts = doc.paragraphs.map { it.text }.toMutableList()
        var appliedEditCount = 0
        val appliedEditBullets = ArrayList<String>()
        val editsElem = obj.get("edits")
        if (editsElem != null && !editsElem.isJsonNull) {
            if (!editsElem.isJsonArray) {
                return PatchApplyResult(
                    success = false,
                    thinkingContent = combinedThinking,
                    errorReason = "edits 字段不是数组",
                )
            }
            for (item in editsElem.asJsonArray) {
                if (!item.isJsonObject) {
                    return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "edits 条目格式非法",
                    )
                }
                val editObj = item.asJsonObject
                val pIndex = runCatching { editObj.get("p")?.asInt }.getOrNull()
                    ?: return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "缺少段落编号 p",
                    )
                if (pIndex !in 0 until paragraphCount) {
                    return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "段落编号 $pIndex 越界",
                    )
                }
                val find = runCatching { editObj.get("find")?.asString }.getOrNull().orEmpty()
                val replace = runCatching { editObj.get("replace")?.asString }.getOrNull()
                    ?: return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "缺少 replace 字段",
                    )
                if (find.isEmpty()) {
                    return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "第 $pIndex 段 find 为空",
                    )
                }
                val currentPara = updatedTexts[pIndex]
                val firstIdx = currentPara.indexOf(find)
                if (firstIdx < 0) {
                    return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "第 $pIndex 段未找到匹配原文",
                    )
                }
                val secondIdx = currentPara.indexOf(find, firstIdx + 1)
                if (secondIdx >= 0) {
                    return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "第 $pIndex 段存在多处匹配，无法唯一替换",
                    )
                }
                updatedTexts[pIndex] = currentPara.substring(0, firstIdx) + replace + currentPara.substring(firstIdx + find.length)
                appliedEditCount += 1
                if (appliedEditBullets.size < 12) {
                    val beforeClip = clipSnippet(find, 0, find.length)
                    val afterClip = clipSnippet(replace, 0, replace.length)
                    appliedEditBullets.add("- [局部补丁] “$beforeClip” -> “$afterClip”")
                }
            }
        }

        var finalOrder = (0 until paragraphCount).toList()
        var reordered = false
        val orderElem = obj.get("order")
        if (orderElem != null && !orderElem.isJsonNull) {
            if (!orderElem.isJsonArray) {
                return PatchApplyResult(
                    success = false,
                    thinkingContent = combinedThinking,
                    errorReason = "order 字段不是数组",
                )
            }
            val parsedOrder = ArrayList<Int>(paragraphCount)
            for (el in orderElem.asJsonArray) {
                val idx = runCatching { el.asInt }.getOrNull()
                    ?: return PatchApplyResult(
                        success = false,
                        thinkingContent = combinedThinking,
                        errorReason = "order 包含非整数索引",
                    )
                parsedOrder.add(idx)
            }
            if (parsedOrder.size != paragraphCount || parsedOrder.toSet().size != paragraphCount ||
                parsedOrder.any { it !in 0 until paragraphCount }
            ) {
                return PatchApplyResult(
                    success = false,
                    thinkingContent = combinedThinking,
                    errorReason = "order 不是 0..${paragraphCount - 1} 的完整排列",
                )
            }
            reordered = parsedOrder != finalOrder
            finalOrder = parsedOrder
        }

        val rebuilt = buildString(originalContent.length + 64) {
            finalOrder.forEachIndexed { slot, origIndex ->
                append(doc.paragraphs[slot].separatorBefore)
                append(updatedTexts[origIndex])
            }
            append(doc.trailingSeparator)
        }
        val origTrimLen = originalContent.trim().length
        val rebuiltTrimLen = rebuilt.trim().length
        if (rebuiltTrimLen == 0 || (origTrimLen >= 10 && rebuiltTrimLen < (origTrimLen * 0.72).toInt())) {
            return PatchApplyResult(
                success = false,
                thinkingContent = combinedThinking,
                errorReason = "应用补丁后正文字数异常骤降",
            )
        }

        val rawSummary = extractBlock(cleanedRaw, SUMMARY_START, SUMMARY_END)
            ?.trim()
            .orEmpty()
            .ifBlank { extractFallbackSummary(cleanedRaw, PATCH_END) }
        val finalSummary = when {
            (appliedEditCount > 0 || reordered || rebuilt != originalContent) &&
                isNoChangePlaceholder(rawSummary) -> {
                val generated = ArrayList<String>(appliedEditBullets)
                if (reordered) {
                    generated.add("- [段落纠序] 已重排段落顺序")
                }
                if (generated.isNotEmpty()) {
                    (listOf("（以下为根据局部补丁自动生成的修改摘要）") + generated).joinToString("\n")
                } else {
                    buildLocalDiffDetails(originalContent, rebuilt)
                        .ifBlank { "已完成实验性补丁校对" }
                }
            }
            rebuilt == originalContent && rawSummary.isBlank() -> "未发现明显错漏，正文无修改"
            else -> rawSummary
        }
        val extractedContextJson = extractBlock(cleanedRaw, CONTEXT_START, CONTEXT_END).orEmpty().trim()
        val delta = parseContextDelta(extractedContextJson)
        return PatchApplyResult(
            success = true,
            content = rebuilt,
            changeSummary = finalSummary,
            contextDelta = delta,
            thinkingContent = combinedThinking,
            appliedEditCount = appliedEditCount,
            reordered = reordered,
        )
    }
}
