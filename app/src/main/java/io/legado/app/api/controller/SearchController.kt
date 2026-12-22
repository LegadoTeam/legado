package io.legado.app.api.controller

import io.legado.app.api.ReturnData
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.config.AppConfig
import io.legado.app.model.webBook.SearchModel
import io.legado.app.ui.book.search.SearchScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 给 Web / AI 用的同步搜索。
 *
 * 复用应用内 [SearchModel]（与网页端 WebSocket 搜索同一套引擎），
 * 只做“等到结束或超时”的封装，不改变原有搜索逻辑。
 */
object SearchController {

    private const val DEFAULT_LIMIT = 100
    private const val DEFAULT_TIMEOUT_SEC = 40
    private const val DEFAULT_THREAD_COUNT = 6
    private const val MAX_TIMEOUT_SEC = 120
    private const val MAX_THREAD_COUNT = 16

    suspend fun search(
        key: String?,
        limit: Int?,
        timeoutSec: Int?,
        threadCount: Int?,
    ): ReturnData {
        val searchKey = key?.trim().orEmpty()
        if (searchKey.isEmpty()) {
            return ReturnData().setErrorMsg("参数 key 不能为空")
        }
        val maxResults = (limit ?: DEFAULT_LIMIT).coerceIn(1, 500)
        val timeout = (timeoutSec ?: DEFAULT_TIMEOUT_SEC).coerceIn(10, MAX_TIMEOUT_SEC)
        val threads = (threadCount ?: DEFAULT_THREAD_COUNT).coerceIn(1, MAX_THREAD_COUNT)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val results = HttpSearchResults(searchKey, maxResults)

        val model = SearchModel(scope, object : SearchModel.CallBack {
            override fun getSearchScope(): SearchScope = SearchScope(AppConfig.searchScope)

            override fun onSearchStart() = Unit

            override fun onSearchProgress(searched: Int, total: Int) = Unit

            override fun onSearchSuccess(searchBooks: List<SearchBook>) {
                results.publish(searchBooks)
            }

            override fun onSearchFinish(isEmpty: Boolean, hasMore: Boolean) {
                results.finish()
            }

            override fun onSearchCancel(exception: Throwable?) {
                results.finish(exception)
            }
        }, threadCountOverride = threads)

        return try {
            model.search(System.currentTimeMillis(), searchKey)
            results.await(timeout * 1000L)
        } finally {
            model.close()
            scope.cancel()
        }
    }
}

internal class HttpSearchResults(private val key: String, private val limit: Int) {
    private class Snapshot(val total: Int, val books: List<SearchBook>)

    private val finished = CompletableDeferred<ReturnData>()

    @Volatile
    private var latest = Snapshot(0, emptyList())

    fun publish(searchBooks: List<SearchBook>) {
        // 每次回调都是合并后的完整排序。复制完再整体替换，超时仍可读取上一批。
        latest = Snapshot(searchBooks.size, searchBooks.take(limit))
    }

    fun finish(reason: Throwable? = null) {
        finished.complete(response(timedOut = false, reason = reason))
    }

    suspend fun await(timeoutMillis: Long): ReturnData =
        withTimeoutOrNull(timeoutMillis) { finished.await() } ?: response(timedOut = true)

    private fun response(timedOut: Boolean, reason: Throwable? = null): ReturnData {
        val snapshot = latest
        if (snapshot.total == 0 && reason != null) {
            return ReturnData().setErrorMsg(reason.localizedMessage ?: "搜索失败")
        }
        return ReturnData().setData(
            mapOf(
                "key" to key,
                "total" to snapshot.total,
                "returned" to snapshot.books.size,
                "timedOut" to timedOut,
                "books" to snapshot.books,
            )
        )
    }
}
