package io.legado.app.ui.rss.read

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Headers
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.FilterInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

internal object RssWebResourceProxy {

    private val videoExtensions = setOf(
        ".avi", ".cmfa", ".cmfv", ".m4s", ".m4v", ".m3u8", ".mov", ".mp4", ".ts", ".webm"
    )
    private val imageAndAudioExtensions = setOf(
        ".aac", ".avif", ".bmp", ".flac", ".gif", ".heic", ".heif", ".ico", ".jpeg", ".jpg",
        ".m4a", ".mp3", ".oga", ".ogg", ".opus", ".png", ".svg", ".wav", ".webp"
    )
    private val skippedRequestHeaders = setOf(
        "accept-encoding",
        "connection",
        "content-length",
        "cookie",
        "cookiejar",
        "host",
        "proxy",
        "transfer-encoding"
    )
    private val skippedResponseHeaders = setOf(
        "connection",
        "set-cookie",
        "transfer-encoding",
        "upgrade"
    )

    fun shouldProxy(
        url: String,
        method: String,
        isForMainFrame: Boolean,
        requestHeaders: Map<String, String>?,
        preloadUrl: String?,
        useCronetForVideo: Boolean = true,
    ): Boolean {
        if (isForMainFrame || (!method.equals("GET", ignoreCase = true)
                    && !method.equals("HEAD", ignoreCase = true))
        ) return false
        val scheme = url.substringBefore(':', "").lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (url == preloadUrl) return false

        val headers = requestHeaders.orEmpty()
        val destination = header(headers, "Sec-Fetch-Dest")?.trim()?.lowercase()
        when (destination) {
            "video" -> return useCronetForVideo
            "image", "audio" -> return true
        }

        // hls.js fetches playlists and segments with an empty destination and often Accept: */*.
        val accept = header(headers, "Accept")
            ?.split(',')
            ?.map { it.substringBefore(';').trim().lowercase() }
            .orEmpty()
        if (accept.any {
                it.startsWith("video/") || it == "application/vnd.apple.mpegurl" ||
                    it == "application/x-mpegurl" || it == "audio/mpegurl" || it == "audio/x-mpegurl"
            }
        ) return useCronetForVideo
        if (accept.any { it.startsWith("image/") || it.startsWith("audio/") }) return true

        val path = url.substringBefore('?').substringBefore('#').trimEnd('/').lowercase()
        if (videoExtensions.any(path::endsWith)) return useCronetForVideo
        if (imageAndAudioExtensions.any(path::endsWith)) return true
        if (header(headers, "Range").isNullOrBlank()) return false
        // Older WebViews may only send Range for a video stream. Keep explicit
        // non-media requests (e.g. a PDF reader fetching pages) on their original route.
        if (useCronetForVideo || (!destination.isNullOrEmpty() && destination != "empty")) return true
        return accept.any { it.isNotEmpty() && it != "*/*" && it != "application/octet-stream" }
    }

    fun requestHeaders(
        sourceHeaders: Map<String, String>,
        webViewHeaders: Map<String, String>?,
        cookie: String?
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        addHeaders(result, sourceHeaders)
        addHeaders(result, webViewHeaders.orEmpty())
        if (!cookie.isNullOrBlank()) result["Cookie"] = cookie
        return result
    }

    fun responseHeaders(headers: Headers): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        headers.names().forEach { name ->
            if (name.lowercase() !in skippedResponseHeaders) {
                result[name] = headers.values(name).joinToString(", ")
            }
        }
        return result
    }

    fun mimeType(contentType: String?): String? = contentType
        ?.substringBefore(';')
        ?.trim()
        ?.takeIf(String::isNotEmpty)

    fun encoding(contentType: String?): String? = contentType
        ?.split(';')
        ?.asSequence()
        ?.drop(1)
        ?.map(String::trim)
        ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
        ?.substringAfter('=')
        ?.trim(' ', '"', '\'')
        ?.takeIf(String::isNotEmpty)

    fun supportsStatus(code: Int): Boolean = code in 100..299 || code in 400..599

    fun reasonPhrase(message: String): String {
        val ascii = message.filter { it.code in 0x20..0x7e }.trim()
        return ascii.ifEmpty { "OK" }
    }

    private fun addHeaders(target: MutableMap<String, String>, headers: Map<String, String>) {
        headers.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()
                && name.lowercase() !in skippedRequestHeaders
            ) {
                target.keys.firstOrNull { it.equals(name, ignoreCase = true) }?.let(target::remove)
                target[name] = value
            }
        }
    }

    private fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

// Keep only the two most recent open MP4 ranges for this page. Record them before
// dispatching to IO, since redirects and slow headers can reorder the responses.
internal class RssVideoSeekHistory {
    class Seek(val url: String, val offset: Long) {
        @Volatile
        var followed = false

        @Volatile
        var superseded = false
    }

    private var previous: Seek? = null
    private var latest: Seek? = null

    @Synchronized
    fun record(url: String, method: String, headers: Map<String, String>?): Seek? {
        if (method != "GET" || headers == null) return null
        val range = headers.entries.firstOrNull { it.key.equals("Range", true) }?.value
            ?: return null
        val offset = OPEN_RANGE.matchEntire(range.trim())?.groupValues?.get(1)?.toLongOrNull()
            ?: return null
        if (!url.substringBefore('?').substringBefore('#').trimEnd('/').endsWith(".mp4", true)) {
            return null
        }
        val dest = headers.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value
        if (dest != null && !dest.equals("video", true)) return null

        val last = latest
        if (last != null && last.url == url && last.offset != offset) {
            last.followed = true
            // Retries and a jump back to the original offset don't count as a third seek.
            previous?.takeIf { it.offset != offset }?.superseded = true
            previous = last
        } else {
            previous = null
        }
        return Seek(url, offset).also { latest = it }
    }

    private companion object {
        val OPEN_RANGE = Regex("bytes=(\\d+)-", RegexOption.IGNORE_CASE)
    }
}

internal class RssProxyResponseInputStream(
    private val response: Response,
    body: ResponseBody,
) : FilterInputStream(body.byteStream()) {

    private enum class State { WAITING, IN_USE, CLOSED }

    private val state = AtomicReference(State.WAITING)
    private val rangeStart = response.initialRangeOffset()
    private var initialRangeOffset = rangeStart ?: 0L
    private var cleanup: Job? = null

    // Seeking can abandon a range or an entire HLS request before its headers
    // arrive. WebView may then neither take nor close the stream. Only release
    // unclaimed responses, including when the page is destroyed.
    fun releaseIfUnused(
        scope: CoroutineScope,
        graceMillis: Long = 4_000,
        seek: RssVideoSeekHistory.Seek? = null,
    ) {
        val request = response.request
        if (request.method != "GET") return
        val range = request.header("Range")
        if (range == null) {
            if (response.code != 200 || response.header("Content-Range") != null ||
                !response.isHlsResource()
            ) return
        } else {
            if (rangeStart == null || !range.trim().endsWith('-')) return
            val video = response.body.contentType()?.type == "video" ||
                request.header("Sec-Fetch-Dest").equals("video", ignoreCase = true) ||
                request.url.encodedPath.trimEnd('/').endsWith(".mp4", ignoreCase = true)
            if (!video) return
        }

        // Only shorten the wait if another seek was already pending when headers
        // arrived. Keep the full grace period for startup and any single jump.
        val pending = seek?.takeIf { it.followed && it.offset == rangeStart && it.offset > 0 }
        cleanup = scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                if (pending != null && graceMillis > SEEK_GRACE_MILLIS) {
                    delay(SEEK_GRACE_MILLIS)
                    if (!pending.superseded) delay(graceMillis - SEEK_GRACE_MILLIS)
                } else {
                    delay(graceMillis)
                }
            } finally {
                if (state.compareAndSet(State.WAITING, State.CLOSED)) {
                    runCatching { closeResponse() }
                }
            }
        }
    }

    private fun claim() {
        if (state.get() == State.IN_USE) return
        if (state.compareAndSet(State.WAITING, State.IN_USE)) {
            cleanup?.cancel()
        } else if (state.get() == State.CLOSED) {
            throw IOException("Stream closed")
        }
    }

    // WebView seeks the request Range before inspecting our 206 response headers. Cronet's
    // body already starts there, so acknowledge that initial seek without discarding it twice.
    override fun skip(byteCount: Long): Long {
        claim()
        if (byteCount <= 0) return 0
        val alreadySkipped = minOf(byteCount, initialRangeOffset)
        initialRangeOffset -= alreadySkipped
        return alreadySkipped + if (byteCount > alreadySkipped) {
            super.skip(byteCount - alreadySkipped)
        } else 0
    }

    // available() describes buffered bytes, not the full resource size. WebView otherwise
    // uses it to reject an absolute Range offset that exceeds the remaining partial body.
    override fun available(): Int {
        claim()
        return if (response.code == 206) 0 else super.available()
    }

    // WebView may query available() and read() again after EOF; it owns close().
    override fun read(): Int = try {
        claim()
        initialRangeOffset = 0
        super.read()
    } catch (error: Throwable) {
        close()
        throw error
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
        claim()
        if (length > 0) initialRangeOffset = 0
        super.read(buffer, offset, length)
    } catch (error: Throwable) {
        close()
        throw error
    }

    override fun close() {
        if (state.getAndSet(State.CLOSED) == State.CLOSED) return
        cleanup?.cancel()
        closeResponse()
    }

    private fun closeResponse() {
        try {
            super.close()
        } finally {
            response.close()
        }
    }

    private fun Response.isHlsResource(): Boolean {
        val type = body.contentType()
        if (type?.type == "image") return false
        if (type?.subtype in HLS_SUBTYPES) return true
        // Signed redirect targets may no longer carry the segment extension.
        return generateSequence(this) { it.priorResponse }.any {
            val path = it.request.url.encodedPath.trimEnd('/')
            path.substringAfterLast('.', "").lowercase() in HLS_EXTENSIONS
        }
    }

    private fun Response.initialRangeOffset(): Long? {
        if (code != 206) return null
        val requested = REQUEST_RANGE.matchEntire(request.header("Range")?.trim().orEmpty())
            ?: return null
        val returned = CONTENT_RANGE.matchEntire(header("Content-Range")?.trim().orEmpty())
            ?: return null
        val start = returned.groupValues[1].toLongOrNull() ?: return null
        val end = returned.groupValues[2].toLongOrNull() ?: return null
        if (start > end || requested.groupValues[1].toLongOrNull() != start) return null
        val total = returned.groupValues[3]
        if (total != "*" && (total.toLongOrNull()?.let { it > end } != true)) return null
        val requestedEnd = requested.groupValues[2]
        if (requestedEnd.isNotEmpty()
            && (requestedEnd.toLongOrNull()?.let { it >= end } != true)) return null
        return start
    }

    private companion object {
        val HLS_EXTENSIONS = setOf("m3u8", "ts", "m4s", "cmfa", "cmfv")
        val HLS_SUBTYPES = setOf("vnd.apple.mpegurl", "x-mpegurl", "mpegurl", "mp2t", "iso.segment")
        const val SEEK_GRACE_MILLIS = 1_500L
        val REQUEST_RANGE = Regex("bytes=(\\d+)-(\\d*)", RegexOption.IGNORE_CASE)
        val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE)
    }
}
