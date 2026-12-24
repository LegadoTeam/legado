package io.legado.app.help.storage

import android.content.Context
import android.net.Uri
import io.legado.app.R
import io.legado.app.utils.inputStream
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import java.util.zip.ZipInputStream

private val backupRestoreFileNames by lazy { selectedBackupFileNames { true }.toSet() }

internal fun isBackupRootEntry(path: String): Boolean = path.removePrefix("./") in backupRestoreFileNames

internal fun isBackupRestoreEntry(path: String): Boolean {
    val name = path.removePrefix("./")
    return isBackupRootEntry(name) ||
        ('/' in name && name.substringBefore('/') in backupMediaDirectoryNames)
}

/**
 * 分享/长按打开的备份压缩包本地密码校验。
 * 仅读取恢复时确实需要解密的 cookies.json 和 runtimeSourceCache.json，不解压整个备份。
 */
internal sealed class BackupPasswordState {
    object NotRequired : BackupPasswordState()

    // The normal restore path validates the entire file before changing any data.
    object VerifyOnRestore : BackupPasswordState()

    class Required(private val encryptedEntries: Map<String, String>) : BackupPasswordState() {
        fun verify(password: String): Boolean {
            if (password.isBlank() || encryptedEntries.isEmpty()) return false
            val aes = BackupAES(password)
            return encryptedEntries.values.all { raw ->
                runCatching {
                    val plain = if (raw.isJsonArray()) {
                        raw
                    } else {
                        aes.decryptStr(raw)
                    }
                    plain.isJsonArray() || plain.isJsonObject()
                }.getOrDefault(false)
            }
        }
    }
}

internal object BackupArchivePasswordCheck {

    private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024

    fun inspect(context: Context, uri: Uri): BackupPasswordState {
        val checkCookies = !BackupConfig.ignoreCookies
        val checkRuntimeCaches = !BackupConfig.ignoreSourceVariables
        if (!checkCookies && !checkRuntimeCaches) return BackupPasswordState.NotRequired
        val entries = linkedMapOf<String, String>()
        var hasBackupData = false
        uri.inputStream(context).getOrThrow().use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.removePrefix("./")
                    if (!entry.isDirectory && isBackupRestoreEntry(name)) hasBackupData = true
                    val needCookies = checkCookies && name == BackupConfig.cookieFileName
                    val needRuntimeCaches = checkRuntimeCaches && name == BackupConfig.runtimeSourceCacheFileName
                    if (!entry.isDirectory && (needCookies || needRuntimeCaches)) {
                        val bytes = zip.readBytes(MAX_ENTRY_BYTES)
                        if (bytes.size == MAX_ENTRY_BYTES && zip.read() != -1) {
                            return BackupPasswordState.VerifyOnRestore
                        }
                        val raw = String(bytes, Charsets.UTF_8)
                        // Restore requires a local password even for legacy source-variable arrays.
                        require(raw.isNotBlank() && (!needCookies || !raw.isJsonArray())) {
                            context.getString(R.string.wrong_format)
                        }
                        entries[name] = raw
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        require(hasBackupData) { context.getString(R.string.wrong_format) }
        return if (entries.isEmpty()) {
            BackupPasswordState.NotRequired
        } else {
            BackupPasswordState.Required(entries)
        }
    }
}

private fun ZipInputStream.readBytes(limit: Int): ByteArray {
    val buffer = ByteArray(8192)
    val out = java.io.ByteArrayOutputStream()
    var total = 0
    while (total < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - total))
        if (read < 0) break
        out.write(buffer, 0, read)
        total += read
    }
    return out.toByteArray()
}
