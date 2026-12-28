package io.legado.app.ui.rss.read

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RssVideoResponseLifecycleTest {
    private fun stream(
        range: String = "bytes=100-",
        code: Int = 206,
        contentType: String = "video/mp4",
        onClose: () -> Unit = {},
    ): RssProxyResponseInputStream {
        val source = object : ForwardingSource(Buffer().writeUtf8("abcdef")) {
            override fun close() {
                onClose()
                super.close()
            }
        }
        val body = source.buffer().asResponseBody(contentType.toMediaType())
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.com/stream").header("Range", range).build())
            .protocol(Protocol.HTTP_1_1).code(code).message("OK")
            .header("Content-Range", "bytes 100-105/106").body(body).build()
        return RssProxyResponseInputStream(response, body)
    }

    @Test
    fun abandonedResponseExpiresAndClosesOnlyOnce() = runBlocking {
        val closed = CountDownLatch(1)
        val count = AtomicInteger()
        val abandoned = stream {
            count.incrementAndGet()
            closed.countDown()
        }
        abandoned.releaseIfUnused(this, graceMillis = 20)
        assertTrue(closed.await(3, TimeUnit.SECONDS))
        assertThrows(IOException::class.java) { abandoned.read() }
        abandoned.close()
        assertEquals(1, count.get())
    }

    @Test
    fun claimedParallelRequestsRemainReadableWhenThePageStopsWaiting() = runBlocking<Unit> {
        val job = Job()
        val scope = CoroutineScope(job)
        val bySkip = stream()
        val byAvailable = stream()
        val byRead = stream()
        val byBuffer = stream()
        val unused = stream()
        val manuallyClosed = stream()
        val all = listOf(bySkip, byAvailable, byRead, byBuffer, unused, manuallyClosed)
        try {
            all.forEach { it.releaseIfUnused(scope) }
            assertEquals(100L, bySkip.skip(100))
            assertEquals(0, byAvailable.available())
            assertEquals('a'.code, byRead.read())
            assertEquals(2, byBuffer.read(ByteArray(2)))
            manuallyClosed.close()
            job.cancelAndJoin()
            assertEquals('a'.code, bySkip.read())
            assertEquals('a'.code, byAvailable.read())
            assertEquals('b'.code, byRead.read())
            assertEquals('c'.code, byBuffer.read())
            assertThrows(IOException::class.java) { unused.read() }
            assertThrows(IOException::class.java) { manuallyClosed.read() }
        } finally {
            job.cancel()
            all.forEach { it.close() }
        }
    }

    @Test
    fun responseArrivingAfterPageDestructionIsReleased() = runBlocking<Unit> {
        val page = Job()
        page.cancelAndJoin()
        val closed = CountDownLatch(1)
        stream { closed.countDown() }.use {
            it.releaseIfUnused(CoroutineScope(page))
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { it.read() }
        }
    }

    @Test
    fun onlyMatchingOpenEndedVideoRangesAreEligible() = runBlocking {
        for (other in listOf(
            stream(range = "bytes=100-105"),
            stream(range = "bytes=50-"),
            stream(contentType = "image/jpeg"),
            stream(code = 200),
        )) {
            other.use {
                it.releaseIfUnused(this, graceMillis = 0)
                assertEquals('a'.code, it.read())
            }
        }
    }
}
