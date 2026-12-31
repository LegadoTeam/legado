package io.legado.app.model

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import android.widget.CheckBox
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.AppConfig
import io.legado.app.help.globalExecutor
import io.legado.app.help.http.BackstageWebView
import io.legado.app.help.http.CookieManager
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.TaskCookieRequest
import io.legado.app.help.http.TaskCookieStore
import io.legado.app.help.http.cookieStore
import io.legado.app.help.http.taskCookies
import io.legado.app.help.source.clearSharedGlobalState
import io.legado.app.help.source.getShareScope
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.ui.autoTask.AutoTaskEditActivity
import io.legado.app.ui.widget.TitleBar
import io.legado.app.utils.AsyncFileHandler
import io.legado.app.utils.LogUtils
import io.legado.app.utils.putPrefBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Formatter
import java.util.logging.LogRecord

@RunWith(AndroidJUnit4::class)
class AutoTaskBatchInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun editorSavesLocalIsolationIndependentlyFromCookieManagement() {
        val task = AutoTaskRule(name = "Local cookie test", script = "1", enable = false)
        appDb.autoTaskRuleDao.upsert(task)
        try {
            val intent = AutoTaskEditActivity.intent(context, task.id)
            ActivityScenario.launch<AutoTaskEditActivity>(intent).use { scenario ->
                val deadline = SystemClock.elapsedRealtime() + 10000
                var ready = false
                while (!ready && SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { activity ->
                        val title = activity.findViewById<TitleBar>(R.id.title_bar)
                        ready = activity.findViewById<EditText>(R.id.et_name).text.toString() == task.name &&
                            title.menu.findItem(R.id.menu_save) != null
                    }
                    if (!ready) SystemClock.sleep(50)
                }
                assertTrue(ready)
                scenario.onActivity { activity ->
                    val isolate = activity.findViewById<CheckBox>(R.id.cb_isolate_cookies)
                    val jar = activity.findViewById<CheckBox>(R.id.cb_cookie_jar)
                    assertFalse(isolate.isChecked)
                    isolate.performClick()
                    assertTrue(jar.isChecked)
                    jar.performClick()
                    val menu = activity.findViewById<TitleBar>(R.id.title_bar).menu
                    activity.onCompatOptionsItemSelected(requireNotNull(menu.findItem(R.id.menu_save)))
                }
                val savedBy = SystemClock.elapsedRealtime() + 10000
                while (TaskCookieStore.forTask(task.id, true) == null && SystemClock.elapsedRealtime() < savedBy) {
                    SystemClock.sleep(50)
                }
                val saved = requireNotNull(AutoTask.get(task.id))
                assertFalse(requireNotNull(AutoTask.buildSource(saved).taskCookies).automatic)
            }
        } finally {
            AutoTask.delete(listOf(task.id), context)
        }
        assertNull(TaskCookieStore.forTask(task.id, true))
    }

    @Test
    fun isolatedScriptsShareOnlyTheirOwnLoginAndRejectLateWrites() = runBlocking(Dispatchers.IO) {
        val url = "https://task-${UUID.randomUUID()}.invalid/"
        val a = AutoTaskRule()
        val b = AutoTaskRule()
        val legacy = AutoTaskRule()
        suspend fun script(task: AutoTaskRule, js: String): String? {
            val saved = task.copy(script = js, enable = false)
            appDb.autoTaskRuleDao.upsert(saved)
            val run = AutoTaskRunner.runTask(context, saved)
            assertTrue(run.error, run.success)
            return run.result
        }
        try {
            CookieStore.setCookie(url, "sid=normal")
            TaskCookieStore.configure(a.id, true)
            TaskCookieStore.configure(b.id, true)
            assertEquals("normal", script(legacy, "java.getCookie('$url','sid')"))
            assertEquals("a", script(a,
                "cookie.setCookie('$url','sid=a'); java.getCookie('$url','sid')"))
            assertEquals("b", script(b,
                "cookie.setCookie('$url','sid=b'); cookie.getKey('$url','sid')"))
            val source = AutoTask.buildSource(a)
            assertEquals("a", source.getCookie(url, "sid"))
            assertEquals("b", AutoTask.buildSource(b).getCookie(url, "sid"))
            assertEquals("", script(b, "cookie.clear(); java.getCookie('$url')"))
            assertEquals("a", source.getCookie(url, "sid"))
            assertEquals("normal", BookSource(bookSourceUrl = source.getKey()).getCookie(url, "sid"))
            source.putLoginHeader("""{"Cookie":"login=private"}""")
            assertEquals("login=private", AutoTask.buildSource(a).getLoginHeaderMap()?.get("Cookie"))
            assertNull(AutoTask.buildSource(b).getLoginHeader())
            assertNull(BookSource(bookSourceUrl = source.getKey()).getLoginHeader())
            TaskCookieStore.configure(a.id, false)
            TaskCookieStore.configure(a.id, true)
            source.cookieStore.setCookie(url, "sid=stale")
            assertEquals("", AutoTask.buildSource(a).getCookie(url))
            assertNull(AutoTask.buildSource(a).getLoginHeader())
            assertEquals("sid=normal", CookieStore.getCookie(url))
        } finally {
            TaskCookieStore.configure(a.id, false)
            TaskCookieStore.configure(b.id, false)
            appDb.autoTaskRuleDao.deleteByIds(listOf(a.id, b.id, legacy.id))
            CookieStore.removeCookie(url)
        }
    }

    @Test
    fun removingLoginHeaderClearsOnlyTheSelectedTaskAcrossHosts() {
        val task = AutoTaskRule()
        val other = AutoTaskRule()
        val site = "https://task-${UUID.randomUUID()}.invalid/"
        val api = "https://api-${UUID.randomUUID()}.invalid/api/data".toHttpUrl()
        try {
            TaskCookieStore.configure(task.id, true)
            TaskCookieStore.configure(other.id, true)
            CookieStore.setCookie(site, "sid=normal")
            val source = AutoTask.buildSource(task)
            val peer = AutoTask.buildSource(other)
            source.putLoginHeader("""{"Cookie":"login=task"}""")
            peer.putLoginHeader("""{"Cookie":"login=peer"}""")
            source.cookieStore.setCookie(site, "sid=task")
            peer.cookieStore.setCookie(site, "sid=peer")
            requireNotNull(source.taskCookies).save(api, Headers.Builder()
                .add("Set-Cookie", "path=local; Path=/api; Secure; Max-Age=600")
                .add("Set-Cookie", "session=local; Path=/")
                .build())
            assertEquals("path=local; session=local", source.getCookie(api.toString()))

            AutoTask.buildSource(task.copy(enabledCookieJar = false)).removeLoginHeader()
            val cleared = AutoTask.buildSource(task)
            assertTrue(cleared.taskCookies != null)
            assertNull(cleared.getLoginHeader())
            assertEquals("", cleared.getCookie(cleared.getKey()))
            assertEquals("", source.getCookie(site))
            assertEquals("", cleared.getCookie(api.toString()))
            assertEquals("login=peer", peer.getLoginHeaderMap()?.get("Cookie"))
            assertEquals("sid=peer", peer.getCookie(site))
            assertEquals("sid=normal", CookieStore.getCookie(site))
        } finally {
            TaskCookieStore.configure(task.id, false)
            TaskCookieStore.configure(other.id, false)
            CookieStore.removeCookie(site)
        }
    }

    @Test
    fun isolatedHttpAndJsoupRespectTheJarSwitchAndRedirectTarget() = runBlocking(Dispatchers.IO) {
        val task = AutoTaskRule()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val headers = session.headers
                val echo = if ("cookiejar" in headers || "taskcookiescope" in headers) {
                    "internal header leaked"
                } else headers["cookie"] ?: "none"
                return newFixedLengthResponse(Response.Status.OK, "text/plain", echo).apply {
                    addHeader("Set-Cookie", "sid=${session.uri.drop(1)}; Path=/")
                }
            }
        }
        server.start()
        val base = "http://127.0.0.1:${server.listeningPort}"
        val before = CookieStore.getCookie(base)
        try {
            TaskCookieStore.configure(task.id, true)
            val source = AutoTask.buildSource(task)
            val manual = AutoTask.buildSource(task.copy(enabledCookieJar = false))
            val headers = mapOf("cOoKiEjAr" to "1")
            suspend fun request(source: BookSource, path: String) = AnalyzeUrl(
                """$base/$path,{"followRedirects":true}""",
                source = source,
                headerMapF = headers
            ).getStrResponseAwait().body
            source.cookieStore.setCookie(base, "sid=start")
            assertEquals("sid=start", request(source, "okhttp"))
            assertEquals("sid=okhttp", source.get("$base/jsoup", headers).body())
            assertEquals("sid=jsoup", source.getCookie(base))
            assertEquals("none", request(manual, "off"))
            assertEquals("none", manual.get("$base/manual", headers).body())
            assertEquals("sid=jsoup", manual.getCookie(base))
            assertEquals(before, CookieStore.getCookie(base))

            val tag = TaskCookieRequest(requireNotNull(source.taskCookies), base.toHttpUrl(), "auth=a")
            val initial = Request.Builder().url(base).tag(TaskCookieRequest::class.java, tag).build()
            val loaded = CookieManager.loadRequest(initial)
            assertEquals("sid=jsoup; auth=a", loaded.header("Cookie"))
            val next = loaded.newBuilder().url("https://elsewhere.invalid/").build()
            assertNull(CookieManager.loadRequest(next).header("Cookie"))
        } finally {
            server.stop()
            TaskCookieStore.configure(task.id, false)
        }
    }

    @Test
    fun serverCookiesKeepTheirOriginalScopeOnRedirectAndAcrossPageSync() {
        val id = UUID.randomUUID().toString()
        val url = "https://reader.example.org/private/page".toHttpUrl()
        val sibling = "https://images.example.org/private/page"
        val child = "https://sub.reader.example.org/private/page"
        TaskCookieStore.configure(id, true)
        try {
            val store = requireNotNull(TaskCookieStore.forTask(id, true))
            store.save(url, Headers.Builder()
                .add("Set-Cookie", "sid=private; Path=/private; Secure; HttpOnly; Max-Age=3600")
                .add("Set-Cookie", "sid=site; Domain=example.org; Path=/; Max-Age=3600")
                .add("Set-Cookie", "old=gone; Expires=Thu, 01 Jan 1970 00:00:00 GMT")
                .build())
            val jar = requireNotNull(TaskCookieStore.forTask(id, true))
            assertEquals("sid=private; sid=site", jar.getCookie(url.toString()))
            assertEquals("private", jar.getKey(url.toString(), "sid"))
            assertEquals("sid=site", jar.getCookie("http://reader.example.org/private/page"))
            assertEquals("sid=site", jar.getCookie("https://reader.example.org/private-extra"))
            assertEquals("sid=site", jar.getCookie(child))
            val tag = TaskCookieRequest(jar, url, "explicit=first")
            val first = tag.load(Request.Builder().url(url).build())
            assertEquals("sid=site", tag.load(first.newBuilder().url(sibling).build()).header("Cookie"))

            val seed = jar.webCookies(url.toString())
            val home = "https://reader.example.org/home".toHttpUrl()
            assertEquals(seed, jar.webCookies(home.toString()))
            assertEquals(listOf(seed.last()), jar.webCookies("http://reader.example.org/home"))
            assertEquals(listOf(seed.last()), jar.webCookies(sibling))
            assertTrue(jar.webCookies("https://other.invalid/home").isEmpty())
            val parsed = seed.map { requireNotNull(Cookie.parse(url, it)) }
            val privateCookie = parsed.first()
            assertTrue(privateCookie.hostOnly && privateCookie.secure && privateCookie.httpOnly)
            assertTrue(privateCookie.persistent)
            assertEquals("/private", privateCookie.path)
            val afterHome = jar.savePageCookies(home, listOf(seed.last()), parsed)
            assertTrue(privateCookie in afterHome)
            assertEquals("sid=private; sid=site", jar.getCookie(url.toString()))
            jar.savePageCookies(url, listOf(
                "sid=page; Domain=reader.example.org; Path=/private; Max-Age=7200", seed.last()
            ), afterHome)
            assertEquals("sid=page; sid=site", jar.getCookie(url.toString()))
            assertEquals("sid=site", jar.getCookie(child))
            assertEquals("sid=site", jar.getCookie("http://reader.example.org/private/page"))
            val updated = requireNotNull(Cookie.parse(url, jar.webCookies(url.toString()).first()))
            assertTrue(updated.hostOnly && updated.httpOnly && updated.secure)
            assertTrue(updated.expiresAt <= privateCookie.expiresAt)
            jar.save(url, Headers.Builder()
                .add("Set-Cookie", "sid=gone; Path=/private; Max-Age=0").build())
            assertEquals("sid=site", jar.getCookie(url.toString()))
            jar.save(url, Headers.Builder()
                .add("Set-Cookie", "short=alive; Path=/; Max-Age=1").build())
            assertEquals("alive", jar.getKey(url.toString(), "short"))
            SystemClock.sleep(1100)
            assertEquals("", jar.getKey(url.toString(), "short"))
        } finally {
            TaskCookieStore.configure(id, false)
        }
    }

    @Test
    fun replacementBetweenQueueReadAndStartRejectsTheOldScript() = runBlocking(Dispatchers.IO) {
        val url = "https://start-${UUID.randomUUID()}.invalid/"
        val task = AutoTaskRule(
            enable = false, name = "Queued script",
            script = "cookie.setCookie('$url','sid=old'); 'executed'"
        )
        try {
            val queued = AutoTask.upsert(task, context, isolateCookies = true)
            val changed = queued.copy(script = "java.getCookie('$url','sid')")
            val current = AutoTask.importRules(listOf(changed), context).single()
            requireNotNull(AutoTask.loginSource(task.id)).cookieStore.setCookie(url, "sid=current")
            assertFalse(AutoTaskRunner.runTask(context, queued, scheduled = true).success)
            assertFalse(AutoTaskRunner.runTask(context, queued).success)
            assertEquals("sid=current", requireNotNull(AutoTask.loginSource(task.id)).getCookie(url))
            assertEquals("current", AutoTaskRunner.runTask(context, current).result)

            val rescheduled = AutoTask.upsert(current.copy(cron = "5 * * * *"), context)
            assertFalse(AutoTaskRunner.runTask(context, current, scheduled = true).success)
            assertEquals("current", AutoTaskRunner.runTask(context, current).result)
            assertEquals("current", AutoTaskRunner.runTask(
                context, rescheduled.copy(comment = "Reordered", customOrder = 42), scheduled = true
            ).result)

            AutoTask.importRules(listOf(rescheduled.copy(loginUrl = url)), context)
            assertFalse(AutoTaskRunner.runTask(context, rescheduled).success)
            AutoTask.delete(listOf(task.id), context)
            assertNull(AutoTask.loginSource(task.id))
            assertFalse(AutoTaskRunner.runTask(context, rescheduled).success)
        } finally {
            AutoTask.delete(listOf(task.id), context)
        }
    }

    @Test
    fun failedRuleWritePreservesTheOriginalRuleAndItsLogin() {
        val task = AutoTaskRule(enable = false, script = "'first'")
        val replacement = task.copy(script = "'replacement'")
        val site = "https://reader.example.org/"
        try {
            AutoTask.upsert(task, context, isolateCookies = true)
            val source = AutoTask.buildSource(task)
            source.cookieStore.setCookie(site, "sid=first")
            source.putLoginHeader("""{"Cookie":"login=first"}""")
            val failure = runCatching {
                AutoTask.replaceRules(listOf(replacement)) {
                    appDb.autoTaskRuleDao.upsert(replacement)
                    error("simulated write failure")
                }
            }.exceptionOrNull()
            assertEquals("simulated write failure", failure?.message)
            val saved = requireNotNull(AutoTask.get(task.id))
            assertEquals(task.script, saved.script)
            val retained = AutoTask.buildSource(saved)
            assertEquals("sid=first", retained.getCookie(site))
            assertEquals("login=first", retained.getLoginHeaderMap()?.get("Cookie"))
        } finally {
            AutoTask.delete(listOf(task.id), context)
        }
    }

    @Test
    fun importAndRestoreRotateOnlyReplacedTaskLogins() {
        val task = AutoTaskRule(name = "Local replacement", enable = false, script = "'first'")
        val url = "https://reader.example.org/"
        try {
            AutoTask.upsert(task, context, isolateCookies = true)
            val early = AutoTask.buildSource(task)
            early.cookieStore.setCookie(url, "sid=old")
            early.putLoginHeader("""{"Cookie":"sid=login"}""")
            val reordered = AutoTask.importRules(listOf(task.copy(cron = "1 * * * *")), context).single()
            assertEquals("sid=old", AutoTask.buildSource(reordered).getCookie(url))

            val edited = AutoTask.importRules(listOf(task.copy(script = "'second'")), context).single()
            val current = AutoTask.buildSource(edited)
            assertTrue(current.taskCookies != null)
            early.cookieStore.setCookie(url, "sid=stale")
            assertEquals("", current.getCookie(url))
            assertNull(current.getLoginHeader())

            current.cookieStore.setCookie(url, "sid=second")
            val restored = edited.copy(loginUrl = "https://reader.example.org/login")
            AutoTask.replaceRules(listOf(restored)) {
                appDb.autoTaskRuleDao.upsert(restored)
            }
            val fromBackup = AutoTask.buildSource(requireNotNull(AutoTask.get(task.id)))
            assertTrue(fromBackup.taskCookies != null)
            current.cookieStore.setCookie(url, "sid=stale")
            assertEquals("", fromBackup.getCookie(url))
        } finally {
            AutoTask.delete(listOf(task.id), context)
        }
    }

    @Test
    fun isolatedWebViewMatchesEachSubresourcePathIndependently() = runBlocking(Dispatchers.IO) {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
        val task = AutoTaskRule()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val seen = if (session.headers["cookie"] == "sid=api") "api" else "none"
                return if (session.uri == "/home") {
                    newFixedLengthResponse(Response.Status.OK, "text/html", """
                        <script>window.seen = '$seen'</script>
                        <script src="/api/data.js"></script>
                        <script src="/api-extra.js"></script>
                    """.trimIndent())
                } else {
                    newFixedLengthResponse(Response.Status.OK, "application/javascript",
                        "window.seen += '|$seen';")
                }
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.listeningPort}"
            TaskCookieStore.configure(task.id, true)
            val source = AutoTask.buildSource(task)
            requireNotNull(source.taskCookies).save(base.toHttpUrl(), Headers.Builder()
                .add("Set-Cookie", "sid=api; Path=/api; HttpOnly").build())
            val result = BackstageWebView(
                source = source, tag = source.getKey(), url = "$base/home",
                javaScript = "window.seen", timeout = 15000
            ).getStrResponse()
            assertEquals("none|api|none", result.body)
            assertEquals("", source.getCookie("$base/home"))
            assertEquals("sid=api", source.getCookie("$base/api/data.js"))
        } finally {
            server.stop()
            TaskCookieStore.configure(task.id, false)
        }
    }

    @Test
    fun isolatedWebViewUsesAPrivateProfileOrFailsBeforeLoading() = runBlocking(Dispatchers.IO) {
        val task = AutoTaskRule()
        val url = "https://task-${UUID.randomUUID()}.invalid/"
        TaskCookieStore.configure(task.id, true)
        try {
            val source = AutoTask.buildSource(task)
            source.cookieStore.setCookie(url, "sid=task")
            suspend fun page(source: BookSource) = BackstageWebView(
                source = source, tag = source.getKey(), url = url,
                html = "<html><body>local</body></html>",
                javaScript = "var seen = document.cookie; document.cookie = 'sid=web'; 'seen=' + seen",
                timeout = 15000
            ).getStrResponse().body
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)
            ) {
                assertEquals("seen=sid=task", page(source))
                assertEquals("sid=web", source.getCookie(url))
                assertEquals("seen=", page(AutoTask.buildSource(task.copy(enabledCookieJar = false))))
                assertEquals("sid=web", source.getCookie(url))
                // A rule in the task's private profile must receive its own input too.
                val rule = BackstageWebView(
                    source = source, tag = source.getKey(), url = url,
                    html = "<html><body>local</body></html>",
                    isRule = true, result = "本次输入",
                    javaScript = "window.result + '|' + document.cookie",
                    timeout = 15000
                ).getStrResponse()
                assertEquals("本次输入|sid=web", rule.body)
                assertTrue(android.webkit.CookieManager.getInstance().getCookie(url).isNullOrBlank())
            } else {
                val failure = runCatching { page(source) }.exceptionOrNull()
                assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("WebView"))
            }
            assertEquals("", CookieStore.getCookie(url))
        } finally {
            TaskCookieStore.configure(task.id, false)
        }
    }

    @Test
    fun diagnosticsRespectTheSwitchAndWriteOnlyAggregates() = runBlocking(Dispatchers.IO) {
        val original = AppConfig.recordLog
        val file = File.createTempFile("task-diagnostics-", ".log", context.cacheDir)
        // Keep this isolated sink enabled even when the app switch is off to verify the producer.
        val sink = AsyncFileHandler(file.absolutePath).apply {
            setFilter { it.message?.startsWith("AutoTaskDiag ") == true }
            formatter = object : Formatter() {
                override fun format(record: LogRecord) = record.message + "\n"
            }
        }
        fun lines(): List<String> {
            // The production file handler submits to this same single-thread executor.
            globalExecutor.submit(Runnable { sink.flush() }).get(10, TimeUnit.SECONDS)
            return file.readLines()
        }
        val rules = (1..4).map {
            AutoTaskRule(id = "private-$it", name = "private", script = "private", cron = "* * * * *")
        }
        suspend fun exercise() {
            AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.ACCEPTED)
            val hasMore = AutoTaskDiagnostics.traceBatch { diagnostics ->
                AutoTaskBatch(taskTimeoutMs = 200, diagnostics = diagnostics).run(
                    rules = rules,
                    previous = emptyMap(),
                    save = {},
                    enabled = { true },
                    read = rules.associateBy { it.id }::get,
                    execute = { task ->
                        when (task.id) {
                            "private-1" -> AutoTaskRunner.Result(true, result = "private", log = "private")
                            "private-2" -> AutoTaskRunner.Result(false, error = "private", log = "private")
                            "private-3" -> awaitCancellation()
                            else -> throw CancellationException("private")
                        }
                    },
                    record = { _, _ -> }
                )
            }
            AutoTaskDiagnostics.finished(retry = false, hasMore = hasMore)
            AutoTaskDiagnostics.stopped(retry = true)
        }
        val expected = listOf(
            "AutoTaskDiag schedule result=ACCEPTED",
            "AutoTaskDiag batch success=1 failure=1 timeout=1 interrupted=1",
            "AutoTaskDiag finish retry=false hasMore=false",
            "AutoTaskDiag stop retry=true"
        )
        val report = try {
            LogUtils.logger.addHandler(sink)
            AppConfig.recordLog = false
            exercise()
            val off = lines()
            assertTrue(off.isEmpty())
            AppConfig.recordLog = true
            exercise()
            val on = lines()
            assertEquals(expected, on)
            AppConfig.recordLog = false
            exercise()
            val offAgain = lines()
            assertEquals(on, offAgain)
            "off=${off.size} on=${on.size} offAgain=${offAgain.size - on.size}\n${on[1]}\n"
        } finally {
            AppConfig.recordLog = original
            LogUtils.logger.removeHandler(sink)
            sink.close()
            file.delete()
        }
        val directory = checkNotNull(context.getExternalFilesDir("ui-regression"))
        File(directory, "auto-task-log.txt").writeText(report)
    }

    private class BatchContext(base: Context) : ContextWrapper(base) {
        val prefs: SharedPreferences = base.getSharedPreferences("batch-test-${UUID.randomUUID()}", 0)
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun stoppingAtFirstDatabaseReadKeepsDailyScriptsForTheNextJob() = runBlocking(Dispatchers.IO) {
        val isolated = BatchContext(context)
        val dao = appDb.autoTaskRuleDao
        val rules = listOf("first", "second").map { AutoTaskRule(script = "'$it'", cron = "0 12 * * *") }
        val results = mutableListOf<String?>()
        var now = LocalDateTime.of(2026, 6, 1, 12, 1)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        var elapsed = 0L
        suspend fun runBatch(afterRead: () -> Unit = {}): Boolean {
            val checkpoint = AutoTaskCheckpoint(isolated)
            return AutoTaskBatch(elapsedMs = { elapsed }, now = { now }).run(
                rules = rules,
                previous = checkpoint.load(),
                save = checkpoint::save,
                enabled = checkpoint::enabled,
                read = { id ->
                    // Only the isolated batch sees enabled rules. The system scheduler never does.
                    val task = dao.getById(id)?.copy(enable = true)
                    afterRead()
                    task
                },
                execute = { AutoTaskRunner.runTask(context, it) },
                record = { _, result -> results.add(result?.result) }
            )
        }
        try {
            dao.upsert(*rules.map { it.copy(enable = false) }.toTypedArray())
            isolated.putPrefBoolean(PreferKey.autoTaskService, true)
            val stopped = launch { runBatch { cancel() } }
            stopped.join()
            assertTrue(stopped.isCancelled)
            assertTrue(results.isEmpty())
            assertTrue(AutoTaskCheckpoint.hasUnstarted(isolated))
            assertEquals(listOf(0L, 0L), AutoTaskCheckpoint(isolated).load().values.toList())

            now += 10 * 60_000L
            assertTrue(rules.none { AutoTaskSchedulePolicy.isDue(it, now) })
            // A slow Room read leaves less time than a full script timeout.
            assertTrue(runBatch { elapsed += 30_001L })
            assertTrue(results.isEmpty())
            assertEquals(listOf(0L, 0L), AutoTaskCheckpoint(isolated).load().values.toList())
            assertFalse(runBatch())
            assertEquals(listOf("first", "second"), results)
            assertFalse(AutoTaskCheckpoint.hasUnstarted(isolated))
            assertTrue(AutoTaskCheckpoint(isolated).load().isEmpty())
        } finally {
            dao.deleteByIds(rules.map { it.id })
            isolated.prefs.edit().clear().commit()
        }
    }

    @Test
    fun rhinoTimeoutLeavesOnlyUnstartedWorkForANewBatch() = runBlocking(Dispatchers.IO) {
        val isolated = BatchContext(context)
        val prefs = isolated.prefs
        val slow = AutoTaskRule(
            cron = "* * * * *",
            // Bound the loop independently in case the instruction observer regresses.
            script = "var end = Date.now() + 5000; while (Date.now() < end) {} 'late'"
        )
        val tail = AutoTaskRule(cron = "* * * * *", script = "'tail'")
        val rules = linkedMapOf(slow.id to slow, tail.id to tail)
        val results = linkedMapOf<String, AutoTaskRunner.Result?>()
        var elapsed = 0L
        val now = System.currentTimeMillis()
        suspend fun runBatch(timeout: Long): Boolean {
            val checkpoint = AutoTaskCheckpoint(isolated)
            return AutoTaskBatch(timeout, timeout + 100L, { elapsed }, { now }).run(
                rules = rules.values.toList(),
                previous = checkpoint.load(),
                save = checkpoint::save,
                enabled = checkpoint::enabled,
                read = rules::get,
                execute = { AutoTaskRunner.runTask(context, it) },
                record = { task, result ->
                    results[task.id] = result
                    rules[task.id] = task.copy(lastRunAt = now)
                    elapsed += 200
                }
            )
        }
        try {
            appDb.autoTaskRuleDao.upsert(slow.copy(enable = false), tail.copy(enable = false))
            isolated.putPrefBoolean(PreferKey.autoTaskService, true)
            assertTrue(AutoTaskRunner.runTask(context, tail).success)
            val startedAt = SystemClock.elapsedRealtime()
            assertTrue(runBatch(300L))
            assertTrue(SystemClock.elapsedRealtime() - startedAt < 4_500L)
            assertEquals(setOf(slow.id), results.keys)
            assertNull(results[slow.id])
            assertTrue(AutoTaskCheckpoint.hasUnstarted(isolated))
            assertEquals(listOf(0L), AutoTaskCheckpoint(isolated).load().values.toList())
            assertFalse(runBatch(5_000L))
            assertEquals("tail", results[tail.id]?.result)
            assertFalse(AutoTaskCheckpoint.hasUnstarted(isolated))
        } finally {
            appDb.autoTaskRuleDao.deleteByIds(listOf(slow.id, tail.id))
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun staleRunCannotReplaceAnEditedScriptOrANewerCompletion() {
        val dao = appDb.autoTaskRuleDao
        val original = AutoTaskRule(script = "1", cron = "0 0 31 2 *")
        val edited = original.copy(script = "2")
        try {
            dao.upsert(edited)
            AutoTask.updateRunState(original, 10L, "stale", null, "old")
            assertEquals(edited, dao.getById(original.id))
            AutoTask.updateRunState(edited, 20L, "current", null, "ok")
            AutoTask.updateRunState(edited, 30L, null, "stale error", "old")
            assertEquals(
                edited.copy(lastRunAt = 20L, lastResult = "current", lastLog = "ok"),
                dao.getById(original.id)
            )
        } finally {
            dao.deleteByIds(listOf(original.id))
        }
    }

    @Test
    fun generatedAndDirectRefreshOnlyReportNewChaptersOnceAfterASourceChange() =
        runBlocking(Dispatchers.IO) {
            withTocBook { book ->
                val name = book.name
                val url = book.origin
                val moved = """{"type":"refreshToc","bookUrl":"$url/old","bookName":"$name",
                    "generatedBy":"bookUpdate","respectCanUpdate":true}"""
                val direct = """{"type":"refreshToc","bookUrl":"${book.bookUrl}"}"""
                val summaries = withTimeout(15_000) {
                    val start = CompletableDeferred<Unit>()
                    val actions = listOf(moved, direct).map { action ->
                        async(start = CoroutineStart.UNDISPATCHED) {
                            start.await()
                            AutoTaskProtocol.handle(action, context)
                        }
                    }
                    start.complete(Unit)
                    actions.awaitAll()
                }
                assertEquals(setOf("$name: +2", "$name: +0"), summaries.toSet())
                assertEquals("$url/toc", appDb.bookDao.getBook(book.bookUrl)?.tocUrl)
                assertEquals(2, appDb.bookChapterDao.getChapterList(book.bookUrl).size)
                assertTrue(appDb.bookChapterDao.getChapterList("$url/old").isEmpty())
            }
        }

    @Test
    fun refreshMergesNewerReadingStateAndRejectsADifferentToc() = runBlocking(Dispatchers.IO) {
        withTocBook { snapshot ->
            val dao = appDb.bookDao
            val current = snapshot.copy(
                tocUrl = "${snapshot.origin}/toc",
                durChapterIndex = 1,
                durChapterTitle = "old title",
                durChapterPos = 42,
                durChapterTime = 123L,
                canUpdate = false,
                readConfig = Book.ReadConfig(pageAnim = 2, useReplaceRule = false)
            )
            // Simulate a reader save after the task took its snapshot.
            dao.update(current)
            AutoTaskProtocol.refreshBookToc(snapshot.copy())
            val saved = checkNotNull(dao.getBook(snapshot.bookUrl))
            assertEquals(1, saved.durChapterIndex)
            assertEquals("two", saved.durChapterTitle)
            assertEquals(42, saved.durChapterPos)
            assertEquals(123L, saved.durChapterTime)
            assertFalse(saved.canUpdate)
            assertEquals(current.readConfig, saved.readConfig)

            val switched = saved.copy(tocUrl = "${snapshot.origin}/other")
            dao.update(switched)
            appDb.bookChapterDao.delByBook(snapshot.bookUrl)
            val failure = runCatching { AutoTaskProtocol.refreshBookToc(snapshot) }.exceptionOrNull()
            assertEquals("refreshToc book source changed", failure?.message)
            assertEquals(switched.tocUrl, dao.getBook(snapshot.bookUrl)?.tocUrl)
            assertTrue(appDb.bookChapterDao.getChapterList(snapshot.bookUrl).isEmpty())
        }
    }

    private val taskLibrary = """
        // Unique library for this test: ${UUID.randomUUID()}
        var taskBox = {count: 0};
        var taskNext = (function() { var n = 0; return function() { return ++n; }; })();
    """.trimIndent()
    private val countScript = """
        globalThis.taskTicks = (globalThis.taskTicks || 0) + 1;
        [++taskBox.count, taskNext(), globalThis.taskTicks, globalThis === global].join('|');
    """.trimIndent()

    @Test
    fun isolatedTaskLibrariesKeepObjectsClosuresAndGlobalsAcrossRuleEntries() {
        val a = AutoTaskRule(enable = false, jsLib = taskLibrary)
        val b = AutoTaskRule(enable = false, jsLib = taskLibrary, enabledCookieJar = false)
        try {
            TaskCookieStore.configure(a.id, true)
            TaskCookieStore.configure(b.id, true)
            val first = AutoTask.buildSource(a)
            val manual = AutoTask.buildSource(b)
            assertTrue(checkNotNull(first.taskCookies).automatic)
            assertFalse(checkNotNull(manual.taskCookies).automatic)
            // A normal source with the same key and library has no task scope.
            val ordinary = BookSource(bookSourceUrl = first.getKey(), jsLib = taskLibrary)
            assertEquals("1|1|1|true", first.evalJS(countScript))
            assertEquals("1|1|1|true", manual.evalJS(countScript))
            assertEquals("1|1|1|true", ordinary.evalJS(countScript))
            assertEquals("2|2|2|true", AnalyzeRule(source = AutoTask.buildSource(a)).evalJS(countScript))
            val url = AnalyzeUrl("https://task.invalid/", source = AutoTask.buildSource(b))
            assertEquals("2|2|2|true", url.evalJS(countScript))
            assertEquals("2|2|2|true", ordinary.copy().evalJS(countScript))

            first.refreshJSLib()
            assertEquals("1|1|1|true", first.evalJS(countScript))
            assertEquals("3|3|3|true", manual.evalJS(countScript))
            assertEquals("3|3|3|true", ordinary.evalJS(countScript))
            ordinary.refreshJSLib()
            assertEquals("1|1|1|true", ordinary.evalJS(countScript))
            assertEquals("4|4|4|true", manual.evalJS(countScript))
            manual.removeLoginHeader()
            assertEquals("1|1|1|true", manual.evalJS(countScript))
            assertEquals("2|2|2|true", first.evalJS(countScript))
        } finally {
            TaskCookieStore.configure(a.id, false)
            TaskCookieStore.configure(b.id, false)
            SharedJsScope.remove(taskLibrary)
        }
    }

    @Test
    fun isolatedLibraryFirstLoadIsSharedOnlyWithinTheTask() = runBlocking(Dispatchers.IO) {
        val task = AutoTaskRule(enable = false, jsLib = taskLibrary)
        try {
            TaskCookieStore.configure(task.id, true)
            val start = CompletableDeferred<Unit>()
            val workers = List(4) {
                async {
                    val source = AutoTask.buildSource(task)
                    start.await()
                    checkNotNull(source.getShareScope())
                }
            }
            start.complete(Unit)
            val scopes = withTimeout(15_000) { workers.awaitAll() }
            assertTrue(scopes.all { it === scopes.first() })
            AutoTask.buildSource(task).clearSharedGlobalState()
            assertTrue(AutoTask.buildSource(task).getShareScope() !== scopes.first())
        } finally {
            TaskCookieStore.configure(task.id, false)
            SharedJsScope.remove(taskLibrary)
        }
    }

    @Test
    fun activeTaskLibrarySurvivesMoreThanSixteenOtherTasks() {
        val tasks = List(18) { AutoTaskRule(enable = false, jsLib = taskLibrary) }
        try {
            tasks.forEach { TaskCookieStore.configure(it.id, true) }
            val source = AutoTask.buildSource(tasks.first())
            assertEquals("1|1|1|true", source.evalJS(countScript))
            // Exercise the registry without keeping 17 extra JS engines resident.
            tasks.drop(1).forEach { task ->
                checkNotNull(AutoTask.buildSource(task).taskCookies).librarySlot("other")
            }
            assertEquals("2|2|2|true", AutoTask.buildSource(tasks.first()).evalJS(countScript))
        } finally {
            tasks.forEach { TaskCookieStore.configure(it.id, false) }
        }
    }

    private class LibraryServer(holdFirst: Boolean = false) : NanoHTTPD("127.0.0.1", 0) {
        val url by lazy { "http://127.0.0.1:$listeningPort/${UUID.randomUUID()}.js" }
        val requests = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(if (holdFirst) 1 else 0)

        fun source(name: String) = BookSource(
            bookSourceUrl = "$url#$name",
            jsLib = """{"$name":"$url"}"""
        )

        override fun serve(session: IHTTPSession): Response {
            val version = requests.incrementAndGet()
            if (version == 1) {
                started.countDown()
                release.await(15, TimeUnit.SECONDS)
            }
            return newFixedLengthResponse(
                Response.Status.OK, "application/javascript", "var libVersion = 'v$version';"
            )
        }
    }

    @Test
    fun refreshingRemoteLibraryFromJsInvalidatesWarmAliasesAfterCurrentEvaluation() {
        val server = LibraryServer()
        val other = LibraryServer()
        server.start()
        other.start()
        val source = server.source("original")
        val alias = server.source("alias").apply {
            jsLib = """{"first":"${other.url}","second":"${server.url}"}"""
        }
        val unrelated = other.source("unrelated")
        try {
            unrelated.evalJS("globalThis.marker = 'kept'")
            assertEquals("v1", alias.evalJS("globalThis.previous = libVersion; libVersion"))
            assertEquals("v1", source.evalJS("source.refreshJSLib(); libVersion"))
            assertEquals("v2|undefined", alias.evalJS("[libVersion, typeof globalThis.previous].join('|')"))
            assertEquals("v2", source.evalJS("libVersion"))
            assertEquals("kept", unrelated.evalJS("globalThis.marker"))
            assertEquals(2, server.requests.get())
            assertEquals(1, other.requests.get())
        } finally {
            server.stop()
            other.stop()
            SharedJsScope.remove(source.jsLib)
            SharedJsScope.remove(alias.jsLib)
        }
    }

    @Test
    fun refreshingPendingLibraryDoesNotWaitForOrReuseOldDownload() =
        checkPendingLibraryRefresh(throughAlias = false)

    @Test
    fun refreshingPendingLibraryThroughAliasRejectsLateWrites() =
        checkPendingLibraryRefresh(throughAlias = true)

    private fun checkPendingLibraryRefresh(throughAlias: Boolean) {
        val server = LibraryServer(holdFirst = true)
        server.start()
        val source = server.source("original")
        val target = if (throughAlias) server.source("alias") else source
        val probe = server.source("probe")
        try {
            runBlocking(Dispatchers.IO) {
                val pending = async { source.evalJS("globalThis.previous = libVersion; libVersion") }
                try {
                    assertTrue(server.started.await(10, TimeUnit.SECONDS))
                    val refresh = async { target.refreshJSLib() }
                    withTimeout(5_000) { refresh.await() }
                } finally {
                    server.release.countDown()
                }
                assertEquals("v1", pending.await())
            }
            // A never-used library key can only pick up the old download from disk.
            assertEquals("v2", probe.evalJS("libVersion"))
            assertEquals("v2|undefined", source.evalJS("[libVersion, typeof globalThis.previous].join('|')"))
            assertEquals(2, server.requests.get())
        } finally {
            server.release.countDown()
            server.stop()
            SharedJsScope.remove(source.jsLib)
            SharedJsScope.remove(target.jsLib)
            SharedJsScope.remove(probe.jsLib)
        }
    }

    @Test
    fun warmTaskLibraryDoesNotWaitForAnotherTasksDownload() = runBlocking(Dispatchers.IO) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (requests.incrementAndGet() == 2) {
                    started.countDown()
                    release.await(15, TimeUnit.SECONDS)
                }
                return newFixedLengthResponse(Response.Status.OK, "application/javascript", taskLibrary)
            }
        }
        server.start()
        val url = "http://127.0.0.1:${server.listeningPort}/${UUID.randomUUID()}.js"
        val library = """{"example":"$url"}"""
        val a = AutoTaskRule(enable = false, jsLib = library)
        val b = AutoTaskRule(enable = false, jsLib = library)
        try {
            TaskCookieStore.configure(a.id, true)
            TaskCookieStore.configure(b.id, true)
            val first = AutoTask.buildSource(a)
            assertEquals("1|1|1|true", first.evalJS(countScript))
            // Evict the downloaded file only. A already owns an evaluated copy.
            SharedJsScope.remove(library)
            val cold = async { AutoTask.buildSource(b).evalJS(countScript) }
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS))
                val warm = async { AutoTask.buildSource(a).evalJS(countScript) }
                assertEquals("2|2|2|true", withTimeout(5_000) { warm.await() })
            } finally {
                release.countDown()
            }
            assertEquals("1|1|1|true", cold.await())
            assertEquals(2, requests.get())
        } finally {
            release.countDown()
            server.stop()
            TaskCookieStore.configure(a.id, false)
            TaskCookieStore.configure(b.id, false)
            SharedJsScope.remove(library)
        }
    }

    @Test
    fun editingLibraryRetiresLateReadersWithoutDroppingTaskLogin() {
        val task = AutoTaskRule(enable = false, script = "1", jsLib = taskLibrary)
        val url = "https://edit-${UUID.randomUUID()}.invalid/"
        try {
            val saved = AutoTask.upsert(task, context, isolateCookies = true)
            // Bind A, but let B finish its first evaluation before A touches the library.
            val delayed = AutoTask.buildSource(saved)
            delayed.cookieStore.setCookie(url, "sid=kept")
            val edited = AutoTask.upsert(saved.copy(jsLib = "$taskLibrary\n// version B"), context)
            val current = AutoTask.buildSource(edited)
            assertEquals("1|1|1|true", current.evalJS(countScript))
            assertThrows(IllegalStateException::class.java) { delayed.getShareScope() }
            delayed.refreshJSLib()
            delayed.cookieStore.setCookie(url, "sid=late")
            delayed.removeLoginHeader()
            val renamed = AutoTask.upsert(edited.copy(name = "New name"), context)
            val next = AutoTask.buildSource(renamed)
            assertEquals("sid=kept", next.cookieStore.getCookie(url))
            assertEquals("2|2|2|true", next.evalJS(countScript))

            // Returning to the same text must not revive a source from the first edit.
            val restored = AutoTask.buildSource(AutoTask.upsert(saved, context))
            assertEquals("1|1|1|true", restored.evalJS(countScript))
            assertThrows(IllegalStateException::class.java) { delayed.getShareScope() }
            delayed.clearSharedGlobalState()
            assertEquals("2|2|2|true", restored.evalJS(countScript))
            assertEquals("sid=kept", restored.cookieStore.getCookie(url))
        } finally {
            AutoTask.delete(listOf(task.id), context)
        }
    }

    @Test
    fun retiredTaskSourcesCannotReadOrClearAReopenedOrReplacedLibrary() {
        val task = AutoTaskRule(enable = false, script = "'old'", jsLib = taskLibrary)
        val dao = appDb.autoTaskRuleDao
        fun assertFresh(old: BookSource, current: BookSource) {
            assertEquals("1|1|1|true", current.evalJS(countScript))
            assertThrows(IllegalStateException::class.java) { old.evalJS(countScript) }
            old.clearSharedGlobalState()
            old.refreshJSLib()
            assertEquals("2|2|2|true", current.evalJS(countScript))
        }
        try {
            dao.upsert(task)
            TaskCookieStore.configure(task.id, true)
            val first = AutoTask.buildSource(task)
            assertEquals("1|1|1|true", first.evalJS(countScript))
            TaskCookieStore.configure(task.id, false)
            assertThrows(IllegalStateException::class.java) { first.evalJS(countScript) }
            TaskCookieStore.configure(task.id, true)
            val reopened = AutoTask.buildSource(task)
            assertFresh(first, reopened)

            val replacement = task.copy(script = "'new'")
            AutoTask.replaceRules(listOf(replacement)) { dao.upsert(replacement) }
            assertFresh(reopened, AutoTask.buildSource(checkNotNull(dao.getById(task.id))))
        } finally {
            dao.deleteByIds(listOf(task.id))
            TaskCookieStore.configure(task.id, false)
            SharedJsScope.remove(taskLibrary)
        }
    }

    private suspend fun withTocBook(test: suspend (Book) -> Unit) {
        val name = "toc-${UUID.randomUUID()}"
        val url = "https://$name.invalid"
        val source = BookSource(
            bookSourceUrl = url,
            bookSourceName = name,
            mainJs = """
                function getBookInfo(book) { return {tocUrl:'$url/toc'}; }
                function getChapters(book) { return [{title:'one',url:'/1'}, {title:'two',url:'/2'}]; }
            """.trimIndent()
        )
        val book = Book(bookUrl = "$url/new", origin = url, name = name)
        try {
            appDb.bookSourceDao.insert(source)
            appDb.bookDao.insert(book)
            test(book)
        } finally {
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookDao.delete(book)
            appDb.bookSourceDao.delete(source)
        }
    }
}
