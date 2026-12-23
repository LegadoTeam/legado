package io.legado.app.ui.rss.article

import android.app.Application
import android.os.Bundle
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.RssArticle
import io.legado.app.data.entities.RssSource
import io.legado.app.help.config.AppConfig
import io.legado.app.model.rss.Rss
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map


internal sealed interface RssArticlesLoadResult {
    val requestId: Long

    data class Success(
        override val requestId: Long,
        val hasMore: Boolean,
    ) : RssArticlesLoadResult
    data class Error(
        override val requestId: Long,
        val message: String,
        val retryTarget: RssRetryTarget,
    ) : RssArticlesLoadResult
}

class RssArticlesViewModel(application: Application) : BaseViewModel(application) {
    internal val loadResultLiveData = MutableLiveData<RssArticlesLoadResult>()
    private val paginationState = RssPaginationState()
    // 每个搜索词对应独立的 Fragment 和 ViewModel，不与同名分类共用文章表。
    private val searchArticles = MutableStateFlow<List<RssArticle>>(emptyList())
    val isLoading: Boolean
        get() = paginationState.isLoading
    var order = System.currentTimeMillis()
    var sortName: String = ""
    var sortUrl: String = ""
    var searchKey: String? = null
        private set
    val page: Int
        get() = paginationState.page

    internal fun isLatestResult(result: RssArticlesLoadResult): Boolean {
        return paginationState.isLatestResult(result.requestId)
    }

    fun init(bundle: Bundle?) {
        bundle?.let {
            sortName = it.getString("sortName") ?: ""
            sortUrl = it.getString("sortUrl") ?: ""
            searchKey = it.getString("searchKey")
        }
    }

    fun articles(origin: String): Flow<List<RssArticle>> {
        if (!AppConfig.enableRssReadRecord) {
            // 未开启已读记录时不展示已读变灰：不读取历史已读记录，标题保持正文色。
            return if (searchKey == null) appDb.rssArticleDao.flowByOriginSort(origin, sortName)
                .map { list -> list.map { it.copy(read = false) } }
            else searchArticles.map { list -> list.map { it.copy(read = false) } }
        }
        if (searchKey == null) return appDb.rssArticleDao.flowByOriginSort(origin, sortName)
        // 与普通分类的 LEFT JOIN 一致，历史记录以链接为主键，跨源共享已读状态。
        return searchArticles.combine(appDb.invalidationTracker.createFlow("rssReadRecords")) { items, _ ->
            val read = hashSetOf<String>()
            items.map { it.link }.chunked(900).forEach { links ->
                read.addAll(appDb.rssReadRecordDao.getReadLinks(links))
            }
            items.map { item ->
                val isRead = item.link in read
                if (item.read == isRead) item else item.copy(read = isRead)
            }
        }
    }

    fun loadArticles(rssSource: RssSource): Boolean {
        val request = when (val action = paginationState.startRefresh()) {
            RssRefreshAction.InProgress -> return false
            is RssRefreshAction.Request -> action
        }
        order = System.currentTimeMillis()
        if (searchKey != null) searchArticles.value = emptyList()
        Rss.getArticles(
            viewModelScope,
            sortName,
            sortUrl,
            rssSource,
            request.page,
            searchKey
        ).onSuccess(IO) {
            if (!paginationState.isActive(request)) return@onSuccess
            val articles = it.first
            if (searchKey != null) {
                searchArticles.value = articles.distinct()
            } else {
                articles.forEach { rssArticle ->
                    rssArticle.order = order--
                }
                appDb.rssArticleDao.insert(*articles.toTypedArray())
                if (!rssSource.ruleNextPage.isNullOrEmpty()) {
                    appDb.rssArticleDao.clearOld(rssSource.sourceUrl, sortName, order)
                }
            }
            val hasMore = articles.isNotEmpty() && !it.second.isNullOrBlank()
            val nextUrl = it.second.takeIf { searchKey == null || hasMore }
            if (!paginationState.completeRefresh(request, nextUrl)) return@onSuccess
            loadResultLiveData.postValue(
                RssArticlesLoadResult.Success(request.requestId, hasMore)
            )
        }.onError {
            if (!paginationState.failRefresh(request)) return@onError
            loadResultLiveData.postValue(
                RssArticlesLoadResult.Error(
                    request.requestId,
                    it.stackTraceStr,
                    RssRetryTarget.Refresh
                )
            )
            AppLog.put("rss获取内容失败", it)
        }
        return true
    }

    fun loadMore(rssSource: RssSource): Boolean {
        val request = when (val action = paginationState.startNextPage()) {
            RssNextPageAction.InProgress -> return false
            is RssNextPageAction.NoMore -> {
                loadResultLiveData.postValue(
                    RssArticlesLoadResult.Success(action.resultId, false)
                )
                return true
            }
            is RssNextPageAction.Request -> action
        }
        Rss.getArticles(
            viewModelScope,
            sortName,
            request.url,
            rssSource,
            request.page,
            searchKey
        ).onSuccess(IO) {
            if (!paginationState.isActive(request)) return@onSuccess
            val addedArticles = loadMoreSuccess(it.first)
            val hasMore = addedArticles && !it.second.isNullOrBlank()
            val nextUrl = it.second.takeIf { searchKey == null || hasMore }
            if (!paginationState.completeNextPage(request, nextUrl)) return@onSuccess
            loadResultLiveData.postValue(
                RssArticlesLoadResult.Success(request.requestId, hasMore)
            )
        }.onError {
            if (!paginationState.failNextPage(request)) return@onError
            loadResultLiveData.postValue(
                RssArticlesLoadResult.Error(
                    request.requestId,
                    it.stackTraceStr,
                    RssRetryTarget.NextPage
                )
            )
            AppLog.put("rss获取内容失败", it)
        }
        return true
    }

    private fun loadMoreSuccess(articles: MutableList<RssArticle>): Boolean {
        if (articles.isEmpty()) {
            return false
        }
        if (searchKey != null) {
            val current = searchArticles.value
            val merged = (current + articles).distinct()
            searchArticles.value = merged
            return merged.size > current.size
        }
        val firstArticle = articles.first()
        val dbFirstArticle =
            appDb.rssArticleDao.get(firstArticle.origin, firstArticle.link, firstArticle.sort)
        val lastArticle = articles.last()
        val dbLastArticle =
            appDb.rssArticleDao.get(lastArticle.origin, lastArticle.link, firstArticle.sort)
        if (dbFirstArticle != null && dbLastArticle != null) {
            return false
        }
        articles.forEach {
            it.order = order--
        }
        appDb.rssArticleDao.append(*articles.toTypedArray())
        return true
    }

}
