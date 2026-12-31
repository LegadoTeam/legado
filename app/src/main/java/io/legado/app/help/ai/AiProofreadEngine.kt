package io.legado.app.help.ai

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.utils.MD5Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 校对结果写回缓存时的校验状态。
 */
enum class ApplyResultStatus {
    APPLIED,
    CONFLICT_CHAPTER_CHANGED,
    CONFLICT_CONTENT_CHANGED,
    BACKUP_FAILED,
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
    private const val MAX_STREAM_CONTINUE_RETRIES = 2
    private const val MIN_STREAM_CONTINUE_CHARS = 20
    private const val MAX_CHUNK_CHECKPOINTS = 16

    /**
     * 分段校对进程内断点缓存：绑定 bookUrl + chapterUrl + 原文哈希 + 分片上限，
     * 息屏断网导致任务失败后重试时直接跳过已完成的前序分段，不重复发送消耗 Token。
     */
    private data class ChunkProgressCheckpoint(
        val bookUrl: String,
        val chapterUrl: String,
        val originalHash: String,
        val maxChunkChars: Int,
        val completedParts: List<ProofreadChunk>,
        val remainingPendingChunks: List<ProofreadChunk>,
        val totalChunksPlanned: Int,
        val lengthSplitRetries: Int,
        val summaries: List<String>,
        val thinkingParts: List<String>,
        val runningContext: BookProofreadContext,
        val allCharacters: List<String>,
        val allRelationships: List<String>,
        val allLocations: List<String>,
        val allItems: List<String>,
        val plotParts: List<String>,
        val partialChunkRaw: String = "",
        val partialChunkThinking: String = "",
        val partialChunkFinishReason: String? = null,
    )

    private val chunkCheckpoints = LinkedHashMap<String, ChunkProgressCheckpoint>()

    private fun checkpointKey(bookUrl: String, chapterUrl: String): String = "$bookUrl|$chapterUrl"

    @Synchronized
    private fun loadChunkCheckpoint(
        bookUrl: String,
        chapterUrl: String,
        originalHash: String,
        maxChunkChars: Int,
    ): ChunkProgressCheckpoint? {
        val cp = chunkCheckpoints[checkpointKey(bookUrl, chapterUrl)] ?: return null
        val hasUsableProgress = cp.completedParts.isNotEmpty() ||
            cp.partialChunkRaw.length >= MIN_STREAM_CONTINUE_CHARS
        if (cp.originalHash != originalHash || cp.maxChunkChars != maxChunkChars ||
            !hasUsableProgress || cp.remainingPendingChunks.isEmpty()
        ) {
            return null
        }
        return cp
    }

    @Synchronized
    private fun saveChunkCheckpoint(cp: ChunkProgressCheckpoint) {
        val key = checkpointKey(cp.bookUrl, cp.chapterUrl)
        chunkCheckpoints.remove(key)
        chunkCheckpoints[key] = cp
        while (chunkCheckpoints.size > MAX_CHUNK_CHECKPOINTS) {
            val oldestKey = chunkCheckpoints.keys.firstOrNull() ?: break
            chunkCheckpoints.remove(oldestKey)
        }
    }

    @Synchronized
    internal fun clearChunkCheckpoint(bookUrl: String, chapterUrl: String? = null) {
        if (chapterUrl != null) {
            chunkCheckpoints.remove(checkpointKey(bookUrl, chapterUrl))
        } else {
            val prefix = "$bookUrl|"
            chunkCheckpoints.keys.removeAll { it.startsWith(prefix) }
        }
    }

    /**
     * 读取指定章节用于校对的原始缓存正文（不套用展示期替换净化规则，完整保留段首缩进与末尾换行）。
     */
    fun loadChapterText(book: Book, chapter: BookChapter): String? {
        return BookHelp.getContent(book, chapter)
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
        val original = sourceContent?.takeIf { it.isNotBlank() }
            ?: rawSnapshot?.takeIf { it.isNotBlank() }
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

        // 实验性局部补丁与段落纠序模式：先尝试整章 JSON 补丁；校验未通过或请求异常时自动无损回退到标准全文校对
        if (settings.experimentalPatchMode) {
            currentCoroutineContext().ensureActive()
            onProgress?.invoke("正在使用实验性局部补丁模式校对当前章节…")
            val patchSystemPrompt = AiProofreadProtocol.buildPatchSystemPrompt(
                customPrompt = settings.customPrompt,
                includeContextExtraction = useExtractContext,
            )
            val patchUserPrompt = AiProofreadProtocol.buildPatchUserPrompt(
                bookName = book.name,
                author = book.author,
                chapterTitle = chapter.title,
                chapterContent = original,
                existingContext = existingContext.takeIf { useExtractContext && !it.isEmpty() },
                bookMemo = bookMemo,
                previousChapters = prevExcerpts,
            )
            val patchAttempt = try {
                val completion = AiProofreadClient.chatCompletion(
                    settings = settings,
                    systemPrompt = patchSystemPrompt,
                    userPrompt = patchUserPrompt,
                    stream = true,
                    onStreamDelta = { deltaRaw, deltaThink ->
                        onStreamPreview?.invoke(original, deltaThink)
                        val received = deltaRaw.length + deltaThink.length
                        if (received > 0) {
                            onProgress?.invoke("实验性补丁模式接收中 · 已接收 $received 字…")
                        }
                    },
                )
                AiProofreadProtocol.parseAndApplyPatchResponse(
                    rawResponse = completion.content,
                    originalContent = original,
                    extraThinking = completion.reasoningContent,
                    finishReason = completion.finishReason,
                    streamEndedCleanly = completion.streamEndedCleanly,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                PatchApplyResult(
                    success = false,
                    errorReason = e.localizedMessage ?: e.javaClass.simpleName,
                )
            }

            if (patchAttempt.success) {
                val combinedSummary = if (
                    patchAttempt.content.trim() != original.trim() &&
                    AiProofreadProtocol.isNoChangePlaceholder(patchAttempt.changeSummary)
                ) {
                    AiProofreadProtocol.buildLocalDiffDetails(original, patchAttempt.content)
                        .ifBlank { patchAttempt.changeSummary.ifBlank { "已完成实验性补丁校对" } }
                } else {
                    patchAttempt.changeSummary.ifBlank {
                        buildString {
                            append("已完成实验性补丁校对（应用 ${patchAttempt.appliedEditCount} 处修改")
                            if (patchAttempt.reordered) append("，已重排段落顺序")
                            append("）")
                        }
                    }
                }
                val mergedContext = if (useExtractContext) {
                    existingContext.merge(patchAttempt.contextDelta, chapter.index)
                } else {
                    existingContext
                }
                return AiProofreadOutcome(
                    originalContent = original,
                    proofreadContent = patchAttempt.content,
                    changeSummary = combinedSummary,
                    diffLine = AiProofreadProtocol.buildDiffSummaryLine(original, patchAttempt.content),
                    previousChapterCountUsed = prevExcerpts.size,
                    previousContextEntityCount = existingContext.totalEntityCount,
                    extractedDelta = patchAttempt.contextDelta,
                    mergedContext = mergedContext,
                    thinkingContent = patchAttempt.thinkingContent,
                    chapterUrl = chapter.url,
                    sourceRawSnapshot = original,
                )
            }
            onProgress?.invoke("实验性补丁校验未通过（${patchAttempt.errorReason}），自动回退到标准全文校对…")
        }

        val originalHash = MD5Utils.md5Encode(original)
        val restoredCheckpoint = loadChunkCheckpoint(
            bookUrl = book.bookUrl,
            chapterUrl = chapter.url,
            originalHash = originalHash,
            maxChunkChars = settings.maxChunkChars,
        )
        val pendingChunks = if (restoredCheckpoint != null) {
            ArrayDeque(restoredCheckpoint.remainingPendingChunks)
        } else {
            ArrayDeque(AiProofreadProtocol.splitChapterIntoProofreadChunks(original, settings.maxChunkChars))
        }
        var totalChunksPlanned = restoredCheckpoint?.totalChunksPlanned ?: pendingChunks.size
        var completedChunks = restoredCheckpoint?.completedParts?.size ?: 0
        var lengthSplitRetries = restoredCheckpoint?.lengthSplitRetries ?: 0
        val maxLengthSplitRetries = 6

        val proofreadParts = ArrayList<ProofreadChunk>(totalChunksPlanned).apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.completedParts)
        }
        val summaries = ArrayList<String>(totalChunksPlanned).apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.summaries)
        }
        val thinkingParts = ArrayList<String>(totalChunksPlanned).apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.thinkingParts)
        }
        var runningContext = restoredCheckpoint?.runningContext ?: existingContext
        val allCharacters = ArrayList<String>().apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.allCharacters)
        }
        val allRelationships = ArrayList<String>().apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.allRelationships)
        }
        val allLocations = ArrayList<String>().apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.allLocations)
        }
        val allItems = ArrayList<String>().apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.allItems)
        }
        val plotParts = ArrayList<String>().apply {
            if (restoredCheckpoint != null) addAll(restoredCheckpoint.plotParts)
        }
        var resumedPartialRaw = restoredCheckpoint?.partialChunkRaw.orEmpty()
        var resumedPartialThinking = restoredCheckpoint?.partialChunkThinking.orEmpty()
        var resumedPartialFinishReason = restoredCheckpoint?.partialChunkFinishReason
        if (restoredCheckpoint != null) {
            val resumeMsg = when {
                resumedPartialRaw.length >= MIN_STREAM_CONTINUE_CHARS && totalChunksPlanned > 1 ->
                    "已复用断点进度，继续从第 ${completedChunks + 1}/$totalChunksPlanned 段已接收 ${resumedPartialRaw.length} 字处续写…"
                resumedPartialRaw.length >= MIN_STREAM_CONTINUE_CHARS ->
                    "已复用上次中断前已接收的 ${resumedPartialRaw.length} 字，直接续写剩余内容…"
                else ->
                    "已复用前 $completedChunks 段进度，继续校对（第 ${completedChunks + 1}/$totalChunksPlanned 段）…"
            }
            onProgress?.invoke(resumeMsg)
            if (proofreadParts.isNotEmpty() || thinkingParts.isNotEmpty()) {
                onStreamPreview?.invoke(
                    AiProofreadProtocol.joinProofreadChunks(proofreadParts),
                    thinkingParts.filter { it.isNotBlank() }.joinToString("\n\n"),
                )
            }
        }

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

            val chunkText = chunk.content
            val chunkPrevExcerpts = if (index == 0) {
                prevExcerpts
            } else {
                // 后续分片附带本章节前一片段尾部，保持章内连贯
                listOf(
                    PreviousChapterExcerpt(
                        index = chapter.index,
                        title = "${chapter.title}（前段）",
                        content = proofreadParts.last().content.takeLast(1200),
                    )
                )
            }

            val (systemPrompt, userPrompt) = buildRequestPrompts(
                bookName = book.name,
                author = book.author,
                chapterTitle = chapter.title,
                chapterContent = chunkText,
                settings = settings,
                existingContext = runningContext,
                bookMemo = if (index == 0) bookMemo else null,
                previousChapters = chunkPrevExcerpts,
                chunkIndex = index,
                totalChunks = totalChunksPlanned,
            )

            val emitStreamPreview = { combinedRaw: String, combinedThink: String ->
                val (previewText, previewThinking) = AiProofreadProtocol.parseStreamPreview(
                    rawResponse = combinedRaw,
                    extraThinking = combinedThink,
                )
                val previewChunks = if (previewText.isNotEmpty()) {
                    proofreadParts + ProofreadChunk(previewText, chunk.separatorBefore)
                } else {
                    proofreadParts
                }
                val liveContent = AiProofreadProtocol.joinProofreadChunks(previewChunks)
                val liveThinking = (thinkingParts + previewThinking)
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
                onStreamPreview?.invoke(liveContent, liveThinking)
                val receivedChars = liveContent.length + liveThinking.length
                if (receivedChars > 0) {
                    val segLabel = if (totalChunksPlanned > 1) "（第 ${index + 1}/$totalChunksPlanned 段）" else ""
                    onProgress?.invoke("正在流式接收 AI 校对$segLabel · 已接收 $receivedChars 字…")
                }
            }

            var accumulatedRaw: String
            var accumulatedThinking: String
            var lastFinishReason: String?
            var streamEndedCleanly: Boolean
            if (resumedPartialRaw.length >= MIN_STREAM_CONTINUE_CHARS) {
                // 直接从上次断流/截断处续写，跳过重头请求以复用已生成的输出 Token 与前缀缓存
                accumulatedRaw = resumedPartialRaw
                accumulatedThinking = resumedPartialThinking
                lastFinishReason = resumedPartialFinishReason
                streamEndedCleanly = false
                resumedPartialRaw = ""
                resumedPartialThinking = ""
                resumedPartialFinishReason = null
                emitStreamPreview(accumulatedRaw, accumulatedThinking)
            } else {
                val initialCompletion = AiProofreadClient.chatCompletion(
                    settings = settings,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    stream = true,
                    onStreamDelta = { chunkContent, chunkThinking ->
                        emitStreamPreview(chunkContent, chunkThinking)
                    },
                )
                accumulatedRaw = initialCompletion.content
                accumulatedThinking = initialCompletion.reasoningContent
                lastFinishReason = initialCompletion.finishReason
                streamEndedCleanly = initialCompletion.streamEndedCleanly
            }
            var continueRetries = 0
            var ambiguousContinuationOverlap = false
            var attemptedLengthContinuation = false

            // 中途断流，或长段（> 800 字）触发 finish_reason=length 时，先尝试携带已生成内容续写（最多 2 次）以复用已消耗输出 Token
            while (continueRetries < MAX_STREAM_CONTINUE_RETRIES &&
                accumulatedRaw.length >= MIN_STREAM_CONTINUE_CHARS
            ) {
                val isLengthContinue = lastFinishReason.equals("length", ignoreCase = true) &&
                    chunkText.length > 800
                val isDisconnectContinue = !streamEndedCleanly &&
                    !lastFinishReason.equals("length", ignoreCase = true)
                if (!isLengthContinue && !isDisconnectContinue) break

                currentCoroutineContext().ensureActive()
                continueRetries += 1
                if (isLengthContinue) attemptedLengthContinuation = true
                val segLabel = if (totalChunksPlanned > 1) "（第 ${index + 1}/$totalChunksPlanned 段）" else ""
                val continueStatus = if (isLengthContinue) {
                    "输出触发长度上限，正在从已接收 ${accumulatedRaw.length} 字处续写$segLabel（第 $continueRetries/$MAX_STREAM_CONTINUE_RETRIES 次）…"
                } else {
                    "连接中断，正在从已接收 ${accumulatedRaw.length} 字处续写$segLabel（第 $continueRetries/$MAX_STREAM_CONTINUE_RETRIES 次）…"
                }
                onProgress?.invoke(continueStatus)
                val continuePrompt = AiProofreadProtocol.buildContinueUserPrompt(
                    partialResponse = accumulatedRaw,
                    requireContextBlock = useExtractContext,
                    isLengthLimit = isLengthContinue,
                )
                val baseRaw = accumulatedRaw
                val baseThink = accumulatedThinking
                val nextCompletion = try {
                    AiProofreadClient.chatCompletion(
                        settings = settings,
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        extraMessages = listOf(
                            AiChatMessage("assistant", baseRaw),
                            AiChatMessage("user", continuePrompt),
                        ),
                        stream = true,
                        onStreamDelta = { deltaRaw, deltaThink ->
                            val mergedRaw = AiProofreadProtocol.mergeStreamContinuation(baseRaw, deltaRaw, chunkText)
                            val mergedThink = listOf(baseThink, deltaThink)
                                .filter { it.isNotBlank() }
                                .joinToString("\n\n")
                            emitStreamPreview(mergedRaw, mergedThink)
                        },
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // 续写请求失败时不覆盖正文，直接跳出并走下方的兜底二分拆分或不完整拦截逻辑
                    break
                }
                val mergeResult = AiProofreadProtocol.mergeStreamContinuationChecked(
                    existing = baseRaw,
                    continuation = nextCompletion.content,
                    originalChunk = chunkText,
                )
                accumulatedRaw = mergeResult.merged
                accumulatedThinking = listOf(baseThink, nextCompletion.reasoningContent)
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
                lastFinishReason = nextCompletion.finishReason
                streamEndedCleanly = nextCompletion.streamEndedCleanly
                if (mergeResult.hasAmbiguousOverlap) {
                    ambiguousContinuationOverlap = true
                    break
                }
            }

            val parsed = AiProofreadProtocol.parseResponse(
                rawResponse = accumulatedRaw,
                fallbackOriginal = chunkText,
                extraThinking = accumulatedThinking,
                finishReason = lastFinishReason,
                streamEndedCleanly = streamEndedCleanly,
            )
            val isLengthLimit = lastFinishReason.equals("length", ignoreCase = true)
            val isTruncated = AiProofreadProtocol.isLikelyTruncated(chunkText, parsed)
            val isCleanEarlyTruncation = streamEndedCleanly && isTruncated && !ambiguousContinuationOverlap
            val needsFallbackSplit = ((isLengthLimit || attemptedLengthContinuation) &&
                (ambiguousContinuationOverlap || isTruncated)) || isCleanEarlyTruncation

            // 若长段（> 800 字）触发长度上限续写仍失败，或模型正常结束但偷懒漏段/返回字数异常偏少，自动二分拆小重试
            if (needsFallbackSplit && lengthSplitRetries < maxLengthSplitRetries) {
                val halves = AiProofreadProtocol.splitChunkInHalf(chunk)
                if (halves != null) {
                    lengthSplitRetries += 1
                    pendingChunks.addFirst(halves[1])
                    pendingChunks.addFirst(halves[0])
                    totalChunksPlanned += 1
                    val splitMsg = if (isLengthLimit || attemptedLengthContinuation) {
                        "续写后仍受长度上限限制，自动拆分为更小片段重试（共 $totalChunksPlanned 段）…"
                    } else {
                        "当前片段返回字数异常偏少或未完整输出，自动拆分为更小片段重试（共 $totalChunksPlanned 段）…"
                    }
                    onProgress?.invoke(splitMsg)
                    continue
                }
            }

            if (ambiguousContinuationOverlap) {
                // 续写衔接存在歧义时不再保留本段半截断点，避免下次重试反复卡在同一处
                if (proofreadParts.isEmpty()) {
                    clearChunkCheckpoint(book.bookUrl, chapter.url)
                } else {
                    saveChunkCheckpoint(
                        ChunkProgressCheckpoint(
                            bookUrl = book.bookUrl,
                            chapterUrl = chapter.url,
                            originalHash = originalHash,
                            maxChunkChars = settings.maxChunkChars,
                            completedParts = proofreadParts.toList(),
                            remainingPendingChunks = listOf(chunk) + pendingChunks.toList(),
                            totalChunksPlanned = totalChunksPlanned,
                            lengthSplitRetries = lengthSplitRetries,
                            summaries = summaries.toList(),
                            thinkingParts = thinkingParts.toList(),
                            runningContext = runningContext,
                            allCharacters = allCharacters.toList(),
                            allRelationships = allRelationships.toList(),
                            allLocations = allLocations.toList(),
                            allItems = allItems.toList(),
                            plotParts = plotParts.toList(),
                        )
                    )
                }
                val segHint = if (totalChunksPlanned > 1) "第 ${index + 1}/$totalChunksPlanned 段" else "当前章节"
                throw NoStackTraceException("AI 校对断流续写衔接处存在无法判定的重复片段（$segHint），已保留原正文与档案")
            }

            // 断流续写仍未完整、finish_reason=length、正文块不完整或字数异常骤降时拦截
            if (AiProofreadProtocol.isLikelyTruncated(chunkText, parsed)) {
                // 若本段因断流或长度上限已收到有效半截内容，保存段内断点，下次亮屏/重试直接续写剩余部分
                if (accumulatedRaw.length >= MIN_STREAM_CONTINUE_CHARS && (!streamEndedCleanly || isLengthLimit)) {
                    saveChunkCheckpoint(
                        ChunkProgressCheckpoint(
                            bookUrl = book.bookUrl,
                            chapterUrl = chapter.url,
                            originalHash = originalHash,
                            maxChunkChars = settings.maxChunkChars,
                            completedParts = proofreadParts.toList(),
                            remainingPendingChunks = listOf(chunk) + pendingChunks.toList(),
                            totalChunksPlanned = totalChunksPlanned,
                            lengthSplitRetries = lengthSplitRetries,
                            summaries = summaries.toList(),
                            thinkingParts = thinkingParts.toList(),
                            runningContext = runningContext,
                            allCharacters = allCharacters.toList(),
                            allRelationships = allRelationships.toList(),
                            allLocations = allLocations.toList(),
                            allItems = allItems.toList(),
                            plotParts = plotParts.toList(),
                            partialChunkRaw = accumulatedRaw,
                            partialChunkThinking = accumulatedThinking,
                            partialChunkFinishReason = lastFinishReason,
                        )
                    )
                }
                val segHint = if (totalChunksPlanned > 1) "第 ${index + 1}/$totalChunksPlanned 段" else "当前章节"
                val reason = when {
                    isLengthLimit -> "输出触发长度上限（finish_reason=length）"
                    !streamEndedCleanly -> "流式响应中途断开（未正常结束）"
                    parsed.emptyMarkedContent -> "返回了空正文区块"
                    parsed.wasTruncated -> "正文区块标记不完整"
                    else -> "返回字数异常偏少（原 ${chunkText.length} 字 → 返回 ${parsed.proofreadContent.length} 字）"
                }
                throw NoStackTraceException("AI 校对未完整完成（$segHint：$reason），已保留原正文与档案")
            }

            proofreadParts.add(ProofreadChunk(parsed.proofreadContent, chunk.separatorBefore))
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
            if (pendingChunks.isNotEmpty()) {
                saveChunkCheckpoint(
                    ChunkProgressCheckpoint(
                        bookUrl = book.bookUrl,
                        chapterUrl = chapter.url,
                        originalHash = originalHash,
                        maxChunkChars = settings.maxChunkChars,
                        completedParts = proofreadParts.toList(),
                        remainingPendingChunks = pendingChunks.toList(),
                        totalChunksPlanned = totalChunksPlanned,
                        lengthSplitRetries = lengthSplitRetries,
                        summaries = summaries.toList(),
                        thinkingParts = thinkingParts.toList(),
                        runningContext = runningContext,
                        allCharacters = allCharacters.toList(),
                        allRelationships = allRelationships.toList(),
                        allLocations = allLocations.toList(),
                        allItems = allItems.toList(),
                        plotParts = plotParts.toList(),
                    )
                )
            } else {
                clearChunkCheckpoint(book.bookUrl, chapter.url)
            }
        }

        val combinedContent = AiProofreadProtocol.joinProofreadChunks(proofreadParts)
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
            // 发送的原文与写回前冲突检查必须使用同一版本，避免旧重试快照绕过冲突检测
            sourceRawSnapshot = original,
        )
    }

    /**
     * 校验章节身份与原文版本后，将校对后的正文写入书籍缓存，并原子化记录已校对章节索引。
     * 若请求期间章节已被换源/重写、手工编辑或删除缓存且未开启 [forceOverwrite]，则保留现状并返回冲突状态。
     * 写回前必须可靠落盘原文备份（绑定 chapterUrl），备份失败时中止写回。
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
        // 无论是否强制覆盖，只要当前索引章节已不存在或 URL 与请求时不同，均必须停止写回
        if (currentChapter == null ||
            (expectedChapterUrl != null && expectedChapterUrl != currentChapter.url) ||
            currentChapter.url != chapter.url
        ) {
            return ApplyResultStatus.CONFLICT_CHAPTER_CHANGED
        }
        val currentRaw = BookHelp.getContent(book, currentChapter)
        if (!forceOverwrite) {
            val conflict = detectWriteConflict(
                expectedChapterUrl = expectedChapterUrl,
                currentChapterUrl = currentChapter.url,
                expectedSourceRaw = expectedSourceRaw,
                currentRaw = currentRaw,
            )
            if (conflict != ApplyResultStatus.APPLIED) {
                return conflict
            }
        }
        val targetChapter = currentChapter
        val backupSource = currentRaw ?: expectedSourceRaw
        if (!backupSource.isNullOrEmpty() && backupSource != proofreadContent) {
            // 写回前必须确认原文备份（绑定 chapterUrl）已可靠落盘且可读，失败则中止写回
            val backedUp = BookOriginalBackupStore.saveBackup(
                bookUrl = book.bookUrl,
                chapterIndex = targetChapter.index,
                chapterUrl = targetChapter.url,
                rawContent = backupSource,
            )
            if (!backedUp) {
                return ApplyResultStatus.BACKUP_FAILED
            }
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
     * 将指定章节还原为校对前备份的原始缓存正文，核对章节 URL 后写入，
     * 并标记该章已还原（阻止后台再次自动校对改写，直到读者主动重新校对）。
     */
    fun restoreOriginal(book: Book, chapter: BookChapter): Boolean {
        val original = BookOriginalBackupStore.loadOriginal(book.bookUrl, chapter.index, chapter.url)
            ?: return false
        BookHelp.saveText(book, chapter, original)
        BookContextMemoryStore.markChapterRestored(book.bookUrl, chapter.index, book.name)
        BookOriginalBackupStore.deleteBackup(book.bookUrl, chapter.index)
        clearChunkCheckpoint(book.bookUrl, chapter.url)
        AiProofreadTaskManager.cancel(book.bookUrl, chapter.index)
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
     * 供单元测试与写回路径共用的章节身份与原文版本冲突判断：换源、手改或删除缓存均视为冲突。
     */
    internal fun detectWriteConflict(
        expectedChapterUrl: String?,
        currentChapterUrl: String?,
        expectedSourceRaw: String?,
        currentRaw: String?,
    ): ApplyResultStatus {
        if (currentChapterUrl == null || (expectedChapterUrl != null && expectedChapterUrl != currentChapterUrl)) {
            return ApplyResultStatus.CONFLICT_CHAPTER_CHANGED
        }
        if (expectedSourceRaw != null && (currentRaw == null || currentRaw != expectedSourceRaw)) {
            return ApplyResultStatus.CONFLICT_CONTENT_CHANGED
        }
        return ApplyResultStatus.APPLIED
    }
}
