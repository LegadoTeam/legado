package io.legado.app.model

import androidx.collection.LruCache
import com.google.gson.reflect.TypeToken
import com.script.CompiledScript
import com.script.ScriptBindings
import com.script.SharedGlobalStateHandle
import com.script.rhino.RhinoScriptEngine
import io.legado.app.constant.AppLog
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.TaskCookieStore
import io.legado.app.help.http.newCallStrResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.utils.ACache
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonObject
import kotlinx.coroutines.runBlocking
import org.htmlunit.corejs.javascript.BaseFunction
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.VarScope
import splitties.init.appCtx
import java.io.File
import java.lang.ref.WeakReference
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

object SharedJsScope {

    private val cacheFolder by lazy { File(appCtx.cacheDir, "shareJs") }
    private val aCache by lazy { ACache.get(cacheFolder) }

    // Only direct calls without a source use this small, weak cache.
    private data class LibraryKey(val digest: String, val files: Set<String>)
    private class LibrarySlot {
        var bindings: WeakReference<ScriptBindings>? = null
    }

    private val scopeMap = LruCache<LibraryKey, LibrarySlot>(16)
    private val downloads = mutableMapOf<String, Lazy<Result<String>>>()
    private val scopeLock = Any()
    // Up to 16 entries and at most 1M source characters. The exact script
    // text is the key, so a late response cannot replace a newer version.
    private val compiledLibraries = object : LruCache<String, Lazy<CompiledScript>>(1024 * 1024) {
        override fun sizeOf(key: String, value: Lazy<CompiledScript>) = maxOf(64 * 1024, key.length)
    }

    private const val CRYPTO_JS_ASSET = "scripts/cryptojs.min.js"
    private const val SECURE_RANDOM_BINDING = "__legadoSecureRandomInt"

    @Volatile
    private var cryptoJsText: String? = null
    private val cryptoTextLock = Any()

    @Volatile
    private var cryptoJsScript: CompiledScript? = null
    private val cryptoCompileLock = Any()

    private val cryptoScopeMap = LruCache<CryptoScopeKey, WeakReference<ScriptBindings>>(16)
    private val cryptoScopeLock = Any()
    private val cryptoScopeCreationLocks =
        ConcurrentHashMap<CryptoScopeKey, ScopeCreationLock>()
    private val secureRandom by lazy { SecureRandom() }

    private fun loadCryptoJs(): String? {
        cryptoJsText?.let { return it }
        synchronized(cryptoTextLock) {
            cryptoJsText?.let { return it }
            return try {
                appCtx.assets.open(CRYPTO_JS_ASSET).bufferedReader().use { reader ->
                    reader.readText().also { cryptoJsText = it }
                }
            } catch (error: Exception) {
                val message = "加载CryptoJS失败: ${error.message}"
                runCatching {
                    Debug.log(message)
                    AppLog.putDebug(message, error)
                }
                null
            }
        }
    }

    fun getCryptoScope(owner: Any, coroutineContext: CoroutineContext?): ScriptBindings? {
        val cryptoJs = getCompiledCryptoJs() ?: return null
        val key = CryptoScopeKey(owner, Thread.currentThread())
        getCachedCryptoScope(key)?.let { return it }
        val creationLock = acquireScopeCreationLock(cryptoScopeCreationLocks, key)
        try {
            return synchronized(creationLock.monitor) {
                getCachedCryptoScope(key) ?: createScope().also { scope ->
                    evaluateCryptoJs(cryptoJs, scope, coroutineContext)
                    preventExtensions(scope)
                    synchronized(cryptoScopeLock) {
                        cryptoScopeMap.put(key, WeakReference(scope))
                    }
                }
            }
        } finally {
            releaseScopeCreationLock(cryptoScopeCreationLocks, key, creationLock)
        }
    }

    internal fun installCryptoJs(
        scope: ScriptBindings,
        coroutineContext: CoroutineContext?,
    ): Boolean {
        val cryptoJs = getCompiledCryptoJs() ?: return false
        evaluateCryptoJs(cryptoJs, scope, coroutineContext)
        return true
    }

    fun getScope(jsLib: String?, coroutineContext: CoroutineContext?): ScriptBindings? =
        getScope(jsLib, coroutineContext, null)

    internal fun getScope(
        jsLib: String?,
        coroutineContext: CoroutineContext?,
        task: TaskCookieStore?,
        state: SharedGlobalStateHandle? = null,
    ): ScriptBindings? {
        if (jsLib.isNullOrBlank()) return null

        fun load() = createScope().also { scope ->
            installCryptoJs(scope, coroutineContext)
            evaluateJsLib(jsLib, scope, coroutineContext)
            preventExtensions(scope)
        }

        if (task != null) {
            val slot = task.librarySlot(MD5Utils.md5Encode(jsLib))
            return synchronized(slot) {
                slot.bindings ?: load().also {
                    it.attachPrivateGlobal()
                    slot.bindings = it
                }
            }
        }
        if (state != null) return state.getOrCreateLibrary { load() }

        val key = LibraryKey(MD5Utils.md5Encode(jsLib), libraryFiles(jsLib))
        val slot = synchronized(scopeLock) {
            scopeMap[key] ?: LibrarySlot().also { scopeMap.put(key, it) }
        }
        return synchronized(slot) {
            slot.bindings?.get() ?: load().also { slot.bindings = WeakReference(it) }
        }
    }

    fun remove(jsLib: String?) = remove(jsLib, null)

    internal fun remove(jsLib: String?, task: TaskCookieStore?) {
        if (jsLib.isNullOrBlank()) return
        val key = MD5Utils.md5Encode(jsLib)
        val files = libraryFiles(jsLib)
        synchronized(scopeLock) {
            if (task != null && !task.clearLibrary(key)) return
            files.forEach { file ->
                downloads.remove(file)
                aCache.remove(file)
            }
            if (task != null) return
            scopeMap.snapshot().keys.forEach { cached ->
                if (cached.digest == key || cached.files.any { it in files }) scopeMap.remove(cached)
            }
            ScriptBindings.removeSharedGlobalStates("$key:", files)
        }
    }

    internal fun libraryFiles(jsLib: String): Set<String> =
        parseJsLibMap(jsLib)?.values.orEmpty()
            .filter { it.isAbsUrl() }
            .mapTo(mutableSetOf()) { MD5Utils.md5Encode(it) }

    private fun <K : Any> acquireScopeCreationLock(
        locks: ConcurrentHashMap<K, ScopeCreationLock>,
        key: K,
    ): ScopeCreationLock {
        return synchronized(locks) {
            locks.getOrPut(key) { ScopeCreationLock() }
                .also { it.users++ }
        }
    }

    private fun <K : Any> releaseScopeCreationLock(
        locks: ConcurrentHashMap<K, ScopeCreationLock>,
        key: K,
        creationLock: ScopeCreationLock,
    ) {
        synchronized(locks) {
            creationLock.users--
            if (creationLock.users == 0 && locks[key] === creationLock) {
                locks.remove(key)
            }
        }
    }

    private fun getCachedCryptoScope(key: CryptoScopeKey): ScriptBindings? {
        return synchronized(cryptoScopeLock) {
            val reference = cryptoScopeMap[key] ?: return@synchronized null
            reference.get() ?: run {
                cryptoScopeMap.remove(key)
                null
            }
        }
    }

    private fun getCompiledCryptoJs(): CompiledScript? {
        cryptoJsScript?.let { return it }
        val cryptoJs = loadCryptoJs() ?: return null
        synchronized(cryptoCompileLock) {
            cryptoJsScript?.let { return it }
            return RhinoScriptEngine.compile(cryptoJs).also { cryptoJsScript = it }
        }
    }

    private fun createScope(): ScriptBindings {
        return RhinoScriptEngine.getRuntimeScope(ScriptBindings())
    }

    private fun evaluateCryptoJs(
        cryptoJs: CompiledScript,
        scope: ScriptBindings,
        coroutineContext: CoroutineContext?,
    ) {
        cryptoJs.eval(scope, coroutineContext)
        val secureRandomFunction = object : BaseFunction() {
            override fun call(
                cx: Context,
                callScope: VarScope,
                thisObj: Scriptable,
                args: Array<Any>,
            ): Any = secureRandom.nextInt().toDouble()
        }.apply {
            parentScope = scope
            prototype = ScriptableObject.getFunctionPrototype(scope)
        }
        ScriptableObject.putProperty(scope, SECURE_RANDOM_BINDING, secureRandomFunction)
        try {
            RhinoScriptEngine.eval(SECURE_RANDOM_PATCH, scope, coroutineContext)
        } finally {
            scope.delete(SECURE_RANDOM_BINDING)
        }
    }

    private fun evaluateJsLib(
        jsLib: String,
        scope: ScriptBindings,
        coroutineContext: CoroutineContext?,
    ) {
        val jsMap = parseJsLibMap(jsLib)
        if (jsMap != null) {
            jsMap.values.forEach { value ->
                if (value.isAbsUrl()) {
                    evaluateLibrary(loadRemoteLibrary(value), scope, coroutineContext)
                }
            }
        } else {
            evaluateLibrary(jsLib, scope, coroutineContext)
        }
    }

    private fun evaluateLibrary(js: String, scope: ScriptBindings, context: CoroutineContext?) {
        // RhinoContext.normalizeLegacySource consults the runtime scope when
        // recovering old block declarations, including earlier files in a map.
        if ("let" in js || "const" in js) {
            RhinoScriptEngine.eval(js, scope, context)
            return
        }
        val script = synchronized(compiledLibraries) {
            compiledLibraries[js] ?: lazy { RhinoScriptEngine.compile(js) }.also {
                compiledLibraries.put(js, it)
            }
        }
        script.value.eval(scope, context)
    }

    private fun loadRemoteLibrary(address: String): String {
        val file = MD5Utils.md5Encode(address)
        val download = synchronized(scopeLock) {
            aCache.getAsString(file)?.let { return it }
            downloads.getOrPut(file) {
                lazy {
                    runCatching {
                        runBlocking { okHttpClient.newCallStrResponse { url(address) }.body }
                            ?: throw NoStackTraceException("下载jsLib-$address 失败")
                    }
                }
            }
        }
        // Fetch outside the cache lock. A refresh detaches this download without
        // waiting for it, so late results can only reach the original callers.
        val result = download.value
        synchronized(scopeLock) {
            if (downloads[file] === download) {
                downloads.remove(file)
                result.onSuccess { aCache.put(file, it) }
            }
        }
        return result.getOrThrow()
    }

    private fun parseJsLibMap(jsLib: String): Map<String, String>? {
        if (!jsLib.isJsonObject()) return null
        return runCatching {
            GSON.fromJson<Map<String, String>>(
                jsLib,
                TypeToken.getParameterized(
                    Map::class.java,
                    String::class.java,
                    String::class.java,
                ).type,
            )
        }.getOrNull()
    }

    private fun preventExtensions(scope: ScriptBindings) {
        scope.globalThis.preventExtensions()
    }

    private class CryptoScopeKey(
        private val owner: Any,
        private val thread: Thread,
    ) {
        private val identityHash =
            31 * System.identityHashCode(owner) + System.identityHashCode(thread)

        override fun hashCode(): Int = identityHash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            return other is CryptoScopeKey &&
                identityHash == other.identityHash &&
                owner === other.owner &&
                thread === other.thread
        }
    }

    private class ScopeCreationLock {
        val monitor = Any()
        var users = 0
    }

    private const val SECURE_RANDOM_PATCH = """
        CryptoJS.lib.WordArray.random = (function(nextInt) {
            return function(nBytes) {
                var words = [];
                for (var i = 0; i < nBytes; i += 4) {
                    words.push(nextInt());
                }
                return CryptoJS.lib.WordArray.create(words, nBytes);
            };
        })(__legadoSecureRandomInt);
    """
}
