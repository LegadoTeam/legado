package io.legado.app.help.ai

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 校对结果写回缓存时的校验状态。
 */
enum class ApplyResultStatus {
    APPLIED,
    CONFLICT_CHAPTER_CHANGED,
    CONFLICT_CONTENT_CHANGED,
}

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
    val chapterUrl: String = "",
    val sourceRawSnapshot: String = originalContent,
)

/**
 * AI 章节校对核心编排器：
 * 1. 直接读取章节原始缓存正文（不应用显示期的替换净化规则，避免写回时重复触发替换）
 * 2. 按读者开关决定是否附带紧邻前 N 章、前文档案与书籍备忘录
 * 3. 调用 OpenAI 兼容接口流式校对（长章按段落分片）
 * 4. 严格区分预览与完整结果：断流、finish_reason=length、标记不完整或任一分段失败时整体失败，保留原缓存与档案
 * 5. 写回前核对章节身份与原文版本，首次写回前备份原文以支持一键还原
 */
object AiProofreadEngine {

    /**
     * 读取指定章节用于校对的原始缓存正文（不套用展示期替换净化规则）。
     */
    fun loadChapterText(book: Book, chapter: BookChapter): String? {
        return BookHelp.getContent(book, chapter)?.trim()
    }

    /**
     * 收集当前章节之前的最多 [count] 章已缓存/本地原始正文，总长度控制在 [maxTotalChars] 以内。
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

        val rawSnapshot = loadChapterText(book, chapter)
        val original = sourceContent?.trim()?.takeIf { it.isNotEmpty() }
            ?: rawSnapshot?.takeIf { it.isNotEmpty() }
            ?: throw NoStackTraceException("无法读取当前章节正文，请先加载章节内容")

        onProgress?.invoke("正在整理校对上下文…")
        val useExtractContext = settings.effectiveAutoExtractContext
        val useBookMemo = settings.effectiveIncludeBookMemo
        val prevChapterCount = settings.effectivePreviousChapterCount

        val existingContext = if (useExtractContext) {
            BookContextMemoryStore.load(book.bookUrl, book.name)
        } else {
            BookProofreadContext(bookUrl = book.bookUrl, bookName = book.name)
        }
        val bookMemo = if (useBookMemo) {
            runCatching { appDb.bookMemoDao.get(book.bookUrl)?.content }.getOrNull()
        } else {
            null
        }
        val prevExcerpts = if (prevChapterCount > 0) {
            collectPreviousChapters(
                book = book,
                currentChapterIndex = chapter.index,
                count = prevChapterCount,
                maxTotalChars = settings.maxContextChars,
            )
        } else {
            emptyList()
        }

        val pendingChunks = ArrayDeque(AiProofreadProtocol.splitChapterIntoChunks(original))
        var totalChunksPlanned = pendingChunks.size
        var completedChunks = 0
        var lengthSplitRetries = 0
        val maxLengthSplitRetries = 4

        val proofreadParts = ArrayList<String>(totalChunksPlanned)
        val summaries = ArrayList<String>(totalChunksPlanned)
        val thinkingParts = ArrayList<String>(totalChunksPlanned)
        var runningContext = existingContext
        val allCharacters = ArrayList<String>()
        val allRelationships = ArrayList<String>()
        val allLocations = ArrayList<String>()
        val allItems = ArrayList<String>()
        val plotParts = ArrayList<String>()

        while (pendingChunks.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val chunk = pendingChunks.removeFirst()
            val index = completedChunks
            val progressText = if (totalChunksPlanned > 1) {
                "正在请求 AI 校对（第 ${index + 1}/$totalChunksPlanned 段）…"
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

            val (systemPrompt, userPrompt) = buildRequestPrompts(
                bookName = book.name,
                author = book.author,
                chapterTitle = chapter.title,
                chapterContent = chunk,
                settings = settings,
                existingContext = runningContext,
                bookMemo = if (index == 0) bookMemo else null,
                previousChapters = chunkPrevExcerpts,
                chunkIndex = index,
                totalChunks = totalChunksPlanned,
            )

            val completion = AiProofreadClient.chatCompletion(
                settings = settings,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                stream = true,
                onStreamDelta = { chunkContent, chunkThinking ->
                    val (previewText, previewThinking) = AiProofreadProtocol.parseStreamPreview(
                        rawResponse = chunkContent,
                        extraThinking = chunkThinking,
                    )
                    val liveContent = (proofreadParts + previewText)
                        .filter { it.isNotBlank() }
                        .joinToString("\n")
                    val liveThinking = (thinkingParts + previewThinking)
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                    onStreamPreview?.invoke(liveContent, liveThinking)
                    val receivedChars = liveContent.length + liveThinking.length
                    if (receivedChars > 0) {
                        val segLabel = if (totalChunksPlanned > 1) "（第 ${index + 1}/$totalChunksPlanned 段）" else ""
                        onProgress?.invoke("正在流式接收 AI 校对$segLabel · 已接收 $receivedChars 字…")
                    }
                },
            )
            val parsed = AiProofreadProtocol.parseResponse(
                rawResponse = completion.content,
                fallbackOriginal = chunk,
                extraThinking = completion.reasoningContent,
                finishReason = completion.finishReason,
                streamEndedCleanly = completion.streamEndedCleanly,
            )
            // 断流、finish_reason=length、正文块不完整或字数异常骤降时拦截；
            // 若长段（> 800 字）仅因 finish_reason=length 被截断，自动二分拆小重试一次，避免低 max_tokens 后端误失败
            if (AiProofreadProtocol.isLikelyTruncated(chunk, parsed)) {
                val isLengthLimit = completion.finishReason.equals("length", ignoreCase = true)
                if (isLengthLimit && lengthSplitRetries < maxLengthSplitRetries) {
                    val halves = AiProofreadProtocol.splitChunkInHalf(chunk)
                    if (halves != null) {
                        lengthSplitRetries += 1
                        pendingChunks.addFirst(halves[1])
                        pendingChunks.addFirst(halves[0])
                        totalChunksPlanned += 1
                        onProgress?.invoke("输出触发长度上限，自动拆分为更小片段重试（共 $totalChunksPlanned 段）…")
                        continue
                    }
                }
                val segHint = if (totalChunksPlanned > 1) "第 ${index + 1}/$totalChunksPlanned 段" else "当前章节"
                val reason = when {
                    isLengthLimit -> "输出触发长度上限（finish_reason=length）"
                    !completion.streamEndedCleanly -> "流式响应中途断开（未正常结束）"
                    parsed.wasTruncated -> "正文区块标记不完整"
                    else -> "返回字数异常偏少（原 ${chunk.length} 字 → 返回 ${parsed.proofreadContent.length} 字）"
                }
                throw NoStackTraceException("AI 校对未完整完成（$segHint：$reason），已保留原正文与档案")
            }

            proofreadParts.add(parsed.proofreadContent)
            if (parsed.changeSummary.isNotBlank()) {
                summaries.add(parsed.changeSummary)
            }
            if (parsed.thinkingContent.isNotBlank()) {
                val prefix = if (totalChunksPlanned > 1) "【第 ${index + 1}/$totalChunksPlanned 段】\n" else ""
                thinkingParts.add(prefix + parsed.thinkingContent)
            }
            if (useExtractContext && !parsed.contextDelta.isEmpty()) {
                allCharacters.addAll(parsed.contextDelta.characters)
                allRelationships.addAll(parsed.contextDelta.relationships)
                allLocations.addAll(parsed.contextDelta.locations)
                allItems.addAll(parsed.contextDelta.items)
                if (parsed.contextDelta.plotSummary.isNotBlank()) {
                    plotParts.add(parsed.contextDelta.plotSummary)
                }
                runningContext = runningContext.merge(parsed.contextDelta, chapter.index)
            }
            completedChunks += 1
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
        val mergedContext = if (useExtractContext) {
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
            chapterUrl = chapter.url,
            sourceRawSnapshot = rawSnapshot ?: original,
        )
    }

    /**
     * 校验章节身份与原文版本后，将校对后的正文写入书籍缓存，并原子化记录已校对章节索引。
     * 若请求期间章节已被换源/重写或手工编辑且未开启 [forceOverwrite]，则保留新内容并返回冲突状态。
     */
    fun applyResult(
        book: Book,
        chapter: BookChapter,
        proofreadContent: String,
        extractedDelta: BookContextDelta?,
        saveContext: Boolean,
        expectedChapterUrl: String? = null,
        expectedSourceRaw: String? = null,
        forceOverwrite: Boolean = false,
    ): ApplyResultStatus {
        val currentChapter = appDb.bookChapterDao.getChapter(book.bookUrl, chapter.index)
        val currentRaw = currentChapter?.let { BookHelp.getContent(book, it) }
        if (!forceOverwrite) {
            if (expectedChapterUrl != null &&
                (currentChapter == null || currentChapter.url != expectedChapterUrl)
            ) {
                return ApplyResultStatus.CONFLICT_CHAPTER_CHANGED
            }
            if (expectedSourceRaw != null &&
                currentRaw != null &&
                currentRaw.trim() != expectedSourceRaw.trim()
            ) {
                return ApplyResultStatus.CONFLICT_CONTENT_CHANGED
            }
        }
        val targetChapter = currentChapter ?: chapter
        val backupSource = currentRaw ?: expectedSourceRaw
        if (!backupSource.isNullOrEmpty() && backupSource.trim() != proofreadContent.trim()) {
            // 每次应用校对结果前均备份当前本机正文（含读者手工修改），确保断网也能恢复到本次校对前状态
            BookOriginalBackupStore.saveBackup(
                bookUrl = book.bookUrl,
                chapterIndex = targetChapter.index,
                rawContent = backupSource,
            )
        }
        BookHelp.saveText(book, targetChapter, proofreadContent)
        BookContextMemoryStore.saveProofreadResult(
            bookUrl = book.bookUrl,
            bookName = book.name,
            delta = extractedDelta,
            chapterIndex = targetChapter.index,
            saveEntities = saveContext,
        ).let { }
        return ApplyResultStatus.APPLIED
    }

    /**
     * 将指定章节还原为校对前备份的原始缓存正文，并移除已校对标记。
     */
    fun restoreOriginal(book: Book, chapter: BookChapter): Boolean {
        val original = BookOriginalBackupStore.loadOriginal(book.bookUrl, chapter.index)
            ?: return false
        BookHelp.saveText(book, chapter, original)
        BookContextMemoryStore.unmarkChapterProofread(book.bookUrl, chapter.index)
        BookOriginalBackupStore.deleteBackup(book.bookUrl, chapter.index)
        return true
    }

    /**
     * 根据当前开关构造最终发往模型的 systemPrompt 与 userPrompt。
     * 关闭“附带上下文”总开关时，强制清空前文、校对档案和书籍备忘录，仅发送当前章正文。
     */
    internal fun buildRequestPrompts(
        bookName: String,
        author: String,
        chapterTitle: String,
        chapterContent: String,
        settings: AiProofreadSettings,
        existingContext: BookProofreadContext?,
        bookMemo: String?,
        previousChapters: List<PreviousChapterExcerpt>,
        chunkIndex: Int = 0,
        totalChunks: Int = 1,
    ): Pair<String, String> {
        val useExtractContext = settings.effectiveAutoExtractContext
        val useBookMemo = settings.effectiveIncludeBookMemo
        val effectivePrevChapters = if (chunkIndex == 0) {
            if (settings.effectivePreviousChapterCount > 0) {
                previousChapters.takeLast(settings.effectivePreviousChapterCount)
            } else {
                emptyList()
            }
        } else {
            previousChapters
        }
        val systemPrompt = AiProofreadProtocol.buildSystemPrompt(
            autoExtractContext = useExtractContext,
            customPrompt = settings.customPrompt,
        )
        val userPrompt = AiProofreadProtocol.buildUserPrompt(
            bookName = bookName,
            author = author,
            chapterTitle = chapterTitle,
            chapterContent = chapterContent,
            bookContext = if (useExtractContext) existingContext else null,
            bookMemo = if (useBookMemo) bookMemo else null,
            previousChapters = effectivePrevChapters,
            chunkIndex = chunkIndex,
            totalChunks = totalChunks,
        )
        return systemPrompt to userPrompt
    }

    /**
     * 供单元测试验证章节身份与原文版本冲突判断的纯逻辑辅助函数。
     */
    internal fun detectWriteConflict(
        expectedChapterUrl: String?,
        currentChapterUrl: String?,
        expectedSourceRaw: String?,
        currentRaw: String?,
    ): ApplyResultStatus {
        if (expectedChapterUrl != null && expectedChapterUrl != currentChapterUrl) {
            return ApplyResultStatus.CONFLICT_CHAPTER_CHANGED
        }
        if (expectedSourceRaw != null &&
            currentRaw != null &&
            currentRaw.trim() != expectedSourceRaw.trim()
        ) {
            return ApplyResultStatus.CONFLICT_CONTENT_CHANGED
        }
        return ApplyResultStatus.APPLIED
    }
}
