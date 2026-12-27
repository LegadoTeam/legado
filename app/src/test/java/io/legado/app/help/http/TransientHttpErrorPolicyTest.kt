package io.legado.app.help.http

import fi.iki.elonen.NanoHTTPD
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.TextSimilarity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class TransientHttpErrorPolicyTest {

    @Test
    fun `classifies 401 403 407 408 429 451 and 5xx as transient or restricted while leaving 2xx 3xx and 404 unchanged`() {
        assertTrue(isTransientHttpErrorCode(401))
        assertTrue(isTransientHttpErrorCode(403))
        assertTrue(isTransientHttpErrorCode(407))
        assertTrue(isTransientHttpErrorCode(408))
        assertTrue(isTransientHttpErrorCode(429))
        assertTrue(isTransientHttpErrorCode(451))
        assertTrue(isTransientHttpErrorCode(500))
        assertTrue(isTransientHttpErrorCode(502))
        assertTrue(isTransientHttpErrorCode(503))
        assertTrue(isTransientHttpErrorCode(504))

        assertFalse(isTransientHttpErrorCode(200))
        assertFalse(isTransientHttpErrorCode(302))
        assertFalse(isTransientHttpErrorCode(404))
    }

    @Test
    fun `local 403 then 200 fails as access restricted under strict context and recovers on retry`() = runBlocking {
        val return403 = AtomicBoolean(true)
        var requestCount = 0
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                requestCount++
                return if (return403.get()) {
                    newFixedLengthResponse(
                        Response.Status.FORBIDDEN,
                        "text/html; charset=utf-8",
                        "<html><body>403 Forbidden</body></html>",
                    )
                } else {
                    newFixedLengthResponse(
                        Response.Status.OK,
                        "text/html; charset=utf-8",
                        "<html><body><div class='book'>示例小说</div></body></html>",
                    )
                }
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.listeningPort}/search"
            val client = OkHttpClient()

            withContext(FailOnTransientHttpError) {
                try {
                    val res = client.newCallStrResponse(retry = 0) { url(url) }
                    checkTransientHttpError(res)
                    fail("Expected TransientHttpStatusException on 403")
                } catch (e: TransientHttpStatusException) {
                    assertEquals(403, e.code)
                }
            }
            assertEquals(1, requestCount)

            return403.set(false)
            withContext(FailOnTransientHttpError) {
                val res = client.newCallStrResponse(retry = 0) { url(url) }
                checkTransientHttpError(res)
                assertEquals(200, res.code())
                assertTrue(res.body.orEmpty().contains("示例小说"))
            }
            assertEquals(2, requestCount)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `local 503 then 200 fails as transient under strict context and recovers on incremental retry`() = runBlocking {
        val return503 = AtomicBoolean(true)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                return if (return503.get()) {
                    newFixedLengthResponse(
                        Response.Status.SERVICE_UNAVAILABLE,
                        "text/html; charset=utf-8",
                        "<html><body>503 Service Temporarily Unavailable</body></html>",
                    )
                } else {
                    newFixedLengthResponse(
                        Response.Status.OK,
                        "text/html; charset=utf-8",
                        "<html><body><div class='book'>示例小说</div></body></html>",
                    )
                }
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.listeningPort}/search"
            val client = OkHttpClient()

            // 默认上下文保持原样返回响应正文，不破坏常规书源调用方
            val normalRes = client.newCallStrResponse(retry = 1) { url(url) }
            assertEquals(503, normalRes.code())
            checkTransientHttpError(normalRes)

            // 严格过滤上下文下 503 抛出 TransientHttpStatusException（映射为 NETWORK_OR_ERROR 且不进入默认勾选）
            var firstRunStatus = SimilarityFilterStatus.BOOK_NOT_FOUND
            withContext(FailOnTransientHttpError) {
                try {
                    val strictRes = client.newCallStrResponse(retry = 1) { url(url) }
                    checkTransientHttpError(strictRes)
                    fail("Expected TransientHttpStatusException on 503")
                } catch (e: TransientHttpStatusException) {
                    assertEquals(503, e.code)
                    firstRunStatus = SimilarityFilterStatus.NETWORK_OR_ERROR
                }
            }
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, firstRunStatus)
            assertFalse(firstRunStatus.isContentMismatch)

            // 增量重算对 NETWORK_OR_ERROR 返回 null，触发重查
            assertNull(
                TextSimilarity.reclassifyWithThresholds(
                    cachedStatus = firstRunStatus,
                    candidateCleanLength = 0,
                    lengthRatio = 0f,
                    similarity = 0f,
                    minLengthRatio = TextSimilarity.DEFAULT_MIN_LENGTH_RATIO,
                    maxLengthRatio = TextSimilarity.DEFAULT_MAX_LENGTH_RATIO,
                    minSimilarity = TextSimilarity.DEFAULT_MIN_SIMILARITY,
                )
            )

            // 服务端恢复为 200 后，重试成功返回正文
            return503.set(false)
            withContext(FailOnTransientHttpError) {
                val recovered = client.newCallStrResponse(retry = 1) { url(url) }
                checkTransientHttpError(recovered)
                assertEquals(200, recovered.code())
                assertTrue(recovered.body.orEmpty().contains("示例小说"))
            }
        } finally {
            server.stop()
        }
    }
}
