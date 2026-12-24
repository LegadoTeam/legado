package io.legado.app.ui.main.bookshelf

import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.addType
import io.legado.app.help.book.isImportFailed
import io.legado.app.help.book.isImportPending
import io.legado.app.help.book.isImporting
import io.legado.app.help.book.removeType
import io.legado.app.help.book.savePreservingCustomCoverUrl
import io.legado.app.help.config.AppConfig
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.longToastOnUi
import io.legado.app.utils.postEvent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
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
    private val summaryMutex = Mutex()
    private val importGeneration = AtomicInteger(0)
    private var pendingSuccess = 0
    private var pendingFailure = 0

    private sealed class ResolveResult {
        data class Found(val book: Book) : ResolveResult()
        object AlreadyOnShelf : ResolveResult()
        object Failed : ResolveResult()
    }

    /**
     * App 重启时，把上次异常中断遗留的「导入中」书籍转为「导入失败」。
     */
    suspend fun recoverInterruptedImports() = withContext(IO) {
        val importing = runCatching { appDb.bookDao.getImportingBooks() }.getOrDefault(emptyList())
        if (importing.isEmpty()) return@withContext
        importing.forEach { book ->
            book.removeType(BookType.importing)
            book.addType(BookType.importFailed)
            book.canUpdate = false
        }
        runCatching { appDb.bookDao.update(*importing.toTypedArray()) }
            .onFailure { AppLog.put("恢复书单导入中断状态失败", it) }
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
            val placeholders = runCatching {
                withContext(IO) {
                    // books 表有 (name, author) 唯一索引且 insert 使用 REPLACE，
                    // 必须先跳过书架已有书籍，否则占位书会覆盖掉原有书籍。
                    val newItems = items.filterNot { item ->
                        appDb.bookDao.getBook(item.name, item.author) != null
                    }
                    if (newItems.isEmpty()) {
                        // 全部已在书架时给个明确反馈，不要让预览窗关掉后毫无动静
                        appCtx.toastOnUi(
                            appCtx.getString(R.string.book_list_import_all_on_shelf, items.size)
                        )
                        return@withContext emptyList()
                    }
                    val minOrder = appDb.bookDao.minOrder
                    newItems.mapIndexed { index, item ->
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
                        ).apply {
                            order = minOrder - 1 - index
                        }
                    }.also { appDb.bookDao.insert(*it.toTypedArray()) }
                }
            }.onFailure {
                AppLog.put("创建书单导入占位书籍失败", it)
                appCtx.toastOnUi(it.localizedMessage ?: appCtx.getString(R.string.error_get_book_info))
            }.getOrNull()
            if (placeholders != null) {
                launchImport(placeholders)
                postEvent(EventBus.BOOKSHELF_REFRESH, "")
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
            val failed = runCatching {
                withContext(IO) {
                    val books = appDb.bookDao.getImportFailedBooks()
                    if (books.isNotEmpty()) {
                        books.forEach { book ->
                            book.removeType(BookType.importFailed)
                            book.addType(BookType.importing)
                            book.canUpdate = false
                        }
                        appDb.bookDao.update(*books.toTypedArray())
                    }
                    books
                }
            }.onFailure {
                AppLog.put("重试书单导入失败", it)
                appCtx.toastOnUi(it.localizedMessage ?: appCtx.getString(R.string.error_get_book_info))
            }.getOrNull().orEmpty()
            if (failed.isNotEmpty()) {
                launchImport(failed)
                postEvent(EventBus.BOOKSHELF_REFRESH, "")
            }
        }
    }

    /**
     * 删除「导入中」书籍时取消对应后台搜索，避免删除后再次写回数据库。
     */
    fun cancelImport(bookUrls: Collection<String>) {
        bookUrls.forEach { url -> activeJobs[url]?.cancel() }
    }

    /**
     * 恢复备份或整体重置书架前调用：停止全部后台导入并清理占位书籍，
     * 避免恢复过程中仍有协程写入，也避免残留汇总通知。
     */
    suspend fun cancelAllImports() = summaryMutex.withLock {
        importGeneration.incrementAndGet()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        withContext(IO) {
            val pending = runCatching {
                appDb.bookDao.getImportingBooks() + appDb.bookDao.getImportFailedBooks()
            }.getOrDefault(emptyList())
            if (pending.isNotEmpty()) {
                runCatching { appDb.bookDao.delete(*pending.toTypedArray()) }
                    .onFailure { AppLog.put("清理书单导入占位书籍失败", it) }
            }
        }
        pendingSuccess = 0
        pendingFailure = 0
    }

    private fun launchImport(books: List<Book>) {
        if (books.isEmpty()) return
        val semaphore = Semaphore(AppConfig.threadCount.coerceAtLeast(1))
        val success = AtomicInteger(0)
        val failure = AtomicInteger(0)
        val jobs = books.map { placeholder ->
            scope.launch {
                val job = currentCoroutineContext()[Job]
                if (job != null) activeJobs[placeholder.bookUrl] = job
                try {
                    val result = withContext(IO) {
                        semaphore.withPermit { resolveBook(placeholder) }
                    }
                    currentCoroutineContext().ensureActive()
                    commitResult(placeholder, result, success, failure)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    AppLog.put("导入书籍<${placeholder.name}>出错\n${e.localizedMessage}", e)
                    currentCoroutineContext().ensureActive()
                    commitResult(placeholder, ResolveResult.Failed, success, failure)
                } finally {
                    activeJobs.remove(placeholder.bookUrl)
                }
            }
        }
        val generation = importGeneration.get()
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
        // 与原书单导入逻辑一致：书架上已有同名同作者书籍时静默跳过，不计入成功或失败。
        // 注意排除占位书自身，否则 (name, author) 唯一索引命中的是占位书自己。
        val existing = appDb.bookDao.getBook(placeholder.name, placeholder.author)
        if (existing != null && existing.bookUrl != placeholder.bookUrl && !existing.isImportPending) {
            return ResolveResult.AlreadyOnShelf
        }
        return runCatching { searchBook(placeholder.name, placeholder.author) }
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
        val current = appDb.bookDao.getBook(book.bookUrl)
            ?: throw NoStackTraceException("书籍已删除")
        require(current.isImportFailed) { "书籍状态已变更" }
        cancelImport(listOf(book.bookUrl))
        val existing = appDb.bookDao.getBook(resolved.name, resolved.author)
        if (existing != null && !existing.isImportPending) {
            appDb.bookDao.delete(current)
            postEvent(EventBus.BOOKSHELF_REFRESH, "")
            return existing
        }
        val targetGroup = current.group
        resolved.group = targetGroup
        resolved.order = appDb.bookDao.minOrder - 1
        appDb.runInTransaction {
            appDb.bookDao.delete(current)
            resolved.savePreservingCustomCoverUrl()
        }
        postEvent(EventBus.BOOKSHELF_REFRESH, "")
        return resolved
    }

    private fun commitResult(
        placeholder: Book,
        result: ResolveResult?,
        success: AtomicInteger,
        failure: AtomicInteger,
    ) {
        val current = appDb.bookDao.getBook(placeholder.bookUrl)
        if (current == null || !current.isImporting) return
        when (result) {
            null -> return
            ResolveResult.AlreadyOnShelf -> appDb.bookDao.delete(current)
            ResolveResult.Failed -> {
                current.removeType(BookType.importing)
                current.addType(BookType.importFailed)
                current.canUpdate = false
                appDb.bookDao.update(current)
                failure.incrementAndGet()
            }
            is ResolveResult.Found -> {
                val resolved = result.book
                val existing = appDb.bookDao.getBook(resolved.name, resolved.author)
                if (existing != null && !existing.isImportPending) {
                    // 书架上已有这本书，跳过，不计入成功也不计入失败
                    appDb.bookDao.delete(current)
                    return
                }
                var abandoned = false
                val saved = kotlin.runCatching {
                    val targetGroup = current.group
                    resolved.group = targetGroup
                    resolved.order = appDb.bookDao.minOrder - 1
                    appDb.runInTransaction {
                        // 落库前再确认占位书还在：用户可能刚好手动添加了同名同作者的书，
                        // 占位书已被顶掉，此时必须放弃，否则会反过来覆盖用户刚加的书
                        val stillPlaceholder = appDb.bookDao.getBook(current.bookUrl)
                        if (stillPlaceholder == null || !stillPlaceholder.isImporting) {
                            abandoned = true
                            return@runInTransaction
                        }
                        appDb.bookDao.delete(stillPlaceholder)
                        resolved.savePreservingCustomCoverUrl()
                    }
                }.onFailure {
                    AppLog.put("保存导入书籍<${resolved.name}>失败\n${it.localizedMessage}", it)
                    current.removeType(BookType.importing)
                    current.addType(BookType.importFailed)
                    current.canUpdate = false
                    appDb.bookDao.update(current)
                }.isSuccess
                if (abandoned) return
                if (saved) {
                    success.incrementAndGet()
                } else {
                    failure.incrementAndGet()
                }
            }
        }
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
