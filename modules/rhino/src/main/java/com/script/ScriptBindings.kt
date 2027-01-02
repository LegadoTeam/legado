package com.script

import com.script.rhino.RhinoScriptEngine
import org.htmlunit.corejs.javascript.ConcurrentNativeObject
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.NativeObject
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.TopLevel
import java.lang.ref.SoftReference
import java.util.WeakHashMap

class SharedGlobalStateHandle internal constructor(
    internal val key: String,
    internal val libraryFiles: Set<String>,
) {
    // A handle is one generation. Retiring it detaches both the library and
    // its writable global, even if a rule is still evaluating the old code.
    internal var global: Scriptable? = null
    private var library: ScriptBindings? = null

    fun getOrCreateLibrary(create: () -> ScriptBindings): ScriptBindings = synchronized(this) {
        library ?: create().also { library = it }
    }
}

/**
 * 脚本求值作用域:根标准对象的 isolate(对齐上游 TopLevel.createIsolate 范式)。
 * 顶层声明和注入绑定保留在当前作用域;指定共享键时,显式 globalThis/global
 * 指向来源级真实全局对象,恢复旧版书源跨规则保存配置状态的语义。
 */
class ScriptBindings : TopLevel(newIsolateGlobal()) {

    init {
        copyBuiltins(root, false)
        copyAssociatedValue(root)
    }

    // A private library owns the writable overlay for its child evaluations.
    // Dropping the library also drops the overlay without a process-wide registry key.
    private var libraryGlobal: Scriptable? = null

    fun attachPrivateGlobal() {
        check(libraryGlobal == null)
        libraryGlobal = SharedGlobalObject(globalThis)
    }

    /**
     * 把本作用域挂到 [parent] 之下:父层定义(jsLib/CryptoJS 共享库或
     * 全新标准对象)对本作用域可读,写入仍落本作用域。
     */
    fun chainTo(parent: TopLevel, sharedGlobalState: SharedGlobalStateHandle? = null) {
        copyBuiltins(parent, false)
        copyAssociatedValue(parent)
        val sharedGlobal = if (sharedGlobalState != null) {
            getSharedGlobal(sharedGlobalState, parent.globalThis)
        } else {
            (parent as? ScriptBindings)?.libraryGlobal
        }
        if (sharedGlobal == null) {
            globalThis.prototype = parent.globalThis
            return
        }
        globalThis.prototype = sharedGlobal
        globalThis.put("globalThis", globalThis, sharedGlobal)
        globalThis.setAttributes("globalThis", ScriptableObject.DONTENUM)
        globalThis.put("global", globalThis, sharedGlobal)
        globalThis.setAttributes("global", ScriptableObject.DONTENUM)
    }

    operator fun set(key: String, value: Any?) {
        Context.enter()
        try {
            put(key, this, Context.javaToJS(value, this))
        } finally {
            Context.exit()
        }
    }

    operator fun set(index: Int, value: Any?) {
        Context.enter()
        try {
            put(index, this, Context.javaToJS(value, this))
        } finally {
            Context.exit()
        }
    }

    fun put(key: String, value: Any?) {
        set(key, value)
    }

    companion object {

        private val sharedGlobalLock = Any()
        // A source may own a full JS runtime. Keep recent ones warm and let the
        // VM reclaim older, idle libraries under memory pressure. The handle
        // holds its key, so a live generation keeps its weak map entry alive.
        private val sharedStates = WeakHashMap<String, SoftReference<SharedGlobalStateHandle>>()
        private val recentStates = LinkedHashSet<SharedGlobalStateHandle>()

        private val root: TopLevel by lazy {
            RhinoScriptEngine.initialize()
            val cx = Context.enter()
            try {
                cx.initStandardObjects()
            } finally {
                Context.exit()
            }
        }

        fun getSharedGlobalStateHandle(
            key: String,
            libraryFiles: () -> Set<String> = { emptySet() },
        ): SharedGlobalStateHandle {
            synchronized(sharedGlobalLock) { cachedState(key)?.let { return it } }
            val files = libraryFiles()
            return synchronized(sharedGlobalLock) {
                cachedState(key) ?: SharedGlobalStateHandle(key, files).also {
                    // Replace even an equal weak key whose old value was reclaimed.
                    sharedStates.remove(key)
                    sharedStates[key] = SoftReference(it)
                    remember(it)
                }
            }
        }

        private fun cachedState(key: String): SharedGlobalStateHandle? =
            sharedStates[key]?.get()?.also { remember(it) }

        private fun remember(state: SharedGlobalStateHandle) {
            recentStates.remove(state)
            recentStates.add(state)
            if (recentStates.size > 16) recentStates.remove(recentStates.first())
        }

        fun removeSharedGlobalStates(keyPrefix: String, libraryFiles: Set<String> = emptySet()) {
            invalidateSharedGlobals { state ->
                state.key.startsWith(keyPrefix) || state.libraryFiles.any { it in libraryFiles }
            }
        }

        fun removeSharedGlobalState(handle: SharedGlobalStateHandle) {
            synchronized(sharedGlobalLock) {
                if (sharedStates[handle.key]?.get() === handle) {
                    sharedStates.remove(handle.key)
                    recentStates.remove(handle)
                }
            }
        }

        fun removeSharedGlobalStatesBySource(
            sourceClassName: String,
            sourceHash: String,
        ) {
            val keySuffix = ":$sourceClassName:$sourceHash"
            invalidateSharedGlobals { it.key.endsWith(keySuffix) }
        }

        fun clearSharedGlobalStates() {
            synchronized(sharedGlobalLock) {
                sharedStates.clear()
                recentStates.clear()
            }
        }

        private fun getSharedGlobal(
            handle: SharedGlobalStateHandle,
            parent: Scriptable,
        ): Scriptable = synchronized(sharedGlobalLock) {
            handle.global ?: SharedGlobalObject(parent).also {
                // An active rule must keep the generation alive even after eviction.
                it.associateValue(sharedGlobalLock, handle)
                handle.global = it
            }
        }

        private inline fun invalidateSharedGlobals(matches: (SharedGlobalStateHandle) -> Boolean) {
            synchronized(sharedGlobalLock) {
                val states = sharedStates.values.iterator()
                while (states.hasNext()) {
                    val state = states.next().get()
                    if (state == null || matches(state)) {
                        states.remove()
                        if (state != null) recentStates.remove(state)
                    }
                }
            }
        }

        private fun newIsolateGlobal(): ScriptableObject {
            val global = NativeObject()
            global.prototype = root.globalThis
            global.parentScope = null
            global.put("globalThis", global, global)
            global.setAttributes("globalThis", ScriptableObject.DONTENUM)
            global.put("global", global, global)
            global.setAttributes("global", ScriptableObject.DONTENUM)
            return global
        }

        private class SharedGlobalObject(parent: Scriptable) : ConcurrentNativeObject() {

            init {
                prototype = parent
                parentScope = null
                put("globalThis", this, this)
                setAttributes("globalThis", ScriptableObject.DONTENUM)
                put("global", this, this)
                setAttributes("global", ScriptableObject.DONTENUM)
            }
        }
    }
}
