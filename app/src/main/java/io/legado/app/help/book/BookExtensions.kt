@file:Suppress("unused")

package io.legado.app.help.book

import android.net.Uri
import androidx.core.net.toUri
import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.BaseBook
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.RuleBigDataHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.model.localBook.RestoredLocalBooks
import io.legado.app.ui.main.bookshelf.BookListImportCoordinator
import io.legado.app.utils.FileDoc
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.exists
import io.legado.app.utils.find
import io.legado.app.utils.inputStream
import io.legado.app.utils.isUri
import io.legado.app.utils.normalizeFileName
import io.legado.app.utils.toastOnUi
import splitties.init.appCtx
import java.io.File
import java.time.LocalDate
import java.time.Period.between
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min


val Book.isAudio: Boolean
    get() = isType(BookType.audio)

val Book.isVideo: Boolean
    get() = isType(BookType.video)

val Book.isImage: Boolean
    get() = isType(BookType.image)

val Book.isLocal: Boolean
    get() {
        if (type == 0) {
            return origin == BookType.localTag || origin.startsWith(BookType.webDavTag)
        }
        return isType(BookType.local)
    }

val Book.isLocalTxt: Boolean
    get() = isLocal && originName.endsWith(".txt", true)

val Book.isEpub: Boolean
    get() = isLocal && originName.endsWith(".epub", true)

val Book.isUmd: Boolean
    get() = isLocal && originName.endsWith(".umd", true)

val Book.isPdf: Boolean
    get() = isLocal && originName.endsWith(".pdf", true)

val Book.isMobi: Boolean
    get() = isLocal && (originName.endsWith(".mobi", true) ||
            originName.endsWith(".azw3", true) ||
            originName.endsWith(".azw", true))

val Book.isOnLineTxt: Boolean
    get() = !isLocal && isType(BookType.text)

val Book.isWebFile: Boolean
    get() = isType(BookType.webFile)

val Book.isUpError: Boolean
    get() = isType(BookType.updateError)

val Book.isArchive: Boolean
    get() = isType(BookType.archive)

val Book.isNotShelf: Boolean
    get() = isType(BookType.notShelf)

val Book.isImporting: Boolean
    get() = isType(BookType.importing)

val Book.isImportFailed: Boolean
    get() = isType(BookType.importFailed)

val Book.isImportPending: Boolean
    get() = isType(BookType.importing) || isType(BookType.importFailed)

val Book.archiveName: String
    get() {
        if (!isArchive) throw NoStackTraceException("Book is not deCompressed from archive")
        // local_book::archive.rar
        // webDav::https://...../archive.rar
        val archivePath = origin.substringAfter("::").let {
            if (origin.startsWith(BookType.webDavTag)) CustomUrl(it).getUrl() else it
        }
        return archivePath.substringAfterLast("/")
    }

fun Book.contains(word: String?): Boolean {
    if (word.isNullOrEmpty()) {
        return true
    }
    return name.contains(word)
            || author.contains(word)
            || originName.contains(word)
            || origin.contains(word)
            || kind?.contains(word) == true
            || intro?.contains(word) == true
}

private val localUriCache by lazy {
    ConcurrentHashMap<String, Uri>()
}

fun Book.getLocalUri(): Uri {
    if (!isLocal) {
        throw NoStackTraceException("不是本地书籍")
    }
    var uri = localUriCache[bookUrl]
    if (RestoredLocalBooks.hasMapping(this)) {
        RestoredLocalBooks.selectedUri(this)?.let { return it }
        if (uri != null && RestoredLocalBooks.matchesMapping(this, uri)) return uri
        val file = RestoredLocalBooks.verifiedFile(this)
            ?: throw NoStackTraceException(appCtx.getString(R.string.restored_local_book_unavailable))
        return Uri.fromFile(file).also { cacheLocalUri(it) }
    }
    if (uri != null) return uri
    uri = if (bookUrl.isUri()) {
        bookUrl.toUri()
    } else {
        Uri.fromFile(File(bookUrl))
    }
    LocalBookStorage.legacyFile(this)?.let { source ->
        if (LocalBookStorage.wasMoved(source)) {
            val moved = LocalBookStorage.resolveMovedFile(source) ?: return uri
            return Uri.fromFile(moved).also { cacheLocalUri(it) }
        }
    }
    //先检测uri是否有效,这个比较快
    uri.inputStream(appCtx).getOrNull()?.use {
        cacheLocalUri(uri)
    }?.let {
        return uri
    }
    //不同的设备书籍保存路径可能不一样, uri无效时尝试寻找当前保存路径下的文件
    //bookUrl 关联章节和标注，找到新路径后只更新运行时 URI 缓存
    val defaultBookDir = AppConfig.defaultBookTreeUri
    val importBookDir = AppConfig.importBookPath

    // 查找书籍保存目录
    if (!defaultBookDir.isNullOrBlank()) {
        val treeUri = defaultBookDir.toUri()
        val treeFileDoc = FileDoc.fromUri(treeUri, true)
        if (!treeFileDoc.exists()) {
            appCtx.toastOnUi("书籍保存目录失效，请重新设置！")
        } else {
            val fileDoc = treeFileDoc.find(originName, 5, 100)
            if (fileDoc != null) {
                cacheLocalUri(fileDoc.uri)
                return fileDoc.uri
            }
        }
    }

    // 查找添加本地选择的目录（应用目录标记需解析到真实存储目录）
    val resolvedImportDir = LocalBookStorage.resolveFolder(importBookDir)
    if (!resolvedImportDir.isNullOrBlank() && defaultBookDir != resolvedImportDir) {
        val treeUri = if (resolvedImportDir.isUri()) {
            resolvedImportDir.toUri()
        } else {
            Uri.fromFile(File(resolvedImportDir))
        }
        val treeFileDoc = FileDoc.fromUri(treeUri, true)
        val fileDoc = treeFileDoc.find(originName, 5, 100)
        if (fileDoc != null) {
            cacheLocalUri(fileDoc.uri)
            return fileDoc.uri
        }
    }

    cacheLocalUri(uri)
    return uri
}


fun Book.getArchiveUri(): Uri? {
    // A book payload contains the extracted file only. It cannot establish ownership of an archive.
    if (RestoredLocalBooks.hasMapping(this)) return null
    if (isArchive && LocalBookStorage.legacyFile(this) != null) {
        val source = File(LocalBookStorage.legacyDir, archiveName)
        if (LocalBookStorage.wasMoved(source)) {
            return LocalBookStorage.resolveMovedFile(source)?.let(Uri::fromFile)
        }
        if (source.isFile) return Uri.fromFile(source)
    }
    val defaultBookDir = AppConfig.defaultBookTreeUri
    return if (isArchive && !defaultBookDir.isNullOrBlank()) {
        FileDoc.fromUri(defaultBookDir.toUri(), true)
            .find(archiveName)?.uri
    } else {
        null
    }
}

fun Book.cacheLocalUri(uri: Uri) {
    localUriCache[bookUrl] = uri
}

fun Book.removeLocalUriCache() {
    localUriCache.remove(bookUrl)
}

fun Book.getRemoteUrl(): String? {
    if (origin.startsWith(BookType.webDavTag)) {
        return origin.substring(BookType.webDavTag.length)
    }
    return null
}

fun Book.setType(@BookType.Type vararg types: Int) {
    type = 0
    addType(*types)
}

fun Book.addType(@BookType.Type vararg types: Int) {
    types.forEach {
        type = type or it
    }
}

fun Book.removeType(@BookType.Type vararg types: Int) {
    types.forEach {
        type = type and it.inv()
    }
}

fun Book.removeAllBookType() {
    removeType(BookType.allBookType)
}

fun Book.clearType() {
    type = 0
}

fun Book.isType(@BookType.Type bookType: Int): Boolean = type and bookType > 0

fun Book.upType() {
    if (type < 4) {
        type = when (type) {
            BookSourceType.image -> BookType.image
            BookSourceType.audio -> BookType.audio
            BookSourceType.file -> BookType.webFile
            else -> BookType.text
        }
        if (origin == BookType.localTag || origin.startsWith(BookType.webDavTag)) {
            type = type or BookType.local
        }
    }
}

fun Book.sync(currentBook: Book, toc: List<BookChapter>) {
    val chapterIndex = BookHelp.getDurChapter(currentBook, toc)
    currentBook.updateTo(this)
    if (toc.isEmpty()) return
    if (bookUrl == currentBook.bookUrl && toc.size == currentBook.totalChapterNum) {
        // 在书架更新事务替换旧目录前比较正文 URL，保留尚未读过的更新标记。
        lastCheckCount = currentBook.lastCheckCount
        if (lastCheckCount == 0) {
            val previous = appDb.bookChapterDao.getContentUrls(bookUrl).toHashSet()
            if (previous.isNotEmpty() && previous.size == toc.count { !it.isVolume }) {
                lastCheckCount = toc.count { !it.isVolume && it.url !in previous }
                if (lastCheckCount > 0) latestChapterTime = lastCheckTime
            }
        }
    }
    durChapterIndex = chapterIndex
    durChapterTitle = toc[chapterIndex].getDisplayTitle(
        ContentProcessor.get(this).getTitleReplaceRules(),
        getUseReplaceRule(),
        replaceBook = toReplaceBook()
    )
}

fun Book.update() {
    appDb.bookDao.updatePreservingCustomCoverUrl(this)
}

fun Book.savePreservingCustomCoverUrl() {
    if (appDb.bookDao.has(bookUrl)) {
        appDb.bookDao.updatePreservingCustomCoverUrl(this)
    } else {
        // 加入书架时若顶掉了同名同作者的导入占位书，停掉占位书自己的后台搜索
        val replacedImporting = appDb.bookDao.getReplacedImportingBookUrl(name, author, bookUrl)
        appDb.bookDao.insert(this)
        if (replacedImporting != null) {
            BookListImportCoordinator.cancelImport(listOf(replacedImporting))
        }
    }
}

fun Book.primaryStr(): String {
    return origin + bookUrl
}

fun Book.updateTo(newBook: Book): Book {
    newBook.durChapterIndex = durChapterIndex
    newBook.durChapterTitle = durChapterTitle
    newBook.durVolumeIndex = durVolumeIndex
    newBook.chapterInVolumeIndex = chapterInVolumeIndex
    newBook.durChapterPos = durChapterPos
    newBook.durChapterTime = durChapterTime
    newBook.group = group
    newBook.order = order
    newBook.customCoverUrl = customCoverUrl
    newBook.persistedCoverUrl = persistedCoverUrl
    newBook.customIntro = customIntro
    newBook.customTag = customTag
    newBook.canUpdate = canUpdate
    newBook.readConfig = readConfig
    newBook.syncTime = syncTime
    newBook.type = (newBook.type and BookType.allBookType) or
        (type and BookType.allBookType.inv())
    val variableMap = variableMap.toMutableMap()
    variableMap.keys.removeIf {
        newBook.hasVariable(it)
    }
    newBook.variableMap.putAll(variableMap)
    newBook.variable = GSON.toJson(newBook.variableMap)
    return newBook
}

fun Book.hasVariable(key: String): Boolean {
    return variableMap.contains(key) || RuleBigDataHelp.hasBookVariable(bookUrl, key)
}

fun Book.getFolderNameNoCache(): String {
    return name.replace(AppPattern.fileNameRegex, "").let {
        it.substring(0, min(9, it.length)) + MD5Utils.md5Encode16(bookUrl)
    }
}

fun Book.getBookSource(): BookSource? {
    return appDb.bookSourceDao.getBookSource(origin)
}

fun Book.isLocalModified(): Boolean {
    return isLocal && LocalBook.getLastModified(this).getOrDefault(0L) > latestChapterTime
}

fun Book.releaseHtmlData() {
    infoHtml = null
    tocHtml = null
}

fun Book.isSameNameAuthor(other: Any?): Boolean {
    if (other is BaseBook) {
        return name == other.name && author == other.author
    }
    return false
}

private const val EXPORT_NAME_BYTES = 200
private const val EXPORT_TAIL_BYTES = 48
private val exportControlChars = Regex("""[\x00-\x08\x0B\x0C\x0E-\x1F\x7F-\x9F]""")
private val exportLineBreaks = Regex(""" *[\r\n\t\u2028\u2029]+ *""")
private val reservedExportName = Regex("""CON|PRN|AUX|NUL|(?:COM|LPT)[1-9]""", RegexOption.IGNORE_CASE)

private fun String.cleanExportPart() = replace(exportControlChars, "")
    .replace(exportLineBreaks, " ")
    .trim { it.isWhitespace() || it == '.' }

// Keep the existing underscore mapping for exports without changing cache or sync keys.
internal fun normalizeExportFileName(name: String, suffix: String = "", fallback: String = "book"): String {
    var base = name.cleanExportPart().normalizeFileName().ifEmpty { fallback }
    val stem = base.substringBefore('.').trimEnd()
    if (reservedExportName.matches(stem)) base = stem + "_" + base.substring(stem.length)
    val extension = suffix.cleanExportPart().normalizeFileName()
    val fileName = if (extension.isEmpty()) base else "$base.$extension"

    // Leave space for PDF staging names. Keep the volume number and extension at the end,
    // and distinguish long names whose only difference is in the discarded middle.
    val bytes = fileName.encodeToByteArray()
    if (bytes.size <= EXPORT_NAME_BYTES) return fileName
    val marker = "-${MD5Utils.md5Encode16(fileName)}-"
    var head = EXPORT_NAME_BYTES - marker.length - EXPORT_TAIL_BYTES
    var tail = bytes.size - EXPORT_TAIL_BYTES
    // Neither cut may split a UTF-8 code point.
    while ((bytes[head].toInt() and 0xc0) == 0x80) head--
    while ((bytes[tail].toInt() and 0xc0) == 0x80) tail++
    return bytes.decodeToString(endIndex = head) + marker + bytes.decodeToString(startIndex = tail)
}

internal fun parseExportFileNameResult(result: Any?): String? {
    return result?.toString()?.takeIf { it.cleanExportPart().isNotEmpty() }
}

fun Book.getExportFileName(suffix: String): String {
    val default = normalizeExportFileName("$name 作者：${getRealAuthor()}", suffix)
    val jsStr = AppConfig.bookExportFileName
    if (jsStr.isNullOrBlank()) {
        return default
    }
    val bindings = buildScriptBindings { bindings ->
        bindings["epubIndex"] = ""// 兼容老版本,修复可能存在的错误
        bindings["name"] = name
        bindings["author"] = getRealAuthor()
    }
    return kotlin.runCatching {
        val customName = parseExportFileNameResult(RhinoScriptEngine.eval(jsStr, bindings))
            ?: return@runCatching default
        normalizeExportFileName(customName, suffix)
    }.onFailure {
        AppLog.put("导出书名规则错误,使用默认规则\n${it.localizedMessage}", it)
    }.getOrDefault(default)
}

/**
 * 获取分割文件后的文件名
 */
fun Book.getExportFileName(
    suffix: String,
    epubIndex: Int,
    jsStr: String? = AppConfig.episodeExportFileName
): String {
    // 默认规则
    val default = normalizeExportFileName(
        "$name 作者：${getRealAuthor()} [${epubIndex}]",
        suffix,
    )
    if (jsStr.isNullOrBlank()) {
        return default
    }
    val bindings = buildScriptBindings { bindings ->
        bindings["name"] = name
        bindings["author"] = getRealAuthor()
        bindings["epubIndex"] = epubIndex
    }
    return kotlin.runCatching {
        val customName = parseExportFileNameResult(RhinoScriptEngine.eval(jsStr, bindings))
            ?: return@runCatching default
        normalizeExportFileName(customName, suffix)
    }.onFailure {
        AppLog.put("导出书名规则错误,使用默认规则\n${it.localizedMessage}", it)
    }.getOrDefault(default)
}

// 根据当前日期计算章节总数
fun Book.simulatedTotalChapterNum(): Int {
    return if (readSimulating()) {
        val currentDate = LocalDate.now()
        val daysPassed = between(config.startDate ?: currentDate, currentDate).days + 1
        // 计算当前应该解锁到哪一章
        val chaptersToUnlock =
            max(0, (config.startChapter ?: 0) + (daysPassed * config.dailyChapters))
        min(totalChapterNum, chaptersToUnlock)
    } else {
        totalChapterNum
    }
}

fun Book.readSimulating(): Boolean {
    return config.readSimulating
}

fun Book.readProgress(): Float? {
    if (durChapterIndex == 0 && durChapterPos == 0) return null
    val chapterCount = simulatedTotalChapterNum()
    if (chapterCount <= 1) return 1f
    val lastChapterIndex = chapterCount - 1
    return (durChapterIndex.toFloat() / lastChapterIndex).coerceIn(0f, 1f)
}

fun tryParesExportFileName(jsStr: String): Boolean {
    val bindings = buildScriptBindings { bindings ->
        bindings["name"] = "name"
        bindings["author"] = "author"
        bindings["epubIndex"] = "epubIndex"
    }
    return runCatching {
        parseExportFileNameResult(RhinoScriptEngine.eval(jsStr, bindings)) != null
    }.getOrDefault(false)
}
