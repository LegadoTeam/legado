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
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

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
        val finished = CompletableDeferred<Unit>()
        val books = Collections.synchronizedList(mutableListOf<SearchBook>())
        val cancelReason = AtomicReference<Throwable?>(null)

        val model = SearchModel(scope, object : SearchModel.CallBack {
            override fun getSearchScope(): SearchScope = SearchScope(AppConfig.searchScope)

            override fun onSearchStart() = Unit

            override fun onSearchProgress(searched: Int, total: Int) = Unit

            override fun onSearchSuccess(searchBooks: List<SearchBook>) {
                books.clear()
                books.addAll(searchBooks)
            }

            override fun onSearchFinish(isEmpty: Boolean, hasMore: Boolean) {
                finished.complete(Unit)
            }

            override fun onSearchCancel(exception: Throwable?) {
                cancelReason.set(exception)
                finished.complete(Unit)
            }
        }, threadCountOverride = threads)

        return try {
            model.search(System.currentTimeMillis(), searchKey)
            val completed = withTimeoutOrNull(timeout * 1000L) { finished.await() } != null
            val snapshot = synchronized(books) { books.toList() }
            val reason = cancelReason.get()
            if (snapshot.isEmpty() && reason != null) {
                ReturnData().setErrorMsg(reason.localizedMessage ?: "搜索失败")
            } else {
                ReturnData().setData(
                    mapOf(
                        "key" to searchKey,
                        "total" to snapshot.size,
                        "returned" to minOf(snapshot.size, maxResults),
                        "timedOut" to !completed,
                        "books" to snapshot.take(maxResults),
                    )
                )
            }
        } finally {
            model.close()
            scope.cancel()
        }
    }
}
