package io.legado.app.help.webView

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Build
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.BaseSource
import io.legado.app.help.http.taskCookies
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.rss.read.VisibleWebView
import io.legado.app.utils.setDarkeningAllowed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import splitties.init.appCtx
import java.util.Stack
import java.util.UUID
import kotlin.math.max
import kotlin.random.Random

object WebViewPool {
    const val BLANK_HTML = "about:blank"
    const val DATA_HTML = "data:text/html;charset=utf-8;base64,"
    // 未使用的、已预初始化的WebView池 (使用栈结构，后进先出，复用缓存)
    private val idlePool = Stack<PooledWebView>()
    // 正在使用的WebView集合
    private val inUsePool = mutableMapOf<String, PooledWebView>()

    private var needInitialize = true
    private val CACHED_WEB_VIEW_MAX_NUM = max(AppConfig.threadCount / 10, 5) // 池子总容量（闲置+使用）
    private const val IDLE_TIME_OUT: Long = 5 * 60 * 1000 // 闲置5分钟后销毁
    private const val IDLE_TIME_OUT_LAST: Long = 30 * 60 * 1000 // 最后一个闲置30分钟后销毁
    private val cleanupScope by lazy {
        CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    }
    private var cleanupJob: Job? = null

    // 获取一个WebView
    @Synchronized
    fun acquire(context: Context, forBackground: Boolean = false): PooledWebView {
        val pooledWebView = when {
            forBackground -> idlePool.indexOfFirst {
                !it.realWebView.hasBeenAttachedToWindow
            }.takeIf { it >= 0 }?.let(idlePool::removeAt)
            !forBackground && idlePool.isNotEmpty() -> idlePool.pop() // 复用闲置实例
            else -> null
        } ?: run {
            if (needInitialize) {
                needInitialize = false
                startCleanupTimer()
            }
            createNewWebView() // 创建新实例
        }
        pooledWebView.upContext(context).apply {
            realWebView.settings.apply {
                setDarkeningAllowed(AppConfig.isNightTheme) //设置是否夜间
                userAgentString = AppConfig.userAgent
            }
            isInUse = true
        }
        inUsePool[pooledWebView.id] = pooledWebView
        return pooledWebView
    }

    private const val TASK_PROFILE_PREFIX = "legado_task_"
    private var cleanedTaskProfiles = false

    // Task pages must never borrow from or return to the default browser profile.
    @Synchronized
    internal fun acquireForSource(
        context: Context,
        source: BaseSource?,
        forBackground: Boolean = false
    ): PooledWebView {
        val task = source.taskCookies ?: return acquire(context, forBackground)
        check(
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                (!task.automatic || WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
        ) {
            "当前系统 WebView 不支持隔离 Cookie，请更新系统 WebView"
        }
        // Recover profiles left after process death or providers deferring deletion.
        if (!cleanedTaskProfiles) {
            ProfileStore.getInstance().allProfileNames
                .filter { it.startsWith(TASK_PROFILE_PREFIX) }
                .forEach(::deleteTaskProfile)
            cleanedTaskProfiles = true
        }
        val profile = TASK_PROFILE_PREFIX + UUID.randomUUID()
        val view = VisibleWebView(MutableContextWrapper(context))
        try {
            WebViewCompat.setProfile(view, profile)
            preInitWebView(view)
            view.settings.setDarkeningAllowed(AppConfig.isNightTheme)
            return PooledWebView(view, generateId()).also {
                it.taskProfile = profile
                it.isInUse = true
                inUsePool[it.id] = it
            }
        } catch (error: Throwable) {
            view.destroy()
            deleteTaskProfile(profile)
            throw error
        }
    }

    private fun deleteTaskProfile(name: String) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching { ProfileStore.getInstance().deleteProfile(name) }.onFailure {
                AppLog.put("清理任务 WebView 配置失败", it)
            }
        }
    }

    // 释放WebView回池
    @Synchronized
    fun release(pooledWebView: PooledWebView) {
        if (inUsePool.remove(pooledWebView.id) == null) return
        pooledWebView.taskProfile?.let { profile ->
            pooledWebView.realWebView.run {
                (parent as? ViewGroup)?.removeView(this)
                stopLoading()
                destroy()
            }
            pooledWebView.isInUse = false
            deleteTaskProfile(profile)
            return
        }
        val recycleGeneration = ++pooledWebView.recycleGeneration
        val recycleUrl = "$BLANK_HTML?legado-recycle=$recycleGeneration"
        // 重置WebView状态
        pooledWebView.realWebView.run {
            (parent as? ViewGroup)?.removeView(this)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            stopLoading()
            removeJavascriptInterface(WebJsExtensions.nameBasic)
            removeJavascriptInterface(WebJsExtensions.nameJava)
            removeJavascriptInterface(WebJsExtensions.nameSource)
            removeJavascriptInterface(WebJsExtensions.nameCache)
            removeJavascriptInterface(WebJsExtensions.nameRuleResult)
            clearFocus() //清除焦点
            isNestedScrollingEnabled = false
            setOnLongClickListener(null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setOnScrollChangeListener(null)
            }
            setDownloadListener(null)
            outlineProvider = null
            clipToOutline = false
            webChromeClient = null
            clearFormData() //清除表单数据
            clearMatches() //清除查找匹配项
            clearDisappearingChildren() //清除消失中的子视图
            clearAnimation() //清除动画
            pooledWebView.upContext(appCtx)
            if (idlePool.size >= CACHED_WEB_VIEW_MAX_NUM - inUsePool.size) {
                // 池子已满，直接销毁
                pooledWebView.realWebView.destroy()
                return
            }
            webViewClient = object: WebViewClient() {
                @SuppressLint("SetJavaScriptEnabled")
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url != recycleUrl) return
                    synchronized(this@WebViewPool) {
                        if (!pooledWebView.isInUse || pooledWebView.id in inUsePool) return
                        view?.let { webview ->
                            webview.settings.apply {
                                javaScriptEnabled = false
                                javaScriptEnabled = true // 禁用再启用来重置js环境，注意需要禁用的订阅源需要再次执行
                                blockNetworkImage = false // 确保允许加载网络图片
                                cacheMode = WebSettings.LOAD_DEFAULT // 重置缓存模式
                                useWideViewPort = false // 恢复默认关闭宽视模式
                                loadWithOverviewMode = false // 恢复默认
                                textZoom = 100
                            }
                            webview.onPause()
                        }
                        pooledWebView.isInUse = false
                        pooledWebView.lastUseTime = System.currentTimeMillis()
                        idlePool.push(pooledWebView)
                    }
                }
            }
            loadUrl(recycleUrl)
        }
    }

    private fun createNewWebView(): PooledWebView {
        val webView = VisibleWebView(MutableContextWrapper(appCtx))
        preInitWebView(webView)
        return PooledWebView(webView, generateId())
    }

    private fun generateId(): String {
        return "web_${System.currentTimeMillis()}_${Random.nextLong()}"
    }

    // 初始化
    @SuppressLint("SetJavaScriptEnabled")
    private fun preInitWebView(webView: WebView) {
        webView.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        webView.settings.apply {
            javaScriptEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowContentAccess = true
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = 100
        }
    }

    // 定时清理闲置过久的WebView
    private fun startCleanupTimer() {
        if (cleanupJob?.isActive == true) return
        cleanupJob = cleanupScope.launch {
            while (true) {
                delay(30_000) // 每30秒执行一次清理
                val now = System.currentTimeMillis()
                val toRemove = mutableListOf<PooledWebView>()
                var shouldCancel = false
                synchronized(this@WebViewPool) {
                    for ((index, pooled) in idlePool.withIndex()) {
                        val timeout = if (index == 0) {
                            IDLE_TIME_OUT_LAST
                        } else {
                            IDLE_TIME_OUT
                        }
                        if (now - pooled.lastUseTime > timeout) {
                            toRemove.add(pooled)
                        }
                    }
                    toRemove.forEach { pooled ->
                        idlePool.remove(pooled)
                        try {
                            pooled.realWebView.destroy()
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                    if (idlePool.isEmpty()) {
                        shouldCancel = true
                    }
                }
                if (shouldCancel) {
                    needInitialize = true
                    this@launch.cancel()
                }
            }
        }
    }

}
