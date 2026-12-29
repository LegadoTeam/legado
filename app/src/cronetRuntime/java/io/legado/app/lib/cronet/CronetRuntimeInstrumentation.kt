package io.legado.app.lib.cronet

import android.app.Activity
import android.app.Instrumentation
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.util.Base64
import androidx.annotation.Keep
import androidx.preference.PreferenceManager
import fi.iki.elonen.NanoHTTPD
import io.legado.app.BuildConfig
import io.legado.app.constant.PreferKey
import io.legado.app.help.http.CookieManager
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.Cronet
import io.legado.app.help.http.TaskCookieRequest
import io.legado.app.help.http.TaskCookieStore
import io.legado.app.help.http.getProxyClient
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.buffer
import okio.source
import org.chromium.base.ContextUtils
import org.chromium.net.ExperimentalCronetEngine
import org.chromium.net.impl.CronetUrlRequestContext
import org.chromium.net.X509Util
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Keep
class CronetRuntimeInstrumentation : Instrumentation() {
    private var fixtureCa: String? = null
    private val downloadHost = "storage.googleapis.com"

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        fixtureCa = arguments?.getString("fixtureCa")
        start()
    }

    override fun onStart() {
        super.onStart()
        try {
            waitForIdleSync()
            // Trust only the ephemeral CI fixture, before Cronet's first native load.
            val certificate = Base64.decode(requireNotNull(fixtureCa), Base64.DEFAULT)
            ContextUtils.initApplicationContext(targetContext.applicationContext)
            X509Util.addTestRootCertificate(certificate)
            X509Util.setTestRootCertificateForBuiltin(certificate)
            val version = verifyNativeRequests()
            finish(Activity.RESULT_OK, Bundle().apply {
                putString("stream", "CRONET_RUNTIME_PASSED $version; native GET/POST verified\n")
            })
        } catch (error: Throwable) {
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", error.stackTraceToString())
            })
        }
    }

    private fun verifyNativeRequests(): String {
        check(!BuildConfig.DEBUG) { "This regression must exercise release shrinking" }
        val preferences = PreferenceManager.getDefaultSharedPreferences(targetContext)
        val hadPreference = preferences.contains(PreferKey.cronet)
        val previous = preferences.getBoolean(PreferKey.cronet, false)
        check(preferences.edit().putBoolean(PreferKey.cronet, false).commit())
        val ordinaryRequests = AtomicInteger()
        // Use the actual startup client, created while the switch is off, throughout all toggles.
        val sharedClient = okHttpClient.newBuilder().addNetworkInterceptor { chain ->
            check(!preferences.getBoolean(PreferKey.cronet, false)) {
                "Enabling Cronet did not update the existing production client"
            }
            ordinaryRequests.incrementAndGet()
            chain.proceed(chain.request())
        }.build()
        val proxyClient = getProxyClient("http://127.0.0.1:8888")
        check(Cronet.interceptor !in proxyClient.interceptors) {
            "A proxy client created while Cronet was disabled retained its interceptor"
        }
        val componentDir = targetContext.getDir("cronet", 0)
        val nativeName = "libcronet.${BuildConfig.Cronet_Version}.so"
        val cachedBefore = componentDir.walkTopDown().any { it.isFile && it.name == nativeName }
        val cachedMtime = componentDir.walkTopDown().firstOrNull { it.isFile && it.name == nativeName }?.lastModified()
        val dnsAttempts = if (!cachedBefore && Build.VERSION.SDK_INT >= 36) awaitDownloadDns() else 0
        // Race real cold downloads/install callers, then retry normal native initialization after real I/O failure.
        val callers = Executors.newFixedThreadPool(8)
        var firstInstallFailures = 0
        try {
            val start = CountDownLatch(1)
            val installs = (1..8).map {
                callers.submit<Boolean> {
                    start.await()
                    CronetLoader.preDownload()
                    CronetLoader.install()
                }
            }
            start.countDown()
            val results = installs.map { it.get(120, TimeUnit.SECONDS) }
            firstInstallFailures = results.count { !it }
            if (firstInstallFailures > 0) {
                // Exercise the same one-retry path used by the real request helper after a failed download.
                check(CronetLoader.installWithRetry()) {
                    "Cronet install retry failed; results=$results; downloading=${CronetLoader.download}; " +
                        "files=${componentDir.walkTopDown().filter { it.isFile }.map { "${it.name}:${it.length()}" }.toList()}; " +
                        diagnoseInstallFailure()
                }
                check((1..8).all { CronetLoader.install() }) { "Retry did not publish a valid shared library" }
            }
        } finally {
            callers.shutdownNow()
        }
        val installed = componentDir.walkTopDown().single { it.isFile && it.name == nativeName }
        if (!cachedBefore) {
            // Seed an obsolete ABI/version so the final one-file check also verifies migration cleanup.
            File(componentDir, "obsolete-abi/libcronet.old.so").apply {
                parentFile!!.mkdirs()
                writeText("obsolete native fixture")
            }
            val abiDir = installed.parentFile!!
            try {
                Os.chmod(abiDir.absolutePath, 0)
                val failure = runCatching {
                    ExperimentalCronetEngine.Builder(targetContext)
                        .setLibraryLoader(CronetLoader)
                        .build()
                        .shutdown()
                }.exceptionOrNull()
                check(failure is UnsatisfiedLinkError) { "Expected an actual failed native load, got $failure" }
                check(File("/proc/self/maps").readLines().none { it.contains(nativeName) }) {
                    "Failure case unexpectedly loaded Cronet"
                }
            } finally {
                Os.chmod(abiDir.absolutePath, 448) // 0700; no reflection or fabricated Cronet state.
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        val client = OkHttpClient.Builder()
            .addInterceptor(CronetInterceptor(CookieJar.NO_COOKIES))
            .addNetworkInterceptor { error("Selected Cronet fell back to OkHttp") }
            .callTimeout(120, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        try {
            // The first real network request is authenticated WebDAV with Cronet enabled,
            // including on the second invocation after the script force-stops the process.
            verifyWebDavDownloads(preferences)
            verifyTlsWebDavDownloads(preferences)
            ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 180_000
                val payload = "Cronet 上传\n\n验证"
                // The second off/on pair has no Content-Type and declares GBK in the page.
                val gbkPage = """<html><head><meta charset="GBK"></head><body>订阅正文</body></html>"""
                val served = executor.submit {
                    (List(5) { "GET" to "" } + ("POST" to payload)).forEachIndexed { index, (method, body) ->
                        server.accept().use { socket ->
                            socket.soTimeout = 30_000
                            val input = socket.getInputStream().source().buffer()
                            assertEquals("$method /runtime HTTP/1.1", input.readUtf8LineStrict())
                            var length = 0L
                            while (true) {
                                val header = input.readUtf8LineStrict()
                                if (header.isEmpty()) break
                                if (header.startsWith("Content-Length:", ignoreCase = true)) {
                                    length = header.substringAfter(':').trim().toLong()
                                }
                            }
                            assertEquals(body, input.readUtf8(length))
                            val response = if (index in 2..3) {
                                gbkPage.toByteArray(charset("GBK"))
                            } else {
                                "$method:$body".toByteArray(Charsets.UTF_8)
                            }
                            socket.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Length: ${response.size}\r\n" +
                                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n")
                                    .toByteArray(Charsets.US_ASCII))
                                write(response)
                                flush()
                            }
                        }
                    }
                }
                val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/runtime")
                listOf(false, true, false, true).forEachIndexed { index, enabled ->
                    check(preferences.edit().putBoolean(PreferKey.cronet, enabled).commit())
                    sharedClient.newCall(request.build()).execute().use { response ->
                        assertEquals(200, response.code)
                        if (index in 2..3) {
                            assertEquals(gbkPage, response.body.text())
                        } else {
                            assertEquals("GET:", response.body.string())
                        }
                    }
                    assertEquals(if (index < 2) 1 else 2, ordinaryRequests.get())
                    if (enabled) {
                        check(Cronet.interceptor !in getProxyClient("http://127.0.0.1:8888").interceptors)
                    }
                }
                client.newCall(request.build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("GET:", response.body.string())
                }
                client.newCall(request.post(payload.toRequestBody("text/plain; charset=utf-8".toMediaType()))
                    .build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("POST:$payload", response.body.string())
                }
                served.get(30, TimeUnit.SECONDS)
            }
            verifyTaskCookies(client)
            val engine = requireNotNull(cronetEngine)
            check(engine is CronetUrlRequestContext) { "Cronet selected a non-native engine: ${engine.javaClass}" }
            val version = engine.versionString
            check(version.contains(BuildConfig.Cronet_Version)) { "Unexpected Cronet engine: $version" }
            check(preferences.getBoolean(PreferKey.cronet, false)) { "Cronet preference changed" }
            val native = componentDir.walkTopDown().filter { it.isFile && it.name.endsWith(".so") }.single()
            check(native.name == nativeName) { "Unexpected cached native library: $native" }
            val metadata = targetContext.assets.open("cronet.json").bufferedReader().use {
                JSONObject(it.readText())
            }
            val digest = MessageDigest.getInstance("MD5").digest(native.readBytes())
            assertEquals(metadata.getString(native.parentFile!!.name), "%032x".format(BigInteger(1, digest)))
            check(File("/proc/self/maps").useLines { lines ->
                lines.any { it.contains(nativeName) && File(it.substringAfterLast(' ')).canonicalFile == native.canonicalFile }
            }) {
                "The downloaded Cronet library is not mapped in this process"
            }
            val downloadCache = File(targetContext.cacheDir, "so_download")
            check(downloadCache.walkTopDown().none { it.isFile }) { "The download left a duplicate native library" }
            if (cachedBefore) assertEquals(cachedMtime, native.lastModified())
            val storage = componentDir.walkTopDown().filter { it.isFile }.toList()
            check(storage == listOf(native)) { "Unexpected component files: $storage" }
            val evidence = File(targetContext.getExternalFilesDir(null), "cronet-runtime/storage.txt")
            evidence.parentFile!!.mkdirs()
            evidence.writeText("cachedBefore=$cachedBefore\nconcurrentInstallers=8\n" +
                "webDav=authenticated,encoded-paths,cronet-first,on-off-on\n" +
                "taskCookies=isolated,manual-only\n" +
                "productionClientToggle=off,on,off,on\nordinaryRequests=${ordinaryRequests.get()}\n" +
                "firstInstallFailures=$firstInstallFailures\n" +
                "loadFailureRecovery=${!cachedBefore}\ncomponentFiles=${storage.size}\n" +
                "componentBytes=${storage.sumOf { it.length() }}\nnativeMtime=${native.lastModified()}\n" +
                "nativeFile=${native.canonicalPath}\n" +
                File("/proc/self/maps").readLines().filter { it.contains(nativeName) }.joinToString("\n"))
            val bookSource = verifyBookSourceRequests(engine)
            val updates = verifyUpdateRequests(engine)
            RssImageRuntimeRegression.verify(this)
            val rssVideo = RssVideoRuntimeRegression.verify(this)
            CronetRedirectCancellationRegression.verify()
            return "$version; $bookSource; $updates; rssVideo=$rssVideo; redirectCancel=manual,timeout; productionClientToggle=off,on,off,on; cachedBefore=$cachedBefore; concurrentInstallers=8; " +
                "dnsAttempts=$dnsAttempts; uid=${android.os.Process.myUid()}; " +
                "webDav=authenticated,encoded-paths,cronet-first,on-off-on; " +
                "firstInstallFailures=$firstInstallFailures; " +
                "loadFailureRecovery=${!cachedBefore}; componentFiles=1; " +
                "nativeBytes=${native.length()}; nativeMtime=${native.lastModified()}; nativeFile=$native"
        } finally {
            preferences.edit().apply {
                if (hadPreference) putBoolean(PreferKey.cronet, previous) else remove(PreferKey.cronet)
            }.commit()
            executor.shutdownNow()
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    private fun verifyTaskCookies(client: OkHttpClient) {
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val echo = if ("cookiejar" in session.headers) "leaked" else session.headers["cookie"] ?: "none"
                return newFixedLengthResponse(Response.Status.OK, "text/plain", echo).apply {
                    addHeader("Set-Cookie", "sid=${session.uri.drop(1)}; Path=/")
                }
            }
        }
        val id = UUID.randomUUID().toString()
        server.start()
        try {
            val base = "http://127.0.0.1:${server.listeningPort}"
            val ordinary = CookieStore.getCookie(base)
            TaskCookieStore.configure(id, true)
            val task = requireNotNull(TaskCookieStore.forTask(id, true))
            val manual = requireNotNull(TaskCookieStore.forTask(id, false))
            fun echo(store: TaskCookieStore, path: String): String {
                val url = "$base/$path".toHttpUrl()
                val request = Request.Builder().url(url)
                    .header(CookieManager.cookieJarHeader, "1")
                    .tag(TaskCookieRequest::class.java, TaskCookieRequest(store, url, null))
                    .build()
                return client.newCall(request).execute().use { it.body.string() }
            }
            task.setCookie(base, "sid=first")
            assertEquals("sid=first", echo(task, "second"))
            assertEquals("none", echo(manual, "ignored"))
            assertEquals("sid=second", task.getCookie(base))
            assertEquals(ordinary, CookieStore.getCookie(base))
        } finally {
            server.stop()
            TaskCookieStore.configure(id, false)
        }
    }

    // A freshly installed UID can still be blocked while other emulator processes have network.
    // Resolve as the app without opening the download or touching the component cache.
    private fun awaitDownloadDns(): Int {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        var attempts = 0
        while (true) {
            attempts++
            try {
                InetAddress.getAllByName(downloadHost)
                return attempts
            } catch (error: UnknownHostException) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) throw error
                Thread.sleep(minOf(remaining, 2_500L)) // Allow negative DNS cache entries to expire.
            }
        }
    }

    /** Preserve the failed assertion while exposing errors hidden by the release loader. */
    private fun diagnoseInstallFailure(): String {
        var connection: HttpURLConnection? = null
        return try {
            val abi = Build.SUPPORTED_ABIS.first()
            val metadata = targetContext.assets.open("cronet.json").bufferedReader().use {
                JSONObject(it.readText())
            }
            val url = "https://$downloadHost/chromium-cronet/android/" +
                "${BuildConfig.Cronet_Version}/Release/cronet/libs/$abi/" +
                "libcronet.${BuildConfig.Cronet_Version}.so"
            connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            val status = connection.responseCode
            val digest = MessageDigest.getInstance("MD5")
            var bytes = 0L
            connection.inputStream.use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                    bytes += count
                }
            }
            val actual = "%032x".format(BigInteger(1, digest.digest()))
            "downloadProbe: abi=$abi, connection=${connection.javaClass.name}, status=$status, " +
                "bytes=$bytes, md5=$actual, expected=${metadata.optString(abi)}"
        } catch (error: Throwable) {
            "downloadProbe: connection=${connection?.javaClass?.name}; ${error.stackTraceToString()}"
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun verifyTlsWebDavDownloads(preferences: SharedPreferences) {
        val authorization = Authorization("runtime-user", "runtime-password")
        val names = listOf("中文书名：测试？_作者.json", "ascii_author.json")
        val evidence = File(targetContext.getExternalFilesDir(null), "cronet-runtime/webdav-tls.jsonl")
        evidence.parentFile!!.mkdirs()
        evidence.appendText("{\"event\":\"process-start\"}\n")
        val failures = mutableListOf<String>()
        for (port in listOf(19443, 19444)) {
            for (enabled in listOf(true, false, true)) {
                check(preferences.edit().putBoolean(PreferKey.cronet, enabled).commit())
                for (route in listOf("dav", "redirect/same", "redirect/cross")) {
                    for (name in names) {
                        val url = "https://localhost:$port/$route/legado/bookProgress/$name".toHttpUrl()
                        val result = runCatching {
                            runBlocking { WebDav(url.toString(), authorization).download() }
                        }
                        val error = result.exceptionOrNull()
                        val record = JSONObject().put("cronet", enabled).put("url", url.toString())
                            .put("status", (error as? WebDavException)?.responseCode ?: if (error == null) 200 else -1)
                        if (error != null) {
                            record.put("error", error.toString())
                            evidence.appendText("$record\n")
                            failures += "cronet=$enabled $url: $error"
                            continue
                        }
                        val wire = JSONObject(requireNotNull(result.getOrThrow()).toString(Charsets.UTF_8))
                        record.put("wire", wire)
                        evidence.appendText("$record\n")
                        val cross = route == "redirect/cross"
                        val targetPort = if (cross) { if (port == 19443) 19444 else 19443 } else port
                        val targetHost = if (cross) "127.0.0.1" else "localhost"
                        val targetPath = ("https://$targetHost:$targetPort/" +
                            (if (cross) "signed" else "dav") + "/legado/bookProgress/$name").toHttpUrl().encodedPath
                        assertEquals("GET", wire.getString("method"))
                        assertEquals(targetPath, wire.getString("path"))
                        assertEquals("$targetHost:$targetPort", wire.getString("authority"))
                        assertEquals(if (cross) "" else authorization.data, wire.getString("authorization"))
                        assertEquals(0, wire.getInt("bodyBytes"))
                        assertEquals(if (targetPort == 19443) "2.0" else "1.1", wire.getString("httpVersion"))
                        if (targetPort == 19443) assertEquals("h2", wire.getString("alpn"))
                    }
                }
                val missing = runCatching {
                    runBlocking { WebDav("https://localhost:$port/dav/missing.json", authorization).download() }
                }.exceptionOrNull()
                assertEquals(404, (missing as? WebDavException)?.responseCode)
            }
        }
        check(failures.isEmpty()) { "TLS WebDAV regressions:\n${failures.joinToString("\n")}" }
    }

    private fun verifyWebDavDownloads(preferences: SharedPreferences) {
        val authorization = Authorization("runtime-user", "runtime-password")
        val names = listOf("中文书名：测试？_作者.json", "ascii_author.json")
        val progress = """{"durChapterIndex":12,"durChapterPos":34}"""
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 30_000
                val base = "http://127.0.0.1:${server.localPort}/dav/legado/bookProgress/"
                val enabled = listOf(true, false, true)
                val served = executor.submit {
                    enabled.forEach { _ ->
                        names.forEach { name ->
                            server.accept().use { socket ->
                                socket.soTimeout = 30_000
                                val input = socket.getInputStream().source().buffer()
                                assertEquals("GET ${(base + name).toHttpUrl().encodedPath} HTTP/1.1",
                                    input.readUtf8LineStrict())
                                val headers = mutableListOf<Pair<String, String>>()
                                while (true) {
                                    val header = input.readUtf8LineStrict()
                                    if (header.isEmpty()) break
                                    headers += header.substringBefore(':').lowercase() to header.substringAfter(':').trim()
                                }
                                assertEquals(listOf(authorization.data), headers.filter { it.first == "authorization" }.map { it.second })
                                assertEquals(listOf("127.0.0.1:${server.localPort}"), headers.filter { it.first == "host" }.map { it.second })
                                assertEquals(0L, headers.firstOrNull { it.first == "content-length" }?.second?.toLong() ?: 0L)
                                val bytes = progress.toByteArray(Charsets.UTF_8)
                                socket.getOutputStream().apply {
                                    write(("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\n" +
                                        "Content-Type: application/json\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                                        .toByteArray(Charsets.US_ASCII))
                                    write(bytes)
                                    flush()
                                }
                            }
                        }
                    }
                }
                enabled.forEach { useCronet ->
                    check(preferences.edit().putBoolean(PreferKey.cronet, useCronet).commit())
                    names.forEach { name ->
                        val actual = runBlocking { WebDav(base + name, authorization).download() }
                        assertEquals(progress, actual.toString(Charsets.UTF_8))
                    }
                }
                served.get(30, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun assertEquals(expected: Any?, actual: Any?) {
        check(expected == actual) { "Expected <$expected>, got <$actual>" }
    }
}
