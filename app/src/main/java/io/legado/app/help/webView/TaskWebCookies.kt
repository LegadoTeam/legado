package io.legado.app.help.webView

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.legado.app.help.http.TaskCookieStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The private profile exists for one navigation only, even in manual-only mode. */
internal fun TaskCookieStore?.beforeTaskPage(view: WebView, url: String?, load: () -> Unit) {
    if (this == null || !automatic || url?.toHttpUrlOrNull() == null) return load()
    val cookies = cookieToMap(getCookie(url))
    if (cookies.isEmpty()) return load()
    check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
    val manager = WebViewCompat.getProfile(view).cookieManager
    var remaining = cookies.size
    cookies.forEach { (name, value) ->
        manager.setCookie(url, "$name=$value; Path=/") {
            if (--remaining == 0) load()
        }
    }
}

internal fun TaskCookieStore.saveTaskPage(view: WebView, url: String?) {
    if (!automatic || url?.toHttpUrlOrNull() == null) return
    check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
    val cookie = WebViewCompat.getProfile(view).cookieManager.getCookie(url)
    savePageCookies(url, cookie)
}
