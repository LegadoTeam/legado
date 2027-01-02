package io.legado.app.help.update

import android.app.DownloadManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDownloadTest {
    private val urls = resolveAppUpdateCdnUrls("legado_app_3.26122721_release.apk", false)
    private val download = UpdateDownload(urls, 1234L)

    @Test
    fun mirrorsAreTriedOnceInOrderForNetworkFailures() {
        for (reason in listOf(
            403, 404, 500, 503,
            DownloadManager.ERROR_HTTP_DATA_ERROR,
            DownloadManager.ERROR_UNHANDLED_HTTP_CODE,
            DownloadManager.ERROR_TOO_MANY_REDIRECTS,
            DownloadManager.ERROR_CANNOT_RESUME
        )) {
            val first = checkNotNull(download.retry(reason))
            val second = checkNotNull(first.retry(reason))
            assertEquals(urls, listOf(download.url, first.url, second.url))
            assertNull(second.retry(reason))
            assertEquals(download.expectedSize, second.expectedSize)
            assertEquals(urls, second.urls)
        }
    }

    @Test
    fun explicitSourceAndLocalFailuresDoNotSwitchMirrors() {
        assertNull(UpdateDownload(listOf(urls[1]), 0L).retry(404))
        for (reason in listOf(
            DownloadManager.ERROR_UNKNOWN,
            DownloadManager.ERROR_INSUFFICIENT_SPACE,
            DownloadManager.ERROR_FILE_ERROR,
            DownloadManager.ERROR_DEVICE_NOT_FOUND
        )) {
            assertNull(download.retry(reason))
        }
    }

    @Test
    fun existingFileChangesOnlyTheLocalNameOnce() {
        val retry = checkNotNull(download.retry(DownloadManager.ERROR_FILE_ALREADY_EXISTS))
        assertEquals(download.url, retry.url)
        assertTrue(retry.renamed)
        assertNull(retry.retry(DownloadManager.ERROR_FILE_ALREADY_EXISTS))
    }

    @Test
    fun knownReleaseSizeRejectsTruncatedAndOversizedResponses() {
        assertTrue(download.sizeMatches(1234L))
        assertFalse(download.sizeMatches(0L))
        assertFalse(download.sizeMatches(1233L))
        assertFalse(download.sizeMatches(1235L))
        assertTrue(download.copy(expectedSize = 0L).sizeMatches(1234L))
    }
}
