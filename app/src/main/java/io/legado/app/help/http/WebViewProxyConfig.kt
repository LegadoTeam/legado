package io.legado.app.help.http

import java.security.SecureRandom
import java.util.Base64

internal const val MAX_SOURCE_PROXY_LENGTH = 4096

internal data class ProxyLeaseCredentials(
    val username: String,
    val password: String,
    val realm: String,
) {
    override fun toString(): String = "ProxyLeaseCredentials(***)"
}

internal fun createProxyLeaseCredentials(): ProxyLeaseCredentials {
    val random = SecureRandom()
    fun token(size: Int): String = ByteArray(size).also(random::nextBytes)
        .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    return ProxyLeaseCredentials(
        username = "legado_${token(24)}",
        password = token(32),
        realm = "Legado_${token(16)}",
    )
}

internal fun ProxyConfig.validateWebViewSupport() {
    require(protocol != ProxyProtocol.SOCKS4) {
        "登录 WebView 暂不支持 SOCKS4 书源代理，请改用 HTTP 或 SOCKS5"
    }
    val auth = credentials ?: return
    if (protocol == ProxyProtocol.HTTP) {
        require(':' !in auth.username && (auth.username + auth.password).all { it.code in 32..255 }) {
            "HTTP Basic 代理凭据需使用 ISO-8859-1 字符，用户名不能包含冒号"
        }
    }
}

internal val ProxyConfig.hasAuthentication: Boolean
    get() = credentials != null

internal fun ProxyConfig.toWebViewProxyRule(): String {
    require(!hasAuthentication) { "带认证的代理需要本地登录转发" }
    val scheme = when (protocol) {
        ProxyProtocol.HTTP -> "http"
        ProxyProtocol.SOCKS5 -> "socks"
        ProxyProtocol.SOCKS4 -> throw IllegalArgumentException(
            "登录 WebView 暂不支持 SOCKS4 书源代理，请改用 HTTP 或 SOCKS5"
        )
    }
    val host = host.removeSurrounding("[", "]").let { value ->
        if (':' in value) "[$value]" else value
    }
    return "$scheme://$host:$port"
}

/** The `proxy` rule option is network configuration, never a page request header. */
internal fun Map<String, String>.withoutProxyHeader(): Pair<String?, Map<String, String>> {
    val proxyValues = entries
        .filter { it.key.trim().equals("proxy", ignoreCase = true) }
        .map { it.value.trim() }
        .distinct()
    require(proxyValues.size <= 1) { "存在冲突的 proxy 请求头" }
    val proxy = proxyValues.singleOrNull()?.takeIf(String::isNotEmpty)
    val requestHeaders = entries
        .filterNot { it.key.trim().equals("proxy", ignoreCase = true) }
        .associate { it.key to it.value }
    return proxy to requestHeaders
}
