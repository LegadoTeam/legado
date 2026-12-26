package io.legado.app.help.storage

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.net.Uri
import android.graphics.Typeface
import androidx.documentfile.provider.DocumentFile
import com.google.gson.JsonElement
import io.legado.app.BuildConfig
import io.legado.app.R
import io.legado.app.constant.AppConst.androidId
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookHighlight
import io.legado.app.data.entities.BookMemo
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceBlacklist
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.HighlightRule
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.ReadRecord
import io.legado.app.data.entities.mergeRestoredReadRecord
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.RssStar
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.entities.Server
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppCacheManager
import io.legado.app.help.AppWebDav
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.HighlightStyle
import io.legado.app.help.LauncherIconHelp
import io.legado.app.help.book.isImportPending
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.normalizeLegacyPersistedCover
import io.legado.app.help.book.upType
import io.legado.app.help.config.BookshelfReadProgressMode
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ReplacePreviewConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.ui.main.bookshelf.BookListImportCoordinator
import io.legado.app.help.http.CookieStore
import io.legado.app.lib.theme.WallpaperTheme
import io.legado.app.model.VideoPlay.VIDEO_PREF_NAME
import io.legado.app.model.AutoTask
import io.legado.app.model.BookCover
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.model.localBook.LocalBook
import io.legado.app.service.AutoTaskScheduler
import io.legado.app.ui.font.installFontFile
import io.legado.app.utils.ACache
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.GSONStrict
import io.legado.app.utils.LogUtils
import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.externalFiles
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.openInputStream
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.FileInputStream
import java.util.UUID

internal fun parseCookieBackup(json: String): List<Cookie> {
    return GSONStrict.fromJsonArray<JsonElement>(json).getOrThrow().map { element ->
        require(element.isJsonObject)
        val url = element.asJsonObject.get("url")
        val cookie = element.asJsonObject.get("cookie")
        require(url != null && url.isJsonPrimitive && url.asJsonPrimitive.isString)
        require(cookie != null && cookie.isJsonPrimitive && cookie.asJsonPrimitive.isString)
        Cookie(url.asString.also { require(it.isNotBlank()) }, cookie.asString)
    }
}

private val runtimeSourceCachePrefixes = arrayOf(
    "v_",
    "userInfo_",
    "loginHeader_",
    "sourceVariable_",
    "infoMap_",
)

internal fun isRuntimeSourceCacheKey(key: String): Boolean {
    return runtimeSourceCachePrefixes.any { prefix ->
        key.startsWith(prefix) && key.length > prefix.length
    }
}

internal fun parseRuntimeSourceCacheBackup(json: String): List<Cache> {
    val latestByKey = linkedMapOf<String, Cache>()
    GSONStrict.fromJsonArray<JsonElement>(json).getOrThrow().forEach { element ->
        require(element.isJsonObject)
        val objectElement = element.asJsonObject
        val keyElement = objectElement.get("key")
        require(keyElement != null && keyElement.isJsonPrimitive && keyElement.asJsonPrimitive.isString)
        val key = keyElement.asString
        require(isRuntimeSourceCacheKey(key))

        val valueElement = objectElement.get("value")
        require(
            valueElement != null && (valueElement.isJsonNull ||
                (valueElement.isJsonPrimitive && valueElement.asJsonPrimitive.isString))
        )
        val deadlineElement = objectElement.get("deadline")
        require(
            deadlineElement != null && deadlineElement.isJsonPrimitive &&
                deadlineElement.asJsonPrimitive.isNumber
        )
        val deadline = deadlineElement.asJsonPrimitive.asString.toLongOrNull()
            ?: throw IllegalArgumentException("deadline must be an integer")
        require(deadline >= 0L)
        latestByKey[key] = Cache(
            key = key,
            value = if (valueElement.isJsonNull) null else valueElement.asString,
            deadline = deadline,
        )
    }
    return latestByKey.values.toList()
}

/**
 * 恢复
 */
object Restore {

    private const val TAG = "Restore"

    suspend fun restore(context: Context, uri: Uri) {
        kotlin.runCatching {
            restoreOrThrow(context, uri)
        }.onFailure {
            if (it is CancellationException) throw it
            appCtx.toastOnUi("恢复备份出错\n${it.localizedMessage}")
            AppLog.put("恢复备份出错\n${it.localizedMessage}", it)
        }
    }

    suspend fun restoreOrThrow(
        context: Context,
        uri: Uri,
        lanTransfer: Boolean = false,
        backupPassword: String? = null,
    ) = backupRestoreMutex.withLock {
        LogUtils.d(TAG, "开始恢复备份 uri:$uri")
        val restorePath = if (lanTransfer) {
            File(context.cacheDir, "lan_backup/restore/${UUID.randomUUID()}").absolutePath
        } else {
            Backup.backupPath
        }
        try {
            extractBackup(context, uri, restorePath, lanTransfer)
            restoreUnpacked(restorePath, lanTransfer, backupPassword ?: LocalConfig.password)
            if (backupPassword != null) LocalConfig.password = backupPassword
        } finally {
            FileUtils.delete(restorePath)
        }
    }

    private fun extractBackup(
        context: Context,
        uri: Uri,
        targetPath: String,
        lanTransfer: Boolean,
    ) {
        FileUtils.delete(targetPath)
        val directory = File(targetPath)
        check(directory.mkdirs() || directory.isDirectory)
        val available = directory.usableSpace - MIN_FREE_SPACE_BYTES
        require(available > 0) { "恢复空间不足" }
        val ignoreBooks = BackupConfig.ignoreLocalBook
        val input = if (uri.isContentScheme()) {
            DocumentFile.fromSingleUri(context, uri)!!.openInputStream()!!
        } else {
            File(uri.path!!).inputStream()
        }
        input.use {
            ZipUtils.unZipBackup(
                it, directory,
                if (lanTransfer) minOf(available, LAN_BACKUP_MAX_UNCOMPRESSED_BYTES) else available,
                if (lanTransfer) LAN_BACKUP_MAX_ENTRIES else Int.MAX_VALUE
            ) { entry -> !ignoreBooks || !entry.startsWith("$localBookBackupDirectory/") }
        }
        val hasBackupData = directory.walkTopDown().any {
            it.isFile && it.length() > 0L && isBackupRestoreEntry(it.relativeTo(directory).invariantSeparatorsPath)
        }
        require(hasBackupData) { context.getString(R.string.wrong_format) }
    }

    suspend fun restoreLocked(path: String, lanTransfer: Boolean = false) {
        backupRestoreMutex.withLock {
            restoreUnpacked(path, lanTransfer, LocalConfig.password)
        }
    }

    private suspend fun restoreUnpacked(path: String, lanTransfer: Boolean, password: String?) {
        val root = File(path)
        val bookBytes = localBookRestoreBytes(root)
        if (lanTransfer || bookBytes != 0L) {
            LanBackupTransfer.requireRestoreMediaSpace(
                appCtx, root, includeBackgrounds = !BackupConfig.ignoreReadConfig, extraBytes = bookBytes
            )
        }
        val bookshelf = File(root, "bookshelf.json")
        val restoredBooks = if (bookshelf.isFile) {
            val books = checkNotNull(fileToListT<Book>(path, bookshelf.name)) { "无法读取书架备份" }
            books.filterNot { it.isImportPending }.onEach { it.upType() }
                .filterNot { BackupConfig.ignoreLocalBook && it.isLocal }
        } else {
            emptyList()
        }
        suspend fun restoreContent() {
            if (restoredBooks.isNotEmpty()) {
                BookListImportCoordinator.withImportStartsPaused {
                    restore(path, lanTransfer, password, restoredBooks)
                    BookListImportCoordinator.clearRestoredImportPlaceholders()
                }
            } else {
                restore(path, lanTransfer, password, restoredBooks)
            }
        }
        if (lanTransfer) {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                restoreContent()
            }
        } else {
            restoreContent()
        }
        LocalConfig.lastBackup = System.currentTimeMillis()
    }

    private suspend fun restore(
        path: String,
        lanTransfer: Boolean,
        password: String?,
        restoredBooks: List<Book>,
    ) {
        val aes = BackupAES(password)
        val backupRoot = File(path)
        // Only an absent config skips migration. An empty legacy snapshot still supplies defaults.
        val restoredPreferences = readPreferenceSnapshot(appCtx, path, "config")
        val restoredIgnoreConfig = restoredPreferences?.get(BackupConfig.ignoreConfigBackupKey) as? String
        val restoredVideoPreferences = readPreferenceSnapshot(appCtx, path, "videoConfig")
        val restoredCookies = if (!lanTransfer && !BackupConfig.ignoreCookies) {
            File(path, BackupConfig.cookieFileName).takeIf { it.exists() }?.let { file ->
                if (password.isNullOrBlank()) {
                    throw NoStackTraceException(
                        appCtx.getString(R.string.cookie_backup_password_required)
                    )
                }
                parseCookieBackup(aes.decryptStr(file.readText()))
            }
        } else {
            null
        }
        val restoredRuntimeSourceCaches = if (!lanTransfer &&
            !BackupConfig.ignoreSourceVariables
        ) {
            File(path, BackupConfig.runtimeSourceCacheFileName).takeIf { it.exists() }?.let { file ->
                if (password.isNullOrBlank()) {
                    throw NoStackTraceException(
                        appCtx.getString(R.string.source_variables_backup_password_required)
                    )
                }
                val raw = file.readText()
                val json = if (raw.isJsonArray()) {
                    raw
                } else {
                    aes.decryptStr(raw)
                }
                parseRuntimeSourceCacheBackup(json)
            }
        } else {
            null
        }
        val restoredAutoTasks = fileToListT<AutoTaskRule>(path, "autoTask.json")
        // 校验完成后停止后台导入；仅在恢复成功后清理仍存在的占位书。
        if (restoredBooks.isNotEmpty()) BookListImportCoordinator.cancelAllImports()
        val fontPaths = if (BackupConfig.ignoreReadConfig) emptyMap() else {
            restoreReadingFonts(backupRoot, appCtx.externalFiles)
        }
        val restoredBookUrls = hashSetOf<String>()
        restoredBooks.takeIf { it.isNotEmpty() }?.let {
            it.forEach { book ->
                if (lanTransfer) book.variable = null
                book.normalizeLegacyPersistedCover()
                book.customCoverUrl = book.customCoverUrl?.let { coverPath ->
                    remapRestoredCoverPath(coverPath, backupRoot, appCtx.externalFiles)
                }
                book.persistedCoverUrl = book.persistedCoverUrl?.let { coverPath ->
                    remapRestoredCoverPath(coverPath, backupRoot, appCtx.externalFiles)
                }
            }
            it.filter { book -> book.isLocal }
                .forEach { book ->
                    book.coverUrl = LocalBook.getCoverPath(book)
                }
            val newBooks = arrayListOf<Book>()
            val ignoreLocalBook = BackupConfig.ignoreLocalBook
            if (!ignoreLocalBook) restoreLocalBooks(it, backupRoot)
            it.forEach { book ->
                restoredBookUrls.add(book.bookUrl)
                if (lanTransfer) {
                    appDb.bookDao.upsertPreservingVariable(book)
                    return@forEach
                }
                if (appDb.bookDao.has(book.bookUrl)) {
                    try {
                        appDb.bookDao.update(book)
                    } catch (_: SQLiteConstraintException) {
                        appDb.bookDao.insert(book)
                    }
                } else {
                    newBooks.add(book)
                }
            }
            appDb.bookDao.insert(*newBooks.toTypedArray())
        }
        fileToListT<BookMemo>(path, "bookMemo.json")?.let { memos ->
            appDb.bookMemoDao.restore(memos.filter { it.bookUrl in restoredBookUrls })
        }
        fileToListT<Bookmark>(path, "bookmark.json")?.let {
            appDb.bookmarkDao.insert(*it.toTypedArray())
        }
        fileToListT<BookHighlight>(path, "highlight.json")?.let { highlights ->
            kotlin.runCatching {
                applyLegacyHighlightStyles(File(path, "highlight.json").readText(), highlights)
                if (fontPaths.isNotEmpty()) {
                    highlights.forEach { it.style = remapReadingFonts(it.style.orEmpty(), fontPaths) }
                }
                applyLegacyHighlightOwners(highlights)
                appDb.bookHighlightDao.insert(*highlights.toTypedArray())
            }.onFailure {
                AppLog.put("恢复高亮出错\n${it.localizedMessage}", it)
            }
        }
        fileToListT<HighlightRule>(path, "highlightRule.json")?.let { rules ->
            kotlin.runCatching {
                if (fontPaths.isNotEmpty()) {
                    rules.forEach { it.style = remapReadingFonts(it.style.orEmpty(), fontPaths) }
                }
                appDb.highlightRuleDao.replaceAll(rules.map(HighlightRule::normalizeForRestore))
            }.onFailure {
                AppLog.put("恢复高亮规则出错\n${it.localizedMessage}", it)
            }
        }
        fileToListT<BookGroup>(path, "bookGroup.json")?.let { groups ->
            // 分组连同 order 原样恢复，「导入中」「导入失败」与「全部」同样处理
            groups.forEach { group ->
                group.cover = group.cover?.let { coverPath ->
                    remapRestoredCoverPath(coverPath, backupRoot, appCtx.externalFiles)
                }
            }
            if (groups.isNotEmpty()) {
                appDb.bookGroupDao.insert(*groups.toTypedArray())
            }
            runCatching {
                // 老备份里没有这两个分组时补建，位置走默认（「全部」之后）或一次性迁移
                AppDatabase.insertDefaultImportGroups(appDb.openHelper.writableDatabase)
            }.onFailure {
                AppLog.put("恢复备份后重建书单导入分组失败\n" + it.localizedMessage, it)
            }
        }
        restoreBookSourcesAndBlacklist(path)
        fileToListT<RssSource>(path, "rssSources.json")?.let {
            appDb.rssSourceDao.insert(*it.toTypedArray())
        }
        fileToListT<RssStar>(path, "rssStar.json")?.let {
            appDb.rssStarDao.insert(*it.toTypedArray())
        }
        fileToListT<ReplaceRule>(path, "replaceRule.json")?.let {
            val insertedIds = appDb.replaceRuleDao.insert(*it.toTypedArray())
            ReplacePreviewConfig.saveImportedSamples(it, insertedIds, clearMissing = true)
        }
        fileToListT<SearchKeyword>(path, "searchHistory.json")?.let {
            appDb.searchKeywordDao.insert(*it.toTypedArray())
        }
        fileToListT<RuleSub>(path, "sourceSub.json")?.let {
            appDb.ruleSubDao.insert(*it.toTypedArray())
        }
        fileToListT<TxtTocRule>(path, "txtTocRule.json")?.let {
            appDb.txtTocRuleDao.insert(*it.toTypedArray())
        }
        fileToListT<HttpTTS>(path, "httpTTS.json")?.let {
            appDb.httpTTSDao.insert(*it.toTypedArray())
        }
        fileToListT<DictRule>(path, "dictRule.json")?.let {
            appDb.dictRuleDao.insert(*it.toTypedArray())
        }
        fileToListT<KeyboardAssist>(path, "keyboardAssists.json")?.let {
            appDb.keyboardAssistsDao.deleteAll() //先删除所有,保证和备份数据一样
            appDb.keyboardAssistsDao.insert(*it.toTypedArray())
        }
        fileToListT<ReadRecord>(path, "readRecord.json")?.let {
            it.forEach { readRecord ->
                // Older backups omitted the device id; treat them as local records.
                val normalizedRecord = if (readRecord.deviceId.isBlank()) {
                    readRecord.copy(deviceId = androidId)
                } else {
                    readRecord
                }
                val restoredRecord = normalizedRecord.copy(coverUrl = remapReadRecordCover(
                    normalizedRecord.coverUrl?.let { remapRestoredCoverPath(it, File(path), appCtx.externalFiles) },
                    File(path), appCtx.externalFiles,
                ))
                appDb.runInTransaction {
                    val current = appDb.readRecordDao.getRecord(restoredRecord.deviceId, restoredRecord.bookName, restoredRecord.author)
                    appDb.readRecordDao.insert(mergeRestoredReadRecord(
                        current, restoredRecord, restoredRecord.deviceId == androidId,
                    ))
                }
            }
        }
        File(path, "servers.json").takeIf {
            !lanTransfer && it.exists()
        }?.runCatching {
            var json = readText()
            if (!json.isJsonArray()) {
                json = aes.decryptStr(json)
            }
            GSON.fromJsonArray<Server>(json).getOrNull()?.let {
                appDb.serverDao.insert(*it.toTypedArray())
            }
        }?.onFailure {
            AppLog.put("恢复服务器配置出错\n${it.localizedMessage}", it)
        }
        restoredCookies?.filter { cookie -> cookie.url.isNotBlank() }?.forEach { cookie ->
            if ('|' in cookie.url) {
                appDb.cookieDao.insert(cookie)
            } else {
                CookieStore.restoreCookie(cookie.url, cookie.cookie)
            }
        }
        restoredRuntimeSourceCaches?.takeIf { it.isNotEmpty() }?.let { caches ->
            // REPLACE updates matching keys while leaving local-only runtime entries intact.
            appDb.cacheDao.insert(*caches.toTypedArray())
            AppCacheManager.clearSourceVariables()
        }
        File(path, DirectLinkUpload.ruleFileName).takeIf {
            !lanTransfer && it.exists()
        }?.runCatching {
            val json = readText()
            ACache.get(cacheDir = false).put(DirectLinkUpload.ruleFileName, json)
        }?.onFailure {
            AppLog.put("恢复直链上传出错\n${it.localizedMessage}", it)
        }
        //恢复主题配置
        File(path, ThemeConfig.configFileName).takeIf {
            it.exists()
        }?.runCatching {
            FileUtils.delete(ThemeConfig.configFilePath)
            copyTo(File(ThemeConfig.configFilePath))
            ThemeConfig.upConfig()
        }?.onFailure {
            AppLog.put("恢复主题出错\n${it.localizedMessage}", it)
        }
        File(path, BookCover.configFileName).takeIf {
            it.exists()
        }?.runCatching {
            val json = readText()
            BookCover.saveCoverRule(json)
        }?.onFailure {
            AppLog.put("恢复封面规则出错\n${it.localizedMessage}", it)
        }
        if (!BackupConfig.ignoreReadConfig) {
            fun File.restoreConfig(target: File) {
                if (fontPaths.isEmpty()) copyTo(target, overwrite = true)
                else target.writeText(remapReadingFonts(readText(), fontPaths))
            }
            //恢复阅读界面配置
            File(path, ReadBookConfig.configFileName).takeIf {
                it.exists()
            }?.runCatching {
                restoreConfig(File(ReadBookConfig.configFilePath))
                ReadBookConfig.initConfigs()
            }?.onFailure {
                AppLog.put("恢复阅读界面出错\n${it.localizedMessage}", it)
            }
            File(path, ReadBookConfig.shareConfigFileName).takeIf {
                it.exists()
            }?.runCatching {
                restoreConfig(File(ReadBookConfig.shareConfigFilePath))
                // The restored readStyleSelect preference is applied below.
                // Normalize only after that preference is available so a
                // previous device's selected style cannot overwrite every
                // style's underline settings during restore.
                ReadBookConfig.initShareConfig(normalizeUnderline = false)
            }?.onFailure {
                AppLog.put("恢复阅读界面出错\n${it.localizedMessage}", it)
            }
        }
        //AppWebDav.downBgs()
        restoredPreferences?.let { map ->
            val edit = appCtx.defaultSharedPreferences.edit()
            // 记录恢复前的 WebDAV 配置，恢复后用于判断授权缓存是否需要联网刷新
            val oldWebDavAccount = appCtx.getPrefString(PreferKey.webDavAccount)
            val oldWebDavPassword = appCtx.getPrefString(PreferKey.webDavPassword)
            val oldWebDavUrl = appCtx.getPrefString(PreferKey.webDavUrl)
            val oldWebDavDir = appCtx.getPrefString(PreferKey.webDavDir)

            map.forEach { (key, value) ->
                if (BackupConfig.keyIsNotIgnore(key) &&
                    (!lanTransfer || key !in lanTransferIgnoredPrefKeys)
                ) {
                    when (key) {
                        "readRecordSort" -> (value as? Int)?.let {
                            LocalConfig.edit().putInt(key, it.coerceIn(0, 2)).apply()
                        }
                        PreferKey.readRecordCover,
                        PreferKey.readRecordCoverDark -> {
                            val coverPath = (value as? String)?.let {
                                remapRestoredCoverPath(it, File(path), appCtx.externalFiles)
                            }
                            if (coverPath == null) edit.remove(key) else edit.putString(key, coverPath)
                        }
                        PreferKey.coverFont -> {
                            val fontBackup = File(path, BookCover.fontBackupFileName)
                            val fontPath = if (value is String && value.isNotBlank() && fontBackup.isFile) {
                                fontBackup.inputStream().use { input ->
                                    installFontFile(input, BookCover.fontBackupFileName,
                                        File(appCtx.externalFiles, "font")) {
                                        runCatching { Typeface.createFromFile(it) }.isSuccess
                                    }.absolutePath
                                }
                            } else (value as? String).orEmpty().takeIf { File(it).isFile }.orEmpty()
                            edit.putString(key, fontPath)
                        }
                        PreferKey.webDavPassword -> {
                            kotlin.runCatching {
                                aes.decryptStr(value.toString())
                            }.getOrNull()?.let {
                                edit.putString(key, it)
                            } ?: let {
                                if (appCtx.getPrefString(PreferKey.webDavPassword)
                                        .isNullOrBlank()
                                ) {
                                    edit.putString(key, value.toString())
                                }
                            }
                        }

                        else -> when (value) {
                            is Int -> edit.putInt(key, value)
                            is Boolean -> edit.putBoolean(key, value)
                            is Long -> edit.putLong(key, value)
                            is Float -> edit.putFloat(key, value)
                            is String -> edit.putString(key, value)
                            is Set<*> -> {
                                @Suppress("UNCHECKED_CAST")
                                edit.putStringSet(key, value as Set<String>)
                            }
                        }
                    }
                }
            }
            if (PreferKey.bookshelfReadProgressMode !in map &&
                PreferKey.showBookshelfReadProgress in map
            ) {
                val legacyEnabled = when (val value = map[PreferKey.showBookshelfReadProgress]) {
                    is Boolean -> value
                    is String -> value.toBooleanStrictOrNull()
                    else -> null
                }
                legacyEnabled?.let { enabled ->
                    edit.putInt(
                        PreferKey.bookshelfReadProgressMode,
                        if (enabled) {
                            BookshelfReadProgressMode.STANDARD
                        } else {
                            BookshelfReadProgressMode.HIDDEN
                        },
                    )
                }
            }
            if (!BackupConfig.ignoreReadConfig &&
                PreferKey.showReadTitleChapterNameOnly !in map
            ) {
                edit.putBoolean(PreferKey.showReadTitleChapterNameOnly, false)
            }
            if (PreferKey.showExploreCategories !in map) {
                edit.putBoolean(PreferKey.showExploreCategories, false)
            }
            if (BackupConfig.keyIsNotIgnore(PreferKey.coverTitleAdaptive) &&
                PreferKey.coverTitleAdaptive !in map
            ) {
                edit.putBoolean(PreferKey.coverTitleAdaptive, true)
            }
            if (BackupConfig.keyIsNotIgnore(PreferKey.coverCustomFontSize) &&
                PreferKey.coverCustomFontSize !in map
            ) {
                edit.putBoolean(PreferKey.coverCustomFontSize, false)
            }
            if (BackupConfig.keyIsNotIgnore(PreferKey.coverFont) && PreferKey.coverFont !in map) {
                edit.remove(PreferKey.coverFont)
            }
            if (PreferKey.myMoreItems !in map) edit.remove(PreferKey.myMoreItems)
            if (PreferKey.autoBackup !in map) edit.putBoolean(PreferKey.autoBackup, true)
            if (PreferKey.autoBackupWebDav !in map) edit.putBoolean(PreferKey.autoBackupWebDav, true)
            if (PreferKey.autoBackupIntervalDays !in map) edit.putInt(PreferKey.autoBackupIntervalDays, 1)
            if ("readRecordSimpleLayout" !in map) edit.putBoolean("readRecordSimpleLayout", true)
            if ("readRecordUseDays" !in map) edit.putBoolean("readRecordUseDays", false)
            if ("readRecordShowSeconds" !in map) edit.putBoolean("readRecordShowSeconds", true)
            if ("readRecordFixedCard" !in map) edit.putBoolean("readRecordFixedCard", true)
            for (key in listOf(PreferKey.readRecordCover, PreferKey.readRecordCoverDark)) {
                if (key !in map && BackupConfig.keyIsNotIgnore(key)) edit.remove(key)
            }
            if (!BackupConfig.ignoreReadConfig && PreferKey.mangaRightToLeft !in map) {
                edit.putBoolean(PreferKey.mangaRightToLeft, false)
            }
            edit.apply()
            // 仅当备份改动了 WebDAV 账号/密码/地址/目录时才刷新授权；
            // WebDAV 配置未变化时不刷新，避免校验失败误删本机保存的密码。
            val webDavConfigChanged = oldWebDavAccount != appCtx.getPrefString(PreferKey.webDavAccount) ||
                oldWebDavPassword != appCtx.getPrefString(PreferKey.webDavPassword) ||
                oldWebDavUrl != appCtx.getPrefString(PreferKey.webDavUrl) ||
                oldWebDavDir != appCtx.getPrefString(PreferKey.webDavDir)
            if (webDavConfigChanged) {
                withContext(IO) {
                    kotlin.runCatching {
                        AppWebDav.upConfig()
                    }.onFailure {
                        AppLog.put("恢复后刷新 WebDAV 配置出错\n${it.localizedMessage}", it)
                    }
                }
            }
        }
        restoredVideoPreferences?.let { map ->
            appCtx.getSharedPreferences(VIDEO_PREF_NAME, Context.MODE_PRIVATE).edit().apply {
                map.forEach { (key, value) ->
                    when (value) {
                        is Int -> putInt(key, value)
                        is Boolean -> putBoolean(key, value)
                        is Long -> putLong(key, value)
                        is Float -> putFloat(key, value)
                        is String -> putString(key, value)
                        is Set<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            putStringSet(key, value as Set<String>)
                        }
                    }
                }
                apply()
            }
        }
        ReadBookConfig.apply {
            comicStyleSelect = appCtx.getPrefInt(PreferKey.comicStyleSelect)
            readStyleSelect = appCtx.getPrefInt(PreferKey.readStyleSelect)
            shareLayout = appCtx.getPrefBoolean(PreferKey.shareLayout)
            hideStatusBar = appCtx.getPrefBoolean(PreferKey.hideStatusBar)
            hideNavigationBar = appCtx.getPrefBoolean(PreferKey.hideNavigationBar)
            autoReadSpeed = appCtx.getPrefInt(PreferKey.autoReadSpeed, 46)
        }
        if (!BackupConfig.ignoreReadConfig) {
            ReadBookConfig.normalizeUnderlineConfigAfterRestore()
        }
        val coverRestoreResult =
            restoreBackupMediaDirectory(File(path), appCtx.externalFiles, "covers")
            .onFailure {
                AppLog.put("恢复封面图片出错\n${it.localizedMessage}", it)
            }
        val backgroundRestoreResult = if (!BackupConfig.ignoreReadConfig) {
            restoreBackupMediaDirectory(File(path), appCtx.externalFiles, "bg")
                .onFailure {
                    AppLog.put("恢复阅读背景图片出错\n${it.localizedMessage}", it)
                }
        } else {
            null
        }
        coverRestoreResult.getOrThrow()
        restoreBackupMediaDirectory(File(path), appCtx.externalFiles, readRecordCoverDirectory).getOrThrow()
        backgroundRestoreResult?.getOrThrow()
        if (!restoredAutoTasks.isNullOrEmpty()) {
            AutoTask.replaceRules(restoredAutoTasks) {
                appDb.autoTaskRuleDao.upsert(*restoredAutoTasks.toTypedArray())
            }
        }
        if (!lanTransfer) BackupConfig.restoreIgnoreConfig(restoredIgnoreConfig)
        restoredPreferences?.let(BackupConfig::restoreContentSelection)
        AutoTaskScheduler.refresh(appCtx)
        appCtx.toastOnUi(R.string.restore_success)
        withContext(Main) {
            delay(100)
            if (!BuildConfig.DEBUG) {
                LauncherIconHelp.changeIcon(appCtx.getPrefString(PreferKey.launcherIcon))
            }
            WallpaperTheme.syncWithPreferences(appCtx)
            ThemeConfig.applyDayNight(appCtx)
        }
    }

    internal fun restoreBookSourcesAndBlacklist(
        path: String,
        db: AppDatabase = appDb,
        parseLegacySources: (String) -> List<BookSource> = ImportOldData::fromOldBookSources,
    ) {
        val parsedSources: List<BookSource>? = fileToListT<BookSource>(path, "bookSource.json")
            ?.filterNotNull()
            ?: run {
                val bookSourceFile = File(path, "bookSource.json")
                if (bookSourceFile.exists()) {
                    parseLegacySources(bookSourceFile.readText())
                } else {
                    null
                }
            }
        val parsedBlacklist: List<BookSourceBlacklist?>? = kotlin.runCatching {
            fileToListT<BookSourceBlacklist>(path, "bookSourceBlacklist.json")
        }.onFailure {
            AppLog.put("恢复书源黑名单失败\n${it.localizedMessage}", it)
        }.getOrNull()

        if (parsedSources == null && parsedBlacklist == null) return

        kotlin.runCatching {
            db.runInTransaction {
                if (!parsedSources.isNullOrEmpty()) {
                    db.bookSourceDao.insert(*parsedSources.toTypedArray())
                }
                val activeNormalizedUrls = db.bookSourceDao.allPart
                    .mapNotNull { part ->
                        BookSourceUrlNormalizer.normalize(part.bookSourceUrl)
                            .takeIf { it.isNotEmpty() }
                    }
                    .toHashSet()
                if (parsedBlacklist != null) {
                    val reconciled = reconcileBookSourceBlacklistForRestore(
                        backupEntries = parsedBlacklist,
                        activeSourceNormalizedUrls = activeNormalizedUrls,
                    )
                    db.bookSourceBlacklistDao.replaceAll(reconciled)
                } else if (parsedSources != null && activeNormalizedUrls.isNotEmpty()) {
                    // 旧备份缺少 bookSourceBlacklist.json：保留本地其余黑名单，仅解除与当前可用书源冲突的条目
                    db.bookSourceBlacklistDao.deleteByNormalizedUrls(activeNormalizedUrls)
                }
            }
        }.onFailure {
            AppLog.put("恢复书源与黑名单失败\n${it.localizedMessage}", it)
            throw it
        }
    }

    private inline fun <reified T> fileToListT(path: String, fileName: String): List<T>? {
        try {
            val file = File(path, fileName)
            if (file.exists()) {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件大小 ${file.length()}")
                FileInputStream(file).use {
                    return GSON.fromJsonArray<T>(it).getOrThrow().also { list ->
                        LogUtils.d(TAG, "阅读恢复备份 $fileName 列表大小 ${list.size}")
                    }
                }
            } else {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件不存在")
            }
        } catch (e: Exception) {
            AppLog.put("$fileName\n读取解析出错\n${e.localizedMessage}", e)
            appCtx.toastOnUi("$fileName\n读取文件出错\n${e.localizedMessage}")
        }
        return null
    }

    private fun applyLegacyHighlightOwners(highlights: List<BookHighlight>) {
        highlights.forEach { highlight ->
            val bookUrl = highlight.bookUrl.ifBlank {
                appDb.bookDao.getBook(highlight.bookName, highlight.bookAuthor)?.bookUrl.orEmpty()
            }
            val chapterUrl = highlight.chapterUrl.ifBlank {
                appDb.bookChapterDao.getChapter(bookUrl, highlight.chapterIndex)
                    ?.takeIf { it.title == highlight.chapterName }
                    ?.url
                    .orEmpty()
            }
            highlight.bindLegacyOwner(bookUrl, chapterUrl)
        }
    }

}

internal fun reconcileBookSourceBlacklistForRestore(
    backupEntries: List<BookSourceBlacklist?>,
    activeSourceNormalizedUrls: Set<String>,
): List<BookSourceBlacklist> {
    val deduped = LinkedHashMap<String, BookSourceBlacklist>()
    for (entry in backupEntries) {
        if (entry == null) continue
        val rawUrl = entry.bookSourceUrl.orEmpty().ifBlank { entry.normalizedUrl.orEmpty() }.trim()
        val normalized = BookSourceUrlNormalizer.normalize(rawUrl)
        if (normalized.isEmpty() || normalized in activeSourceNormalizedUrls) continue
        val sanitized = BookSourceBlacklist(
            normalizedUrl = normalized,
            bookSourceUrl = rawUrl,
            bookSourceName = entry.bookSourceName.orEmpty(),
            reason = entry.reason.orEmpty(),
            detail = entry.detail.orEmpty(),
            createdAt = entry.createdAt,
        )
        val existing = deduped[normalized]
        if (existing == null || sanitized.createdAt > existing.createdAt) {
            deduped[normalized] = sanitized
        }
    }
    return deduped.values.toList()
}

internal fun applyLegacyHighlightStyles(json: String, highlights: List<BookHighlight>) {
    val legacy = GSON.fromJsonObject<List<Map<String, Any?>>>(json).getOrNull()
    highlights.forEachIndexed { index, highlight ->
        if (highlight.style.isNullOrBlank()) {
            val raw = legacy?.getOrNull(index)
            val fill = (raw?.get("bgColor") as? Number)?.toInt() ?: 0
            val textColor = (raw?.get("textColor") as? Number)?.toInt() ?: 0
            if (fill != 0 || textColor != 0) {
                highlight.applyStyle(HighlightStyle(fill = fill, textColor = textColor))
            }
        }
    }
}
