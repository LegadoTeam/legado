package io.legado.app.help.source

import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.SourceType
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.RssSource
import java.util.concurrent.Callable
import io.legado.app.help.AppCacheManager
import io.legado.app.help.config.SourceConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.model.AudioPlay
import io.legado.app.model.ReadBook
import io.legado.app.model.ReadManga
import io.legado.app.model.VideoPlay
import io.legado.app.service.VideoPlayService
import io.legado.app.ui.video.VideoPlayerActivity
import io.legado.app.utils.EncoderUtils
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.splitNotBlank
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import splitties.init.appCtx

object SourceHelp {

    private val list18Plus by lazy {
        try {
            return@lazy String(appCtx.assets.open("18PlusList.txt").readBytes())
                .splitNotBlank("\n").map {
                    EncoderUtils.base64Decode(it)
                }.toHashSet()
        } catch (_: Exception) {
            return@lazy emptySet()
        }
    }

    fun getSource(key: String?): BaseSource? {
        key ?: return null
        if (ReadBook.bookSource?.bookSourceUrl == key) {
            return ReadBook.bookSource
        } else if (AudioPlay.bookSource?.bookSourceUrl == key) {
            return AudioPlay.bookSource
        } else if (ReadManga.bookSource?.bookSourceUrl == key) {
            return ReadManga.bookSource
        } else if (VideoPlay.source?.getKey() == key) {
            return VideoPlay.source
        }
        return appDb.bookSourceDao.getBookSource(key)
            ?: appDb.rssSourceDao.getByKey(key)
    }

    fun getSource(key: String?, @SourceType.Type type: Int): BaseSource? {
        key ?: return null
        return when (type) {
            SourceType.book -> appDb.bookSourceDao.getBookSource(key)
            SourceType.rss -> appDb.rssSourceDao.getByKey(key)
            else -> null
        }
    }

    fun deleteSource(key: String, @SourceType.Type type: Int) {
        when (type) {
            SourceType.book -> deleteBookSource(key)
            SourceType.rss -> deleteRssSource(key)
        }
    }

    fun deleteBookSourceParts(sources: List<BookSourcePart>) {
        deleteBookSourceKeys(sources.map { it.bookSourceUrl })
    }

    /**
     * 在同一数据库事务中校验当前 `sourceRevision`、文本书源类型以及受影响聚类的保留源状态后，
     * 仅禁用符合条件的书源；若目标已变更/转为非文本，或所属分组的保留源已停用/变更/删除/转为非文本，
     * 则跳过对应目标或分组，避免旧过滤结果误禁非文本源或清空整组最后可用源。
     */
    fun disableBookSourcesIfRevisionMatches(
        targets: List<BookSourceRevisionTarget>,
        db: AppDatabase = appDb,
        clusterGuards: List<BookSourceClusterRetentionGuard> = emptyList(),
    ): RevisionCheckedBatchResult {
        return executeRevisionCheckedDisableCore(
            targets = targets,
            clusterGuards = clusterGuards,
            runInTransaction = { block -> db.runInTransaction(Callable { block() }) },
            getCurrentSource = { url ->
                db.bookSourceDao.getBookSourcePart(url)?.let { part ->
                    LiveBookSourceSnapshot(
                        bookSourceUrl = part.bookSourceUrl,
                        enabled = part.enabled,
                        bookSourceType = part.bookSourceType,
                        sourceRevision = part.sourceRevision,
                    )
                }
            },
            disableSource = { url -> db.bookSourceDao.enable(url, false) },
        )
    }

    /**
     * 在同一数据库只读事务中读取指定书源 URL 的实时状态快照（存在性、启用态、书源类型与修订号）。
     */
    fun loadLiveBookSourceSnapshots(
        urls: Collection<String>,
        db: AppDatabase = appDb,
    ): Map<String, LiveBookSourceSnapshot> {
        val uniqueUrls = urls.asSequence().filter { it.isNotEmpty() }.distinct().toList()
        if (uniqueUrls.isEmpty()) return emptyMap()
        return db.runInTransaction(Callable {
            val result = LinkedHashMap<String, LiveBookSourceSnapshot>(uniqueUrls.size * 4 / 3 + 1)
            for (url in uniqueUrls) {
                val part = db.bookSourceDao.getBookSourcePart(url) ?: continue
                result[url] = LiveBookSourceSnapshot(
                    bookSourceUrl = part.bookSourceUrl,
                    enabled = part.enabled,
                    bookSourceType = part.bookSourceType,
                    sourceRevision = part.sourceRevision,
                )
            }
            result
        })
    }

    fun deleteBookSources(sources: List<BookSource>) {
        deleteBookSourceKeys(sources.map { it.bookSourceUrl })
    }

    /**
     * 覆盖式导入：清空旧书源与写入新书源在同一事务内完成，
     * 并像普通删除一样清理旧源的全局状态、源变量和源配置。
     */
    fun replaceBookSources(sources: List<BookSource>) {
        val oldKeys = appDb.bookSourceDao.all.map { it.bookSourceUrl }.distinct()
        appDb.runInTransaction {
            oldKeys.forEach(::deleteBookSourceInternal)
            sources.forEach { appDb.bookSourceDao.insert(it) }
        }
        SourceConfig.removeSources(oldKeys)
        AppCacheManager.clearSourceVariables()
    }

    private fun deleteBookSourceKeys(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val sourceKeys = keys.distinct()
        appDb.runInTransaction {
            sourceKeys.forEach(::deleteBookSourceInternal)
        }
        SourceConfig.removeSources(sourceKeys)
        AppCacheManager.clearSourceVariables()
    }

    private fun deleteBookSourceInternal(key: String) {
        clearSharedGlobalStateBySourceKey(BookSource::class.java, key)
        appDb.bookSourceDao.delete(key)
        appDb.cacheDao.deleteSourceVariables(key)
    }

    fun deleteBookSource(key: String) {
        deleteBookSourceKeys(listOf(key))
    }

    fun deleteRssSources(sources: List<RssSource>) {
        appDb.runInTransaction {
            sources.forEach {
                deleteRssSourceInternal(it.sourceUrl)
            }
        }
        AppCacheManager.clearSourceVariables()
    }

    private fun deleteRssSourceInternal(key: String) {
        clearSharedGlobalStateBySourceKey(RssSource::class.java, key)
        appDb.rssSourceDao.delete(key)
        appDb.rssArticleDao.delete(key)
        appDb.cacheDao.deleteSourceVariables(key)
    }

    fun deleteRssSource(key: String) {
        deleteRssSourceInternal(key)
        AppCacheManager.clearSourceVariables()
    }

    fun enableSource(key: String, @SourceType.Type type: Int, enable: Boolean) {
        when (type) {
            SourceType.book -> appDb.bookSourceDao.enable(key, enable)
            SourceType.rss -> appDb.rssSourceDao.enable(key, enable)
        }
    }

    fun insertRssSource(vararg rssSources: RssSource) {
        val rssSourcesGroup = rssSources.groupBy {
            is18Plus(it.sourceUrl)
        }
        rssSourcesGroup[true]?.forEach {
            appCtx.toastOnUi("${it.sourceName}是18+网址,禁止导入.")
        }
        rssSourcesGroup[false]?.let {
            appDb.rssSourceDao.insert(*it.toTypedArray())
        }
    }

    fun insertBookSource(vararg bookSources: BookSource) {
        insertBookSourceReturningInserted(bookSources.toList())
    }

    fun insertBookSourceReturningInserted(bookSources: Collection<BookSource>): List<BookSource> {
        if (bookSources.isEmpty()) return emptyList()
        val bookSourcesGroup = bookSources.groupBy {
            is18Plus(it.bookSourceUrl)
        }
        bookSourcesGroup[true]?.forEach {
            appCtx.toastOnUi("${it.bookSourceName}是18+网址,禁止导入.")
        }
        val inserted = bookSourcesGroup[false].orEmpty()
        if (inserted.isNotEmpty()) {
            appDb.bookSourceDao.insert(*inserted.toTypedArray())
        }
        Coroutine.async {
            adjustSortNumber()
        }
        return inserted
    }

    private fun is18Plus(url: String?): Boolean {
        if (list18Plus.isEmpty()) {
            return false
        }
        url ?: return false
        val baseUrl = NetworkUtils.getBaseUrl(url) ?: return false
        kotlin.runCatching {
            val host = baseUrl.split("//", ".").let {
                if (it.size > 2) "${it[it.lastIndex - 1]}.${it.last()}" else return false
            }
            return list18Plus.contains(host)
        }
        return false
    }

    /**
     * 调整排序序号
     */
    fun adjustSortNumber() {
        if (
            appDb.bookSourceDao.maxOrder > 99999
            || appDb.bookSourceDao.minOrder < -99999
            || appDb.bookSourceDao.hasDuplicateOrder
        ) {
            val sources = appDb.bookSourceDao.allPart
            sources.forEachIndexed { index, bookSource ->
                bookSource.customOrder = index
            }
            appDb.bookSourceDao.upOrder(sources)
        }
    }

    fun openVideoPlayer(source: BaseSource?, url: String, title: String, isFloat: Boolean) {
        if (isFloat) {
            val intent = Intent(appCtx, VideoPlayService::class.java).apply {
                putExtra("videoUrl", url)
                putExtra("videoTitle", title)
                putExtra("sourceKey", source?.getKey())
                putExtra("sourceType", source?.getSourceType())
            }
            ContextCompat.startForegroundService(appCtx, intent)
        } else {
            appCtx.startActivity<VideoPlayerActivity> {
                putExtra("forceNormalPlayer", true)
                putExtra("videoUrl", url)
                putExtra("videoTitle", title)
                putExtra("sourceKey", source?.getKey())
                putExtra("sourceType", source?.getSourceType())
            }
        }
    }

}

data class BookSourceRevisionTarget(
    val bookSourceUrl: String,
    val expectedRevision: String,
)

data class BookSourceClusterRetentionGuard(
    val clusterId: Int,
    val guardedTargetUrls: Set<String>,
    val retainedSources: List<BookSourceRevisionTarget>,
)

data class LiveBookSourceSnapshot(
    val bookSourceUrl: String,
    val enabled: Boolean,
    val bookSourceType: Int,
    val sourceRevision: String,
) {
    fun isValidTextRevision(expectedRevision: String): Boolean {
        return bookSourceType == BookSourceType.default &&
            expectedRevision.isNotBlank() &&
            sourceRevision.isNotBlank() &&
            sourceRevision == expectedRevision
    }

    fun isUsableRetainedTextSource(expectedRevision: String): Boolean {
        return enabled && isValidTextRevision(expectedRevision)
    }
}

data class RevisionCheckedBatchResult(
    val succeededUrls: Set<String> = emptySet(),
    val skippedInvalidRevisionUrls: Set<String> = emptySet(),
    val skippedChangedUrls: Set<String> = emptySet(),
    val skippedMissingUrls: Set<String> = emptySet(),
    val skippedNonTextUrls: Set<String> = emptySet(),
    val skippedRetainedChangedUrls: Set<String> = emptySet(),
    val skippedPreviewExcludedUrls: Set<String> = emptySet(),
) {
    val succeededCount: Int get() = succeededUrls.size
    val skippedUrls: Set<String>
        get() = skippedInvalidRevisionUrls +
            skippedChangedUrls +
            skippedMissingUrls +
            skippedNonTextUrls +
            skippedRetainedChangedUrls +
            skippedPreviewExcludedUrls
    val skippedCount: Int
        get() = skippedUrls.size
}

internal fun executeRevisionCheckedDisableCore(
    targets: List<BookSourceRevisionTarget>,
    runInTransaction: (() -> RevisionCheckedBatchResult) -> RevisionCheckedBatchResult,
    getCurrentSource: (url: String) -> LiveBookSourceSnapshot?,
    disableSource: (url: String) -> Unit,
    clusterGuards: List<BookSourceClusterRetentionGuard> = emptyList(),
): RevisionCheckedBatchResult {
    if (targets.isEmpty()) return RevisionCheckedBatchResult()
    val uniqueTargets = LinkedHashMap<String, BookSourceRevisionTarget>(targets.size)
    for (target in targets) {
        if (target.bookSourceUrl.isNotEmpty() && target.bookSourceUrl !in uniqueTargets) {
            uniqueTargets[target.bookSourceUrl] = target
        }
    }
    if (uniqueTargets.isEmpty()) return RevisionCheckedBatchResult()

    return runInTransaction {
        val succeeded = LinkedHashSet<String>()
        val skippedInvalid = LinkedHashSet<String>()
        val skippedChanged = LinkedHashSet<String>()
        val skippedMissing = LinkedHashSet<String>()
        val skippedNonText = LinkedHashSet<String>()
        val skippedRetainedChanged = LinkedHashSet<String>()

        // 先在事务内统一校验受影响通过聚类的保留源是否仍存在、启用、为文本源且版本未变
        val blockedByRetainedChange = HashSet<String>()
        for (guard in clusterGuards) {
            if (guard.guardedTargetUrls.isEmpty() || guard.retainedSources.isEmpty()) continue
            val allRetainedValid = guard.retainedSources.all { retained ->
                if (retained.bookSourceUrl in uniqueTargets) return@all false
                val currentRetained = getCurrentSource(retained.bookSourceUrl) ?: return@all false
                currentRetained.isUsableRetainedTextSource(retained.expectedRevision)
            }
            if (!allRetainedValid) {
                blockedByRetainedChange.addAll(guard.guardedTargetUrls)
            }
        }

        for ((url, target) in uniqueTargets) {
            if (target.expectedRevision.isBlank()) {
                skippedInvalid.add(url)
                continue
            }
            val current = getCurrentSource(url)
            if (current == null) {
                skippedMissing.add(url)
                continue
            }
            if (current.bookSourceType != BookSourceType.default) {
                skippedNonText.add(url)
                continue
            }
            if (current.sourceRevision.isBlank()) {
                skippedInvalid.add(url)
                continue
            }
            if (current.sourceRevision != target.expectedRevision) {
                skippedChanged.add(url)
                continue
            }
            if (url in blockedByRetainedChange) {
                skippedRetainedChanged.add(url)
                continue
            }
            disableSource(url)
            succeeded.add(url)
        }

        RevisionCheckedBatchResult(
            succeededUrls = succeeded,
            skippedInvalidRevisionUrls = skippedInvalid,
            skippedChangedUrls = skippedChanged,
            skippedMissingUrls = skippedMissing,
            skippedNonTextUrls = skippedNonText,
            skippedRetainedChangedUrls = skippedRetainedChanged,
        )
    }
}
