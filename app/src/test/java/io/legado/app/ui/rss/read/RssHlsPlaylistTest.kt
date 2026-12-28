package io.legado.app.ui.rss.read

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RssHlsPlaylistTest {
    private val entry = "https://video.example/entry/live.m3u8"
    private val target = "https://video.example/live/hd/main.m3u8?session=x"

    private fun response(
        content: String,
        url: String = target,
        type: String = "application/vnd.apple.mpegurl",
        status: Int = 200,
        range: String? = null,
    ): Response {
        val request = Request.Builder().url(url).apply {
            if (range != null) header("Range", range)
        }.build()
        val body = content.toByteArray().toResponseBody(type.toMediaType())
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .priorResponse(Response.Builder()
                .request(Request.Builder().url(entry).build())
                .protocol(Protocol.HTTP_1_1).code(302).message("Found").build())
            .code(status).message("OK")
            .header("Content-Length", body.contentLength().toString())
            .header("ETag", "before")
            .header("Access-Control-Allow-Origin", "*")
            .body(body).build()
    }

    @Test
    fun redirectedPlaylistsResolveSegmentsAndQuotedUrisFromTheFinalLocation() {
        val original = listOf(
            "#EXTM3U", "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"500@0\"",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"../key?k=1,2\"",
            "#EXTINF:4,Title", "seg.ts?x=a%2Fb&y=b+c",
            "#EXT-X-STREAM-INF:BANDWIDTH=123", "../audio/index.m3u8",
            "#EXT-X-ENDLIST", "",
        ).joinToString("\r\n")
        val expected = original
            .replace("init.mp4", "https://video.example/live/hd/init.mp4")
            .replace("../key", "https://video.example/live/key")
            .replace("seg.ts", "https://video.example/live/hd/seg.ts")
            .replace("../audio", "https://video.example/live/audio")
        response(original).forWebViewPlaylist(entry).use { out ->
            assertEquals(expected, out.body.string())
            assertEquals(expected.toByteArray().size.toString(), out.header("Content-Length"))
            assertEquals("*", out.header("Access-Control-Allow-Origin"))
            assertNull(out.header("ETag"))
        }
    }

    @Test
    fun absoluteAndVariableReferencesStayIntactAcrossOrigins() {
        val lines = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,NAME=\"/audio/a.m3u8\",URI=\"/audio/a.m3u8\"\n" +
            "https://cdn.example/seg.ts?y=%2B\n# comment URI=\"../keep\"\n" +
            "data:application/octet-stream;base64,AA==\n{\$variant}/a.ts\n"
        response(lines, "https://edge.example/v/list.m3u8").forWebViewPlaylist(entry).use {
            assertEquals(lines.replace("URI=\"/audio/a.m3u8", "URI=\"https://edge.example/audio/a.m3u8"), it.body.string())
        }
    }

    @Test
    fun oversizedRewritesAndInvalidInputKeepTheStreamReadable() {
        val list = "#EXTM3U\n" + "v.ts\n".repeat(1100)
        response(list, "https://video.example/" + "v".repeat(1024) + "/index.m3u8").use {
            assertSame(it, it.forWebViewPlaylist(entry))
            assertEquals(list, it.body.string())
        }
        val malformed = "#EXTM3U-invalid\nseg.ts\n"
        response(malformed).use {
            assertSame(it, it.forWebViewPlaylist(entry))
            assertEquals(malformed, it.body.string())
        }
    }

    @Test
    fun directPartialBinaryAndOversizedBodiesAreUntouched() {
        val playlist = "#EXTM3U\npartial.ts\n"
        for (res in listOf(
            response(playlist, entry),
            response(playlist).newBuilder().priorResponse(null).build(),
            response(playlist, status = 206),
            response(playlist, range = "bytes=0-"),
            response("not a playlist"),
            response(playlist + "x".repeat(1024 * 1024)),
        )) {
            res.use { assertSame(it, it.forWebViewPlaylist(entry)) }
        }
        response(playlist, "https://video.example/v.mp4", "video/mp4").use {
            assertSame(it, it.forWebViewPlaylist("https://video.example/video.mp4"))
        }
    }
}
