package io.legado.app.help.audio

import android.provider.DocumentsContract
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.model.AudioCacheKey
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.FileDoc
import io.legado.app.utils.checkWrite
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.delete
import io.legado.app.utils.exists
import io.legado.app.utils.list
import io.legado.app.utils.openInputStream
import io.legado.app.utils.openOutputStream
import io.legado.app.utils.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

internal data class CachedAudio(
    val mediaUri: String,
    val playUrl: String?,
)

object AudioCacheManager {

    private const val USER_CACHE_FOLDER = "LegadoAudioCache"
    private const val STALE_PARTIAL_AGE_MILLIS = 60 * 60 * 1000L
    // Different books or chapters may have the same display name. Serialize name allocation only.
    private val directoryLock = Mutex()
    private val chapterLocks = Array(16) { Mutex() }

    @WorkerThread
    fun isCacheDirAvailable(treeUri: String?): Boolean {
        return getCacheRoot(treeUri, requireWritable = true) != null
    }

    @WorkerThread
    fun getCachedUriString(
        treeUri: String?,
        bookUrl: String,
        chapter: BookChapter,
    ): String? {
        return getCachedAudio(treeUri, bookUrl, chapter)?.mediaUri
    }

    @WorkerThread
    internal fun getCachedAudio(
        treeUri: String?,
        bookUrl: String,
        chapter: BookChapter,
    ): CachedAudio? {
        return runCatching {
            val key = AudioCacheKey.from(chapter)
            val entry = bookFolders(treeUri, bookUrl).firstNotNullOfOrNull { folder ->
                folder.entries().filter { it.key == key && it.complete }
                    .maxByOrNull { it.audio?.lastModified ?: 0L }
            } ?: return null
            // The original URL is optional. A damaged URL must not prevent local playback.
            CachedAudio(
                mediaUri = checkNotNull(entry.audio).uri.toString(),
                playUrl = runCatching { readCompletePlayUrl(entry.marker) }.getOrNull(),
            )
        }.getOrNull()
    }

    @WorkerThread
    fun listCachedChapterKeys(treeUri: String?, bookUrl: String): Set<AudioCacheKey> {
        return bookFolders(treeUri, bookUrl).flatMap { it.entries() }
            .filter { it.complete }.mapTo(hashSetOf()) { it.key }
    }

    suspend fun removeCachedChapter(
        treeUri: String?,
        bookUrl: String,
        chapter: BookChapter,
    ): Boolean {
        return removeCachedChapter(treeUri, bookUrl, AudioCacheKey.from(chapter))
    }

    internal suspend fun removeCachedChapter(
        treeUri: String?,
        bookUrl: String,
        key: AudioCacheKey,
    ): Boolean {
        return withContext(Dispatchers.IO) {
            chapterLock(bookUrl, key).withLock {
                val folders = bookFolders(treeUri, bookUrl)
                var found = false
                for (folder in folders) if (removeCacheFiles(folder, key)) found = true
                found && folders.none { folder -> folder.entries().any { it.key == key } }
            }
        }
    }

    suspend fun cacheChapter(
        treeUri: String?,
        bookSource: BookSource,
        book: Book,
        chapter: BookChapter,
    ): Result<String> {
        return runCatchingCancellable {
            withContext(Dispatchers.IO) {
                if (chapter.isVolume) throw IllegalStateException("分卷章节不支持缓存")
                val key = AudioCacheKey.from(chapter)
                chapterLock(book.bookUrl, key).withLock {
                    cacheChapterLocked(
                        treeUri = treeUri,
                        bookSource = bookSource,
                        book = book,
                        chapter = chapter,
                        key = key,
                    )
                }
            }
        }.onFailure {
            AppLog.put("缓存音频失败 ${book.name}-${chapter.title}\n${it.localizedMessage}", it)
        }
    }

    private suspend fun cacheChapterLocked(
        treeUri: String?,
        bookSource: BookSource,
        book: Book,
        chapter: BookChapter,
        key: AudioCacheKey,
    ): String {
        val playUrl = WebBook.getContentAwait(
            bookSource,
            book,
            chapter,
            needSave = false
        )
        AudioCachePolicy.requireCacheablePlayUrl(playUrl)
        val folder = directoryLock.withLock {
            val root = getCacheRoot(treeUri, requireWritable = true)
                ?: throw IllegalStateException("音频缓存目录不可用")
            AudioCacheFolder.writable(root.createFolderIfNotExist(USER_CACHE_FOLDER), book.bookUrl, book.name)
        }
        cleanupPartialFiles(folder.media, key)
        val response = AnalyzeUrl(
            playUrl,
            source = bookSource,
            ruleData = book,
            chapter = chapter,
            coroutineContext = currentCoroutineContext()
        ).getResponseAwait()
        response.use {
            if (!it.isSuccessful) throw IllegalStateException("网络请求失败(${it.code})")
            val extension = AudioCachePolicy.detectExtension(
                contentType = it.header("Content-Type"),
                finalUrl = it.request.url.toString(),
                playUrl = playUrl
            )
            val staged = folder.media.createNew("tmp_${key.value}_${UUID.randomUUID()}.part")
            val expectedSize = it.body.contentLength().takeIf { size -> size > 0L }
            var installed: FileDoc? = null
            var marker: FileDoc? = null
            try {
                it.body.byteStream().use { input ->
                    staged.openOutputStream().getOrThrow().use { output ->
                        copyCancellable(input, output)
                    }
                }
                requireComplete(staged, expectedSize)
                val installedFile = installStagedFile(folder, staged, chapter, extension, expectedSize)
                installed = installedFile
                currentCoroutineContext().ensureActive()
                marker = createCompleteMarker(folder, key, installedFile, playUrl)
                currentCoroutineContext().ensureActive()
                runCatching {
                    for (dir in bookFolders(treeUri, book.bookUrl)) {
                        removeCacheFiles(dir, key, installedFile)
                    }
                }
                return installedFile.uri.toString()
            } catch (e: Throwable) {
                runCatching { marker?.delete() }
                runCatching { installed?.delete() }
                runCatching { staged.delete() }
                throw e
            }
        }
    }

    private fun bookFolders(treeUri: String?, bookUrl: String): List<AudioCacheFolder> {
        val root = getCacheRoot(treeUri)?.list { it.isDir && it.name == USER_CACHE_FOLDER }
            ?.singleOrNull() ?: return emptyList()
        return AudioCacheFolder.find(root, bookUrl)
    }

    private fun getCacheRoot(treeUri: String?, requireWritable: Boolean = false): FileDoc? {
        if (treeUri.isNullOrBlank()) return null
        return runCatching {
            FileDoc.fromDir(treeUri.toUri()).takeIf {
                it.exists() && (!requireWritable || it.checkWrite())
            }
        }.getOrNull()
    }

    // Never open a pre-existing file for writing when the provider cannot rename.
    private fun FileDoc.createNew(name: String): FileDoc {
        asFile()?.let {
            val target = File(it, name)
            check(target.createNewFile()) { "音频缓存文件已存在" }
            return FileDoc.fromFile(target)
        }
        val doc = checkNotNull(asDocumentFile()?.createFile("", name)) { "无法创建音频缓存文件" }
        return FileDoc.fromDocumentFile(doc)
    }

    private suspend fun installStagedFile(
        folder: AudioCacheFolder,
        staged: FileDoc,
        chapter: BookChapter,
        extension: String,
        expectedSize: Long?,
    ): FileDoc {
        val installed = directoryLock.withLock {
            val finalName = folder.availableAudioName(chapter.title, chapter.index, extension)
            currentCoroutineContext().ensureActive()
            rename(staged, finalName)?.let { renamed ->
                return try {
                    currentCoroutineContext().ensureActive()
                    requireComplete(renamed, expectedSize)
                } catch (e: Throwable) {
                    runCatching { renamed.delete() }
                    throw e
                }
            }
            folder.media.createNew(finalName)
        }
        try {
            staged.openInputStream().getOrThrow().use { input ->
                installed.openOutputStream().getOrThrow().use { output ->
                    copyCancellable(input, output)
                }
            }
            val complete = requireComplete(installed, expectedSize)
            currentCoroutineContext().ensureActive()
            staged.delete()
            return complete
        } catch (e: Throwable) {
            runCatching { installed.delete() }
            throw e
        }
    }

    private fun createCompleteMarker(
        folder: AudioCacheFolder,
        key: AudioCacheKey,
        installed: FileDoc,
        playUrl: String,
    ): FileDoc {
        check(AudioCachePolicy.isAudioFile(installed.name)) { "无法识别音频文件名" }
        val name = folder.markerName(key, installed)
        val marker = folder.markers.createNew(name)
        try {
            check(marker.name == name) { "音频缓存完成标记名称已变更" }
            marker.openOutputStream().getOrThrow().use { output ->
                output.write(AudioCacheMetadata.encode(playUrl).toByteArray(Charsets.UTF_8))
            }
            check(readCompletePlayUrl(marker) == playUrl) { "音频缓存完成标记校验失败" }
            return marker
        } catch (error: Throwable) {
            runCatching { marker.delete() }
            throw error
        }
    }

    private fun readCompletePlayUrl(marker: FileDoc): String? {
        val metadata = marker.openInputStream().getOrNull()?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: return null
        return AudioCacheMetadata.decode(metadata)
    }

    private fun cleanupPartialFiles(folder: FileDoc, key: AudioCacheKey) {
        val staleBefore = System.currentTimeMillis() - STALE_PARTIAL_AGE_MILLIS
        folder.list { isTemporaryFile(it, key) && it.lastModified in 1..staleBefore }
            ?.forEach { it.delete() }
    }

    private fun rename(file: FileDoc, newName: String): FileDoc? {
        file.asFile()?.let { source ->
            val parent = source.parentFile ?: return null
            val target = File(parent, newName)
            if (!target.exists() && source.renameTo(target)) return FileDoc.fromFile(target)
        }
        if (!file.isContentScheme) return null
        // Single-document wrappers cannot rename. A tree provider may return a new document URI.
        val renamed = runCatchingCancellable {
            DocumentsContract.renameDocument(appCtx.contentResolver, file.uri, newName)
        }.getOrNull() ?: return null
        return FileDoc.fromUri(renamed, false)
    }

    private fun requireComplete(file: FileDoc, expectedSize: Long?): FileDoc {
        val refreshed = FileDoc.fromUri(file.uri, false)
        if (!AudioCachePolicy.isCompleteFile(refreshed.size, expectedSize)) {
            throw IllegalStateException(
                if (refreshed.size <= 0L) "音频文件为空" else "音频文件不完整"
            )
        }
        return refreshed
    }

    private fun removeCacheFiles(
        folder: AudioCacheFolder,
        key: AudioCacheKey,
        keep: FileDoc? = null,
    ): Boolean {
        var found = false
        for (entry in folder.entries()) {
            if (entry.key != key || (keep != null && entry.audio?.uri == keep.uri)) continue
            if (entry.audio != null) {
                val deleted = entry.audio.asFile()?.delete() ?: entry.audio.asDocumentFile()?.delete()
                if (deleted != true && entry.audio.exists()) continue
            }
            entry.marker.delete()
            found = true
        }
        return found
    }

    private fun isTemporaryFile(file: FileDoc, key: AudioCacheKey): Boolean {
        return !file.isDir &&
                file.name.startsWith("tmp_${key.value}_") &&
                file.name.endsWith(".part")
    }

    internal suspend fun copyCancellable(input: InputStream, output: OutputStream): Long {
        val context = currentCoroutineContext()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            context.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            total += count
        }
        context.ensureActive()
        output.flush()
        context.ensureActive()
        return total
    }

    private fun chapterLock(bookUrl: String, key: AudioCacheKey): Mutex {
        return chapterLocks[Math.floorMod(31 * bookUrl.hashCode() + key.hashCode(), chapterLocks.size)]
    }
}
