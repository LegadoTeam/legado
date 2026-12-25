package io.legado.app.ui.login

import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.data.entities.BaseSource
import io.legado.app.databinding.ActivitySourceLoginBinding
import io.legado.app.help.CacheManager
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.TaskCookieStore
import io.legado.app.help.http.parseProxyConfig
import io.legado.app.help.http.taskCookies
import io.legado.app.help.http.validateWebViewSupport
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.isNightMode
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.viewbindingdelegate.viewBinding
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

class SourceLoginActivity : VMBaseActivity<ActivitySourceLoginBinding, SourceLoginViewModel>() {

    override val binding by viewBinding(ActivitySourceLoginBinding::inflate)
    override val viewModel by viewModels<SourceLoginViewModel>()

    private var proxySession: String? = null
    private var receivedProxyResult = false
    private var proxyResult: Intent? = null
    private var proxySeedCookies: Map<String, List<String>> = emptyMap()
    private var proxyTaskCookies: TaskCookieStore? = null
    private var proxyTaskCookieAuto = false
    private var proxyTaskScoped = false
    private var proxyTaskScopeToken: String? = null
    private var proxyCookieScopeLost = false

    private val proxyLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        receivedProxyResult = true
        proxyResult = it.data
        consumeProxyResult()
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        proxySession = savedInstanceState?.getString(ProxyLoginContract.SESSION)
        proxyTaskScoped = savedInstanceState?.getBoolean(ProxyLoginContract.TASK_COOKIE_SCOPED) ?: false
        proxyTaskCookieAuto = savedInstanceState?.getBoolean(ProxyLoginContract.TASK_COOKIE_AUTO) ?: false
        proxyTaskScopeToken = savedInstanceState?.getString(ProxyLoginContract.TASK_COOKIE_SCOPE)
        viewModel.initData(intent, success = { source ->
            restoreProxyCookieContext(source, proxySession != null)
            when {
                receivedProxyResult -> consumeProxyResult()
                proxySession != null -> Unit // The child Activity owns this lease during recreation.
                else -> initView(source)
            }
        }, error = { finish() })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(ProxyLoginContract.SESSION, proxySession)
        outState.putBoolean(ProxyLoginContract.TASK_COOKIE_SCOPED, proxyTaskScoped)
        outState.putBoolean(ProxyLoginContract.TASK_COOKIE_AUTO, proxyTaskCookieAuto)
        outState.putString(ProxyLoginContract.TASK_COOKIE_SCOPE, proxyTaskScopeToken)
        super.onSaveInstanceState(outState)
    }

    private fun initView(source: BaseSource) {
        if (source.hasLoginForm()) {
            if (supportFragmentManager.findFragmentByTag(SourceLoginDialog::class.simpleName) == null) {
                showDialogFragment<SourceLoginDialog>()
            }
        } else if (!viewModel.proxy.isNullOrBlank()) {
            launchProxyLogin(source)
        } else if (supportFragmentManager.findFragmentByTag("webViewLogin") == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fl_fragment, WebViewLoginFragment(), "webViewLogin")
                .commit()
        }
    }

    private fun launchProxyLogin(source: BaseSource) {
        try {
            check(android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                "代理网页登录需要 Android 9 或以上版本；不会回退到直连。"
            }
            val proxy = requireNotNull(viewModel.proxy)
            require(proxy.length <= ProxyLoginContract.MAX_PROXY_LENGTH) { "书源代理配置过长" }
            parseProxyConfig(proxy).validateWebViewSupport()
            val url = NetworkUtils.getAbsoluteURL(source.getKey(), source.loginUrl.orEmpty())
            require(ProxyLoginContract.isWebUrl(url)) { "登录地址必须是有效的 HTTP/HTTPS 地址" }
            require(source.getKey().length <= ProxyLoginContract.MAX_URL_LENGTH) { "书源地址过长" }
            val headers = viewModel.headerMap
            require(headers.entries.sumOf { it.key.length + it.value.length } <=
                ProxyLoginContract.MAX_HEADER_BYTES / 2) { "登录请求头过大" }

            val session = UUID.randomUUID().toString()
            val request = Intent(this, SourceLoginProxyActivity::class.java).apply {
                putExtra(ProxyLoginContract.SESSION, session)
                putExtra(ProxyLoginContract.URL, url)
                putExtra(ProxyLoginContract.SOURCE_URL, source.getKey())
                putExtra(ProxyLoginContract.TITLE, source.getTag().take(120))
                putExtra(ProxyLoginContract.PROXY, proxy)
                putExtra(ProxyLoginContract.DARK, resources.configuration.isNightMode)
                putExtra(ProxyLoginContract.TASK_COOKIE_AUTO, proxyTaskCookieAuto)
                putExtra(ProxyLoginContract.HEADERS, Bundle().apply {
                    headers.forEach { (name, value) -> putString(name, value) }
                })
                putExtra(ProxyLoginContract.COOKIES, ProxyLoginContract.cookieBundle(proxySeedCookies))
            }
            proxySession = session
            proxyLogin.launch(request)
        } catch (error: Exception) {
            proxySession = null
            showLoginError(error.message ?: "无法启动代理登录")
        }
    }

    /** Rebuild the main-process cookie owner after rotation or process recreation. */
    private fun restoreProxyCookieContext(source: BaseSource, restoringActiveSession: Boolean) {
        val taskCookies = source.taskCookies
        val currentScoped = taskCookies != null
        val currentAutomatic = taskCookies?.automatic == true
        val currentScope = taskCookies?.scopeToken
        if (restoringActiveSession && !ProxyLoginContract.cookieScopeMatches(
                proxyTaskScoped,
                proxyTaskCookieAuto,
                proxyTaskScopeToken,
                currentScoped,
                currentAutomatic,
                currentScope,
            )
        ) {
            proxyCookieScopeLost = true
            proxyTaskCookies = null
            proxySeedCookies = emptyMap()
            return
        }
        if (!restoringActiveSession) {
            proxyTaskScoped = currentScoped
            proxyTaskCookieAuto = currentAutomatic
            proxyTaskScopeToken = currentScope
        }
        proxyTaskCookies = taskCookies
        val loginUrl = NetworkUtils.getAbsoluteURL(source.getKey(), source.loginUrl.orEmpty())
        proxySeedCookies = linkedMapOf<String, List<String>>().apply {
            listOf(loginUrl, source.getKey()).forEach { seedUrl ->
                val canonical = ProxyLoginContract.canonicalCookieUrl(seedUrl) ?: return@forEach
                val cookies = when {
                    taskCookies?.automatic == true -> taskCookies.webCookies(canonical)
                    taskCookies != null -> emptyList()
                    else -> CookieStore.getCookie(canonical).split(';')
                        .map(String::trim).filter { it.substringBefore('=').isNotEmpty() && '=' in it }
                        .map { "$it; Path=/" }
                }
                if (cookies.isNotEmpty()) put(canonical, cookies)
            }
        }
    }

    private fun consumeProxyResult() {
        val source = viewModel.source ?: return
        if (!receivedProxyResult) return
        val result = proxyResult
        if (result == null) {
            finish()
            return
        }
        try {
            check(result.getStringExtra(ProxyLoginContract.SESSION) == proxySession) { "登录会话已失效" }
            check(!proxyCookieScopeLost) { "任务 Cookie 隔离范围已变更，登录结果未写入；请重新登录" }
            result.getStringExtra(ProxyLoginContract.ERROR)?.let { throw IllegalStateException(it) }
            val cookies = ProxyLoginContract.readCookies(result.getBundleExtra(ProxyLoginContract.COOKIES))
            when {
                proxyTaskCookieAuto -> saveTaskCookies(cookies)
                proxyTaskCookies == null -> saveSourceCookies(cookies)
                // Manual task cookies follow the existing WebView login path and are not auto-saved.
            }
            finish()
        } catch (error: Exception) {
            showLoginError(error.message ?: "保存登录 Cookie 失败")
        }
    }

    private fun saveTaskCookies(cookies: Map<String, List<String>>) {
        val store = requireNotNull(proxyTaskCookies)
        for ((url, headers) in cookies) {
            val target = url.toHttpUrlOrNull() ?: continue
            val previous = previousTaskCookies(target)
            store.savePageCookies(target, headers, previous)
        }
    }

    private fun previousTaskCookies(target: HttpUrl): List<Cookie> {
        return proxySeedCookies.flatMap { (seedUrl, headers) ->
            val seed = seedUrl.toHttpUrlOrNull() ?: return@flatMap emptyList()
            headers.mapNotNull { Cookie.parse(seed, it) }
        }.filter { it.matches(target) }
            .distinctBy { listOf(it.name, it.domain, it.path) }
    }

    private fun saveSourceCookies(cookies: Map<String, List<String>>) {
        val source = requireNotNull(viewModel.source)
        val authoritativeEmptyDomains = setOf(source.getKey(),
            NetworkUtils.getAbsoluteURL(source.getKey(), source.loginUrl.orEmpty()))
            .mapNotNull { ProxyLoginContract.canonicalCookieUrl(it) }
            .map { NetworkUtils.getSubDomain(it) }
            .toSet()
        val byDomain = cookies.entries.groupBy { NetworkUtils.getSubDomain(it.key) }
        byDomain.forEach { (domain, entries) ->
            val merged = linkedMapOf<String, String>()
            entries.forEach { entry ->
                val values = entry.value.mapNotNull { it.substringBefore(';').trim().takeIf { pair -> '=' in pair } }
                merged.putAll(CookieStore.cookieToMap(values.joinToString("; ")))
            }
            if (merged.isEmpty() && domain !in authoritativeEmptyDomains) return@forEach
            CookieStore.setCookie(entries.first().key, CookieStore.mapToCookie(merged).orEmpty())
            CacheManager.deleteMemory("${domain}_session_cookie")
        }
    }

    private fun showLoginError(message: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("代理网页登录")
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
