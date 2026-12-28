package io.legado.app.help.webView

import io.legado.app.constant.AppConst
import io.legado.app.help.http.CookieManager.cookieJarHeader
import okhttp3.MediaType

internal data class WebViewRequestConfig(
    val userAgent: String,
    val additionalHeaders: Map<String, String>
)

/**
 * User-Agent belongs to WebSettings so redirects and subresources use it consistently.
 * CookieJar and proxy are internal network options and must never be sent to a website.
 */
internal fun Map<String, String>?.toWebViewRequestConfig(
    defaultUserAgent: String
): WebViewRequestConfig {
    val exactUserAgent = this?.entries?.firstOrNull {
        it.key == AppConst.UA_NAME && it.value.isNotBlank()
    }?.value
    val userAgent = exactUserAgent ?: this?.entries?.firstOrNull {
        it.key.equals(AppConst.UA_NAME, ignoreCase = true) && it.value.isNotBlank()
    }?.value ?: defaultUserAgent

    val additionalHeaders = LinkedHashMap<String, String>()
    this?.forEach { (name, value) ->
        // Apply the same whitespace handling as AnalyzeUrl for internal options.
        // Proxy authentication belongs to the transport, never to a page.
        val key = name.trim()
        if (!key.equals(AppConst.UA_NAME, ignoreCase = true)
            && !key.equals(cookieJarHeader, ignoreCase = true)
            && !key.equals("proxy", ignoreCase = true)
            && !key.startsWith("proxy-", ignoreCase = true)
        ) {
            additionalHeaders[name] = value
        }
    }
    return WebViewRequestConfig(userAgent, additionalHeaders)
}

internal fun shouldInjectPreloadJs(
    contentType: MediaType?,
    contentDisposition: String?
): Boolean {
    if (contentDisposition
            ?.substringBefore(';')
            ?.trim()
            ?.equals("attachment", ignoreCase = true) == true
    ) return false
    return contentType == null ||
            contentType.type == "text" && contentType.subtype == "html" ||
            contentType.type == "application" && contentType.subtype == "xhtml+xml"
}
