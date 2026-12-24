package io.legado.app.ui.main.bookshelf

import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.addType
import io.legado.app.help.book.isImportPending
import io.legado.app.help.book.isImporting
import io.legado.app.help.book.isType
import io.legado.app.help.book.removeType
import io.legado.app.help.config.AppConfig
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.longToastOnUi
import io.legado.app.utils.postEvent
import io.legado.app.utils.runCatchingCancellable
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 书单导入协调器：先在后台占位写入「导入中」书籍，再由应用级协程逐本按原有书源精确搜索加载。
 * 生命周期跟随 Application，不依附任何 Activity/ViewModel，切换页面或退出界面后仍会继续。
 */
object BookListImportCoordinator {

    private const val PLACEHOLDER_PREFIX = "legado-importing://"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val importStartMutex = Mutex()
    private val summaryMutex = Mutex()
    private val importGeneration = AtomicInteger(0)
    private var pendingSuccess = 0
    private var pendingFailure = 0

    private sealed class ResolveResult {
        data class Found(val book: Book) : ResolveResult()
        object Failed : ResolveResult()
    }

    /**
     * App 重启时，把上次异常中断遗留的「导入中」书籍转为「导入失败」。
     */
    suspend fun recoverInterruptedImports(): Unit = withContext(IO) {
        importStartMutex.withLock {
            runCatchingCancellable {
                appDb.runInTransaction {
                    appDb.bookDao.getImportingBooks().filter { activeJobs[it.bookUrl] == null }
                        .forEach { appDb.failBookListPlaceholder(it) }
                }
            }.onFailure { AppLog.put("恢复书单导入中断状态失败", it) }
        }
    }

    /**
     * 校验通过并勾选后，立即生成占位书籍，随后在后台加载，调用方无需等待最终搜索结果。
     */
    fun enqueueImport(
        items: Collection<BookListItem>,
        targetGroupId: Long,
        onEnqueued: (() -> Unit)? = null,
    ) {
        if (items.isEmpty()) {
            onEnqueued?.invoke()
            return
        }
        scope.launch {
            importStartMutex.withLock {
                runCatchingCancellable {
                    val minOrder = appDb.bookDao.minOrder
                    val placeholders = items.mapIndexed { index, item ->
                        Book(
                            bookUrl = "$PLACEHOLDER_PREFIX${UUID.randomUUID()}",
                            origin = "",
                            originName = "",
                            name = item.name,
                            author = item.author,
                            intro = item.intro,
                            type = BookType.importing,
                            group = targetGroupId.coerceAtLeast(0),
                            canUpdate = false,
                            order = minOrder - 1 - index,
                        )
                    }
                    appDb.insertBookListPlaceholders(placeholders).also { inserted ->
                        if (inserted.isEmpty()) {
                            appCtx.toastOnUi(
                                appCtx.getString(R.string.book_list_import_all_on_shelf, items.size)
                            )
                        } else {
                            launchImport(inserted)
                            postEvent(EventBus.BOOKSHELF_REFRESH, "")
                        }
                    }
                }.onFailure {
                    AppLog.put("创建书单导入占位书籍失败", it)
                    appCtx.toastOnUi(it.localizedMessage ?: appCtx.getString(R.string.error_get_book_info))
                }
            }
            withContext(Main) {
                onEnqueued?.invoke()
            }
        }
    }

    /**
     * 在「导入失败」分组下拉刷新时，把所有失败书籍重新置为「导入中」并重新尝试。
     */
    fun retryFailedBooks() {
        scope.launch {
            importStartMutex.withLock {
                runCatchingCancellable {
                    val failed = appDb.runInTransaction(Callable {
                        appDb.bookDao.getImportFailedBooks().filter { activeJobs[it.bookUrl] == null }
                            .onEach { book ->
                                book.removeType(BookType.importFailed)
                                book.addType(BookType.importing)
                                appDb.bookDao.update(book)
                            }
                    })
                    launchImport(failed)
                    if (failed.isNotEmpty()) postEvent(EventBus.BOOKSHELF_REFRESH, "")
                }.onFailure {
                    AppLog.put("重试书单导入失败", it)
                    appCtx.toastOnUi(it.localizedMessage ?: appCtx.getString(R.string.error_get_book_info))
                }
            }
        }
    }

    /**
     * 删除「导入中」书籍时取消对应后台搜索，避免删除后再次写回数据库。
     */
    fun cancelImport(bookUrls: Collection<String>) {
        bookUrls.forEach { url -> activeJobs[url]?.cancel() }
    }

    /** While restoring, wait to start new imports and prevent pending manual results from writing. */
    suspend fun withImportStartsPaused(restore: suspend () -> Unit) {
        importStartMutex.withLock { restore() }
    }

    /** Stop old workers after backup validation; retain retryable rows in case restore fails. */
    suspend fun cancelAllImports(): Unit = withContext(IO) {
        summaryMutex.withLock {
            importGeneration.incrementAndGet()
            activeJobs.values.forEach { it.cancel() }
            activeJobs.clear()
            appDb.runInTransaction {
                appDb.bookDao.getImportingBooks().forEach { appDb.failBookListPlaceholder(it) }
            }
            pendingSuccess = 0
            pendingFailure = 0
        }
    }

    suspend fun clearRestoredImportPlaceholders(): Unit = withContext(IO) {
        appDb.runInTransaction {
            val pending = appDb.bookDao.getImportFailedBooks()
            appDb.bookDao.delete(*pending.toTypedArray())
        }
    }

    suspend fun prepareManualSourceChange(bookUrl: String) = importStartMutex.withLock {
        cancelImport(listOf(bookUrl))
        appDb.runInTransaction {
            val current = appDb.bookDao.getBook(bookUrl)
                ?.takeIf { it.isImportPending } ?: throw NoStackTraceException("书籍状态已变更")
            if (current.isImporting) appDb.failBookListPlaceholder(current)
        }
    }

    private fun launchImport(books: List<Book>) {
        if (books.isEmpty()) return
        val semaphore = Semaphore(AppConfig.threadCount.coerceAtLeast(1))
        val success = AtomicInteger(0)
        val failure = AtomicInteger(0)
        val generation = importGeneration.get()
        val jobs = books.map { placeholder ->
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val context = currentCoroutineContext()
                try {
                    val result = semaphore.withPermit { resolveBook(placeholder) }
                    when (result) {
                        null -> Unit
                        ResolveResult.Failed -> {
                            if (appDb.failBookListImport(placeholder.bookUrl, context::ensureActive)) {
                                failure.incrementAndGet()
                            }
                        }
                        is ResolveResult.Found -> {
                            val saved = appDb.completeBookListImport(
                                placeholder.bookUrl, BookType.importing, result.book,
                                ensureActive = context::ensureActive,
                            )
                            if (saved?.inserted == true) success.incrementAndGet()
                        }
                    }
                } catch (e: Exception) {
                    context.ensureActive()
                    AppLog.put("导入书籍<${placeholder.name}>出错\n${e.localizedMessage}", e)
                    if (appDb.failBookListImport(placeholder.bookUrl, context::ensureActive)) {
                        failure.incrementAndGet()
                    }
                }
            }
            activeJobs[placeholder.bookUrl] = job
            job.invokeOnCompletion { activeJobs.remove(placeholder.bookUrl, job) }
            job.start()
            job
        }
        scope.launch {
            jobs.joinAll()
            notifyIfFinished(success.get(), failure.get(), generation)
        }
    }

    /** 返回 null 表示占位书已删除或状态已变化，应放弃本次结果。 */
    private suspend fun resolveBook(placeholder: Book): ResolveResult? {
        currentCoroutineContext().ensureActive()
        val current = appDb.bookDao.getBook(placeholder.bookUrl)
        if (current == null || !current.isImporting) return null
        return runCatchingCancellable { searchBook(current.name, current.author) }
            .fold(
                onSuccess = { ResolveResult.Found(it) },
                onFailure = { ResolveResult.Failed },
            )
    }

    private suspend fun searchBook(name: String, author: String): Book {
        val sources = appDb.bookSourceDao.allEnabledPart
        return sources.firstNotNullOfOrNull { part ->
            currentCoroutineContext().ensureActive()
            part.getBookSource()?.let { source ->
                WebBook.preciseSearchAwait(source, name, author).getOrNull()
            }
        } ?: throw NoStackTraceException("没有搜索到<$name>$author")
    }

    /**
     * 书籍详情页手动刷新「导入失败」书籍：搜索成功后替换占位书，回到对应书架分组。
     */
    suspend fun resolveFailedBook(book: Book): Book {
        val resolved = searchBook(book.name, book.author)
        return completeManualImport(book.bookUrl, resolved)
    }

    suspend fun completeManualImport(
        bookUrl: String,
        resolved: Book,
        chapters: List<BookChapter>? = null,
    ): Book = importStartMutex.withLock {
        val context = currentCoroutineContext()
        val saved = appDb.completeBookListImport(
            bookUrl, BookType.importFailed, resolved, chapters, context::ensureActive,
        ) ?: throw NoStackTraceException("书籍状态已变更")
        postEvent(EventBus.BOOKSHELF_REFRESH, "")
        saved.book
    }

    private suspend fun notifyIfFinished(batchSuccess: Int, batchFailure: Int, generation: Int) {
        summaryMutex.withLock {
            if (generation != importGeneration.get()) return@withLock
            pendingSuccess += batchSuccess
            pendingFailure += batchFailure
            if (appDb.bookDao.getImportingBooks().isNotEmpty()) return@withLock
            val s = pendingSuccess
            val f = pendingFailure
            pendingSuccess = 0
            pendingFailure = 0
            if (s + f > 0) {
                postEvent(EventBus.BOOKSHELF_REFRESH, "")
                appCtx.longToastOnUi(importSummaryText(s, f))
            }
        }
    }

    /** 只提示数量：成功x本，失败x本 / 成功x本 / 失败x本 */
    private fun importSummaryText(success: Int, failure: Int): String = when {
        success > 0 && failure > 0 ->
            appCtx.getString(R.string.book_list_import_summary, success, failure)

        failure > 0 -> appCtx.getString(R.string.book_list_import_only_failed, failure)
        else -> appCtx.getString(R.string.book_list_import_success, success)
    }
}

/** Only the rows this call actually inserted own background import work. */
internal fun AppDatabase.insertBookListPlaceholders(books: List<Book>): List<Book> =
    runInTransaction(Callable { books.filter { bookDao.insertIgnore(it) != -1L } })

private fun AppDatabase.failBookListPlaceholder(book: Book) {
    book.removeType(BookType.importing)
    book.addType(BookType.importFailed)
    book.canUpdate = false
    bookDao.update(book)
}

internal fun AppDatabase.failBookListImport(
    bookUrl: String,
    ensureActive: () -> Unit = {},
): Boolean = runInTransaction(Callable {
    ensureActive()
    val current = bookDao.getBook(bookUrl)?.takeIf { it.isImporting } ?: return@Callable false
    failBookListPlaceholder(current)
    ensureActive()
    true
})

internal data class BookListImportCompletion(val book: Book, val inserted: Boolean)

/** Atomically acquire the pending row and both destination identities before saving the result. */
internal fun AppDatabase.completeBookListImport(
    bookUrl: String,
    @BookType.Type expectedType: Int,
    book: Book,
    chapters: List<BookChapter>? = null,
    ensureActive: () -> Unit = {},
): BookListImportCompletion? = runInTransaction(Callable {
    ensureActive()
    val current = bookDao.getBook(bookUrl)?.takeIf { it.isType(expectedType) } ?: return@Callable null
    val sameName = bookDao.getBook(book.name, book.author)
    if (sameName != null && sameName.bookUrl != bookUrl) {
        check(chapters == null && !sameName.isImportPending) { "书籍名称和作者已存在" }
        bookDao.delete(current)
        ensureActive()
        return@Callable BookListImportCompletion(sameName, inserted = false)
    }
    book.group = current.group
    book.order = current.order
    bookDao.deleteRows(current)
    check(bookDao.insertIgnore(book) != -1L) { "书籍地址已存在" }
    if (bookUrl != book.bookUrl) {
        bookDao.copyNewerMemo(bookUrl, book.bookUrl)
        bookDao.deleteMemo(bookUrl)
    }
    if (chapters != null) bookChapterDao.insert(*chapters.toTypedArray())
    ensureActive()
    BookListImportCompletion(book, inserted = true)
})
