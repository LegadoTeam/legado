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

enum class DuplicateMatchReason(val isCrossSiteAdvisory: Boolean) {
    NONE(false),
    CONTENT_FINGERPRINT(true),
    SHARED_SEARCH_HOST(true),
    SAME_HOST(false),
    CONTENT_AND_HOST(false),
}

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
    val matchedBookName: String = "",
    val matchedAuthor: String = "",
    val matchedChapterTitle: String = "",
    val contentPreview: String = "",
    val contentFingerprint: Long? = null,
    val detail: String = "",
    val fromCache: Boolean = false,
    val hostKey: String = "",
    val duplicateHint: String = "",
    val isDuplicate: Boolean = false,
    val duplicateClusterId: Int = 0,
    val duplicateClusterSize: Int = 0,
    val duplicateMatchReason: DuplicateMatchReason = DuplicateMatchReason.NONE,
    val duplicateOfSourceUrl: String = "",
    val duplicateOfSourceName: String = "",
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
                val updated = if (_state.value.finished) {
                    annotateDuplicatePassedSources(accumulatedResults).also { annotated ->
                        accumulatedResults.clear()
                        accumulatedResults.addAll(annotated)
                    }
                } else {
                    accumulatedResults.toList()
                }
                // BookSourcePart.equals 仅比较 bookSourceUrl，必须递增 stateVersion 避免 StateFlow 吞掉本次发射
                _state.value = _state.value.copy(
                    results = updated,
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

    private class DuplicateCluster(
        val id: Int,
        val leader: SimilarityFilterItemResult,
        val leaderSourceHost: String,
        var size: Int = 1,
    )

    private data class DuplicateAnnotation(
        val isDuplicate: Boolean,
        val clusterId: Int,
        val clusterSize: Int,
        val matchReason: DuplicateMatchReason,
        val leaderUrl: String,
        val leaderName: String,
        val hint: String,
    )

    /**
     * 对通过的书源优先按「已启用 > 相似度降序 > 耗时升序」排序，基于 64-bit SimHash 内容指纹（汉明距离 <= maxHammingDistance）
     * 与同源域名/共用搜索域兜底进行聚类去重；优先保留已启用且相似度最高、响应最快的代表源。
     * 跨站仅凭单章指纹相同或共用搜索域的结果标记为建议复核（不自动勾选）。
     */
    internal fun annotateDuplicatePassedSources(
        items: List<SimilarityFilterItemResult>,
        maxHammingDistance: Int = TextSimilarity.DEFAULT_SIMHASH_MAX_HAMMING_DISTANCE,
    ): List<SimilarityFilterItemResult> {
        val passedSorted = items
            .filter { it.status == SimilarityFilterStatus.PASSED }
            .sortedWith(
                compareByDescending<SimilarityFilterItemResult> { it.source.enabled }
                    .thenByDescending { it.similarity }
                    .thenBy { it.respondTime }
                    .thenBy { it.source.bookSourceUrl }
            )

        val clusters = ArrayList<DuplicateCluster>()
        val clusterBySourceHost = HashMap<String, DuplicateCluster>()
        val clusterBySearchHost = HashMap<String, DuplicateCluster>()
        val assigned = HashMap<String, Pair<DuplicateCluster, DuplicateMatchReason>>()

        for (item in passedSorted) {
            val url = item.source.bookSourceUrl
            val fp = item.contentFingerprint
            val sourceHost = BookSourceUrlNormalizer.extractHttpHost(url).orEmpty()
            val searchHost = item.hostKey

            var matchedCluster: DuplicateCluster? = null
            var matchReason = DuplicateMatchReason.NONE

            if (fp != null) {
                var bestDistance = maxHammingDistance + 1
                for (cluster in clusters) {
                    val leaderFp = cluster.leader.contentFingerprint ?: continue
                    val dist = TextSimilarity.hammingDistance(fp, leaderFp)
                    if (dist <= maxHammingDistance && dist < bestDistance) {
                        bestDistance = dist
                        matchedCluster = cluster
                    }
                }
                if (matchedCluster != null) {
                    val sameSourceHost = sourceHost.isNotEmpty() &&
                        sourceHost == matchedCluster.leaderSourceHost
                    matchReason = if (sameSourceHost) {
                        DuplicateMatchReason.CONTENT_AND_HOST
                    } else {
                        DuplicateMatchReason.CONTENT_FINGERPRINT
                    }
                }
            }

            if (matchedCluster == null && sourceHost.isNotEmpty()) {
                val hostCluster = clusterBySourceHost[sourceHost]
                if (hostCluster != null) {
                    matchedCluster = hostCluster
                    matchReason = DuplicateMatchReason.SAME_HOST
                }
            }

            if (matchedCluster == null && searchHost.isNotEmpty()) {
                val searchCluster = clusterBySearchHost[searchHost]
                if (searchCluster != null) {
                    matchedCluster = searchCluster
                    val sameSourceHost = sourceHost.isNotEmpty() &&
                        sourceHost == searchCluster.leaderSourceHost
                    matchReason = if (sameSourceHost) {
                        DuplicateMatchReason.SAME_HOST
                    } else {
                        DuplicateMatchReason.SHARED_SEARCH_HOST
                    }
                }
            }

            if (matchedCluster != null) {
                matchedCluster.size++
                assigned[url] = matchedCluster to matchReason
            } else {
                val newCluster = DuplicateCluster(
                    id = clusters.size + 1,
                    leader = item,
                    leaderSourceHost = sourceHost,
                )
                clusters.add(newCluster)
                if (sourceHost.isNotEmpty() && sourceHost !in clusterBySourceHost) {
                    clusterBySourceHost[sourceHost] = newCluster
                }
                if (searchHost.isNotEmpty() && searchHost !in clusterBySearchHost) {
                    clusterBySearchHost[searchHost] = newCluster
                }
                assigned[url] = newCluster to DuplicateMatchReason.NONE
            }
        }

        val annotationByUrl = HashMap<String, DuplicateAnnotation>(assigned.size * 4 / 3 + 1)
        for ((url, pair) in assigned) {
            val (cluster, reason) = pair
            val isDup = reason != DuplicateMatchReason.NONE
            val leaderUrl = if (isDup) cluster.leader.source.bookSourceUrl else ""
            val leaderName = if (isDup) {
                cluster.leader.source.bookSourceName.ifBlank { leaderUrl }
            } else {
                ""
            }
            val hint = when (reason) {
                DuplicateMatchReason.NONE -> ""
                DuplicateMatchReason.CONTENT_AND_HOST -> "同站内容重复(保留 $leaderName)"
                DuplicateMatchReason.CONTENT_FINGERPRINT -> "跨站单章相似·待复核(代表 $leaderName)"
                DuplicateMatchReason.SHARED_SEARCH_HOST -> "共用搜索域·待复核(代表 $leaderName)"
                DuplicateMatchReason.SAME_HOST -> "同站较慢(保留 $leaderName)"
            }
            annotationByUrl[url] = DuplicateAnnotation(
                isDuplicate = isDup,
                clusterId = cluster.id,
                clusterSize = cluster.size,
                matchReason = reason,
                leaderUrl = leaderUrl,
                leaderName = leaderName,
                hint = hint,
            )
        }

        return items.map { item ->
            val ann = if (item.status == SimilarityFilterStatus.PASSED) {
                annotationByUrl[item.source.bookSourceUrl]
            } else {
                null
            }
            if (ann == null) {
                if (!item.isDuplicate &&
                    item.duplicateClusterId == 0 &&
                    item.duplicateClusterSize == 0 &&
                    item.duplicateMatchReason == DuplicateMatchReason.NONE &&
                    item.duplicateOfSourceUrl.isEmpty() &&
                    item.duplicateOfSourceName.isEmpty() &&
                    item.duplicateHint.isEmpty()
                ) {
                    item
                } else {
                    item.copy(
                        duplicateHint = "",
                        isDuplicate = false,
                        duplicateClusterId = 0,
                        duplicateClusterSize = 0,
                        duplicateMatchReason = DuplicateMatchReason.NONE,
                        duplicateOfSourceUrl = "",
                        duplicateOfSourceName = "",
                    )
                }
            } else if (
                item.isDuplicate == ann.isDuplicate &&
                item.duplicateClusterId == ann.clusterId &&
                item.duplicateClusterSize == ann.clusterSize &&
                item.duplicateMatchReason == ann.matchReason &&
                item.duplicateOfSourceUrl == ann.leaderUrl &&
                item.duplicateOfSourceName == ann.leaderName &&
                item.duplicateHint == ann.hint
            ) {
                item
            } else {
                item.copy(
                    duplicateHint = ann.hint,
                    isDuplicate = ann.isDuplicate,
                    duplicateClusterId = ann.clusterId,
                    duplicateClusterSize = ann.clusterSize,
                    duplicateMatchReason = ann.matchReason,
                    duplicateOfSourceUrl = ann.leaderUrl,
                    duplicateOfSourceName = ann.leaderName,
                )
            }
        }
    }
}
