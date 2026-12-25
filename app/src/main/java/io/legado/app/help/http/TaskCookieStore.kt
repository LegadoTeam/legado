package io.legado.app.help.http

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.Keep
import com.script.ScriptBindings
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.help.http.api.CookieManagerInterface
import io.legado.app.utils.NetworkUtils
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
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

    /** Stable identity for validating an in-flight login result after Activity recreation. */
    internal val scopeToken: String get() = scope

    private fun key(url: String) = "$scope:cookie:" + NetworkUtils.getSubDomain(url)

    // A source binds its library generation before any script is evaluated.
    // An edit can retire this generation without changing the local login.
    private class LibraryState {
        var slot: LibrarySlot? = null
    }

    private val libraryState = libraries.getOrPut(scope) { LibraryState() }
    private fun active() = synchronized(lock) {
        libraries[scope] === libraryState && prefs.getString("task:$taskId", null) == scope
    }

    internal class LibrarySlot(val key: String) {
        @Volatile
        var bindings: ScriptBindings? = null
    }

    @JvmSynthetic
    internal fun librarySlot(library: String): LibrarySlot = synchronized(lock) {
        check(active()) { "任务的隔离状态或脚本库已变更" }
        libraryState.slot?.takeIf { it.key == library }
            ?: LibrarySlot(library).also { libraryState.slot = it }
    }

    @JvmSynthetic
    internal fun clearLibrary(library: String): Boolean = synchronized(lock) {
        if (!active()) return@synchronized false
        if (libraryState.slot?.key == library) libraryState.slot = null
        true
    }

    internal var loginHeader: String?
        get() = if (active()) prefs.getString("$scope:login", null) else null
        set(value) = synchronized(lock) {
            if (active()) prefs.edit().putString("$scope:login", value).apply()
        }

    private val serverKey get() = "$scope:server"

    // Explicit script cookies keep Legado's site-wide convention. Never flatten
    // Set-Cookie into this map, including on expiry, redirects, and WebView sync.
    private fun manual(url: String) = cookieToMap(prefs.getString(key(url), null).orEmpty())

    override fun setCookie(url: String, cookie: String?) = synchronized(lock) {
        if (!active()) return@synchronized
        removeMatching(url)
        prefs.edit().putString(key(url), cookie?.takeIf { it.isNotBlank() }).apply()
    }

    override fun replaceCookie(url: String, cookie: String) = synchronized(lock) {
        if (!active()) return@synchronized
        if (cookie.isBlank()) return@synchronized removeCookie(url)
        val additions = cookieToMap(cookie)
        removeMatching(url, additions.keys)
        val values = manual(url).apply { putAll(additions) }
        prefs.edit().putString(key(url), mapToCookie(values)).apply()
    }

    override fun getCookie(url: String): String = combinedHeader(url, null).orEmpty()

    override fun removeCookie(url: String) = setCookie(url, null)

    override fun cookieToMap(cookie: String) = CookieStore.cookieToMap(cookie)
    override fun mapToCookie(cookieMap: Map<String, String>?) = CookieStore.mapToCookie(cookieMap)

    fun getKey(url: String, key: String): String = getCookie(url).split("; ")
        .firstOrNull { it.substringBefore('=') == key }?.substringAfter('=').orEmpty()

    fun setWebCookie(url: String, cookie: String) = setCookie(url, cookie)

    fun clear() = synchronized(lock) {
        if (!active()) return@synchronized
        val edit = prefs.edit()
        clearContents(scope, edit)
        edit.apply()
    }

    private fun serverCookies(): List<Cookie> {
        val stored = prefs.getStringSet(serverKey, emptySet()).orEmpty()
        val cookies = stored.mapNotNull(::decodeTaskCookie) + sessions[serverKey].orEmpty()
        val now = System.currentTimeMillis()
        val valid = cookies.filter { it.expiresAt > now }
        if (valid.size != cookies.size) saveServerCookies(valid)
        return valid
    }

    private fun saveServerCookies(cookies: List<Cookie>) {
        val (persistent, session) = cookies.partition { it.persistent }
        if (session.isEmpty()) sessions.remove(serverKey) else sessions[serverKey] = session
        val encoded = persistent.mapTo(linkedSetOf(), ::encodeTaskCookie)
        prefs.edit().putStringSet(serverKey, encoded.takeIf { it.isNotEmpty() }).apply()
    }

    private fun removeMatching(url: String, names: Set<String>? = null) {
        val target = url.toHttpUrlOrNull() ?: return
        val all = serverCookies()
        val kept = all.filterNot { it.matches(target) && (names == null || it.name in names) }
        if (all.size != kept.size) saveServerCookies(kept)
    }

    private fun matching(url: String, allPaths: Boolean = false): List<Cookie> {
        val target = url.toHttpUrlOrNull() ?: return emptyList()
        return serverCookies().filter { cookie ->
            // A profile also serves subresources and later navigations. Ignore only
            // the initial path when selecting seeds, never change the stored Path.
            val candidate = if (allPaths) cookie.newBuilder().path("/").build() else cookie
            candidate.matches(target)
        }.sortedByDescending { it.path.length }
    }

    private fun combinedHeader(url: String, explicit: String?): String? = synchronized(lock) {
        if (!active()) return@synchronized null
        val supplied = cookieToMap(explicit.orEmpty())
        val server = matching(url).filterNot { it.name in supplied }
        val values = manual(url)
        server.forEach { values.remove(it.name) }
        values.putAll(supplied)
        val parts = server.map { "${it.name}=${it.value}" } + listOfNotNull(mapToCookie(values))
        parts.joinToString("; ").ifEmpty { null }
    }

    internal fun requestCookie(url: String, explicit: String?): String? {
        if (!automatic) return explicit.takeIf { active() }
        return combinedHeader(url, explicit)
    }

    internal fun webCookies(url: String): List<String> = synchronized(lock) {
        if (!active() || !automatic) return@synchronized emptyList()
        val server = matching(url, allPaths = true)
        val values = manual(url)
        server.filter { it.path == "/" }.forEach { values.remove(it.name) }
        server.map { it.toString() } + values.map { (name, value) -> "$name=$value; Path=/" }
    }

    internal fun save(url: HttpUrl, headers: Headers) {
        if (!automatic) return
        val cookies = Cookie.parseAll(url, headers)
        if (cookies.isNotEmpty()) update(url, cookies)
    }

    internal fun savePageCookies(
        url: HttpUrl,
        headers: List<String>,
        previous: List<Cookie>
    ): List<Cookie> {
        if (!automatic) return emptyList()
        val cookies = headers.mapNotNull { Cookie.parse(url, it) }.filter { it.matches(url) }
        update(url, cookies, previous)
        // The current URL cannot tell us if the profile still holds other paths.
        return cookies + previous.filterNot { it.matches(url) }
    }

    private fun update(
        url: HttpUrl,
        incoming: List<Cookie>,
        page: List<Cookie>? = null
    ) = synchronized(lock) {
        if (!active()) return@synchronized
        val all = serverCookies().toMutableList()
        val values = manual(url.toString())
        // A navigation may have redirected to a host never seeded into this profile.
        // Only remove cookies actually seen by this WebView and not updated elsewhere.
        page?.filter { it.matches(url) }?.forEach { old ->
            if (incoming.none { it.sameKey(old) }) {
                all.removeAll { it.sameKey(old) && it.value == old.value }
                if (values[old.name] == old.value) values.remove(old.name)
            }
        }
        val now = System.currentTimeMillis()
        for (received in incoming) {
            val prior = all.firstOrNull { it.sameKey(received) }
            if (page != null && prior == null && values[received.name] == received.value) continue
            val cookie = if (page != null) received.forPage(url, prior) else received
            all.removeAll { it.sameKey(received) || it.sameKey(cookie) }
            values.remove(cookie.name)
            if (cookie.expiresAt > now) all.add(cookie)
        }
        saveServerCookies(all)
        prefs.edit().putString(key(url.toString()), mapToCookie(values)).apply()
    }

    companion object {
        private val lock = Any()
        private val prefs by lazy {
            appCtx.getSharedPreferences("auto_task_cookies", Context.MODE_PRIVATE)
        }
        private val sessions = mutableMapOf<String, List<Cookie>>()
        // One current library per opted-in task. A global LRU could evict another
        // active task's explicit globals just because more tasks ran.
        private val libraries = mutableMapOf<String, LibraryState>()

        @JvmSynthetic
        fun forTask(id: String, automatic: Boolean): TaskCookieStore? = synchronized(lock) {
            prefs.getString("task:$id", null)?.let { TaskCookieStore(id, it, automatic) }
        }

        @JvmSynthetic
        fun retireLibrary(id: String) = synchronized(lock) {
            val scope = prefs.getString("task:$id", null) ?: return@synchronized
            libraries.remove(scope)?.slot = null
        }

        private fun clearContents(scope: String, edit: SharedPreferences.Editor) {
            prefs.all.keys.filter { it.startsWith("$scope:") }.forEach { edit.remove(it) }
            sessions.keys.removeAll { it.startsWith("$scope:") }
            libraries[scope]?.slot = null
        }

        private fun removeScope(scope: String, edit: SharedPreferences.Editor) {
            clearContents(scope, edit)
            libraries.remove(scope)
        }

        @JvmSynthetic
        fun rotate(ids: Collection<String>) = synchronized(lock) {
            if (ids.isEmpty()) return@synchronized
            val edit = prefs.edit()
            for (id in ids) {
                val key = "task:$id"
                val current = prefs.getString(key, null) ?: continue
                edit.putString(key, UUID.randomUUID().toString())
                removeScope(current, edit)
            }
            // Persist a fresh namespace before Room can publish the incoming script.
            check(edit.commit()) { "无法清除旧任务的隔离 Cookie" }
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

private fun Cookie.sameKey(other: Cookie) =
    name == other.name && domain == other.domain && path == other.path

// Providers may report "Domain=host" even for host-only cookies. Never extend
// a page cookie to sibling hosts or relax a known Secure or HttpOnly attribute.
private fun Cookie.forPage(url: HttpUrl, prior: Cookie?): Cookie = newBuilder().apply {
    if (prior == null || prior.hostOnly || this@forPage.value != prior.value) hostOnlyDomain(url.host)
    if (prior?.secure == true) secure()
    if (prior?.httpOnly == true) httpOnly()
    // A provider omitting Expires on an unchanged cookie must not extend its lifetime.
    if (prior?.persistent == true && (this@forPage.persistent || prior.value == this@forPage.value)) {
        expiresAt(minOf(prior.expiresAt, this@forPage.expiresAt))
    }
}.build()

// Store the absolute expiry independently of the wire date's one-second precision.
private fun encodeTaskCookie(cookie: Cookie): String = JSONObject()
    .put("domain", cookie.domain)
    .put("expires", cookie.expiresAt)
    .put("cookie", cookie.toString())
    .toString()

private fun decodeTaskCookie(raw: String): Cookie? = runCatching {
    val saved = JSONObject(raw)
    val origin = HttpUrl.Builder().scheme("https").host(saved.getString("domain")).build()
    val cookie = Cookie.parse(origin, saved.getString("cookie")) ?: return@runCatching null
    cookie.newBuilder().expiresAt(saved.getLong("expires")).build()
}.getOrNull()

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
