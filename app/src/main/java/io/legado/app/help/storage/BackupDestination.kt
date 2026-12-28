package io.legado.app.help.storage

import androidx.documentfile.provider.DocumentFile
import io.legado.app.utils.openInputStream
import io.legado.app.utils.openOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

internal suspend fun copyBackup(source: File, directory: File, fileName: String) {
    check(directory.isDirectory || directory.mkdirs()) { "无法创建备份目录" }
    val staged = File.createTempFile(".legado-", ".part", directory)
    try {
        val bytes = staged.outputStream().use { output ->
            val written = source.copyBackupTo(output)
            output.fd.sync()
            written
        }
        check(staged.length() == bytes) { "新备份长度不符" }
        currentCoroutineContext().ensureActive()
        // Both paths are on the same volume. Never unlink the old ZIP to retry a failed rename.
        check(staged.renameTo(File(directory, fileName))) { "无法替换备份文件 $fileName" }
    } finally {
        staged.delete()
    }
}

private suspend fun File.copyBackupTo(output: OutputStream): Long {
    val expected = length()
    val context = currentCoroutineContext()
    var copied = 0L
    inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            context.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            copied += count
        }
    }
    check(expected > 0 && copied == expected) { "备份文件不完整" }
    return copied
}

internal suspend fun copyBackup(
    source: File,
    directory: DocumentFile,
    fileName: String,
    openOutput: (DocumentFile) -> OutputStream? = DocumentFile::openOutputStream,
    openInput: (DocumentFile) -> InputStream? = DocumentFile::openInputStream,
) {
    val previous = directory.findFile(fileName)
    check(previous == null || previous.isFile) { "备份文件名已被占用" }
    // First-time saves also work with providers that cannot rename documents.
    val stageName = if (previous == null) fileName else "legado-new-${UUID.randomUUID()}.zip"
    val staged = checkNotNull(directory.createFile("application/zip", stageName)) { "创建备份文件失败" }
    check(staged.uri != previous?.uri && staged.name == stageName) { "无法创建独立的备份文件" }
    var installed = false
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        val output = checkNotNull(openOutput(staged)) { "打开备份文件失败" }
        DigestOutputStream(output, digest).use { source.copyBackupTo(it) }
        val expected = digest.digest()
        // A provider may silently truncate writes or report an unknown length. Verify after close.
        checkNotNull(openInput(staged)) { "无法读取新备份" }.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        check(digest.digest().contentEquals(expected)) { "新备份校验失败" }
        currentCoroutineContext().ensureActive()
        if (previous != null) replaceBackupDocument(previous, staged, fileName)
        installed = true
    } finally {
        // renameTo updates the object's URI, so never delete a document that now has the final name.
        if (!installed) runCatching { if (staged.name == stageName) staged.delete() }
    }
}

private fun replaceBackupDocument(previous: DocumentFile, staged: DocumentFile, fileName: String) {
    // Keep an independently restorable ZIP if the provider also refuses to roll back.
    val savedName = "legado-previous-${UUID.randomUUID()}.zip"
    check(previous.renameTo(savedName)) { "无法保留原备份，请更换备份目录" }
    try {
        check(previous.name == savedName && staged.renameTo(fileName) && staged.name == fileName) {
            "无法替换备份文件 $fileName"
        }
    } catch (error: Throwable) {
        val restored = runCatching { previous.renameTo(fileName) && previous.name == fileName }
        if (!restored.getOrDefault(false)) {
            val backup = runCatching { previous.name }.getOrNull() ?: savedName
            throw IllegalStateException("无法还原备份文件名，请检查原备份 $backup", error)
        }
        throw error
    }
    runCatching {
        if (previous.uri != staged.uri && previous.name == savedName) previous.delete()
    }
}
