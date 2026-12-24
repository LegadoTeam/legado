package io.legado.app.help.http

import android.annotation.SuppressLint
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AndroidRuntimeException
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import io.legado.app.data.appDb
import io.legado.app.data.entities.BaseSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.WebCacheManager
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.source.withSourceNavigationContext
import io.legado.app.help.webView.PooledWebView
import io.legado.app.help.webView.WebViewRequestConfig
import io.legado.app.help.webView.WebJsExtensions
import io.legado.app.help.webView.WebJsExtensions.Companion.getInjectionString
import io.legado.app.help.webView.WebJsExtensions.Companion.nameCache
import io.legado.app.help.webView.WebJsExtensions.Companion.nameJava
import io.legado.app.help.webView.WebJsExtensions.Companion.nameRuleResult
import io.legado.app.help.webView.WebJsExtensions.Companion.nameSource
import io.legado.app.help.webView.WebViewPool
import io.legado.app.help.webView.TaskWebCookies
import io.legado.app.help.webView.toWebViewRequestConfig
import io.legado.app.model.Debug
import io.legado.app.utils.runOnUI
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.apache.commons.text.StringEscapeUtils
import splitties.init.appCtx
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.CoroutineContext

/**
 * 后台webView
 */
class BackstageWebView(
    private val url: String? = null,
    private val html: String? = null,
    private val encode: String? = null,
    private val tag: String? = null,
    private val headerMap: HashMap<String, String>? = null,
    private val sourceRegex: String? = null,
    private val overrideUrlRegex: String? = null,
    private val javaScript: String? = null,
    private var delayTime: Long = 0,
    private val cacheFirst: Boolean = false,
    private val timeout: Long? = null,
    private val result: String? = null,
    private val isRule: Boolean = false,
    private val source: BaseSource? = null
) {

    private val mHandler = Handler(Looper.getMainLooper())
    private var callback: Callback? = null
    private var pooledWebView: PooledWebView? = null
    private val pageCookies = TaskWebCookies()

    suspend fun getStrResponse(): StrResponse = withTimeout(timeout ?: 60000L) {
        suspendCancellableCoroutine { block ->
            block.invokeOnCancellation {
                runOnUI {
                    destroy()
                }
            }
            runOnUI {
                if (!block.isActive) return@runOnUI
                callback = object : Callback() {
                    override fun onResult(response: StrResponse) {
                        if (block.isActive) {
                            block.resume(response)
                        }
                    }

                    override fun onError(error: Throwable) {
                        if (block.isActive)
                            block.resumeWithException(error)
                    }
                }
                if (javaScript == null && delayTime == 0L) {
                    delayTime = 900L
                }
                try {
                    load(block.context)
                } catch (error: Throwable) {
                    callback?.onError(error)
                    destroy()
                }
            }
        }
    }

    private fun getEncoding(): String {
        return encode ?: "utf-8"
    }

    @Throws(AndroidRuntimeException::class)
    private fun load(navigationContext: CoroutineContext) {
        val requestConfig = headerMap.toWebViewRequestConfig(AppConfig.userAgent)
        val webView = createWebView(requestConfig, navigationContext)
        pageCookies.beforeLoad(source.taskCookies, webView, url) {
            if (ownsWebView(webView, navigationContext)) {
                loadPage(webView, requestConfig, navigationContext)
            }
        }
    }

    private fun loadPage(
        webView: WebView,
        requestConfig: WebViewRequestConfig,
        navigationContext: CoroutineContext
    ) {
        try {
            when {
                !html.isNullOrEmpty() -> {
                    if (isRule) {
                        webView.addJavascriptInterface(WebCacheManager, nameCache)
                        tag?.let { key ->
                            val task = source?.takeIf { it.taskCookies != null }
                            (task ?: appDb.bookSourceDao.getBookSource(key))?.let {
                                val bridge = it.withSourceNavigationContext(navigationContext)
                                webView.addJavascriptInterface(bridge, nameSource)
                                val webJsExtensions = WebJsExtensions(it, null, webView,
                                    navigationContext = navigationContext)
                                webView.addJavascriptInterface(webJsExtensions, nameJava)
                            }
                        }
                    }
                    if (isRule && result != null) {
                        val bridge = RuleResultBridge(result, navigationContext)
                        webView.addJavascriptInterface(bridge, nameRuleResult)
                    }
                    webView.loadDataWithBaseURL(url, html, "text/html", getEncoding(), url)
                }

                else -> if (requestConfig.additionalHeaders.isEmpty()) {
                    webView.loadUrl(url!!)
                } else {
                    webView.loadUrl(url!!, requestConfig.additionalHeaders)
                }
            }
        } catch (e: Exception) {
            callback?.onError(e)
            destroy()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        requestConfig: WebViewRequestConfig,
        navigationContext: CoroutineContext
    ): WebView {
        val pooledWebView = WebViewPool.acquireForSource(appCtx, source, forBackground = true)
        this.pooledWebView = pooledWebView
        val webView = pooledWebView.realWebView
        webView.onResume() //缓存库拿的需要激活
        val settings = webView.settings
        settings.blockNetworkImage = true
        settings.userAgentString = requestConfig.userAgent
        settings.cacheMode = if(cacheFirst) WebSettings.LOAD_CACHE_ELSE_NETWORK else WebSettings.LOAD_DEFAULT
        tag?.takeIf { it.isNotBlank() }?.let { sourceTag ->
            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    val messageLevel = consoleMessage.messageLevel().name
                    val message = consoleMessage.message()
                    Debug.log(sourceTag, "$messageLevel: $message", true)
                    return true
                }
            }
        }
        if (sourceRegex.isNullOrBlank() && overrideUrlRegex.isNullOrBlank()) {
            webView.webViewClient = HtmlWebViewClient(navigationContext)
        } else {
            webView.webViewClient = SnifferWebClient(navigationContext)
        }
        return webView
    }

    private fun destroy() {
        mHandler.removeCallbacksAndMessages(null)
        callback = null
        val released = pooledWebView
        pooledWebView = null
        released?.let { WebViewPool.release(it) }
    }

    private fun ownsWebView(view: WebView, navigationContext: CoroutineContext): Boolean =
        navigationContext.isActive && pooledWebView?.realWebView === view

    private fun getJs(): String {
        javaScript?.let {
            if (it.isNotEmpty()) {
                return it
            }
        }
        return JS
    }

    private fun setCookie(url: String) {
        source.taskCookies?.let { task ->
            pooledWebView?.let { pageCookies.save(task, it.realWebView, url) }
            return
        }
        tag?.let {
            Coroutine.async(executeContext = IO) {
                val cookie = CookieManager.getInstance().getCookie(url)
                CookieStore.setCookie(it, cookie)
            }
        }
    }

    // Keep the original string with the page that owns it, including during redirects.
    @Keep
    private class RuleResultBridge(
        private val result: String,
        private val navigationContext: CoroutineContext
    ) {
        @JavascriptInterface
        fun read(): String? = result.takeIf { navigationContext.isActive }
    }

    private inner class HtmlWebViewClient(
        private val navigationContext: CoroutineContext
    ) : WebViewClient() {

        private var runnable: EvalJsRunnable? = null
        private var isRedirect = false

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            if (!ownsWebView(view, navigationContext)) return true
            isRedirect = isRedirect || if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                request.isRedirect
            } else {
                request.url.toString() != view.url
            }
            return super.shouldOverrideUrlLoading(view, request)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (!ownsWebView(view, navigationContext)) return
            setCookie(url)
            if (isRule && !html.isNullOrEmpty() && result != null) {
                view.evaluateJavascript("window.result = window.$nameRuleResult.read(); void 0;", null)
            }
            val runnable = runnable ?: EvalJsRunnable(view, url, getJs()).also {
                runnable = it
            }
            mHandler.removeCallbacks(runnable)
            mHandler.postDelayed(runnable, 100L + delayTime)
        }

        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(
            view: WebView?,
            handler: SslErrorHandler?,
            error: SslError?
        ) {
            if (view != null && ownsWebView(view, navigationContext)) {
                handler?.proceed()
            } else {
                handler?.cancel()
            }
        }

        private inner class EvalJsRunnable(
            webView: WebView,
            private val url: String,
            mJavaScript: String
        ) : Runnable {
            private var retry = 0
            private val intervals = listOf(200L, 400L, 600L, 800L, 1000L)
            private val mWebView: WeakReference<WebView> = WeakReference(webView)
            private val jsStr = if (isRule) {
                "$getInjectionString\n$mJavaScript"
            } else mJavaScript
            override fun run() {
                val webView = mWebView.get() ?: return
                if (!ownsWebView(webView, navigationContext)) return
                webView.evaluateJavascript(jsStr) {
                    if (ownsWebView(webView, navigationContext)) {
                        handleResult(it, webView)
                    }
                }
            }

            private fun handleResult(result: String, webView: WebView) {
                if (result.isNotEmpty() && result != "null") {
                    Coroutine.async {
                        val content = StringEscapeUtils.unescapeJson(result)
                            .replace(quoteRegex, "")
                        buildStrResponse(content)
                    }.onSuccess {
                        if (ownsWebView(webView, navigationContext)) {
                            pageCookies.save(source.taskCookies, webView, url)
                            callback?.onResult(it)
                            destroy()
                        }
                    }.onError {
                        if (ownsWebView(webView, navigationContext)) {
                            callback?.onError(it)
                            destroy()
                        }
                    }
                    return
                }
                if (retry > 30) {
                    callback?.onError(NoStackTraceException("js执行超时"))
                    destroy()
                    return
                }
                val nextDelay = if (retry < intervals.size) {
                    intervals[retry]
                } else {
                    intervals.last()
                }
                retry++
                mHandler.postDelayed(this@EvalJsRunnable, nextDelay)
            }

            private fun buildStrResponse(content: String): StrResponse {
                if (!isRedirect) {
                    return StrResponse(url, content)
                }
                val originUrl = this@BackstageWebView.url ?: url
                val originResponse = Response.Builder()
                    .code(302)
                    .request(Request.Builder().url(originUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .message("Found")
                    .build()
                val response = Response.Builder()
                    .code(200)
                    .request(Request.Builder().url(url).build())
                    .protocol(Protocol.HTTP_1_1)
                    .message("OK")
                    .priorResponse(originResponse)
                    .build()
                return StrResponse(response, content)
            }
        }

    }

    private inner class SnifferWebClient(
        private val navigationContext: CoroutineContext
    ) : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            if (!ownsWebView(view, navigationContext)) return true
            if (shouldOverrideUrlLoading(request.url.toString())) {
                return true
            }
            return super.shouldOverrideUrlLoading(view, request)
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION", "KotlinRedundantDiagnosticSuppress")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            if (!ownsWebView(view, navigationContext)) return true
            if (shouldOverrideUrlLoading(url)) {
                return true
            }
            return super.shouldOverrideUrlLoading(view, url)
        }

        private fun shouldOverrideUrlLoading(requestUrl: String): Boolean {
            overrideUrlRegex?.let {
                if (requestUrl.matches(it.toRegex())) {
                    try {
                        val response = StrResponse(url!!, requestUrl)
                        callback?.onResult(response)
                    } catch (e: Exception) {
                        callback?.onError(e)
                    }
                    destroy()
                    return true
                }
            }
            return false
        }

        override fun onLoadResource(view: WebView, resUrl: String) {
            if (!ownsWebView(view, navigationContext)) return
            sourceRegex?.let {
                if (resUrl.matches(it.toRegex())) {
                    try {
                        val response = StrResponse(url!!, resUrl)
                        callback?.onResult(response)
                    } catch (e: Exception) {
                        callback?.onError(e)
                    }
                    destroy()
                }
            }
        }

        override fun onPageFinished(webView: WebView, url: String) {
            if (!ownsWebView(webView, navigationContext)) return
            setCookie(url)
            if (!javaScript.isNullOrEmpty()) {
                val runnable = LoadJsRunnable(webView, javaScript)
                mHandler.postDelayed(runnable, 100L + delayTime)
            }
        }

        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(
            view: WebView?,
            handler: SslErrorHandler?,
            error: SslError?
        ) {
            if (view != null && ownsWebView(view, navigationContext)) {
                handler?.proceed()
            } else {
                handler?.cancel()
            }
        }

        private inner class LoadJsRunnable(
            webView: WebView,
            private val mJavaScript: String?
        ) : Runnable {
            private val mWebView: WeakReference<WebView> = WeakReference(webView)
            override fun run() {
                val webView = mWebView.get() ?: return
                if (ownsWebView(webView, navigationContext)) {
                    webView.loadUrl("javascript:${mJavaScript}")
                }
            }
        }

    }

    companion object {
        const val JS = "document.documentElement.outerHTML"
        private val quoteRegex = "^\"|\"$".toRegex()
    }

    abstract class Callback {
        abstract fun onResult(response: StrResponse)
        abstract fun onError(error: Throwable)
    }
}
