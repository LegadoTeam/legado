package io.legado.app.ui.rss.read

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import java.nio.charset.CharacterCodingException

private const val MAX_PLAYLIST_BYTES = 1024L * 1024
private val playlistPrefix = "#EXTM3U".encodeUtf8()
private val uriAttribute = Regex("""[:,]\s*URI="([^"]+)"""")
private val absoluteUri = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

// WebResourceResponse cannot expose Cronet's final URL to hls.js. Only rebase links
// that would otherwise resolve differently from the original WebView request.
internal fun Response.forWebViewPlaylist(originalUrl: String): Response {
    if (priorResponse == null || code != 200 || request.method != "GET" ||
        request.header("Range") != null || header("Content-Range") != null ||
        body.contentLength() > MAX_PLAYLIST_BYTES
    ) return this
    val target = request.url
    val original = originalUrl.toHttpUrlOrNull() ?: return this
    if (original == target) return this
    val playlistType = body.contentType()?.subtype
    if (playlistType != "vnd.apple.mpegurl" && playlistType != "x-mpegurl" &&
        playlistType != "mpegurl" && !target.encodedPath.trimEnd('/').endsWith(".m3u8", true) &&
        !original.encodedPath.trimEnd('/').endsWith(".m3u8", true)
    ) return this

    fun resolve(value: String): String {
        if (value.isBlank() || absoluteUri.containsMatchIn(value) || "{\$" in value) return value
        val url = target.resolve(value) ?: return value
        return if (url == original.resolve(value)) value else url.toString()
    }

    try {
        if (!body.source().rangeEquals(0L, playlistPrefix)) return this
        val bytes = peekBody(MAX_PLAYLIST_BYTES + 1).bytes()
        if (bytes.size > MAX_PLAYLIST_BYTES) return this
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return this
        }
        if (text.substringBefore('\n').removeSuffix("\r") != "#EXTM3U") return this
        val updated = Buffer()
        var changed = false
        for (line in text.splitToSequence('\n')) {
            // HLS tags have at most one URI attribute. Keep titles and comments verbatim.
            val result = when {
                line.startsWith("#EXT-X-") -> {
                    val attr = uriAttribute.find(line)?.groups?.get(1)
                    if (attr == null) line else line.replaceRange(attr.range, resolve(attr.value))
                }
                line.startsWith('#') || line.isBlank() -> line
                else -> line.trim().let { line.replaceFirst(it, resolve(it)) }
            }
            if (line != result) changed = true
            if (updated.size > 0) updated.writeByte(10)
            updated.writeUtf8(result)
            // A long redirect path may expand every short segment name.
            if (updated.size > MAX_PLAYLIST_BYTES) return this
        }
        if (!changed) return this
        val newBody = updated.asResponseBody(body.contentType(), updated.size)
        close()
        return newBuilder().body(newBody)
            .header("Content-Length", newBody.contentLength().toString())
            .removeHeader("ETag")
            .removeHeader("Content-MD5")
            .removeHeader("Digest")
            .build()
    } catch (error: Throwable) {
        close()
        throw error
    }
}
