package io.legado.app.model

import android.annotation.SuppressLint
import android.util.Log
import io.legado.app.BuildConfig
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.*
import io.legado.app.help.book.isWebFile
import io.legado.app.help.coroutine.CompositeCoroutine
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.source.getBookType
import io.legado.app.help.source.sortUrls
import io.legado.app.model.rss.Rss
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.CoroutineScope
import java.text.SimpleDateFormat
import java.util.*

enum class CheckSourceStatus {
    PASSED,
    FAILED,
    UNCHECKABLE,
    NOT_COMPLETED,
}

data class CheckSourceResult(
    val status: CheckSourceStatus,
    val detail: String = "",
)

data class CheckSourceSnapshot(
    val messages: Map<String, String>,
    val results: Map<String, CheckSourceResult>,
)

object Debug {
    private const val MAX_FINISHED_CHECK_SESSIONS = 4

    @get:Synchronized
    var callback: Callback? = null
        private set
    private var debugSource: String? = null
    private val tasks: CompositeCoroutine = CompositeCoroutine()
    private var debugSessionId = 0L
    val debugMessageMap = HashMap<String, String>()
    private val debugTimeMap = HashMap<String, Long>()
    private var nextCheckSessionId = 0L
    private var activeCheckSessionId: Long? = null
    private var startedCheckSessionId: Long? = null
    private val activeCheckSourceUrls = HashSet<String>()
    private val activeCheckResults = HashMap<String, CheckSourceResult>()
    private val finishedCheckSnapshots = LinkedHashMap<Long, CheckSourceSnapshot>()
    @get:Synchronized
    var isChecking: Boolean = false
        private set

    @SuppressLint("ConstantLocale")
    private val debugTimeFormat = SimpleDateFormat("[mm:ss.SSS]", Locale.getDefault())
    private var startTime: Long = System.currentTimeMillis()

    @Synchronized
    fun log(
        sourceUrl: String?,
        msg: String = "",
        print: Boolean = true,
        isHtml: Boolean = false,
        showTime: Boolean = true,
        state: Int = 1
    ) {
        if (BuildConfig.DEBUG) {
            Log.d("sourceDebug", msg)
        }
        //调试信息始终要执行
        callback?.let {
            if ((debugSource != sourceUrl || !print)) return
            var printMsg = msg
            if (isHtml) {
                printMsg = HtmlFormatter.format(msg)
            }
            if (showTime) {
                val time = debugTimeFormat.format(Date(System.currentTimeMillis() - startTime))
                printMsg = "$time $printMsg"
            }
            it.printLog(state, printMsg)
        }
        if (isChecking && sourceUrl != null && (msg).length < 30) {
            var printMsg = msg
            if (isHtml) {
                printMsg = HtmlFormatter.format(msg)
            }
            if (showTime && debugTimeMap[sourceUrl] != null) {
                val time =
                    debugTimeFormat.format(Date(System.currentTimeMillis() - debugTimeMap[sourceUrl]!!))
                printMsg = printMsg.replace(AppPattern.debugMessageSymbolRegex, "")

                debugMessageMap[sourceUrl] = "$time $printMsg"
            }
        }
    }

    @Synchronized
    internal fun isDebugging(sourceUrl: String): Boolean {
        return callback != null && debugSource == sourceUrl
    }

    @Synchronized
    fun tryAcquireCallback(owner: Callback): Boolean {
        if (isChecking) return false
        val current = callback
        if (current != null) return current === owner
        callback = owner
        return true
    }

    @Synchronized
    fun cancelDebug(owner: Callback): Boolean {
        if (callback !== owner) return false
        debugSessionId++
        tasks.clear()
        debugSource = null
        callback = null
        return true
    }

    @Synchronized
    fun log(msg: String?) {
        log(debugSource, msg ?: "", true)
    }

    @Synchronized
    private fun beginDebugSession(sourceUrl: String): Long {
        tasks.clear()
        debugSessionId++
        debugSource = sourceUrl
        startTime = System.currentTimeMillis()
        return debugSessionId
    }

    @Synchronized
    fun startSimpleDebug(owner: Callback, sourceUrl: String): Boolean {
        if (!tryAcquireCallback(owner)) return false
        beginDebugSession(sourceUrl)
        return true
    }

    private inline fun withActiveDebugSession(sessionId: Long, block: () -> Unit) {
        synchronized(this) {
            if (callback != null && debugSessionId == sessionId) {
                block()
            }
        }
    }

    private fun trackDebugTask(sessionId: Long, task: Coroutine<*>) {
        synchronized(this) {
            if (callback != null && debugSessionId == sessionId) {
                tasks.add(task)
            } else {
                task.cancel()
            }
        }
    }

    @Synchronized
    fun tryStartCheckSession(): Long? {
        if (callback != null || isChecking) return null
        val sessionId = ++nextCheckSessionId
        activeCheckSessionId = sessionId
        startedCheckSessionId = null
        activeCheckSourceUrls.clear()
        activeCheckResults.clear()
        isChecking = true
        return sessionId
    }

    fun tryStartChecking(): Boolean = tryStartCheckSession() != null

    @Synchronized
    fun markCheckServiceStarted(sessionId: Long): Boolean {
        if (!isChecking || activeCheckSessionId != sessionId) return false
        startedCheckSessionId = sessionId
        return true
    }

    @Synchronized
    fun isCheckServiceStarted(sessionId: Long): Boolean =
        startedCheckSessionId == sessionId || finishedCheckSnapshots.containsKey(sessionId)

    @Synchronized
    fun isChecking(sessionId: Long): Boolean =
        isChecking && activeCheckSessionId == sessionId

    @Synchronized
    fun currentCheckSession(): Long? = activeCheckSessionId.takeIf { isChecking }

    @Synchronized
    fun prepareCheckSession(sessionId: Long, sourceUrls: Collection<String>) {
        if (activeCheckSessionId != sessionId) return
        activeCheckSourceUrls.clear()
        activeCheckSourceUrls.addAll(sourceUrls)
        activeCheckResults.clear()
        sourceUrls.forEach {
            debugMessageMap.remove(it)
            debugTimeMap.remove(it)
        }
    }

    @Synchronized
    fun getCheckSnapshot(
        sessionId: Long,
        sourceUrls: Collection<String>,
    ): CheckSourceSnapshot {
        val snapshot = if (activeCheckSessionId == sessionId) {
            CheckSourceSnapshot(debugMessageMap, activeCheckResults)
        } else {
            finishedCheckSnapshots[sessionId] ?: CheckSourceSnapshot(emptyMap(), emptyMap())
        }
        return CheckSourceSnapshot(
            messages = sourceUrls.associateWith { snapshot.messages[it].orEmpty() },
            results = sourceUrls.mapNotNull { url ->
                snapshot.results[url]?.let { url to it }
            }.toMap(),
        )
    }

    @Synchronized
    fun takeCheckSnapshot(
        sessionId: Long,
        sourceUrls: Collection<String>,
    ): CheckSourceSnapshot {
        val snapshot = getCheckSnapshot(sessionId, sourceUrls)
        if (activeCheckSessionId != sessionId) {
            finishedCheckSnapshots.remove(sessionId)
        }
        return snapshot
    }

    @Synchronized
    fun recordCheckResult(sessionId: Long, sourceUrl: String, result: CheckSourceResult) {
        if (activeCheckSessionId != sessionId) return
        activeCheckResults[sourceUrl] = result
    }

    @Synchronized
    fun startChecking(sessionId: Long, source: BookSource) {
        if (!isChecking || activeCheckSessionId != sessionId || callback != null) return
        debugTimeMap[source.bookSourceUrl] = System.currentTimeMillis()
        debugMessageMap[source.bookSourceUrl] = "${debugTimeFormat.format(Date(0))} 开始校验"
    }

    @Synchronized
    fun finishChecking(sessionId: Long): Boolean {
        if (!isChecking || activeCheckSessionId != sessionId) return false
        if (startedCheckSessionId == sessionId) {
            finishedCheckSnapshots[sessionId] = CheckSourceSnapshot(
                messages = activeCheckSourceUrls.associateWith { debugMessageMap[it].orEmpty() },
                results = activeCheckSourceUrls.mapNotNull { url ->
                    activeCheckResults[url]?.let { url to it }
                }.toMap(),
            )
        }
        while (finishedCheckSnapshots.size > MAX_FINISHED_CHECK_SESSIONS) {
            finishedCheckSnapshots.remove(finishedCheckSnapshots.keys.first())
        }
        isChecking = false
        activeCheckSessionId = null
        startedCheckSessionId = null
        activeCheckSourceUrls.clear()
        activeCheckResults.clear()
        return true
    }

    @Synchronized
    fun finishChecking() {
        activeCheckSessionId?.let { finishChecking(it) }
    }

    @Synchronized
    fun getRespondTime(sessionId: Long, sourceUrl: String, succeeded: Boolean): Long {
        if (activeCheckSessionId != sessionId) return CheckSource.timeout
        val startTime = debugTimeMap[sourceUrl] ?: return CheckSource.timeout
        val spendingTime = System.currentTimeMillis() - startTime
        return if (succeeded) spendingTime else CheckSource.timeout + spendingTime
    }

    @Synchronized
    fun updateFinalMessage(sessionId: Long, sourceUrl: String, state: String) {
        if (activeCheckSessionId != sessionId) return
        updateFinalMessage(sourceUrl, state)
    }

    @Synchronized
    fun updateFinalMessage(sourceUrl: String, state: String) {
        if (debugTimeMap[sourceUrl] != null && debugMessageMap[sourceUrl] != null) {
            val spendingTime = System.currentTimeMillis() - debugTimeMap[sourceUrl]!!
            debugTimeMap[sourceUrl] =
                if (state == "校验成功" || state.startsWith("无法校验")) {
                    spendingTime
                } else {
                    CheckSource.timeout + spendingTime
                }
            val printTime = debugTimeFormat.format(Date(spendingTime))
            debugMessageMap[sourceUrl] = "$printTime $state"
        }
    }

    @Synchronized
    fun updateCheckMessage(sessionId: Long, sourceUrl: String, state: String) {
        if (activeCheckSessionId != sessionId) return
        val printTime = debugMessageMap[sourceUrl]?.substringBefore(' ') ?: return
        debugMessageMap[sourceUrl] = "$printTime $state"
    }

    suspend fun startDebug(scope: CoroutineScope, rssSource: RssSource) {
        val sessionId = beginDebugSession(rssSource.sourceUrl)
        withActiveDebugSession(sessionId) {
            log(debugSource, "︾开始解析")
        }
        val sort = rssSource.sortUrls().firstOrNull() ?: ("" to rssSource.sourceUrl)
        val articles = Rss.getArticles(scope, sort.first, sort.second, rssSource, 1)
            .onSuccess {
                withActiveDebugSession(sessionId) {
                    if (it.first.isEmpty()) {
                        log(debugSource, "⇒列表页解析成功，为空")
                        log(debugSource, "︽解析完成", state = 1000)
                    } else {
                        val ruleContent = rssSource.ruleContent
                        if (!rssSource.ruleArticles.isNullOrBlank() && rssSource.ruleDescription.isNullOrBlank()) {
                            log(debugSource, "︽列表页解析完成")
                            log(debugSource, showTime = false)
                            if (ruleContent.isNullOrEmpty()) {
                                log(debugSource, "⇒内容规则为空，默认获取整个网页", state = 1000)
                            } else {
                                rssContentDebug(scope, it.first[0], ruleContent, rssSource, sessionId)
                            }
                        } else {
                            log(debugSource, "⇒存在描述规则，不解析内容页")
                            log(debugSource, "︽解析完成", state = 1000)
                        }
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it.stackTraceStr, state = -1)
                }
            }
        trackDebugTask(sessionId, articles)
    }

    fun startDebug(scope: CoroutineScope, rssSource: RssSource, key: String) {
        val sessionId = beginDebugSession(rssSource.sourceUrl)
        withActiveDebugSession(sessionId) {
            when {
                key.contains("::") -> {
                    val name = key.substringBefore("::")
                    val url = key.substringAfter("::")
                    log(debugSource, "⇒开始访问分类页:$url")
                    log(debugSource, "︾开始解析分类页")
                    sortDebug(scope, rssSource, name, url, sessionId = sessionId)
                }

                key.isAbsUrl() -> {
                    val ruleContent = rssSource.ruleContent
                    if (!rssSource.ruleArticles.isNullOrBlank() && rssSource.ruleDescription.isNullOrBlank()) {
                        if (ruleContent.isNullOrEmpty()) {
                            log(debugSource, "⇒内容规则为空，默认获取整个网页", state = 1000)
                        } else {
                            val rssArticle = RssArticle()
                            rssArticle.origin = rssSource.sourceUrl
                            rssArticle.link = key
                            log(debugSource, "⇒开始访问内容页:$key")
                            rssContentDebug(scope, rssArticle, ruleContent, rssSource, sessionId)
                        }
                    } else {
                        log(debugSource, "⇒存在描述规则，不解析内容页")
                        log(debugSource, "︽解析完成", state = 1000)
                    }
                }

                else -> {
                    val searchUrl = rssSource.searchUrl
                    if (searchUrl.isNullOrEmpty()) {
                        log(debugSource, "⇒搜索URL为空", state = -1)
                        return@withActiveDebugSession
                    }
                    log(debugSource, "⇒开始搜索关键字:$key")
                    log(debugSource, "︾开始解析搜索页")
                    sortDebug(scope, rssSource, "搜索", searchUrl, key, sessionId)
                }
            }
        }
    }

    private fun sortDebug(
        scope: CoroutineScope,
        rssSource: RssSource,
        name: String,
        url: String,
        key: String? = null,
        sessionId: Long,
    ) {
        val articles = Rss.getArticles(scope, name, url, rssSource, 1, key)
            .onSuccess {
                withActiveDebugSession(sessionId) {
                    if (it.first.isEmpty()) {
                        log(debugSource, "⇒列表页解析成功，为空")
                        log(debugSource, "︽解析完成", state = 1000)
                    } else {
                        val ruleContent = rssSource.ruleContent
                        if (!rssSource.ruleArticles.isNullOrBlank() && rssSource.ruleDescription.isNullOrBlank()) {
                            log(debugSource, "︽列表页解析完成")
                            log(debugSource, showTime = false)
                            if (ruleContent.isNullOrEmpty()) {
                                log(debugSource, "⇒内容规则为空，默认获取整个网页", state = 1000)
                            } else {
                                rssContentDebug(scope, it.first[0], ruleContent, rssSource, sessionId)
                            }
                        } else {
                            log(debugSource, "⇒存在描述规则，不解析内容页")
                            log(debugSource, "︽解析完成", state = 1000)
                        }
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it.stackTraceStr, state = -1)
                }
            }
        trackDebugTask(sessionId, articles)
    }

    private fun rssContentDebug(
        scope: CoroutineScope,
        rssArticle: RssArticle,
        ruleContent: String,
        rssSource: RssSource,
        sessionId: Long,
    ) {
        log(debugSource, "︾开始解析内容页")
        val content = Rss.getContent(scope, rssArticle, ruleContent, rssSource)
            .onSuccess {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it)
                    log(debugSource, "︽内容页解析完成", state = 1000)
                }
            }
            .onError {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it.stackTraceStr, state = -1)
                }
            }
        trackDebugTask(sessionId, content)
    }

    internal class DirectBookDebug(val book: Book, val chapter: BookChapter?)

    internal fun directBookDebug(source: BookSource, key: String): DirectBookDebug? {
        val content = key.startsWith("--")
        if (!content && !key.startsWith("++")) return null

        val url = key.substring(2)
        val book = Book(origin = source.bookSourceUrl)
        // JS 源直接调试时没有搜索、详情页提供书籍信息。规则源沿用原来的地址拼接方式。
        if (source.isJsSource()) {
            book.bookUrl = url
            book.tocUrl = url
            book.originName = source.bookSourceName
            book.originOrder = source.customOrder
            book.name = "调试"
            book.type = source.getBookType()
        } else if (!content) {
            book.tocUrl = url
        }
        val chapter = if (content) {
            BookChapter(url = url, title = "调试", baseUrl = book.tocUrl, bookUrl = book.bookUrl)
        } else null
        return DirectBookDebug(book, chapter)
    }

    fun startDebug(scope: CoroutineScope, bookSource: BookSource, key: String) {
        val sessionId = beginDebugSession(bookSource.bookSourceUrl)
        withActiveDebugSession(sessionId) {
            val direct = directBookDebug(bookSource, key)
            when {
                direct != null -> {
                    val chapter = direct.chapter
                    if (chapter == null) {
                        log(debugSource, "⇒开始访问目录页:${direct.book.tocUrl}")
                        tocDebug(scope, bookSource, direct.book, sessionId)
                    } else {
                        log(debugSource, "⇒开始访问正文页:${chapter.url}")
                        contentDebug(scope, bookSource, direct.book, chapter, null, sessionId)
                    }
                }

                key.isAbsUrl() -> {
                    val book = Book()
                    book.origin = bookSource.bookSourceUrl
                    book.bookUrl = key
                    log(debugSource, "⇒开始访问详情页:$key")
                    infoDebug(scope, bookSource, book, sessionId)
                }

                key.contains("::") -> {
                    val url = key.substringAfter("::")
                    log(debugSource, "⇒开始访问发现页:$url")
                    exploreDebug(scope, bookSource, url, sessionId)
                }

                else -> {
                    log(debugSource, "⇒开始搜索关键字:$key")
                    searchDebug(scope, bookSource, key, sessionId)
                }
            }
        }
    }

    private fun exploreDebug(scope: CoroutineScope, bookSource: BookSource, url: String, sessionId: Long) {
        log(debugSource, "︾开始解析发现页")
        val explore = WebBook.exploreBook(scope, bookSource, url, 1)
            .onSuccess { exploreBooks ->
                withActiveDebugSession(sessionId) {
                    if (exploreBooks.isNotEmpty()) {
                        log(debugSource, "︽发现页解析完成")
                        log(debugSource, showTime = false)
                        infoDebug(scope, bookSource, exploreBooks[0].toBook(), sessionId)
                    } else {
                        log(debugSource, "︽未获取到书籍", state = -1)
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it.stackTraceStr, state = -1)
                }
            }
        trackDebugTask(sessionId, explore)
    }

    private fun searchDebug(scope: CoroutineScope, bookSource: BookSource, key: String, sessionId: Long) {
        log(debugSource, "︾开始解析搜索页")
        val search = WebBook.searchBook(scope, bookSource, key, 1)
            .onSuccess { searchBooks ->
                withActiveDebugSession(sessionId) {
                    if (searchBooks.isNotEmpty()) {
                        log(debugSource, "︽搜索页解析完成")
                        log(debugSource, showTime = false)
                        infoDebug(scope, bookSource, searchBooks[0].toBook(), sessionId)
                    } else {
                        log(debugSource, "︽未获取到书籍", state = -1)
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it.stackTraceStr, state = -1)
                }
            }
        trackDebugTask(sessionId, search)
    }

    private fun infoDebug(scope: CoroutineScope, bookSource: BookSource, book: Book, sessionId: Long) {
        if (book.tocUrl.isNotBlank()) {
            log(debugSource, "≡已获取目录链接,跳过详情页")
            log(debugSource, showTime = false)
            tocDebug(scope, bookSource, book, sessionId)
            return
        }
        log(debugSource, "︾开始解析详情页")
        val info = WebBook.getBookInfo(scope, bookSource, book)
            .onSuccess {
                withActiveDebugSession(sessionId) {
                    log(debugSource, "︽详情页解析完成")
                    log(debugSource, showTime = false)
                    if (!book.isWebFile) {
                        tocDebug(scope, bookSource, book, sessionId)
                    } else {
                        log(debugSource, "≡文件类书源跳过解析目录", state = 1000)
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it.stackTraceStr, state = -1)
                }
            }
        trackDebugTask(sessionId, info)
    }

    private fun tocDebug(scope: CoroutineScope, bookSource: BookSource, book: Book, sessionId: Long) {
        log(debugSource, "︾开始解析目录页")
        val chapterList = WebBook.getChapterList(scope, bookSource, book)
            .onSuccess { chapters ->
                withActiveDebugSession(sessionId) {
                    log(debugSource, "︽目录页解析完成")
                    log(debugSource, showTime = false)
                    val toc = chapters.filter { !(it.isVolume && it.url.startsWith(it.title)) }
                    if (toc.isEmpty()) {
                        log(debugSource, "≡没有正文章节", state = -1)
                    } else {
                        val nextChapterUrl = toc.getOrNull(1)?.url ?: toc.first().url
                        contentDebug(scope, bookSource, book, toc.first(), nextChapterUrl, sessionId)
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) {
                    log(debugSource, it.stackTraceStr, state = -1)
                }
            }
        trackDebugTask(sessionId, chapterList)
    }

    private fun contentDebug(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        bookChapter: BookChapter,
        nextChapterUrl: String?,
        sessionId: Long,
    ) {
        log(debugSource, "︾开始解析正文页")
        // 调试链接可能与书架章节相同，避免脚本用临时章节的元数据覆盖书架记录。
        if (bookSource.isJsSource()) bookChapter.deferUpdates = true
        val content = WebBook.getContent(
            scope = scope,
            bookSource = bookSource,
            book = book,
            bookChapter = bookChapter,
            nextChapterUrl = nextChapterUrl,
            needSave = false
        ).onSuccess {
            withActiveDebugSession(sessionId) {
                log(debugSource, "︽正文页解析完成", state = 1000)
            }
        }.onError {
            withActiveDebugSession(sessionId) {
                log(debugSource, it.stackTraceStr, state = -1)
            }
        }
        trackDebugTask(sessionId, content)
    }

    interface Callback {
        fun printLog(state: Int, msg: String)
    }
}
