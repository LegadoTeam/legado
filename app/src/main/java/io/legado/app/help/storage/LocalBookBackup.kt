package io.legado.app.help.storage

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.LocalConfig
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.model.localBook.RestoredLocalBooks
import io.legado.app.model.localBook.isRegularBookFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

internal const val localBookBackupDirectory = "localBooks"

private fun File.payload(book: Book) = resolve("${RestoredLocalBooks.id(book)}.bin")

// Device-local only. An older shelf-only import may never have had a file here.
private const val backedUpBookIds = "backedUpLocalBookIds"

internal fun rememberLocalBookBackup(ids: Set<String>) {
    LocalConfig.edit().putStringSet(backedUpBookIds, ids).apply()
}

/** The bookshelf is the entire index. No directory scanning, name matching, or remote recovery. */
internal suspend fun stageLocalBookBackup(books: List<Book>, root: File): Set<String> {
    val previous = LocalConfig.getStringSet(backedUpBookIds, null).orEmpty()
    val copies = books.asSequence().filter { it.isLocal && !it.isNotShelf }.mapNotNull { book ->
        val file = LocalBookStorage.managedCopy(book)
        check(file != null || RestoredLocalBooks.id(book) !in previous) {
            "上次备份的本地书籍文件缺失，请检查保存目录：${book.name}"
        }
        file?.let { book to it }
    }.toList()
    if (copies.isEmpty()) return emptySet()
    val bytes = copies.fold(0L) { total, (_, file) -> Math.addExact(total, file.length()) }
    require(root.usableSpace >= Math.addExact(Math.multiplyExact(bytes, 2L), MIN_FREE_SPACE_BYTES)) {
        "本地书籍备份空间不足"
    }
    val directory = root.resolve(localBookBackupDirectory)
    check(directory.mkdir())
    for ((book, file) in copies) {
        currentCoroutineContext().ensureActive()
        val copy = directory.payload(book)
        val length = file.length()
        check(
            length > 0 && file.isRegularBookFile() &&
                file.copyTo(copy).length() == length && file.length() == length
        ) {
            "本地书籍复制失败"
        }
    }
    return copies.mapTo(hashSetOf()) { (book, _) -> RestoredLocalBooks.id(book) }
}

internal fun localBookRestoreBytes(root: File): Long {
    if (BackupConfig.ignoreLocalBook) return 0
    val files = root.resolve(localBookBackupDirectory).listFiles() ?: return 0
    return files.fold(0L) { total, file -> Math.addExact(total, file.length()) }
}

internal fun restoreLocalBooks(books: List<Book>, root: File) {
    val directory = root.resolve(localBookBackupDirectory).takeIf { it.isDirectory }
    val copies = linkedMapOf<Book, File>()
    for (book in books) {
        if (book.bookUrl.isBlank()) continue
        val payload = if (book.isLocal && !book.isNotShelf) directory?.payload(book) else null
        if (payload == null || !payload.exists()) {
            RestoredLocalBooks.checkMetadataRestore(book)
            continue
        }
        check(payload.isRegularBookFile() && payload.length() > 0) { "备份书籍文件无效" }
        // The same path on two devices can refer to different books.
        val existing = appDb.bookDao.getBook(book.bookUrl)
        if (existing == null) {
            check(!appDb.bookDao.has(book.name, book.author)) {
                "书架中已存在同名同作者的其他书籍：${book.name}"
            }
        } else {
            check(existing.isLocal && existing.name == book.name && existing.author == book.author) {
                "书架中已有其他书籍使用此路径：${book.name}"
            }
        }
        copies[book] = payload
    }
    if (copies.isEmpty()) return
    val identities = copies.keys.map { it.name to it.author }.toSet()
    check(identities.size == copies.size && books.count {
        (it.name to it.author) in identities || it in copies
    } == copies.size) { "备份书籍存在书架冲突" }
    RestoredLocalBooks.install(copies)
}
