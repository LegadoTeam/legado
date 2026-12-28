package io.legado.app.ui.book.toc


import android.app.Application
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.update
import io.legado.app.help.book.isPdf
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.normalizeExportFileName
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.globalExecutor
import io.legado.app.model.AudioPlay
import io.legado.app.model.ReadBook
import io.legado.app.model.ReadManga
import io.legado.app.model.VideoPlay
import io.legado.app.model.localBook.LocalBook
import io.legado.app.utils.FileDoc
import io.legado.app.utils.GSON
import io.legado.app.utils.createFileIfNotExist
import io.legado.app.utils.openOutputStream
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.writeText

class TocViewModel(application: Application) : BaseViewModel(application) {
    var bookUrl: String = ""
    var bookData = MutableLiveData<Book>()
    var chapterListCallBack: ChapterListCallBack? = null
    var bookMarkCallBack: BookmarkCallBack? = null
    var highlightCallBack: HighlightCallBack? = null
    var searchKey: String? = null

    fun initBook(bookUrl: String) {
        this.bookUrl = bookUrl
        execute {
            appDb.bookDao.getBook(bookUrl)?.let {
                bookData.postValue(it)
            }
        }
    }

    fun upBookTocRule(book: Book, complete: (Throwable?) -> Unit) {
        execute {
            book.update()
            LocalBook.getChapterList(book).let {
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookChapterDao.insert(*it.toTypedArray())
                book.update()
                ReadBook.onChapterListUpdated(book)
                bookData.postValue(book)
            }
        }.onSuccess {
            complete.invoke(null)
        }.onError {
            complete.invoke(it)
        }
    }

    fun reverseToc(success: (book: Book) -> Unit) {
        execute {
            bookData.value?.apply {
                if (isPdf || isEpub) {
                    setReverseToc(!getReverseToc())
                    listOf(ReadBook.book, ReadManga.book, AudioPlay.book, VideoPlay.book)
                        .filter { it?.bookUrl == bookUrl }
                        .forEach { it?.setReverseToc(getReverseToc()) }
                    appDb.bookDao.updateReverseToc(bookUrl, getReverseToc())
                    return@apply
                }
                // Keep source parsing and index-based reading/cache identities unchanged.
                setReverseTocDisplay(!getReverseTocDisplay())
                listOf(ReadBook.book, ReadManga.book, AudioPlay.book, VideoPlay.book)
                    .filter { it?.bookUrl == bookUrl }
                    .forEach { it?.setReverseTocDisplay(getReverseTocDisplay()) }
                appDb.bookDao.updateReverseTocDisplay(bookUrl, getReverseTocDisplay())
            }
        }.onSuccess {
            it?.let(success)
        }
    }

    fun setTocExpanded(expanded: Boolean) {
        val book = bookData.value ?: return
        book.setTocExpanded(expanded)
        updateActiveReaderBooks(book.bookUrl, expanded)
        chapterListCallBack?.upChapterList(
            searchKey,
            resetCollapse = true,
            replaceAll = true,
        )
        globalExecutor.execute {
            runCatching {
                appDb.bookDao.updateTocExpanded(book.bookUrl, expanded)
            }.onFailure {
                AppLog.put("保存目录展开设置失败\n${it.localizedMessage}", it)
            }
        }
    }

    private fun updateActiveReaderBooks(bookUrl: String, expanded: Boolean) {
        listOf(ReadBook.book, ReadManga.book, AudioPlay.book, VideoPlay.book)
            .filter { it?.bookUrl == bookUrl }
            .forEach { it?.setTocExpanded(expanded) }
    }

    fun startChapterListSearch(newText: String?) {
        chapterListCallBack?.upChapterList(newText)
    }

    fun startBookmarkSearch(newText: String?) {
        bookMarkCallBack?.upBookmark(newText)
    }

    fun startHighlightSearch(newText: String?) {
        highlightCallBack?.upHighlight(newText)
    }

    fun upChapterListAdapter() {
        chapterListCallBack?.upAdapter()
    }

    fun saveBookmark(treeUri: Uri) {
        execute {
            val book = bookData.value
                ?: throw NoStackTraceException(context.getString(R.string.no_book))
            val fileName = normalizeExportFileName("bookmark-${book.name} ${book.author}", "json")
            val doc = FileDoc.fromUri(treeUri, true)
            doc.createFileIfNotExist(fileName).writeText(
                GSON.toJson(
                    appDb.bookmarkDao.getByBook(book.name, book.author)
                )
            )
        }.onError {
            AppLog.put("导出失败\n${it.localizedMessage}", it, true)
        }.onSuccess {
            context.toastOnUi("导出成功")
        }
    }

    fun saveBookmarkMd(treeUri: Uri) {
        execute {
            val book = bookData.value
                ?: throw NoStackTraceException(context.getString(R.string.no_book))
            val fileName = normalizeExportFileName("bookmark-${book.name} ${book.author}", "md")
            val treeDoc = FileDoc.fromUri(treeUri, true)
            val fileDoc = treeDoc.createFileIfNotExist(fileName)
                .openOutputStream()
                .getOrThrow()
            fileDoc.use { outputStream ->
                outputStream.write("## ${book.name} ${book.author}\n\n".toByteArray())
                appDb.bookmarkDao.getByBook(book.name, book.author).forEach {
                    outputStream.write("#### ${it.chapterName}\n\n".toByteArray())
                    outputStream.write("###### 原文\n ${it.bookText}\n\n".toByteArray())
                    outputStream.write("###### 摘要\n ${it.content}\n\n".toByteArray())
                }
            }
        }.onError {
            AppLog.put("导出失败\n${it.localizedMessage}", it, true)
        }.onSuccess {
            context.toastOnUi("导出成功")
        }
    }

    interface ChapterListCallBack {
        fun upChapterList(
            searchKey: String?,
            resetCollapse: Boolean = false,
            replaceAll: Boolean = false,
        )

        fun clearDisplayTitle()

        fun upAdapter()
    }

    interface BookmarkCallBack {
        fun upBookmark(searchKey: String?)
    }

    interface HighlightCallBack {
        fun upHighlight(searchKey: String?)
    }
}
