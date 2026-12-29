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
    private var protectSources = true
    private fun serverAccess(loginEnabled: Boolean) = WebAccess(
        "127.0.0.1", 1122, 60, loginEnabled,
        sourceProtection = { protectSources }, token = { token }, clock = { now },
    )
    private val access = serverAccess(loginEnabled = true)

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
    fun `without unified login the shelf is available and no login session is created`() {
        val web = serverAccess(loginEnabled = false)
        for (path in listOf("/", "/vue/index.html", "/getBookshelf", "/getJsSourceApiTokenRequired")) {
            assertNull(path, web.check(request(path)))
        }
        assertNull(web.check(request("/saveBook", Method.POST)))
        val login = requireNotNull(web.check(request("/login")))
        assertEquals("/", login.getHeader("Location"))
        assertNull(login.getHeader("Set-Cookie"))
        for (path in listOf("/login", "/logout")) {
            assertEquals(Status.FORBIDDEN, web.check(request(path, Method.POST, mapOf("origin" to origin)))?.status)
        }
        val navigation = mapOf("sec-fetch-site" to "cross-site", "sec-fetch-dest" to "document")
        assertNull(web.check(request("/", extra = navigation)))
        assertEquals("/login", access.check(request("/", extra = navigation))?.getHeader("Location"))
        assertEquals(Status.FORBIDDEN, web.check(request("/getBookshelf", extra = navigation))?.status)
        assertEquals(Status.FORBIDDEN, web.check(request("/", extra = mapOf("host" to "other:1122")))?.status)
        assertEquals(Status.FORBIDDEN, web.check(request("/saveBook", Method.POST, mapOf("origin" to "null")))?.status)
        web.close()
        assertEquals(Status.FORBIDDEN, web.check(request("/"))?.status)
    }

    @Test
    fun `source protection is independent from login and cannot disable strict checks`() {
        val web = serverAccess(loginEnabled = false)
        val script = mapOf("x-legado-token" to "example")
        assertTrue(web.tokenRequired)
        for (route in ApiRoutes.routes.filter { ApiRoutes.requiresToken(it.path) }) {
            val method = Method.valueOf(route.method.name)
            assertEquals(route.path, Status.FORBIDDEN, web.check(request(route.path, method))?.status)
            assertNull(route.path, web.check(request(route.path, method, script)))
        }
        protectSources = false
        assertFalse(web.tokenRequired)
        assertNull(web.check(request("/saveBookSource", Method.POST)))
        assertTrue(access.tokenRequired)
        assertEquals(Status.UNAUTHORIZED, access.check(request("/getBookshelf"))?.status)
        for (route in ApiRoutes.routes.filter { it.requiresDangerousOps || it.path == "/backup" }) {
            val method = Method.valueOf(route.method.name)
            assertEquals(route.path, Status.FORBIDDEN, web.check(request(route.path, method))?.status)
            assertNull(route.path, web.check(request(route.path, method, script)))
        }
    }

    @Test
    fun `without login websocket follows source protection and token rotation`() {
        val web = serverAccess(loginEnabled = false)
        fun socket(protocol: String) = request("/rssSourceDebug", extra = mapOf(
            "host" to "127.0.0.1:1123", "origin" to origin, "sec-websocket-protocol" to protocol,
        ))
        val plain = socket("legado")
        val signed = socket("legado, legado.token.ZXhhbXBsZQ")
        assertEquals(Status.FORBIDDEN, web.check(plain, socket = true)?.status)
        assertNull(web.check(signed, socket = true))
        token = "rotated"
        assertFalse(web.authenticated(signed, socket = true))
        protectSources = false
        assertNull(web.check(plain, socket = true))
        protectSources = true
        assertFalse(web.authenticated(plain, socket = true))
        web.close()
        protectSources = false
        assertFalse(web.authenticated(plain, socket = true))
    }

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

    @Test
    fun `wildcard server accepts every local address and refreshes allowed hosts`() {
        var hosts = setOf("192.168.1.20", "127.0.0.1", "localhost")
        val web = WebAccess(
            "0.0.0.0", 1122, 60, false,
            sourceProtection = { false }, token = { "example" }, clock = { now },
            allowedHosts = { hosts },
        )
        fun requestOn(host: String, origin: String? = null) =
            request("/getBookshelf", extra = buildMap {
                put("host", host)
                if (origin != null) put("origin", origin)
            })
        assertNull(web.check(requestOn("192.168.1.20:1122")))
        assertNull(web.check(requestOn("192.168.1.20:1122", "http://192.168.1.20:1122")))
        assertNull(web.check(requestOn("127.0.0.1:1122")))
        assertNull(web.check(requestOn("localhost:1122")))
        assertEquals(Status.FORBIDDEN, web.check(requestOn("evil.example:1122"))?.status)
        assertEquals(Status.FORBIDDEN, web.check(requestOn("192.168.1.20:1123"))?.status)
        assertEquals(Status.FORBIDDEN, web.check(requestOn("192.168.1.20:1122", "http://evil.example:1122"))?.status)
        assertEquals(Status.FORBIDDEN, web.check(requestOn("10.8.0.2:1122"))?.status)
        hosts = hosts + "10.8.0.2"
        assertNull(web.check(requestOn("10.8.0.2:1122")))
        val socket = request(
            "/rssSourceDebug",
            extra = mapOf(
                "host" to "192.168.1.20:1123",
                "origin" to "http://192.168.1.20:1122",
                "sec-websocket-protocol" to "legado",
            ),
        )
        assertNull(web.check(socket, socket = true))
    }
}
