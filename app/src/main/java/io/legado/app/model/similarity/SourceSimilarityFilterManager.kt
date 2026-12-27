package io.legado.app.model.similarity

import android.content.Context
import android.os.SystemClock
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.IntentAction
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.IntentData
import io.legado.app.service.SourceSimilarityFilterService
import io.legado.app.utils.startService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
    private const val SIMHASH_BAND_MASK = 0xFFFFL
    private const val SIMHASH_BAND_COUNT = 4

    private val sessionIdGen = AtomicLong(1L)
    private val lock = Any()
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val accumulatedResults = ArrayList<SimilarityFilterItemResult>()
    private var accumulationVersion = 0L
    private var finishingSessionId = 0L
    private var pendingSkippedNonTextDelta = 0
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
            accumulationVersion++
            finishingSessionId = 0L
            pendingSkippedNonTextDelta = 0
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
                accumulationVersion++
                if (finishingSessionId == sessionId) {
                    finishingSessionId = 0L
                }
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
        val pendingReannotate: Triple<Long, Long, List<SimilarityFilterItemResult>>? = synchronized(lock) {
            val removed = accumulatedResults.removeAll { it.source.bookSourceUrl in deletedUrls }
            if (!removed) return
            accumulationVersion++
            val current = _state.value
            if (current.finished) {
                Triple(current.sessionId, accumulationVersion, accumulatedResults.toList())
            } else {
                _state.value = current.copy(
                    results = accumulatedResults.toList(),
                    stateVersion = current.stateVersion + 1L,
                )
                null
            }
        }
        if (pendingReannotate != null) {
            reannotateFinishedSessionLockFree(
                expectedSessionId = pendingReannotate.first,
                initialVersion = pendingReannotate.second,
                initialSnapshot = pendingReannotate.third,
            )
        }
    }

    fun markDisabledSources(disabledUrls: Set<String>) {
        if (disabledUrls.isEmpty()) return
        val pendingReannotate: Triple<Long, Long, List<SimilarityFilterItemResult>>? = synchronized(lock) {
            var changed = false
            for (i in accumulatedResults.indices) {
                val item = accumulatedResults[i]
                if (item.source.bookSourceUrl in disabledUrls && item.source.enabled) {
                    accumulatedResults[i] = item.copy(source = item.source.copy(enabled = false))
                    changed = true
                }
            }
            if (!changed) return
            accumulationVersion++
            val current = _state.value
            if (current.finished) {
                Triple(current.sessionId, accumulationVersion, accumulatedResults.toList())
            } else {
                // BookSourcePart.equals 仅比较 bookSourceUrl，必须递增 stateVersion 避免 StateFlow 吞掉本次发射
                _state.value = current.copy(
                    results = accumulatedResults.toList(),
                    stateVersion = current.stateVersion + 1L,
                )
                null
            }
        }
        if (pendingReannotate != null) {
            reannotateFinishedSessionLockFree(
                expectedSessionId = pendingReannotate.first,
                initialVersion = pendingReannotate.second,
                initialSnapshot = pendingReannotate.third,
            )
        }
    }

    fun removeExcludedNonTextSources(nonTextUrls: Set<String>): Int {
        if (nonTextUrls.isEmpty()) return 0
        var removedCount = 0
        val pendingReannotate: Triple<Long, Long, List<SimilarityFilterItemResult>>? = synchronized(lock) {
            val beforeSize = accumulatedResults.size
            accumulatedResults.removeAll { it.source.bookSourceUrl in nonTextUrls }
            removedCount = beforeSize - accumulatedResults.size
            if (removedCount <= 0) return 0
            accumulationVersion++
            val current = _state.value
            val remainingSize = accumulatedResults.size
            val nextTotal = (current.totalCount - removedCount).coerceAtLeast(remainingSize)
            val nextCompleted = current.completedCount.coerceAtMost(remainingSize)
            val nextSkipped = current.skippedNonTextCount + removedCount
            if (current.finished) {
                pendingSkippedNonTextDelta += removedCount
                Triple(current.sessionId, accumulationVersion, accumulatedResults.toList())
            } else {
                _state.value = current.copy(
                    totalCount = nextTotal,
                    completedCount = nextCompleted,
                    skippedNonTextCount = nextSkipped,
                    results = accumulatedResults.toList(),
                    stateVersion = current.stateVersion + 1L,
                )
                null
            }
        }
        if (pendingReannotate != null) {
            reannotateFinishedSessionLockFree(
                expectedSessionId = pendingReannotate.first,
                initialVersion = pendingReannotate.second,
                initialSnapshot = pendingReannotate.third,
            )
        }
        return removedCount
    }

    private fun reannotateFinishedSessionLockFree(
        expectedSessionId: Long,
        initialVersion: Long,
        initialSnapshot: List<SimilarityFilterItemResult>,
    ) {
        var version = initialVersion
        var snapshot = initialSnapshot
        while (true) {
            val annotated = annotateDuplicatePassedSources(snapshot)
            val retryState: Pair<Long, List<SimilarityFilterItemResult>>? = synchronized(lock) {
                val current = _state.value
                if (current.sessionId != expectedSessionId || !current.finished) return
                if (accumulationVersion != version) {
                    accumulationVersion to accumulatedResults.toList()
                } else {
                    accumulatedResults.clear()
                    accumulatedResults.addAll(annotated)
                    accumulationVersion++
                    val skippedDelta = pendingSkippedNonTextDelta
                    pendingSkippedNonTextDelta = 0
                    val nextTotal = (current.totalCount - skippedDelta).coerceAtLeast(annotated.size)
                    val nextCompleted = current.completedCount.coerceAtMost(annotated.size)
                    _state.value = current.copy(
                        totalCount = nextTotal,
                        completedCount = nextCompleted,
                        skippedNonTextCount = current.skippedNonTextCount + skippedDelta,
                        results = annotated,
                        stateVersion = current.stateVersion + 1L,
                    )
                    null
                }
            }
            if (retryState == null) return
            version = retryState.first
            snapshot = retryState.second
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
                accumulationVersion++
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
            accumulationVersion++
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
            accumulationVersion++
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
            accumulationVersion++
            if (finishingSessionId == sessionId) {
                finishingSessionId = 0L
            }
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

    /**
     * 在后台线程完成聚类并发布会话结束状态，避免大合集结束/取消时阻塞主线程；
     * 锁内仅做快照与会话复查，聚类计算全程无锁执行。
     */
    internal fun onSessionFinishedAsync(
        sessionId: Long,
        cancelled: Boolean,
        onCompleted: (() -> Unit)? = null,
    ) {
        val shouldLaunch = synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId || !current.running) {
                false
            } else if (finishingSessionId == sessionId) {
                false
            } else {
                finishingSessionId = sessionId
                true
            }
        }
        if (!shouldLaunch) {
            onCompleted?.invoke()
            return
        }
        managerScope.launch {
            try {
                onSessionFinished(sessionId = sessionId, cancelled = cancelled)
            } catch (_: Throwable) {
                synchronized(lock) {
                    val current = _state.value
                    if (current.sessionId == sessionId && current.running) {
                        _state.value = current.copy(
                            running = false,
                            finished = true,
                            cancelled = true,
                            completedCount = accumulatedResults.size,
                            currentSourceName = "",
                            results = accumulatedResults.toList(),
                            stateVersion = current.stateVersion + 1L,
                        )
                    }
                }
            } finally {
                synchronized(lock) {
                    if (finishingSessionId == sessionId) {
                        finishingSessionId = 0L
                    }
                }
                onCompleted?.invoke()
            }
        }
    }

    internal fun onSessionFinished(sessionId: Long, cancelled: Boolean) {
        while (true) {
            val (snapshot, expectedVersion) = synchronized(lock) {
                val current = _state.value
                if (current.sessionId != sessionId || !current.running) return
                accumulatedResults.toList() to accumulationVersion
            }
            val annotated = annotateDuplicatePassedSources(snapshot)
            val published = synchronized(lock) {
                val current = _state.value
                if (current.sessionId != sessionId || !current.running) return
                if (accumulationVersion != expectedVersion) {
                    false
                } else {
                    accumulatedResults.clear()
                    accumulatedResults.addAll(annotated)
                    accumulationVersion++
                    if (finishingSessionId == sessionId) {
                        finishingSessionId = 0L
                    }
                    _state.value = current.copy(
                        running = false,
                        finished = true,
                        cancelled = cancelled,
                        completedCount = accumulatedResults.size,
                        currentSourceName = "",
                        results = annotated,
                        stateVersion = current.stateVersion + 1L,
                    )
                    true
                }
            }
            if (published) return
        }
    }

    private class DuplicateCluster(
        var id: Int,
        val orderIndex: Int,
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

    private class SourceHostClusterBucket {
        val allClusters = ArrayList<DuplicateCluster>(2)
        val emptySearchHostClusters = ArrayList<DuplicateCluster>(1)
        val bySearchHost = HashMap<String, ArrayList<DuplicateCluster>>(2)

        fun add(cluster: DuplicateCluster) {
            allClusters.add(cluster)
            if (cluster.leaderSearchHost.isEmpty()) {
                emptySearchHostClusters.add(cluster)
            } else {
                bySearchHost.getOrPut(cluster.leaderSearchHost) { ArrayList(2) }.add(cluster)
            }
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

    private fun describeDuplicateAdvantage(
        item: SimilarityFilterItemResult,
        leader: SimilarityFilterItemResult,
    ): String = when {
        leader.source.enabled && !item.source.enabled -> "已停用"
        leader.similarity > item.similarity -> "相似度较低"
        leader.respondTime < item.respondTime -> "响应较慢"
        else -> ""
    }

    private fun simHashBandKey(fp: Long, band: Int): Int {
        return ((fp ushr (band * 16)) and SIMHASH_BAND_MASK).toInt()
    }

    /**
     * 对通过的书源优先按「已启用 > 相似度降序 > 耗时升序」排序，采用两阶段索引聚类：
     * 1. 第一阶段（同站强聚类优先）：按 sourceHost 建索引，仅在同标识域名桶内归并搜索域兼容且内容指纹一致
     *    （CONTENT_AND_HOST）或无指纹冲突（SAME_HOST）的真实同站重复源，保证不同站点间的同章正文不会掩盖各自站内的重复源；
     * 2. 第二阶段（跨簇待复核提示）：利用 64-bit SimHash 4 段 16-bit 鸽巢分桶索引（maxHammingDistance <= 3）
     *    及 sourceHost / searchHost 首次出现映射，在近线性时间内完成 CONTENT_FINGERPRINT / SAME_HOST_ADVISORY /
     *    SHARED_SEARCH_HOST 归类，与顺序全量扫描保持完全一致的平局决胜顺序。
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

        val clusters = ArrayList<DuplicateCluster>(passedSorted.size)
        val clustersBySourceHost = HashMap<String, SourceHostClusterBucket>(passedSorted.size)
        val assigned = HashMap<String, AssignedClusterEntry>(passedSorted.size * 4 / 3 + 1)

        // 第一阶段：同站强聚类（按 sourceHost + searchHost 二级建桶，避免不同站点或同占位域名的 O(N²) 扫描）
        for (item in passedSorted) {
            val url = item.source.bookSourceUrl
            val fp = item.contentFingerprint
            val sourceHost = BookSourceUrlNormalizer.extractHttpHost(url).orEmpty()
            val searchHost = item.hostKey

            var matchedCluster: DuplicateCluster? = null
            var matchReason = DuplicateMatchReason.NONE

            val hostBucket = if (sourceHost.isNotEmpty()) clustersBySourceHost[sourceHost] else null
            if (hostBucket != null) {
                if (fp != null) {
                    var bestDistance = maxHammingDistance + 1
                    var bestOrder = Int.MAX_VALUE
                    fun scanForContentAndHost(candidates: List<DuplicateCluster>?) {
                        if (candidates.isNullOrEmpty()) return
                        for (cluster in candidates) {
                            val leaderFp = cluster.leader.contentFingerprint ?: continue
                            val dist = TextSimilarity.hammingDistance(fp, leaderFp)
                            if (dist <= maxHammingDistance &&
                                (dist < bestDistance || (dist == bestDistance && cluster.orderIndex < bestOrder))
                            ) {
                                bestDistance = dist
                                bestOrder = cluster.orderIndex
                                matchedCluster = cluster
                            }
                        }
                    }
                    if (searchHost.isEmpty()) {
                        scanForContentAndHost(hostBucket.allClusters)
                    } else {
                        scanForContentAndHost(hostBucket.bySearchHost[searchHost])
                        scanForContentAndHost(hostBucket.emptySearchHostClusters)
                    }
                    if (matchedCluster != null) {
                        matchReason = DuplicateMatchReason.CONTENT_AND_HOST
                    }
                }

                if (matchedCluster == null) {
                    var bestSameHost: DuplicateCluster? = null
                    fun scanForSameHost(candidates: List<DuplicateCluster>?) {
                        if (candidates.isNullOrEmpty()) return
                        for (cluster in candidates) {
                            if (fp == null || cluster.leader.contentFingerprint == null) {
                                if (bestSameHost == null || cluster.orderIndex < bestSameHost!!.orderIndex) {
                                    bestSameHost = cluster
                                }
                                break
                            }
                        }
                    }
                    if (searchHost.isEmpty()) {
                        scanForSameHost(hostBucket.allClusters)
                    } else {
                        scanForSameHost(hostBucket.bySearchHost[searchHost])
                        scanForSameHost(hostBucket.emptySearchHostClusters)
                    }
                    if (bestSameHost != null) {
                        matchedCluster = bestSameHost
                        matchReason = DuplicateMatchReason.SAME_HOST
                    }
                }
            }

            val matched = matchedCluster
            if (matched != null) {
                matched.confirmedSize++
                matched.totalSize++
                assigned[url] = AssignedClusterEntry(
                    item = item,
                    cluster = matched,
                    peer = matched.leader,
                    reason = matchReason,
                )
            } else {
                val newCluster = DuplicateCluster(
                    id = clusters.size + 1,
                    orderIndex = clusters.size,
                    leader = item,
                    leaderSourceHost = sourceHost,
                    leaderSearchHost = searchHost,
                )
                clusters.add(newCluster)
                if (sourceHost.isNotEmpty()) {
                    clustersBySourceHost.getOrPut(sourceHost) { SourceHostClusterBucket() }.add(newCluster)
                }
                assigned[url] = AssignedClusterEntry(
                    item = item,
                    cluster = newCluster,
                    peer = item,
                    reason = DuplicateMatchReason.NONE,
                )
            }
        }

        // 第二阶段：跨簇待复核提示（4×16-bit SimHash 分桶 + sourceHost/searchHost 首项索引）
        val useBandIndex = maxHammingDistance in 0 until SIMHASH_BAND_COUNT
        val bandTables = if (useBandIndex) {
            Array(SIMHASH_BAND_COUNT) { HashMap<Int, ArrayList<Int>>() }
        } else {
            null
        }
        val visitedStamp = if (useBandIndex) IntArray(clusters.size) else null
        val seenLeaderFingerprints = if (useBandIndex) HashSet<Long>(clusters.size * 4 / 3 + 1) else null
        val firstClusterBySourceHost = HashMap<String, DuplicateCluster>(clusters.size)
        val firstClusterBySearchHost = HashMap<String, DuplicateCluster>(clusters.size)

        for (i in clusters.indices) {
            val cluster = clusters[i]
            if (!cluster.absorbed && cluster.confirmedSize == 1) {
                val fp = cluster.leader.contentFingerprint
                var matchedEarlier: DuplicateCluster? = null
                var advisoryReason = DuplicateMatchReason.NONE

                if (fp != null) {
                    var bestDistance = maxHammingDistance + 1
                    var bestIndex = Int.MAX_VALUE
                    if (bandTables != null && visitedStamp != null) {
                        val stamp = i + 1
                        for (band in 0 until SIMHASH_BAND_COUNT) {
                            val bucket = bandTables[band][simHashBandKey(fp, band)] ?: continue
                            for (k in bucket.indices) {
                                val j = bucket[k]
                                if (visitedStamp[j] == stamp) continue
                                visitedStamp[j] = stamp
                                val earlier = clusters[j]
                                val earlierFp = earlier.leader.contentFingerprint ?: continue
                                val dist = TextSimilarity.hammingDistance(fp, earlierFp)
                                if (dist <= maxHammingDistance &&
                                    (dist < bestDistance || (dist == bestDistance && j < bestIndex))
                                ) {
                                    bestDistance = dist
                                    bestIndex = j
                                    matchedEarlier = earlier
                                }
                            }
                        }
                    } else {
                        for (j in 0 until i) {
                            val earlier = clusters[j]
                            val earlierFp = earlier.leader.contentFingerprint ?: continue
                            val dist = TextSimilarity.hammingDistance(fp, earlierFp)
                            if (dist <= maxHammingDistance && dist < bestDistance) {
                                bestDistance = dist
                                matchedEarlier = earlier
                            }
                        }
                    }
                    if (matchedEarlier != null) {
                        advisoryReason = DuplicateMatchReason.CONTENT_FINGERPRINT
                    }
                }

                if (matchedEarlier == null && cluster.leaderSourceHost.isNotEmpty()) {
                    val earlierHost = firstClusterBySourceHost[cluster.leaderSourceHost]
                    if (earlierHost != null) {
                        matchedEarlier = earlierHost
                        advisoryReason = DuplicateMatchReason.SAME_HOST_ADVISORY
                    }
                }

                if (matchedEarlier == null && cluster.leaderSearchHost.isNotEmpty()) {
                    val earlierSearch = firstClusterBySearchHost[cluster.leaderSearchHost]
                    if (earlierSearch != null) {
                        matchedEarlier = earlierSearch
                        advisoryReason = DuplicateMatchReason.SHARED_SEARCH_HOST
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

            // 无论该簇是否独立或已被吸收，均按原始顺序纳入前序索引以供后续簇检索；
            // 同指纹仅记录首次出现的最小索引（数学上更小索引必在同距离平局胜出，避免相同指纹桶退化为 O(N²)）。
            if (bandTables != null && seenLeaderFingerprints != null) {
                val leaderFp = cluster.leader.contentFingerprint
                if (leaderFp != null && seenLeaderFingerprints.add(leaderFp)) {
                    for (band in 0 until SIMHASH_BAND_COUNT) {
                        bandTables[band]
                            .getOrPut(simHashBandKey(leaderFp, band)) { ArrayList(2) }
                            .add(i)
                    }
                }
            }
            if (cluster.leaderSourceHost.isNotEmpty() && cluster.leaderSourceHost !in firstClusterBySourceHost) {
                firstClusterBySourceHost[cluster.leaderSourceHost] = cluster
            }
            if (cluster.leaderSearchHost.isNotEmpty() && cluster.leaderSearchHost !in firstClusterBySearchHost) {
                firstClusterBySearchHost[cluster.leaderSearchHost] = cluster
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
