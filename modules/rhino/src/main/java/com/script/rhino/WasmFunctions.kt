package com.script.rhino

import com.dylibso.chicory.runtime.ByteBufferMemory
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.wasm.Encoding
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.dylibso.chicory.wasm.types.RawSection
import com.dylibso.chicory.wasm.types.SectionId
import com.dylibso.chicory.wasm.types.ValType
import com.dylibso.chicory.wasm.types.Value
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.LambdaFunction
import org.htmlunit.corejs.javascript.ScriptRuntime
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.Undefined
import org.htmlunit.corejs.javascript.VarScope
import org.htmlunit.corejs.javascript.Wrapper
import org.htmlunit.corejs.javascript.typedarrays.NativeArrayBuffer
import org.htmlunit.corejs.javascript.typedarrays.NativeArrayBufferView
import java.math.BigInteger
import java.nio.ByteBuffer

/** Only the numeric, self-contained subset is exposed. No WASI, host callbacks or shared memory. */
internal object WasmFunctions {
    private const val MAX_BYTES = 64 * 1024
    private const val MAX_PAGES = 16
    private const val MAX_STEPS = 1_000_000

    fun compile(input: Any?): WasmModule {
        val source = if (input is Wrapper) input.unwrap() else input
        val bytes = when (source) {
            is NativeArrayBufferView -> {
                require(!source.buffer.isDetached && source.byteLength <= MAX_BYTES)
                source.buffer.buffer.copyOfRange(source.byteOffset, source.byteOffset + source.byteLength)
            }
            is NativeArrayBuffer -> {
                require(!source.isDetached && source.length <= MAX_BYTES)
                source.buffer.copyOf()
            }
            is ByteArray -> {
                require(source.size <= MAX_BYTES)
                source.copyOf()
            }
            else -> throw ScriptRuntime.typeError("Expected a WebAssembly BufferSource")
        }
        checkSections(bytes)
        // Skip optional debug/name metadata. The parser itself retains per-module type state.
        return Parser.builder().withCustomParsers(emptyMap()).build().parse { bytes.inputStream() }
    }

    private fun ByteBuffer.count(max: Int): Int {
        val value = Encoding.readVarUInt32(this)
        require(value in 0L..max.toLong()) { "WebAssembly section exceeds limit" }
        return value.toInt()
    }

    // Bound length-prefixed allocations before the decoder expands names and local declarations.
    // Chicory still performs structural, opcode and type validation.
    private fun checkSections(bytes: ByteArray) {
        var locals = 0
        Parser.parseWithoutDecoding(bytes) { section ->
            val data = ByteBuffer.wrap((section as RawSection).contents())
            when (section.sectionId()) {
                SectionId.CUSTOM -> data.count(data.remaining()).also { require(it <= data.remaining()) }
                SectionId.TYPE -> repeat(data.count(512)) {
                    require(data.get().toInt() == 0x60)
                    // Bound the parameter and result vectors before Chicory allocates them.
                    repeat(2) {
                        repeat(data.count(64)) { require(data.get().toInt() in 0x7c..0x7f) }
                    }
                }
                SectionId.FUNCTION, SectionId.GLOBAL -> data.count(512)
                SectionId.MEMORY -> {
                    if (data.count(1) == 1) {
                        data.count(1) // unshared, 32-bit memory
                        data.count(MAX_PAGES)
                    }
                }
                SectionId.EXPORT -> repeat(data.count(128)) {
                    val size = data.count(1024)
                    data.position(data.position() + size)
                    require(data.get().toInt() == 0) { "Only WebAssembly function exports are supported" }
                    data.count(511)
                }
                SectionId.CODE -> repeat(data.count(512)) {
                    val size = data.count(data.remaining())
                    val end = data.position() + size
                    repeat(data.count(1024)) {
                        locals += data.count(1024)
                        require(locals <= 4096) { "Too many WebAssembly locals" }
                        require(data.get().toInt() in 0x7c..0x7f)
                    }
                    require(data.position() < end)
                    data.position(end)
                }
                else -> error("Unsupported WebAssembly section ${section.sectionId()}")
            }
        }
    }

    fun names(module: WasmModule): List<String> {
        val exports = module.exportSection()
        return List(exports.exportCount()) { exports.getExport(it).name() }
    }

    fun instantiate(cx: Context, scope: VarScope, module: WasmModule): ScriptableObject {
        var remaining = 0
        val machine = Instance.builder(module)
            .withStart(false)
            .withMemoryFactory { limits ->
                require(!limits.shared())
                ByteBufferMemory(MemoryLimits(limits.initialPages(), minOf(limits.maximumPages(), MAX_PAGES)))
            }
            .withUnsafeExecutionListener { _, stack ->
                check(--remaining >= 0 && stack.size() <= 8192) { "WebAssembly execution limit exceeded" }
                if (remaining and 1023 == 0) rhinoContextOrNull?.ensureActive()
            }
            .build()
        val exports = cx.newObject(scope) as ScriptableObject
        exports.prototype = null
        // The interpreter owns a mutable operand stack. Do not re-enter or reuse it after a trap.
        var usable = true
        for (name in names(module)) {
            val type = machine.exportType(name)
            val fn = machine.export(name)
            val params = type.params()
            val results = type.returns()
            val call = LambdaFunction(scope, name, params.size) { context, realm, _, args ->
                val values = LongArray(params.size) { i ->
                    val arg = args.getOrElse(i) { Undefined.instance }
                    when (params[i]) {
                        ValType.I32 -> ScriptRuntime.toInt32(arg).toLong()
                        ValType.I64 -> {
                            if (arg is Number && arg !is BigInteger) {
                                throw ScriptRuntime.typeError("WebAssembly i64 requires BigInt")
                            }
                            ScriptRuntime.toBigInt(arg).toLong()
                        }
                        ValType.F32 -> Value.floatToLong(Context.toNumber(arg).toFloat())
                        ValType.F64 -> Value.doubleToLong(Context.toNumber(arg))
                        else -> throw ScriptRuntime.typeError("Unsupported WebAssembly parameter")
                    }
                }
                rhinoContextOrNull?.ensureActive()
                val raw = RhinoWebAssembly.guard {
                    synchronized(machine) {
                        check(usable) { "WebAssembly instance stopped after a trap" }
                        usable = false
                        remaining = MAX_STEPS
                        (fn.apply(*values) ?: LongArray(0)).also { usable = true }
                    }
                }
                fun result(i: Int): Any = when (results[i]) {
                    ValType.I32 -> raw[i].toInt()
                    ValType.I64 -> BigInteger.valueOf(raw[i])
                    ValType.F32 -> Value.longToFloat(raw[i]).toDouble()
                    ValType.F64 -> Value.longToDouble(raw[i])
                    else -> throw ScriptRuntime.typeError("Unsupported WebAssembly result")
                }
                when (results.size) {
                    0 -> Undefined.instance
                    1 -> result(0)
                    else -> context.newArray(realm, Array(results.size, ::result))
                }
            }
            exports.defineProperty(name, call, ScriptableObject.READONLY or ScriptableObject.PERMANENT)
        }
        return exports
    }
}
