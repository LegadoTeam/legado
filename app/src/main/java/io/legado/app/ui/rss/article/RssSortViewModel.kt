package io.legado.app.ui.rss.article

import android.app.Application
import android.content.Intent
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.RssReadRecord
import io.legado.app.data.entities.RssSource
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.source.removeSortCache
import kotlinx.coroutines.CompletableDeferred


class RssSortViewModel(application: Application) : BaseViewModel(application) {
    var url: String? = null
    var sortUrl: String? = null
    var rssSource: RssSource? = null
    var order = System.currentTimeMillis()
    val articleStyle get() = rssSource?.articleStyle
    var searchKey: String? = null
    var sourceName: String? = null
    private var initJob: Coroutine<*>? = null
    internal val sourceReady = CompletableDeferred<Unit>()

    fun initData(intent: Intent, onLoaded: () -> Unit) {
        initJob?.cancel()
        val sourceUrl = intent.getStringExtra("sourceUrl") ?: return
        initJob = execute {
            appDb.rssSourceDao.getByKey(sourceUrl) ?: RssSource(sourceUrl = sourceUrl)
        }.onSuccess { source ->
            initJob = null
            url = sourceUrl
            rssSource = source
            sourceName = source.sourceName
            sortUrl = intent.getStringExtra("sortUrl")
            searchKey = intent.getStringExtra("key")?.trim()
                ?.takeIf { it.isNotEmpty() && !source.searchUrl.isNullOrBlank() }
            sourceReady.complete(Unit)
            onLoaded()
        }.onError {
            initJob = null
            AppLog.put("加载订阅源失败", it, true)
        }
    }

    fun switchLayout() {
        rssSource?.let {
            if (it.articleStyle < 4) {
                it.articleStyle += 1
            } else {
                it.articleStyle = 0
            }
            execute {
                appDb.rssSourceDao.update(it)
            }
        }
    }

    fun clearArticles() {
        execute {
            url?.let {
                appDb.rssArticleDao.delete(it)
            }
            order = System.currentTimeMillis()
        }.onSuccess {

        }
    }

    fun clearSortCache(onFinally: () -> Unit) {
        execute {
            rssSource?.removeSortCache()
        }.onFinally {
            onFinally.invoke()
        }
    }

    fun getRecords(origin: String? = null): List<RssReadRecord> {
        origin?.let {
            return appDb.rssReadRecordDao.getRecordsByOrigin(it)
        }
        return appDb.rssReadRecordDao.getRecords()
    }

    fun countRecords(origin: String? = null) : Int {
        origin?.let {
            return appDb.rssReadRecordDao.countRecordsByOrigin(it)
        }
        return appDb.rssReadRecordDao.countRecords
    }

    fun deleteAllRecord(origin: String? = null) {
        execute {
            origin?.let {
                appDb.rssReadRecordDao.deleteRecordsByOrigin(it)
                return@execute
            }
            appDb.rssReadRecordDao.deleteAllRecord()
        }
    }

}
