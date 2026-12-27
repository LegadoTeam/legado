package io.legado.app.ui.book.source.filter

import android.app.Application
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.BookSourceType
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.IntentData
import io.legado.app.help.source.BookSourceRevisionTarget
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
        RECOMMEND_KEEP -> item.status == SimilarityFilterStatus.PASSED && !item.isDuplicate
        RECOMMEND_DISABLE -> item.status == SimilarityFilterStatus.PASSED && item.isDuplicate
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
 * 超时/异常、需登录、找不到章节、无搜索规则（含单节与整章缺乏可比性）归入待复核分组。
 */
internal fun isNeedsManualReview(item: SimilarityFilterItemResult): Boolean {
    return item.source.hasLoginUrl ||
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
) {
    val targetUrls: Set<String> = targets.mapTo(LinkedHashSet()) { it.bookSourceUrl }
}

internal fun buildConfirmedBatchActionSnapshot(
    sessionState: SimilarityFilterSessionState,
    selectedUrls: Set<String>,
): ConfirmedBatchActionSnapshot? {
    if (sessionState.running || sessionState.sessionId <= 0L || selectedUrls.isEmpty()) return null
    val targets = sessionState.results
        .filter { it.source.bookSourceUrl in selectedUrls }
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
    return ConfirmedBatchActionSnapshot(
        sessionId = sessionState.sessionId,
        stateVersion = sessionState.stateVersion,
        targets = targets,
    )
}

internal fun isBatchActionSnapshotStillValid(
    snapshot: ConfirmedBatchActionSnapshot,
    currentState: SimilarityFilterSessionState,
    currentSelectedUrls: Set<String>,
): Boolean {
    if (currentState.running) return false
    if (currentState.sessionId != snapshot.sessionId) return false
    if (currentState.stateVersion != snapshot.stateVersion) return false
    if (currentSelectedUrls != snapshot.targetUrls) return false
    val currentByUrl = currentState.results.associateBy { it.source.bookSourceUrl }
    return snapshot.targets.all { target ->
        val currentItem = currentByUrl[target.bookSourceUrl] ?: return@all false
        currentItem.source.sourceRevision == target.expectedRevision
    }
}

/**
 * 判断勾选某个通过的聚类成员后，该聚类是否仍至少保留一个未勾选的可用（优先启用）书源。
 */
internal fun canSelectPassedClusterMember(
    candidate: SimilarityFilterItemResult,
    allResults: List<SimilarityFilterItemResult>,
    currentSelectedUrls: Set<String>,
): Boolean {
    if (candidate.status != SimilarityFilterStatus.PASSED || candidate.duplicateClusterId <= 0) {
        return true
    }
    val clusterMembers = allResults.filter {
        it.status == SimilarityFilterStatus.PASSED &&
            it.duplicateClusterId == candidate.duplicateClusterId
    }
    if (clusterMembers.size <= 1) return false
    val candidateUrl = candidate.source.bookSourceUrl
    val hasAnyEnabledInCluster = clusterMembers.any { it.source.enabled }
    return if (hasAnyEnabledInCluster) {
        clusterMembers.any {
            it.source.enabled &&
                it.source.bookSourceUrl != candidateUrl &&
                it.source.bookSourceUrl !in currentSelectedUrls
        }
    } else {
        clusterMembers.any {
            it.source.bookSourceUrl != candidateUrl &&
                it.source.bookSourceUrl !in currentSelectedUrls
        }
    }
}

/**
 * 统计选中目标操作后将会失去全部启用书源的通过聚类数量。
 */
internal fun countDepletedEnabledClusters(
    allResults: List<SimilarityFilterItemResult>,
    selectedUrls: Set<String>,
): Int {
    if (selectedUrls.isEmpty()) return 0
    val passedByCluster = allResults
        .filter { it.status == SimilarityFilterStatus.PASSED && it.duplicateClusterId > 0 }
        .groupBy { it.duplicateClusterId }
    var depleted = 0
    for ((_, members) in passedByCluster) {
        val enabledMembers = members.filter { it.source.enabled }
        if (enabledMembers.isNotEmpty() && enabledMembers.all { it.source.bookSourceUrl in selectedUrls }) {
            depleted++
        }
    }
    return depleted
}

internal fun computeDuplicateSelection(
    results: List<SimilarityFilterItemResult>,
    currentSelectedUrls: Set<String>,
    bookshelfCounts: Map<String, Int>,
): Pair<Set<String>, SelectDuplicateResult> {
    val dupItems = results
        .filter { it.status == SimilarityFilterStatus.PASSED && it.isDuplicate }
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
        )
    }

    val next = LinkedHashSet(currentSelectedUrls)
    var added = 0
    var skippedProtected = 0
    var skippedKeepAvailable = 0
    var skippedCrossSiteAdvisory = 0
    var totalEligible = 0

    for (item in dupItems) {
        if (item.duplicateMatchReason.isCrossSiteAdvisory) {
            skippedCrossSiteAdvisory++
            continue
        }
        val url = item.source.bookSourceUrl
        if (item.source.hasLoginUrl || (bookshelfCounts[url] ?: 0) > 0) {
            skippedProtected++
            continue
        }
        if (url in next) {
            totalEligible++
            continue
        }
        if (!canSelectPassedClusterMember(item, results, next)) {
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
     * 仅在切换过滤会话时清空旧选择，并移除已不在当前结果中的无效勾选。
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
        val validUrls = results.mapTo(HashSet(results.size * 4 / 3 + 1)) { it.source.bookSourceUrl }
        val retained = current.filterTo(LinkedHashSet()) { it in validUrls }
        if (retained.size != current.size) {
            _selectedActionUrls.value = retained
        }
    }

    fun toggleActionSelection(url: String, checked: Boolean) {
        val next = LinkedHashSet(_selectedActionUrls.value)
        if (checked) next.add(url) else next.remove(url)
        _selectedActionUrls.value = next
    }

    fun toggleSelectAllVisible(visibleItems: List<SimilarityFilterItemResult>) {
        if (visibleItems.isEmpty()) return
        val visibleUrls = visibleItems.map { it.source.bookSourceUrl }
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

    fun selectDuplicatePassedSources(results: List<SimilarityFilterItemResult>): SelectDuplicateResult {
        val current = _selectedActionUrls.value
        val (next, result) = computeDuplicateSelection(
            results = results,
            currentSelectedUrls = current,
            bookshelfCounts = _bookshelfCounts.value,
        )
        if (result.added > 0) {
            _selectedActionUrls.value = next
        }
        return result
    }

    fun captureBatchActionSnapshot(
        sessionState: SimilarityFilterSessionState,
    ): ConfirmedBatchActionSnapshot? {
        return buildConfirmedBatchActionSnapshot(sessionState, _selectedActionUrls.value)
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
                    val fresh = cached.mapNotNull { prev ->
                        partByUrl[prev.bookSourceUrl]?.takeIf { it.bookSourceType == BookSourceType.default }
                    }
                    fresh to skippedNonTextFromSelection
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
        _actionInProgress.value = true
        execute {
            val revisionTargets = snapshot.targets.map { target ->
                BookSourceRevisionTarget(
                    bookSourceUrl = target.bookSourceUrl,
                    expectedRevision = target.expectedRevision,
                )
            }
            SourceHelp.disableBookSourcesIfRevisionMatches(revisionTargets)
        }.onSuccess { batchResult ->
            if (batchResult.skippedMissingUrls.isNotEmpty()) {
                preselectedTextSources = preselectedTextSources?.filterNot {
                    it.bookSourceUrl in batchResult.skippedMissingUrls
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
                val staleUrls = batchResult.skippedChangedUrls + batchResult.skippedInvalidRevisionUrls
                if (staleUrls.isNotEmpty()) {
                    SourceSimilarityFilterManager.markStaleChangedSources(staleUrls)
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
