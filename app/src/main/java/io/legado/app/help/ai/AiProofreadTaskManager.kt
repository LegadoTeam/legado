package io.legado.app.help.ai

import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.model.ReadBook
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级单章 AI 校对任务状态，避免弹窗重建或手机待机时丢失进度与结果。
 */
data class AiProofreadTaskState(
    val bookUrl: String,
    val chapterIndex: Int,
    val status: Status,
    val statusText: String = "",
    val outcome: AiProofreadOutcome? = null,
    val errorMessage: String? = null,
    val autoApplied: Boolean = false,
    val conflictDetected: Boolean = false,
    val streamingContent: String = "",
    val streamingThinking: String = "",
) {
    enum class Status {
        RUNNING,
        SUCCEEDED,
        FAILED,
    }

    fun matches(bookUrl: String, chapterIndex: Int): Boolean {
        return this.bookUrl == bookUrl && this.chapterIndex == chapterIndex
    }
}

/**
 * AI 校对后台任务管理器：
 * - 使用独立于 Dialog/Activity 生命周期的 SupervisorJob + IO 协程作用域
 * - 支持取消排队中与运行中的后台/手动任务，并在提交写回前校验任务代次仍有效
 * - 写回前核对章节身份与原文版本，发生变更时保留新内容并提示读者确认差异
 */
object AiProofreadTaskManager {
    private const val FAILED_RETRY_COOLDOWN_MS = 5 * 60 * 1000L
    private const val MAX_CACHED_STATES = 20

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _states = MutableStateFlow<Map<String, AiProofreadTaskState>>(emptyMap())
    val states: StateFlow<Map<String, AiProofreadTaskState>> = _states.asStateFlow()

    private val generationSeq = AtomicLong(0L)
    private val activeTokens = ConcurrentHashMap<String, Long>()
    private val manualJobs = ConcurrentHashMap<String, Job>()
    private val backgroundJobs = ConcurrentHashMap<String, Job>()
    private val backgroundChannel = Channel<Pair<String, Int>>(Channel.UNLIMITED)
    private val activeBackgroundKeys = Collections.synchronizedSet(HashSet<String>())
    private val cancelledBackgroundKeys = Collections.synchronizedSet(HashSet<String>())
    private val failedBackgroundAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var consumerJob: Job? = null

    fun keyOf(bookUrl: String, chapterIndex: Int): String = "$bookUrl#$chapterIndex"

    fun currentFor(bookUrl: String, chapterIndex: Int): AiProofreadTaskState? {
        return _states.value[keyOf(bookUrl, chapterIndex)]
    }

    @Synchronized
    private fun issueToken(key: String): Long {
        val token = generationSeq.incrementAndGet()
        activeTokens[key] = token
        return token
    }

    @Synchronized
    private fun invalidateToken(key: String) {
        activeTokens[key] = generationSeq.incrementAndGet()
    }

    @Synchronized
    private fun isTokenActive(key: String, token: Long): Boolean {
        return activeTokens[key] == token
    }

    @Synchronized
    private fun putStateIfTokenActive(key: String, token: Long, state: AiProofreadTaskState): Boolean {
        if (!isTokenActive(key, token)) return false
        putState(state)
        return true
    }

    @Synchronized
    private fun putState(state: AiProofreadTaskState) {
        val key = keyOf(state.bookUrl, state.chapterIndex)
        val next = LinkedHashMap(_states.value)
        next.remove(key)
        next[key] = state
        while (next.size > MAX_CACHED_STATES) {
            val oldestKey = next.entries.firstOrNull {
                it.value.status != AiProofreadTaskState.Status.RUNNING
            }?.key ?: break
            next.remove(oldestKey)
        }
        _states.value = next
    }

    @Synchronized
    private fun removeState(key: String) {
        if (!_states.value.containsKey(key)) return
        val next = LinkedHashMap(_states.value)
        next.remove(key)
        _states.value = next
    }

    /**
     * 在阅读器加载章节完成后触发后台自动校对（当前章 + 预校对下一章）。
     * 仅在已配置且读者显式开启「后台自动校对」时生效，已校对过的章节会自动跳过。
     */
    fun scheduleBackgroundProofread(bookUrl: String, chapterIndex: Int) {
        if (!AiProofreadConfig.autoBackground || !AiProofreadConfig.isConfigured) return
        if (bookUrl.isBlank() || chapterIndex < 0) return
        ensureConsumerStarted()
        enqueueBackground(bookUrl, chapterIndex)
        enqueueBackground(bookUrl, chapterIndex + 1)
    }

    private fun enqueueBackground(bookUrl: String, chapterIndex: Int) {
        if (BookContextMemoryStore.isChapterRestored(bookUrl, chapterIndex)) return
        val key = keyOf(bookUrl, chapterIndex)
        val lastFailed = failedBackgroundAt[key]
        if (lastFailed != null && System.currentTimeMillis() - lastFailed < FAILED_RETRY_COOLDOWN_MS) {
            return
        }
        val existing = _states.value[key]
        if (existing != null &&
            (existing.status == AiProofreadTaskState.Status.RUNNING ||
                existing.status == AiProofreadTaskState.Status.SUCCEEDED)
        ) {
            return
        }
        cancelledBackgroundKeys.remove(key).let { }
        if (activeBackgroundKeys.add(key)) {
            backgroundChannel.trySend(bookUrl to chapterIndex).let { }
        }
    }

    @Synchronized
    private fun ensureConsumerStarted() {
        if (consumerJob?.isActive == true) return
        consumerJob = scope.launch {
            for ((bookUrl, chapterIndex) in backgroundChannel) {
                val key = keyOf(bookUrl, chapterIndex)
                if (cancelledBackgroundKeys.remove(key)) {
                    activeBackgroundKeys.remove(key).let { }
                    continue
                }
                val bgJob = scope.launch {
                    runBackgroundOne(bookUrl, chapterIndex, key)
                }
                backgroundJobs[key] = bgJob
                try {
                    bgJob.join()
                } finally {
                    backgroundJobs.remove(key, bgJob).let { }
                    activeBackgroundKeys.remove(key).let { }
                }
            }
        }
    }

    private suspend fun runBackgroundOne(bookUrl: String, chapterIndex: Int, key: String) {
        if (!AiProofreadConfig.autoBackground || !AiProofreadConfig.isConfigured) return
        if (cancelledBackgroundKeys.contains(key)) return
        if (BookContextMemoryStore.isChapterProofread(bookUrl, chapterIndex)) return
        if (BookContextMemoryStore.isChapterRestored(bookUrl, chapterIndex)) return

        val currentState = _states.value[key]
        if (currentState != null &&
            (currentState.status == AiProofreadTaskState.Status.RUNNING ||
                currentState.status == AiProofreadTaskState.Status.SUCCEEDED)
        ) {
            return
        }

        val book = ReadBook.book?.takeIf { it.bookUrl == bookUrl }
            ?: appDb.bookDao.getBook(bookUrl)
            ?: return
        val chapter = appDb.bookChapterDao.getChapter(bookUrl, chapterIndex) ?: return
        val sourceContent = AiProofreadEngine.loadChapterText(book, chapter)
        if (sourceContent.isNullOrBlank()) return

        val autoApplyAuthorizedAtStart = AiProofreadConfig.autoApply
        val token = issueToken(key)
        val started = putStateIfTokenActive(
            key = key,
            token = token,
            state = AiProofreadTaskState(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                status = AiProofreadTaskState.Status.RUNNING,
                statusText = appCtx.getString(R.string.ai_proofread_connecting),
            ),
        )
        if (!started) return

        try {
            val outcome = AiProofreadEngine.proofreadChapter(
                book = book,
                chapter = chapter,
                sourceContent = sourceContent,
                onProgress = { msg ->
                    val cur = _states.value[key]
                    if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
                        putStateIfTokenActive(key, token, cur.copy(statusText = msg)).let { }
                    }
                },
                onStreamPreview = { liveContent, liveThinking ->
                    val cur = _states.value[key]
                    if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
                        putStateIfTokenActive(
                            key,
                            token,
                            cur.copy(
                                streamingContent = liveContent,
                                streamingThinking = liveThinking,
                            ),
                        ).let { }
                    }
                },
            )
            if (!isTokenActive(key, token) || !currentCoroutineContext().isActive) return

            val allowAutoApply = shouldAutoApply(autoApplyAuthorizedAtStart, AiProofreadConfig.autoApply)
            var applied = false
            var conflict = false
            if (allowAutoApply) {
                val applyStatus = applyOutcomeAndRefresh(
                    key = key,
                    token = token,
                    book = book,
                    chapter = chapter,
                    outcome = outcome,
                    showToast = true,
                )
                if (applyStatus == null) return // 任务在提交前已被取消
                applied = applyStatus == ApplyResultStatus.APPLIED
                conflict = applyStatus == ApplyResultStatus.CONFLICT_CHAPTER_CHANGED ||
                    applyStatus == ApplyResultStatus.CONFLICT_CONTENT_CHANGED
            } else {
                withContext(Dispatchers.Main) {
                    if (isTokenActive(key, token) &&
                        ReadBook.book?.bookUrl == bookUrl &&
                        ReadBook.durChapterIndex == chapterIndex
                    ) {
                        appCtx.toastOnUi(appCtx.getString(R.string.ai_proofread_bg_ready_toast, chapter.title))
                    }
                }
            }
            if (!isTokenActive(key, token)) return
            failedBackgroundAt.remove(key)
            putStateIfTokenActive(
                key = key,
                token = token,
                state = AiProofreadTaskState(
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    status = AiProofreadTaskState.Status.SUCCEEDED,
                    outcome = outcome,
                    autoApplied = applied,
                    conflictDetected = conflict,
                ),
            ).let { }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!isTokenActive(key, token)) return
            failedBackgroundAt[key] = System.currentTimeMillis()
            putStateIfTokenActive(
                key = key,
                token = token,
                state = AiProofreadTaskState(
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    status = AiProofreadTaskState.Status.FAILED,
                    errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
                ),
            ).let { }
            AppLog.put("后台 AI 校对失败(${chapter.title}): ${e.localizedMessage}", e)
        }
    }

    fun start(
        bookUrl: String,
        chapterIndex: Int,
        sourceContent: String?,
        initialStatusText: String,
        missingChapterError: String,
    ) {
        val key = keyOf(bookUrl, chapterIndex)
        failedBackgroundAt.remove(key)
        cancelledBackgroundKeys.add(key).let { }
        backgroundJobs.remove(key)?.cancel()
        manualJobs.remove(key)?.cancel()
        val autoApplyAuthorizedAtStart = AiProofreadConfig.autoApply
        val token = issueToken(key)

        putStateIfTokenActive(
            key = key,
            token = token,
            state = AiProofreadTaskState(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                status = AiProofreadTaskState.Status.RUNNING,
                statusText = initialStatusText,
            ),
        ).let { }

        val job = scope.launch {
            try {
                // 读者主动发起手动校对时，解除该章的“已还原防后台重排”标记
                BookContextMemoryStore.clearChapterRestored(bookUrl, chapterIndex)
                val book = ReadBook.book?.takeIf { it.bookUrl == bookUrl }
                    ?: appDb.bookDao.getBook(bookUrl)
                    ?: error(missingChapterError)
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, chapterIndex)
                    ?: error(missingChapterError)

                val outcome = AiProofreadEngine.proofreadChapter(
                    book = book,
                    chapter = chapter,
                    sourceContent = sourceContent?.takeIf { it.isNotBlank() },
                    onProgress = { msg ->
                        val cur = _states.value[key]
                        if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
                            putStateIfTokenActive(key, token, cur.copy(statusText = msg)).let { }
                        }
                    },
                    onStreamPreview = { liveContent, liveThinking ->
                        val cur = _states.value[key]
                        if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
                            putStateIfTokenActive(
                                key,
                                token,
                                cur.copy(
                                    streamingContent = liveContent,
                                    streamingThinking = liveThinking,
                                ),
                            ).let { }
                        }
                    },
                )
                if (!isTokenActive(key, token) || !currentCoroutineContext().isActive) return@launch

                val allowAutoApply = shouldAutoApply(autoApplyAuthorizedAtStart, AiProofreadConfig.autoApply)
                var applied = false
                var conflict = false
                if (allowAutoApply) {
                    val applyStatus = applyOutcomeAndRefresh(
                        key = key,
                        token = token,
                        book = book,
                        chapter = chapter,
                        outcome = outcome,
                        showToast = false,
                    )
                    if (applyStatus == null) return@launch
                    applied = applyStatus == ApplyResultStatus.APPLIED
                    conflict = applyStatus == ApplyResultStatus.CONFLICT_CHAPTER_CHANGED ||
                        applyStatus == ApplyResultStatus.CONFLICT_CONTENT_CHANGED
                }
                if (!isTokenActive(key, token)) return@launch

                putStateIfTokenActive(
                    key = key,
                    token = token,
                    state = AiProofreadTaskState(
                        bookUrl = bookUrl,
                        chapterIndex = chapterIndex,
                        status = AiProofreadTaskState.Status.SUCCEEDED,
                        outcome = outcome,
                        autoApplied = applied,
                        conflictDetected = conflict,
                    ),
                ).let { }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!isTokenActive(key, token)) return@launch
                putStateIfTokenActive(
                    key = key,
                    token = token,
                    state = AiProofreadTaskState(
                        bookUrl = bookUrl,
                        chapterIndex = chapterIndex,
                        status = AiProofreadTaskState.Status.FAILED,
                        errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
                    ),
                ).let { }
            } finally {
                manualJobs.remove(key)
            }
        }
        manualJobs[key] = job
    }

    /**
     * 在确认任务代次仍有效的前提下写回章节缓存并刷新阅读页；
     * 若任务已被取消则返回 null；若章节身份或原文版本变更则返回冲突状态且不覆盖缓存。
     */
    private suspend fun applyOutcomeAndRefresh(
        key: String,
        token: Long,
        book: Book,
        chapter: BookChapter,
        outcome: AiProofreadOutcome,
        showToast: Boolean,
    ): ApplyResultStatus? {
        val status = synchronized(this) {
            if (!isTokenActive(key, token)) return@synchronized null
            AiProofreadEngine.applyResult(
                book = book,
                chapter = chapter,
                proofreadContent = outcome.proofreadContent,
                extractedDelta = outcome.extractedDelta,
                saveContext = AiProofreadConfig.includeContext && AiProofreadConfig.autoExtractContext,
                expectedChapterUrl = outcome.chapterUrl,
                expectedSourceRaw = outcome.sourceRawSnapshot,
                forceOverwrite = false,
            )
        } ?: return null

        if (status != ApplyResultStatus.APPLIED) {
            withContext(Dispatchers.Main) {
                if (ReadBook.book?.bookUrl == book.bookUrl && ReadBook.durChapterIndex == chapter.index) {
                    val msgRes = if (status == ApplyResultStatus.BACKUP_FAILED) {
                        R.string.ai_proofread_backup_failed
                    } else {
                        R.string.ai_proofread_conflict_kept_new
                    }
                    appCtx.toastOnUi(appCtx.getString(msgRes))
                }
            }
            return status
        }

        withContext(Dispatchers.Main) {
            val isSameBook = ReadBook.book?.bookUrl == book.bookUrl
            if (isSameBook && ReadBook.durChapterIndex == chapter.index) {
                ReadBook.loadContent(chapter.index, resetPageOffset = false)
                if (showToast) {
                    appCtx.toastOnUi(appCtx.getString(R.string.ai_proofread_auto_done_toast, chapter.title))
                }
            } else if (isSameBook && ReadBook.durChapterIndex + 1 == chapter.index) {
                ReadBook.loadContent(chapter.index, resetPageOffset = false)
            }
        }
        return status
    }

    fun markManuallyApplied(bookUrl: String, chapterIndex: Int, appliedContent: String) {
        val key = keyOf(bookUrl, chapterIndex)
        val cur = _states.value[key] ?: return
        val updatedOutcome = cur.outcome?.copy(
            proofreadContent = appliedContent,
            sourceRawSnapshot = appliedContent,
        )
        putState(cur.copy(outcome = updatedOutcome, autoApplied = true, conflictDetected = false))
    }

    fun clearState(bookUrl: String, chapterIndex: Int) {
        val key = keyOf(bookUrl, chapterIndex)
        removeState(key)
    }

    /**
     * 同时取消该章节的手动任务、运行中的后台任务及排队中的后台任务，并立即失效其任务代次。
     */
    fun cancel(bookUrl: String, chapterIndex: Int) {
        val key = keyOf(bookUrl, chapterIndex)
        invalidateToken(key)
        cancelledBackgroundKeys.add(key).let { }
        activeBackgroundKeys.remove(key).let { }
        manualJobs.remove(key)?.cancel()
        backgroundJobs.remove(key)?.cancel()
        removeState(key)
    }

    /**
     * 供单元测试验证取消后代次失效与背景取消集合行为的轻量辅助方法。
     */
    internal fun registerTestToken(bookUrl: String, chapterIndex: Int): Long {
        val key = keyOf(bookUrl, chapterIndex)
        cancelledBackgroundKeys.remove(key).let { }
        return issueToken(key)
    }

    internal fun isTestTokenActive(bookUrl: String, chapterIndex: Int, token: Long): Boolean {
        val key = keyOf(bookUrl, chapterIndex)
        return isTokenActive(key, token) && !cancelledBackgroundKeys.contains(key)
    }

    /**
     * 自动写回必须同时满足：任务启动时已授权自动写回，且写回时该授权仍处于开启状态。
     * 防止任务启动时关闭自动写回、请求发出后才打开开关导致旧任务在未经初始授权的情况下自动覆盖正文。
     */
    internal fun shouldAutoApply(authorizedAtStart: Boolean, authorizedAtApply: Boolean): Boolean {
        return authorizedAtStart && authorizedAtApply
    }
}
