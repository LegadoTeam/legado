package io.legado.app.service

import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import com.script.ScriptException
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.entities.SourceSimilarityFilterRecord
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.exception.TocEmptyException
import io.legado.app.help.IntentData
import io.legado.app.help.http.FailOnTransientHttpError
import io.legado.app.help.http.SubRequestConcurrencyLimit
import io.legado.app.help.http.TransientHttpStatusException
import io.legado.app.help.source.SuppressSourceNavigation
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.model.similarity.ChapterCandidate
import io.legado.app.model.similarity.ChapterTitleMatcher
import io.legado.app.model.similarity.ContentNormalizer
import io.legado.app.model.similarity.GranularityMismatchReason
import io.legado.app.model.similarity.SimilarityFilterBenchmark
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.SourceSimilarityFilterConfig
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import io.legado.app.model.similarity.TextSimilarity
import io.legado.app.model.similarity.validateBenchmarkInputs
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.source.filter.SourceSimilarityFilterActivity
import io.legado.app.utils.ChineseUtils
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.htmlunit.corejs.javascript.WrappedException
import splitties.init.appCtx
import splitties.systemservices.notificationManager
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * 书源相似度过滤前台服务（独立于 CheckSourceService，使用 dataSync 类型与 Host 级限流）。
 */
class SourceSimilarityFilterService : BaseService() {

    private var workerDispatcher: ExecutorCoroutineDispatcher? = null
    private var filterJob: Job? = null

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var latestStartId = 0

    @Volatile
    private var cancelledByUser = false

    private val notificationLock = Any()
    private var lastNotifyElapsedMs = 0L
    private var notificationMsg = appCtx.getString(R.string.service_starting)

    private val notificationBuilder by lazy {
        NotificationCompat.Builder(this, AppConst.channelIdReadAloud)
            .setSmallIcon(R.drawable.ic_network_check)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(getString(R.string.source_similarity_filter))
            .setContentIntent(
                activityPendingIntent<SourceSimilarityFilterActivity>("similarityFilterActivity")
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val superResult = super.onStartCommand(intent, flags, startId)
        if (superResult == START_NOT_STICKY) {
            handleForegroundStartDenied(intent)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            IntentAction.start -> {
                val sessionId = intent.getLongExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, 0L)
                val targets = IntentData.get<List<BookSourcePart>>(
                    intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_TARGETS_KEY)
                )
                val benchmark = IntentData.get<SimilarityFilterBenchmark>(
                    intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_BENCHMARK_KEY)
                )
                if (sessionId > 0L && targets != null && benchmark != null) {
                    startFilter(sessionId, targets, benchmark, startId)
                } else {
                    if (sessionId > 0L) {
                        SourceSimilarityFilterManager.onSessionFinished(sessionId, cancelled = true)
                    }
                    if (filterJob?.isCompleted != false) {
                        stopSelf(startId)
                    }
                }
            }

            IntentAction.stop -> {
                val sessionId = intent.getLongExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, 0L)
                if (sessionId == 0L || sessionId == activeSessionId) {
                    cancelledByUser = true
                    val job = filterJob
                    if (job != null && !job.isCompleted) {
                        job.cancel()
                    } else {
                        val targetSid = if (activeSessionId > 0L) activeSessionId else sessionId
                        if (targetSid > 0L) {
                            SourceSimilarityFilterManager.onSessionFinishedAsync(targetSid, cancelled = true)
                        }
                        stopSelf(startId)
                    }
                } else if (filterJob?.isCompleted != false) {
                    if (activeSessionId == 0L && sessionId > 0L) {
                        SourceSimilarityFilterManager.onSessionFinishedAsync(sessionId, cancelled = true)
                    }
                    stopSelf(startId)
                }
            }

            else -> {
                if (filterJob?.isCompleted != false) {
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleForegroundStartDenied(intent: Intent?) {
        intent ?: return
        intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_TARGETS_KEY)?.let {
            IntentData.get<Any>(it)
        }
        intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_BENCHMARK_KEY)?.let {
            IntentData.get<Any>(it)
        }
        val sessionId = intent.getLongExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, 0L)
        if (intent.action == IntentAction.start) {
            if (sessionId > 0L) {
                SourceSimilarityFilterManager.onSessionStartDenied(sessionId)
            }
            toastOnUi(getString(R.string.similarity_filter_foreground_denied))
        } else if (sessionId > 0L) {
            SourceSimilarityFilterManager.onSessionFinished(sessionId, cancelled = true)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        filterJob?.cancel()
        workerDispatcher?.close()
        workerDispatcher = null
        notificationManager.cancel(NotificationId.SourceSimilarityFilterService)
        val sid = activeSessionId
        if (sid > 0L && SourceSimilarityFilterManager.state.value.running &&
            SourceSimilarityFilterManager.state.value.sessionId == sid
        ) {
            SourceSimilarityFilterManager.onSessionFinishedAsync(sid, cancelled = true)
        }
    }

    override fun startForegroundNotification() {
        synchronized(notificationLock) {
            notificationBuilder.setContentText(notificationMsg)
            startForeground(NotificationId.SourceSimilarityFilterService, notificationBuilder.build())
        }
    }

    private fun updateNotification(msg: String, force: Boolean = false) {
        synchronized(notificationLock) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastNotifyElapsedMs < NOTIFY_THROTTLE_MS) {
                return
            }
            lastNotifyElapsedMs = now
            notificationMsg = msg
            notificationBuilder.setContentText(msg)
            notificationManager.notify(
                NotificationId.SourceSimilarityFilterService,
                notificationBuilder.build(),
            )
        }
    }

    private fun startFilter(
        sessionId: Long,
        targets: List<BookSourcePart>,
        benchmark: SimilarityFilterBenchmark,
        startId: Int,
    ) {
        if (filterJob?.isCompleted == false) {
            toastOnUi(getString(R.string.similarity_filter_already_running))
            return
        }
        activeSessionId = sessionId
        cancelledByUser = false

        val concurrency = benchmark.concurrency.coerceIn(1, 32)
        val perHostLimit = benchmark.perHostLimit.coerceIn(1, 8)

        // 懒创建匹配本次并发的有界线程池
        workerDispatcher?.close()
        val dispatcher = Executors.newFixedThreadPool(min(concurrency, AppConst.MAX_THREAD))
            .asCoroutineDispatcher()
        workerDispatcher = dispatcher

        synchronized(notificationLock) {
            notificationBuilder.clearActions()
            notificationBuilder.addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<SourceSimilarityFilterService>(IntentAction.stop, sessionId.hashCode()) {
                    putExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, sessionId)
                }
            )
        }

        val total = targets.size
        val completed = AtomicInteger(0)
        updateNotification(getString(R.string.progress_show, "", 0, total), force = true)

        val globalSemaphore = Semaphore(concurrency)
        val hostSemaphores = ConcurrentHashMap<String, Semaphore>()

        val abortedInvalidInput = AtomicBoolean(false)
        val job = lifecycleScope.launch(dispatcher) {
            // 并发启动前单线程预热繁简词典，消除首次并发初始化竞态
            ChineseUtils.fixT2sDict()
            if (validateBenchmarkInputs(
                    bookName = benchmark.bookName,
                    chapterTitle = benchmark.chapterTitle,
                    rawContent = benchmark.rawContent,
                ) != null
            ) {
                abortedInvalidInput.set(true)
                return@launch
            }
            // 后台 IO 线程持久化基准配置，避免主线程同步写 CacheManager SQLite
            runCatching { SourceSimilarityFilterConfig.saveFromBenchmark(benchmark) }
            // 预先触发基准归一化与 hash 计算（lazy 单线程初始化）
            val benchmarkHash = benchmark.benchmarkHash
            val benchmarkClean = benchmark.normalizedContent.cleanText
            val benchmarkCleanLen = benchmarkClean.length

            val cachedRecords = if (benchmark.incrementalOnly) {
                runCatching {
                    appDb.sourceSimilarityFilterRecordDao.getByBenchmarkHash(benchmarkHash)
                        .associateBy { it.bookSourceUrl }
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }

            val tasks = targets.map { part ->
                async {
                    currentCoroutineContext().ensureActive()
                    val itemResult = try {
                        evaluateOneSource(
                            selected = part,
                            benchmark = benchmark,
                            benchmarkHash = benchmarkHash,
                            benchmarkClean = benchmarkClean,
                            benchmarkCleanLen = benchmarkCleanLen,
                            cachedRecord = cachedRecords[part.bookSourceUrl],
                            globalSemaphore = globalSemaphore,
                            hostSemaphores = hostSemaphores,
                            perHostLimit = perHostLimit,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        SimilarityFilterItemResult(
                            source = part.copy(sourceRevision = ""),
                            status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                            benchmarkCleanLength = benchmarkCleanLen,
                            detail = "处理异常: ${t.localizedMessage.orEmpty().take(80)}",
                            hostKey = BookSourceUrlNormalizer.extractRateLimitHostKey(null, part.bookSourceUrl),
                        )
                    }
                    val done = completed.incrementAndGet()
                    if (itemResult == null) {
                        SourceSimilarityFilterManager.onItemExcludedNonText(sessionId)
                        updateNotification(
                            getString(R.string.progress_show, part.bookSourceName, done, total),
                            force = done == total,
                        )
                    } else {
                        updateNotification(
                            getString(R.string.progress_show, itemResult.source.bookSourceName, done, total),
                            force = done == total,
                        )
                        SourceSimilarityFilterManager.onItemCompleted(sessionId, itemResult)
                    }
                }
            }
            tasks.awaitAll()
        }

        filterJob = job
        job.invokeOnCompletion { cause ->
            val wasCancelled = cancelledByUser || cause is CancellationException
            if (abortedInvalidInput.get()) {
                SourceSimilarityFilterManager.onSessionStartDenied(sessionId)
                lifecycleScope.launch(Dispatchers.Main.immediate) {
                    if (activeSessionId == sessionId) {
                        stopSelf(latestStartId)
                    }
                }
            } else {
                // 在后台线程完成去重聚类后再回主线程 stopSelf，避免大合集结束/取消时阻塞主线程
                SourceSimilarityFilterManager.onSessionFinishedAsync(
                    sessionId = sessionId,
                    cancelled = wasCancelled,
                ) {
                    lifecycleScope.launch(Dispatchers.Main.immediate) {
                        if (activeSessionId == sessionId) {
                            stopSelf(latestStartId)
                        }
                    }
                }
            }
        }
    }

    internal suspend fun evaluateOneSource(
        selected: BookSourcePart,
        benchmark: SimilarityFilterBenchmark,
        benchmarkHash: String,
        benchmarkClean: String,
        benchmarkCleanLen: Int,
        cachedRecord: SourceSimilarityFilterRecord?,
        globalSemaphore: Semaphore,
        hostSemaphores: ConcurrentHashMap<String, Semaphore>,
        perHostLimit: Int,
        db: AppDatabase = appDb,
    ): SimilarityFilterItemResult? {
        val (initialPart, initialSource) = db.runInTransaction(Callable {
            val part = db.bookSourceDao.getBookSourcePart(selected.bookSourceUrl)
            val full = if (part != null) db.bookSourceDao.getBookSource(selected.bookSourceUrl) else null
            part to full
        })
        if (initialPart == null || initialSource == null) {
            return SimilarityFilterItemResult(
                source = selected.copy(sourceRevision = ""),
                status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                benchmarkCleanLength = benchmarkCleanLen,
                detail = "书源已被删除",
                hostKey = BookSourceUrlNormalizer.extractRateLimitHostKey(null, selected.bookSourceUrl),
            )
        }

        // 排队前/开始时已被替换为非文本书源：直接排除，不进入过滤结果，避免「全选」误禁非文本源
        if (initialPart.bookSourceType != BookSourceType.default ||
            initialSource.bookSourceType != BookSourceType.default
        ) {
            return null
        }

        val initialHostKey = BookSourceUrlNormalizer.extractRateLimitHostKey(
            initialSource.searchUrl,
            initialSource.bookSourceUrl,
        )

        // 无搜索规则且非 JS 源
        if (!initialSource.isJsSource() && initialSource.searchUrl.isNullOrBlank()) {
            val detail = "无搜索规则"
            persistRecord(
                db = db,
                source = initialSource,
                selected = initialPart,
                benchmarkHash = benchmarkHash,
                status = SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH,
                detail = detail,
            )
            return SimilarityFilterItemResult(
                source = initialPart,
                status = SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH,
                benchmarkCleanLength = benchmarkCleanLen,
                detail = detail,
                hostKey = initialHostKey,
            )
        }

        // 增量模式复用判断（基于当前 sourceRevision + 当前阈值重算 + 内容指纹/多候选一致性校验）
        if (benchmark.incrementalOnly && cachedRecord != null &&
            initialPart.sourceRevision.isNotEmpty() &&
            cachedRecord.sourceRevision == initialPart.sourceRevision
        ) {
            val cachedStatus = SimilarityFilterStatus.fromNameOrDefault(cachedRecord.status)
            val reclassified = TextSimilarity.reclassifyWithThresholds(
                cachedStatus = cachedStatus,
                candidateCleanLength = cachedRecord.candidateCleanLength,
                lengthRatio = cachedRecord.lengthRatio,
                similarity = cachedRecord.similarity,
                minLengthRatio = benchmark.minLengthRatio,
                maxLengthRatio = benchmark.maxLengthRatio,
                minSimilarity = benchmark.minSimilarity,
                hasContentFingerprint = cachedRecord.contentFingerprint != null,
                hasMultipleCandidates = cachedRecord.hasMultipleCandidates,
                evaluatedMinLengthRatio = cachedRecord.evaluatedMinLengthRatio,
                evaluatedMaxLengthRatio = cachedRecord.evaluatedMaxLengthRatio,
                evaluatedMinSimilarity = cachedRecord.evaluatedMinSimilarity,
            )
            if (reclassified != null) {
                return SimilarityFilterItemResult(
                    source = initialPart,
                    status = reclassified,
                    similarity = cachedRecord.similarity,
                    jaccard = cachedRecord.jaccard,
                    containment = cachedRecord.containment,
                    lengthRatio = cachedRecord.lengthRatio,
                    candidateCleanLength = cachedRecord.candidateCleanLength,
                    benchmarkCleanLength = benchmarkCleanLen,
                    respondTime = cachedRecord.respondTime,
                    matchedBookName = cachedRecord.matchedBookName,
                    matchedAuthor = cachedRecord.matchedAuthor,
                    matchedChapterTitle = cachedRecord.matchedChapterTitle,
                    contentPreview = cachedRecord.contentPreview,
                    contentFingerprint = cachedRecord.contentFingerprint,
                    detail = buildStatusDetail(
                        status = reclassified,
                        similarity = cachedRecord.similarity,
                        candidateCleanLength = cachedRecord.candidateCleanLength,
                        benchmarkCleanLength = benchmarkCleanLen,
                        lengthRatio = cachedRecord.lengthRatio,
                        fallbackDetail = cachedRecord.detail,
                    ),
                    fromCache = true,
                    hostKey = initialHostKey,
                )
            }
        }

        // 按固定偏序先获取同域名信号量再获取全局信号量，消除同域名队头阻塞且无死锁风险；缓存命中与无搜索书源不占用槽位
        val hostSem = hostSemaphores.computeIfAbsent(initialHostKey) { Semaphore(perHostLimit) }
        hostSem.acquire()
        return try {
            val result = run {
                globalSemaphore.acquire()
                try {
                    currentCoroutineContext().ensureActive()
                    // 出队真正执行前再次回查数据库，排除排队等待期间已被替换为非文本类型或被删除的同地址源
                    val (currentPart, source) = db.runInTransaction(Callable {
                        val part = db.bookSourceDao.getBookSourcePart(selected.bookSourceUrl)
                        val full = if (part != null) db.bookSourceDao.getBookSource(selected.bookSourceUrl) else null
                        part to full
                    })
                    if (currentPart == null || source == null) {
                        return@run SimilarityFilterItemResult(
                            source = selected.copy(sourceRevision = ""),
                            status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                            benchmarkCleanLength = benchmarkCleanLen,
                            detail = "书源已被删除",
                            hostKey = initialHostKey,
                        )
                    }
                    if (currentPart.bookSourceType != BookSourceType.default ||
                        source.bookSourceType != BookSourceType.default
                    ) {
                        return@run null
                    }
                    val hostKey = BookSourceUrlNormalizer.extractRateLimitHostKey(
                        source.searchUrl,
                        source.bookSourceUrl,
                    )
                    if (!source.isJsSource() && source.searchUrl.isNullOrBlank()) {
                        val detail = "无搜索规则"
                        persistRecord(
                            db = db,
                            source = source,
                            selected = currentPart,
                            benchmarkHash = benchmarkHash,
                            status = SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH,
                            detail = detail,
                        )
                        return@run SimilarityFilterItemResult(
                            source = currentPart,
                            status = SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH,
                            benchmarkCleanLength = benchmarkCleanLen,
                            detail = detail,
                            hostKey = hostKey,
                        )
                    }

                    val startAt = SystemClock.elapsedRealtime()
                    val deadline = startAt + benchmark.timeoutSeconds * 1000L
                    val pipelineResult = withContext(
                        SuppressSourceNavigation +
                            FailOnTransientHttpError +
                            SubRequestConcurrencyLimit(1)
                    ) {
                        runSingleSourcePipeline(
                            source = source,
                            selected = currentPart,
                            benchmark = benchmark,
                            benchmarkClean = benchmarkClean,
                            benchmarkCleanLen = benchmarkCleanLen,
                            deadline = deadline,
                            startAt = startAt,
                            hostKey = hostKey,
                        )
                    }
                    // 抓取完成后再次确认未被替换为非文本源，再落库与返回结果
                    val latestPartAfterFetch = db.bookSourceDao.getBookSourcePart(selected.bookSourceUrl)
                    if (latestPartAfterFetch != null &&
                        latestPartAfterFetch.bookSourceType != BookSourceType.default
                    ) {
                        return@run null
                    }
                    val item = pipelineResult.item
                    persistRecord(
                        db = db,
                        source = source,
                        selected = currentPart,
                        benchmarkHash = benchmarkHash,
                        status = item.status,
                        similarity = item.similarity,
                        jaccard = item.jaccard,
                        containment = item.containment,
                        lengthRatio = item.lengthRatio,
                        candidateCleanLength = item.candidateCleanLength,
                        respondTime = item.respondTime,
                        matchedBookName = item.matchedBookName,
                        matchedAuthor = item.matchedAuthor,
                        matchedChapterTitle = item.matchedChapterTitle,
                        contentPreview = item.contentPreview,
                        contentFingerprint = item.contentFingerprint,
                        detail = item.detail,
                        hasMultipleCandidates = pipelineResult.hasMultipleCandidates,
                        evaluatedMinLengthRatio = benchmark.minLengthRatio,
                        evaluatedMaxLengthRatio = benchmark.maxLengthRatio,
                        evaluatedMinSimilarity = benchmark.minSimilarity,
                    )
                    item
                } finally {
                    globalSemaphore.release()
                }
            }
            // 同域名释放前的轻量抖动放在全局信号量外：不占全局并发槽，取消时直接跳过进入 finally 释放 hostSem
            if (result != null) {
                delay(150L)
            }
            result
        } finally {
            hostSem.release()
        }
    }

    private data class PipelineEvaluationResult(
        val item: SimilarityFilterItemResult,
        val hasMultipleCandidates: Boolean = false,
    )

    private suspend fun runSingleSourcePipeline(
        source: BookSource,
        selected: BookSourcePart,
        benchmark: SimilarityFilterBenchmark,
        benchmarkClean: String,
        benchmarkCleanLen: Int,
        deadline: Long,
        startAt: Long,
        hostKey: String,
    ): PipelineEvaluationResult {
        fun elapsed() = (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(1L)

        try {
            // 1. 搜索书名（预算内最多 1 次轻量 IO 重试，使用与 benchmarkHash 一致的去空白搜索词）
            val searchBooks = runStageWithRetry(deadline, STAGE_CAP_SEARCH_MS) {
                WebBook.searchBookAwait(source, benchmark.searchKeyword)
            }
            val matchedBooks = selectCandidateBooks(searchBooks, benchmark)
            if (matchedBooks.isEmpty()) {
                return PipelineEvaluationResult(
                    item = SimilarityFilterItemResult(
                        source = selected,
                        status = SimilarityFilterStatus.BOOK_NOT_FOUND,
                        benchmarkCleanLength = benchmarkCleanLen,
                        respondTime = elapsed(),
                        detail = "未搜到匹配书名",
                        hostKey = hostKey,
                    ),
                )
            }
            val hasMultipleCandidates = matchedBooks.size > 1

            var bestFallback: SimilarityFilterItemResult? = null
            var firstNetworkError: SimilarityFilterItemResult? = null
            for ((candIdx, searchBook) in matchedBooks.withIndex()) {
                if (candIdx > 0 && remainingBudget(deadline) < MIN_BUDGET_FOR_EXTRA_MS) {
                    if (firstNetworkError == null) {
                        firstNetworkError = SimilarityFilterItemResult(
                            source = selected,
                            status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                            benchmarkCleanLength = benchmarkCleanLen,
                            respondTime = elapsed(),
                            detail = "剩余超时预算不足，未完成全部候选核验",
                            hostKey = hostKey,
                        )
                    }
                    break
                }
                val attempt = try {
                    evaluateBookCandidate(
                        source = source,
                        selected = selected,
                        book = searchBook.toBook(),
                        benchmark = benchmark,
                        benchmarkClean = benchmarkClean,
                        benchmarkCleanLen = benchmarkCleanLen,
                        deadline = deadline,
                        startAt = startAt,
                        hostKey = hostKey,
                    )
                } catch (e: SourceBudgetExceededException) {
                    throw e
                } catch (e: CancellationException) {
                    if (e is TimeoutCancellationException) {
                        if (candIdx < matchedBooks.lastIndex && remainingBudget(deadline) >= MIN_BUDGET_FOR_EXTRA_MS) {
                            SimilarityFilterItemResult(
                                source = selected,
                                status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                                benchmarkCleanLength = benchmarkCleanLen,
                                respondTime = elapsed(),
                                detail = "候选书抓取超时",
                                hostKey = hostKey,
                            )
                        } else {
                            throw e
                        }
                    } else {
                        throw e
                    }
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    mapThrowableToResult(
                        throwable = e,
                        selected = selected,
                        benchmark = benchmark,
                        benchmarkCleanLen = benchmarkCleanLen,
                        elapsedMs = elapsed(),
                        hostKey = hostKey,
                    )
                }
                if (attempt.status == SimilarityFilterStatus.PASSED) {
                    return PipelineEvaluationResult(
                        item = attempt,
                        hasMultipleCandidates = hasMultipleCandidates,
                    )
                }
                if (attempt.status == SimilarityFilterStatus.NETWORK_OR_ERROR && firstNetworkError == null) {
                    firstNetworkError = attempt
                }
                if (bestFallback == null || shouldPreferFallback(attempt, bestFallback)) {
                    bestFallback = attempt
                }
            }
            // 若无候选通过且任一候选遭遇 429/5xx/超时/单节整章不可比等状态，返回待复核异常保留重试，避免被其他候选的“不符”覆盖并默认勾选
            val finalItem = firstNetworkError ?: bestFallback ?: SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.BOOK_NOT_FOUND,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsed(),
                detail = "未搜到匹配书名",
                hostKey = hostKey,
            )
            return PipelineEvaluationResult(
                item = finalItem,
                hasMultipleCandidates = hasMultipleCandidates,
            )
        } catch (e: SourceBudgetExceededException) {
            return PipelineEvaluationResult(
                item = SimilarityFilterItemResult(
                    source = selected,
                    status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                    benchmarkCleanLength = benchmarkCleanLen,
                    respondTime = elapsed(),
                    detail = "抓取超时（>${benchmark.timeoutSeconds}s）",
                    hostKey = hostKey,
                ),
            )
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) {
                return PipelineEvaluationResult(
                    item = SimilarityFilterItemResult(
                        source = selected,
                        status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                        benchmarkCleanLength = benchmarkCleanLen,
                        respondTime = elapsed(),
                        detail = "抓取超时（>${benchmark.timeoutSeconds}s）",
                        hostKey = hostKey,
                    ),
                )
            }
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            return PipelineEvaluationResult(
                item = mapThrowableToResult(
                    throwable = e,
                    selected = selected,
                    benchmark = benchmark,
                    benchmarkCleanLen = benchmarkCleanLen,
                    elapsedMs = elapsed(),
                    hostKey = hostKey,
                ),
            )
        }
    }

    internal fun shouldPreferFallback(
        candidate: SimilarityFilterItemResult,
        currentBest: SimilarityFilterItemResult,
    ): Boolean {
        if (candidate.status == SimilarityFilterStatus.NETWORK_OR_ERROR &&
            currentBest.status != SimilarityFilterStatus.NETWORK_OR_ERROR
        ) {
            return true
        }
        if (currentBest.status == SimilarityFilterStatus.NETWORK_OR_ERROR &&
            candidate.status != SimilarityFilterStatus.NETWORK_OR_ERROR
        ) {
            return false
        }
        if (candidate.similarity != currentBest.similarity) {
            return candidate.similarity > currentBest.similarity
        }
        if (candidate.status == SimilarityFilterStatus.LENGTH_MISMATCH &&
            currentBest.status == SimilarityFilterStatus.LENGTH_MISMATCH
        ) {
            val candValid = candidate.candidateCleanLength > 0 && candidate.lengthRatio > 0f
            val bestValid = currentBest.candidateCleanLength > 0 && currentBest.lengthRatio > 0f
            if (candValid != bestValid) return candValid
            if (candValid && bestValid) {
                val candDist = abs(ln(candidate.lengthRatio.toDouble()))
                val bestDist = abs(ln(currentBest.lengthRatio.toDouble()))
                if (candDist != bestDist) return candDist < bestDist
            }
        }
        return candidate.candidateCleanLength > currentBest.candidateCleanLength
    }

    private fun mapThrowableToResult(
        throwable: Throwable,
        selected: BookSourcePart,
        benchmark: SimilarityFilterBenchmark,
        benchmarkCleanLen: Int,
        elapsedMs: Long,
        hostKey: String,
    ): SimilarityFilterItemResult {
        return when (throwable) {
            is TocEmptyException -> SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.CHAPTER_NOT_FOUND,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsedMs,
                detail = throwable.localizedMessage ?: "目录为空",
                hostKey = hostKey,
            )

            is ContentEmptyException -> SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.LENGTH_MISMATCH,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsedMs,
                detail = "正文为空（0/$benchmarkCleanLen 字）",
                hostKey = hostKey,
            )

            is NoStackTraceException -> {
                val msg = throwable.localizedMessage.orEmpty()
                val status = if (msg.contains("搜索url不能为空")) {
                    SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
                } else {
                    SimilarityFilterStatus.NETWORK_OR_ERROR
                }
                SimilarityFilterItemResult(
                    source = selected,
                    status = status,
                    benchmarkCleanLength = benchmarkCleanLen,
                    respondTime = elapsedMs,
                    detail = msg.ifBlank { "书源规则异常" },
                    hostKey = hostKey,
                )
            }

            is TransientHttpStatusException -> {
                val detail = when (throwable.code) {
                    401, 403, 407, 451 -> "HTTP ${throwable.code} 访问受限，保留待复核"
                    429 -> "HTTP 429 请求限流，保留待复核"
                    else -> "HTTP ${throwable.code} 请求异常"
                }
                SimilarityFilterItemResult(
                    source = selected,
                    status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                    benchmarkCleanLength = benchmarkCleanLen,
                    respondTime = elapsedMs,
                    detail = detail,
                    hostKey = hostKey,
                )
            }

            is ScriptException -> SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsedMs,
                detail = "JS 脚本异常: ${throwable.localizedMessage.orEmpty().take(80)}",
                hostKey = hostKey,
            )

            is WrappedException -> SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsedMs,
                detail = "JS 异常: ${throwable.localizedMessage.orEmpty().take(80)}",
                hostKey = hostKey,
            )

            else -> SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsedMs,
                detail = "网络/请求异常: ${throwable.localizedMessage.orEmpty().take(80)}",
                hostKey = hostKey,
            )
        }
    }

    private suspend fun evaluateBookCandidate(
        source: BookSource,
        selected: BookSourcePart,
        book: Book,
        benchmark: SimilarityFilterBenchmark,
        benchmarkClean: String,
        benchmarkCleanLen: Int,
        deadline: Long,
        startAt: Long,
        hostKey: String,
    ): SimilarityFilterItemResult {
        fun elapsed() = (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(1L)

        // 2. 若 tocUrl 为空，先拉取详情页补全 tocUrl
        if (book.tocUrl.isBlank()) {
            runStageWithRetry(deadline, STAGE_CAP_INFO_MS) {
                WebBook.getBookInfoAwait(source, book)
            }
        }

        // 3. 拉取目录并定位目标章
        val chapters = runStageWithRetry(deadline, STAGE_CAP_TOC_MS) {
            WebBook.getChapterListAwait(source, book).getOrThrow()
        }
        if (chapters.isEmpty()) {
            return SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.CHAPTER_NOT_FOUND,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsed(),
                matchedBookName = book.name,
                matchedAuthor = book.author,
                detail = "目录为空",
                hostKey = hostKey,
            )
        }

        val candidates = chapters.mapIndexed { idx, ch ->
            ChapterCandidate(index = idx, title = ch.title, url = ch.url, isVolume = ch.isVolume)
        }
        val matchResult = ChapterTitleMatcher.matchTargetChaptersWithInfo(candidates, benchmark.chapterTitle)
        val matched = matchResult.chapters
        if (matched.isEmpty()) {
            return SimilarityFilterItemResult(
                source = selected,
                status = SimilarityFilterStatus.CHAPTER_NOT_FOUND,
                benchmarkCleanLength = benchmarkCleanLen,
                respondTime = elapsed(),
                matchedBookName = book.name,
                matchedAuthor = book.author,
                detail = "目录共 ${chapters.size} 章，未找到目标章节",
                hostKey = hostKey,
            )
        }

        // 4. 抓取正文（必传 nextChapterUrl 与 needSave = false，每节独立清洗后再合并，并检测清洗后无正文的分节）
        val fetchedParts = ArrayList<Pair<String, String>>(matched.size)
        for (matchItem in matched) {
            val chapter = chapters[matchItem.index]
            val nextUrl = chapters.getOrNull(matchItem.index + 1)?.url ?: chapter.url
            val partContent = try {
                runStageWithRetry(deadline, STAGE_CAP_CONTENT_MS) {
                    WebBook.getContentAwait(
                        bookSource = source,
                        book = book,
                        bookChapter = chapter,
                        nextChapterUrl = nextUrl,
                        needSave = false,
                    )
                }
            } catch (e: ContentEmptyException) {
                // 多分节或已知分节不完整/未对齐（如目录仅含 (1/2)）时，空正文不按确定字数不符落库，继续走待复核分支允许恢复后增量重查
                if (matched.size > 1 || matchResult.granularityMismatch) "" else throw e
            }
            fetchedParts.add(matchItem.title to partContent)
        }

        val aggregation = ContentNormalizer.aggregateChapterParts(fetchedParts)
        val matchedTitle = aggregation.matchedChapterTitle
        val combinedBody = aggregation.combinedBody
        val combinedClean = aggregation.combinedClean

        // 5. 字数比初筛 + 3-gram 相似度计算 + 64-bit SimHash
        val eval = TextSimilarity.evaluate(
            benchmarkCleanText = benchmarkClean,
            candidateCleanText = combinedClean,
            minLengthRatio = benchmark.minLengthRatio,
            maxLengthRatio = benchmark.maxLengthRatio,
            minSimilarity = benchmark.minSimilarity,
        )

        val baseDetail = buildStatusDetail(
            status = eval.status,
            similarity = eval.similarity,
            candidateCleanLength = eval.candidateCleanLength,
            benchmarkCleanLength = eval.benchmarkCleanLength,
            lengthRatio = eval.lengthRatio,
            fallbackDetail = "",
        )
        // 明确缺节、清洗后空节、分节总数无法对齐、或单节与整章粒度不一致时，即使指标达标也一律保留待复核
        val needsManualReview = matchResult.granularityMismatch || aggregation.hasEmptySplitPart
        val finalStatus = if (needsManualReview) {
            SimilarityFilterStatus.NETWORK_OR_ERROR
        } else {
            eval.status
        }
        val detail = if (needsManualReview) {
            val mismatchPrefix = when {
                aggregation.hasEmptySplitPart && matchResult.granularityMismatch ->
                    "章节分节不完整（${aggregation.emptyCleanPartTitles.size}/${aggregation.totalPartCount} 节清洗后无正文且目录分节未对齐），保留待复核"
                aggregation.hasEmptySplitPart ->
                    if (aggregation.emptyCleanPartTitles.size == 1) {
                        "章节分节不完整（${aggregation.emptyCleanPartTitles.first()} 清洗后无正文），保留待复核"
                    } else {
                        "章节分节不完整（${aggregation.emptyCleanPartTitles.size}/${aggregation.totalPartCount} 节清洗后无正文），保留待复核"
                    }
                matchResult.granularityMismatchReason == GranularityMismatchReason.INCOMPLETE_SPLIT_PARTS ->
                    "章节分节不完整（缺少部分分节），保留待复核"
                matchResult.granularityMismatchReason == GranularityMismatchReason.SPLIT_TOTAL_MISMATCH ->
                    "同章分节总数不一致（无法对齐分节范围），保留待复核"
                else ->
                    "单节与整章缺乏可比性，保留待复核"
            }
            "$mismatchPrefix · $baseDetail"
        } else {
            baseDetail
        }

        return SimilarityFilterItemResult(
            source = selected,
            status = finalStatus,
            similarity = eval.similarity,
            jaccard = eval.jaccard,
            containment = eval.containment,
            lengthRatio = eval.lengthRatio,
            candidateCleanLength = eval.candidateCleanLength,
            benchmarkCleanLength = eval.benchmarkCleanLength,
            respondTime = elapsed(),
            matchedBookName = book.name,
            matchedAuthor = book.author,
            matchedChapterTitle = matchedTitle,
            contentPreview = combinedBody.take(PREVIEW_MAX_CHARS),
            contentFingerprint = eval.contentFingerprint,
            detail = detail,
            hostKey = hostKey,
        )
    }

    private fun selectCandidateBooks(
        searchBooks: List<SearchBook>,
        benchmark: SimilarityFilterBenchmark,
    ): List<SearchBook> {
        return ChapterTitleMatcher.selectCandidateBooks(
            candidates = searchBooks,
            benchmarkBookName = benchmark.bookName,
            benchmarkAuthor = benchmark.author,
            maxCandidates = MAX_BOOK_CANDIDATES,
            bookNameSelector = { it.name },
            authorSelector = { it.author },
        )
    }

    private fun remainingBudget(deadline: Long): Long {
        return deadline - SystemClock.elapsedRealtime()
    }

    private suspend fun <T> runStageWithRetry(
        deadline: Long,
        stageCapMs: Long,
        block: suspend () -> T,
    ): T {
        var attempt = 0
        while (true) {
            val remaining = remainingBudget(deadline)
            if (remaining <= 0L) {
                throw SourceBudgetExceededException()
            }
            val stageTimeout = min(stageCapMs, remaining)
            try {
                return withTimeout(stageTimeout) { block() }
            } catch (e: TransientHttpStatusException) {
                // 访问受限(401/403/407/451)、限流(429)与临时服务错误(5xx)直接转待复核，不立即连发加重限流
                throw e
            } catch (e: IOException) {
                attempt++
                if (attempt > MAX_IO_RETRIES || remainingBudget(deadline) < MIN_BUDGET_FOR_EXTRA_MS) {
                    throw e
                }
                delay(200L)
            }
        }
    }

    private fun buildStatusDetail(
        status: SimilarityFilterStatus,
        similarity: Float,
        candidateCleanLength: Int,
        benchmarkCleanLength: Int,
        lengthRatio: Float,
        fallbackDetail: String,
    ): String {
        val pct = (similarity * 100f).toInt()
        val ratioStr = String.format("%.2fx", lengthRatio)
        return when (status) {
            SimilarityFilterStatus.PASSED ->
                "相似度 $pct% · $candidateCleanLength/$benchmarkCleanLength 字 ($ratioStr)"
            SimilarityFilterStatus.LENGTH_MISMATCH ->
                "字数不符 · $candidateCleanLength/$benchmarkCleanLength 字 ($ratioStr)"
            SimilarityFilterStatus.LOW_SIMILARITY ->
                "相似度过低 $pct% · $candidateCleanLength/$benchmarkCleanLength 字 ($ratioStr)"
            else -> fallbackDetail
        }
    }

    private fun persistRecord(
        db: AppDatabase = appDb,
        source: BookSource,
        selected: BookSourcePart,
        benchmarkHash: String,
        status: SimilarityFilterStatus,
        similarity: Float = 0f,
        jaccard: Float = 0f,
        containment: Float = 0f,
        lengthRatio: Float = 0f,
        candidateCleanLength: Int = 0,
        respondTime: Long = 0L,
        matchedBookName: String = "",
        matchedAuthor: String = "",
        matchedChapterTitle: String = "",
        contentPreview: String = "",
        contentFingerprint: Long? = null,
        detail: String = "",
        hasMultipleCandidates: Boolean = false,
        evaluatedMinLengthRatio: Float = 0f,
        evaluatedMaxLengthRatio: Float = 0f,
        evaluatedMinSimilarity: Float = 0f,
    ) {
        runCatching {
            db.sourceSimilarityFilterRecordDao.upsertIfSourceExists(
                SourceSimilarityFilterRecord(
                    bookSourceUrl = source.bookSourceUrl,
                    benchmarkHash = benchmarkHash,
                    sourceRevision = selected.sourceRevision,
                    sourceUpdateTime = source.lastUpdateTime,
                    status = status.name,
                    similarity = similarity,
                    jaccard = jaccard,
                    containment = containment,
                    lengthRatio = lengthRatio,
                    candidateCleanLength = candidateCleanLength,
                    respondTime = respondTime,
                    matchedBookName = matchedBookName,
                    matchedAuthor = matchedAuthor,
                    matchedChapterTitle = matchedChapterTitle,
                    contentPreview = contentPreview.take(PREVIEW_MAX_CHARS),
                    contentFingerprint = contentFingerprint,
                    detail = detail,
                    checkedAt = System.currentTimeMillis(),
                    hasMultipleCandidates = hasMultipleCandidates,
                    evaluatedMinLengthRatio = evaluatedMinLengthRatio,
                    evaluatedMaxLengthRatio = evaluatedMaxLengthRatio,
                    evaluatedMinSimilarity = evaluatedMinSimilarity,
                )
            )
        }
    }

    private class SourceBudgetExceededException : Exception()

    companion object {
        private const val STAGE_CAP_SEARCH_MS = 10_000L
        private const val STAGE_CAP_INFO_MS = 8_000L
        private const val STAGE_CAP_TOC_MS = 10_000L
        private const val STAGE_CAP_CONTENT_MS = 12_000L
        private const val MIN_BUDGET_FOR_EXTRA_MS = 5_000L
        private const val MAX_IO_RETRIES = 1
        private const val MAX_BOOK_CANDIDATES = 2
        private const val PREVIEW_MAX_CHARS = 1500
        private const val NOTIFY_THROTTLE_MS = 300L
    }
}
