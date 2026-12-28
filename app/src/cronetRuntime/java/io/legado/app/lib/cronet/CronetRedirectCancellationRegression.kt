package io.legado.app.lib.cronet

import android.os.SystemClock
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.okHttpClient
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Keep the last hop open without response headers until the client disconnects. */
internal object CronetRedirectCancellationRegression {
    fun verify() {
        check(AppConfig.isCronet && cronetEngine != null)
        verifyRedirects(timeoutMs = 0L)
        verifyRedirects(timeoutMs = 3_000L)
    }

    private fun verifyRedirects(timeoutMs: Long) {
        val mode = if (timeoutMs == 0L) "Call.cancel" else "callTimeout"
        val client = okHttpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .addNetworkInterceptor { throw IOException("Unexpected OkHttp transport for $mode") }
            .build()
        ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { server ->
            val origin = "http://127.0.0.1:${server.localPort}"
            val paths = listOf("/start.mp4", "/hop.mp4", "/target.mp4")
            val call = client.newCall(Request.Builder().url(origin + paths.first())
                .header("Range", "bytes=65536-").build())
            val result = ArrayBlockingQueue<Throwable>(1)
            val started = SystemClock.elapsedRealtime()
            try {
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        result.offer(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { result.offer(AssertionError("Unexpected HTTP ${it.code}")) }
                    }
                })
                server.soTimeout = 5_000
                paths.forEachIndexed { index, path ->
                    val connection = try {
                        server.accept()
                    } catch (_: SocketTimeoutException) {
                        error("$mode failed to reach $path, callback=${result.peek()}")
                    }
                    connection.use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val request = input.readLine()
                        check(request?.startsWith("GET $path ") == true) { "$mode expected $path, got $request" }
                        while (checkNotNull(input.readLine()) { "$mode closed during $path headers" }.isNotEmpty()) {
                            // Consume the request before starting the cancellation window.
                        }
                        val next = paths.getOrNull(index + 1)
                        if (next != null) {
                            socket.getOutputStream().write(("HTTP/1.1 302 Found\r\nLocation: $origin$next\r\n" +
                                "Content-Length: 0\r\nCache-Control: no-store\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                            return@forEachIndexed
                        }

                        check(result.isEmpty()) { "$mode ended before the last hop: ${result.peek()}" }
                        val trigger = if (timeoutMs == 0L) SystemClock.elapsedRealtime() else started + timeoutMs
                        if (timeoutMs == 0L) call.cancel()
                        // Check both observations before closing the fixture's socket. A failed
                        // callback by itself does not prove Cronet released the redirected request.
                        fun remaining() = (trigger + 4_000L - SystemClock.elapsedRealtime()).coerceAtLeast(1)
                        socket.soTimeout = remaining().toInt()
                        try {
                            check(input.read() == -1) { "$mode unexpected data on the target socket" }
                        } catch (_: SocketException) {
                            // A peer reset is also a disconnect.
                        } catch (_: SocketTimeoutException) {
                            error("$mode left the target socket open, callback=${result.peek()}")
                        }
                        check(SystemClock.elapsedRealtime() >= trigger - 100L) {
                            "$mode peer disconnected before the expected cancellation"
                        }
                        val failure = result.poll(remaining(), TimeUnit.MILLISECONDS)
                        check(failure is IOException) { "$mode expected onFailure, callback=$failure" }
                    }
                }
            } finally {
                call.cancel()
            }
        }
    }
}
