package io.legado.app.lib.cronet

import com.script.rhino.RhinoClassShutter
import fi.iki.elonen.NanoHTTPD
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.http.okHttpClient
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.runBlocking
import org.chromium.net.CronetEngine
import org.chromium.net.RequestFinishedInfo
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// A loaded engine alone cannot prove which transport the production caller actually used.
internal fun <T> verifyCronetRequests(
    engine: CronetEngine,
    expectedUrls: Set<String>,
    block: () -> T,
): T {
    require(expectedUrls.isNotEmpty())
    val remaining = Collections.synchronizedSet(expectedUrls.toMutableSet())
    val completed = CountDownLatch(remaining.size)
    val listener = object : RequestFinishedInfo.Listener(okHttpClient.dispatcher.executorService) {
        override fun onRequestFinished(info: RequestFinishedInfo) {
            val response = info.responseInfo ?: return
            if (info.finishedReason == RequestFinishedInfo.SUCCEEDED &&
                response.httpStatusCode == 200 && !response.wasCached() && remaining.remove(info.url)
            ) {
                completed.countDown()
            }
        }
    }
    engine.addRequestFinishedListener(listener)
    try {
        val result = block()
        check(completed.await(10, TimeUnit.SECONDS)) { "Missing native Cronet requests: $remaining" }
        return result
    } finally {
        engine.removeRequestFinishedListener(listener)
    }
}

internal fun verifyBookSourceRequests(engine: CronetEngine): String {
    check(RhinoClassShutter.visibleToScripts("java.lang.String"))
    check(!RhinoClassShutter.visibleToScripts("java.lang.Class"))
    check(!RhinoClassShutter.visibleToScripts("android.database.Cursor"))
    check(!RhinoClassShutter.visibleToScripts("libcore.io.Os"))
    check(!RhinoClassShutter.visibleToScripts("com.dylibso.chicory.runtime.Instance"))
    val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            val html = when (session.uri) {
                "/search" -> "<article><h2>River</h2><a href='/detail'>Book</a></article>"
                "/detail" -> "<h2>River</h2><a href='/toc'>Contents</a>"
                "/toc" -> "<a href='/chapter'>第一章</a>"
                "/chapter" -> "<p>河边的灯亮了。</p>"
                else -> return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "missing")
            }
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
                .apply { addHeader("Cache-Control", "no-store") }
        }
    }
    server.start()
    try {
        val base = "http://127.0.0.1:${server.listeningPort}"
        val source = BookSource(
            bookSourceUrl = base,
            bookSourceName = "Cronet fixture",
            searchUrl = "$base/search?q={{key}}",
            ruleSearch = SearchRule(bookList = "article", name = "h2@text", bookUrl = "a@href"),
            ruleBookInfo = BookInfoRule(name = "h2@text", tocUrl = "a@href"),
            ruleToc = TocRule(chapterList = "a", chapterName = "text", chapterUrl = "href"),
            ruleContent = ContentRule(content = "p@text"),
        )
        verifyBookSourceWasm(source)
        val urls = setOf("$base/search?q=River", "$base/detail", "$base/toc", "$base/chapter")
        verifyCronetRequests(engine, urls) {
            runBlocking {
                val result = WebBook.searchBookAwait(source, "River").single()
                check(result.name == "River" && result.bookUrl == "$base/detail") {
                    "Unexpected search result: ${result.name}, ${result.bookUrl}"
                }
                val book = WebBook.getBookInfoAwait(source, result.toBook())
                check(book.tocUrl == "$base/toc") { "Unexpected TOC: ${book.tocUrl}" }
                val chapter = WebBook.getChapterListAwait(source, book).getOrThrow().single()
                check(chapter.title == "第一章" && chapter.getAbsoluteURL() == "$base/chapter") {
                    "Unexpected chapter: ${chapter.title}, ${chapter.getAbsoluteURL()}"
                }
                val content = WebBook.getContentAwait(source, book, chapter, needSave = false)
                check(content.trim() == "河边的灯亮了。") { "Unexpected content: $content" }
            }
        }
        return "bookSource=search,info,toc,content"
    } finally {
        server.stop()
    }
}

private fun verifyBookSourceWasm(source: BookSource) {
    // Return the array itself so Rhino's end-of-script microtask checkpoint fills the second slot.
    val results = source.evalJS(
        """
        (function () {
            const bytes = new Uint8Array([
                0,97,115,109,1,0,0,0,
                1,7,1,96,2,127,127,1,127,
                3,2,1,0,
                7,7,1,3,97,100,100,0,0,
                10,9,1,7,0,32,0,32,1,106,11
            ]);
            const instance = new WebAssembly.Instance(new WebAssembly.Module(bytes));
            const results = [String(instance.exports.add(19, 23))];
            WebAssembly.instantiate(bytes).then(function (pair) {
                results.push(String(pair.instance.exports.add(44, -2)));
            });
            return results;
        })()
        """.trimIndent()
    )
    check(results is List<*> && results.toList() == listOf("42", "42")) {
        "Unexpected WebAssembly results from book source: $results"
    }
}
