package io.legado.app.web

import android.os.SystemClock
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import io.legado.app.api.controller.BookSourceController
import io.legado.app.help.config.ApiToken
import io.legado.app.help.config.AppConfig
import java.io.DataInputStream
import java.net.URLDecoder

internal class WebAccess(
    val address: String,
    val port: Int,
    private val lifetimeSeconds: Int,
    val loginEnabled: Boolean,
    private val sourceProtection: () -> Boolean,
    private val token: () -> String? = { AppConfig.jsSourceApiToken },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val allowedHosts: () -> Set<String> = {
        if (address == WebAddresses.WILDCARD) {
            WebAddresses.allowedHosts()
        } else {
            setOf(address, "localhost")
        }
    },
) {
    private val sessions = linkedMapOf<String, Long>()
    private val attempts = mutableMapOf<String, MutableList<Long>>()
    private var credential: String? = null
    private var closed = false

    val tokenRequired: Boolean
        get() = loginEnabled || sourceProtection()

    @Synchronized
    fun close() {
        closed = true
        credential = null
        sessions.clear()
    }

    @Synchronized
    private fun currentToken(): String? {
        val current = if (closed) null else token()?.takeIf { it.isNotBlank() }
        if (current != credential) {
            sessions.clear()
            credential = current
        }
        val now = clock()
        sessions.values.removeAll { it <= now }
        return current
    }

    private fun cookie(session: IHTTPSession) = session.cookies.read(COOKIE)

    @Synchronized
    fun authenticated(session: IHTTPSession, socket: Boolean): Boolean {
        if (closed) return false
        val headers = session.headers
        if (!loginEnabled) {
            if (socket) {
                return if (sourceProtection()) {
                    BookSourceController.hasValidJsSourceWebSocketProtocol(headers, token())
                } else {
                    headers["sec-websocket-protocol"]?.substringBefore(',')?.trim() == "legado"
                }
            }
            val path = session.uri
            val needsToken = path == "/backup" || ApiRoutes.requiresDangerousOps(path) ||
                (ApiRoutes.requiresToken(path) && sourceProtection())
            return !needsToken || BookSourceController.hasValidJsSourceApiToken(headers, token())
        }
        val expected = currentToken() ?: return false
        if (socket) {
            if (headers["sec-websocket-protocol"] != "legado") {
                return BookSourceController.hasValidJsSourceWebSocketProtocol(headers, expected)
            }
        } else if ("x-legado-token" in headers) {
            return BookSourceController.hasValidJsSourceApiToken(headers, expected)
        }
        return cookie(session) in sessions
    }

    fun check(session: IHTTPSession, socket: Boolean = false): Response? {
        val headers = session.headers
        val host = headers["host"]?.lowercase()
        val targetPort = if (socket) port + 1 else port
        val name = allowedHosts().firstOrNull { host == "$it:$targetPort" } ?: return forbidden()
        val origin = headers["origin"]
        if (origin != null && origin != "http://$name:$port" && origin != "https://$name:$port") {
            return forbidden()
        }
        val isLogin = !socket && session.uri == "/login" && session.parameters.isEmpty()
        if (headers["sec-fetch-site"] == "cross-site" &&
            !((isLogin || (!socket && session.uri == "/" && session.parameters.isEmpty())) &&
                session.method == Method.GET && headers["sec-fetch-dest"] == "document")
        ) return forbidden()
        if (!loginEnabled) {
            if (!socket && (session.uri == "/login" || session.uri == "/logout")) {
                return if (isLogin && session.method == Method.GET) redirect("/") else forbidden()
            }
            return if (authenticated(session, socket)) null
            else error(Status.FORBIDDEN, "请提供有效的访问令牌")
        }
        if (isLogin) {
            when (session.method) {
                Method.GET -> return loginPage()
                Method.POST -> return if (origin == null) forbidden() else login(session)
                else -> Unit
            }
        }
        if (!authenticated(session, socket)) {
            if (!socket && session.method == Method.GET &&
                (session.uri.endsWith("/") || session.uri.endsWith(".html"))
            ) {
                return redirect("/login")
            }
            return error(Status.UNAUTHORIZED, "请登录或提供有效的访问令牌")
        }
        val requiresOrigin = if (socket) {
            headers["sec-websocket-protocol"] == "legado"
        } else {
            session.method !in setOf(Method.GET, Method.HEAD) && "x-legado-token" !in headers
        }
        if (requiresOrigin && origin == null) return forbidden()
        if (!socket && session.uri == "/logout" && session.method == Method.POST) {
            if (origin == null) return forbidden()
            synchronized(this) { sessions.remove(cookie(session)) }
            return redirect("/login").apply { setSession("", 0, session) }
        }
        return null
    }

    @Synchronized
    private fun allowLogin(remote: String): Boolean {
        val now = clock()
        attempts.values.removeAll { times ->
            times.removeAll { it <= now - 60_000 }
            times.isEmpty()
        }
        if (remote !in attempts && attempts.size >= 128) return false
        val times = attempts.getOrPut(remote) { mutableListOf() }
        if (times.size >= 5) return false
        times.add(now)
        return true
    }

    private fun login(session: IHTTPSession): Response {
        val headers = session.headers
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 1..4096 || "transfer-encoding" in headers) {
            return error(Status.PAYLOAD_TOO_LARGE, "登录请求长度无效")
        }
        if (headers["content-type"]?.substringBefore(';') != "application/x-www-form-urlencoded") {
            return error(Status.UNSUPPORTED_MEDIA_TYPE, "登录表单格式无效")
        }
        if (!allowLogin(session.remoteIpAddress)) {
            return loginPage(Status.TOO_MANY_REQUESTS, "尝试过多，请一分钟后重试")
        }
        val value = runCatching {
            val bytes = ByteArray(length)
            DataInputStream(session.inputStream).readFully(bytes)
            val form = bytes.toString(Charsets.UTF_8)
            require(form.startsWith("token=") && '&' !in form)
            URLDecoder.decode(form.substringAfter('='), "UTF-8").trim()
        }.getOrNull()
        synchronized(this) {
            if (!BookSourceController.matchesJsSourceApiToken(currentToken(), value)) {
                return loginPage(Status.UNAUTHORIZED, "访问令牌无效")
            }
            attempts.remove(session.remoteIpAddress)
            sessions.remove(cookie(session))
            if (sessions.size >= 32) sessions.remove(sessions.keys.first())
            val id = ApiToken.generate(length = 64)
            sessions[id] = clock() + lifetimeSeconds * 1000L
            return redirect("/").apply { setSession(id, lifetimeSeconds, session) }
        }
    }

    private fun Response.setSession(value: String, seconds: Int, session: IHTTPSession) {
        val secure = if (session.headers["origin"]?.startsWith("https://") == true) "; Secure" else ""
        addHeader("Set-Cookie", "$COOKIE=$value; Path=/; Max-Age=$seconds; HttpOnly; SameSite=Strict$secure")
    }

    private fun loginPage(status: Status = Status.OK, message: String = "") =
        response(status, "text/html", """
            <!doctype html><html lang="zh"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>登录阅读</title>
            <style>
            body{font:16px/1.6 system-ui;background:#182036;color:#fff;margin:0}
            main{width:min(88%,23rem);margin:14vh auto}p{color:#c1cde2}
            input,button{width:100%;padding:.85rem;box-sizing:border-box;border:0;border-radius:6px;font:inherit}
            button{margin-top:1rem;background:#82ead7;color:#182036;cursor:pointer}
            </style><main><h1>登录阅读</h1>
            <p>请在手机「其它设置」中复制「当前访问令牌」。HTTP 明文传输，请仅在可信网络中使用。</p>
            <form action="/login" method="post" autocomplete="off"><label>访问令牌
            <input type="password" name="token" required autocomplete="off" maxlength="1024"></label>
            <button>登录</button></form><p role="alert">$message</p></main></html>
        """.trimIndent()).apply {
            addHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
        }

    private fun redirect(path: String) =
        response(Status.REDIRECT_SEE_OTHER, "text/plain", "").apply { addHeader("Location", path) }

    fun forbidden() = error(Status.FORBIDDEN, "禁止访问")

    private fun error(status: Status, message: String) =
        response(status, "application/json", """{"isSuccess":false,"errorMsg":"$message"}""")

    private fun response(status: Status, mime: String, text: String) =
        NanoHTTPD.newFixedLengthResponse(status, "$mime; charset=utf-8", text).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Referrer-Policy", "same-origin")
            addHeader("X-Content-Type-Options", "nosniff")
            closeConnection(true)
        }

    companion object {
        private const val COOKIE = "legado_session"
    }
}
