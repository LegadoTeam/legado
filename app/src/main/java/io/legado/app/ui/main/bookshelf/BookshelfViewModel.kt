package io.legado.app.ui.main.bookshelf

import android.app.Application
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.replaceBookAfterSourceChange
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.book.savePreservingCustomCoverUrl
import io.legado.app.help.book.update
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.toastOnUi
import java.io.File

class BookshelfViewModel(application: Application) : BaseViewModel(application) {
    val addBookProgressLiveData = MutableLiveData(-1)
    var addBookJob: Coroutine<*>? = null

    fun addBookByUrl(bookUrls: String, groupId: Long) {
        var successCount = 0
        addBookJob = execute {
            val hasBookUrlPattern: List<BookSourcePart> by lazy {
                appDb.bookSourceDao.hasBookUrlPattern
            }
            val urls = bookUrls.split("\n")
            for (url in urls) {
                val bookUrl = url.trim()
                if (bookUrl.isEmpty()) continue
                val existedBook = appDb.bookDao.getBook(bookUrl)
                if (existedBook != null) {
                    val mergedGroup = mergeBookGroupForUrlAdd(existedBook.group, groupId)
                    if (mergedGroup != existedBook.group) {
                        existedBook.group = mergedGroup
                        existedBook.update()
                    }
                    successCount++
                    continue
                }
                val baseUrl = NetworkUtils.getBaseUrl(bookUrl) ?: continue
                var source: BookSource? = null
                val urlMatcher = AnalyzeUrl.paramPattern.matcher(bookUrl)
                if (urlMatcher.find()) { //指定书源
                    val origin = GSON.fromJsonObject<AnalyzeUrl.UrlOption>(
                        bookUrl.substring(urlMatcher.end())
                    ).getOrNull()?.getOrigin()
                    try {
                        origin?.let {
                            appDb.bookSourceDao.getBookSource(it)?.let { bs ->
                                if (bookUrl.matches(bs.bookUrlPattern!!.toRegex())) {
                                    source = bs
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                if (source == null) { //根据域名找书源
                    source = appDb.bookSourceDao.getBookSourceAddBook(baseUrl)
                }
                if (source == null) {
                    for (bookSource in hasBookUrlPattern) { //在所有启用的书源中查找
                        try {
                            val bs = bookSource.getBookSource()!!
                            if (bookUrl.matches(bs.bookUrlPattern!!.toRegex())) {
                                source = bs
                                break
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                val bookSource = source ?: continue
                val book = Book(
                    bookUrl = bookUrl,
                    origin = bookSource.bookSourceUrl,
                    originName = bookSource.bookSourceName
                )
                kotlin.runCatching {
                    WebBook.getBookInfoAwait(bookSource, book)
                }.onSuccess {
                    val dbBook = appDb.bookDao.getBook(it.name, it.author)
                    if (dbBook != null) {
                        val toc = WebBook.getChapterListAwait(bookSource, it).getOrThrow()
                        val migratedBook = migrateBookForUrlAdd(dbBook, it, toc, groupId)
                        replaceBookAfterSourceChange(dbBook, migratedBook, toc, clearActiveReader = false)
                    } else {
                        it.group = mergeBookGroupForUrlAdd(it.group, groupId)
                        it.order = appDb.bookDao.minOrder - 1
                        it.savePreservingCustomCoverUrl()
                    }
                    successCount++
                    addBookProgressLiveData.postValue(successCount)
                }
            }
        }.onSuccess {
            if (successCount > 0) {
                context.toastOnUi(R.string.success)
            } else {
                context.toastOnUi("添加网址失败")
            }
        }.onError {
            AppLog.put("添加网址出错\n${it.localizedMessage}", it, true)
        }.onFinally {
            addBookProgressLiveData.postValue(-1)
        }
    }

    fun exportBookshelf(books: List<Book>?, success: (file: File) -> Unit) {
        execute {
            writeBookListJson(context, books.orEmpty())
        }.onSuccess {
            success(it)
        }.onError {
            context.toastOnUi("导出书籍出错\n${it.localizedMessage}")
        }
    }

    internal data class BookListPreview(val items: List<BookListItem>, val groupId: Long)

    internal val bookListPreviewLive = MutableLiveData(BookListPreview(emptyList(), 0))

    internal fun consumeBookListPreview() {
        bookListPreviewLive.value = BookListPreview(emptyList(), 0)
    }

    fun importBookshelf(str: String, groupId: Long) {
        execute {
            loadBookList(str)
        }.onError {
            AppLog.put("导入书单失败\n${it.localizedMessage}", it, true)
            context.toastOnUi(it.localizedMessage ?: "ERROR")
        }.onSuccess {
            if (it.isEmpty()) {
                context.toastOnUi(R.string.import_book_list_empty)
            } else {
                bookListPreviewLive.postValue(BookListPreview(it, groupId.coerceAtLeast(0)))
            }
        }
    }

}

/** 支持网络链接或书单 JSON 文本，统一解析为待勾选的书籍列表。 */
internal suspend fun loadBookList(str: String): List<BookListItem> {
    val text = str.trim()
    val json = when {
        text.isAbsUrl() -> okHttpClient.newCallResponseBody {
            url(text)
        }.decompressed().text()
        else -> text
    }
    return parseBookList(json)
}
