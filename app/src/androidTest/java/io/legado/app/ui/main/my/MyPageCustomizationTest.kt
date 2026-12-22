package io.legado.app.ui.main.my

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.SystemClock
import android.widget.TextView
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.AppConst.appInfo
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.storage.Restore
import io.legado.app.help.storage.writePreferenceSnapshot
import io.legado.app.lib.prefs.SwitchPreference
import io.legado.app.service.McpService
import io.legado.app.service.ServiceAutoStart
import io.legado.app.service.WebService
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.config.ConfigTag
import io.legado.app.ui.config.OtherConfigFragment
import io.legado.app.ui.main.MainActivity
import io.legado.app.ui.main.my.MyFragment.MyPreferenceFragment
import io.legado.app.utils.defaultSharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.anything
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MyPageCustomizationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext.applicationContext
    private val prefs = context.defaultSharedPreferences
    private val savedPrefs = prefs.all
    private val savedLocal = LocalConfig.all
    private var scenario: ActivityScenario<MainActivity>? = null
    private var moreActivity: ConfigActivity? = null
    private val defaults = setOf("check_update", "check_beta_update")

    @Before fun setUp() {
        prefs.edit().remove(PreferKey.myMoreItems)
            .putBoolean(PreferKey.autoRefresh, false).putBoolean(PreferKey.autoCheckNewBackup, false)
            .putBoolean("autoUpdateVariant", false).putString(PreferKey.defaultHomePage, "my").commit()
        LocalConfig.edit().putBoolean("privacyPolicyOk", true)
            .putLong("appVersionCode", appInfo.versionCode).putString("password", "").commit()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitMain { it.isResumed && it.findPreference<Preference>("autoTaskManage")?.isVisible == true }
    }

    @After fun cleanUp() {
        instrumentation.runOnMainSync { moreActivity?.finish() }
        scenario?.close()
        prefs.edit().clear().apply { savedPrefs.forEach { (key, value) -> putValue(key, value) } }.commit()
        LocalConfig.edit().clear().apply { savedLocal.forEach { (key, value) -> putValue(key, value) } }.commit()
    }

    @Test fun actualPickerMovesOnlySelectedItemsAndMoreKeepsExistingActions() {
        val webRunning = WebService.isRun
        val mcpRunning = McpService.isRun
        val scheduled = prefs.getBoolean(PreferKey.autoTaskService, false)
        openPicker()
        choose("autoTaskManage")
        onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
        awaitMain { it.findPreference<Preference>("autoTaskManage")!!.isVisible }
        assertEquals(defaults, prefs.getStringSet(PreferKey.myMoreItems, emptySet()))

        openPicker()
        for (key in listOf("autoTaskManage", PreferKey.autoTaskService, PreferKey.webService,
            PreferKey.mcpService, "txtTocRuleManage", "replaceManage", "dictRuleManage", "check_update")) choose(key)
        screenshot("my-customization-picker")
        scenario!!.recreate()
        // The real native dialog must retain its unsaved checked items across recreation.
        onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
        val selected = setOf("autoTaskManage", PreferKey.autoTaskService, PreferKey.webService,
            PreferKey.mcpService, "txtTocRuleManage", "replaceManage", "dictRuleManage", "check_beta_update")
        assertEquals(selected, prefs.getStringSet(PreferKey.myMoreItems, emptySet()))
        awaitMain { !it.findPreference<Preference>("autoTaskManage")!!.isVisible &&
            it.findPreference<Preference>("check_update")!!.isVisible }
        assertEquals(webRunning, WebService.isRun)
        assertEquals(mcpRunning, McpService.isRun)
        assertEquals(scheduled, prefs.getBoolean(PreferKey.autoTaskService, false))
        screenshot("my-customization-main")
        val monitor = instrumentation.addMonitor(ConfigActivity::class.java.name, null, false)
        try {
            scenario!!.onActivity { activity ->
                val fragment = main(activity)
                fragment.onPreferenceTreeClick(fragment.findPreference<Preference>("myMore")!!)
            }
            moreActivity = instrumentation.waitForMonitorWithTimeout(monitor, 5000) as? ConfigActivity
            assertNotNull(moreActivity)
            awaitMore { fragment ->
                selected.all { fragment.findPreference<Preference>(it)?.isVisible == true } &&
                    fragment.findPreference<Preference>("check_update")?.isVisible == false &&
                    fragment.findPreference<Preference>("bookSourceManage")?.isVisible == false
            }
            screenshot("my-customization-more")
            instrumentation.runOnMainSync {
                val fragment = moreActivity!!.supportFragmentManager.findFragmentByTag(ConfigTag.MY_MORE) as MyPreferenceFragment
                assertEquals(context.getString(R.string.reader_menu_more), moreActivity!!.title)
                assertEquals(prefs.getBoolean(PreferKey.webService, false),
                    fragment.findPreference<SwitchPreference>(PreferKey.webService)!!.isChecked)
                moreActivity!!.finish()
            }
            moreActivity = null
        } finally { instrumentation.removeMonitor(monitor) }
        awaitMain { it.findPreference<Preference>("check_update")!!.isVisible }
        scenario!!.recreate()
        awaitMain { !it.findPreference<Preference>("autoTaskManage")!!.isVisible }
    }

    @android.annotation.SuppressLint("RestrictedApi")
    @Test fun autoStartSwitchesAreLocalIndependentAndApplyOnlyToTheNextProcess() {
        val webKey = PreferKey.webServiceAutoStart
        val mcpKey = PreferKey.mcpServiceAutoStart
        val startup = ServiceAutoStart.preferences(context)
        val saved = startup.all
        val webRunning = WebService.isRun
        val mcpRunning = McpService.isRun
        try {
            startup.edit().remove(webKey).remove(mcpKey).commit()
            val launches = mutableListOf<String>()
            val recordingContext = object : ContextWrapper(context) {
                override fun startService(service: Intent): ComponentName {
                    val component = requireNotNull(service.component)
                    launches.add(component.className)
                    return component
                }
            }
            // A stored value in the regular settings must never grant local consent.
            prefs.edit().putBoolean(webKey, true).putBoolean(mcpKey, true).commit()
            scenario?.close()
            scenario = null
            val intent = Intent(context, ConfigActivity::class.java)
                .putExtra("configTag", ConfigTag.OTHER_CONFIG)
            ActivityScenario.launch<ConfigActivity>(intent).use { settings ->
                val firstProcess = ServiceAutoStart()
                instrumentation.waitForIdleSync()
                settings.onActivity {
                    val fragment = it.supportFragmentManager.findFragmentByTag(ConfigTag.OTHER_CONFIG)
                        as OtherConfigFragment
                    val web = fragment.findPreference<SwitchPreference>(webKey)!!
                    val mcp = fragment.findPreference<SwitchPreference>(mcpKey)!!
                    assertFalse(web.isChecked)
                    assertFalse(mcp.isChecked)
                    firstProcess.onForeground(recordingContext)
                    val list = fragment.listView
                    val position = (list.adapter as PreferenceGroupAdapter).getPreferenceAdapterPosition(webKey)
                    assertTrue(position >= 0)
                    (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position, list.height / 4)
                }
                for (title in listOf(R.string.web_service_auto_start, R.string.mcp_service_auto_start)) {
                    onView(withText(title)).check(matches(isCompletelyDisplayed())).check { view, error ->
                        if (error != null) throw error
                        val layout = (view as TextView).layout
                        assertTrue(layout.lineCount > 0)
                        assertEquals(0, layout.getEllipsisCount(0))
                    }
                }
                onView(withText(R.string.web_service_auto_start)).perform(click())
                settings.onActivity {
                    val fragment = it.supportFragmentManager.findFragmentByTag(ConfigTag.OTHER_CONFIG)
                        as OtherConfigFragment
                    val web = fragment.findPreference<SwitchPreference>(webKey)!!
                    val mcp = fragment.findPreference<SwitchPreference>(mcpKey)!!
                    firstProcess.onForeground(recordingContext)
                    assertTrue(launches.isEmpty())
                    assertTrue(web.isChecked)
                    assertFalse(mcp.isChecked)
                    assertTrue(startup.getBoolean(webKey, false))
                    assertFalse(startup.getBoolean(mcpKey, false))
                    val nextProcess = ServiceAutoStart()
                    nextProcess.onForeground(recordingContext)
                    nextProcess.onForeground(recordingContext)
                    val expected = if (webRunning) emptyList() else listOf(WebService::class.java.name)
                    assertEquals(expected, launches)
                }
                screenshot("service-auto-start-web-only")
                settings.recreate()
                settings.onActivity {
                    val fragment = it.supportFragmentManager.findFragmentByTag(ConfigTag.OTHER_CONFIG)
                        as OtherConfigFragment
                    val web = fragment.findPreference<SwitchPreference>(webKey)!!
                    val mcp = fragment.findPreference<SwitchPreference>(mcpKey)!!
                    assertTrue(web.isChecked)
                    assertFalse(mcp.isChecked)
                    web.performClick()
                    mcp.performClick()
                    assertFalse(startup.getBoolean(webKey, true))
                    assertTrue(startup.getBoolean(mcpKey, false))
                    assertTrue(prefs.getBoolean(webKey, false))
                    launches.clear()
                    ServiceAutoStart().onForeground(recordingContext)
                    val expected = if (mcpRunning) emptyList() else listOf(McpService::class.java.name)
                    assertEquals(expected, launches)
                }
            }
            instrumentation.waitForIdleSync()
            assertEquals(webRunning, WebService.isRun)
            assertEquals(mcpRunning, McpService.isRun)
        } finally {
            startup.edit().remove(webKey).remove(mcpKey).apply {
                saved.forEach { (key, value) -> putValue(key, value) }
            }.commit()
        }
    }

    @Test fun realConfigRestoreAndLegacyBackupRestoreTheVisiblePage() {
        val directory = File(context.cacheDir, "my-page-backup-${UUID.randomUUID()}").apply { mkdirs() }
        val selected = setOf("autoTaskManage", PreferKey.mcpService)
        val startup = ServiceAutoStart.preferences(context)
        val savedStartup = startup.all
        val webRunning = WebService.isRun
        val mcpRunning = McpService.isRun
        try {
            writePreferenceSnapshot(context, directory.absolutePath, "config") {
                putStringSet(PreferKey.myMoreItems, selected)
                putBoolean(PreferKey.webServiceAutoStart, true)
                putBoolean(PreferKey.mcpServiceAutoStart, true)
                putBoolean(PreferKey.webService, !webRunning)
                putBoolean(PreferKey.mcpService, !mcpRunning)
            }
            runBlocking(Dispatchers.IO) { Restore.restoreLocked(directory.absolutePath) }
            awaitMain { !it.findPreference<Preference>("autoTaskManage")!!.isVisible &&
                it.findPreference<Preference>("check_beta_update")!!.isVisible }
            assertEquals(selected, prefs.getStringSet(PreferKey.myMoreItems, emptySet()))
            assertEquals(savedStartup, startup.all)
            assertEquals(webRunning, prefs.getBoolean(PreferKey.webService, false))
            assertEquals(mcpRunning, prefs.getBoolean(PreferKey.mcpService, false))
            assertEquals(webRunning, WebService.isRun)
            assertEquals(mcpRunning, McpService.isRun)
            writePreferenceSnapshot(context, directory.absolutePath, "config") { putBoolean("enableReadRecord", true) }
            runBlocking(Dispatchers.IO) { Restore.restoreLocked(directory.absolutePath) }
            awaitMain { it.findPreference<Preference>("autoTaskManage")!!.isVisible &&
                !it.findPreference<Preference>("check_beta_update")!!.isVisible }
            scenario!!.recreate()
            awaitMain { it.findPreference<Preference>("autoTaskManage")!!.isVisible }
        } finally { directory.deleteRecursively() }
    }

    private fun main(activity: MainActivity): MyPreferenceFragment = activity.supportFragmentManager.fragments
        .filterIsInstance<MyFragment>().single().childFragmentManager.findFragmentByTag("prefFragment") as MyPreferenceFragment

    private fun openPicker() {
        scenario!!.onActivity { main(it).showCustomization() }
        instrumentation.waitForIdleSync()
    }

    private fun choose(key: String) {
        var index = -1
        scenario!!.onActivity {
            index = main(it).findPreference<MultiSelectListPreference>(PreferKey.myMoreItems)!!.entryValues.indexOf(key)
        }
        assertTrue(index >= 0)
        onData(anything()).inRoot(isDialog()).atPosition(index).perform(click())
    }

    private fun awaitMain(condition: (MyPreferenceFragment) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10000
        do {
            var ready = false
            scenario!!.onActivity { activity -> ready = runCatching { condition(main(activity)) }.getOrDefault(false) }
            if (ready) return
            SystemClock.sleep(30)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("My page did not reach the expected state")
    }

    private fun awaitMore(condition: (MyPreferenceFragment) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10000
        do {
            var ready = false
            instrumentation.runOnMainSync {
                val fragment = moreActivity?.supportFragmentManager?.findFragmentByTag(ConfigTag.MY_MORE) as? MyPreferenceFragment
                ready = fragment?.let(condition) == true
            }
            if (ready) return
            SystemClock.sleep(30)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("More page did not reach the expected state")
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream()
                .use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
    }

    private fun SharedPreferences.Editor.putValue(key: String, value: Any?) {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is String -> putString(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Float -> putFloat(key, value)
            is Set<*> -> { @Suppress("UNCHECKED_CAST") putStringSet(key, value as Set<String>) }
        }
    }
}
