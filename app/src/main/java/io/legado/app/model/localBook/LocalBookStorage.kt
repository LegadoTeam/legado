package io.legado.app.model.localBook

import android.net.Uri
import cn.hutool.crypto.digest.DigestUtil
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.config.LocalConfig
import io.legado.app.utils.parseToUri
import splitties.init.appCtx
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal object LocalBookStorage {
    // A choice of the app folder should follow the currently mounted app volume.
    const val APP_FOLDER = "legado:books"
    val legacyDir get() = File(appCtx.filesDir, "books")
    val externalDir get() = appCtx.getExternalFilesDir(null)?.resolve("books")
    val defaultUri: Uri get() = Uri.fromFile(externalDir?.takeIf {
        if (it.exists()) it.isDirectory && it.canWrite() else it.parentFile?.canWrite() == true
    } ?: legacyDir)

    fun resolveFolder(value: String?): String? = when (value) {
        null -> null
        APP_FOLDER, legacyDir.path, Uri.fromFile(legacyDir).toString() -> defaultUri.toString()
        else -> value
    }

    fun legacyFile(book: Book): File? {
        if (!book.isLocal) return null
        val uri = book.bookUrl.parseToUri()
        if (uri.scheme != "file") return null
        return uri.path?.let(::File)?.takeIf { it.parentFile == legacyDir }
    }

    // Backup must never invoke the reader's cross-directory or remote recovery paths.
    fun managedCopy(book: Book): File? {
        if (!book.isLocal || book.bookUrl.isBlank()) return null
        if (RestoredLocalBooks.hasMapping(book)) {
            return checkNotNull(RestoredLocalBooks.verifiedFile(book)) {
                appCtx.getString(R.string.restored_local_book_unavailable)
            }
        }
        val uri = book.bookUrl.parseToUri()
        if (uri.scheme != "file") return null
        val file = uri.path?.let(::File) ?: return null
        if (file.parentFile == legacyDir && wasMoved(file)) {
            return checkNotNull(movedFile(file)) { "迁移后的文件缺失或已更改：${book.originName}" }
        }
        if (file.name != book.originName) return null
        if (file.parentFile != legacyDir && file.parentFile != externalDir) return null
        // Older bookshelf-only backups may refer to a path absent on this device.
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        check(file.isRegularBookFile() && file.canRead() && file.length() > 0) {
            "本地书籍文件无效或无法读取：${book.originName}"
        }
        return file
    }

    // Deletion cannot trust the reader's URI cache or its cross-device filename search.
    fun handleLegacyDeletion(book: Book): Boolean {
        val source = legacyFile(book) ?: return false
        book.removeLocalUriCache()
        if (wasMoved(source)) {
            movedFile(source)?.delete()
        } else if (source.isRegularBookFile()) {
            source.delete()
        }
        return true
    }

    private fun key(file: File) = "movedLocalBook:${file.name}"
    fun wasMoved(source: File) = LocalConfig.contains(key(source))

    // A missing old path alone is never proof that a same-named file belongs to this book.
    private fun movedFile(source: File): File? {
        val digest = LocalConfig.getString(key(source), null) ?: return null
        val file = externalDir?.resolve(source.name) ?: return null
        return runCatching {
            file.takeIf { it.isRegularBookFile() && it.digest() == digest }
        }.getOrNull()
    }

    fun resolveMovedFile(source: File): File? {
        movedFile(source)?.let { return it }
        if (externalDir == null) throw NoStackTraceException("书籍保存目录不可用")
        if (source.exists() || externalDir?.resolve(source.name)?.exists() == true) {
            throw NoStackTraceException("迁移后的文件已更改，请重新选择书籍文件")
        }
        return null
    }

    private fun owner(source: File): Book? = appDb.bookDao.getBook(source.path)
        ?: appDb.bookDao.getBook(Uri.fromFile(source).toString())

    fun movedBookAt(path: String): Book? {
        val file = File(path)
        if (!file.isAbsolute || file.parentFile != externalDir) return null
        RestoredLocalBooks.owner(file)?.let { return it }
        val source = legacyDir.resolve(file.name)
        return owner(source)?.takeIf { movedFile(source) == file }
    }

    // Only called after explicit confirmation. Include private copies already removed from the shelf.
    @Synchronized
    fun moveLegacyBooks(sources: Array<File> = checkNotNull(legacyDir.listFiles())): Pair<Int, Int> {
        val destination = checkNotNull(externalDir)
        val moved = sources.count { source ->
            runCatching {
                if (source.parentFile != legacyDir || source.name in setOf(".", "..")) return@runCatching false
                val target = destination.resolve(source.name)
                if (owner(target) != null) return@runCatching false
                val book = owner(source)
                // A new file at the old path must not replace an existing book mapping.
                if (book != null && wasMoved(source)) return@runCatching false
                val success = movePrivateBook(source, destination) { digest ->
                    LocalConfig.edit().putString(key(source), digest).commit()
                }
                if (success && book != null) {
                    LocalBook.withParserCacheInvalidated(book) { book.removeLocalUriCache() }
                }
                success
            }.onFailure { AppLog.put("迁移旧书籍失败", it) }.getOrDefault(false)
        }
        return moved to (sources.size - moved)
    }
}

internal fun File.digest() = inputStream().use { DigestUtil.digester("SHA-256").digestHex(it) }

internal fun File.isDirectChild() = canonicalFile == File(parentFile!!.canonicalFile, name)

internal fun File.isRegularBookFile() = isFile && isDirectChild() && parentFile!!.isDirectChild()

internal fun movePrivateBook(source: File, destination: File, record: (String) -> Boolean): Boolean {
    if (!source.isRegularBookFile() || source.length() == 0L) return false
    if (!destination.isDirectory && !destination.mkdirs()) return false
    val target = destination.resolve(source.name)
    if (!destination.isDirectChild() || target.exists()) return false
    val temp = File.createTempFile(".moving-", ".tmp", destination)
    try {
        source.inputStream().use { input ->
            temp.outputStream().use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        temp.setLastModified(source.lastModified())
        val digest = source.digest()
        // Never request REPLACE_EXISTING. An interrupted move must leave the old file readable.
        Files.move(temp.toPath(), target.toPath())
        if (!target.isRegularBookFile() || target.digest() != digest) return false
        if (!record(digest) || !source.isRegularBookFile() || source.digest() != digest) return false
        return target.isRegularBookFile() && target.digest() == digest && source.delete()
    } finally {
        temp.delete()
    }
}
