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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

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
 * - 手机息屏待机、切后台或界面重建时任务仍会继续执行并保留结果
 * - 支持阅读时后台自动校对队列（自动校对当前章与预校对下一章，已校对章节自动跳过）
 * - 缓存最近章节的完整校对结果（含 AI 思考过程与校对正文），打开弹窗即可直接查看双页签
 * - 支持按设置项 [AiProofreadConfig.autoApply] 决定校对完成后自动应用或等待人工确认
 */
object AiProofreadTaskManager {
    private const val FAILED_RETRY_COOLDOWN_MS = 5 * 60 * 1000L
    private const val MAX_CACHED_STATES = 20

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _states = MutableStateFlow<Map<String, AiProofreadTaskState>>(emptyMap())
    val states: StateFlow<Map<String, AiProofreadTaskState>> = _states.asStateFlow()

    private val manualJobs = ConcurrentHashMap<String, Job>()
    private val backgroundChannel = Channel<Pair<String, Int>>(Channel.UNLIMITED)
    private val activeBackgroundKeys = Collections.synchronizedSet(HashSet<String>())
    private val failedBackgroundAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var consumerJob: Job? = null

    fun keyOf(bookUrl: String, chapterIndex: Int): String = "$bookUrl#$chapterIndex"

    fun currentFor(bookUrl: String, chapterIndex: Int): AiProofreadTaskState? {
        return _states.value[keyOf(bookUrl, chapterIndex)]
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
     * 已配置且开启「后台自动校对」时生效，已校对过的章节会自动跳过。
     */
    fun scheduleBackgroundProofread(bookUrl: String, chapterIndex: Int) {
        if (!AiProofreadConfig.autoBackground || !AiProofreadConfig.isConfigured) return
        if (bookUrl.isBlank() || chapterIndex < 0) return
        ensureConsumerStarted()
        enqueueBackground(bookUrl, chapterIndex)
        enqueueBackground(bookUrl, chapterIndex + 1)
    }

    private fun enqueueBackground(bookUrl: String, chapterIndex: Int) {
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
        if (activeBackgroundKeys.add(key)) {
            backgroundChannel.trySend(bookUrl to chapterIndex)
        }
    }

    @Synchronized
    private fun ensureConsumerStarted() {
        if (consumerJob?.isActive == true) return
        consumerJob = scope.launch {
            for ((bookUrl, chapterIndex) in backgroundChannel) {
                val key = keyOf(bookUrl, chapterIndex)
                try {
                    runBackgroundOne(bookUrl, chapterIndex, key)
                } finally {
                    activeBackgroundKeys.remove(key)
                }
            }
        }
    }

    private suspend fun runBackgroundOne(bookUrl: String, chapterIndex: Int, key: String) {
        if (!AiProofreadConfig.autoBackground || !AiProofreadConfig.isConfigured) return
        if (BookContextMemoryStore.isChapterProofread(bookUrl, chapterIndex)) return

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

        putState(
            AiProofreadTaskState(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                status = AiProofreadTaskState.Status.RUNNING,
                statusText = appCtx.getString(R.string.ai_proofread_connecting),
            )
        )

        try {
            val outcome = AiProofreadEngine.proofreadChapter(
                book = book,
                chapter = chapter,
                sourceContent = sourceContent,
                onProgress = { msg ->
                    val cur = _states.value[key]
                    if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
                        putState(cur.copy(statusText = msg))
                    }
                },
                onStreamPreview = { liveContent, liveThinking ->
                    val cur = _states.value[key]
                    if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
                        putState(
                            cur.copy(
                                streamingContent = liveContent,
                                streamingThinking = liveThinking,
                            )
                        )
                    }
                },
            )
            val shouldAutoApply = AiProofreadConfig.autoApply
            if (shouldAutoApply) {
                applyOutcomeAndRefresh(book, chapter, outcome, showToast = true)
            } else {
                withContext(Dispatchers.Main) {
                    if (ReadBook.book?.bookUrl == bookUrl && ReadBook.durChapterIndex == chapterIndex) {
                        appCtx.toastOnUi(appCtx.getString(R.string.ai_proofread_bg_ready_toast, chapter.title))
                    }
                }
            }
            failedBackgroundAt.remove(key)
            putState(
                AiProofreadTaskState(
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    status = AiProofreadTaskState.Status.SUCCEEDED,
                    outcome = outcome,
                    autoApplied = shouldAutoApply,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failedBackgroundAt[key] = System.currentTimeMillis()
            putState(
                AiProofreadTaskState(
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    status = AiProofreadTaskState.Status.FAILED,
                    errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
                )
            )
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
        manualJobs.remove(key)?.cancel()

        putState(
            AiProofreadTaskState(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                status = AiProofreadTaskState.Status.RUNNING,
                statusText = initialStatusText,
            )
        )

        val job = scope.launch {
            try {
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
                            putState(cur.copy(statusText = msg))
                        }
                    },
                    onStreamPreview = { liveContent, liveThinking ->
                        val cur = _states.value[key]
                        if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
                            putState(
                                cur.copy(
                                    streamingContent = liveContent,
                                    streamingThinking = liveThinking,
                                )
                            )
                        }
                    },
                )

                val shouldAutoApply = AiProofreadConfig.autoApply
                if (shouldAutoApply) {
                    applyOutcomeAndRefresh(book, chapter, outcome, showToast = false)
                }

                putState(
                    AiProofreadTaskState(
                        bookUrl = bookUrl,
                        chapterIndex = chapterIndex,
                        status = AiProofreadTaskState.Status.SUCCEEDED,
                        outcome = outcome,
                        autoApplied = shouldAutoApply,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                putState(
                    AiProofreadTaskState(
                        bookUrl = bookUrl,
                        chapterIndex = chapterIndex,
                        status = AiProofreadTaskState.Status.FAILED,
                        errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
                    )
                )
            } finally {
                manualJobs.remove(key)
            }
        }
        manualJobs[key] = job
    }

    private suspend fun applyOutcomeAndRefresh(
        book: Book,
        chapter: BookChapter,
        outcome: AiProofreadOutcome,
        showToast: Boolean,
    ) {
        AiProofreadEngine.applyResult(
            book = book,
            chapter = chapter,
            proofreadContent = outcome.proofreadContent,
            extractedDelta = outcome.extractedDelta,
            saveContext = AiProofreadConfig.autoExtractContext,
        )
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
    }

    fun markManuallyApplied(bookUrl: String, chapterIndex: Int, appliedContent: String) {
        val key = keyOf(bookUrl, chapterIndex)
        val cur = _states.value[key] ?: return
        val updatedOutcome = cur.outcome?.copy(proofreadContent = appliedContent)
        putState(cur.copy(outcome = updatedOutcome, autoApplied = true))
    }

    fun cancel(bookUrl: String, chapterIndex: Int) {
        val key = keyOf(bookUrl, chapterIndex)
        manualJobs.remove(key)?.cancel()
        val cur = _states.value[key]
        if (cur != null && cur.status == AiProofreadTaskState.Status.RUNNING) {
            removeState(key)
        }
    }
}
