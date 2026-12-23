package io.legado.app.web

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class WebAccessTest {
    private val server = object : NanoHTTPD(0) {}
    private val host = "127.0.0.1:1122"
    private val origin = "http://$host"
    private var now = 0L
    private var token: String? = "example"
    private val access = WebAccess("127.0.0.1", 1122, 60, { token }, { now })

    private fun request(
        path: String,
        method: Method = Method.GET,
        extra: Map<String, String> = emptyMap(),
        body: String = "",
    ): IHTTPSession {
        val headers = mapOf(
            "host" to host,
            "content-length" to body.length.toString(),
            "content-type" to "application/x-www-form-urlencoded",
        ) + extra
        return Mockito.mock(IHTTPSession::class.java).apply {
            Mockito.`when`(getMethod()).thenReturn(method)
            Mockito.`when`(getUri()).thenReturn(path)
            Mockito.`when`(getRemoteIpAddress()).thenReturn("127.0.0.1")
            Mockito.`when`(getHeaders()).thenReturn(headers)
            Mockito.`when`(getCookies()).thenReturn(server.CookieHandler(headers))
            Mockito.`when`(getInputStream()).thenReturn(body.byteInputStream())
        }
    }

    private fun login(value: String = "example", scheme: String = "http") =
        requireNotNull(access.check(request("/login", Method.POST, mapOf("origin" to "$scheme://$host"), "token=$value")))

    private fun browser() = mapOf("cookie" to login().getHeader("Set-Cookie").substringBefore(';'))

    @Test
    fun `anonymous requests never reach business handlers`() {
        for (route in ApiRoutes.routes) {
            val method = Method.valueOf(route.method.name)
            assertEquals(route.path, Status.UNAUTHORIZED, access.check(request(route.path, method))?.status)
        }
        for (path in listOf("/new", "/assets/main.js", "/login.txt", "/login/extra")) {
            assertEquals(Status.UNAUTHORIZED, access.check(request(path))?.status)
        }
        assertEquals("/login", access.check(request("/"))?.getHeader("Location"))
        val page = requireNotNull(access.check(request("/login")))
        assertEquals(Status.OK, page.status)
        assertEquals("same-origin", page.getHeader("Referrer-Policy"))
        assertEquals(Status.UNAUTHORIZED, access.check(request("/login", Method.HEAD))?.status)
        token = null
        assertEquals(Status.UNAUTHORIZED, login().status)
    }

    @Test
    fun `cookie scope expiry logout and credential rotation`() {
        val secure = login(scheme = "https").getHeader("Set-Cookie")
        for (flag in listOf("Path=/", "Max-Age=60", "HttpOnly", "SameSite=Strict", "Secure")) {
            assertTrue(secure.contains(flag))
        }
        assertFalse(secure.contains("Domain="))
        assertFalse(secure.contains("example"))
        val cookie = browser()
        assertNull(access.check(request("/getBookshelf", extra = cookie)))
        assertEquals(Status.FORBIDDEN, access.check(request("/saveBook", Method.POST, cookie))?.status)
        assertNull(access.check(request("/saveBook", Method.POST, cookie + ("origin" to origin))))
        now = 60_000
        assertEquals(Status.UNAUTHORIZED, access.check(request("/getBookshelf", extra = cookie))?.status)
        val next = browser()
        assertEquals(Status.REDIRECT_SEE_OTHER, access.check(request("/logout", Method.POST, next + ("origin" to origin)))?.status)
        assertEquals(Status.UNAUTHORIZED, access.check(request("/getBookshelf", extra = next))?.status)
        val last = browser()
        token = "rotated"
        assertEquals(Status.UNAUTHORIZED, access.check(request("/getBookshelf", extra = last))?.status)
        val script = mapOf("x-legado-token" to "rotated")
        assertNull(access.check(request("/saveBook", Method.POST, script)))
        access.close()
        assertEquals(Status.UNAUTHORIZED, access.check(request("/saveBook", Method.POST, script))?.status)
    }

    @Test
    fun `rejects foreign hosts and origins even with credentials`() {
        val navigation = mapOf("sec-fetch-site" to "cross-site", "sec-fetch-dest" to "document")
        assertEquals(Status.OK, access.check(request("/login", extra = navigation))?.status)
        assertEquals(Status.FORBIDDEN, access.check(request("/login", Method.POST, navigation))?.status)
        assertEquals(Status.FORBIDDEN, access.check(request("/login", Method.POST, mapOf("origin" to "null")))?.status)
        val script = mapOf("x-legado-token" to "example")
        for (bad in listOf("host" to "other:1122", "origin" to "null", "origin" to "$origin.other")) {
            assertEquals(Status.FORBIDDEN, access.check(request("/saveBook", Method.POST, script + bad))?.status)
        }
        val ws = mapOf("host" to "127.0.0.1:1123", "sec-websocket-protocol" to "legado")
        fun check(headers: Map<String, String>) =
            access.check(request("/rssSourceDebug", extra = ws + headers), socket = true)?.status
        val cookie = browser()
        assertEquals(Status.UNAUTHORIZED, check(emptyMap()))
        assertEquals(Status.FORBIDDEN, check(cookie))
        assertEquals(Status.FORBIDDEN, check(cookie + ("origin" to "http://127.0.0.1:1123")))
        assertNull(check(cookie + ("origin" to origin)))
        assertNull(check(mapOf("sec-websocket-protocol" to "legado, legado.token.ZXhhbXBsZQ")))
    }

    @Test
    fun `limits login body and failed attempts`() {
        assertEquals(Status.PAYLOAD_TOO_LARGE, login("a".repeat(4096)).status)
        repeat(5) { assertEquals(Status.UNAUTHORIZED, login("invalid").status) }
        assertEquals(Status.TOO_MANY_REQUESTS, login().status)
        now = 60_000
        assertEquals(Status.REDIRECT_SEE_OTHER, login().status)
    }
}
