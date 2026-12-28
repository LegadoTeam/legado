package io.legado.app.ui.about

import android.app.Activity
import android.app.DownloadManager
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.help.update.AppUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class UpdateDialogUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))

    private fun ActivityScenario<AboutActivity>.show(info: AppUpdate.UpdateInfo): UpdateDialog {
        val dialog = UpdateDialog(info)
        onActivity { activity ->
            val manager = activity.supportFragmentManager
            manager.executePendingTransactions()
            val about = checkNotNull(manager.findFragmentByTag("aboutFragment"))
            dialog.showNow(about.childFragmentManager, "update")
            val expected = mutableMapOf(R.id.menu_open_in_browser to activity.getString(R.string.open_in_browser))
            if (!info.isBeta) {
                expected[R.id.menu_download_backup] = activity.getString(R.string.download_from_github)
                expected[R.id.menu_download_mirror] = "GIGU CDN"
                expected[R.id.menu_download_alternate_mirror] = "CGU CDN"
                expected[R.id.menu_ignore_version] = activity.getString(R.string.ignore_this_version)
            }
            assertEquals(expected, dialog.binding.toolBar.menu.children.filter { it.isVisible }
                .associate { it.itemId to it.title.toString() })
        }
        onView(withId(R.id.btn_beta_update)).inRoot(isDialog()).check(matches(withText(R.string.beta_update_now)))
        return dialog
    }

    @Test fun betaOnlyOffersBrowserInOverflow() {
        ActivityScenario.launch(AboutActivity::class.java).use { scenario ->
            scenario.show(AppUpdate.UpdateInfo("beta", "Notes", "https://example.invalid/beta.apk",
                "beta.apk", isBeta = true))
            onView(withId(R.id.btn_beta_cancel)).inRoot(isDialog()).perform(click())
        }
    }

    @Test fun updateNowTriesThreeRoutesInOrderButManualDownloadsNeverSwitch() {
        val token = UUID.randomUUID().toString()
        val requests = CopyOnWriteArrayList<String>()
        val apk = File(instrumentation.context.applicationInfo.sourceDir)
        val mime = "application/vnd.android.package-archive"
        val installs = CopyOnWriteArrayList<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW || intent.type != mime) return null
                installs.add(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                requests.add(session.uri)
                // A CDN can return an HTML error page with HTTP 200.
                if (session.uri.contains("/gigu/") && session.uri.endsWith("-default.apk")) {
                    return newFixedLengthResponse(Response.Status.OK, "text/html", "<p>error</p>")
                }
                if (session.uri.contains("/cgu/") && session.uri.endsWith("-default.apk")) {
                    return newFixedLengthResponse(Response.Status.OK, mime, apk.inputStream(), apk.length())
                }
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "missing")
            }
        }
        val pkg = context.packageName
        val power = checkNotNull(context.getSystemService(PowerManager::class.java))
        val exempt = power.isIgnoringBatteryOptimizations(pkg)
        server.start()
        instrumentation.addMonitor(monitor)
        val base = "http://127.0.0.1:${server.listeningPort}/$token/"
        try {
            if (Build.VERSION.SDK_INT >= 33) shell("pm grant $pkg android.permission.POST_NOTIFICATIONS")
            if (!exempt) shell("dumpsys deviceidle whitelist +$pkg")
            ActivityScenario.launch(AboutActivity::class.java).use { scenario ->
                val expected = mutableListOf<String>()
                fun download(label: String?, vararg routes: String) {
                    val name = "update-$token-${routes.first()}.apk"
                    val dialog = scenario.show(AppUpdate.UpdateInfo(
                        "3.29990101", "Notes", "${base}default/$name", name,
                        backupDownloadUrl = "${base}github/$name",
                        mirrorDownloadUrl = "${base}gigu/$name",
                        alternateMirrorDownloadUrl = "${base}cgu/$name",
                        size = apk.length()
                    ))
                    var popup: View? = null
                    if (label == null) {
                        onView(withId(R.id.btn_beta_update)).inRoot(isDialog()).perform(click())
                    } else {
                        onView(withContentDescription(androidx.appcompat.R.string.abc_action_menu_overflow_description))
                            .inRoot(isDialog()).perform(click())
                        val option = onView(withText(label)).inRoot(isPlatformPopup())
                        option.check { view, failure ->
                            if (failure != null) throw failure
                            popup = checkNotNull(view).rootView
                        }
                        if (label == "GIGU CDN") {
                            option.check(matches(withText(label)))
                            instrumentation.waitForIdleSync()
                            val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                            try {
                                val dir = context.getExternalFilesDir("ui-regression")
                                File(dir, "update-cdn.png").outputStream().use {
                                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                                }
                            } finally {
                                image.recycle()
                            }
                        }
                        option.perform(click())
                    }
                    scenario.onActivity { assertFalse(dialog.dialog?.isShowing == true) }
                    expected.addAll(routes.map { "/$token/$it/$name" })
                    // Wait for the final notification, not just the request reaching the server.
                    val deadline = SystemClock.elapsedRealtime() + 20_000
                    while (true) {
                        val result = notifications.activeNotifications.map { it.notification }
                            .firstOrNull { it.extras.getString("io.legado.app.download.file_name") == name &&
                                it.extras.getBoolean("io.legado.app.download.result") }
                        if (result != null) {
                            assertEquals(
                                "${base}${routes.last()}/$name",
                                result.extras.getString("io.legado.app.download.url")
                            )
                            val title = result.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
                            if (label == null) {
                                assertEquals(context.getString(R.string.download_success), title)
                                if (Build.VERSION.SDK_INT >= 31) check(result.contentIntent?.isActivity == true)
                                val id = result.extras.getLong("io.legado.app.download.id")
                                val manager = checkNotNull(context.getSystemService(DownloadManager::class.java))
                                assertEquals(manager.getUriForDownloadedFile(id), installs.single().data)
                            } else {
                                check("HTTP 404" in title) { title }
                            }
                            assertEquals(1, installs.size)
                            break
                        }
                        check(SystemClock.elapsedRealtime() < deadline) { "No result for $name, requests=$requests" }
                        SystemClock.sleep(100)
                    }
                    if (label != null) scenario.onActivity {
                        assertFalse(
                            "Update menu remained attached after $label",
                            checkNotNull(popup).isAttachedToWindow
                        )
                    }
                    assertEquals(expected, requests.toList())
                }
                download(null, "default", "gigu", "cgu")
                download("GIGU CDN", "gigu")
                download("CGU CDN", "cgu")
                download(context.getString(R.string.download_from_github), "github")
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            server.stop()
            if (!exempt) shell("dumpsys deviceidle whitelist -$pkg")
            notifications.activeNotifications.filter {
                it.notification.extras.getString("io.legado.app.download.url")?.startsWith(base) == true
            }.forEach { notifications.cancel(it.id) }
            val manager = checkNotNull(context.getSystemService(DownloadManager::class.java))
            val ids = mutableListOf<Long>()
            manager.query(DownloadManager.Query()).use { cursor ->
                val uri = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)
                val id = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                while (cursor.moveToNext()) {
                    if (cursor.getString(uri)?.startsWith(base) == true) ids.add(cursor.getLong(id))
                }
            }
            if (ids.isNotEmpty()) manager.remove(*ids.toLongArray())
        }
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }
}
