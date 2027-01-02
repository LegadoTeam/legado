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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RssVideoResponseLifecycleTest {
    private fun stream(
        range: String? = "bytes=100-",
        code: Int = 206,
        contentType: String = "video/mp4",
        contentRange: String? = if (code == 206) "bytes 100-105/106" else null,
        path: String = "stream",
        redirectedFrom: String? = null,
        method: String = "GET",
        onClose: () -> Unit = {},
    ): RssProxyResponseInputStream {
        val source = object : ForwardingSource(Buffer().writeUtf8("abcdef")) {
            override fun close() {
                onClose()
                super.close()
            }
        }
        val body = source.buffer().asResponseBody(contentType.toMediaType())
        val request = Request.Builder().url("https://example.com/$path").method(method, null)
        if (range != null) request.header("Range", range)
        val response = Response.Builder()
            .request(request.build())
            .protocol(Protocol.HTTP_1_1).code(code).message("OK")
            .apply {
                if (contentRange != null) header("Content-Range", contentRange)
                if (redirectedFrom != null) {
                    priorResponse(Response.Builder()
                        .request(Request.Builder().url(redirectedFrom).build())
                        .protocol(Protocol.HTTP_1_1).code(302).message("Found").build())
                }
            }.body(body).build()
        return RssProxyResponseInputStream(response, body)
    }

    private val video = "https://example.com/movie.MP4/?v=1"

    private fun RssVideoSeekHistory.request(offset: Long, url: String = video) =
        checkNotNull(record(url, "GET", mapOf("range" to "Bytes=$offset-")))

    @Test
    fun onlyDistinctOffsetsOfOneVideoCanSupersedeAnOlderRequest() {
        val history = RssVideoSeekHistory()
        val first = history.request(100)
        val next = history.request(400)
        assertTrue(first.followed)
        assertFalse(first.superseded)
        val last = history.request(200)
        assertTrue(first.superseded)
        assertFalse(next.superseded)
        assertFalse(last.followed)

        for ((middle, end) in listOf(100L to 200L, 200L to 200L, 200L to 100L)) {
            val retry = history.request(100)
            history.request(middle)
            history.request(end)
            assertFalse(retry.superseded)
        }
        val other = history.request(500)
        history.request(200, "$video&other")
        history.request(300)
        assertFalse(other.followed)
        assertFalse(other.superseded)
    }

    @Test
    fun unrelatedRequestsDoNotQualifyAsVideoSeeks() {
        val history = RssVideoSeekHistory()
        val open = mapOf("Range" to "bytes=200-")
        assertNull(history.record(video, "HEAD", open))
        assertNull(history.record(video, "GET", null))
        assertNull(history.record("https://example.com/seg.m4s?file=.mp4", "GET", open))
        assertNull(history.record(video, "GET", open + ("Sec-Fetch-Dest" to "empty")))
        for (value in listOf("bytes=5-8", "bytes=-5", "bytes=3-,6-", "bytes=9223372036854775808-")) {
            assertNull(history.record(video, "GET", mapOf("Range" to value)))
        }
    }

    @Test
    fun onlyUnclaimedRangesOvertakenBeforeHeadersExpireEarly() = runBlocking<Unit> {
        val scope = CoroutineScope(Job())
        val expired = CountDownLatch(1)
        val unused = stream { expired.countDown() }
        val claimed = stream()
        val single = stream()
        val beforeSeek = stream()
        val different = stream()
        val startup = stream(range = "bytes=0-", contentRange = "bytes 0-5/6")
        val survivors = listOf(claimed, single, beforeSeek, different, startup)
        fun watch(input: RssProxyResponseInputStream, seek: RssVideoSeekHistory.Seek) =
            input.releaseIfUnused(scope, graceMillis = 60_000, seek = seek)
        try {
            val late = RssVideoSeekHistory()
            watch(beforeSeek, late.request(100))
            late.request(200)
            late.request(300)

            val once = RssVideoSeekHistory()
            val initial = once.request(100)
            once.request(200)
            watch(single, initial)

            val history = RssVideoSeekHistory()
            val start = history.request(0)
            val wrongOffset = history.request(50)
            val first = history.request(100)
            history.request(300)
            watch(startup, start)
            watch(different, wrongOffset)
            watch(claimed, first)
            assertEquals(100L, claimed.skip(100))
            watch(unused, first)
            history.request(200)

            assertTrue(expired.await(8, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { unused.read() }
            survivors.forEach { assertEquals('a'.code, it.read()) }
        } finally {
            (survivors + unused).forEach { it.close() }
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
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
    fun unclaimedHlsSegmentsAndPlaylistsExpireEvenAfterRedirects() = runBlocking {
        for (segment in listOf(
            stream(null, 200, "video/mp2t"),
            stream(null, 200, "video/iso.segment"),
            stream(null, 200, "application/vnd.apple.mpegurl"),
            stream(null, 200, path = "part.M4S?index=2"),
            stream(null, 200, path = "live/list.m3u8"),
            stream(null, 200, path = "audio.cmfa"),
            stream(null, 200, path = "video.cmfv"),
            stream(null, 200, redirectedFrom = "https://example.com/chunk.ts?token=1"),
        )) {
            segment.use {
                it.releaseIfUnused(this, graceMillis = 0)
                assertThrows(IOException::class.java) { it.read() }
            }
        }
    }

    @Test
    fun pageCancellationReleasesOnlyUnclaimedHlsSegments() = runBlocking<Unit> {
        val page = Job()
        val scope = CoroutineScope(page)
        stream(null, 200, path = "active.ts").use { active ->
            stream(null, 200, path = "discarded.m4s").use { discarded ->
                active.releaseIfUnused(scope)
                discarded.releaseIfUnused(scope)
                assertEquals('a'.code, active.read())
                page.cancelAndJoin()
                assertEquals('b'.code, active.read())
                assertThrows(IOException::class.java) { discarded.read() }
            }
        }
    }

    @Test
    fun wholeSegmentCleanupSkipsNonHlsAndPartialResponses() = runBlocking {
        for (other in listOf(
            stream(null, 200, path = "movie.mp4"),
            stream(null, 200, path = "stream?name=part.ts"),
            stream(null, 200, "image/png", path = "part.ts"),
            stream(null, 200, path = "part.m4s", method = "HEAD"),
            stream(null, 404, path = "part.ts"),
            stream(null, 206, path = "part.ts"),
            stream(null, 200, path = "part.ts", contentRange = "bytes 0-5/6"),
            stream("bytes=0-", 200, path = "part.ts"),
            stream("bytes=100-105", 206, path = "part.m4s"),
        )) {
            other.use {
                it.releaseIfUnused(this, graceMillis = 0)
                assertEquals('a'.code, it.read())
            }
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
