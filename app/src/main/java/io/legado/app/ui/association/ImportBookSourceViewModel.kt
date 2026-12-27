package io.legado.app.ui.association

import android.app.Application
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.ReadBook
import io.legado.app.model.RuleUpdate
import io.legado.app.model.jsSource.JsSourceConfig
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.inputStream
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.isUri
import io.legado.app.utils.runCatchingCancellable
import io.legado.app.utils.splitNotBlank
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext


internal data class ImportBookSourceStatus(
    val isNew: Boolean,
    val isUpdate: Boolean,
) {
    val shouldSelect: Boolean
        get() = isNew || isUpdate
}

internal fun resolveImportBookSourceStatus(
    importedLastUpdateTime: Long,
    localLastUpdateTime: Long?,
): ImportBookSourceStatus {
    return ImportBookSourceStatus(
        isNew = localLastUpdateTime == null,
        isUpdate = localLastUpdateTime != null && localLastUpdateTime < importedLastUpdateTime,
    )
}

internal data class BoundManualSelection(
    val normalizedUrl: String,
    val selected: Boolean,
)

internal fun resolveBoundManualSelection(
    previous: BoundManualSelection?,
    currentUrl: String,
): BoundManualSelection? {
    val currentNormalized = BookSourceUrlNormalizer.normalize(currentUrl)
    if (previous == null || previous.normalizedUrl.isEmpty() || currentNormalized.isEmpty()) {
        return null
    }
    // 用户明确取消勾选的同一行，修改/替换 URL 后继续保持未选中；
    // 旧的手动勾选（同意）仅在归一化 URL 未变化时沿用，换 URL 时丢弃以免绕过黑名单或误覆写其他书源。
    if (!previous.selected) {
        return BoundManualSelection(
            normalizedUrl = currentNormalized,
            selected = false,
        )
    }
    return previous.takeIf { it.normalizedUrl == currentNormalized }
}

internal fun resolveImportSourceSelection(
    status: ImportBookSourceStatus,
    manualSelection: Boolean?,
    selectExisting: Boolean = false,
    isBlacklisted: Boolean = false,
): Boolean {
    return manualSelection ?: when {
        selectExisting -> true
        isBlacklisted -> false
        else -> status.shouldSelect
    }
}

internal fun isBulkSelectableImportSource(
    canImport: Boolean,
    isBlacklisted: Boolean,
    includeBlacklisted: Boolean,
): Boolean {
    return canImport && (includeBlacklisted || !isBlacklisted)
}

internal fun isAllBulkSelectableSelected(
    indices: Iterable<Int>,
    isBulkSelectable: (Int) -> Boolean,
    isSelected: (Int) -> Boolean,
): Boolean {
    var hasSelectable = false
    for (index in indices) {
        if (isBulkSelectable(index)) {
            hasSelectable = true
            if (!isSelected(index)) return false
        }
    }
    return hasSelectable
}

class ImportBookSourceViewModel(app: Application) : BaseViewModel(app) {
    init {
        AppConfig.migrateImportLastGroups()
    }
    private val groupType = AppConfig.ImportGroupType.BOOK_SOURCE
    var isAddGroup = AppConfig.importRememberGroup && AppConfig.importLastGroupAdd(groupType)
    var groupName: String? = AppConfig.importLastGroup(groupType)
        .takeIf { AppConfig.importRememberGroup }
    var searchQuery = ""
    var onlyBlacklisted = false
    val errorLiveData = MutableLiveData<String>()
    val successLiveData = MutableLiveData<Int>()
    val sourceUpdatePending = MutableLiveData(false)
    val importFinished = MutableLiveData(false)
    private var reimportBookUrl: String? = null
    private var reimportSourceUrl: String? = null

    val allSources = arrayListOf<BookSource>()
    private val sourceCandidates = arrayListOf<BookSourceImportCandidate>()
    val checkSources = arrayListOf<BookSourcePart?>()
    val selectStatus = arrayListOf<Boolean>()
    val newSourceStatus = arrayListOf<Boolean>()
    val updateSourceStatus = arrayListOf<Boolean>()
    val blacklistedStatus = arrayListOf<Boolean>()
    val blacklistReasons = arrayListOf<String?>()
    private val manualSelections = arrayListOf<BoundManualSelection?>()
    private var importStarted = false
    var automaticSourceReplacement = AppConfig.importReplaceSource
        private set
    private val manualRuleIds = hashMapOf<Int, List<Long>>()
    val useSourceReplacement: Boolean
        get() = automaticSourceReplacement || manualRuleIds.isNotEmpty()

    val blacklistedCount: Int
        get() = blacklistedStatus.count { it }

    fun isBlacklisted(index: Int): Boolean = blacklistedStatus.getOrNull(index) == true

    fun blacklistReason(index: Int): String? = blacklistReasons.getOrNull(index)

    fun isBulkSelectable(index: Int, includeBlacklisted: Boolean = onlyBlacklisted): Boolean {
        return isBulkSelectableImportSource(
            canImport = canImportSource(index),
            isBlacklisted = isBlacklisted(index),
            includeBlacklisted = includeBlacklisted,
        )
    }

    val isSelectAll: Boolean
        get() = isAllBulkSelectableSelected(
            indices = selectStatus.indices,
            isBulkSelectable = { isBulkSelectable(it, includeBlacklisted = false) },
            isSelected = { selectStatus[it] },
        )

    val isSelectAllNew: Boolean
        get() = isAllBulkSelectableSelected(
            indices = newSourceStatus.indices.filter { newSourceStatus[it] },
            isBulkSelectable = { isBulkSelectable(it, includeBlacklisted = false) },
            isSelected = { selectStatus[it] },
        )

    val isSelectAllUpdate: Boolean
        get() = isAllBulkSelectableSelected(
            indices = updateSourceStatus.indices.filter { updateSourceStatus[it] },
            isBulkSelectable = { isBulkSelectable(it, includeBlacklisted = false) },
            isSelected = { selectStatus[it] },
        )

    val selectCount: Int
        get() {
            var count = 0
            selectStatus.forEach {
                if (it) {
                    count++
                }
            }
            return count
        }

    fun importSelect(finally: () -> Unit = {}) {
        if (sourceUpdatePending.value == true || importFinished.value == true) return
        sourceUpdatePending.value = true
        execute {
            val group = groupName?.trim()
            val keepName = AppConfig.importKeepName
            val keepGroup = AppConfig.importKeepGroup
            val keepEnable = AppConfig.importKeepEnable
            val selectSource = arrayListOf<BookSource>()
            selectStatus.forEachIndexed { index, b ->
                if (b && canImportSource(index)) {
                    val source = allSources[index]
                    checkSources[index]?.let {
                        if (keepName) {
                            source.bookSourceName = it.bookSourceName
                        }
                        if (keepGroup) {
                            source.bookSourceGroup = it.bookSourceGroup
                        }
                        if (keepEnable) {
                            source.enabled = it.enabled
                            source.enabledExplore = it.enabledExplore
                        }
                        source.customOrder = it.customOrder
                    }
                    if (!group.isNullOrEmpty()) {
                        if (isAddGroup) {
                            val groups = linkedSetOf<String>()
                            source.bookSourceGroup?.splitNotBlank(AppPattern.splitGroupRegex)?.let {
                                groups.addAll(it)
                            }
                            groups.add(group)
                            source.bookSourceGroup = groups.joinToString(",")
                        } else {
                            source.bookSourceGroup = group
                        }
                    }
                    selectSource.add(source)
                }
            }
            // Once confirmed, finish publication even if the dialog is destroyed after the DB write.
            withContext(NonCancellable) {
                val insertedSources = SourceHelp.insertBookSourceReturningInserted(selectSource)
                val insertedNormalizedUrls = insertedSources
                    .map { BookSourceUrlNormalizer.normalize(it.bookSourceUrl) }
                    .filter { it.isNotEmpty() }
                val restoredCount = if (insertedNormalizedUrls.isNotEmpty()) {
                    val existingBlacklisted = appDb.bookSourceBlacklistDao
                        .getByNormalizedUrls(insertedNormalizedUrls)
                    if (existingBlacklisted.isNotEmpty()) {
                        appDb.bookSourceBlacklistDao.deleteByNormalizedUrls(
                            existingBlacklisted.map { it.normalizedUrl }
                        )
                    }
                    existingBlacklisted.size
                } else {
                    0
                }
                ContentProcessor.upReplaceRules()
                val source = reimportSourceUrl?.takeIf { url ->
                    insertedSources.any { it.bookSourceUrl == url }
                }?.let { appDb.bookSourceDao.getBookSource(it) }
                withContext(Main) {
                    if (restoredCount > 0) {
                        context.toastOnUi(
                            context.getString(
                                R.string.import_blacklist_restored,
                                insertedSources.size,
                                restoredCount,
                            )
                        )
                    }
                    val current = ReadBook.book
                    if (source != null && current != null && current.bookUrl == reimportBookUrl &&
                        current.origin == reimportSourceUrl) {
                        ReadBook.bookSource = source
                    }
                    importFinished.value = true
                }
            }
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onFinally {
            sourceUpdatePending.value = false
            finally.invoke()
        }
    }

    fun importSource(text: String, reimportBookUrl: String? = null, reimportSourceUrl: String? = null) {
        if (importStarted) return
        importStarted = true
        this.reimportBookUrl = reimportBookUrl
        this.reimportSourceUrl = reimportSourceUrl
        executeLazy {
            val mText = text.trim()
            when {
                mText.isJsonObject() || mText.isJsonArray() ->
                    importBookSourceJson(parseBookSourceJson(mText))

                mText.isAbsUrl() -> {
                    importSourceUrl(mText)
                }

                mText.isUri() -> {
                    val uri = Uri.parse(mText)
                    uri.inputStream(context).getOrThrow().use { inputS ->
                        importSourceText(inputS.bufferedReader().readText())
                    }
                }

                else -> runCatchingCancellable {
                    allSources.add(JsSourceConfig.extract(mText, coroutineContext))
                }.getOrElse {
                    throw NoStackTraceException(
                        "${context.getString(R.string.wrong_format)}\n${it.localizedMessage}"
                    )
                }
            }
        }.onError {
            errorLiveData.postValue("ImportError:${it.localizedMessage}")
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onSuccess {
            prepareSourceCandidates()
        }.start()
    }

    private fun prepareSourceCandidates() {
        executeLazy {
            val rules = appDb.replaceRuleDao.findEnabledBySourceScope()
            allSources.mapIndexed { index, source ->
                prepareBookSourceImportCandidate(source, selectedRules(index, rules))
            }
        }.onSuccess { candidates ->
            sourceCandidates.clear()
            sourceCandidates.addAll(candidates)
            applyCandidateSources()
            comparisonSource()
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.start()
    }

    private fun applyCandidateSources() {
        allSources.clear()
        allSources.addAll(sourceCandidates.map { it.source(useSourceReplacement) })
    }

    fun setUseSourceReplacement(enabled: Boolean) {
        if (enabled == automaticSourceReplacement) return
        refreshSourceReplacements(automatic = enabled)
    }

    private suspend fun importSourceUrl(url: String) {
        RuleUpdate.cacheBookSourceMap[url]?.also {
            allSources.addAll(it)
            RuleUpdate.cacheBookSourceMap.remove(url)
            return
        }
        okHttpClient.newCallResponseBody {
            if (url.endsWith("#requestWithoutUA")) {
                url(url.substringBeforeLast("#requestWithoutUA"))
                header(AppConst.UA_NAME, "null")
            } else {
                url(url)
            }
        }.decompressed().byteStream().use {
            importSourceText(it.bufferedReader().readText())
        }
    }

    private suspend fun importSourceText(text: String) {
        val content = text.trim()
        when {
            content.isJsonArray() || content.isJsonObject() ->
                importBookSourceJson(parseBookSourceJson(content, allowSourceUrls = false))

            else -> allSources.add(JsSourceConfig.extract(content, coroutineContext))
        }
    }

    private suspend fun importBookSourceJson(importJson: BookSourceImportJson) {
        when (importJson) {
            is BookSourceImportJson.Sources -> allSources.addAll(importJson.items)
            is BookSourceImportJson.SourceUrls -> importJson.items.forEach {
                importSourceUrl(it)
            }
        }
    }

    private fun comparisonSource(
        preserveManualSelections: Boolean = false,
        onError: () -> Unit = {},
        finally: () -> Unit = {},
    ) {
        val savedManualSelections = manualSelections.toList()
        executeLazy {
            val blacklistMap = appDb.bookSourceBlacklistDao.getAll()
                .associateBy { it.normalizedUrl }
            allSources.map { source ->
                val localSource = appDb.bookSourceDao.getBookSourcePart(source.bookSourceUrl)
                val status = resolveImportBookSourceStatus(
                    source.lastUpdateTime,
                    localSource?.lastUpdateTime,
                )
                val blacklistEntry = blacklistMap[BookSourceUrlNormalizer.normalize(source.bookSourceUrl)]
                Triple(localSource, status, blacklistEntry)
            }
        }.onSuccess { comparisons ->
            checkSources.clear()
            selectStatus.clear()
            newSourceStatus.clear()
            updateSourceStatus.clear()
            blacklistedStatus.clear()
            blacklistReasons.clear()
            manualSelections.clear()
            comparisons.forEachIndexed { index, (localSource, status, blacklistEntry) ->
                val boundManualSelection = if (preserveManualSelections) {
                    resolveBoundManualSelection(
                        previous = savedManualSelections.getOrNull(index),
                        currentUrl = allSources[index].bookSourceUrl,
                    )
                } else {
                    null
                }
                val isBlacklisted = blacklistEntry != null
                checkSources.add(localSource)
                blacklistedStatus.add(isBlacklisted)
                blacklistReasons.add(
                    blacklistEntry?.let { entry ->
                        entry.detail.ifBlank { entry.reason }.takeIf { it.isNotBlank() }
                    }
                )
                selectStatus.add(
                    canImportSource(index) &&
                        resolveImportSourceSelection(
                            status = status,
                            manualSelection = boundManualSelection?.selected,
                            selectExisting = reimportSourceUrl == allSources[index].bookSourceUrl,
                            isBlacklisted = isBlacklisted,
                        )
                )
                newSourceStatus.add(status.isNew)
                updateSourceStatus.add(status.isUpdate)
                manualSelections.add(boundManualSelection)
            }
            if (blacklistedCount == 0) {
                onlyBlacklisted = false
            }
            successLiveData.value = allSources.size
        }.onError {
            onError()
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onFinally {
            finally()
        }.start()
    }

    fun setSelection(index: Int, selected: Boolean) {
        if (index !in selectStatus.indices || index !in manualSelections.indices || index !in allSources.indices) return
        if (sourceUpdatePending.value == true || !canImportSource(index)) return
        selectStatus[index] = selected
        val normalizedUrl = BookSourceUrlNormalizer.normalize(allSources[index].bookSourceUrl)
        manualSelections[index] = if (normalizedUrl.isNotEmpty()) {
            BoundManualSelection(normalizedUrl = normalizedUrl, selected = selected)
        } else {
            null
        }
    }

    fun updateSource(index: Int, source: BookSource) {
        if (sourceUpdatePending.value == true) return
        sourceUpdatePending.value = true
        executeLazy {
            val rules = appDb.replaceRuleDao.findEnabledBySourceScope()
            val candidate = prepareBookSourceImportCandidate(source, selectedRules(index, rules))
            val activeSource = candidate.source(useSourceReplacement)
            val localSource = appDb.bookSourceDao.getBookSourcePart(activeSource.bookSourceUrl)
            val editedStatus = resolveImportBookSourceStatus(
                activeSource.lastUpdateTime,
                localSource?.lastUpdateTime,
            )
            val blacklistEntry = appDb.bookSourceBlacklistDao.getByNormalizedUrl(
                BookSourceUrlNormalizer.normalize(activeSource.bookSourceUrl)
            )
            listOf(candidate, localSource, editedStatus, blacklistEntry)
        }.onSuccess { result ->
            if (index !in allSources.indices) return@onSuccess
            val candidate = result[0] as BookSourceImportCandidate
            val localSource = result[1] as BookSourcePart?
            val editedStatus = result[2] as ImportBookSourceStatus
            val blacklistEntry = result[3] as io.legado.app.data.entities.BookSourceBlacklist?
            val isBlacklisted = blacklistEntry != null
            sourceCandidates[index] = candidate
            allSources[index] = candidate.source(useSourceReplacement)
            checkSources[index] = localSource
            if (index in blacklistedStatus.indices) {
                blacklistedStatus[index] = isBlacklisted
            }
            if (index in blacklistReasons.indices) {
                blacklistReasons[index] = blacklistEntry?.let { entry ->
                    entry.detail.ifBlank { entry.reason }.takeIf { it.isNotBlank() }
                }
            }
            val boundManualSelection = resolveBoundManualSelection(
                previous = manualSelections.getOrNull(index),
                currentUrl = allSources[index].bookSourceUrl,
            )
            if (index in manualSelections.indices) {
                manualSelections[index] = boundManualSelection
            }
            selectStatus[index] = canImportSource(index) &&
                resolveImportSourceSelection(
                    status = editedStatus,
                    manualSelection = boundManualSelection?.selected,
                    selectExisting = reimportSourceUrl == allSources[index].bookSourceUrl,
                    isBlacklisted = isBlacklisted,
                )
            newSourceStatus[index] = editedStatus.isNew
            updateSourceStatus[index] = editedStatus.isUpdate
            if (blacklistedCount == 0) {
                onlyBlacklisted = false
            }
            successLiveData.value = allSources.size
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onFinally {
            sourceUpdatePending.value = false
        }.start()
    }

    var pendingReplacementDialog: Pair<Boolean, Int>? = null

    fun refreshSourceReplacements(
        index: Int = -1,
        source: BookSource? = null,
        ids: List<Long>? = null,
        openDialog: Boolean? = null,
        automatic: Boolean = automaticSourceReplacement,
    ): Boolean {
        if (sourceUpdatePending.value == true || (index != -1 && index !in sourceCandidates.indices)) return false
        if (automatic && (ids != null || openDialog == true)) return false
        val previousCandidates = sourceCandidates.toList()
        val previousIds = manualRuleIds.toMap()
        val previousMode = automaticSourceReplacement
        automaticSourceReplacement = automatic
        fun restorePreviousState() {
            automaticSourceReplacement = previousMode
            sourceCandidates.clear()
            sourceCandidates.addAll(previousCandidates)
            manualRuleIds.clear()
            manualRuleIds.putAll(previousIds)
            applyCandidateSources()
        }
        if (ids != null) {
            if (index == -1) sourceCandidates.indices.forEach { manualRuleIds[it] = ids }
            else manualRuleIds[index] = ids
        }
        val selectedIds = manualRuleIds.toMap().takeUnless { automatic }
        sourceUpdatePending.value = true
        executeLazy {
            refreshBookSourceImportCandidates(
                previousCandidates,
                index,
                source,
                appDb.replaceRuleDao.findEnabledBySourceScope(),
                selectedIds,
            )
        }.onSuccess { candidates ->
            var comparisonSucceeded = true
            sourceCandidates.clear()
            sourceCandidates.addAll(candidates)
            applyCandidateSources()
            comparisonSource(
                preserveManualSelections = true,
                onError = {
                    comparisonSucceeded = false
                    restorePreviousState()
                },
            ) {
                if (comparisonSucceeded) {
                    AppConfig.importReplaceSource = automatic
                    if (openDialog != null) pendingReplacementDialog = openDialog to index
                }
                sourceUpdatePending.value = false
            }
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
            restorePreviousState()
            sourceUpdatePending.value = false
        }.start()
        return true
    }

    private fun selectedRules(index: Int, rules: List<io.legado.app.data.entities.ReplaceRule>) =
        if (automaticSourceReplacement) rules else rules.filter { it.id in manualRuleIds[index].orEmpty() }

    fun selectedManualRuleIds(index: Int = -1): List<Long> = if (index >= 0) manualRuleIds[index].orEmpty()
        else sourceCandidates.indices.map { manualRuleIds[it].orEmpty().toSet() }
            .reduceOrNull { all, ids -> all.intersect(ids) }?.toList().orEmpty()

    fun effectiveRuleIds(index: Int = -1): List<Long> = if (!useSourceReplacement) emptyList() else
        (if (index >= 0) listOfNotNull(sourceCandidates.getOrNull(index)) else sourceCandidates)
            .flatMap { it.effectiveRuleIds }.distinct()

    fun canImportSource(index: Int): Boolean =
        sourceCandidates.getOrNull(index)?.canImport(useSourceReplacement) != false

    fun originalSourceJson(index: Int): String? =
        sourceCandidates.getOrNull(index)?.originalJson

    fun replacedSourceJson(index: Int): String? =
        sourceCandidates.getOrNull(index)?.replacedJson

    fun sourceReplacementError(index: Int): String? =
        sourceCandidates.getOrNull(index)?.replacementError

}
