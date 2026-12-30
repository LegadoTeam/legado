package io.legado.app.help.ai

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 单次 AI 校对的完整结果，供 UI 预览、思考过程查看、人工微调及最终应用。
 */
data class AiProofreadOutcome(
    val originalContent: String,
    val proofreadContent: String,
    val changeSummary: String,
    val diffLine: String,
    val previousChapterCountUsed: Int,
    val previousContextEntityCount: Int,
    val extractedDelta: BookContextDelta,
    val mergedContext: BookProofreadContext,
    val thinkingContent: String = "",
)

/**
 * AI 章节校对核心编排器：
 * 1. 加载当前章节正文（经 ContentProcessor 预处理，与“内容编辑”保持一致）
 * 2. 收集紧邻前 N 章的本地/缓存正文作为上下文参考
 * 3. 加载本书已沉淀的前文档案（人物、关系、地址、物品、剧情概要）及读者书籍备忘录
 * 4. 调用 OpenAI 兼容接口校对（超长章节自动按段落分片）
 * 5. 解析校对结果、思考过程、修改说明与增量实体档案，供自动应用或用户确认后写回章节并更新档案
 */
object AiProofreadEngine {

    /**
     * 读取指定章节用于校对的正文内容。
     */
    fun loadChapterText(book: Book, chapter: BookChapter): String? {
        val raw = BookHelp.getContent(book, chapter) ?: return null
        val processor = ContentProcessor.get(book.name, book.origin)
        return processor.getContent(
            book = book,
            chapter = chapter,
            content = raw,
            includeTitle = false,
        ).toString().trim()
    }

    /**
     * 收集当前章节之前的最多 [count] 章已缓存/本地正文，总长度控制在 [maxTotalChars] 以内。
     * 优先保留距离当前章节最近的文本尾部，确保情节衔接紧密。
     */
    fun collectPreviousChapters(
        book: Book,
        currentChapterIndex: Int,
        count: Int,
        maxTotalChars: Int,
    ): List<PreviousChapterExcerpt> {
        if (count <= 0 || currentChapterIndex <= 0 || maxTotalChars <= 0) {
            return emptyList()
        }
        val startIndex = (currentChapterIndex - count).coerceAtLeast(0)
        val rawExcerpts = ArrayList<PreviousChapterExcerpt>()
        for (idx in startIndex until currentChapterIndex) {
            val prevChapter = appDb.bookChapterDao.getChapter(book.bookUrl, idx) ?: continue
            val text = loadChapterText(book, prevChapter)
            if (!text.isNullOrBlank()) {
                rawExcerpts.add(
                    PreviousChapterExcerpt(
                        index = idx,
                        title = prevChapter.title,
                        content = text,
                    )
                )
            }
        }
        if (rawExcerpts.isEmpty()) return emptyList()

        // 从最近一章往前分配字符预算，保证紧邻前文不被截断
        var remaining = maxTotalChars
        val selectedReversed = ArrayList<PreviousChapterExcerpt>(rawExcerpts.size)
        for (i in rawExcerpts.indices.reversed()) {
            if (remaining <= 0) break
            val item = rawExcerpts[i]
            val trimmedContent = if (item.content.length <= remaining) {
                item.content
            } else {
                "……" + item.content.takeLast(remaining)
            }
            selectedReversed.add(item.copy(content = trimmedContent))
            remaining -= item.content.length.coerceAtMost(remaining)
        }
        return selectedReversed.asReversed()
    }

    /**
     * 对单章执行 AI 校对。
     */
    suspend fun proofreadChapter(
        book: Book,
        chapter: BookChapter,
        sourceContent: String? = null,
        settings: AiProofreadSettings = AiProofreadConfig.snapshot(),
        onProgress: ((String) -> Unit)? = null,
        onStreamPreview: ((contentPreview: String, thinkingPreview: String) -> Unit)? = null,
    ): AiProofreadOutcome {
        if (!settings.isConfigured) {
            throw NoStackTraceException("请先在 AI 校对设置中填写接口地址与模型名称")
        }
        if (settings.apiKey.isBlank() && !AiProofreadConfig.isLocalEndpoint(settings.apiUrl)) {
            throw NoStackTraceException("请先在 AI 校对设置中填写 API Key")
        }

        val original = sourceContent?.trim()?.takeIf { it.isNotEmpty() }
            ?: loadChapterText(book, chapter)
            ?: throw NoStackTraceException("无法读取当前章节正文，请先加载章节内容")

        onProgress?.invoke("正在整理前文设定与紧邻章节上下文…")
        val existingContext = BookContextMemoryStore.load(book.bookUrl, book.name)
        val bookMemo = runCatching { appDb.bookMemoDao.get(book.bookUrl)?.content }.getOrNull()
        val prevExcerpts = collectPreviousChapters(
            book = book,
            currentChapterIndex = chapter.index,
            count = settings.previousChapterCount,
            maxTotalChars = settings.maxContextChars,
        )

        val chunks = AiProofreadProtocol.splitChapterIntoChunks(original)
        val systemPrompt = AiProofreadProtocol.buildSystemPrompt(
            autoExtractContext = settings.autoExtractContext,
            customPrompt = settings.customPrompt,
        )

        val proofreadParts = ArrayList<String>(chunks.size)
        val summaries = ArrayList<String>(chunks.size)
        val thinkingParts = ArrayList<String>(chunks.size)
        var runningContext = existingContext
        val allCharacters = ArrayList<String>()
        val allRelationships = ArrayList<String>()
        val allLocations = ArrayList<String>()
        val allItems = ArrayList<String>()
        val plotParts = ArrayList<String>()

        chunks.forEachIndexed { index, chunk ->
            currentCoroutineContext().ensureActive()
            val progressText = if (chunks.size > 1) {
                "正在请求 AI 校对（第 ${index + 1}/${chunks.size} 段）…"
            } else {
                "正在请求 AI 校对当前章节…"
            }
            onProgress?.invoke(progressText)

            val chunkPrevExcerpts = if (index == 0) {
                prevExcerpts
            } else {
                // 后续分片附带本章节前一片段尾部，保持章内连贯
                listOf(
                    PreviousChapterExcerpt(
                        index = chapter.index,
                        title = "${chapter.title}（前段）",
                        content = proofreadParts.last().takeLast(1200),
                    )
                )
            }

            val userPrompt = AiProofreadProtocol.buildUserPrompt(
                bookName = book.name,
                author = book.author,
                chapterTitle = chapter.title,
                chapterContent = chunk,
                bookContext = runningContext,
                bookMemo = if (index == 0) bookMemo else null,
                previousChapters = chunkPrevExcerpts,
                chunkIndex = index,
                totalChunks = chunks.size,
            )

            val completion = AiProofreadClient.chatCompletion(
                settings = settings,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                stream = true,
                onStreamDelta = { chunkContent, chunkThinking ->
                    val parsedPreview = AiProofreadProtocol.parseResponse(
                        rawResponse = chunkContent,
                        fallbackOriginal = "",
                        extraThinking = chunkThinking,
                    )
                    val liveContent = (proofreadParts + parsedPreview.proofreadContent)
                        .filter { it.isNotBlank() }
                        .joinToString("\n")
                    val liveThinking = (thinkingParts + parsedPreview.thinkingContent)
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                    onStreamPreview?.invoke(liveContent, liveThinking)
                    val receivedChars = liveContent.length + liveThinking.length
                    if (receivedChars > 0) {
                        val segLabel = if (chunks.size > 1) "（第 ${index + 1}/${chunks.size} 段）" else ""
                        onProgress?.invoke("正在流式接收 AI 校对$segLabel · 已接收 $receivedChars 字…")
                    }
                },
            )
            val parsed = AiProofreadProtocol.parseResponse(
                rawResponse = completion.content,
                fallbackOriginal = chunk,
                extraThinking = completion.reasoningContent,
            )
            if (AiProofreadProtocol.isLikelyTruncated(chunk, parsed)) {
                proofreadParts.add(chunk)
                val segHint = if (chunks.size > 1) "第 ${index + 1}/${chunks.size} 段" else "当前章节"
                summaries.add(
                    "- [防截断保护] $segHint AI 输出疑似被截断（原 ${chunk.length} 字 → 返回 ${parsed.proofreadContent.length} 字），已自动保留该段原文"
                )
            } else {
                proofreadParts.add(parsed.proofreadContent)
                if (parsed.changeSummary.isNotBlank()) {
                    summaries.add(parsed.changeSummary)
                }
            }
            if (parsed.thinkingContent.isNotBlank()) {
                val prefix = if (chunks.size > 1) "【第 ${index + 1}/${chunks.size} 段】\n" else ""
                thinkingParts.add(prefix + parsed.thinkingContent)
            }
            if (settings.autoExtractContext && !parsed.contextDelta.isEmpty()) {
                allCharacters.addAll(parsed.contextDelta.characters)
                allRelationships.addAll(parsed.contextDelta.relationships)
                allLocations.addAll(parsed.contextDelta.locations)
                allItems.addAll(parsed.contextDelta.items)
                if (parsed.contextDelta.plotSummary.isNotBlank()) {
                    plotParts.add(parsed.contextDelta.plotSummary)
                }
                runningContext = runningContext.merge(parsed.contextDelta, chapter.index)
            }
        }

        val combinedContent = proofreadParts.joinToString("\n")
        val meaningfulSummaries = summaries.filterNot { AiProofreadProtocol.isNoChangePlaceholder(it) }
        val aiSummary = when {
            meaningfulSummaries.isNotEmpty() -> meaningfulSummaries.joinToString("\n")
            summaries.isNotEmpty() -> summaries.first()
            else -> ""
        }
        val combinedSummary = if (
            combinedContent.trim() != original.trim() &&
            AiProofreadProtocol.isNoChangePlaceholder(aiSummary)
        ) {
            AiProofreadProtocol.buildLocalDiffDetails(original, combinedContent)
                .ifBlank { aiSummary.ifBlank { "已完成校对（AI 未返回修改说明）" } }
        } else {
            aiSummary.ifBlank { "已完成校对（AI 未返回修改说明）" }
        }
        val combinedThinking = thinkingParts.joinToString("\n\n")
        val combinedDelta = BookContextDelta(
            characters = allCharacters,
            relationships = allRelationships,
            locations = allLocations,
            items = allItems,
            plotSummary = plotParts.joinToString(" "),
        )
        val mergedContext = if (settings.autoExtractContext) {
            existingContext.merge(combinedDelta, chapter.index)
        } else {
            existingContext
        }

        return AiProofreadOutcome(
            originalContent = original,
            proofreadContent = combinedContent,
            changeSummary = combinedSummary,
            diffLine = AiProofreadProtocol.buildDiffSummaryLine(original, combinedContent),
            previousChapterCountUsed = prevExcerpts.size,
            previousContextEntityCount = existingContext.totalEntityCount,
            extractedDelta = combinedDelta,
            mergedContext = mergedContext,
            thinkingContent = combinedThinking,
        )
    }

    /**
     * 将校对后的正文写入书籍缓存，并原子化记录已校对章节索引（按需合并更新前文档案）。
     */
    fun applyResult(
        book: Book,
        chapter: BookChapter,
        proofreadContent: String,
        extractedDelta: BookContextDelta?,
        saveContext: Boolean,
    ) {
        BookHelp.saveText(book, chapter, proofreadContent)
        BookContextMemoryStore.saveProofreadResult(
            bookUrl = book.bookUrl,
            bookName = book.name,
            delta = extractedDelta,
            chapterIndex = chapter.index,
            saveEntities = saveContext,
        ).let { }
    }
}
