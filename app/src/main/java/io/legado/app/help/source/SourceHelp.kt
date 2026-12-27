package io.legado.app.help.source

import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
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
     * 在同一数据库事务中校验当前 `sourceRevision` 后仅禁用匹配版本的书源，
     * 避免旧过滤结果误操作已被替换或删除的同 URL 书源。
     */
    fun disableBookSourcesIfRevisionMatches(
        targets: List<BookSourceRevisionTarget>,
        db: AppDatabase = appDb,
    ): RevisionCheckedBatchResult {
        return executeRevisionCheckedDisableCore(
            targets = targets,
            runInTransaction = { block -> db.runInTransaction(Callable { block() }) },
            getCurrentRevision = { url -> db.bookSourceDao.getBookSourcePart(url)?.sourceRevision },
            disableSource = { url -> db.bookSourceDao.enable(url, false) },
        )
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

data class RevisionCheckedBatchResult(
    val succeededUrls: Set<String> = emptySet(),
    val skippedInvalidRevisionUrls: Set<String> = emptySet(),
    val skippedChangedUrls: Set<String> = emptySet(),
    val skippedMissingUrls: Set<String> = emptySet(),
) {
    val succeededCount: Int get() = succeededUrls.size
    val skippedUrls: Set<String>
        get() = skippedInvalidRevisionUrls + skippedChangedUrls + skippedMissingUrls
    val skippedCount: Int
        get() = skippedInvalidRevisionUrls.size + skippedChangedUrls.size + skippedMissingUrls.size
}

internal fun executeRevisionCheckedDisableCore(
    targets: List<BookSourceRevisionTarget>,
    runInTransaction: (() -> RevisionCheckedBatchResult) -> RevisionCheckedBatchResult,
    getCurrentRevision: (url: String) -> String?,
    disableSource: (url: String) -> Unit,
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

        for ((url, target) in uniqueTargets) {
            if (target.expectedRevision.isBlank()) {
                skippedInvalid.add(url)
                continue
            }
            val currentRevision = getCurrentRevision(url)
            if (currentRevision == null) {
                skippedMissing.add(url)
                continue
            }
            if (currentRevision.isBlank()) {
                skippedInvalid.add(url)
                continue
            }
            if (currentRevision != target.expectedRevision) {
                skippedChanged.add(url)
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
        )
    }
}
