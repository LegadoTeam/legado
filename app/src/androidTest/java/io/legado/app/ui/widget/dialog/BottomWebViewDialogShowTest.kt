package io.legado.app.ui.widget.dialog

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.graphics.Rect
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.R as MaterialR
import fi.iki.elonen.NanoHTTPD
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.webView.PooledWebView
import io.legado.app.model.SourceCallBack
import io.legado.app.ui.about.AboutActivity
import io.legado.app.utils.defaultSharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class BottomWebViewDialogShowTest {

    private val source = BookSource(
        bookSourceUrl = "https://example.invalid/dialog-test/${UUID.randomUUID()}",
        bookSourceName = "Dialog regression fixture",
        enabled = false,
        enabledExplore = false,
    )
    private var scenario: ActivityScenario<AboutActivity>? = null

    @Before
    fun setUp() {
        appDb.bookSourceDao.insert(source)
        scenario = ActivityScenario.launch(AboutActivity::class.java)
    }

    @After
    fun tearDown() {
        try {
            scenario?.close()
        } finally {
            appDb.bookSourceDao.delete(source.bookSourceUrl)
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun heicIllustrationKeepsNativeSizeAndReusesTheConvertedPng() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val heic = instrumentation.context.assets.open("dialog-stripes.heic").use { it.readBytes() }
        val requests = AtomicInteger()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri != "/stripes.HEIC") {
                    return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
                }
                requests.incrementAndGet()
                return newFixedLengthResponse(Response.Status.OK, "image/heic",
                    heic.inputStream(), heic.size.toLong())
            }
        }
        val preferences = instrumentation.targetContext.defaultSharedPreferences
        val previousCronet = preferences.all[PreferKey.cronet] as Boolean?
        server.start()
        try {
            preferences.edit().putBoolean(PreferKey.cronet, false).commit()
            val base = "http://127.0.0.1:${server.listeningPort}"
            val image = "$base/stripes.HEIC?v=${UUID.randomUUID()}"
            val browser = BottomWebViewDialog(source.bookSourceUrl, 0, "$base/page",
                """<html><head><title>stripes</title>
                    <meta name="viewport" content="width=device-width,initial-scale=1">
                    </head><body style="margin:0"></body></html>""")
            scenario!!.onActivity { browser.show(it.supportFragmentManager, "heic") }
            lateinit var web: WebView
            lateinit var client: WebViewClient
            assertTrue(awaitCondition {
                val group = browser.view?.findViewById<android.view.ViewGroup>(
                    io.legado.app.R.id.web_view_container) ?: return@awaitCondition false
                web = group.getChildAt(0) as? WebView ?: return@awaitCondition false
                client = web.webViewClient
                web.title == "stripes" && web.progress == 100 && web.width > 0
            })
            val request = object : WebResourceRequest {
                override fun getUrl(): Uri = Uri.parse(image)
                override fun isForMainFrame() = false
                override fun isRedirect() = false
                override fun hasGesture() = false
                override fun getMethod() = "GET"
                override fun getRequestHeaders() = mutableMapOf<String, String>()
            }
            // Exercise the real client off the main thread, independent of Chromium's HTTP cache.
            val timings = mutableListOf<Long>()
            fun readPng(): ByteArray {
                val start = SystemClock.elapsedRealtimeNanos()
                val response = checkNotNull(client.shouldInterceptRequest(web, request))
                assertEquals("image/png", response.mimeType)
                val bytes = response.data.use { it.readBytes() }
                timings += (SystemClock.elapsedRealtimeNanos() - start) / 1000
                return bytes
            }
            val first = readPng()
            repeat(3) { assertTrue(first.contentEquals(readPng())) }
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(first, 0, first.size))
            try {
                assertEquals(1024, bitmap.width)
                assertEquals(512, bitmap.height)
                assertTrue(Color.red(bitmap.getPixel(170, 200)) > 160)
                assertTrue(Color.green(bitmap.getPixel(512, 200)) > 130)
                assertTrue(Color.blue(bitmap.getPixel(850, 200)) > 160)
            } finally {
                bitmap.recycle()
            }
            scenario!!.onActivity {
                web.evaluateJavascript("""
                    var img = new Image();
                    img.style.width = '100%';
                    img.onload = function() { document.title = img.naturalWidth + 'x' + img.naturalHeight; };
                    document.body.appendChild(img);
                    img.src = '$image';
                """.trimIndent(), null)
            }
            assertTrue(awaitCondition { web.title == "1024x512" })
            val drawn = CountDownLatch(1)
            scenario!!.onActivity {
                web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        web.postOnAnimation { web.postOnAnimation { drawn.countDown() } }
                    }
                })
            }
            assertTrue(drawn.await(5, TimeUnit.SECONDS))
            assertEquals(1, requests.get())
            val dir = instrumentation.targetContext.getExternalFilesDir("ui-regression")
            File(dir, "dialog-heic.txt").writeText(
                "1024x512 http=${requests.get()} pngBytes=${first.size} coldUs=${timings.first()} cachedUs=${timings.drop(1)}"
            )
            // A visual state callback can precede the compositor frame in a moving bottom sheet.
            // Verify all three color bands on the device and save the very frame that passed.
            val deadline = SystemClock.uptimeMillis() + 5_000
            while (true) {
                val bounds = Rect()
                scenario!!.onActivity {
                    val xy = IntArray(2)
                    web.getLocationOnScreen(xy)
                    bounds.set(xy[0], xy[1], xy[0] + web.width, xy[1] + web.height)
                }
                val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    val visible = hasHeicStripes(frame, bounds)
                    if (visible || SystemClock.uptimeMillis() >= deadline) {
                        File(dir, "dialog-heic.png").outputStream().use {
                            assertTrue(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                        assertTrue("HEIC stripes not visible in $bounds", visible)
                        break
                    }
                } finally {
                    frame.recycle()
                }
                SystemClock.sleep(100)
            }
        } finally {
            server.stop()
            preferences.edit().apply {
                if (previousCronet == null) remove(PreferKey.cronet) else putBoolean(PreferKey.cronet, previousCronet)
            }.commit()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun heicFirstVisibleFrameAndSameUrlReopen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val heic = instrumentation.context.assets.open("dialog-stripes.heic").use { it.readBytes() }
        val httpArrivals = ConcurrentLinkedQueue<Long>()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri != "/visible-stripes.HEIC") {
                    return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
                }
                httpArrivals.add(SystemClock.elapsedRealtimeNanos())
                return newFixedLengthResponse(Response.Status.OK, "image/heic", heic.inputStream(), heic.size.toLong())
            }
        }
        val preferences = instrumentation.targetContext.defaultSharedPreferences
        val previousCronet = preferences.all[PreferKey.cronet] as Boolean?
        val dir = instrumentation.targetContext.getExternalFilesDir("ui-regression")
        val report = File(dir, "dialog-heic-frames.txt")
        var previousWeb: WebView? = null
        var previousClient: WebViewClient? = null
        server.start()
        try {
            preferences.edit().putBoolean(PreferKey.cronet, false).commit()
            val base = "http://127.0.0.1:${server.listeningPort}"
            val image = "$base/visible-stripes.HEIC?v=${UUID.randomUUID()}"
            report.writeText(
                "fixtureBytes=${heic.size} transport=OkHttp-loopback expectedSize=1024x512\n" +
                    "cold=first request for a new URL; the process and codec may already be warm\n" +
                    "frame=first screenshot with all stripes after DOM onload and visual-state callback\n" +
                    "bitmapWait includes Glide scheduling, retrieval and decode; serverArrival is not download time\n"
            )

            fun openAndMeasure(label: String) {
                val arrivalsBefore = httpArrivals.size
                val timings = ConcurrentLinkedQueue<BottomWebViewDialog.HeifLoadTiming>()
                val prefix = "heic-$label:"
                val browser = BottomWebViewDialog(source.bookSourceUrl, 0, "$base/page", """
                    <html><head><title>$label</title>
                    <meta name="viewport" content="width=device-width,initial-scale=1"></head>
                    <body style="margin:0"><img style="display:block;width:100%;height:auto"
                        onload="document.title='$prefix' + this.naturalWidth + 'x' + this.naturalHeight
                            + ':' + Math.round(performance.now() * 1000)"
                        onerror="document.title='${prefix}error'" src="$image"></body></html>
                """.trimIndent()).apply { heifLoadObserver = { timings.add(it) } }
                var openedAt = 0L
                scenario!!.onActivity {
                    openedAt = SystemClock.elapsedRealtimeNanos()
                    browser.show(it.supportFragmentManager, "heic-frame-$label")
                }
                try {
                    lateinit var web: WebView
                    lateinit var title: String
                    var reusedWebView = false
                    assertTrue("The real img must finish loading in the $label popup", awaitCondition(15_000) {
                        val group = browser.view?.findViewById<android.view.ViewGroup>(
                            io.legado.app.R.id.web_view_container
                        )
                        val current = group?.getChildAt(0) as? WebView ?: return@awaitCondition false
                        val currentTitle = current.title.orEmpty()
                        if (!currentTitle.startsWith(prefix)) return@awaitCondition false
                        web = current
                        title = currentTitle
                        reusedWebView = current === previousWeb
                        assertTrue("A reopened popup needs a new WebView client",
                            current.webViewClient !== previousClient)
                        previousWeb = current
                        previousClient = current.webViewClient
                        true
                    })
                    val imageState = title.removePrefix(prefix)
                    assertEquals("1024x512", imageState.substringBefore(':'))
                    val domLoadUs = imageState.substringAfter(':').toLong()
                    val frameAt = captureHeicFrame(web, File(dir, "dialog-heic-$label-frame.png"))
                    val arrivals = httpArrivals.toList().drop(arrivalsBefore)
                    val intercepted = timings.toList()
                    val renderer = when {
                        intercepted.isNotEmpty() -> "app_intercept_observed"
                        arrivals.isEmpty() -> "chromium_reuse_without_intercept"
                        else -> "chromium_http_without_intercept"
                    }
                    report.appendText(buildString {
                        appendLine("$label imageSize=1024x512 sameWebViewAsPreviousOpen=$reusedWebView " +
                            "domOnloadAfterNavigationUs=$domLoadUs visibleFrameAfterOpenUs=${micros(openedAt, frameAt)} " +
                            "http=${arrivals.size} serverArrivalAfterOpenUs=${arrivals.map { micros(openedAt, it) }} " +
                            "intercepted=${intercepted.size} renderer=$renderer")
                        intercepted.forEach { timing ->
                            val bitmapRequestedAt = timing.bitmapRequestedAtNanos
                            val bitmapReadyAt = timing.bitmapReadyAtNanos
                            val pngEncodedAt = timing.pngEncodedAtNanos
                            val path = when {
                                timing.pngBytes == null -> "fallback"
                                pngEncodedAt != null -> "converted_png"
                                else -> "client_png_hit_or_shared_conversion"
                            }
                            appendLine("  path=$path glide=${timing.glideDataSource} pngBytes=${timing.pngBytes} " +
                                "interceptAfterOpenUs=${micros(openedAt, timing.interceptedAtNanos)} " +
                                "bitmapWaitUs=${micros(bitmapRequestedAt, bitmapReadyAt)} " +
                                "pngEncodeUs=${micros(timing.pngStartedAtNanos, pngEncodedAt)} " +
                                "interceptTotalUs=${micros(timing.interceptedAtNanos, timing.responseReadyAtNanos)}")
                        }
                    })
                    if (label == "cold") {
                        assertEquals("The new URL must fetch the fixture once", 1, arrivals.size)
                        val conversion = intercepted.single { it.pngEncodedAtNanos != null }
                        assertTrue("Cold display must use the measured Glide to PNG path",
                            conversion.glideDataSource != null && (conversion.pngBytes ?: 0) > 0)
                    }
                } finally {
                    scenario!!.onActivity { browser.dismissNow() }
                }
            }

            openAndMeasure("cold")
            openAndMeasure("reopen")
        } finally {
            server.stop()
            preferences.edit().apply {
                if (previousCronet == null) remove(PreferKey.cronet) else putBoolean(PreferKey.cronet, previousCronet)
            }.commit()
        }
    }

    private fun micros(start: Long?, end: Long?): Long? =
        if (start != null && end != null) (end - start) / 1_000 else null

    private fun captureHeicFrame(web: WebView, output: File): Long {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val visualStateReady = CountDownLatch(1)
        scenario!!.onActivity {
            web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    visualStateReady.countDown()
                }
            })
        }
        assertTrue("The image DOM state must reach the compositor", visualStateReady.await(5, TimeUnit.SECONDS))
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (true) {
            val bounds = Rect()
            scenario!!.onActivity {
                val xy = IntArray(2)
                web.getLocationOnScreen(xy)
                bounds.set(xy[0], xy[1], xy[0] + web.width, xy[1] + web.height)
            }
            val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            val capturedAt = SystemClock.elapsedRealtimeNanos()
            try {
                if (hasHeicStripes(frame, bounds)) {
                    output.outputStream().use { assertTrue(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    return capturedAt
                }
                if (SystemClock.uptimeMillis() >= deadline) {
                    val missing = output.resolveSibling("${output.nameWithoutExtension}-missing.png")
                    missing.outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    throw AssertionError("HEIC stripes not visible in $bounds")
                }
            } finally {
                frame.recycle()
            }
            SystemClock.sleep(50)
        }
    }

    private fun hasHeicStripes(frame: Bitmap, bounds: Rect): Boolean =
        bounds.intersect(0, 0, frame.width, frame.height) &&
            (bounds.top until bounds.bottom step 8).any { y ->
                fun pixel(part: Int) = frame.getPixel(bounds.left + bounds.width() * part / 6, y)
                val red = pixel(1)
                val green = pixel(3)
                val blue = pixel(5)
                Color.red(red) - Color.blue(red) > 60 &&
                    Color.green(green) - Color.red(green) > 60 &&
                    Color.blue(blue) - Color.green(blue) > 60
            }

    @Test
    fun repeatedCustomCallbacksFetchOneDynamicPageAndCanReopen() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val duplicate = CountDownLatch(1)
        val requests = AtomicInteger()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val number = requests.incrementAndGet()
                if (number == 1) entered.countDown() else duplicate.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                return newFixedLengthResponse(Response.Status.OK, "text/html",
                    "<html><head><title>Request $number</title></head><body>Dynamic page $number</body></html>")
                    .apply { addHeader("Cache-Control", "no-store") }
            }
        }
        val preferences = InstrumentationRegistry.getInstrumentation().targetContext.defaultSharedPreferences
        val previousCronet = preferences.all[PreferKey.cronet] as Boolean?
        val book = Book(bookUrl = "${source.bookSourceUrl}/book", name = "Custom callback fixture")
        lateinit var manager: FragmentManager
        scenario!!.onActivity { manager = it.supportFragmentManager }
        server.start()
        try {
            preferences.edit().putBoolean(PreferKey.cronet, false).commit()
            source.eventListener = true
            source.getContentRule().callBackJs = """
                var html = java.ajax('http://127.0.0.1:${server.listeningPort}/page');
                java.showBrowser('${source.bookSourceUrl}/dialog', html);
                true;
            """.trimIndent()
            scenario!!.onActivity { activity ->
                repeat(2) {
                    SourceCallBack.callBackBtn(activity, SourceCallBack.CLICK_CUSTOM_BUTTON, source, book, null)
                }
            }
            assertTrue("The real source callback must reach HTTP", entered.await(5, TimeUnit.SECONDS))
            assertFalse("A second click must not launch another pending callback",
                duplicate.await(700, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue("The first callback must show its browser", awaitCondition {
                visibleDialogs(manager) == 1
            })
            assertEquals(1, requests.get())
            scenario!!.onActivity { activity ->
                val dialog = activity.supportFragmentManager.fragments.filterIsInstance<BottomWebViewDialog>()
                    .single { it.dialog?.isShowing == true }
                assertTrue(dialog.arguments?.getString("html").orEmpty().contains("Dynamic page 1"))
                dialog.dismiss()
            }
            // The UI handoff must finish before a new user interaction starts another callback.
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario!!.onActivity { activity ->
                SourceCallBack.callBackBtn(activity, SourceCallBack.CLICK_CUSTOM_BUTTON, source, book, null)
            }
            assertTrue("Dismissal must allow another fetch", duplicate.await(5, TimeUnit.SECONDS))
            assertTrue("Reopening must display the newly generated HTML", awaitCondition {
                manager.fragments.filterIsInstance<BottomWebViewDialog>()
                    .singleOrNull { it.dialog?.isShowing == true }?.arguments?.getString("html")
                    ?.contains("Dynamic page 2") == true
            })
            assertEquals(2, requests.get())
            assertTrue("The reopened dynamic page must finish rendering", awaitCondition {
                val dialog = manager.fragments.filterIsInstance<BottomWebViewDialog>()
                    .single { it.dialog?.isShowing == true }
                val web = (dialog.requireView().findViewById<View>(io.legado.app.R.id.web_view_container)
                    as android.view.ViewGroup).getChildAt(0) as WebView
                web.title == "Request 2" && web.progress == 100
            })
            // A collapsed sheet extends below its parent; check its visible resting state.
            awaitGeometry {
                it.state == BottomSheetBehavior.STATE_COLLAPSED &&
                        it.height > 0 && it.top in 0 until it.parentHeight
            }
            val drawn = CountDownLatch(1)
            val visibleWeb = Rect()
            scenario!!.onActivity {
                val dialog = manager.fragments.filterIsInstance<BottomWebViewDialog>()
                    .single { it.dialog?.isShowing == true }
                val web = (dialog.requireView().findViewById<View>(io.legado.app.R.id.web_view_container)
                    as android.view.ViewGroup).getChildAt(0) as WebView
                assertTrue("The reopened WebView must occupy visible screen space",
                    web.isShown && web.getGlobalVisibleRect(visibleWeb) &&
                            visibleWeb.width() > 0 && visibleWeb.height() > 0)
                web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        web.postOnAnimation { web.postOnAnimation { drawn.countDown() } }
                    }
                })
            }
            assertTrue("The dynamic page must reach the compositor before capture",
                drawn.await(5, TimeUnit.SECONDS))
            // WebView's visual-state callback can precede the window's compositor frame.
            // Require actual white page pixels and dark text in the visible first lines.
            val deadline = SystemClock.uptimeMillis() + 5000
            var visiblePage = false
            do {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    var white = 0
                    var ink = 0
                    var samples = 0
                    for (y in visibleWeb.top.coerceAtLeast(0) until minOf(visibleWeb.top + 64, bitmap.height)) {
                        for (x in visibleWeb.left.coerceAtLeast(0) until minOf(visibleWeb.right, bitmap.width)) {
                            val pixel = bitmap.getPixel(x, y) and 0x00ffffff
                            if (pixel == 0x00ffffff) white++
                            if (pixel == 0) ink++
                            samples++
                        }
                    }
                    visiblePage = white > samples / 2 && ink > 12
                    File(instrumentation.targetContext.getExternalFilesDir("ui-regression"),
                        "custom-button-dynamic-reopened.png").outputStream().use {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
                if (!visiblePage) SystemClock.sleep(50)
            } while (!visiblePage && SystemClock.uptimeMillis() < deadline)
            assertTrue("The actual screenshot must show the reopened page and its text", visiblePage)
            // The first reopened callback has finished: a cached/fast second click must
            // still be owned by the visible dialog, even when its HTML would change.
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario!!.onActivity { activity ->
                SourceCallBack.callBackBtn(activity, SourceCallBack.CLICK_CUSTOM_BUTTON, source, book, null)
            }
            assertFalse("A completed callback must not allow a duplicate while its browser is open",
                awaitCondition(700) { requests.get() > 2 })
            assertEquals(1, visibleDialogs(manager))

            scenario!!.recreate()
            scenario!!.onActivity { manager = it.supportFragmentManager }
            assertTrue("The browser must survive host recreation", awaitCondition {
                visibleDialogs(manager) == 1
            })
            scenario!!.onActivity { activity ->
                SourceCallBack.callBackBtn(activity, SourceCallBack.CLICK_CUSTOM_BUTTON, source, book, null)
            }
            assertFalse("Restoring a browser must retain its custom-button ownership",
                awaitCondition(700) { requests.get() > 2 })

            scenario!!.onActivity { activity ->
                manager.fragments.filterIsInstance<BottomWebViewDialog>()
                    .single { it.dialog?.isShowing == true }.dismiss()
                SourceCallBack.callBackBtn(activity, SourceCallBack.CLICK_CUSTOM_BUTTON, source, book, null)
            }
            assertTrue("Dismissal must immediately permit a fresh callback", awaitCondition {
                manager.fragments.filterIsInstance<BottomWebViewDialog>()
                    .singleOrNull { it.dialog?.isShowing == true }?.arguments?.getString("html")
                    ?.contains("Dynamic page 3") == true
            })
            assertEquals(3, requests.get())
            scenario!!.onActivity { activity ->
                SourceCallBack.callBackBtn(activity, SourceCallBack.CLICK_CUSTOM_BUTTON,
                    source, book.copy(bookUrl = book.bookUrl + "/other"), null)
            }
            assertTrue("Another book's callback must remain independent", awaitCondition {
                visibleDialogs(manager) == 2
            })
            assertEquals(4, requests.get())
        } finally {
            release.countDown()
            server.stop()
            preferences.edit().apply {
                if (previousCronet == null) remove(PreferKey.cronet) else putBoolean(PreferKey.cronet, previousCronet)
            }.commit()
        }
    }

    @Test
    fun repeatedRequestsDoNotStackAndDismissAllowsImmediateReopen() {
        scenario!!.onActivity { activity ->
            val manager = activity.supportFragmentManager
            val first = newDialog()
            first.show(manager, "first")
            newDialog("other").show(manager, "other")
            newDialog().show(manager, "duplicate-with-different-tag")
            assertEquals(2, visibleDialogs(manager))

            first.dismiss()
            val reopened = newDialog()
            reopened.show(manager, "reopened")
            assertFalse(first.dialog?.isShowing == true)
            assertTrue(reopened.dialog?.isShowing == true)
            assertEquals(2, visibleDialogs(manager))
        }
    }

    @Test
    fun queuedBackgroundRequestsOpenOnlyOneWindow() {
        lateinit var manager: FragmentManager
        scenario!!.onActivity { manager = it.supportFragmentManager }
        val workers = List(3) {
            thread { newDialog().show(manager, "background") }
        }
        workers.forEach { it.join() }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        scenario!!.onActivity {
            assertEquals(1, visibleDialogs(manager))
        }
    }

    @Test
    fun stoppedAndDestroyedHostsRejectNewWindows() {
        lateinit var manager: FragmentManager
        scenario!!.moveToState(Lifecycle.State.CREATED).onActivity {
            manager = it.supportFragmentManager
            assertTrue(manager.isStateSaved)
            newDialog().show(manager, "stopped")
            assertEquals(0, visibleDialogs(manager))
        }
        scenario!!.close()
        scenario = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertTrue(manager.isDestroyed)
            newDialog().show(manager, "destroyed")
            assertEquals(0, visibleDialogs(manager))
        }
    }

    @Test
    fun bottomSheetWindowAlignsToBottom() {
        scenario!!.onActivity { activity ->
            val dialog = newDialog(config = """{"state":3}""")
            dialog.show(activity.supportFragmentManager, "bottom-alignment")
        }
        awaitGeometry { it.height > 0 && it.state == BottomSheetBehavior.STATE_EXPANDED }
        scenario!!.onActivity {
            val dialog = it.supportFragmentManager.fragments
                .filterIsInstance<BottomWebViewDialog>()
                .single { fragment -> fragment.dialog?.isShowing == true }
            val window = checkNotNull(dialog.dialog?.window)
            val sheet = checkNotNull(dialog.dialog?.findViewById<View>(MaterialR.id.design_bottom_sheet))
            assertTrue(abs(window.decorView.height - sheet.bottom) <= 2)

            dialog.upConfig("{\"dialogHeight\":240}")
            dialog.upConfig("{\"dialogHeight\":480}")
        }
        awaitGeometry { it.height == 480 && it.state == BottomSheetBehavior.STATE_EXPANDED }
        scenario!!.onActivity {
            val dialog = it.supportFragmentManager.fragments
                .filterIsInstance<BottomWebViewDialog>()
                .single { fragment -> fragment.dialog?.isShowing == true }
            val window = checkNotNull(dialog.dialog?.window)
            val sheet = checkNotNull(dialog.dialog?.findViewById<View>(MaterialR.id.design_bottom_sheet))
            assertTrue(abs(window.decorView.height - sheet.bottom) <= 2)
        }
    }

    @Test
    fun configuredHeightsStayAnchoredToBottom() {
        scenario!!.onActivity { activity ->
            newDialog(config = """{"state":3}""")
                .show(activity.supportFragmentManager, "configured-height")
        }

        val initial = awaitGeometry { it.height > 0 && it.state == BottomSheetBehavior.STATE_EXPANDED }
        applyConfig("{\"dialogHeight\":480}")
        val short = awaitGeometry { it.height == 480 }
        applyConfig("{\"dialogHeight\":560}")
        val tall = awaitGeometry { it.height > short.height && it.state == BottomSheetBehavior.STATE_EXPANDED }

        assertTrue(initial.toString(), abs(initial.bottomGap) <= 2)
        assertTrue(short.toString(), abs(short.bottomGap) <= 2)
        assertTrue(tall.toString(), abs(tall.bottomGap) <= 2)
        assertTrue(tall.top < short.top)
    }

    @Test
    fun percentageHeightWithoutFitToContentsStaysAtBottom() {
        scenario!!.onActivity { activity ->
            // Relevant configuration from the source attached to issue #1135.
            newDialog(config = """{"heightPercentage":0.75,"setFitToContents":false,
                "isGestureInsetBottomIgnored":true,"isHideable":true}""")
                .show(activity.supportFragmentManager, "source-height")
        }
        val initial = awaitGeometry {
            !it.fitToContents && it.state == BottomSheetBehavior.STATE_EXPANDED &&
                it.height > 0 && it.height < it.parentHeight
        }
        assertTrue(initial.toString(), abs(initial.bottomGap) <= 2)
        screenshot("paragraph-sheet-75-percent")

        applyConfig("""{"heightPercentage":0.5,"setFitToContents":false}""")
        val resized = awaitGeometry { !it.fitToContents && it.height < initial.height }
        assertTrue(resized.toString(), abs(resized.bottomGap) <= 2)
        assertTrue(resized.toString(), resized.top > initial.top)

        applyConfig("""{"heightPercentage":0.25,"setFitToContents":false}""")
        val quarter = awaitGeometry { it.height < resized.height }
        assertTrue(quarter.toString(), abs(quarter.bottomGap) <= 2)
        applyConfig("""{"state":6}""")
        val half = awaitGeometry { it.state == BottomSheetBehavior.STATE_HALF_EXPANDED }
        assertTrue(half.toString(), abs(half.bottomGap) <= 2)
        screenshot("paragraph-sheet-25-percent")

        applyConfig("""{"dialogHeight":-1,"setFitToContents":false}""")
        applyConfig("""{"state":3}""")
        val full = awaitGeometry {
            it.height == it.parentHeight && it.state == BottomSheetBehavior.STATE_EXPANDED
        }
        assertTrue(full.toString(), abs(full.top) <= 2 && abs(full.bottomGap) <= 2)
    }

    @Test
    fun measuredHeightAndFitModeChangesStayAtBottom() {
        scenario!!.onActivity { activity ->
            newDialog(config = """{"dialogHeight":480,"maxHeight":240,"setFitToContents":false}""")
                .show(activity.supportFragmentManager, "maximum-height")
        }
        val limited = awaitGeometry {
            it.height == 240 && !it.fitToContents &&
                it.state == BottomSheetBehavior.STATE_EXPANDED && abs(it.bottomGap) <= 2
        }
        assertTrue(limited.toString(), abs(limited.bottomGap) <= 2)

        applyConfig("""{"setFitToContents":true}""")
        val fitted = awaitGeometry { it.fitToContents && it.state == BottomSheetBehavior.STATE_EXPANDED }
        assertTrue(fitted.toString(), abs(fitted.bottomGap) <= 2)
        applyConfig("""{"setFitToContents":false}""")
        val unfitted = awaitGeometry {
            !it.fitToContents && it.state == BottomSheetBehavior.STATE_EXPANDED &&
                abs(it.bottomGap) <= 2
        }
        assertTrue(unfitted.toString(), abs(unfitted.bottomGap) <= 2)
    }

    @Test
    fun explicitOffsetSurvivesSparseUpdatesAndFullScreen() {
        lateinit var browser: BottomWebViewDialog
        lateinit var chrome: BottomWebViewDialog.CustomWebChromeClient
        scenario!!.onActivity { activity ->
            browser = newDialog(config = """{"dialogHeight":480,"setFitToContents":false,
                "setExpandedOffset":160}""")
            browser.show(activity.supportFragmentManager, "explicit-offset")
            chrome = browser.CustomWebChromeClient()
        }
        val initial = awaitGeometry { it.height == 480 && !it.fitToContents }
        assertEquals(initial.toString(), 160, initial.top)
        applyConfig("""{"maxHeight":240}""")
        val limited = awaitGeometry { it.height == 240 }
        assertEquals(limited.toString(), 160, limited.top)

        scenario!!.onActivity { activity ->
            chrome.onShowCustomView(View(activity), object : WebChromeClient.CustomViewCallback {
                override fun onCustomViewHidden() = Unit
            })
        }
        val full = awaitGeometry { it.height == it.parentHeight }
        assertTrue(full.toString(), abs(full.top) <= 2 && abs(full.bottomGap) <= 2)
        scenario!!.onActivity { chrome.onHideCustomView() }
        val restored = awaitGeometry { it.height == 240 }
        assertEquals(restored.toString(), 160, restored.top)
    }

    @Test
    fun fullScreenDefersHeightUpdatesAndRestoresBottomAnchor() {
        lateinit var chrome: BottomWebViewDialog.CustomWebChromeClient
        scenario!!.onActivity { activity ->
            val browser = newDialog(config = """{"heightPercentage":0.75,"setFitToContents":false}""")
            browser.show(activity.supportFragmentManager, "full-screen-height")
            chrome = browser.CustomWebChromeClient()
        }
        val initial = awaitGeometry { !it.fitToContents && it.height in 1 until it.parentHeight }
        scenario!!.onActivity { activity ->
            chrome.onShowCustomView(View(activity), object : WebChromeClient.CustomViewCallback {
                override fun onCustomViewHidden() = Unit
            })
        }
        val full = awaitGeometry { it.height == it.parentHeight }
        assertTrue(full.toString(), abs(full.top) <= 2 && abs(full.bottomGap) <= 2)
        applyConfig("""{"heightPercentage":0.5,"setFitToContents":false}""")
        assertEquals(full.height, sheetGeometry().height)
        scenario!!.onActivity { chrome.onHideCustomView() }
        val restored = awaitGeometry { it.height < initial.height && !it.fitToContents }
        assertTrue(restored.toString(), abs(restored.bottomGap) <= 2)
        screenshot("paragraph-sheet-after-full-screen")
    }

    @Test
    fun attachedSourcesSwipeDownAfterReusingTheSameWebView() {
        // Only the dialog options from #1135 comment 5578580309 are needed;
        // local HTML keeps the native gesture and pool regression independent of login/network.
        val source1Config = """{"expandedCornersRadius":15,"backgroundDimAmount":0.7,
            "heightPercentage":0.9}"""
        val source2Config = """{"expandedCornersRadius":20,"dismissOnTouchOutside":true,
            "isDraggable":true,"shouldDimBackground":true,"backgroundDimAmount":0.5,
            "hardwareAccelerated":true,"isNestedScrollingEnabled":true,
            "isGestureInsetBottomIgnored":true,"setFitToContents":false,
            "heightPercentage":0.85,"isHideable":true}"""
        val secondSource = source.copy(bookSourceUrl = source.bookSourceUrl + "/second")
        appDb.bookSourceDao.insert(secondSource)
        val failures = mutableListOf<String>()
        var previous: PooledWebView? = null
        try {
            for ((index, entry) in listOf(source to source1Config, secondSource to source2Config,
                source to source1Config).withIndex()) {
                val label = "source-${if (index == 1) 2 else 1}-step-${index + 1}"
                lateinit var browser: BottomWebViewDialog
                lateinit var pooled: PooledWebView
                scenario!!.onActivity { activity ->
                    browser = BottomWebViewDialog(entry.first.bookSourceUrl, 0,
                        "${entry.first.bookSourceUrl}/$label",
                        """<html><head><meta name="viewport" content="width=device-width,initial-scale=1">
                            <title>$label</title></head><body style="margin:0;background:#dbeafe">
                            <h2>$label</h2><p>Swipe down from this comment page to close it.</p>
                            </body></html>""", config = entry.second)
                    browser.show(activity.supportFragmentManager, label)
                    val field = BottomWebViewDialog::class.java.getDeclaredField("pooledWebView")
                    field.isAccessible = true
                    pooled = field.get(browser) as PooledWebView
                    previous?.let { assertSame("The regression must reuse one WebView", it, pooled) }
                }
                previous = pooled
                val geometry = awaitGeometry {
                    it.state == BottomSheetBehavior.STATE_EXPANDED && it.height > 0 &&
                        abs(it.bottomGap) <= 2
                }
                assertTrue("$label lost its bottom anchor: $geometry", abs(geometry.bottomGap) <= 2)
                assertTrue("The local comment page did not finish loading", awaitCondition {
                    pooled.realWebView.title == label && pooled.realWebView.progress == 100 &&
                        pooled.realWebView.width > 0 && !pooled.realWebView.canScrollVertically(-1)
                })
                screenshot("paragraph-$label-before-swipe")
                onView(isAssignableFrom(WebView::class.java)).inRoot(isDialog()).perform(
                    GeneralSwipeAction(Swipe.FAST, { swipePoint(it, 0.15f) },
                        { swipePoint(it, 0.90f) }, Press.FINGER))
                if (!awaitCondition(timeoutMs = 3_000) { browser.dialog?.isShowing != true }) {
                    failures += "$label did not dismiss: ${sheetGeometry()}, " +
                        "nestedScrolling=${pooled.realWebView.isNestedScrollingEnabled}"
                    screenshot("paragraph-$label-blocked")
                    // Clean up a failed stage so the source 1 -> source 2 -> source 1 sequence
                    // still records whether the same recycled view contaminates the next source.
                    scenario!!.onActivity { browser.dismiss() }
                }
                assertTrue("WebView was not returned to the pool after $label",
                    awaitCondition { !pooled.isInUse })
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally {
            scenario!!.onActivity {
                previous?.realWebView?.isNestedScrollingEnabled = false
            }
            appDb.bookSourceDao.delete(secondSource.bookSourceUrl)
        }
    }

    private fun backHistoryServer() = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response = newFixedLengthResponse(
            Response.Status.OK, "text/html",
            "<html><head><title>Second</title></head><body>${session.uri}</body></html>"
        )
    }

    // Pause midway through a real dialog preview so the WebView can change its back target.
    private fun OnBackPressedDispatcher.startPreview() {
        dispatchOnBackStarted(BackEventCompat(0f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        dispatchOnBackProgressed(BackEventCompat(240f, 300f, .75f, BackEventCompat.EDGE_LEFT))
    }

    @Test
    @SdkSuppress(minSdkVersion = 34)
    fun predictiveBackRechecksFullscreenHistoryAndHideabilityBeforeDismissal() {
        val server = backHistoryServer()
        try {
            server.start()
            val firstUrl = "http://127.0.0.1:${server.listeningPort}/preview"
            val browser = BottomWebViewDialog(source.bookSourceUrl, 0, firstUrl,
                "<html><head><title>First</title></head><body>First</body></html>",
                config = """{"heightPercentage":0.6,"isHideable":true}""")
            lateinit var sheet: View
            lateinit var web: WebView
            lateinit var back: OnBackPressedDispatcher
            scenario!!.onActivity { activity ->
                browser.show(activity.supportFragmentManager, "preview")
                val dialog = browser.requireDialog() as BottomSheetDialog
                back = dialog.onBackPressedDispatcher
                sheet = checkNotNull(dialog.findViewById<View>(MaterialR.id.design_bottom_sheet))
                val container = checkNotNull(browser.requireView().findViewById<android.view.ViewGroup>(
                    io.legado.app.R.id.web_view_container))
                web = container.getChildAt(0) as WebView
            }
            assertTrue(awaitCondition {
                web.url == firstUrl && web.title == "First" && web.progress == 100 &&
                    web.copyBackForwardList().size == 1 && sheet.hasWindowFocus() &&
                    sheet.height > 0 && sheet.width > 0
            })
            fun preview() = scenario!!.onActivity {
                back.startPreview()
                assertTrue("The actual sheet must shrink", sheet.scaleX < 1f && sheet.scaleY < 1f)
            }
            fun restored() = browser.dialog?.isShowing == true &&
                sheet.scaleX == 1f && sheet.scaleY == 1f
            fun capture(name: String) {
                val frame = CountDownLatch(1)
                scenario!!.onActivity {
                    sheet.postOnAnimation { sheet.postOnAnimation { frame.countDown() } }
                }
                assertTrue(frame.await(5, TimeUnit.SECONDS))
                screenshot(name)
            }
            preview()
            capture("paragraph-back-preview")
            scenario!!.onActivity { back.dispatchOnBackCancelled() }
            assertTrue("Cancelling must restore the sheet", awaitCondition { restored() })
            capture("paragraph-back-preview-cancelled")

            preview()
            var hidden = false
            scenario!!.onActivity { activity ->
                val chrome = browser.CustomWebChromeClient()
                chrome.onShowCustomView(View(activity), object : WebChromeClient.CustomViewCallback {
                    override fun onCustomViewHidden() {
                        hidden = true
                        chrome.onHideCustomView()
                    }
                })
                back.onBackPressed()
            }
            assertTrue("New fullscreen content takes priority", awaitCondition { hidden && restored() })

            preview()
            scenario!!.onActivity { web.loadUrl("$firstUrl/second") }
            assertTrue(awaitCondition { web.canGoBack() && web.title == "Second" && web.progress == 100 })
            scenario!!.onActivity { back.onBackPressed() }
            assertTrue("New history takes priority", awaitCondition {
                restored() && !web.canGoBack() && web.url == firstUrl && web.title == "First"
            })

            preview()
            applyConfig("""{"isHideable":false}""")
            scenario!!.onActivity {
                assertFalse(BottomSheetBehavior.from(sheet).isHideable)
                back.onBackPressed()
            }
            assertTrue("Back still dismisses after hiding is disabled",
                awaitCondition { browser.dialog?.isShowing != true })
        } finally {
            server.stop()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun edgeBackExitsFullscreenThenHistoryThenOnlyTheTopBrowser() {
        val overlay = shell("cmd overlay list --user current").lineSequence()
            .map(String::trim).first { it.startsWith("[x] com.android.internal.systemui.navbar.") }
            .removePrefix("[x] ")
        val server = backHistoryServer()
        try {
            server.start()
            writeBackEvidence("paragraph-back-system-before-setup", systemBackState())
            shell("cmd overlay enable-exclusive --user current --category com.android.internal.systemui.navbar.gestural")
            assertTrue("System gesture navigation must actually be enabled", awaitCondition {
                val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
                val mode = resources.getIdentifier("config_navBarInteractionMode", "integer", "android")
                mode != 0 && resources.getInteger(mode) == 2
            })
            awaitSystemBackGestures()
            for (outside in listOf(false, true)) {
                val firstUrl = "http://127.0.0.1:${server.listeningPort}/back-$outside"
                val secondUrl = "$firstUrl/second"
                lateinit var lower: BottomWebViewDialog
                lateinit var browser: BottomWebViewDialog
                lateinit var web: WebView
                scenario!!.onActivity { activity ->
                    lower = newDialog("lower-$outside", """{"heightPercentage":0.5,"isHideable":false}""")
                    lower.show(activity.supportFragmentManager, "lower")
                    browser = BottomWebViewDialog(source.bookSourceUrl, 0, firstUrl,
                        "<html><head><title>First</title></head><body>First</body></html>",
                        config = """{"heightPercentage":0.6,
                            "dismissOnTouchOutside":$outside,"isHideable":true}""")
                    browser.show(activity.supportFragmentManager, "back")
                    web = (browser.requireView().findViewById<View>(io.legado.app.R.id.web_view_container)
                        as android.view.ViewGroup).getChildAt(0) as WebView
                }
                assertTrue("Browser initial page must be ready", awaitCondition {
                    web.url == firstUrl && web.title == "First" &&
                        web.progress == 100 && web.copyBackForwardList().size == 1 &&
                        browser.dialog?.window?.decorView?.hasWindowFocus() == true
                })
                scenario!!.onActivity {
                    // Navigate to a second document instead of assuming pushState updates the
                    // virtual URL of the initial loadDataWithBaseURL entry on every WebView.
                    web.loadUrl(secondUrl)
                }
                var historyState = ""
                val historyReady = awaitCondition {
                    val history = web.copyBackForwardList()
                    historyState = "url=${web.url}, title=${web.title}, progress=${web.progress}, " +
                        "size=${history.size}, index=${history.currentIndex}"
                    web.canGoBack() && web.url == secondUrl && web.title == "Second" &&
                        web.progress == 100 && history.size == 2 && history.currentIndex == 1
                }
                assertTrue("The fixture must create real WebView history: $historyState", historyReady)
                var hidden = 0
                scenario!!.onActivity { activity ->
                    val chrome = browser.CustomWebChromeClient()
                    chrome.onShowCustomView(View(activity), object : WebChromeClient.CustomViewCallback {
                        override fun onCustomViewHidden() {
                            hidden++
                            chrome.onHideCustomView()
                        }
                    })
                }
                recordBackState("paragraph-back-before-fullscreen-$outside", browser, web, hidden)
                edgeBack(browser)
                val exitedFullscreen = awaitCondition {
                    hidden == 1 && browser.dialog?.isShowing == true && web.canGoBack()
                }
                val fullscreenState = recordBackState(
                    "paragraph-back-after-fullscreen-$outside", browser, web, hidden)
                assertTrue("Back must exit fullscreen without dismissing or navigating: $fullscreenState",
                    exitedFullscreen)
                screenshot("paragraph-back-fullscreen-$outside")
                edgeBack(browser)
                assertTrue("Back must consume the real web history before dismissing", awaitCondition {
                    browser.dialog?.isShowing == true && !web.canGoBack() &&
                        web.url == firstUrl && web.title == "First" &&
                        web.copyBackForwardList().currentIndex == 0
                })
                val historyDrawn = CountDownLatch(1)
                scenario!!.onActivity {
                    web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            web.postOnAnimation { web.postOnAnimation { historyDrawn.countDown() } }
                        }
                    })
                }
                assertTrue("The restored history page must reach the compositor before capture",
                    historyDrawn.await(5, TimeUnit.SECONDS))
                screenshot("paragraph-back-history-$outside")
                edgeBack(browser)
                assertTrue("Back must close only the top browser", awaitCondition {
                    browser.dialog?.isShowing != true && lower.dialog?.isShowing == true
                })
                scenario!!.onActivity {
                    assertFalse((lower.requireDialog() as BottomSheetDialog).behavior.isHideable)
                }
                edgeBack(lower)
                assertTrue("Back must dismiss a non-hideable sheet, not just collapse it",
                    awaitCondition { lower.dialog?.isShowing != true })
                scenario!!.onActivity {
                    assertFalse("A dialog back gesture must not finish the host", it.isFinishing)
                }
            }
        } finally {
            server.stop()
            shell("cmd overlay enable-exclusive --user current --category $overlay")
        }
    }

    @Test
    fun outsideTouchToggleDoesNotDisableKeyBackOrSwipeDismissal() {
        lateinit var browser: BottomWebViewDialog
        scenario!!.onActivity { activity ->
            browser = newDialog(config = """{"heightPercentage":0.5,
                "dismissOnTouchOutside":false,"isHideable":true}""")
            browser.show(activity.supportFragmentManager, "outside-off")
        }
        awaitGeometry { it.height > 0 && it.top > 0 && it.state == BottomSheetBehavior.STATE_EXPANDED }
        assertTrue(awaitCondition { browser.dialog?.window?.decorView?.hasWindowFocus() == true })
        tapOutside(browser)
        scenario!!.onActivity {
            assertTrue(browser.dialog?.isShowing == true)
            assertTrue("Outside-touch setting must not disable downward dismissal",
                BottomSheetBehavior.from(checkNotNull(browser.requireDialog()
                    .findViewById<View>(MaterialR.id.design_bottom_sheet))).isHideable)
        }
        pressBack()
        assertTrue("Hardware back must close even when outside touch is disabled",
            awaitCondition { browser.dialog?.isShowing != true })
        scenario!!.onActivity { activity ->
            browser = newDialog(config = """{"heightPercentage":0.5,
                "dismissOnTouchOutside":false,"isHideable":true}""")
            browser.show(activity.supportFragmentManager, "outside-off-swipe")
        }
        awaitGeometry { it.height > 0 && it.top > 0 && it.state == BottomSheetBehavior.STATE_EXPANDED }
        assertTrue(awaitCondition { browser.dialog?.window?.decorView?.hasWindowFocus() == true })
        onView(isAssignableFrom(WebView::class.java)).inRoot(isDialog()).perform(
            GeneralSwipeAction(Swipe.FAST, { swipePoint(it, 0.15f) },
                { swipePoint(it, 0.90f) }, Press.FINGER))
        assertTrue("Outside-touch setting must preserve real downward swipe dismissal",
            awaitCondition { browser.dialog?.isShowing != true })
        scenario!!.onActivity { activity ->
            browser = newDialog(config = """{"heightPercentage":0.5,"dismissOnTouchOutside":false}""")
            browser.show(activity.supportFragmentManager, "outside-toggle")
        }
        awaitGeometry { it.height > 0 && it.top > 0 && it.state == BottomSheetBehavior.STATE_EXPANDED }
        assertTrue(awaitCondition { browser.dialog?.window?.decorView?.hasWindowFocus() == true })
        // Initial config is parsed on IO; toggle only after its geometry has been applied.
        scenario!!.onActivity { browser.upConfig("""{"dismissOnTouchOutside":true}""") }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        screenshot("paragraph-outside-toggle-before")
        tapOutside(browser)
        val dismissed = awaitCondition { browser.dialog?.isShowing != true }
        screenshot("paragraph-outside-toggle-after")
        assertTrue("Enabling outside touch must still dismiss the browser",
            dismissed)
        scenario!!.onActivity { assertFalse(it.isFinishing) }
    }

    private fun edgeBack(browser: BottomWebViewDialog) {
        var width = 0
        var y = 0
        assertTrue(awaitCondition { browser.dialog?.window?.decorView?.hasWindowFocus() == true })
        scenario!!.onActivity {
            val decor = browser.requireDialog().window!!.decorView
            width = decor.width
            y = decor.height * 2 / 3
        }
        // Inject a touchscreen gesture from the system edge, never a KEYCODE_BACK surrogate.
        shell("input touchscreen swipe 1 $y ${width * 3 / 4} $y 350")
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun systemBackState(): String =
        "qemu.hw.mainkeys=${shell("getprop qemu.hw.mainkeys").trim()}\n" +
        "user_setup_complete=${shell("settings --user current get secure user_setup_complete").trim()}\n" +
        shell("dumpsys activity service com.android.systemui/.SystemUIService dumpables")

    private fun awaitSystemBackGestures() {
        val deadline = SystemClock.uptimeMillis() + 10_000
        var state: String
        do {
            state = systemBackState()
            val ready = state.split("EdgeBackGestureHandler:").drop(1).any { section ->
                val handler = section.lineSequence().take(12).joinToString("\n")
                handler.contains("mIsEnabled=true") && handler.contains("mIsAttached=true") &&
                    handler.contains("mIsBackGestureAllowed=true")
            }
            if (ready) {
                writeBackEvidence("paragraph-back-system-ready", state)
                return
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        writeBackEvidence("paragraph-back-system-not-ready", state)
        throw AssertionError("SystemUI must enable and allow actual edge back gestures; see system-not-ready.txt")
    }

    private fun recordBackState(name: String, browser: BottomWebViewDialog, web: WebView,
                                hidden: Int): String {
        var state = ""
        scenario!!.onActivity { activity ->
            val history = web.copyBackForwardList()
            val sheet = browser.dialog?.findViewById<View>(MaterialR.id.design_bottom_sheet)
            state = "hidden=$hidden, showing=${browser.dialog?.isShowing}, " +
                "focus=${browser.dialog?.window?.decorView?.hasWindowFocus()}, " +
                "fullscreenChildren=${(browser.view?.findViewById<View>(io.legado.app.R.id.custom_web_view)
                    as? android.view.ViewGroup)?.childCount}, " +
                "url=${web.url}, canGoBack=${web.canGoBack()}, index=${history.currentIndex}, " +
                "sheetState=${sheet?.let { BottomSheetBehavior.from(it).state }}, " +
                "hostFinishing=${activity.isFinishing}"
        }
        writeBackEvidence(name, "$state\n\n${systemBackState()}\n\n${shell("dumpsys window windows")}")
        screenshot(name)
        return state
    }

    private fun writeBackEvidence(name: String, state: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.getExternalFilesDir("ui-regression"), "$name.txt").writeText(state)
    }

    private fun tapOutside(browser: BottomWebViewDialog) {
        var x = 0
        var y = 0
        scenario!!.onActivity {
            val sheet = checkNotNull(browser.requireDialog().findViewById<View>(MaterialR.id.design_bottom_sheet))
            val location = IntArray(2)
            sheet.getLocationOnScreen(location)
            x = sheet.width / 2
            y = location[1] / 2
            assertTrue("The fixture needs an exposed outside-touch area", y > 0)
        }
        shell("input touchscreen tap $x $y")
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
            FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
        }

    private fun swipePoint(view: View, heightFraction: Float): FloatArray {
        val visible = Rect()
        assertTrue(view.getGlobalVisibleRect(visible))
        return floatArrayOf(visible.exactCenterX(), visible.top + visible.height() * heightFraction)
    }

    private fun awaitCondition(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            var matched = false
            scenario!!.onActivity { matched = condition() }
            if (matched) return true
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }

    private fun newDialog(page: String = "comments", config: String? = null) = BottomWebViewDialog(
        source.bookSourceUrl,
        0,
        "${source.bookSourceUrl}/$page",
        "<html><body>$page</body></html>",
        config = config,
    )

    private fun applyConfig(config: String) {
        scenario!!.onActivity { activity ->
            activity.supportFragmentManager.fragments
                .filterIsInstance<BottomWebViewDialog>()
                .single { it.dialog?.isShowing == true }
                .upConfig(config)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun sheetGeometry(): SheetGeometry {
        var geometry: SheetGeometry? = null
        scenario!!.onActivity { activity ->
            val dialog = activity.supportFragmentManager.fragments
                .filterIsInstance<BottomWebViewDialog>()
                .single { it.dialog?.isShowing == true }
            val sheet = checkNotNull(dialog.dialog?.findViewById<View>(MaterialR.id.design_bottom_sheet))
            val parent = sheet.parent as View
            val behavior = BottomSheetBehavior.from(sheet)
            geometry = SheetGeometry(
                top = sheet.top,
                bottomGap = parent.height - sheet.bottom,
                height = sheet.height,
                parentHeight = parent.height,
                fitToContents = behavior.isFitToContents,
                state = behavior.state,
            )
        }
        return checkNotNull(geometry)
    }

    private fun awaitGeometry(condition: (SheetGeometry) -> Boolean): SheetGeometry {
        val deadline = SystemClock.uptimeMillis() + 5000
        var geometry: SheetGeometry
        do {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            geometry = sheetGeometry()
            if (condition(geometry)) return geometry
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Sheet did not reach the expected geometry: $geometry")
    }

    private data class SheetGeometry(
        val top: Int,
        val bottomGap: Int,
        val height: Int,
        val parentHeight: Int,
        val fitToContents: Boolean,
        val state: Int,
    )

    private fun screenshot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir("ui-regression"), "$name.png")
                .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun visibleDialogs(manager: FragmentManager) = manager.fragments.count {
        it is BottomWebViewDialog && it.dialog?.isShowing == true
    }
}
