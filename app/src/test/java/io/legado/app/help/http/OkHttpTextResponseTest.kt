package io.legado.app.help.http

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

class OkHttpTextResponseTest {
    private val articleUrl = "https://example.test/article"
    private val text = "江边的风吹过柳树"
    private val media = "text/html; charset=GBK".toMediaType()
    private val plain = text.toByteArray(charset("GBK"))
    private val compressed = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(plain) }
    }.toByteArray()

    private fun response(request: Request) = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .header("Content-Encoding", "GZip")
        .header("Content-Length", compressed.size.toString())
        .body(compressed.toResponseBody(media))

    @Test
    fun explicitGzipIsDecodedForStringsButPreservedForBytes() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor(DecompressInterceptor)
            .addInterceptor { response(it.request()).build() }
            .build()
        val result = client.newCallStrResponse {
            url(articleUrl)
            header("Accept-Encoding", "gzip")
        }
        assertEquals(text, result.body)
        assertEquals("gzip", result.raw.request.header("Accept-Encoding"))
        assertNull(result.raw.header("Content-Encoding"))
        assertNull(result.raw.header("Content-Length"))
        client.newCallResponse {
            url(articleUrl)
            header("Accept-Encoding", "gzip")
        }.use {
            assertEquals("GZip", it.header("Content-Encoding"))
            assertArrayEquals(compressed, it.body.bytes())
        }
        val automatic = client.newCallStrResponse { url(articleUrl) }
        assertEquals(text, automatic.body)
        assertNull(automatic.raw.header("Content-Encoding"))
    }

    @Test
    fun alreadyDecodedTextHonorsTheDeclaredCharset() {
        val request = Request.Builder().url(articleUrl).header("Accept-Encoding", "gzip").build()
        response(request).removeHeader("Content-Encoding").removeHeader("Content-Length")
            .body(plain.toResponseBody(media)).build().use {
                assertSame(it, it.decompressForText())
                assertEquals(text, it.body.text())
            }
    }

    @Test
    fun headPartialAndMultipleEncodingsAreLeftIntact() {
        val request = Request.Builder().url(articleUrl).header("Accept-Encoding", "gzip").build()
        for (builder in listOf(
            response(request.newBuilder().head().build()),
            response(request.newBuilder().header("Range", "bytes=3-").build()),
            response(request).code(206),
            response(request).header("Content-Range", "bytes 0-2/12"),
            response(request).addHeader("Content-Encoding", "gzip"),
            response(request.newBuilder().removeHeader("Accept-Encoding").build()),
        )) {
            builder.build().use {
                assertSame(it, it.decompressForText())
                assertArrayEquals(compressed, it.body.bytes())
            }
        }
    }

    @Test
    fun brokenExplicitCompressionReleasesTheBody() {
        val request = Request.Builder().url(articleUrl).header("Accept-Encoding", "gzip").build()
        var closed = false
        val source = object : ForwardingSource(Buffer().writeByte(0)) {
            override fun close() {
                closed = true
                super.close()
            }
        }
        val result = response(request).body(source.buffer().asResponseBody(media)).build()
        assertThrows(IOException::class.java) { result.decompressForText().body.text() }
        assertTrue(closed)
    }
}
