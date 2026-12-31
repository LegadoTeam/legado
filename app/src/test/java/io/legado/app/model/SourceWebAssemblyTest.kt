package io.legado.app.model

import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.jsSource.JsSourceEngine
import org.htmlunit.corejs.javascript.NativePromise
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SourceWebAssemblyTest {

    // (module (func (export "add") (param i32 i32) (result i32)
    //   local.get 0 local.get 1 i32.add))
    private val add = byteArrayOf(
        0, 97, 115, 109, 1, 0, 0, 0,
        1, 7, 1, 96, 2, 127, 127, 1, 127,
        3, 2, 1, 0,
        7, 7, 1, 3, 97, 100, 100, 0, 0,
        10, 9, 1, 7, 0, 32, 0, 32, 1, 106, 11,
    )
    private val bytes = "new Uint8Array([${add.joinToString()}])"
    private val call = """
        WebAssembly.instantiate($bytes, {}).then(function (result) {
            return String(result.instance.exports.add(20, 22));
        })
    """.trimIndent()
    private val source = BookSource(
        bookSourceUrl = "https://wasm.example",
        bookSourceName = "WebAssembly",
        mainJs = "function calculate() { return $call; }",
    )

    @Test
    fun `all four source entry points return the resolved wasm expression`() {
        assertEquals("42", source.evalJS(call))
        assertEquals("42", AnalyzeRule(source = source).evalJS(call))
        val request = AnalyzeUrl(source.bookSourceUrl, source = source, headerMapF = emptyMap())
        assertEquals("42", request.evalJS(call))
        assertEquals("42", JsSourceEngine(source).callFunction("calculate", emptyList()))
    }

    @Test
    fun `synchronous constructors respect the selected bytes and expose module metadata`() {
        val result = source.evalJS(
            """
                var full = new Uint8Array([255, ${add.joinToString()}, 255]);
                var view = full.subarray(1, full.length - 1);
                var module = new WebAssembly.Module(view);
                var instance = new WebAssembly.Instance(module);
                var entry = WebAssembly.Module.exports(module)[0];
                [
                    WebAssembly.validate(full.buffer), WebAssembly.validate(view),
                    WebAssembly.Module.imports(module).length, entry.name, entry.kind,
                    instance.exports.add(-3, 2)
                ].join('|')
            """.trimIndent(),
        )
        assertEquals("false|true|0|add|function|-1", result)
    }

    @Test
    fun `compiled modules instantiate to the instance itself`() {
        val result = source.evalJS(
            """
                var compiled = WebAssembly.compile($bytes.buffer);
                compiled.then(function (module) {
                    return WebAssembly.instantiate(module);
                }).then(function (instance) {
                    return [compiled instanceof Promise, instance instanceof WebAssembly.Instance,
                            instance.exports.add(40, 2)].join('|');
                })
            """.trimIndent(),
        )
        assertEquals("true|true|42", result)
    }

    @Test
    fun `java byte arrays are accepted as module input`() {
        val result = AnalyzeRule(source = source).evalJS(
            "String(new WebAssembly.Instance(new WebAssembly.Module(result)).exports.add(17, 25))",
            result = add,
        )
        assertEquals("42", result)
    }

    @Test
    fun `invalid bytes and wasm traps reject with typed errors`() {
        val invalid = source.evalJS(
            """
                WebAssembly.compile(new Uint8Array([0])).catch(function (e) {
                    return e instanceof WebAssembly.CompileError;
                })
            """.trimIndent(),
        )
        assertEquals(true, invalid)
        val trap = source.evalJS(
            """
                var division = $bytes;
                division[division.length - 2] = 109; // i32.div_s
                WebAssembly.instantiate(division).then(function (pair) {
                    return pair.instance.exports.add(1, 0);
                }).catch(function (e) { return e instanceof WebAssembly.RuntimeError; })
            """.trimIndent(),
        )
        assertEquals(true, trap)
    }

    @Test
    fun `ordinary promise remains a promise even in a script using wasm`() {
        val result = source.evalJS("$call; Promise.resolve(21).then(function (x) { return x * 2; })")
        assertTrue(result is NativePromise)
    }

    @Test
    fun `unsupported sections and oversized input are rejected before instantiation`() {
        val result = source.evalJS(
            """
                function accepts(section) {
                    return WebAssembly.validate(new Uint8Array([0,97,115,109,1,0,0,0].concat(section)));
                }
                [
                    accepts([2,7,1,1,97,1,98,0,0]),
                    accepts([5,3,1,0,17]),
                    accepts([8,1,0]),
                    WebAssembly.validate(new Uint8Array(65537))
                ].join('|')
            """.trimIndent(),
        )
        assertEquals("false|false|false|false", result)
    }

    @Test(timeout = 10000)
    fun `a loop hits its instruction limit without affecting another instance`() {
        val result = source.evalJS(
            """
                var loop = new Uint8Array([
                    0,97,115,109,1,0,0,0, 1,4,1,96,0,0, 3,2,1,0,
                    7,7,1,3,114,117,110,0,0, 10,9,1,7,0,3,64,12,0,11,11
                ]);
                var stopped = false;
                try {
                    new WebAssembly.Instance(new WebAssembly.Module(loop)).exports.run();
                } catch (e) {
                    stopped = e instanceof WebAssembly.RuntimeError;
                }
                stopped && new WebAssembly.Instance(new WebAssembly.Module($bytes)).exports.add(40, 2) === 42
            """.trimIndent(),
        )
        assertEquals(true, result)
    }

    @Test
    fun `number conversion follows the exported signature and invalid inputs stay type errors`() {
        val result = source.evalJS(
            """
                function identity(type) {
                    var code = new Uint8Array([
                        0,97,115,109,1,0,0,0, 1,6,1,96,1,type,1,type, 3,2,1,0,
                        7,6,1,2,105,100,0,0, 10,6,1,4,0,32,0,11
                    ]);
                    return new WebAssembly.Instance(new WebAssembly.Module(code)).exports.id;
                }
                var id64 = identity(126);
                function isTypeError(f) {
                    try { f(); return false; } catch (e) { return e instanceof TypeError; }
                }
                [
                    identity(127)(4294967295), id64(BigInt('9007199254740993')).toString(),
                    identity(125)(-1.25), identity(124)(2.5),
                    isTypeError(function () { id64(42); }),
                    isTypeError(function () { WebAssembly.validate('x'); }),
                    isTypeError(function () { new WebAssembly.Module('x'); })
                ].join('|')
            """.trimIndent(),
        )
        assertEquals("-1|9007199254740993|-1.25|2.5|true|true|true", result)
    }

    @Test
    fun `two instances keep separate mutable globals and void functions return undefined`() {
        val result = source.evalJS(
            """
                var module = new WebAssembly.Module(new Uint8Array([
                    0,97,115,109,1,0,0,0, 1,8,2,96,0,0,96,0,1,127, 3,3,2,0,1,
                    6,6,1,127,1,65,0,11, 7,13,2,3,115,101,116,0,0,3,103,101,116,0,1,
                    10,13,2,6,0,65,42,36,0,11,4,0,35,0,11
                ]));
                var a = new WebAssembly.Instance(module).exports;
                var b = new WebAssembly.Instance(module).exports;
                [a.set() === undefined, a.get(), b.get()].join('|')
            """.trimIndent(),
        )
        assertEquals("true|42|0", result)
    }

    @Test
    fun `parallel rules can compile independent modules in a shared realm`() {
        val parent = RhinoScriptEngine.getRuntimeScope(ScriptBindings())
        val executor = Executors.newFixedThreadPool(4)
        try {
            val ready = CyclicBarrier(4)
            val readers = List(4) { i ->
                val child = ScriptBindings().apply { chainTo(parent) }
                executor.submit {
                    ready.await(10, TimeUnit.SECONDS)
                    repeat(8) {
                        val script = call.replace("20, 22", "$i, $it")
                        assertEquals((i + it).toString(), RhinoScriptEngine.eval(script, child))
                    }
                }
            }
            readers.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }
}
