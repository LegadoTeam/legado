package io.legado.app.model.webBook

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Base64
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.api.controller.BookController
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.book.BookHelp
import io.legado.app.model.ImageProvider
import io.legado.app.model.analyzeRule.AnalyzeByXPath
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.BitmapUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.defaultSharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class SourceContentCompatibilityTest {
    private val sources get() = InstrumentationRegistry.getInstrumentation().context.assets
        .open("issue1180-content-rules.json").bufferedReader().use {
            GSON.fromJson(it, Array<BookSource>::class.java)
        }
    private val html = """
        <div class="chapter_content">您现在阅读的是<a href="https://www.303wx.com">303文学<a/>www.303wx.com提供的《示例》<br>正文第一段<br>正文第二段<br>【请收藏 303文学 303wx.com】</div>
    """.trimIndent()

    @Test
    fun sourceAndExplicitProxyOptionsSelectTheClientWithoutSendingAProxyHeader() = runBlocking {
        val destination = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response = newFixedLengthResponse("direct")
        }
        val proxy = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val headers = session.headers
                val result = when {
                    headers.keys.any { it.trim().equals("proxy", true) } -> "unexpected proxy header"
                    headers["host"] != "127.0.0.1:${destination.listeningPort}" -> "unexpected host"
                    else -> headers["x-label"] ?: "missing label"
                }
                return newFixedLengthResponse(result)
            }
        }
        try {
            destination.start()
            proxy.start()
            val url = "http://127.0.0.1:${destination.listeningPort}/chapter"
            val endpoint = "http://127.0.0.1:${proxy.listeningPort}"
            val source = BookSource(
                bookSourceUrl = url,
                enabledCookieJar = false,
                header = """{" Proxy ":" $endpoint ","pRoXy":"$endpoint","X-Label":"source"}""",
            )
            val fromSource = AnalyzeUrl(url, source = source, hasLoginHeader = false)
            assertEquals("source", fromSource.getStrResponseAwait(useWebView = false).body)

            // An explicit map replaces the source map, even if the latter would conflict.
            source.header = """{"proxy":"$endpoint","Proxy":"http://127.0.0.1:${destination.listeningPort}"}"""
            val failure = assertThrows(IllegalArgumentException::class.java) {
                AnalyzeUrl(url, source = source, hasLoginHeader = false)
            }
            assertEquals("Conflicting proxy options", failure.message)
            val explicit = AnalyzeUrl(
                url, source = source, hasLoginHeader = false,
                headerMapF = mapOf("PROXY" to " $endpoint ", "X-Label" to "explicit"),
            )
            assertEquals("explicit", explicit.getStrResponseAwait(useWebView = false).body)
        } finally {
            proxy.stop()
            destination.stop()
        }
    }

    @Test
    fun originalTextNodeAndReplacementRulesRetainChapterContent() = runBlocking {
        val result = analyze(sources[0], html)
        assertEquals(listOf("正文第一段", "正文第二段"), result.lines().map { it.trim() }.filter { it.isNotBlank() })
        val xpath = AnalyzeByXPath(html).getString("//div[@class='chapter_content']/text()")!!
        assertTrue(xpath.contains("正文第一段"))
        assertTrue(xpath.contains("正文第二段"))
        assertFalse(xpath.contains("303文学\n"))
    }

    @Test
    fun originalJavascriptBase64AndBookNameReplacementRulesRetainContent() = runBlocking {
        val encoded = Base64.encodeToString("<p>正文第一段</p><p>正文第二段</p><p>喜欢测试书籍</p>".toByteArray(), Base64.NO_WRAP)
        val result = analyze(sources[1], "<script>var content='$encoded';</script>")
        assertTrue(result.contains("正文第一段"))
        assertTrue(result.contains("正文第二段"))
        assertFalse(result.contains("喜欢测试书籍"))
    }

    @Test
    fun directoryDisplayReversalDoesNotChangeSourceRefreshOrderOrChapterIdentity() = runBlocking {
        val baseUrl = "https://toc-reverse.invalid/"
        val source = BookSource(bookSourceUrl = baseUrl, ruleToc = TocRule(
            chapterList = "tag.a", chapterName = "text", chapterUrl = "href"))
        val body = (1..5).joinToString("") { "<a href='chapter-$it'>Chapter $it</a>" }
        for (sourceReversed in listOf(false, true)) {
            val book = Book(bookUrl = "${baseUrl}book-$sourceReversed", name = "Order fixture", origin = baseUrl)
                .apply { setReverseToc(sourceReversed) }
            suspend fun identities() = BookChapterList.analyzeChapterList(source, book, baseUrl, baseUrl, body)
                .map { listOf(it.index, it.url, it.title) }
            val original = identities()
            assertEquals(5, original.size)
            for (displayReversed in listOf(true, false)) {
                book.setReverseTocDisplay(displayReversed)
                assertEquals("Display changes must not reorder a later source refresh", original, identities())
                assertEquals(sourceReversed, book.getReverseToc())
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun legacyImageRequestsReuseOrdinaryAndSignedHeicWithoutChangingPixels() = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val expectedSize = Size(1024, 512)
        val imageBytes = instrumentation.context.assets.open("dialog-stripes.heic").use { it.readBytes() }
        val ordinaryRequests = AtomicInteger()
        val signedRequests = AtomicInteger()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                when (session.uri) {
                    "/ordinary.HEIC" -> ordinaryRequests.incrementAndGet()
                    "/signed.HEIC" -> {
                        if (session.parameters["token"]?.singleOrNull() != "fixture/one") {
                            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "")
                        }
                        signedRequests.incrementAndGet()
                    }
                    else -> return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
                }
                return newFixedLengthResponse(
                    Response.Status.OK, "image/heic", imageBytes.inputStream(), imageBytes.size.toLong()
                )
            }
        }
        val id = UUID.randomUUID()
        val source = BookSource(
            bookSourceUrl = "https://signed-heic-$id.invalid/",
            bookSourceName = "Signed HEIC test",
            enabled = false,
            enabledCookieJar = false,
        )
        val book = Book(bookUrl = "${source.bookSourceUrl}book", name = "Signed HEIC $id", origin = source.bookSourceUrl)
        val prefs = context.defaultSharedPreferences
        val previousCronet = prefs.all[PreferKey.cronet] as? Boolean
        val report = StringBuilder().apply {
            appendLine("fixtureBytes=${imageBytes.size} expectedSize=$expectedSize transport=OkHttp-loopback")
            appendLine("controllerUs measures BookController.getImg; pngEncodeUs measures PNG compression separately")
            appendLine("cold means a new fixture URL and file; decoder and process may already be warm")
            appendLine("old/new direct decode and size observations alternate order on the same cached file")
        }
        server.start()
        val base = "http://127.0.0.1:${server.listeningPort}"
        val ordinary = "$base/ordinary.HEIC"
        val signed = "$base/signed.HEIC?token=fixture/one"
        try {
            prefs.edit().putBoolean(PreferKey.cronet, false).commit()
            appDb.bookSourceDao.insert(source)
            appDb.bookDao.insert(book)

            fun inspectRequests(
                label: String, url: String, suffix: String, requests: AtomicInteger,
            ): Pair<File, List<String>> {
                val cached = BookHelp.getImage(book, url)
                assertEquals(suffix, cached.extension.lowercase())
                assertFalse(cached.exists())
                val parameters = mapOf("url" to listOf(book.bookUrl), "path" to listOf(url), "width" to listOf("2048"))

                fun request(phase: String): Bitmap {
                    val start = SystemClock.elapsedRealtimeNanos()
                    val result = BookController.getImg(parameters)
                    val controllerUs = elapsedMicroseconds(start)
                    assertTrue(result.errorMsg, result.isSuccess)
                    val bitmap = result.data as Bitmap
                    val output = ByteArrayOutputStream()
                    val pngStart = SystemClock.elapsedRealtimeNanos()
                    val compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                    val pngUs = elapsedMicroseconds(pngStart)
                    assertTrue(compressed)
                    assertEquals(expectedSize, Size(bitmap.width, bitmap.height))
                    val colors = assertHeicStripes(bitmap)
                    report.appendLine("$label $phase suffix=.${cached.extension} http=${requests.get()} " +
                        "controllerUs=$controllerUs pngEncodeUs=$pngUs pngBytes=${output.size()} " +
                        "size=${bitmap.width}x${bitmap.height} colors=$colors")
                    return bitmap
                }

                val cold = request("cold")
                val coldColors = assertHeicStripes(cold)
                assertEquals(1, requests.get())
                assertArrayEquals(imageBytes, cached.readBytes())
                assertSame("Warm request should use the existing bitmap", cold, request("memory-warm"))
                assertEquals(1, requests.get())
                ImageProvider.remove(cached.absolutePath)
                val diskWarm = request("disk-warm")
                assertNotSame("Disk-only request should decode a new bitmap", cold, diskWarm)
                assertEquals("Disk reuse preserves the decoded colors", coldColors, assertHeicStripes(diskWarm))
                assertEquals(1, requests.get())
                assertArrayEquals(imageBytes, cached.readBytes())
                return cached to coldColors
            }

            val (_, ordinaryColors) = inspectRequests("ordinary", ordinary, "heic", ordinaryRequests)
            val (cached, signedColors) = inspectRequests("signed", signed, "jpg", signedRequests)
            assertEquals("The signed URL preserves the ordinary HEIC pixels", ordinaryColors, signedColors)
            compareSignedHeicDecoders(cached.absolutePath, signed, expectedSize, report)
        } finally {
            val evidence = File(context.getExternalFilesDir("ui-regression"), "legacy-heic-signed.txt")
            try {
                evidence.writeText(report.toString())
            } finally {
                server.stop()
                prefs.edit().apply {
                    if (previousCronet == null) remove(PreferKey.cronet) else putBoolean(PreferKey.cronet, previousCronet)
                }.commit()
                ImageProvider.clearImage(book, ordinary)
                ImageProvider.clearImage(book, signed)
                BookHelp.clearCache(book)
                appDb.bookDao.delete(book)
                appDb.bookSourceDao.delete(source)
            }
        }
    }

    private fun compareSignedHeicDecoders(path: String, src: String, expectedSize: Size, report: StringBuilder) {
        repeat(4) { sample ->
            val sourceHintFirst = sample % 2 != 0
            for (useSourceHint in listOf(sourceHintFirst, !sourceHintFirst)) {
                val label = if (useSourceHint) "source-hint" else "path-only"
                val started = SystemClock.elapsedRealtimeNanos()
                val bitmap = if (useSourceHint) BitmapUtils.decodeBookBitmap(path, src, 2048)
                else BitmapUtils.decodeBitmap(path, 2048)
                val decodeUs = elapsedMicroseconds(started)
                checkNotNull(bitmap) { "$label could not decode the signed HEIC cache file" }
                try {
                    assertEquals(expectedSize, Size(bitmap.width, bitmap.height))
                    val colors = assertHeicStripes(bitmap)
                    report.appendLine("signed direct-decode sample=${sample + 1} $label " +
                        "decodeUs=$decodeUs size=${bitmap.width}x${bitmap.height} colors=$colors")
                } finally {
                    bitmap.recycle()
                }
                BitmapUtils.removeImageSizeCache(path)
                val sizeStarted = SystemClock.elapsedRealtimeNanos()
                val size = if (useSourceHint) BitmapUtils.getBookImageSize(path, src)
                else BitmapUtils.getImageSize(path)
                val sizeUs = elapsedMicroseconds(sizeStarted)
                assertEquals(expectedSize, size)
                report.appendLine("signed size-probe sample=${sample + 1} $label probeUs=$sizeUs size=$size")
            }
        }
    }

    private fun elapsedMicroseconds(start: Long): Long = (SystemClock.elapsedRealtimeNanos() - start) / 1_000

    private fun assertHeicStripes(bitmap: Bitmap): List<String> {
        val red = bitmap.getPixel(bitmap.width / 6, bitmap.height / 2)
        val green = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        val blue = bitmap.getPixel(bitmap.width * 5 / 6, bitmap.height / 2)
        assertTrue("Left stripe must be red", Color.red(red) - Color.blue(red) > 60)
        assertTrue("Middle stripe must be green", Color.green(green) - Color.red(green) > 60)
        assertTrue("Right stripe must be blue", Color.blue(blue) - Color.green(blue) > 60)
        return listOf(red, green, blue).map { Integer.toHexString(it) }
    }

    private suspend fun analyze(source: BookSource, body: String): String {
        source.bookSourceUrl = "https://source-compatibility.invalid/"
        val book = Book(bookUrl = "https://source-compatibility.invalid/book", name = "测试书籍", origin = source.bookSourceUrl)
        val url = "https://source-compatibility.invalid/chapter"
        return BookContent.analyzeContent(source, book,
            BookChapter(bookUrl = book.bookUrl, url = url, title = "第一章"), url, url, body,
            "https://source-compatibility.invalid/next-chapter", needSave = false)
    }
}
