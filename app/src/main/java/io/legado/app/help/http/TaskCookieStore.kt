package io.legado.app.help.http

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.Keep
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.help.http.api.CookieManagerInterface
import io.legado.app.utils.NetworkUtils
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Request
import splitties.init.appCtx
import java.util.UUID

internal val BaseSource?.taskCookies: TaskCookieStore?
    get() = (this as? BookSource)?.isolatedCookies

internal val BaseSource?.cookieStore: CookieManagerInterface
    get() = taskCookies ?: CookieStore

/**
 * Local opt-in. Neither a source URL nor an imported task can supply the namespace.
 * Re-enabling creates a new scope so that late responses cannot revive a deleted login.
 */
@Keep
internal class TaskCookieStore private constructor(
    private val taskId: String,
    private val scope: String,
    internal val automatic: Boolean
) : CookieManagerInterface {

    private fun key(url: String) = "$scope:cookie:" + NetworkUtils.getSubDomain(url)
    private fun active() = prefs.getString("task:$taskId", null) == scope

    internal var loginHeader: String?
        get() = if (active()) prefs.getString("$scope:login", null) else null
        set(value) = synchronized(lock) {
            if (active()) prefs.edit().putString("$scope:login", value).apply()
        }

    override fun setCookie(url: String, cookie: String?) = synchronized(lock) {
        if (!active()) return@synchronized
        val key = key(url)
        sessions.remove(key)
        prefs.edit().putString(key, cookie?.takeIf { it.isNotBlank() }).apply()
    }

    override fun replaceCookie(url: String, cookie: String) = synchronized(lock) {
        if (!active()) return@synchronized
        if (cookie.isBlank()) return@synchronized removeCookie(url)
        val key = key(url)
        val session = cookieToMap(sessions[key].orEmpty())
        session.keys.removeAll(cookieToMap(cookie).keys)
        updateSession(key, session)
        prefs.edit().putString(key, CookieStore.mergeCookieValues(
            prefs.getString(key, null).orEmpty(), cookie
        )).apply()
    }

    override fun getCookie(url: String): String = synchronized(lock) {
        if (!active()) return@synchronized ""
        val key = key(url)
        CookieManager.mergeCookies(prefs.getString(key, null).orEmpty(), sessions[key]).orEmpty()
    }

    override fun removeCookie(url: String) = setCookie(url, null)

    override fun cookieToMap(cookie: String) = CookieStore.cookieToMap(cookie)
    override fun mapToCookie(cookieMap: Map<String, String>?) = CookieStore.mapToCookie(cookieMap)

    fun getKey(url: String, key: String): String = cookieToMap(getCookie(url))[key].orEmpty()
    fun setWebCookie(url: String, cookie: String) = setCookie(url, cookie)

    fun clear() = synchronized(lock) {
        if (!active()) return@synchronized
        val edit = prefs.edit()
        removeScope(scope, edit)
        edit.apply()
    }

    private fun updateSession(key: String, values: Map<String, String>) {
        val value = mapToCookie(values)
        if (value == null) sessions.remove(key) else sessions[key] = value
    }

    internal fun requestCookie(url: String, explicit: String?): String? {
        if (!automatic) return explicit
        return CookieManager.mergeCookies(getCookie(url), explicit)
    }

    // WebView does not expose expiry. Keep known persistent entries only if unchanged.
    internal fun savePageCookies(url: String, cookie: String?) = synchronized(lock) {
        if (!active() || !automatic) return@synchronized
        val key = key(url)
        val all = cookieToMap(cookie.orEmpty())
        val persistent = cookieToMap(prefs.getString(key, null).orEmpty())
            .filter { (name, value) -> all[name] == value }
        all.keys.removeAll(persistent.keys)
        updateSession(key, all)
        prefs.edit().putString(key, mapToCookie(persistent)).apply()
    }

    internal fun save(url: HttpUrl, headers: Headers) {
        if (!automatic) return
        val cookies = Cookie.parseAll(url, headers)
        if (cookies.isEmpty()) return
        synchronized(lock) {
            if (!active()) return
            val key = key(url.toString())
            val persistent = cookieToMap(prefs.getString(key, null).orEmpty())
            val session = cookieToMap(sessions[key].orEmpty())
            for (cookie in cookies) {
                persistent.remove(cookie.name)
                session.remove(cookie.name)
                if (cookie.expiresAt > System.currentTimeMillis()) {
                    val target = if (cookie.persistent) persistent else session
                    target[cookie.name] = cookie.value
                }
            }
            updateSession(key, session)
            prefs.edit().putString(key, mapToCookie(persistent)).apply()
        }
    }

    companion object {
        private val lock = Any()
        private val prefs by lazy {
            appCtx.getSharedPreferences("auto_task_cookies", Context.MODE_PRIVATE)
        }
        private val sessions = mutableMapOf<String, String>()

        @JvmSynthetic
        fun forTask(id: String, automatic: Boolean): TaskCookieStore? =
            prefs.getString("task:$id", null)?.let { TaskCookieStore(id, it, automatic) }

        private fun removeScope(scope: String, edit: SharedPreferences.Editor) {
            prefs.all.keys.filter { it.startsWith("$scope:") }.forEach { edit.remove(it) }
            sessions.keys.removeAll { it.startsWith("$scope:") }
        }

        @JvmSynthetic
        fun configure(id: String, enabled: Boolean) = synchronized(lock) {
            val key = "task:$id"
            val current = prefs.getString(key, null)
            if (enabled == (current != null)) return@synchronized
            val edit = prefs.edit()
            if (enabled) {
                edit.putString(key, UUID.randomUUID().toString())
            } else {
                edit.remove(key)
                removeScope(requireNotNull(current), edit)
            }
            edit.apply()
        }
    }
}

/** A request tag survives OkHttp and Cronet redirects without becoming an HTTP header. */
internal class TaskCookieRequest(
    val store: TaskCookieStore,
    private val origin: HttpUrl,
    private val explicit: String?
) {
    fun load(request: Request): Request {
        val url = request.url
        val sameOrigin = url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port
        val cookie = store.requestCookie(url.toString(), explicit.takeIf { sameOrigin })
        return request.newBuilder().removeHeader("Cookie").apply {
            if (!cookie.isNullOrBlank()) header("Cookie", cookie)
        }.build()
    }
}
