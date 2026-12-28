package io.legado.app.web

import fi.iki.elonen.NanoWSD
import io.legado.app.service.WebService
import io.legado.app.web.socket.*

internal class WebSocketServer(private val access: WebAccess) : NanoWSD(access.address, access.port + 1) {

    override fun serve(session: IHTTPSession): Response {
        access.check(session, socket = true)?.let { return it }
        if (session.method != Method.GET || !isWebsocketRequested(session)) return access.forbidden()
        if (session.uri !in WEBSOCKET_ROUTES) {
            return newFixedLengthResponse(
                Response.Status.NOT_FOUND,
                "text/plain; charset=utf-8",
                "WebSocket route not found"
            ).apply { addHeader("X-Content-Type-Options", "nosniff") }
        }
        return super.serve(session)
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket? {
        WebService.serve()
        return when (handshake.uri) {
            "/bookSourceDebug" -> {
                BookSourceDebugWebSocket(handshake, access)
            }
            "/rssSourceDebug" -> {
                RssSourceDebugWebSocket(handshake, access)
            }
            "/searchBook" -> {
                BookSearchWebSocket(handshake, access)
            }
            else -> null
        }
    }

    companion object {
        private val WEBSOCKET_ROUTES = setOf(
            "/bookSourceDebug",
            "/rssSourceDebug",
            "/searchBook",
        )
    }

}
