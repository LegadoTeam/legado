package io.legado.app.model.localBook

import android.net.Uri
import cn.hutool.crypto.digest.DigestUtil
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.cacheLocalUri
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.config.LocalConfig
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Device-local bindings. Never use a path supplied by an archive as a destination. */
internal object RestoredLocalBooks {
    private fun id(url: String) = DigestUtil.sha256Hex(url.toByteArray())
    fun id(book: Book) = id(book.bookUrl)
    private fun key(book: Book) = "restoredBook:${id(book)}"
    private fun ownerKey(name: String) = "restoredBookOwner:$name"
    private val activeImport = ThreadLocal<Pair<String, Uri>>()

    fun hasMapping(book: Book) = book.isLocal && LocalConfig.contains(key(book))

    // An archive without the file cannot prove ownership of a retained copy. Compare the
    // current shelf metadata so a title or author edited since the last restore still works.
    fun checkMetadataRestore(book: Book) {
        if (!LocalConfig.contains(key(book))) return
        val current = appDb.bookDao.getBook(book.bookUrl)
        check(current != null && current.isLocal && book.isLocal &&
            current.originName == book.originName && current.name == book.name && current.author == book.author
        ) { "无法确认备份书籍与本机恢复的文件一致：${book.name}" }
    }

    fun selectedUri(book: Book): Uri? = activeImport.get()?.takeIf { it.first == book.bookUrl }?.second

    fun matchesMapping(book: Book, uri: Uri): Boolean {
        if (uri.scheme != "file") return false
        val file = uri.path?.let(::File) ?: return false
        return file.parentFile == LocalBookStorage.externalDir && file.isFile &&
            LocalConfig.getString(ownerKey(file.name), null) == book.bookUrl
    }

    fun verifiedFile(book: Book): File? {
        val record = LocalConfig.getString(key(book), null) ?: return null
        val name = record.substringAfter(':')
        if (name != File(name).name || name in setOf("", ".", "..")) return null
        if (LocalConfig.getString(ownerKey(name), null) != book.bookUrl) return null
        val file = LocalBookStorage.externalDir?.resolve(name) ?: return null
        return runCatching {
            file.takeIf { it.isRegularBookFile() && it.digest() == record.substringBefore(':') }
        }.getOrNull()
    }

    fun owner(file: File): Book? {
        val url = LocalConfig.getString(ownerKey(file.name), null) ?: return null
        return appDb.bookDao.getBook(url)?.takeIf { it.isLocal && verifiedFile(it) == file }
    }

    private fun directlyOwned(file: File) =
        appDb.bookDao.has(file.path) || appDb.bookDao.has(Uri.fromFile(file).toString())

    // The original URL can be imported again after removal. Parse the selected file, then
    // drop the previous binding only after the new import succeeds.
    fun readImport(book: Book, uri: Uri, read: () -> Unit) {
        if (!hasMapping(book)) return read()
        LocalBook.withParserCacheInvalidated(book) {
            activeImport.set(book.bookUrl to uri)
            try {
                read()
            } finally {
                activeImport.remove()
            }
        }
    }

    @Synchronized
    fun imported(book: Book, uri: Uri) {
        val previous = LocalConfig.getString(key(book), null)
        val name = uri.lastPathSegment?.takeIf {
            uri.scheme == "file" && uri.path?.let(::File)?.parentFile == LocalBookStorage.externalDir
        }
        val priorOwner = name?.let { LocalConfig.getString(ownerKey(it), null) }
        if (previous == null && priorOwner == null) return
        val editor = LocalConfig.edit()
        if (previous != null) {
            editor.remove(key(book)).remove(ownerKey(previous.substringAfter(':')))
        }
        if (priorOwner != null && name != null && priorOwner != book.bookUrl) {
            // A retained copy is now a direct import. A later restore must allocate a new file.
            editor.remove(ownerKey(name))
            if (!appDb.bookDao.has(priorOwner)) {
                editor.remove("restoredBook:${id(priorOwner)}")
            }
        }
        check(editor.commit()) { "无法更新书籍路径" }
        invalidate(book)
        book.cacheLocalUri(uri)
    }

    @Synchronized
    fun delete(book: Book): Boolean {
        if (!hasMapping(book)) return false
        book.removeLocalUriCache()
        val file = verifiedFile(book) ?: return true
        if (!directlyOwned(file) && file.delete()) {
            LocalConfig.edit().remove(key(book)).remove(ownerKey(file.name)).apply()
        }
        return true
    }

    @Synchronized
    fun install(copies: Map<Book, File>) {
        if (copies.isEmpty()) return
        val root = checkNotNull(LocalBookStorage.externalDir) { "书籍保存目录不可用" }
        check((root.isDirectory || root.mkdirs()) && root.isDirectChild())
        val editor = LocalConfig.edit()
        val created = mutableMapOf<File, String>()
        val replaced = mutableListOf<Book>()
        try {
            for ((book, payload) in copies) {
                val digest = payload.digest()
                val previous = LocalConfig.getString(key(book), null)
                val current = if (previous?.substringBefore(':') == digest) verifiedFile(book) else null
                if (current != null && !directlyOwned(current)) {
                    book.latestChapterTime = maxOf(book.latestChapterTime, current.lastModified())
                    continue
                }
                val file = copyVerified(root, book, payload, digest)
                created[file] = digest
                book.latestChapterTime = maxOf(book.latestChapterTime, file.lastModified())
                if (appDb.bookDao.has(book.bookUrl)) replaced.add(book)
                previous?.let { editor.remove(ownerKey(it.substringAfter(':'))) }
                editor.putString(key(book), "$digest:${file.name}")
                    .putString(ownerKey(file.name), book.bookUrl)
            }
            if (created.isNotEmpty()) check(editor.commit()) { "无法保存书籍路径" }
        } catch (error: Throwable) {
            // Only discard files created here. Never remove another book or an edited copy.
            created.forEach { (file, digest) ->
                runCatching { if (file.isRegularBookFile() && file.digest() == digest) file.delete() }
            }
            throw error
        }
        // A replacement can have different byte offsets even if its title and URL are unchanged.
        replaced.forEach { appDb.bookChapterDao.delByBook(it.bookUrl) }
        copies.keys.forEach(::invalidate)
    }

    private fun copyVerified(root: File, book: Book, payload: File, digest: String): File {
        val name = book.originName
        val suffix = name.substringAfterLast('.', "").takeIf {
            it.lowercase() in setOf("txt", "epub", "pdf", "mobi", "azw", "azw3", "umd")
        }
        val title = name.substringBeforeLast('.').take(44).replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
        val file = root.resolve("$title (${UUID.randomUUID()})" + (suffix?.let { ".$it" } ?: ""))
        val temp = File.createTempFile(".restore-", ".tmp", root)
        try {
            payload.inputStream().use { input ->
                temp.outputStream().use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            check(temp.digest() == digest) { "书籍副本校验失败" }
            if (book.latestChapterTime > 0) temp.setLastModified(book.latestChapterTime)
            Files.move(temp.toPath(), file.toPath())
            return file
        } finally {
            temp.delete()
        }
    }

    private fun invalidate(book: Book) {
        LocalBook.withParserCacheInvalidated(book) { book.removeLocalUriCache() }
        if (book.originName.endsWith(".txt", true)) synchronized(TextFile) { TextFile.clear() }
    }
}
