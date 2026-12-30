package com.script.rhino

import com.script.ScriptException
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Function
import org.htmlunit.corejs.javascript.LambdaFunction
import org.htmlunit.corejs.javascript.LazilyLoadedCtor
import org.htmlunit.corejs.javascript.NativePromise
import org.htmlunit.corejs.javascript.RhinoException
import org.htmlunit.corejs.javascript.ScriptRuntime
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.TopLevel
import org.htmlunit.corejs.javascript.Undefined
import org.htmlunit.corejs.javascript.VarScope

/** Install on first access in each realm. No module, instance or script is cached globally. */
internal object RhinoWebAssembly {
    private data class Settlement(val success: Boolean, val value: Any?)

    fun install(top: TopLevel, sealed: Boolean) {
        LazilyLoadedCtor(top, "WebAssembly", sealed, false) { cx, scope, _ ->
            val compile = LambdaFunction(scope, "compile", 1) { context, realm, _, args ->
                compile(context, realm, args.firstOrNull())
            }
            // Shared source libraries can execute on different threads. Store the compiled
            // factory on its Module, without a mutable registry shared by unrelated calls.
            val key = Any()
            val access = LambdaFunction(scope, "module", 1) { _, _, _, args ->
                val module = args.firstOrNull() as? ScriptableObject
                if (args.size == 2) module?.associateValue(key, args[1])
                else module?.getAssociatedValue(key)
            }
            val settle = LambdaFunction(scope, "settle", 3) { _, _, _, args ->
                (args[0] as NativePromise).associateValue(this, Settlement(args[1] == true, args[2]))
                Undefined.instance
            }
            val factory = cx.evaluateString(scope, FACTORY, "WebAssembly", 1, null) as Function
            factory.call(cx, scope, top.globalThis, arrayOf(compile, access, settle))
        }
    }

    // Rhino drains its microtasks at script exit. Only adapt promises created by this API.
    fun unwrapResult(value: Any?): Any? {
        if (value !is NativePromise) return value
        val result = value.getAssociatedValue(this) as? Settlement ?: return value
        if (!result.success) throw ScriptException(result.value.toString())
        return result.value
    }

    private fun compile(cx: Context, scope: VarScope, bytes: Any?): LambdaFunction {
        val module = guard { WasmFunctions.compile(bytes) }
        val build = LambdaFunction(scope, "instantiate", 0) { context, realm, _, _ ->
            guard { WasmFunctions.instantiate(context, realm, module) }
        }
        val names = WasmFunctions.names(module).toTypedArray<Any>()
        build.defineProperty("names", cx.newArray(scope, names), ScriptableObject.READONLY)
        return build
    }

    inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (e: RhinoException) {
        throw e
    } catch (e: Exception) {
        throw ScriptRuntime.constructError("Error", e.message ?: "WebAssembly operation failed")
    }

    // Fixed source only. Bytes, export names and arguments never become JavaScript source.
    private const val FACTORY = """
        (function (compile, access, settle) {
            'use strict';
            function errorType(name) {
                function WasmError(message) { this.message = String(message); }
                WasmError.prototype = Object.create(Error.prototype);
                WasmError.prototype.name = name;
                WasmError.prototype.constructor = WasmError;
                return WasmError;
            }
            const CompileError = errorType('CompileError');
            const LinkError = errorType('LinkError');
            const RuntimeError = errorType('RuntimeError');
            function Module(bytes) {
                if (!(this instanceof Module)) throw new TypeError('Use new WebAssembly.Module');
                try { access(this, compile(bytes)); }
                catch (e) {
                    if (e instanceof TypeError) throw e;
                    throw new CompileError(e.message);
                }
            }
            function lookup(module) {
                const build = access(module);
                if (!build) throw new TypeError('Expected a WebAssembly.Module');
                return build;
            }
            Module.exports = function (module) {
                return lookup(module).names.map(function (name) { return { name: name, kind: 'function' }; });
            };
            Module.imports = function (module) { lookup(module); return []; };
            function Instance(module, imports) {
                if (!(this instanceof Instance)) throw new TypeError('Use new WebAssembly.Instance');
                const build = lookup(module);
                let functions;
                try { functions = build(); }
                catch (e) { throw new LinkError(e.message); }
                const exports = Object.create(null);
                Object.keys(functions).forEach(function (name) {
                    exports[name] = function () {
                        try { return functions[name].apply(null, arguments); }
                        catch (e) {
                            if (e instanceof TypeError) throw e;
                            throw new RuntimeError(e.message);
                        }
                    };
                });
                Object.defineProperty(this, 'exports', { value: Object.freeze(exports) });
            }
            const then = Promise.prototype.then;
            function track(p) {
                then.call(p, function (v) { settle(p, true, v); }, function (e) {
                    let message;
                    try { message = String(e); } catch (_) { message = 'WebAssembly promise rejected'; }
                    settle(p, false, message);
                });
                Object.defineProperty(p, 'then', { value: function (ok, fail) {
                    return track(then.call(this, ok, fail));
                } });
                return p;
            }
            return {
                Module: Module, Instance: Instance,
                CompileError: CompileError, LinkError: LinkError, RuntimeError: RuntimeError,
                validate: function (bytes) {
                    try { compile(bytes); return true; }
                    catch (e) {
                        if (e instanceof TypeError) throw e;
                        return false;
                    }
                },
                compile: function (bytes) {
                    return track(new Promise(function (resolve) { resolve(new Module(bytes)); }));
                },
                instantiate: function (input, imports) {
                    return track(new Promise(function (resolve) {
                        if (access(input)) return resolve(new Instance(input, imports));
                        const module = new Module(input);
                        resolve({ module: module, instance: new Instance(module, imports) });
                    }));
                }
            };
        })
    """
}
