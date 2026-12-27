package io.legado.app.help.update

import android.app.DownloadManager

/** 同一安装包的一次下载。手选来源只有一个地址，通知重试从本次选择的来源开始。 */
internal data class UpdateDownload(
    val urls: List<String>,
    val expectedSize: Long,
    private val index: Int = 0,
    val renamed: Boolean = false
) {
    val url: String get() = urls[index]

    fun sizeMatches(bytes: Long): Boolean = expectedSize <= 0L || bytes == expectedSize

    fun retry(reason: Int): UpdateDownload? = when (reason) {
        DownloadManager.ERROR_FILE_ALREADY_EXISTS ->
            if (renamed) null else copy(renamed = true)
        in 400..599,
        DownloadManager.ERROR_HTTP_DATA_ERROR,
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE,
        DownloadManager.ERROR_TOO_MANY_REDIRECTS,
        DownloadManager.ERROR_CANNOT_RESUME ->
            if (index < urls.lastIndex) copy(index = index + 1) else null
        else -> null
    }
}
