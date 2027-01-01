package io.legado.app.help.ai

import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isLocal
import io.legado.app.model.ReadBook
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
    val chapterUrl: String = "",
) {
    enum class Status {
        RUNNING,
        SUCCEEDED,
        FAILED,
    }

    fun matches(bookUrl: String, chapterIndex: Int): Boolean {
        return this.bookUrl == bookUrl && this.chapterIndex == chapterIndex
    }

    fun matchesChapter(
        bookUrl: String,
        chapterIndex: Int,
        expectedChapterUrl: String? = null,
    ): Boolean {
        if (this.bookUrl != bookUrl || this.chapterIndex != chapterIndex) return false
        if (!expectedChapterUrl.isNullOrBlank() &&
            this.chapterUrl.isNotBlank() &&
            this.chapterUrl != expectedChapterUrl
        ) {
            return false
        }
        return true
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
    private const val MAX_RESUME_RETRIES_PER_CHAPTER = 3
    private const val MAX_CACHED_STATES = 20
    internal const val MAX_BACKGROUND_AUTO_RETRIES = 2
    internal const val DEFAULT_BACKGROUND_RETRY_DELAY_MS = 1_500L

    @Volatile
    internal var backgroundRetryDelayMs: Long = DEFAULT_BACKGROUND_RETRY_DELAY_MS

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
    private val explicitlyCancelledKeys = Collections.synchronizedSet(HashSet<String>())
    private val explicitlyCancelledUrls = Collections.synchronizedSet(HashSet<String>())
    private val visibleDialogKeys = Collections.synchronizedSet(HashSet<String>())
    private val failedBackgroundAt = ConcurrentHashMap<String, Long>()
    private val resumeRetryCounts = ConcurrentHashMap<String, Int>()

    @Volatile
    private var consumerJob: Job? = null

    fun keyOf(bookUrl: String, chapterIndex: Int): String = "$bookUrl#$chapterIndex"

    private fun urlKeyOf(bookUrl: String, chapterUrl: String): String = "$bookUrl|$chapterUrl"

    private fun isExplicitlyCancelled(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String? = null,
    ): Boolean {
        if (!chapterUrl.isNullOrBlank() && explicitlyCancelledUrls.contains(urlKeyOf(bookUrl, chapterUrl))) {
            return true
        }
        return explicitlyCancelledKeys.contains(keyOf(bookUrl, chapterIndex))
    }

    fun setDialogVisible(bookUrl: String, chapterIndex: Int, visible: Boolean) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        val key = keyOf(bookUrl, chapterIndex)
        if (visible) { visibleDialogKeys.add(key).let { } } else { visibleDialogKeys.remove(key).let { } }
    }

    private fun isDialogVisible(key: String): Boolean = visibleDialogKeys.contains(key)

    /**
     * 读者重新开启后台自动校对后清除失败冷却与恢复重试计数，便于修复配置后立即重新生效。
     */
    fun onBackgroundAutoEnabled() {
        failedBackgroundAt.clear()
        resumeRetryCounts.clear()
    }

    private fun drainPendingBackgroundQueue() {
        while (true) {
            val queued = backgroundChannel.tryReceive().getOrNull() ?: break
            activeBackgroundKeys.remove(keyOf(queued.first, queued.second)).let { }
        }
    }

    internal fun shouldRetryBackgroundFailure(
        attemptNumber: Int,
        maxRetries: Int = MAX_BACKGROUND_AUTO_RETRIES,
        autoBackgroundEnabled: Boolean,
        tokenActive: Boolean,
        explicitlyCancelled: Boolean,
    ): Boolean {
        return tokenActive && autoBackgroundEnabled && !explicitlyCancelled && attemptNumber <= maxRetries
    }

    internal fun shouldAutoDisableBackgroundAfterFailure(
        attemptsUsed: Int,
        maxRetries: Int = MAX_BACKGROUND_AUTO_RETRIES,
        autoBackgroundEnabled: Boolean,
        tokenActive: Boolean,
        explicitlyCancelled: Boolean,
    ): Boolean {
        return tokenActive && autoBackgroundEnabled && !explicitlyCancelled && attemptsUsed > maxRetries
    }

    fun currentFor(
        bookUrl: String,
        chapterIndex: Int,
        expectedChapterUrl: String? = null,
    ): AiProofreadTaskState? {
        val state = _states.value[keyOf(bookUrl, chapterIndex)] ?: return null
        return if (state.matchesChapter(bookUrl, chapterIndex, expectedChapterUrl)) state else null
    }

    private fun getOrEvictMatchingState(
        key: String,
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String?,
    ): AiProofreadTaskState? {
        val existing = _states.value[key] ?: return null
        if (!existing.matchesChapter(bookUrl, chapterIndex, chapterUrl)) {
            if (existing.status != AiProofreadTaskState.Status.RUNNING) {
                removeState(key)
            }
            return null
        }
        return existing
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
     * 收集当前章及后续已缓存章节索引（按章节顺序）：
     * - 网络书：扫描当前章之后所有已缓存的非卷章（单次目录枚举，O(1) 判定），自动校对跟着缓存走；
     * - 本地书：保留当前章 + 下一章的安全窗口，避免本地整本上千章一次性全部排队。
     */
    private fun collectCachedFollowUpChapterIndexes(bookUrl: String, fromIndex: Int): List<Int> {
        val result = ArrayList<Int>()
        result.add(fromIndex)
        val book = ReadBook.book?.takeIf { it.bookUrl == bookUrl }
            ?: appDb.bookDao.getBook(bookUrl)
            ?: return result
        if (book.isLocal) {
            result.add(fromIndex + 1)
            return result
        }
        val cachedFiles = BookHelp.getChapterFiles(book)
        if (cachedFiles.isEmpty()) return result
        val chapters = appDb.bookChapterDao.getChapterList(bookUrl, fromIndex + 1, Int.MAX_VALUE)
        for (ch in chapters) {
            if (ch.isVolume) continue
            if (!cachedFiles.contains(ch.getFileName())) continue
            if (isExplicitlyCancelled(bookUrl, ch.index, ch.url)) continue
            if (BookContextMemoryStore.isChapterProofread(bookUrl, ch.index, ch.url)) continue
            if (BookContextMemoryStore.isChapterRestored(bookUrl, ch.index, ch.url)) continue
            result.add(ch.index)
        }
        return result
    }

    /**
     * 章节正文缓存落盘回调（由 BookHelp.saveContent 触发）：
     * 若为当前正在阅读的网络书且位于当前阅读进度及之后，立即自动加入后台校对队列。
     */
    fun onChapterCached(book: Book, chapter: BookChapter) {
        if (!AiProofreadConfig.autoBackground || !AiProofreadConfig.isConfigured) return
        if (book.isLocal || chapter.isVolume) return
        val currentBook = ReadBook.book ?: return
        if (currentBook.bookUrl != book.bookUrl) return
        if (chapter.index < ReadBook.durChapterIndex) return
        if (isExplicitlyCancelled(book.bookUrl, chapter.index, chapter.url)) return
        if (BookContextMemoryStore.isChapterProofread(book.bookUrl, chapter.index, chapter.url)) return
        if (BookContextMemoryStore.isChapterRestored(book.bookUrl, chapter.index, chapter.url)) return
        ensureConsumerStarted()
        enqueueBackground(book.bookUrl, chapter.index, chapter.url)
    }

    /**
     * 在阅读器加载章节完成后触发后台自动校对（当前章 + 后续所有已缓存章节）。
     * 仅在已配置且读者显式开启「后台自动校对」时生效，已校对过或已显式取消的章节会自动跳过。
     */
    fun scheduleBackgroundProofread(bookUrl: String, chapterIndex: Int) {
        if (!AiProofreadConfig.autoBackground || !AiProofreadConfig.isConfigured) return
        if (bookUrl.isBlank() || chapterIndex < 0) return
        ensureConsumerStarted()
        scope.launch {
            val targets = collectCachedFollowUpChapterIndexes(bookUrl, chapterIndex)
            for (idx in targets) {
                val chUrl = appDb.bookChapterDao.getChapter(bookUrl, idx)?.url
                enqueueBackground(bookUrl, idx, chUrl)
            }
        }
    }

    /**
     * 亮屏或切回阅读页时自动触发：若开启了后台自动校对，对当前章及后续已缓存章节中因息屏断网失败的任务立即解除冷却并重试
     * （单章最多自动恢复重试 3 次，避免配置错误时无限循环；显式取消过的章节不会被自动复活）。
     */
    fun onReaderResumed(bookUrl: String, chapterIndex: Int) {
        if (!AiProofreadConfig.autoBackground || !AiProofreadConfig.isConfigured) return
        if (bookUrl.isBlank() || chapterIndex < 0) return
        ensureConsumerStarted()
        scope.launch {
            val targets = collectCachedFollowUpChapterIndexes(bookUrl, chapterIndex)
            for (idx in targets) {
                val key = keyOf(bookUrl, idx)
                val chUrl = appDb.bookChapterDao.getChapter(bookUrl, idx)?.url
                if (isExplicitlyCancelled(bookUrl, idx, chUrl)) continue
                if (BookContextMemoryStore.isChapterProofread(bookUrl, idx, chUrl)) continue
                if (BookContextMemoryStore.isChapterRestored(bookUrl, idx, chUrl)) continue
                val existing = getOrEvictMatchingState(key, bookUrl, idx, chUrl)
                if (existing != null &&
                    (existing.status == AiProofreadTaskState.Status.RUNNING ||
                        existing.status == AiProofreadTaskState.Status.SUCCEEDED)
                ) {
                    continue
                }
                val wasFailed = existing?.status == AiProofreadTaskState.Status.FAILED ||
                    failedBackgroundAt.containsKey(key)
                if (wasFailed) {
                    val count = resumeRetryCounts[key] ?: 0
                    if (count >= MAX_RESUME_RETRIES_PER_CHAPTER) continue
                    resumeRetryCounts[key] = count + 1
                    failedBackgroundAt.remove(key)
                }
                enqueueBackground(bookUrl, idx, chUrl)
            }
        }
    }

    private fun enqueueBackground(bookUrl: String, chapterIndex: Int, chapterUrl: String? = null) {
        val key = keyOf(bookUrl, chapterIndex)
        // 明确取消的任务不可被自动入队（切回阅读页/缓存完成/翻页）静默复活，必须由用户主动重新发起
        if (isExplicitlyCancelled(bookUrl, chapterIndex, chapterUrl)) return
        if (BookContextMemoryStore.isChapterRestored(bookUrl, chapterIndex, chapterUrl)) return
        val lastFailed = failedBackgroundAt[key]
        if (lastFailed != null && System.currentTimeMillis() - lastFailed < FAILED_RETRY_COOLDOWN_MS) {
            return
        }
        val existing = getOrEvictMatchingState(key, bookUrl, chapterIndex, chapterUrl)
        if (existing != null &&
            (existing.status == AiProofreadTaskState.Status.RUNNING ||
                existing.status == AiProofreadTaskState.Status.SUCCEEDED)
        ) {
            return
        }
        // 已通过显式取消校验，清理此前手动启动/一次性取消残留的标记，避免后续合法重试被消费者静默丢弃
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
                if (explicitlyCancelledKeys.contains(key) || cancelledBackgroundKeys.remove(key)) {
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
        val settings = AiProofreadConfig.snapshot()
        if (!settings.autoBackground || !settings.isConfigured) return
        if (explicitlyCancelledKeys.contains(key) || cancelledBackgroundKeys.contains(key)) return

        val book = ReadBook.book?.takeIf { it.bookUrl == bookUrl }
            ?: appDb.bookDao.getBook(bookUrl)
            ?: return
        val chapter = appDb.bookChapterDao.getChapter(bookUrl, chapterIndex) ?: return
        val currentState = getOrEvictMatchingState(key, bookUrl, chapterIndex, chapter.url)
        if (currentState != null &&
            (currentState.status == AiProofreadTaskState.Status.RUNNING ||
                currentState.status == AiProofreadTaskState.Status.SUCCEEDED)
        ) {
            return
        }
        if (isExplicitlyCancelled(bookUrl, chapterIndex, chapter.url)) return
        if (BookContextMemoryStore.isChapterProofread(bookUrl, chapterIndex, chapter.url)) return
        if (BookContextMemoryStore.isChapterRestored(bookUrl, chapterIndex, chapter.url)) return
        val sourceContent = AiProofreadEngine.loadChapterText(book, chapter)
        if (sourceContent.isNullOrBlank()) return

        val autoApplyAuthorizedAtStart = settings.autoApply
        val saveContextAuthorizedAtStart = settings.effectiveAutoExtractContext
        val token = issueToken(key)
        val started = putStateIfTokenActive(
            key = key,
            token = token,
            state = AiProofreadTaskState(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                status = AiProofreadTaskState.Status.RUNNING,
                statusText = appCtx.getString(R.string.ai_proofread_connecting),
                chapterUrl = chapter.url,
            ),
        )
        if (!started) return

        var attempt = 0
        var outcome: AiProofreadOutcome? = null
        var lastError: Throwable? = null
        while (true) {
            try {
                outcome = AiProofreadEngine.proofreadChapter(
                    book = book,
                    chapter = chapter,
                    sourceContent = sourceContent,
                    settings = settings,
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
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                attempt += 1
                lastError = e
                val errReason = e.localizedMessage ?: e.javaClass.simpleName
                val shouldRetry = shouldRetryBackgroundFailure(
                    attemptNumber = attempt,
                    maxRetries = MAX_BACKGROUND_AUTO_RETRIES,
                    autoBackgroundEnabled = AiProofreadConfig.autoBackground,
                    tokenActive = isTokenActive(key, token),
                    explicitlyCancelled = isExplicitlyCancelled(bookUrl, chapterIndex, chapter.url),
                )
                if (shouldRetry) {
                    putStateIfTokenActive(
                        key = key,
                        token = token,
                        state = AiProofreadTaskState(
                            bookUrl = bookUrl,
                            chapterIndex = chapterIndex,
                            status = AiProofreadTaskState.Status.RUNNING,
                            statusText = appCtx.getString(
                                R.string.ai_proofread_bg_retrying_status,
                                attempt,
                                MAX_BACKGROUND_AUTO_RETRIES,
                            ),
                            chapterUrl = chapter.url,
                        ),
                    ).let { }
                    AppLog.put(
                        "后台 AI 校对失败，正在第 $attempt/$MAX_BACKGROUND_AUTO_RETRIES 次自动重试(${chapter.title}): $errReason",
                        e,
                    )
                    val delayMs = backgroundRetryDelayMs
                    if (delayMs > 0L) delay(delayMs)
                    continue
                }
                break
            }
        }

        if (outcome == null) {
            if (!isTokenActive(key, token)) return
            failedBackgroundAt[key] = System.currentTimeMillis()
            val errReason = lastError?.localizedMessage ?: lastError?.javaClass?.simpleName.orEmpty()
            putStateIfTokenActive(
                key = key,
                token = token,
                state = AiProofreadTaskState(
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    status = AiProofreadTaskState.Status.FAILED,
                    errorMessage = errReason,
                    chapterUrl = chapter.url,
                ),
            ).let { }
            val autoDisabled = shouldAutoDisableBackgroundAfterFailure(
                attemptsUsed = attempt,
                maxRetries = MAX_BACKGROUND_AUTO_RETRIES,
                autoBackgroundEnabled = AiProofreadConfig.autoBackground,
                tokenActive = isTokenActive(key, token),
                explicitlyCancelled = isExplicitlyCancelled(bookUrl, chapterIndex, chapter.url),
            )
            if (autoDisabled) {
                AiProofreadConfig.autoBackground = false
                AiProofreadConfig.notifyChanged()
                drainPendingBackgroundQueue()
                AppLog.put(
                    "后台自动 AI 校对重试 $MAX_BACKGROUND_AUTO_RETRIES 次后仍失败(${chapter.title})，已自动关闭后台自动校对: $errReason",
                    lastError,
                )
                withContext(Dispatchers.Main) {
                    appCtx.toastOnUi(
                        appCtx.getString(
                            R.string.ai_proofread_bg_auto_disabled_toast,
                            chapter.title,
                            errReason,
                        )
                    )
                }
            } else {
                AppLog.put("后台 AI 校对失败(${chapter.title}): $errReason", lastError)
                withContext(Dispatchers.Main) {
                    if (isTokenActive(key, token) &&
                        !isDialogVisible(key) &&
                        ReadBook.book?.bookUrl == bookUrl
                    ) {
                        val toastRes = if (ReadBook.durChapterIndex == chapterIndex) {
                            R.string.ai_proofread_failed_toast
                        } else {
                            R.string.ai_proofread_bg_failed_toast
                        }
                        appCtx.toastOnUi(appCtx.getString(toastRes, chapter.title, errReason))
                    }
                }
            }
            return
        }

        if (!isTokenActive(key, token) || !currentCoroutineContext().isActive) return

        val allowAutoApply = shouldAutoApply(autoApplyAuthorizedAtStart, AiProofreadConfig.autoApply)
        val isCurrentChapter = ReadBook.book?.bookUrl == bookUrl && ReadBook.durChapterIndex == chapterIndex
        var applied = false
        var conflict = false
        if (allowAutoApply) {
            // 当前章开启自动校对时与手动校对保持一致（弹窗未打开时弹完成+应用提醒）；后续章成功静默不打扰
            val applyStatus = applyOutcomeAndRefresh(
                key = key,
                token = token,
                book = book,
                chapter = chapter,
                outcome = outcome,
                showToast = isCurrentChapter && !isDialogVisible(key),
                saveContextAuthorizedAtStart = saveContextAuthorizedAtStart,
            )
            if (applyStatus == null) return // 任务在提交前已被取消
            if (applyStatus == ApplyResultStatus.CONFLICT_CHAPTER_CHANGED) {
                removeState(key)
                return
            }
            applied = applyStatus == ApplyResultStatus.APPLIED
            conflict = applyStatus == ApplyResultStatus.CONFLICT_CONTENT_CHANGED
        } else {
            withContext(Dispatchers.Main) {
                if (isTokenActive(key, token) &&
                    !isDialogVisible(key) &&
                    ReadBook.book?.bookUrl == bookUrl &&
                    ReadBook.durChapterIndex == chapterIndex
                ) {
                    appCtx.toastOnUi(appCtx.getString(R.string.ai_proofread_bg_ready_toast, chapter.title))
                }
            }
        }
        if (!isTokenActive(key, token)) return
        if (!applied) {
            BookContextMemoryStore.recordChapterProofreadState(
                bookUrl = book.bookUrl,
                bookName = book.name,
                chapterIndex = chapter.index,
                chapterUrl = chapter.url,
                chapterTitle = chapter.title,
                applied = false,
                changeSummary = outcome.changeSummary,
                diffLine = outcome.diffLine,
            )
        }
        failedBackgroundAt.remove(key)
        resumeRetryCounts.remove(key)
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
                chapterUrl = chapter.url,
            ),
        ).let { }
    }

    fun start(
        bookUrl: String,
        chapterIndex: Int,
        sourceContent: String?,
        initialStatusText: String,
        missingChapterError: String,
        settings: AiProofreadSettings = AiProofreadConfig.snapshot(),
    ) {
        val key = keyOf(bookUrl, chapterIndex)
        val knownUrl = _states.value[key]?.chapterUrl?.takeIf { it.isNotBlank() }
            ?: _states.value[key]?.outcome?.chapterUrl?.takeIf { it.isNotBlank() }
        failedBackgroundAt.remove(key)
        explicitlyCancelledKeys.remove(key).let { }
        if (!knownUrl.isNullOrBlank()) {
            explicitlyCancelledUrls.remove(urlKeyOf(bookUrl, knownUrl)).let { }
        }
        if (activeBackgroundKeys.contains(key)) {
            cancelledBackgroundKeys.add(key).let { }
        }
        backgroundJobs.remove(key)?.cancel()
        manualJobs.remove(key)?.cancel()
        val autoApplyAuthorizedAtStart = settings.autoApply
        val token = issueToken(key)

        putStateIfTokenActive(
            key = key,
            token = token,
            state = AiProofreadTaskState(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                status = AiProofreadTaskState.Status.RUNNING,
                statusText = initialStatusText,
                chapterUrl = knownUrl.orEmpty(),
            ),
        ).let { }

        val job = scope.launch {
            var chapterTitle = ""
            var resolvedChapterUrl = knownUrl.orEmpty()
            try {
                resumeRetryCounts.remove(key)
                val book = ReadBook.book?.takeIf { it.bookUrl == bookUrl }
                    ?: appDb.bookDao.getBook(bookUrl)
                    ?: error(missingChapterError)
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, chapterIndex)
                    ?: error(missingChapterError)
                resolvedChapterUrl = chapter.url
                explicitlyCancelledUrls.remove(urlKeyOf(bookUrl, chapter.url)).let { }
                // 读者主动发起手动校对时，解除该章的“已还原防后台重排”标记
                BookContextMemoryStore.clearChapterRestored(bookUrl, chapterIndex, chapter.url)
                chapterTitle = chapter.title
                val curRunning = _states.value[key]
                if (curRunning != null && curRunning.status == AiProofreadTaskState.Status.RUNNING && curRunning.chapterUrl != chapter.url) {
                    putStateIfTokenActive(key, token, curRunning.copy(chapterUrl = chapter.url)).let { }
                }

                val outcome = AiProofreadEngine.proofreadChapter(
                    book = book,
                    chapter = chapter,
                    sourceContent = sourceContent?.takeIf { it.isNotBlank() },
                    settings = settings,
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
                val dialogHidden = !isDialogVisible(key)
                if (allowAutoApply) {
                    val applyStatus = applyOutcomeAndRefresh(
                        key = key,
                        token = token,
                        book = book,
                        chapter = chapter,
                        outcome = outcome,
                        showToast = dialogHidden,
                        saveContextAuthorizedAtStart = settings.effectiveAutoExtractContext,
                    )
                    if (applyStatus == null) return@launch
                    applied = applyStatus == ApplyResultStatus.APPLIED
                    conflict = applyStatus == ApplyResultStatus.CONFLICT_CHAPTER_CHANGED ||
                        applyStatus == ApplyResultStatus.CONFLICT_CONTENT_CHANGED
                } else if (dialogHidden) {
                    withContext(Dispatchers.Main) {
                        if (isTokenActive(key, token) && !isDialogVisible(key)) {
                            appCtx.toastOnUi(appCtx.getString(R.string.ai_proofread_bg_ready_toast, chapter.title))
                        }
                    }
                }
                if (!isTokenActive(key, token)) return@launch
                if (!applied) {
                    BookContextMemoryStore.recordChapterProofreadState(
                        bookUrl = book.bookUrl,
                        bookName = book.name,
                        chapterIndex = chapter.index,
                        chapterUrl = chapter.url,
                        chapterTitle = chapter.title,
                        applied = false,
                        changeSummary = outcome.changeSummary,
                        diffLine = outcome.diffLine,
                    )
                }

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
                        chapterUrl = resolvedChapterUrl,
                    ),
                ).let { }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!isTokenActive(key, token)) return@launch
                val errReason = e.localizedMessage ?: e.javaClass.simpleName
                putStateIfTokenActive(
                    key = key,
                    token = token,
                    state = AiProofreadTaskState(
                        bookUrl = bookUrl,
                        chapterIndex = chapterIndex,
                        status = AiProofreadTaskState.Status.FAILED,
                        errorMessage = errReason,
                        chapterUrl = resolvedChapterUrl,
                    ),
                ).let { }
                if (!isDialogVisible(key)) {
                    withContext(Dispatchers.Main) {
                        if (isTokenActive(key, token) && !isDialogVisible(key)) {
                            val label = chapterTitle.ifBlank { "第 ${chapterIndex + 1} 章" }
                            appCtx.toastOnUi(appCtx.getString(R.string.ai_proofread_failed_toast, label, errReason))
                        }
                    }
                }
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
        saveContextAuthorizedAtStart: Boolean = true,
    ): ApplyResultStatus? {
        val status = synchronized(this) {
            if (!isTokenActive(key, token)) return@synchronized null
            AiProofreadEngine.applyResult(
                book = book,
                chapter = chapter,
                proofreadContent = outcome.proofreadContent,
                extractedDelta = outcome.extractedDelta,
                saveContext = saveContextAuthorizedAtStart &&
                    AiProofreadConfig.includeContext &&
                    AiProofreadConfig.autoExtractContext,
                expectedChapterUrl = outcome.chapterUrl,
                expectedSourceRaw = outcome.sourceRawSnapshot,
                forceOverwrite = false,
                changeSummary = outcome.changeSummary,
                diffLine = outcome.diffLine,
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
            } else if (isSameBook && ReadBook.durChapterIndex + 1 == chapter.index) {
                ReadBook.loadContent(chapter.index, resetPageOffset = false)
            }
            if (showToast) {
                appCtx.toastOnUi(appCtx.getString(R.string.ai_proofread_auto_done_toast, chapter.title))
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
    fun cancel(bookUrl: String, chapterIndex: Int, chapterUrl: String? = null) {
        val key = keyOf(bookUrl, chapterIndex)
        val effectiveUrl = chapterUrl?.takeIf { it.isNotBlank() }
            ?: _states.value[key]?.chapterUrl?.takeIf { it.isNotBlank() }
            ?: _states.value[key]?.outcome?.chapterUrl?.takeIf { it.isNotBlank() }
            ?: ReadBook.curTextChapter?.chapter
                ?.takeIf { it.bookUrl == bookUrl && it.index == chapterIndex }
                ?.url
                ?.takeIf { it.isNotBlank() }
        invalidateToken(key)
        if (!effectiveUrl.isNullOrBlank()) {
            explicitlyCancelledUrls.add(urlKeyOf(bookUrl, effectiveUrl)).let { }
        } else {
            explicitlyCancelledKeys.add(key).let { }
        }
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
        explicitlyCancelledKeys.remove(key).let { }
        cancelledBackgroundKeys.remove(key).let { }
        return issueToken(key)
    }

    internal fun isTestTokenActive(bookUrl: String, chapterIndex: Int, token: Long): Boolean {
        val key = keyOf(bookUrl, chapterIndex)
        return isTokenActive(key, token) && !cancelledBackgroundKeys.contains(key) && !explicitlyCancelledKeys.contains(key)
    }

    /**
     * 自动写回必须同时满足：任务启动时已授权自动写回，且写回时该授权仍处于开启状态。
     * 防止任务启动时关闭自动写回、请求发出后才打开开关导致旧任务在未经初始授权的情况下自动覆盖正文。
     */
    internal fun shouldAutoApply(authorizedAtStart: Boolean, authorizedAtApply: Boolean): Boolean {
        return authorizedAtStart && authorizedAtApply
    }
}
