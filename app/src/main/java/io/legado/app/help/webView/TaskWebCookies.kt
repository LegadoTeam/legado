package io.legado.app.help.webView

import android.webkit.WebView
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.legado.app.help.http.TaskCookieStore
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Keep track of what this private profile actually saw across redirects. */
internal class TaskWebCookies {
    private var previous = emptyList<Cookie>()

    fun beforeLoad(store: TaskCookieStore?, view: WebView, url: String?, load: () -> Unit) {
        if (store == null || !store.automatic) return load()
        val target = url?.toHttpUrlOrNull() ?: return load()
        val cookies = store.webCookies(url)
        if (cookies.isEmpty()) return load()
        check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        val manager = WebViewCompat.getProfile(view).cookieManager
        var remaining = cookies.size
        val seeded = mutableListOf<Cookie>()
        cookies.forEach { header ->
            manager.setCookie(url, header) { accepted ->
                if (accepted) Cookie.parse(target, header)?.let(seeded::add)
                if (--remaining == 0) {
                    previous = seeded
                    load()
                }
            }
        }
    }

    fun save(store: TaskCookieStore?, view: WebView, url: String?) {
        if (store == null || !store.automatic) return
        val target = url?.toHttpUrlOrNull() ?: return
        check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        check(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
        val manager = WebViewCompat.getProfile(view).cookieManager
        previous = store.savePageCookies(
            target, CookieManagerCompat.getCookieInfo(manager, url), previous
        )
    }
}
