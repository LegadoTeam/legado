package io.legado.app.model.similarity

import android.content.Context
import android.os.SystemClock
import io.legado.app.constant.BookSourceType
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
    SAME_HOST_ADVISORY(true),
    SAME_HOST(false),
    CONTENT_AND_HOST(false);

    /** 跨站单章相似或同标识域名证据不足时仅提示人工复核，不参与自动勾选重复源。 */
    val isAdvisoryReview: Boolean
        get() = isCrossSiteAdvisory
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
    val confirmedSameSiteClusterSize: Int = 0,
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

    fun removeExcludedNonTextSources(nonTextUrls: Set<String>): Int {
        if (nonTextUrls.isEmpty()) return 0
        synchronized(lock) {
            val beforeSize = accumulatedResults.size
            accumulatedResults.removeAll { it.source.bookSourceUrl in nonTextUrls }
            val removedCount = beforeSize - accumulatedResults.size
            if (removedCount <= 0) return 0
            val updated = if (_state.value.finished) {
                annotateDuplicatePassedSources(accumulatedResults).also { annotated ->
                    accumulatedResults.clear()
                    accumulatedResults.addAll(annotated)
                }
            } else {
                accumulatedResults.toList()
            }
            val current = _state.value
            _state.value = current.copy(
                totalCount = (current.totalCount - removedCount).coerceAtLeast(updated.size),
                completedCount = current.completedCount.coerceAtMost(updated.size),
                skippedNonTextCount = current.skippedNonTextCount + removedCount,
                results = updated,
                stateVersion = current.stateVersion + 1L,
            )
            return removedCount
        }
    }

    fun markStaleChangedSources(
        changedUrls: Set<String>,
        staleTag: String = "书源已变更，请重测",
    ) {
        if (changedUrls.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (i in accumulatedResults.indices) {
                val item = accumulatedResults[i]
                if (item.source.bookSourceUrl in changedUrls) {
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

    internal fun onItemExcludedNonText(sessionId: Long) {
        synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId || !current.running) return
            val nextTotal = (current.totalCount - 1).coerceAtLeast(accumulatedResults.size)
            _state.value = current.copy(
                totalCount = nextTotal,
                completedCount = accumulatedResults.size,
                skippedNonTextCount = current.skippedNonTextCount + 1,
                results = accumulatedResults.toList(),
                stateVersion = current.stateVersion + 1L,
            )
        }
    }

    internal fun onItemCompleted(sessionId: Long, item: SimilarityFilterItemResult) {
        if (item.source.bookSourceType != BookSourceType.default) {
            onItemExcludedNonText(sessionId)
            return
        }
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
            if (current.sessionId != sessionId || !current.running) return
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
        var id: Int,
        val leader: SimilarityFilterItemResult,
        val leaderSourceHost: String,
        val leaderSearchHost: String,
        var confirmedSize: Int = 1,
        var totalSize: Int = 1,
        var absorbed: Boolean = false,
        var parentCluster: DuplicateCluster? = null,
    ) {
        fun rootCluster(): DuplicateCluster {
            var cur = this
            while (cur.parentCluster != null) {
                cur = cur.parentCluster!!
            }
            return cur
        }
    }

    private data class AssignedClusterEntry(
        val item: SimilarityFilterItemResult,
        val cluster: DuplicateCluster,
        val peer: SimilarityFilterItemResult,
        val reason: DuplicateMatchReason,
    )

    private data class DuplicateAnnotation(
        val isDuplicate: Boolean,
        val clusterId: Int,
        val clusterSize: Int,
        val confirmedSameSiteClusterSize: Int,
        val matchReason: DuplicateMatchReason,
        val leaderUrl: String,
        val leaderName: String,
        val hint: String,
    )

    private fun areSearchHostsCompatible(a: String, b: String): Boolean {
        return a.isEmpty() || b.isEmpty() || a == b
    }

    private fun describeDuplicateAdvantage(
        item: SimilarityFilterItemResult,
        leader: SimilarityFilterItemResult,
    ): String = when {
        leader.source.enabled && !item.source.enabled -> "已停用"
        leader.similarity > item.similarity -> "相似度较低"
        leader.respondTime < item.respondTime -> "响应较慢"
        else -> ""
    }

    /**
     * 对通过的书源优先按「已启用 > 相似度降序 > 耗时升序」排序，采用两阶段聚类：
     * 1. 第一阶段（同站强聚类优先）：先按站点内部归并同标识域名 + 同搜索域且内容指纹一致（CONTENT_AND_HOST）
     *    或无指纹冲突（SAME_HOST）的真实同站重复源，保证不同站点间的同章正文不会掩盖各自站内的重复源；
     * 2. 第二阶段（跨簇待复核提示）：对第一阶段无站内重复的独立源，按内容指纹一致（CONTENT_FINGERPRINT）、
     *    仅标识域名相同但搜索域不同/指纹冲突（SAME_HOST_ADVISORY）、或共用搜索域（SHARED_SEARCH_HOST）
     *    附加待复核提示，绝不参与自动勾选，也不污染保留源的同站最佳徽章计数。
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
        val assigned = HashMap<String, AssignedClusterEntry>()

        // 第一阶段：同站强聚类（仅归并同标识域名 + 搜索域兼容 + 内容指纹匹配或无指纹冲突）
        for (item in passedSorted) {
            val url = item.source.bookSourceUrl
            val fp = item.contentFingerprint
            val sourceHost = BookSourceUrlNormalizer.extractHttpHost(url).orEmpty()
            val searchHost = item.hostKey

            var matchedCluster: DuplicateCluster? = null
            var matchReason = DuplicateMatchReason.NONE

            if (sourceHost.isNotEmpty()) {
                if (fp != null) {
                    var bestDistance = maxHammingDistance + 1
                    for (cluster in clusters) {
                        if (cluster.leaderSourceHost != sourceHost) continue
                        if (!areSearchHostsCompatible(searchHost, cluster.leaderSearchHost)) continue
                        val leaderFp = cluster.leader.contentFingerprint ?: continue
                        val dist = TextSimilarity.hammingDistance(fp, leaderFp)
                        if (dist <= maxHammingDistance && dist < bestDistance) {
                            bestDistance = dist
                            matchedCluster = cluster
                        }
                    }
                    if (matchedCluster != null) {
                        matchReason = DuplicateMatchReason.CONTENT_AND_HOST
                    }
                }

                if (matchedCluster == null) {
                    val hostCluster = clusters.firstOrNull { cluster ->
                        cluster.leaderSourceHost == sourceHost &&
                            areSearchHostsCompatible(searchHost, cluster.leaderSearchHost) &&
                            (fp == null || cluster.leader.contentFingerprint == null)
                    }
                    if (hostCluster != null) {
                        matchedCluster = hostCluster
                        matchReason = DuplicateMatchReason.SAME_HOST
                    }
                }
            }

            if (matchedCluster != null) {
                matchedCluster.confirmedSize++
                matchedCluster.totalSize++
                assigned[url] = AssignedClusterEntry(
                    item = item,
                    cluster = matchedCluster,
                    peer = matchedCluster.leader,
                    reason = matchReason,
                )
            } else {
                val newCluster = DuplicateCluster(
                    id = clusters.size + 1,
                    leader = item,
                    leaderSourceHost = sourceHost,
                    leaderSearchHost = searchHost,
                )
                clusters.add(newCluster)
                assigned[url] = AssignedClusterEntry(
                    item = item,
                    cluster = newCluster,
                    peer = item,
                    reason = DuplicateMatchReason.NONE,
                )
            }
        }

        // 第二阶段：跨簇待复核提示（仅作用于无站内重复的独立源，避免破坏已有同站强聚类）
        for (i in clusters.indices) {
            val cluster = clusters[i]
            if (cluster.absorbed || cluster.confirmedSize != 1) continue

            val fp = cluster.leader.contentFingerprint
            var matchedEarlier: DuplicateCluster? = null
            var advisoryReason = DuplicateMatchReason.NONE

            if (fp != null) {
                var bestDistance = maxHammingDistance + 1
                for (j in 0 until i) {
                    val earlier = clusters[j]
                    val earlierFp = earlier.leader.contentFingerprint ?: continue
                    val dist = TextSimilarity.hammingDistance(fp, earlierFp)
                    if (dist <= maxHammingDistance && dist < bestDistance) {
                        bestDistance = dist
                        matchedEarlier = earlier
                    }
                }
                if (matchedEarlier != null) {
                    advisoryReason = DuplicateMatchReason.CONTENT_FINGERPRINT
                }
            }

            if (matchedEarlier == null && cluster.leaderSourceHost.isNotEmpty()) {
                for (j in 0 until i) {
                    val earlier = clusters[j]
                    if (earlier.leaderSourceHost == cluster.leaderSourceHost) {
                        matchedEarlier = earlier
                        advisoryReason = DuplicateMatchReason.SAME_HOST_ADVISORY
                        break
                    }
                }
            }

            if (matchedEarlier == null && cluster.leaderSearchHost.isNotEmpty()) {
                for (j in 0 until i) {
                    val earlier = clusters[j]
                    if (earlier.leaderSearchHost == cluster.leaderSearchHost) {
                        matchedEarlier = earlier
                        advisoryReason = DuplicateMatchReason.SHARED_SEARCH_HOST
                        break
                    }
                }
            }

            if (matchedEarlier != null) {
                val rootCluster = matchedEarlier.rootCluster()
                cluster.absorbed = true
                cluster.parentCluster = rootCluster
                rootCluster.totalSize++
                val url = cluster.leader.source.bookSourceUrl
                assigned[url] = AssignedClusterEntry(
                    item = cluster.leader,
                    cluster = rootCluster,
                    peer = matchedEarlier.leader,
                    reason = advisoryReason,
                )
            }
        }

        var nextClusterId = 1
        for (cluster in clusters) {
            if (!cluster.absorbed) {
                cluster.id = nextClusterId++
            }
        }

        val annotationByUrl = HashMap<String, DuplicateAnnotation>(assigned.size * 4 / 3 + 1)
        for ((url, entry) in assigned) {
            val isDup = entry.reason != DuplicateMatchReason.NONE
            val leaderUrl = if (isDup) entry.peer.source.bookSourceUrl else ""
            val leaderName = if (isDup) {
                entry.peer.source.bookSourceName.ifBlank { leaderUrl }
            } else {
                ""
            }
            val advantage = if (isDup) describeDuplicateAdvantage(entry.item, entry.peer) else ""
            val hint = when (entry.reason) {
                DuplicateMatchReason.NONE -> ""
                DuplicateMatchReason.CONTENT_AND_HOST ->
                    if (advantage.isNotEmpty()) "同站内容重复（$advantage，保留 $leaderName）" else "同站内容重复（保留 $leaderName）"
                DuplicateMatchReason.CONTENT_FINGERPRINT ->
                    "跨站单章相似·待复核（代表 $leaderName）"
                DuplicateMatchReason.SHARED_SEARCH_HOST ->
                    "共用搜索域·待复核（代表 $leaderName）"
                DuplicateMatchReason.SAME_HOST_ADVISORY ->
                    if (advantage.isNotEmpty()) "同标识域名·待复核（$advantage，代表 $leaderName）" else "同标识域名·待复核（代表 $leaderName）"
                DuplicateMatchReason.SAME_HOST ->
                    if (advantage.isNotEmpty()) "同站重复（$advantage，保留 $leaderName）" else "同站重复（保留 $leaderName）"
            }
            val confirmedClusterSize = if (entry.reason.isAdvisoryReview) {
                1
            } else {
                entry.cluster.confirmedSize
            }
            annotationByUrl[url] = DuplicateAnnotation(
                isDuplicate = isDup,
                clusterId = entry.cluster.id,
                clusterSize = entry.cluster.totalSize,
                confirmedSameSiteClusterSize = confirmedClusterSize,
                matchReason = entry.reason,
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
                    item.confirmedSameSiteClusterSize == 0 &&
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
                        confirmedSameSiteClusterSize = 0,
                        duplicateMatchReason = DuplicateMatchReason.NONE,
                        duplicateOfSourceUrl = "",
                        duplicateOfSourceName = "",
                    )
                }
            } else if (
                item.isDuplicate == ann.isDuplicate &&
                item.duplicateClusterId == ann.clusterId &&
                item.duplicateClusterSize == ann.clusterSize &&
                item.confirmedSameSiteClusterSize == ann.confirmedSameSiteClusterSize &&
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
                    confirmedSameSiteClusterSize = ann.confirmedSameSiteClusterSize,
                    duplicateMatchReason = ann.matchReason,
                    duplicateOfSourceUrl = ann.leaderUrl,
                    duplicateOfSourceName = ann.leaderName,
                )
            }
        }
    }
}
