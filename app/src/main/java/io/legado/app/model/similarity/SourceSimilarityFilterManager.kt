package io.legado.app.model.similarity

import android.content.Context
import android.os.SystemClock
import io.legado.app.constant.IntentAction
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.IntentData
import io.legado.app.service.SourceSimilarityFilterService
import io.legado.app.utils.startService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

data class SimilarityFilterItemResult(
    val source: BookSourcePart,
    val status: SimilarityFilterStatus,
    val similarity: Float = 0f,
    val jaccard: Float = 0f,
    val containment: Float = 0f,
    val lengthRatio: Float = 0f,
    val candidateCleanLength: Int = 0,
    val benchmarkCleanLength: Int = 0,
    val respondTime: Long = 0L,
    val matchedChapterTitle: String = "",
    val contentPreview: String = "",
    val contentFingerprint: Long? = null,
    val detail: String = "",
    val fromCache: Boolean = false,
    val hostKey: String = "",
    val duplicateHint: String = "",
)

data class SimilarityFilterSessionState(
    val sessionId: Long = 0L,
    val running: Boolean = false,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val benchmark: SimilarityFilterBenchmark? = null,
    val totalCount: Int = 0,
    val completedCount: Int = 0,
    val skippedNonTextCount: Int = 0,
    val currentSourceName: String = "",
    val results: List<SimilarityFilterItemResult> = emptyList(),
    val stateVersion: Long = 0L,
)

/**
 * 书源相似度过滤的全局会话管理器（独立于 Debug.isChecking，内部受锁累加 + 节流发射快照避免 O(N²) 拷贝与主线程风暴）。
 */
object SourceSimilarityFilterManager {

    internal const val EXTRA_SESSION_ID = "similarityFilterSessionId"
    internal const val EXTRA_TARGETS_KEY = "similarityFilterTargetsKey"
    internal const val EXTRA_BENCHMARK_KEY = "similarityFilterBenchmarkKey"
    private const val EMIT_THROTTLE_MS = 180L

    private val sessionIdGen = AtomicLong(1L)
    private val lock = Any()
    private val accumulatedResults = ArrayList<SimilarityFilterItemResult>()
    private var lastEmitElapsedMs = 0L

    private val _state = MutableStateFlow(SimilarityFilterSessionState())
    val state: StateFlow<SimilarityFilterSessionState> = _state.asStateFlow()

    val isRunning: Boolean
        get() = _state.value.running

    fun start(
        context: Context,
        benchmark: SimilarityFilterBenchmark,
        targets: List<BookSourcePart>,
        skippedNonTextCount: Int = 0,
    ): Boolean {
        val sessionId: Long
        synchronized(lock) {
            if (_state.value.running) return false
            sessionId = sessionIdGen.incrementAndGet()
            accumulatedResults.clear()
            accumulatedResults.ensureCapacity(targets.size)
            lastEmitElapsedMs = 0L
            _state.value = SimilarityFilterSessionState(
                sessionId = sessionId,
                running = true,
                finished = false,
                cancelled = false,
                benchmark = benchmark,
                totalCount = targets.size,
                completedCount = 0,
                skippedNonTextCount = skippedNonTextCount,
                currentSourceName = "",
                results = emptyList(),
            )
        }

        val targetsKey = IntentData.put(targets)
        val benchmarkKey = IntentData.put(benchmark)
        try {
            context.startService<SourceSimilarityFilterService> {
                action = IntentAction.start
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_TARGETS_KEY, targetsKey)
                putExtra(EXTRA_BENCHMARK_KEY, benchmarkKey)
            }
        } catch (e: Exception) {
            IntentData.get<Any>(targetsKey)
            IntentData.get<Any>(benchmarkKey)
            synchronized(lock) {
                accumulatedResults.clear()
                _state.value = _state.value.copy(running = false, finished = false)
            }
            throw e
        }
        return true
    }

    fun stop(context: Context) {
        val current = _state.value
        if (current.sessionId <= 0L || !current.running) return
        context.startService<SourceSimilarityFilterService> {
            action = IntentAction.stop
            putExtra(EXTRA_SESSION_ID, current.sessionId)
        }
    }

    fun removeDeletedSources(deletedUrls: Set<String>) {
        if (deletedUrls.isEmpty()) return
        synchronized(lock) {
            accumulatedResults.removeAll { it.source.bookSourceUrl in deletedUrls }
            val updated = if (_state.value.finished) {
                annotateDuplicatePassedSources(accumulatedResults).also { annotated ->
                    accumulatedResults.clear()
                    accumulatedResults.addAll(annotated)
                }
            } else {
                accumulatedResults.toList()
            }
            _state.value = _state.value.copy(
                results = updated,
                stateVersion = _state.value.stateVersion + 1L,
            )
        }
    }

    fun markDisabledSources(disabledUrls: Set<String>) {
        if (disabledUrls.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (i in accumulatedResults.indices) {
                val item = accumulatedResults[i]
                if (item.source.bookSourceUrl in disabledUrls && item.source.enabled) {
                    accumulatedResults[i] = item.copy(source = item.source.copy(enabled = false))
                    changed = true
                }
            }
            if (changed) {
                // BookSourcePart.equals 仅比较 bookSourceUrl，必须递增 stateVersion 避免 StateFlow 吞掉本次发射
                _state.value = _state.value.copy(
                    results = accumulatedResults.toList(),
                    stateVersion = _state.value.stateVersion + 1L,
                )
            }
        }
    }

    fun markStaleChangedSources(changedUrls: Set<String>) {
        if (changedUrls.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (i in accumulatedResults.indices) {
                val item = accumulatedResults[i]
                if (item.source.bookSourceUrl in changedUrls) {
                    val staleTag = "书源已变更，请重测"
                    val updatedDetail = when {
                        item.detail.contains(staleTag) -> item.detail
                        item.detail.isBlank() -> staleTag
                        else -> "${item.detail} · $staleTag"
                    }
                    if (updatedDetail != item.detail) {
                        accumulatedResults[i] = item.copy(detail = updatedDetail)
                        changed = true
                    }
                }
            }
            if (changed) {
                _state.value = _state.value.copy(
                    results = accumulatedResults.toList(),
                    stateVersion = _state.value.stateVersion + 1L,
                )
            }
        }
    }

    internal fun onItemCompleted(sessionId: Long, item: SimilarityFilterItemResult) {
        synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId || !current.running) return
            accumulatedResults.add(item)
            val now = SystemClock.elapsedRealtime()
            val shouldEmit = accumulatedResults.size == 1 ||
                accumulatedResults.size >= current.totalCount ||
                now - lastEmitElapsedMs >= EMIT_THROTTLE_MS
            if (shouldEmit) {
                lastEmitElapsedMs = now
                _state.value = current.copy(
                    completedCount = accumulatedResults.size,
                    currentSourceName = item.source.bookSourceName,
                    results = accumulatedResults.toList(),
                )
            }
        }
    }

    internal fun onSessionStartDenied(sessionId: Long) {
        synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId) return
            accumulatedResults.clear()
            _state.value = current.copy(
                running = false,
                finished = false,
                cancelled = true,
                completedCount = 0,
                currentSourceName = "",
                results = emptyList(),
            )
        }
    }

    internal fun onSessionFinished(sessionId: Long, cancelled: Boolean) {
        synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId) return
            val annotated = annotateDuplicatePassedSources(accumulatedResults)
            accumulatedResults.clear()
            accumulatedResults.addAll(annotated)
            _state.value = current.copy(
                running = false,
                finished = true,
                cancelled = cancelled,
                completedCount = accumulatedResults.size,
                currentSourceName = "",
                results = annotated,
            )
        }
    }

    /**
     * 对通过的书源按相似度降序、耗时升序排序，并标记同域名较慢的重复提示。
     */
    internal fun annotateDuplicatePassedSources(
        items: List<SimilarityFilterItemResult>,
    ): List<SimilarityFilterItemResult> {
        val passedSorted = items
            .filter { it.status == SimilarityFilterStatus.PASSED }
            .sortedWith(
                compareByDescending<SimilarityFilterItemResult> { it.similarity }
                    .thenBy { it.respondTime }
            )
        val bestHostSource = HashMap<String, String>()
        val hintByUrl = HashMap<String, String>()

        for (item in passedSorted) {
            val url = item.source.bookSourceUrl
            val host = item.hostKey
            val prevHostBest = if (host.isNotEmpty()) bestHostSource[host] else null
            if (prevHostBest != null) {
                hintByUrl[url] = "同域名(较慢于 $prevHostBest)"
            } else if (host.isNotEmpty()) {
                bestHostSource[host] = item.source.bookSourceName
            }
        }

        return items.map { item ->
            val hint = hintByUrl[item.source.bookSourceUrl].orEmpty()
            if (hint == item.duplicateHint) item else item.copy(duplicateHint = hint)
        }
    }
}
