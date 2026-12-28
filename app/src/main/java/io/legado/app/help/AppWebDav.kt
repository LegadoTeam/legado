package io.legado.app.help

import android.net.Uri
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.update
import io.legado.app.help.config.AppConfig
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.Restore
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.lib.webdav.WebDavFile
import io.legado.app.model.remote.RemoteBookWebDav
import io.legado.app.utils.AlphanumComparator
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.UrlUtil
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getPrefString
import io.legado.app.utils.isJson
import io.legado.app.utils.normalizeFileName
import io.legado.app.utils.removePref
import io.legado.app.utils.runCatchingCancellable
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import splitties.init.appCtx
import java.io.File

internal fun webDavExportUrl(directory: String, fileName: String): String =
    directory + UrlUtil.replaceReservedChar(fileName)

/**
 * webDav初始化会访问网络,不要放到主线程
 */
object AppWebDav {
    private const val defaultWebDavUrl = "https://dav.jianguoyun.com/dav/"
    private val bookProgressUrl get() = "${rootWebDavUrl}bookProgress/"
    private val exportsWebDavUrl get() = "${rootWebDavUrl}books/"
    private val bgWebDavUrl get() = "${rootWebDavUrl}background/"

    private var authorizedProgressUrl: String? = null

    @Volatile
    var authorization: Authorization? = null
        private set

    var defaultBookWebDav: RemoteBookWebDav? = null

    val isOk get() = authorization != null

    val isJianGuoYun get() = rootWebDavUrl.startsWith(defaultWebDavUrl, true)

    init {
        runBlocking {
            upConfig()
        }
    }

    private val rootWebDavUrl: String
        get() {
            val configUrl = appCtx.getPrefString(PreferKey.webDavUrl)?.trim()
            var url = if (configUrl.isNullOrEmpty()) defaultWebDavUrl else configUrl
            if (!url.endsWith("/")) url = "${url}/"
            AppConfig.webDavDir?.trim()?.let {
                if (it.isNotEmpty()) {
                    url = "${url}${it}/"
                }
            }
            return url
        }

    suspend fun upConfig() {
        kotlin.runCatching {
            authorization = null
            defaultBookWebDav = null
            val account = appCtx.getPrefString(PreferKey.webDavAccount)
            val password = appCtx.getPrefString(PreferKey.webDavPassword)
            if (!account.isNullOrEmpty() && !password.isNullOrEmpty()) {
                val mAuthorization = Authorization(account, password)
                val progressUrl = bookProgressUrl
                checkAuthorization(mAuthorization)
                WebDav(rootWebDavUrl, mAuthorization).makeAsDir()
                WebDav(bookProgressUrl, mAuthorization).makeAsDir()
                WebDav(exportsWebDavUrl, mAuthorization).makeAsDir()
                WebDav(bgWebDavUrl, mAuthorization).makeAsDir()
                val rootBooksUrl = "${rootWebDavUrl}books/"
                defaultBookWebDav = RemoteBookWebDav(rootBooksUrl, mAuthorization)
                authorizedProgressUrl = progressUrl
                authorization = mAuthorization
            }
        }
    }

    @Throws(WebDavException::class)
    private suspend fun checkAuthorization(authorization: Authorization) {
        if (!WebDav(rootWebDavUrl, authorization).check()) {
            appCtx.removePref(PreferKey.webDavPassword)
            appCtx.toastOnUi(R.string.webdav_application_authorization_error)
            throw WebDavException(appCtx.getString(R.string.webdav_application_authorization_error))
        }
    }

    @Throws(Exception::class)
    suspend fun getBackupNames(): ArrayList<String> {
        val names = arrayListOf<String>()
        authorization?.let {
            var files = WebDav(rootWebDavUrl, it).listFiles()
            files = files.sortedWith { o1, o2 ->
                AlphanumComparator.compare(o1.displayName, o2.displayName)
            }.reversed()
            files.forEach { webDav ->
                val name = webDav.displayName
                if (name.startsWith("backup")) {
                    names.add(name)
                }
            }
        } ?: throw NoStackTraceException("webDav没有配置")
        return names
    }

    @Throws(WebDavException::class)
    suspend fun restoreWebDav(name: String) {
        authorization?.let {
            val webDav = WebDav(rootWebDavUrl + name, it)
            val archive = File.createTempFile("webdav-restore-", ".zip", appCtx.cacheDir)
            try {
                webDav.downloadTo(archive.absolutePath, true)
                Restore.restoreOrThrow(appCtx, Uri.fromFile(archive))
            } finally {
                archive.delete()
            }
        }
    }

    suspend fun hasBackUp(backUpName: String): Boolean {
        authorization?.let {
            val url = "$rootWebDavUrl${backUpName}"
            return WebDav(url, it).exists()
        }
        return false
    }

    suspend fun lastBackUp(): Result<WebDavFile?> {
        return runCatchingCancellable {
            authorization?.let {
                var lastBackupFile: WebDavFile? = null
                WebDav(rootWebDavUrl, it).listFiles().reversed().forEach { webDavFile ->
                    if (webDavFile.displayName.startsWith("backup")) {
                        if (lastBackupFile == null
                            || webDavFile.lastModify > lastBackupFile.lastModify
                        ) {
                            lastBackupFile = webDavFile
                        }
                    }
                }
                lastBackupFile
            }
        }
    }

    /**
     * webDav备份
     * @param fileName 备份文件名
     */
    @Throws(Exception::class)
    suspend fun backUpWebDav(fileName: String) {
        val authorization = authorization ?: throw NoStackTraceException("webDav未配置或授权失败")
        if (!NetworkUtils.isAvailable()) throw NoStackTraceException("网络未连接")
        val putUrl = "$rootWebDavUrl$fileName"
        WebDav(putUrl, authorization).upload(Backup.zipFilePath)
        // 上传成功后清理同一设备的历史备份，只保留刚上传的这份
        kotlin.runCatching {
            pruneOldBackups(authorization, fileName)
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("清理旧备份失败\n${it.localizedMessage}", it)
        }
    }

    /**
     * 清理 WebDAV 上的历史备份，只保留最近 [AppConfig.webDavBackupKeepCount] 份。
     *
     * 阅读的备份名是 `backup<yyyy-MM-dd>-<deviceName>.zip`，每备份一次就新建一个文件，
     * 不同日期的不会互相覆盖，于是长期使用会不断累积（实测 4 个多月攒了 17 个）。
     *
     * 保留份数由「WebDAV 备份保留数量」设置控制，**默认 0 表示不自动清理**，
     * 需要用户显式填正整数才生效（填 1 即只保留最新一份）。
     * 默认不清理是为了避免存量用户升级后，历史备份在下一次备份时被一次性删掉。
     *
     * 顺序上先上传成功再清理，最坏情况只是多留一份（下次备份会再清），不会丢数据。
     * 失败只记日志，不影响备份本身。
     */
    private suspend fun pruneOldBackups(authorization: Authorization, currentFileName: String) {
        val keep = AppConfig.webDavBackupKeepCount
        if (keep <= 0) return
        val all = WebDav(rootWebDavUrl, authorization).listFiles()
            .filter { !it.isDir && it.displayName.startsWith("backup") && it.displayName.endsWith(".zip") }
            .sortedByDescending { it.displayName }
        // 先把本次刚上传的文件排除，再决定要删哪些。
        //
        // 不能直接 `all.drop(keep)`：服务器 PROPFIND 可能尚未列出刚上传的文件
        // （缓存/最终一致性），此时 all 里根本没有 currentFileName，
        // drop(keep) 会把旧备份当成「最新 N 份」保留下来，一份都不删，
        // 表现就是「设置填了 1，却还是两份」。
        // 排除 currentFileName 后，本次上传的文件无论如何都不会被删，
        // 剩余名额固定为 keep - 1 份历史备份。
        val others = all.filter { it.displayName != currentFileName }
        others.drop((keep - 1).coerceAtLeast(0)).forEach { file ->
            kotlin.runCatching {
                WebDav(file.path, authorization).delete()
            }
        }
    }

    /**
     * 获取云端所有背景名称
     */
    private suspend fun getAllBgWebDavFiles(): Result<List<WebDavFile>> {
        return kotlin.runCatching {
            if (!NetworkUtils.isAvailable())
                throw NoStackTraceException("网络未连接")
            authorization.let {
                it ?: throw NoStackTraceException("webDav未配置")
                WebDav(bgWebDavUrl, it).listFiles()
            }
        }
    }

    /**
     * 上传背景图片
     */
    suspend fun upBgs(files: Array<File>) {
        val authorization = authorization ?: throw NoStackTraceException("webDav未配置或授权失败")
        if (!NetworkUtils.isAvailable()) throw NoStackTraceException("网络未连接")
        val bgWebDavFiles = getAllBgWebDavFiles().getOrThrow()
            .map { it.displayName }
            .toSet()
        files.forEach {
            if (!bgWebDavFiles.contains(it.name) && it.exists()) {
                WebDav("$bgWebDavUrl${it.name}", authorization)
                    .upload(it)
            }
        }
    }

    /**
     * 下载背景图片
     */
    suspend fun downBgs() {
        val authorization = authorization ?: return
        if (!NetworkUtils.isAvailable()) return
        val bgWebDavFiles = getAllBgWebDavFiles().getOrThrow()
            .map { it.displayName }
            .toSet()
    }

    @Suppress("unused")
    suspend fun exportWebDav(byteArray: ByteArray, fileName: String) {
        if (!NetworkUtils.isAvailable()) return
        try {
            authorization?.let {
                // 如果导出的本地文件存在,开始上传
                val putUrl = webDavExportUrl(exportsWebDavUrl, fileName)
                WebDav(putUrl, it).upload(byteArray, FileUtils.getMimeType(fileName))
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav导出失败\n${e.localizedMessage}", e, true)
        }
    }

    suspend fun exportWebDav(uri: Uri, fileName: String) {
        if (!NetworkUtils.isAvailable()) return
        try {
            authorization?.let {
                // 如果导出的本地文件存在,开始上传
                val putUrl = webDavExportUrl(exportsWebDavUrl, fileName)
                WebDav(putUrl, it).upload(uri, FileUtils.getMimeType(fileName))
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav导出失败\n${e.localizedMessage}", e, true)
        }
    }

    suspend fun uploadBookProgress(
        book: Book,
        toast: Boolean = false,
        onSuccess: (() -> Unit)? = null
    ) {
        val authorization = authorization ?: return
        if (!AppConfig.syncBookProgress) return
        if (!NetworkUtils.isAvailable()) return
        try {
            val bookProgress = BookProgress(book)
            val json = GSON.toJson(bookProgress)
            val url = getProgressUrl(book.name, book.author)
            WebDav(url, authorization).upload(json.toByteArray(), "application/json")
            book.syncTime = System.currentTimeMillis()
            onSuccess?.invoke()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("上传进度失败\n${e.localizedMessage}", e, toast)
        }
    }

    suspend fun uploadBookProgress(bookProgress: BookProgress, onSuccess: (() -> Unit)? = null) {
        try {
            val authorization = authorization ?: return
            if (!AppConfig.syncBookProgress) return
            if (!NetworkUtils.isAvailable()) return
            val json = GSON.toJson(bookProgress)
            val url = getProgressUrl(bookProgress.name, bookProgress.author)
            WebDav(url, authorization).upload(json.toByteArray(), "application/json")
            onSuccess?.invoke()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("上传进度失败\n${e.localizedMessage}", e)
        }
    }

    private fun getProgressUrl(name: String, author: String): String {
        return bookProgressUrl + getProgressFileName(name, author)
    }

    private fun getProgressFileName(name: String, author: String): String {
        return UrlUtil.replaceReservedChar("${name}_${author}".normalizeFileName()) + ".json"
    }

    internal suspend fun syncEnhancedProgress(
        local: BookProgress, pendingTime: Long?, current: () -> Boolean
    ): ProgressResult? {
        val auth = authorization ?: return null
        if (!NetworkUtils.isAvailable() || !current()) return null
        val url = getProgressUrl(local.name, local.author)
        fun valid() = auth === authorization && current() && authorizedProgressUrl == bookProgressUrl &&
            url == getProgressUrl(local.name, local.author) &&
            auth.username == appCtx.getPrefString(PreferKey.webDavAccount) &&
            auth.password == appCtx.getPrefString(PreferKey.webDavPassword)
        if (!valid()) return null
        val file = WebDav(url, auth)
        val remote = try {
            file.downloadForUpdate()
        } catch (e: WebDavException) {
            if (e.responseCode != 404) throw e
            null
        }
        if (!valid()) return null
        val cloud = remote?.let { parseEnhancedProgress(it.bytes, local.name, local.author) }
        val decision = progressDecision(local, cloud, pendingTime, System.currentTimeMillis(), remote?.modifiedAt)
        if (decision == ProgressResult.Uploaded) {
            val condition = if (remote == null) "If-None-Match" to "*" else remote.condition
            if (!valid()) return null
            file.upload(GSON.toJson(local).toByteArray(), "application/json", condition)
        }
        return decision.takeIf { valid() }
    }

    /**
     * 获取书籍进度
     */
    suspend fun getBookProgress(book: Book): BookProgress? {
        val url = getProgressUrl(book.name, book.author)
        kotlin.runCatching {
            val authorization = authorization ?: return null
            WebDav(url, authorization).download().let { byteArray ->
                val json = String(byteArray)
                if (json.isJson()) {
                    return GSON.fromJsonObject<BookProgress>(json).getOrNull()
                }
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            AppLog.put("获取书籍进度失败\n${it.localizedMessage}", it)
        }
        return null
    }

    suspend fun downloadAllBookProgress() {
        val authorization = authorization ?: return
        if (!NetworkUtils.isAvailable()) return
        val enhanced = AppConfig.syncBookProgressPlus
        val progressUrl = bookProgressUrl
        fun current() = this.authorization === authorization &&
            progressUrl == authorizedProgressUrl && progressUrl == bookProgressUrl &&
            AppConfig.syncBookProgress && AppConfig.syncBookProgressPlus == enhanced &&
            authorization.username == appCtx.getPrefString(PreferKey.webDavAccount) &&
            authorization.password == appCtx.getPrefString(PreferKey.webDavPassword)
        if (!current()) return
        val bookProgressFiles = WebDav(progressUrl, authorization).listFiles()
        val map = hashMapOf<String, WebDavFile>()
        bookProgressFiles.forEach {
            map[it.displayName] = it
        }
        appDb.bookDao.all.forEach { book ->
            if (!current()) return
            val progressFileName = getProgressFileName(book.name, book.author)
            // WebDav.listFiles decodes display names. Only the request URL is escaped.
            val webDavFile = if (enhanced) {
                map["${book.name}_${book.author}".normalizeFileName() + ".json"]
            } else map[progressFileName]
            if (webDavFile == null) return@forEach
            if (webDavFile.lastModify <= book.syncTime) {
                //本地同步时间大于上传时间不用同步
                return@forEach
            }
            val progress = if (enhanced) {
                if (EnhancedProgressSync.hasPendingChange(book)) return@forEach
                runCatchingCancellable {
                    val bytes = WebDav(progressUrl + progressFileName, authorization).download()
                    parseEnhancedProgress(bytes, book.name, book.author)
                }.onFailure {
                    AppLog.put("获取书籍进度失败\n${it.localizedMessage}", it)
                }.getOrNull() ?: return@forEach
            } else getBookProgress(book) ?: return@forEach
            // A later chapter alone cannot establish freshness after a backward turn.
            val now = System.currentTimeMillis()
            if (enhanced && (progress.durChapterTime <= book.durChapterTime ||
                    progress.durChapterTime > now)) return@forEach
            if (progress.durChapterIndex < book.durChapterIndex ||
                (progress.durChapterIndex == book.durChapterIndex && progress.durChapterPos <= book.durChapterPos)
            ) return@forEach
            // The reader can change position or switch sync modes while the GET is in flight.
            appDb.runInTransaction {
                val latest = appDb.bookDao.getBook(book.bookUrl) ?: return@runInTransaction
                if (!current() || latest.syncTime != book.syncTime ||
                    BookProgress(latest) != BookProgress(book) || EnhancedProgressSync.hasPendingChange(latest)
                ) return@runInTransaction
                latest.durChapterIndex = progress.durChapterIndex
                latest.durChapterPos = progress.durChapterPos
                latest.durChapterTitle = progress.durChapterTitle
                latest.durChapterTime = progress.durChapterTime
                latest.syncTime = now
                latest.update()
            }
        }
    }

}
