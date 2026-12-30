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
 * AI 校对协议工具：负责 URL 规范化、提示词构建、长章分段与结构化响应解析。
 * 纯 Kotlin 实现，不依赖 Android 运行时，便于单元测试覆盖。
 */
object AiProofreadProtocol {
    const val CONTENT_START = "<<<PROOFREAD_CONTENT>>>"
    const val CONTENT_END = "<<<END_PROOFREAD_CONTENT>>>"
    const val SUMMARY_START = "<<<CHANGE_SUMMARY>>>"
    const val SUMMARY_END = "<<<END_CHANGE_SUMMARY>>>"
    const val CONTEXT_START = "<<<CONTEXT_UPDATE>>>"
    const val CONTEXT_END = "<<<END_CONTEXT_UPDATE>>>"
    const val DEFAULT_MAX_CHUNK_CHARS = 2200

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
        sb.appendLine(chapterContent.trim())
        return sb.toString().trim()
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

        val cleaned = thinkBlockRegex.replace(rawResponse, "").trim()
        val lengthCut = finishReason.equals("length", ignoreCase = true)
        if (cleaned.isEmpty()) {
            return ParsedProofreadResponse(
                proofreadContent = fallbackOriginal,
                changeSummary = "",
                contextDelta = BookContextDelta(),
                thinkingContent = combinedThinking,
                wasTruncated = lengthCut || !streamEndedCleanly,
            )
        }

        val hasContentStart = cleaned.contains(CONTENT_START)
        val hasContentEnd = cleaned.contains(CONTENT_END)
        val extractedContent = extractBlock(cleaned, CONTENT_START, CONTENT_END)
        val extractedSummary = extractBlock(cleaned, SUMMARY_START, SUMMARY_END).orEmpty().trim()
        val extractedContextJson = extractBlock(cleaned, CONTEXT_START, CONTEXT_END).orEmpty().trim()

        val emptyMarkedContent = hasContentStart && extractedContent.isNullOrBlank()
        val finalContent = when {
            hasContentStart -> extractedContent.orEmpty().trim()
            else -> stripCodeFence(cleaned).ifBlank { fallbackOriginal }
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
     * 当单章字数超过单次安全输出上限（默认 2200 字）时，按段落边界（超长单段按句末标点）拆分为多段发送，
     * 避免触及模型单次输出 max_tokens 限制导致正文截断或漏掉修改说明。
     */
    fun splitChapterIntoChunks(
        content: String,
        maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
    ): List<String> {
        val normalized = content.trim()
        if (normalized.length <= maxChunkChars) return listOf(normalized)
        val rawParagraphs = normalized.split(Regex("\\r?\\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (rawParagraphs.isEmpty()) return listOf(normalized)

        val paragraphs = ArrayList<String>(rawParagraphs.size)
        for (p in rawParagraphs) {
            if (p.length <= maxChunkChars) {
                paragraphs.add(p)
            } else {
                paragraphs.addAll(splitOversizedParagraph(p, maxChunkChars))
            }
        }

        val chunks = ArrayList<String>()
        val current = StringBuilder()
        for (p in paragraphs) {
            if (current.isNotEmpty() && current.length + p.length + 1 > maxChunkChars) {
                chunks.add(current.toString())
                current.setLength(0)
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(p)
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString())
        }
        return chunks
    }

    /**
     * 当长段（> [minChunkChars] 字）触发 finish_reason=length 时，按段落或句末边界二分拆小重试。
     * 短章（<= [minChunkChars]）返回 null，交由上层直接判失败以保留截断拦截保护。
     */
    internal fun splitChunkInHalf(
        chunk: String,
        minChunkChars: Int = 800,
    ): List<String>? {
        val trimmed = chunk.trim()
        if (trimmed.length <= minChunkChars) return null
        val target = (trimmed.length / 2).coerceAtLeast(minChunkChars / 2)
        val split = splitChapterIntoChunks(trimmed, maxChunkChars = target)
        if (split.size >= 2) {
            val mid = split.size / 2
            val first = split.subList(0, mid).joinToString("\n").trim()
            val second = split.subList(mid, split.size).joinToString("\n").trim()
            if (first.isNotEmpty() && second.isNotEmpty() && first.length < trimmed.length && second.length < trimmed.length) {
                return listOf(first, second)
            }
        }
        return null
    }

    private fun splitOversizedParagraph(paragraph: String, maxChunkChars: Int): List<String> {
        val result = ArrayList<String>()
        var start = 0
        val len = paragraph.length
        while (start < len) {
            val remaining = len - start
            if (remaining <= maxChunkChars) {
                result.add(paragraph.substring(start).trim())
                break
            }
            val limit = start + maxChunkChars
            var cut = -1
            val minCut = start + (maxChunkChars / 2)
            for (i in limit downTo minCut) {
                val ch = paragraph[i - 1]
                if (ch == '。' || ch == '！' || ch == '？' || ch == '；' || ch == '.' || ch == '!' || ch == '?') {
                    cut = i
                    break
                }
            }
            if (cut <= start) cut = limit
            val piece = paragraph.substring(start, cut).trim()
            if (piece.isNotEmpty()) result.add(piece)
            start = cut
        }
        return result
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
     * 判断 AI 返回的修改说明是否仅为“无修改”占位语。
     */
    fun isNoChangePlaceholder(summary: String): Boolean {
        val normalized = summary.trim()
            .removePrefix("-").removePrefix("•").trim()
        if (normalized.isEmpty()) return true
        return normalized == "未发现明显错误" ||
            normalized == "无明显错误" ||
            normalized == "无修改" ||
            normalized == "无需修改"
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
        if (details.isEmpty()) return ""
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
        return buildString {
            appendLine("上一段输出因网络连接中断在以下位置戛然而止：")
            appendLine("```")
            appendLine(tailAnchor)
            appendLine("```")
            appendLine("请严格紧接断点继续输出剩余部分：")
            appendLine("1. 不要重复已经输出的内容，也不要重新输出 $CONTENT_START。")
            appendLine("2. 直接从中断处续写剩余校对正文，并补全后续未完成的区块与结束标记（$closingMarkers）。")
        }.trim()
    }

    /**
     * 拼接断流前已接收内容与续写内容，自动去除模型续写开头可能重复输出的区块头或尾部重叠片段。
     */
    fun mergeStreamContinuation(existing: String, continuation: String): String {
        if (existing.isEmpty()) return continuation
        if (continuation.isEmpty()) return existing

        var next = continuation
        if (existing.contains(CONTENT_START)) {
            val trimmedNext = next.trimStart()
            if (trimmedNext.startsWith(CONTENT_START)) {
                next = trimmedNext.removePrefix(CONTENT_START).removePrefix("\r\n").removePrefix("\n")
            }
        }
        if (next.isEmpty()) return existing

        val maxOverlap = minOf(existing.length, next.length, 160)
        for (len in maxOverlap downTo 4) {
            if (existing.endsWith(next.substring(0, len))) {
                return existing + next.substring(len)
            }
        }

        val existingTrimEnd = existing.trimEnd()
        val nextTrimStart = next.trimStart('\r', '\n', ' ', '\t')
        val maxTrimmedOverlap = minOf(existingTrimEnd.length, nextTrimStart.length, 160)
        for (len in maxTrimmedOverlap downTo 4) {
            if (existingTrimEnd.endsWith(nextTrimStart.substring(0, len))) {
                return existingTrimEnd + nextTrimStart.substring(len)
            }
        }

        return existing + next
    }
}
