package io.legado.app.ui.book.source.filter

import android.app.Application
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.BookSourceType
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.IntentData
import io.legado.app.help.source.BookSourceClusterRetentionGuard
import io.legado.app.help.source.BookSourceRevisionTarget
import io.legado.app.help.source.LiveBookSourceSnapshot
import io.legado.app.help.source.RevisionCheckedBatchResult
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterSessionState
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SimilarityFilterScope {
    ALL_TEXT,
    ENABLED_TEXT,
    DISABLED_TEXT,
    SELECTED_TEXT,
}

enum class SimilarityResultFilter {
    ALL,
    RECOMMEND_KEEP,
    RECOMMEND_DISABLE,
    NEEDS_REVIEW,
    CONTENT_MISMATCH,
    PASSED,
    BOOK_NOT_FOUND,
    CHAPTER_NOT_FOUND,
    LENGTH_MISMATCH,
    LOW_SIMILARITY,
    NETWORK_OR_ERROR,
    UNSUPPORTED_NO_SEARCH;

    fun matches(item: SimilarityFilterItemResult): Boolean = when (this) {
        ALL -> true
        RECOMMEND_KEEP -> item.status == SimilarityFilterStatus.PASSED &&
            !item.isDuplicate &&
            !isNeedsManualReview(item)
        RECOMMEND_DISABLE -> item.status == SimilarityFilterStatus.PASSED &&
            item.isDuplicate &&
            !isNeedsManualReview(item)
        NEEDS_REVIEW -> isNeedsManualReview(item)
        CONTENT_MISMATCH -> !isNeedsManualReview(item) && item.status.isContentMismatch
        PASSED -> item.status == SimilarityFilterStatus.PASSED
        BOOK_NOT_FOUND -> item.status == SimilarityFilterStatus.BOOK_NOT_FOUND
        CHAPTER_NOT_FOUND -> item.status == SimilarityFilterStatus.CHAPTER_NOT_FOUND
        LENGTH_MISMATCH -> item.status == SimilarityFilterStatus.LENGTH_MISMATCH
        LOW_SIMILARITY -> item.status == SimilarityFilterStatus.LOW_SIMILARITY
        NETWORK_OR_ERROR -> item.status == SimilarityFilterStatus.NETWORK_OR_ERROR
        UNSUPPORTED_NO_SEARCH -> item.status == SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
    }
}

/**
 * 超时/异常、需登录、找不到章节、无搜索规则、单节/分节粒度不一致，以及行内提示「待复核」的
 * 跨站单章相似/共用搜索域/同标识域名弱证据重复项，统一归入待复核分组。
 */
internal fun isNeedsManualReview(item: SimilarityFilterItemResult): Boolean {
    return item.source.hasLoginUrl ||
        (item.isDuplicate && item.duplicateMatchReason.isAdvisoryReview) ||
        item.status == SimilarityFilterStatus.NETWORK_OR_ERROR ||
        item.status == SimilarityFilterStatus.CHAPTER_NOT_FOUND ||
        item.status == SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
}

data class SelectDuplicateResult(
    val added: Int,
    val skippedProtected: Int,
    val skippedKeepAvailable: Int = 0,
    val skippedCrossSiteAdvisory: Int = 0,
    val totalEligible: Int,
    val skippedRetainedChanged: Int = 0,
    val skippedStaleOrNonText: Int = 0,
)

data class ConfirmedBatchActionTarget(
    val bookSourceUrl: String,
    val expectedRevision: String,
    val bookSourceName: String,
    val status: SimilarityFilterStatus,
    val detail: String,
    val hasLoginUrl: Boolean,
    val isDuplicate: Boolean,
    val duplicateClusterId: Int,
    val enabled: Boolean,
)

data class ConfirmedBatchActionSnapshot(
    val sessionId: Long,
    val stateVersion: Long,
    val targets: List<ConfirmedBatchActionTarget>,
    val clusterGuards: List<BookSourceClusterRetentionGuard> = emptyList(),
    val confirmedActionableUrls: Set<String> = targets.mapTo(LinkedHashSet()) { it.bookSourceUrl },
    val previewSkippedRetainedUrls: Set<String> = emptySet(),
    val previewSkippedStaleUrls: Set<String> = emptySet(),
) {
    /** 完整已勾选目标集合（用于确认提交时的全选区一致性校验） */
    val targetUrls: Set<String> = targets.mapTo(LinkedHashSet()) { it.bookSourceUrl }

    /** 确认弹窗已展示并获用户确认的有效目标上限（事务复查只可继续缩减，不得扩大） */
    val actionableTargets: List<ConfirmedBatchActionTarget> =
        targets.filter { it.bookSourceUrl in confirmedActionableUrls }

    val actionableTargetUrls: Set<String> =
        actionableTargets.mapTo(LinkedHashSet()) { it.bookSourceUrl }

    val previewExcludedUrls: Set<String> = targetUrls - actionableTargetUrls

    val revisionTargets: List<BookSourceRevisionTarget>
        get() = actionableTargets.map {
            BookSourceRevisionTarget(
                bookSourceUrl = it.bookSourceUrl,
                expectedRevision = it.expectedRevision,
            )
        }

    val actionableClusterGuards: List<BookSourceClusterRetentionGuard>
        get() = clusterGuards.mapNotNull { guard ->
            val filteredTargets = guard.guardedTargetUrls.filterTo(LinkedHashSet()) {
                it in actionableTargetUrls
            }
            if (filteredTargets.isEmpty()) {
                null
            } else {
                guard.copy(guardedTargetUrls = filteredTargets)
            }
        }
}

internal data class DisableConfirmationPreview(
    val snapshot: ConfirmedBatchActionSnapshot,
    val depletedClusterCount: Int,
    val actionableDepletedClusterCount: Int = depletedClusterCount,
    val retainedChangedClusterCount: Int,
    val staleTargetCount: Int,
    val nonTextRemovedCount: Int,
    val actionableTargetCount: Int,
    val retainedChangedTargetUrls: Set<String> = emptySet(),
    val staleTargetUrls: Set<String> = emptySet(),
) {
    val blockedTargetUrls: Set<String>
        get() = staleTargetUrls + retainedChangedTargetUrls
}

private fun isItemLiveValidText(
    item: SimilarityFilterItemResult,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>?,
): Boolean {
    if (item.source.bookSourceType != BookSourceType.default) return false
    if (liveSourcesByUrl == null) return true
    val live = liveSourcesByUrl[item.source.bookSourceUrl] ?: return false
    return live.isValidTextRevision(item.source.sourceRevision)
}

private fun isItemLiveEnabledRetained(
    item: SimilarityFilterItemResult,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>?,
): Boolean {
    if (item.source.bookSourceType != BookSourceType.default) return false
    if (liveSourcesByUrl == null) return item.source.enabled
    val live = liveSourcesByUrl[item.source.bookSourceUrl] ?: return false
    return live.isUsableRetainedTextSource(item.source.sourceRevision)
}

private fun hasRetainedSourceChangedForPeers(
    peers: List<SimilarityFilterItemResult>,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>?,
): Boolean {
    if (liveSourcesByUrl == null) return false
    return peers.any { peer ->
        peer.source.bookSourceUrl !in selectedUrls &&
            peer.source.enabled &&
            peer.source.bookSourceType == BookSourceType.default &&
            !isItemLiveEnabledRetained(peer, liveSourcesByUrl)
    }
}

internal fun buildConfirmedBatchActionSnapshot(
    sessionState: SimilarityFilterSessionState,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): ConfirmedBatchActionSnapshot? {
    if (sessionState.running || sessionState.sessionId <= 0L || selectedUrls.isEmpty()) return null
    val targets = sessionState.results
        .filter {
            it.source.bookSourceUrl in selectedUrls &&
                it.source.bookSourceType == BookSourceType.default
        }
        .map { item ->
            ConfirmedBatchActionTarget(
                bookSourceUrl = item.source.bookSourceUrl,
                expectedRevision = item.source.sourceRevision,
                bookSourceName = item.source.bookSourceName,
                status = item.status,
                detail = item.detail,
                hasLoginUrl = item.source.hasLoginUrl,
                isDuplicate = item.isDuplicate,
                duplicateClusterId = item.duplicateClusterId,
                enabled = item.source.enabled,
            )
        }
    if (targets.isEmpty()) return null

    val targetUrlSet = targets.mapTo(LinkedHashSet()) { it.bookSourceUrl }
    val clusterGuards = ArrayList<BookSourceClusterRetentionGuard>()
    // 仅对已确认的同站聚类构建保留源守卫；独立跨站/弱证据待复核项不与他站代表源互相阻塞
    val sameSitePassedByCluster = sessionState.results
        .filter {
            it.status == SimilarityFilterStatus.PASSED &&
                it.duplicateClusterId > 0 &&
                it.source.bookSourceType == BookSourceType.default &&
                !it.duplicateMatchReason.isAdvisoryReview
        }
        .groupBy { it.duplicateClusterId }

    for ((clusterId, sameSiteMembers) in sameSitePassedByCluster) {
        if (sameSiteMembers.size <= 1) continue
        val selectedMembers = sameSiteMembers.filter { it.source.bookSourceUrl in targetUrlSet }
        if (selectedMembers.isEmpty()) continue
        // 同时兼容过滤时已启用与过滤后在数据库中新启用的未选保留源，防止弹窗期间 TOCTOU 绕过守卫
        val retainedEnabled = sameSiteMembers.filter { member ->
            if (member.source.bookSourceUrl in targetUrlSet) return@filter false
            if (member.source.bookSourceType != BookSourceType.default) return@filter false
            val liveEnabled = liveSourcesByUrl?.get(member.source.bookSourceUrl)
                ?.isUsableRetainedTextSource(member.source.sourceRevision) == true
            member.source.enabled || liveEnabled
        }
        if (retainedEnabled.isNotEmpty()) {
            clusterGuards.add(
                BookSourceClusterRetentionGuard(
                    clusterId = clusterId,
                    guardedTargetUrls = selectedMembers.mapTo(LinkedHashSet()) { it.source.bookSourceUrl },
                    retainedSources = retainedEnabled.map {
                        BookSourceRevisionTarget(
                            bookSourceUrl = it.source.bookSourceUrl,
                            expectedRevision = it.source.sourceRevision,
                        )
                    },
                )
            )
        }
    }

    return ConfirmedBatchActionSnapshot(
        sessionId = sessionState.sessionId,
        stateVersion = sessionState.stateVersion,
        targets = targets,
        clusterGuards = clusterGuards,
    )
}

internal fun isBatchActionSnapshotStillValid(
    snapshot: ConfirmedBatchActionSnapshot,
    currentState: SimilarityFilterSessionState,
    currentSelectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): Boolean {
    if (currentState.running) return false
    if (currentState.sessionId != snapshot.sessionId) return false
    if (currentState.stateVersion != snapshot.stateVersion) return false
    if (currentSelectedUrls != snapshot.targetUrls) return false
    val currentByUrl = currentState.results.associateBy { it.source.bookSourceUrl }
    val allTargetsValidInState = snapshot.targets.all { target ->
        val currentItem = currentByUrl[target.bookSourceUrl] ?: return@all false
        currentItem.source.bookSourceType == BookSourceType.default &&
            currentItem.source.sourceRevision == target.expectedRevision
    }
    if (!allTargetsValidInState) return false
    if (liveSourcesByUrl != null) {
        val allTargetsLiveValid = snapshot.actionableTargets.all { target ->
            val live = liveSourcesByUrl[target.bookSourceUrl] ?: return@all false
            live.isValidTextRevision(target.expectedRevision)
        }
        if (!allTargetsLiveValid) return false
        val allRetainedLiveValid = snapshot.actionableClusterGuards.all { guard ->
            guard.retainedSources.all { retained ->
                val live = liveSourcesByUrl[retained.bookSourceUrl] ?: return@all false
                live.isUsableRetainedTextSource(retained.expectedRevision)
            }
        }
        if (!allRetainedLiveValid) return false
    }
    return true
}

/**
 * 判断勾选某个通过的聚类成员后，该聚类是否仍至少保留一个未勾选的可用（优先启用且实时未变更）书源。
 */
internal fun canSelectPassedClusterMember(
    candidate: SimilarityFilterItemResult,
    allResults: List<SimilarityFilterItemResult>,
    currentSelectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): Boolean {
    if (candidate.source.bookSourceType != BookSourceType.default) return false
    if (liveSourcesByUrl != null && !isItemLiveValidText(candidate, liveSourcesByUrl)) return false
    if (candidate.status != SimilarityFilterStatus.PASSED || candidate.duplicateClusterId <= 0) {
        return true
    }
    val allClusterMembers = allResults.filter {
        it.status == SimilarityFilterStatus.PASSED &&
            it.duplicateClusterId == candidate.duplicateClusterId &&
            it.source.bookSourceType == BookSourceType.default
    }
    val clusterMembers = if (!candidate.duplicateMatchReason.isAdvisoryReview) {
        allClusterMembers.filter { !it.duplicateMatchReason.isAdvisoryReview }
    } else {
        allClusterMembers
    }
    if (clusterMembers.size <= 1) return false
    if (hasRetainedSourceChangedForPeers(clusterMembers, currentSelectedUrls, liveSourcesByUrl)) {
        return false
    }
    val candidateUrl = candidate.source.bookSourceUrl
    val hasAnyEnabledInCluster = clusterMembers.any {
        isItemLiveEnabledRetained(it, liveSourcesByUrl)
    }
    return if (hasAnyEnabledInCluster) {
        clusterMembers.any {
            it.source.bookSourceUrl != candidateUrl &&
                it.source.bookSourceUrl !in currentSelectedUrls &&
                isItemLiveEnabledRetained(it, liveSourcesByUrl)
        }
    } else {
        clusterMembers.any {
            it.source.bookSourceUrl != candidateUrl &&
                it.source.bookSourceUrl !in currentSelectedUrls &&
                isItemLiveValidText(it, liveSourcesByUrl)
        }
    }
}

/**
 * 统计选中目标操作后将会失去全部启用书源的通过同站聚类数量（提供 liveSourcesByUrl 时按数据库实时状态判定）。
 */
internal fun countDepletedEnabledClusters(
    allResults: List<SimilarityFilterItemResult>,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): Int {
    if (selectedUrls.isEmpty()) return 0
    val sameSitePassedByCluster = allResults
        .filter {
            it.status == SimilarityFilterStatus.PASSED &&
                it.duplicateClusterId > 0 &&
                it.source.bookSourceType == BookSourceType.default &&
                !it.duplicateMatchReason.isAdvisoryReview
        }
        .groupBy { it.duplicateClusterId }
    var depleted = 0
    for ((_, members) in sameSitePassedByCluster) {
        if (members.size <= 1) continue
        if (members.none { it.source.bookSourceUrl in selectedUrls }) continue
        val enabledMembers = members.filter { isItemLiveEnabledRetained(it, liveSourcesByUrl) }
        if (enabledMembers.isNotEmpty() && enabledMembers.all { it.source.bookSourceUrl in selectedUrls }) {
            depleted++
        }
    }
    return depleted
}

/**
 * 统计受影响通过聚类中，保留源在数据库中已停用、删除、转为非文本或版本已变更的分组数量。
 */
internal fun countRetainedChangedClusters(
    snapshot: ConfirmedBatchActionSnapshot,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>,
): Int {
    return snapshot.clusterGuards.count { guard ->
        guard.retainedSources.any { retained ->
            val live = liveSourcesByUrl[retained.bookSourceUrl]
            live == null || !live.isUsableRetainedTextSource(retained.expectedRevision)
        }
    }
}

internal fun evaluateDisableConfirmationPreview(
    sessionState: SimilarityFilterSessionState,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>,
    nonTextRemovedCount: Int = 0,
): DisableConfirmationPreview? {
    val snapshot = buildConfirmedBatchActionSnapshot(
        sessionState = sessionState,
        selectedUrls = selectedUrls,
        liveSourcesByUrl = liveSourcesByUrl,
    ) ?: return null
    val staleTargetUrls = LinkedHashSet<String>()
    for (target in snapshot.targets) {
        val live = liveSourcesByUrl[target.bookSourceUrl]
        if (live == null || !live.isValidTextRevision(target.expectedRevision)) {
            staleTargetUrls.add(target.bookSourceUrl)
        }
    }
    val retainedChangedTargetUrls = LinkedHashSet<String>()
    var retainedChangedClusterCount = 0
    for (guard in snapshot.clusterGuards) {
        val anyRetainedInvalid = guard.retainedSources.any { retained ->
            val live = liveSourcesByUrl[retained.bookSourceUrl]
            live == null || !live.isUsableRetainedTextSource(retained.expectedRevision)
        }
        if (anyRetainedInvalid) {
            retainedChangedClusterCount++
            retainedChangedTargetUrls.addAll(guard.guardedTargetUrls)
        }
    }
    val blockedUrls = staleTargetUrls + retainedChangedTargetUrls
    val actionableUrls = snapshot.targetUrls - blockedUrls
    val boundedSnapshot = snapshot.copy(
        confirmedActionableUrls = actionableUrls,
        previewSkippedRetainedUrls = retainedChangedTargetUrls,
        previewSkippedStaleUrls = staleTargetUrls,
    )
    val depletedCount = countDepletedEnabledClusters(
        allResults = sessionState.results,
        selectedUrls = snapshot.targetUrls,
        liveSourcesByUrl = liveSourcesByUrl,
    )
    val actionableDepletedCount = countDepletedEnabledClusters(
        allResults = sessionState.results,
        selectedUrls = actionableUrls,
        liveSourcesByUrl = liveSourcesByUrl,
    )
    return DisableConfirmationPreview(
        snapshot = boundedSnapshot,
        depletedClusterCount = depletedCount,
        actionableDepletedClusterCount = actionableDepletedCount,
        retainedChangedClusterCount = retainedChangedClusterCount,
        staleTargetCount = staleTargetUrls.size,
        nonTextRemovedCount = nonTextRemovedCount,
        actionableTargetCount = actionableUrls.size,
        retainedChangedTargetUrls = retainedChangedTargetUrls,
        staleTargetUrls = staleTargetUrls,
    )
}

internal fun computeDuplicateSelection(
    results: List<SimilarityFilterItemResult>,
    currentSelectedUrls: Set<String>,
    bookshelfCounts: Map<String, Int>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): Pair<Set<String>, SelectDuplicateResult> {
    val dupItems = results
        .filter {
            it.status == SimilarityFilterStatus.PASSED &&
                it.isDuplicate &&
                it.source.bookSourceType == BookSourceType.default
        }
        // 优先勾选已停用/低分/较慢的重复项，若代表源已被手动勾选则优先保留次优启用源
        .sortedWith(
            compareBy<SimilarityFilterItemResult> { it.source.enabled }
                .thenBy { it.similarity }
                .thenByDescending { it.respondTime }
                .thenByDescending { it.source.bookSourceUrl }
        )
    if (dupItems.isEmpty()) {
        return currentSelectedUrls to SelectDuplicateResult(
            added = 0,
            skippedProtected = 0,
            skippedKeepAvailable = 0,
            skippedCrossSiteAdvisory = 0,
            totalEligible = 0,
            skippedRetainedChanged = 0,
            skippedStaleOrNonText = 0,
        )
    }

    val nonAdvisoryByCluster = results
        .filter {
            it.status == SimilarityFilterStatus.PASSED &&
                it.duplicateClusterId > 0 &&
                it.source.bookSourceType == BookSourceType.default &&
                !it.duplicateMatchReason.isAdvisoryReview
        }
        .groupBy { it.duplicateClusterId }

    val next = LinkedHashSet(currentSelectedUrls)
    var added = 0
    var skippedProtected = 0
    var skippedKeepAvailable = 0
    var skippedCrossSiteAdvisory = 0
    var skippedRetainedChanged = 0
    var skippedStaleOrNonText = 0
    var totalEligible = 0

    for (item in dupItems) {
        if (item.duplicateMatchReason.isAdvisoryReview) {
            skippedCrossSiteAdvisory++
            continue
        }
        val url = item.source.bookSourceUrl
        if (liveSourcesByUrl != null && !isItemLiveValidText(item, liveSourcesByUrl)) {
            skippedStaleOrNonText++
            continue
        }
        if (liveSourcesByUrl != null && item.duplicateClusterId > 0) {
            val clusterPeers = nonAdvisoryByCluster[item.duplicateClusterId].orEmpty()
            if (hasRetainedSourceChangedForPeers(clusterPeers, next, liveSourcesByUrl)) {
                skippedRetainedChanged++
                continue
            }
        }
        if (item.source.hasLoginUrl || (bookshelfCounts[url] ?: 0) > 0) {
            skippedProtected++
            continue
        }
        if (url in next) {
            totalEligible++
            continue
        }
        if (!canSelectPassedClusterMember(item, results, next, liveSourcesByUrl)) {
            skippedKeepAvailable++
            continue
        }
        totalEligible++
        if (next.add(url)) {
            added++
        }
    }

    return next to SelectDuplicateResult(
        added = added,
        skippedProtected = skippedProtected,
        skippedKeepAvailable = skippedKeepAvailable,
        skippedCrossSiteAdvisory = skippedCrossSiteAdvisory,
        totalEligible = totalEligible,
        skippedRetainedChanged = skippedRetainedChanged,
        skippedStaleOrNonText = skippedStaleOrNonText,
    )
}

class SourceSimilarityFilterViewModel(application: Application) : BaseViewModel(application) {

    var preselectedTextSources: List<BookSourcePart>? = null
        private set
    var skippedNonTextFromSelection: Int = 0
        private set
    private var preselectionConsumed = false

    // 跨旋转保留 UI 状态
    var activeFilter: SimilarityResultFilter = SimilarityResultFilter.ALL
    var resultSearchQuery: String = ""
    var showConfigForce: Boolean = false
    var advancedExpanded: Boolean = false

    private val _bookshelfCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val bookshelfCounts: StateFlow<Map<String, Int>> = _bookshelfCounts.asStateFlow()

    private val _selectedActionUrls = MutableStateFlow<Set<String>>(emptySet())
    val selectedActionUrls: StateFlow<Set<String>> = _selectedActionUrls.asStateFlow()

    private val _actionInProgress = MutableStateFlow(false)
    val actionInProgress: StateFlow<Boolean> = _actionInProgress.asStateFlow()

    private var lastSyncedSessionId: Long = -1L

    @Volatile
    private var startInProgress = false

    fun consumePreselectedSources(intentDataKey: String?, forceReplace: Boolean = false): Boolean {
        if (intentDataKey.isNullOrBlank()) return false
        if (preselectionConsumed && !forceReplace) return false
        val raw = IntentData.get<List<BookSourcePart>>(intentDataKey) ?: return false
        preselectionConsumed = true
        val textOnly = raw.filter { it.bookSourceType == BookSourceType.default }
        skippedNonTextFromSelection = raw.size - textOnly.size
        preselectedTextSources = textOnly
        return true
    }

    fun updateBookshelfCounts(counts: Map<String, Int>) {
        _bookshelfCounts.value = counts
    }

    /**
     * 第一版仅提供预览分组与人工选择，不按阈值自动勾选任何书源；
     * 仅在切换过滤会话时清空旧选择，并移除已不在当前结果中或已转为非文本的无效勾选。
     */
    fun syncSessionSelection(
        sessionId: Long,
        results: List<SimilarityFilterItemResult>,
    ) {
        if (sessionId != lastSyncedSessionId) {
            lastSyncedSessionId = sessionId
            _selectedActionUrls.value = emptySet()
            return
        }
        val current = _selectedActionUrls.value
        if (current.isEmpty()) return
        val validUrls = results
            .filter { it.source.bookSourceType == BookSourceType.default }
            .mapTo(HashSet(results.size * 4 / 3 + 1)) { it.source.bookSourceUrl }
        val retained = current.filterTo(LinkedHashSet()) { it in validUrls }
        if (retained.size != current.size) {
            _selectedActionUrls.value = retained
        }
    }

    fun toggleActionSelection(url: String, checked: Boolean) {
        if (checked) {
            val existing = SourceSimilarityFilterManager.state.value.results
                .firstOrNull { it.source.bookSourceUrl == url }
            if (existing != null && existing.source.bookSourceType != BookSourceType.default) {
                return
            }
        }
        val next = LinkedHashSet(_selectedActionUrls.value)
        if (checked) next.add(url) else next.remove(url)
        _selectedActionUrls.value = next
    }

    fun toggleSelectAllVisible(visibleItems: List<SimilarityFilterItemResult>) {
        val selectableItems = visibleItems.filter { it.source.bookSourceType == BookSourceType.default }
        if (selectableItems.isEmpty()) return
        val visibleUrls = selectableItems.map { it.source.bookSourceUrl }
        val current = _selectedActionUrls.value
        val allSelected = visibleUrls.all { it in current }
        val next = LinkedHashSet(current)
        if (allSelected) {
            visibleUrls.forEach { next.remove(it) }
        } else {
            visibleUrls.forEach { next.add(it) }
        }
        _selectedActionUrls.value = next
    }

    fun clearActionSelection() {
        if (_selectedActionUrls.value.isEmpty()) return
        _selectedActionUrls.value = emptySet()
    }

    internal fun selectDuplicatePassedSources(
        results: List<SimilarityFilterItemResult>,
        liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
    ): SelectDuplicateResult {
        val current = _selectedActionUrls.value
        val (next, result) = computeDuplicateSelection(
            results = results,
            currentSelectedUrls = current,
            bookshelfCounts = _bookshelfCounts.value,
            liveSourcesByUrl = liveSourcesByUrl,
        )
        if (result.added > 0) {
            _selectedActionUrls.value = next
        }
        return result
    }

    private data class PruneNonTextResult(
        val removedNonTextCount: Int,
        val affectedClusterCount: Int,
        val affectedPeerUrls: Set<String>,
    )

    fun selectDuplicatePassedSourcesFresh(
        sessionState: SimilarityFilterSessionState,
        onDone: (SelectDuplicateResult) -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit = {},
        db: AppDatabase = appDb,
    ) {
        if (sessionState.running || _actionInProgress.value || sessionState.results.isEmpty()) {
            onDone(SelectDuplicateResult(added = 0, skippedProtected = 0, totalEligible = 0))
            onFinally()
            return
        }
        val expectedSessionId = sessionState.sessionId
        val urls = sessionState.results.map { it.source.bookSourceUrl }
        execute {
            SourceHelp.loadLiveBookSourceSnapshots(urls, db)
        }.onSuccess { liveByUrl ->
            if (SourceSimilarityFilterManager.state.value.sessionId != expectedSessionId) return@onSuccess
            val pruned = pruneNonTextSourcesFromManager(liveByUrl)
            val latestResults = SourceSimilarityFilterManager.state.value.results
                .filterNot { it.source.bookSourceUrl in pruned.affectedPeerUrls }
            val baseResult = selectDuplicatePassedSources(latestResults, liveByUrl)
            val mergedResult = if (pruned.removedNonTextCount > 0 || pruned.affectedClusterCount > 0) {
                baseResult.copy(
                    skippedRetainedChanged = baseResult.skippedRetainedChanged + pruned.affectedClusterCount,
                    skippedStaleOrNonText = baseResult.skippedStaleOrNonText + pruned.removedNonTextCount,
                )
            } else {
                baseResult
            }
            onDone(mergedResult)
        }.onError {
            onError(it)
        }.onFinally {
            onFinally()
        }
    }

    fun refreshNonTextExclusions(
        sessionState: SimilarityFilterSessionState,
        db: AppDatabase = appDb,
    ) {
        if (sessionState.running || !sessionState.finished || sessionState.results.isEmpty()) return
        val expectedSessionId = sessionState.sessionId
        val urls = sessionState.results.map { it.source.bookSourceUrl }
        execute {
            SourceHelp.loadLiveBookSourceSnapshots(urls, db)
        }.onSuccess { liveByUrl ->
            if (SourceSimilarityFilterManager.state.value.sessionId != expectedSessionId) return@onSuccess
            pruneNonTextSourcesFromManager(liveByUrl)
        }
    }

    /**
     * 排除已转为非文本类型的书源；若该非文本源曾属于某个通过的同站聚类，
     * 同步取消同组剩余书源的勾选并标为过期，避免清除保留源后遗留已勾选重复源绕过守卫。
     */
    private fun pruneNonTextSourcesFromManager(
        liveByUrl: Map<String, LiveBookSourceSnapshot>,
    ): PruneNonTextResult {
        val nonTextUrls = liveByUrl.values
            .filter { it.bookSourceType != BookSourceType.default }
            .mapTo(LinkedHashSet()) { it.bookSourceUrl }
        if (nonTextUrls.isEmpty()) return PruneNonTextResult(0, 0, emptySet())

        val currentResults = SourceSimilarityFilterManager.state.value.results
        val affectedClusterIds = currentResults
            .filter {
                it.status == SimilarityFilterStatus.PASSED &&
                    it.duplicateClusterId > 0 &&
                    !it.duplicateMatchReason.isAdvisoryReview &&
                    it.source.bookSourceUrl in nonTextUrls
            }
            .mapTo(HashSet()) { it.duplicateClusterId }
        val affectedPeerUrls = if (affectedClusterIds.isEmpty()) {
            emptySet()
        } else {
            currentResults
                .filter {
                    it.status == SimilarityFilterStatus.PASSED &&
                        it.duplicateClusterId in affectedClusterIds &&
                        !it.duplicateMatchReason.isAdvisoryReview &&
                        it.source.bookSourceUrl !in nonTextUrls
                }
                .mapTo(LinkedHashSet()) { it.source.bookSourceUrl }
        }

        _selectedActionUrls.value = _selectedActionUrls.value - nonTextUrls - affectedPeerUrls
        if (affectedPeerUrls.isNotEmpty()) {
            SourceSimilarityFilterManager.markStaleChangedSources(
                changedUrls = affectedPeerUrls,
                staleTag = "同组书源已转为非文本，请刷新",
            )
        }
        val actualRemoved = SourceSimilarityFilterManager.removeExcludedNonTextSources(nonTextUrls)
        return PruneNonTextResult(
            removedNonTextCount = actualRemoved,
            affectedClusterCount = if (affectedPeerUrls.isNotEmpty()) affectedClusterIds.size else 0,
            affectedPeerUrls = affectedPeerUrls,
        )
    }

    internal fun prepareDisableConfirmation(
        sessionState: SimilarityFilterSessionState,
        onReady: (DisableConfirmationPreview?) -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit = {},
        db: AppDatabase = appDb,
    ) {
        if (sessionState.running || _actionInProgress.value || _selectedActionUrls.value.isEmpty()) {
            onReady(null)
            onFinally()
            return
        }
        val expectedSessionId = sessionState.sessionId
        val urls = sessionState.results.map { it.source.bookSourceUrl }
        execute {
            SourceHelp.loadLiveBookSourceSnapshots(urls, db)
        }.onSuccess { liveByUrl ->
            val currentState = SourceSimilarityFilterManager.state.value
            if (currentState.running || currentState.sessionId != expectedSessionId) {
                onReady(null)
                return@onSuccess
            }
            // 先基于剪除非文本源前的完整聚类做预检，确保“保留源转为非文本”被准确识别为保留源变化而非静默清空守卫
            val prePrunePreview = evaluateDisableConfirmationPreview(
                sessionState = currentState,
                selectedUrls = _selectedActionUrls.value,
                liveSourcesByUrl = liveByUrl,
            )
            val pruned = pruneNonTextSourcesFromManager(liveByUrl)
            val nonTextRemoved = pruned.removedNonTextCount
            val updatedState = SourceSimilarityFilterManager.state.value
            val postPrunePreview = evaluateDisableConfirmationPreview(
                sessionState = updatedState,
                selectedUrls = _selectedActionUrls.value,
                liveSourcesByUrl = liveByUrl,
                nonTextRemovedCount = nonTextRemoved,
            )
            if (postPrunePreview == null) {
                // 所有已选目标或其所属同站聚类因保留源转为非文本而被取消勾选
                val blockedFallback = prePrunePreview?.copy(
                    nonTextRemovedCount = nonTextRemoved,
                    actionableTargetCount = 0,
                )
                onReady(blockedFallback)
                return@onSuccess
            }
            if (postPrunePreview.retainedChangedTargetUrls.isNotEmpty()) {
                SourceSimilarityFilterManager.markStaleChangedSources(
                    changedUrls = postPrunePreview.retainedChangedTargetUrls,
                    staleTag = "同组保留源已变更，请刷新",
                )
            }
            if (postPrunePreview.staleTargetUrls.isNotEmpty()) {
                SourceSimilarityFilterManager.markStaleChangedSources(postPrunePreview.staleTargetUrls)
            }
            // 若上面标记过期更新了 stateVersion，需基于最新 state 重建 snapshot 使弹窗与提交版本一致
            val latestState = SourceSimilarityFilterManager.state.value
            if (latestState.running || latestState.sessionId != expectedSessionId) {
                onReady(null)
                return@onSuccess
            }
            val refreshedPreview = if (latestState.stateVersion != postPrunePreview.snapshot.stateVersion) {
                evaluateDisableConfirmationPreview(
                    sessionState = latestState,
                    selectedUrls = _selectedActionUrls.value,
                    liveSourcesByUrl = liveByUrl,
                    nonTextRemovedCount = nonTextRemoved,
                )
            } else {
                postPrunePreview
            }
            val mergedRetainedChanged = maxOf(
                refreshedPreview?.retainedChangedClusterCount ?: 0,
                prePrunePreview?.retainedChangedClusterCount ?: 0,
            )
            onReady(refreshedPreview?.copy(retainedChangedClusterCount = mergedRetainedChanged))
        }.onError {
            onError(it)
        }.onFinally {
            onFinally()
        }
    }

    fun resolveTargetsAndStart(
        scope: SimilarityFilterScope,
        onPrepared: (targets: List<BookSourcePart>, skippedNonText: Int) -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit,
    ) {
        if (startInProgress) {
            onFinally()
            return
        }
        startInProgress = true
        execute {
            when (scope) {
                SimilarityFilterScope.SELECTED_TEXT -> {
                    val cached = preselectedTextSources.orEmpty()
                    val partByUrl = appDb.bookSourceDao.allPart.associateBy { it.bookSourceUrl }
                    val newlyNonText = cached.count { prev ->
                        val cur = partByUrl[prev.bookSourceUrl]
                        cur != null && cur.bookSourceType != BookSourceType.default
                    }
                    val fresh = cached.mapNotNull { prev ->
                        partByUrl[prev.bookSourceUrl]?.takeIf { it.bookSourceType == BookSourceType.default }
                    }
                    fresh to (skippedNonTextFromSelection + newlyNonText)
                }
                SimilarityFilterScope.ALL_TEXT -> {
                    val all = appDb.bookSourceDao.allPart
                    val text = all.filter { it.bookSourceType == BookSourceType.default }
                    text to (all.size - text.size)
                }
                SimilarityFilterScope.ENABLED_TEXT -> {
                    val allEnabled = appDb.bookSourceDao.allEnabledPart
                    val text = allEnabled.filter { it.bookSourceType == BookSourceType.default }
                    text to (allEnabled.size - text.size)
                }
                SimilarityFilterScope.DISABLED_TEXT -> {
                    val allDisabled = appDb.bookSourceDao.allPart.filter { !it.enabled }
                    val text = allDisabled.filter { it.bookSourceType == BookSourceType.default }
                    text to (allDisabled.size - text.size)
                }
            }
        }.onSuccess { (targets, skipped) ->
            if (scope == SimilarityFilterScope.SELECTED_TEXT) {
                preselectedTextSources = targets
            }
            onPrepared(targets, skipped)
        }.onError {
            onError(it)
        }.onFinally {
            startInProgress = false
            onFinally()
        }
    }

    fun disableSelected(
        snapshot: ConfirmedBatchActionSnapshot,
        onScopeChanged: () -> Unit,
        onDone: (result: RevisionCheckedBatchResult) -> Unit,
        onError: (Throwable) -> Unit,
        db: AppDatabase = appDb,
    ) {
        if (_actionInProgress.value || SourceSimilarityFilterManager.isRunning) return
        if (!isBatchActionSnapshotStillValid(
                snapshot = snapshot,
                currentState = SourceSimilarityFilterManager.state.value,
                currentSelectedUrls = _selectedActionUrls.value,
            )
        ) {
            onScopeChanged()
            return
        }
        val actionableRevisionTargets = snapshot.revisionTargets
        if (actionableRevisionTargets.isEmpty()) {
            val emptyResult = RevisionCheckedBatchResult(
                skippedPreviewExcludedUrls = snapshot.previewExcludedUrls,
            )
            if (SourceSimilarityFilterManager.state.value.sessionId == snapshot.sessionId) {
                _selectedActionUrls.value = _selectedActionUrls.value - emptyResult.skippedUrls
            }
            onDone(emptyResult)
            return
        }
        _actionInProgress.value = true
        execute {
            SourceHelp.disableBookSourcesIfRevisionMatches(
                targets = actionableRevisionTargets,
                db = db,
                clusterGuards = snapshot.actionableClusterGuards,
            )
        }.onSuccess { txResult ->
            val previewExcluded = snapshot.previewExcludedUrls -
                txResult.succeededUrls -
                txResult.skippedUrls
            val batchResult = if (previewExcluded.isEmpty()) {
                txResult
            } else {
                txResult.copy(skippedPreviewExcludedUrls = previewExcluded)
            }
            val removedFromSelection = batchResult.skippedMissingUrls + batchResult.skippedNonTextUrls
            if (removedFromSelection.isNotEmpty()) {
                preselectedTextSources = preselectedTextSources?.filterNot {
                    it.bookSourceUrl in removedFromSelection
                }
            }
            if (SourceSimilarityFilterManager.state.value.sessionId == snapshot.sessionId) {
                val handledAndSkipped = batchResult.succeededUrls + batchResult.skippedUrls
                _selectedActionUrls.value = _selectedActionUrls.value - handledAndSkipped
                if (batchResult.succeededUrls.isNotEmpty()) {
                    SourceSimilarityFilterManager.markDisabledSources(batchResult.succeededUrls)
                }
                if (batchResult.skippedMissingUrls.isNotEmpty()) {
                    SourceSimilarityFilterManager.removeDeletedSources(batchResult.skippedMissingUrls)
                }
                if (batchResult.skippedNonTextUrls.isNotEmpty()) {
                    SourceSimilarityFilterManager.removeExcludedNonTextSources(batchResult.skippedNonTextUrls)
                }
                val staleUrls = batchResult.skippedChangedUrls + batchResult.skippedInvalidRevisionUrls
                if (staleUrls.isNotEmpty()) {
                    SourceSimilarityFilterManager.markStaleChangedSources(staleUrls)
                }
                if (batchResult.skippedRetainedChangedUrls.isNotEmpty()) {
                    SourceSimilarityFilterManager.markStaleChangedSources(
                        changedUrls = batchResult.skippedRetainedChangedUrls,
                        staleTag = "同组保留源已变更，请刷新",
                    )
                }
            }
            onDone(batchResult)
        }.onError {
            onError(it)
        }.onFinally {
            _actionInProgress.value = false
        }
    }
}
