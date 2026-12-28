package io.legado.app.ui.association

import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.core.provider.DocumentsContractCompat
import androidx.documentfile.provider.DocumentFile
import io.legado.app.R
import io.legado.app.constant.AppPattern
import io.legado.app.data.appDb
import io.legado.app.model.localBook.LocalBook
import io.legado.app.ui.book.import.local.ImportBook
import io.legado.app.utils.ArchiveUtils
import io.legado.app.utils.FileDoc
import io.legado.app.utils.FileUtils
import io.legado.app.utils.inputStream
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.openInputStream
import io.legado.app.utils.toReadPfd
import splitties.init.appCtx
import java.io.DataInputStream
import java.io.File

/** Own the complete input batch before showing a preview or opening a reader. */
internal fun collectSharedImportFiles(uris: List<Uri>, staging: File): List<File> =
    uris.distinct().flatMapIndexed { index, uri ->
        val doc = FileDoc.fromUri(uri, false)
        val directory = File(staging, index.toString()).apply { check(mkdirs()) }
        when {
            ArchiveUtils.isArchive(doc.name) -> ArchiveUtils.deCompress(doc, directory.path) {
                it.matches(AppPattern.bookFileRegex) || it.endsWith(".json", true) ||
                    it.matches(AppPattern.jsFileRegex)
            }
            doc.name.matches(AppPattern.bookFileRegex) -> listOf(stageLocalBook(doc, directory))
            else -> emptyList()
        }
    }

internal fun stageLocalBook(doc: FileDoc, directory: File): File {
    val copy = File(directory, File(doc.name).name)
    doc.openInputStream().getOrThrow().use { input ->
        copy.outputStream().use(input::copyTo)
    }
    return copy
}

internal fun Uri.hasPersistedReadPermission(): Boolean {
    val grants = appCtx.contentResolver.persistedUriPermissions
    if (grants.any { it.isReadPermission && it.uri == this }) return true
    if (!DocumentsContractCompat.isTreeUri(this) ||
        !DocumentsContract.isDocumentUri(appCtx, this)) return false
    val tree = DocumentsContract.buildTreeDocumentUri(
        authority ?: return false, DocumentsContract.getTreeDocumentId(this)
    )
    return grants.any { it.isReadPermission && it.uri == tree }
}

internal fun previewSharedLocalBooks(files: List<File>): List<ImportBook> {
    check(files.isNotEmpty()) { appCtx.getString(R.string.unsupport_archivefile_entry) }
    val identities = hashSetOf<Pair<String, String>>()
    return files.map { file ->
        val doc = FileDoc.fromFile(file)
        val book = LocalBook.previewImportFile(doc.uri)
        val name = book.name
        var suffix = 2
        while (appDb.bookDao.has(book.name, book.author) || !identities.add(book.name to book.author)) {
            book.name = "$name (${suffix++})"
        }
        ImportBook(doc, false, book)
    }
}

/** ACTION_VIEW can point at the original through a different provider. Keep only the folder's URI. */
internal fun findOpenedLocalBook(source: Uri, staged: FileDoc, directory: Uri): Uri? {
    return try {
        val candidate = if (directory.isContentScheme()) {
            val grants = appCtx.contentResolver.persistedUriPermissions
            if (grants.none { it.isReadPermission && it.uri == directory }) return null
            DocumentFile.fromTreeUri(appCtx, directory)?.findFile(staged.name)?.uri ?: return null
        } else {
            val file = File(directory.path ?: return null, staged.name)
            if (!file.isFile) return null
            Uri.fromFile(file)
        }
        if (!source.isSameBookFile(candidate)) return null

        // A picker can outlive the original file or grant. Don't reuse a changed document.
        staged.openInputStream().getOrThrow().use { snapshot ->
            DataInputStream(candidate.inputStream(appCtx).getOrThrow()).use { current ->
                val expected = ByteArray(DEFAULT_BUFFER_SIZE)
                val actual = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = snapshot.read(expected)
                    if (count < 0) break
                    current.readFully(actual, 0, count)
                    if (!expected.contentEquals(actual)) return null
                }
                candidate.takeIf { current.read() == -1 }
            }
        }
    } catch (_: Exception) {
        // Fall back to the staged copy when the provider cannot prove identity or readability.
        null
    }
}

private fun Uri.isSameBookFile(candidate: Uri): Boolean {
    if (this == candidate) return true
    if (candidate.isContentScheme() && authority == candidate.authority &&
        DocumentsContract.isDocumentUri(appCtx, this)
    ) {
        return DocumentsContract.getDocumentId(this) == DocumentsContract.getDocumentId(candidate)
    }
    return toReadPfd(appCtx).getOrThrow().use { source ->
        candidate.toReadPfd(appCtx).getOrThrow().use { destination ->
            val a = Os.fstat(source.fileDescriptor)
            val b = Os.fstat(destination.fileDescriptor)
            OsConstants.S_ISREG(a.st_mode) && OsConstants.S_ISREG(b.st_mode) &&
                a.st_ino != 0L && a.st_dev == b.st_dev && a.st_ino == b.st_ino
        }
    }
}

/** Never overwrite a destination or retain the sender's temporary URI as the book. */
internal fun copySharedLocalBook(file: FileDoc, directory: Uri): Uri {
    val name = File(file.name).name
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    fun candidate(suffix: Int) = if (suffix == 1) name
        else "${name.take(dot)} ($suffix)${name.drop(dot)}"
    if (directory.isContentScheme()) {
        val tree = checkNotNull(DocumentFile.fromTreeUri(appCtx, directory))
        var suffix = 1
        while (tree.findFile(candidate(suffix)) != null ||
            appDb.bookDao.getBookByFileName(candidate(suffix)) != null) suffix++
        val copy = checkNotNull(tree.createFile(FileUtils.getMimeType(name), candidate(suffix)))
        try {
            file.openInputStream().getOrThrow().use { input ->
                checkNotNull(appCtx.contentResolver.openOutputStream(copy.uri)).use(input::copyTo)
            }
        } catch (error: Throwable) {
            copy.delete()
            throw error
        }
        return copy.uri
    }
    val tree = File(checkNotNull(directory.path))
    check(tree.isDirectory || tree.mkdirs())
    var suffix = 1
    var copy = File(tree, candidate(suffix))
    while (appDb.bookDao.has(copy.path) || !copy.createNewFile()) copy = File(tree, candidate(++suffix))
    try {
        file.openInputStream().getOrThrow().use { input -> copy.outputStream().use(input::copyTo) }
    } catch (error: Throwable) {
        copy.delete()
        throw error
    }
    return Uri.fromFile(copy)
}
