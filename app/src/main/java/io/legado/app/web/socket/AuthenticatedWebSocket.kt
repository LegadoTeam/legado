package io.legado.app.web.socket

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import io.legado.app.web.WebAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal abstract class AuthenticatedWebSocket(
    private val request: NanoHTTPD.IHTTPSession,
    private val access: WebAccess,
) : NanoWSD.WebSocket(request), CoroutineScope by MainScope() {

    final override fun onOpen() {
        launch(Dispatchers.IO) {
            while (isOpen && access.authenticated(request, socket = true)) delay(1000)
            if (isOpen) {
                runCatching { close(NanoWSD.WebSocketFrame.CloseCode.PolicyViolation, "会话已失效", false) }
                runCatching { request.inputStream.close() }
            }
        }
        onConnected()
    }

    final override fun onMessage(message: NanoWSD.WebSocketFrame) {
        if (isOpen && access.authenticated(request, socket = true)) onRequest(message)
    }

    protected abstract fun onConnected()
    protected abstract fun onRequest(message: NanoWSD.WebSocketFrame)
}
