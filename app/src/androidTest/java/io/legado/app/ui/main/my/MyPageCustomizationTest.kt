package io.legado.app.ui.main.my

import android.app.ActivityManager
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.legado.app.R
import io.legado.app.constant.AppConst.appInfo
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfig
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
import org.hamcrest.Matchers.allOf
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
    private val retiredUpdateItems = setOf("check_update", "check_beta_update")
    private val updateTitles = listOf(R.string.check_update, R.string.check_beta_update)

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

    @Test fun settingsPanesFollowWindowSizeAndKeepTheActiveSection() {
        scenario?.close()
        scenario = null
        prefs.edit().remove(PreferKey.settingsTwoPane).commit()
        fun display(command: String): String {
            val fd = instrumentation.uiAutomation.executeShellCommand("wm $command")
            return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        }
        fun open(tag: String) = ActivityScenario.launch<ConfigActivity>(
            Intent(context, ConfigActivity::class.java).putExtra("configTag", tag)
        )
        fun chooseSection(title: Int) {
            onView(allOf(withText(title), isDescendantOfA(withId(R.id.config_navigation)))).perform(click())
        }
        val size = Regex("Override size: (\\d+x\\d+)").find(display("size"))?.groupValues?.get(1)
        val density = Regex("Override density: (\\d+)").find(display("density"))?.groupValues?.get(1)
        try {
            // Fixed density avoids the emulator's physical pixel limit for forced display sizes.
            display("density 160")
            display("size 720x960")
            open(ConfigTag.THEME_CONFIG).use { settings ->
                awaitSettings(ConfigTag.THEME_CONFIG, split = false)
                onView(withText(R.string.settings_two_pane)).perform(click())
                awaitSettings(ConfigTag.THEME_CONFIG, split = true)
                screenshot("settings-two-pane-portrait")

                chooseSection(R.string.cover_config)
                awaitSettings(ConfigTag.COVER_CONFIG, split = true)
                onView(allOf(withText(R.string.cover_font_config),
                    isDescendantOfA(withId(R.id.configFrameLayout)))).perform(click())
                awaitSettings(ConfigTag.COVER_FONT_CONFIG, split = true)
                var before: Fragment? = null
                settings.onActivity { before = it.supportFragmentManager.findFragmentById(R.id.configFrameLayout) }
                assertEquals(ConfigTag.COVER_FONT_CONFIG, before?.tag)
                chooseSection(R.string.cover_font_config)
                settings.onActivity {
                    assertSame(before, it.supportFragmentManager.findFragmentById(R.id.configFrameLayout))
                    assertEquals(ConfigTag.COVER_FONT_CONFIG, it.intent.getStringExtra("configTag"))
                }
                settings.recreate()
                awaitSettings(ConfigTag.COVER_FONT_CONFIG, split = true)
                display("size 960x720")
                awaitSettings(ConfigTag.COVER_FONT_CONFIG, split = true, landscape = true)
                screenshot("settings-two-pane-landscape")
                chooseSection(R.string.theme_setting)
                awaitSettings(ConfigTag.THEME_CONFIG, split = true, landscape = true)
                onView(withText(R.string.settings_two_pane)).perform(click())
                awaitSettings(ConfigTag.THEME_CONFIG, split = false, landscape = true)
                onView(withText(R.string.settings_two_pane)).perform(click())
                awaitSettings(ConfigTag.THEME_CONFIG, split = true, landscape = true)
                display("size 360x740")
                awaitSettings(ConfigTag.THEME_CONFIG, split = false, narrow = true)
                screenshot("settings-two-pane-narrow")
                onView(allOf(withText(R.string.welcome_style),
                    isDescendantOfA(withId(R.id.configFrameLayout)))).perform(click())
                awaitSettings(ConfigTag.WELCOME_CONFIG, split = false, narrow = true)
                pressBack()
                awaitSettings(ConfigTag.THEME_CONFIG, split = false, narrow = true)
            }
            display("size 720x960")
            open(ConfigTag.MY_MORE).use {
                awaitSettings(ConfigTag.MY_MORE, split = false)
            }
        } finally {
            display("size ${size ?: "reset"}")
            display("density ${density ?: "reset"}")
            instrumentation.waitForIdleSync()
        }
    }

    private fun awaitSettings(
        tag: String,
        split: Boolean,
        landscape: Boolean = false,
        narrow: Boolean = false,
    ) {
        val deadline = SystemClock.uptimeMillis() + 10000
        do {
            var ready = false
            instrumentation.runOnMainSync {
                val activity = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<ConfigActivity>()
                    .singleOrNull() ?: return@runOnMainSync
                val navigation = activity.findViewById<ListView>(R.id.config_navigation)
                val detail = activity.findViewById<View>(R.id.configFrameLayout)
                val row = detail.parent as View
                val fragment = activity.supportFragmentManager.findFragmentById(detail.id) ?: return@runOnMainSync
                ready = activity.hasWindowFocus() && fragment.tag == tag && fragment.isVisible &&
                    (fragment.view?.height ?: 0) > 0 && detail.width > 0 &&
                    (row.width / activity.resources.displayMetrics.density < 600) == narrow &&
                    (row.width > row.height) == landscape && navigation.isShown == split &&
                    if (split) {
                        navigation.childCount > 0 && navigation.right <= detail.left &&
                            navigation.checkedItemPosition >= 0 &&
                            navigation.getItemAtPosition(navigation.checkedItemPosition) == activity.title.toString()
                    } else detail.width == row.width
            }
            if (ready) return
            SystemClock.sleep(30)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Settings did not reach $tag, split=$split, landscape=$landscape, narrow=$narrow")
    }

    @Test fun exitStaysOnMyPageByDefaultAndClosesMain() {
        assertTrue(prefs.getStringSet(PreferKey.myMoreItems, emptySet()).orEmpty().isEmpty())
        awaitMain { !it.findPreference<Preference>("myMore")!!.isVisible }
        scenario!!.onActivity { main(it).scrollToPreference("exit") }
        val exit = onView(allOf(withText(R.string.exit), isDescendantOfA(withId(R.id.pre_fragment))))
        exit.check(matches(isCompletelyDisplayed()))
        screenshot("my-exit-default")
        exit.perform(click())
        awaitMainExit()
    }

    @Test fun exitAloneKeepsMoreVisibleAndOnlyExplicitExitClosesMain() {
        openPicker()
        choose("exit")
        screenshot("my-exit-picker")
        onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
        awaitMain { it.isResumed && it.requireActivity().hasWindowFocus() &&
            !it.findPreference<Preference>("exit")!!.isVisible }
        assertEquals(setOf("exit"), prefs.getStringSet(PreferKey.myMoreItems, null))
        scenario!!.recreate()
        awaitMain { it.isResumed && it.requireActivity().hasWindowFocus() &&
            it.findPreference<Preference>("myMore")!!.isVisible &&
            !it.findPreference<Preference>("exit")!!.isVisible }
        val moreRow = allOf(withText(R.string.reader_menu_more), isDescendantOfA(withId(R.id.pre_fragment)))
        val exitRow = allOf(withText(R.string.exit), isDescendantOfA(withId(R.id.configFrameLayout)))
        scenario!!.onActivity { main(it).scrollToPreference("myMore") }
        onView(moreRow).check(matches(isCompletelyDisplayed()))
        onView(withText(R.string.exit)).check(doesNotExist())
        screenshot("my-exit-moved")
        onView(moreRow).perform(click())
        onView(exitRow).check(matches(isCompletelyDisplayed()))
        screenshot("my-more-exit")
        pressBack()
        awaitMain { it.isResumed && it.requireActivity().hasWindowFocus() &&
            !it.requireActivity().isFinishing && !it.findPreference<Preference>("exit")!!.isVisible }
        assertEquals(setOf("exit"), prefs.getStringSet(PreferKey.myMoreItems, null))
        onView(moreRow).perform(click())
        onView(exitRow).perform(click())
        awaitMainExit()
    }

    private fun awaitMainExit() {
        val deadline = SystemClock.uptimeMillis() + 10000
        while (scenario!!.state != Lifecycle.State.DESTROYED && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(30)
        }
        assertEquals("Exit must close MainActivity", Lifecycle.State.DESTROYED, scenario!!.state)
    }

    @Test fun retiredUpdatesHideEmptyMoreAndBothAboutRoutesKeepUpdateActions() {
        scenario!!.close()
        scenario = null
        assertTrue(prefs.edit().putStringSet(PreferKey.myMoreItems, retiredUpdateItems).commit())
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitMain { fragment ->
            !fragment.findPreference<Preference>("myMore")!!.isVisible &&
                fragment.findPreference<Preference>("about")!!.isVisible &&
                fragment.findPreference<Preference>("exit")!!.isVisible
        }
        assertEquals(emptySet<String>(), prefs.getStringSet(PreferKey.myMoreItems, null))
        val mainList = isDescendantOfA(withId(R.id.pre_fragment))
        val moreRow = allOf(withText(R.string.reader_menu_more), mainList)
        val mainAbout = onView(allOf(withText(R.string.about), mainList))
        scenario!!.onActivity { main(it).scrollToPreference("about") }
        mainAbout.check(matches(isCompletelyDisplayed()))
        onView(moreRow).check(doesNotExist())
        assertNoUpdateRows()
        screenshot("my-empty-more-hidden")
        mainAbout.perform(click())
        assertAboutUpdateRows("my-about-updates")
        pressBack()
        awaitMain { it.isResumed && it.requireActivity().hasWindowFocus() }

        // Obsolete keys from an older configuration must not leave an empty submenu.
        val stale = setOf("removedItem")
        prefs.edit().putStringSet(PreferKey.myMoreItems, stale).commit()
        awaitMain { it.findPreference<MultiSelectListPreference>(PreferKey.myMoreItems)!!.values == stale &&
            !it.findPreference<Preference>("myMore")!!.isVisible }
        onView(allOf(withContentDescription(androidx.appcompat.R.string.abc_action_menu_overflow_description),
            isCompletelyDisplayed())).perform(click())
        onView(withText(R.string.customize_my)).inRoot(isPlatformPopup()).perform(click())
        scenario!!.onActivity {
            val customization = main(it).findPreference<MultiSelectListPreference>(PreferKey.myMoreItems)!!
            assertTrue(customization.entryValues.none { value -> value.toString() in retiredUpdateItems })
        }
        assertNoUpdateRows()
        choose("about")
        onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
        awaitMain { it.findPreference<Preference>("myMore")!!.isVisible &&
            !it.findPreference<Preference>("about")!!.isVisible }
        scenario!!.onActivity { main(it).scrollToPreference("myMore") }
        onView(moreRow).check(matches(isCompletelyDisplayed())).perform(click())
        val moreAbout = onView(allOf(withText(R.string.about), isDescendantOfA(withId(R.id.configFrameLayout))))
        moreAbout.check(matches(isCompletelyDisplayed()))
        assertNoUpdateRows()
        screenshot("my-more-restored-about")
        moreAbout.perform(click())
        assertAboutUpdateRows("my-more-about-updates")
        pressBack()
        moreAbout.check(matches(isCompletelyDisplayed()))
        pressBack()
        awaitMain { it.isResumed && it.findPreference<Preference>("exit")!!.isVisible }
    }

    @Test fun actualPickerMovesOnlySelectedItemsAndMoreKeepsExistingActions() {
        val webRunning = WebService.isRun
        val mcpRunning = McpService.isRun
        val scheduled = prefs.getBoolean(PreferKey.autoTaskService, false)
        openPicker()
        choose("autoTaskManage")
        onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
        awaitMain { it.findPreference<Preference>("autoTaskManage")!!.isVisible }
        assertTrue(prefs.getStringSet(PreferKey.myMoreItems, emptySet()).orEmpty().isEmpty())

        openPicker()
        for (key in listOf("autoTaskManage", PreferKey.autoTaskService, PreferKey.webService,
            PreferKey.mcpService, "txtTocRuleManage", "replaceManage", "dictRuleManage", "about")) choose(key)
        screenshot("my-customization-picker")
        scenario!!.recreate()
        // The real native dialog must retain its unsaved checked items across recreation.
        onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
        val selected = setOf("autoTaskManage", PreferKey.autoTaskService, PreferKey.webService,
            PreferKey.mcpService, "txtTocRuleManage", "replaceManage", "dictRuleManage", "about")
        assertEquals(selected, prefs.getStringSet(PreferKey.myMoreItems, emptySet()))
        awaitMain { !it.findPreference<Preference>("autoTaskManage")!!.isVisible &&
            !it.findPreference<Preference>("about")!!.isVisible }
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
                    retiredUpdateItems.none { fragment.findPreference<Preference>(it) != null } &&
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
            // Preference visibility survives onStop. Wait for the actual return from More
            // before ActivityScenario snapshots the main activity's lifecycle for recreate().
            awaitMain {
                moreActivity!!.isDestroyed && it.isResumed && it.requireActivity().hasWindowFocus() &&
                    it.findPreference<Preference>("exit")!!.isVisible
            }
            moreActivity = null
        } finally { instrumentation.removeMonitor(monitor) }
        scenario!!.recreate()
        awaitMain { it.isResumed && !it.findPreference<Preference>("autoTaskManage")!!.isVisible }
    }

    @android.annotation.SuppressLint("RestrictedApi")
    @Test fun rssVideoCronetChoiceDefaultsOnAndSurvivesDisablingCronet() {
        scenario?.close()
        scenario = null
        val key = PreferKey.rssVideoUseCronet
        // Seed the master setting before attaching its download listener.
        prefs.edit().putBoolean(PreferKey.cronet, true).remove(key).commit()
        assertTrue(AppConfig.rssVideoUseCronet)
        fun openSettings() = ActivityScenario.launch<ConfigActivity>(
            Intent(context, ConfigActivity::class.java).putExtra("configTag", ConfigTag.OTHER_CONFIG)
        )
        fun ActivityScenario<ConfigActivity>.checkVideo(enabled: Boolean, checked: Boolean) {
            instrumentation.waitForIdleSync()
            onActivity {
                val fragment = it.supportFragmentManager.findFragmentByTag(ConfigTag.OTHER_CONFIG)
                    as OtherConfigFragment
                val video = fragment.findPreference<SwitchPreference>(key)!!
                assertEquals(enabled, video.isEnabled)
                assertEquals(checked, video.isChecked)
                val list = fragment.listView
                val adapter = list.adapter as PreferenceGroupAdapter
                val position = adapter.getPreferenceAdapterPosition(PreferKey.cronet)
                assertTrue(position >= 0)
                assertEquals(position + 1, adapter.getPreferenceAdapterPosition(key))
                (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position, list.height / 8)
            }
            onView(withText(R.string.rss_video_use_cronet)).check(matches(isCompletelyDisplayed()))
            assertEquals(enabled, AppConfig.isCronet)
            assertEquals(checked, AppConfig.rssVideoUseCronet)
        }
        openSettings().use { settings ->
            settings.checkVideo(enabled = true, checked = true)
            onView(withText(R.string.rss_video_use_cronet)).perform(click())
            settings.checkVideo(enabled = true, checked = false)
            screenshot("rss-video-webview")
            onView(withText("Cronet")).perform(click())
            settings.checkVideo(enabled = false, checked = false)
            settings.recreate()
            settings.checkVideo(enabled = false, checked = false)
        }
        prefs.edit().putBoolean(PreferKey.cronet, true).commit()
        openSettings().use { settings ->
            settings.checkVideo(enabled = true, checked = false)
            onView(withText(R.string.rss_video_use_cronet)).perform(click())
            settings.checkVideo(enabled = true, checked = true)
            screenshot("rss-video-cronet")
            onView(withText("Cronet")).perform(click())
            settings.checkVideo(enabled = false, checked = true)
            screenshot("rss-video-cronet-disabled")
        }
    }

    @android.annotation.SuppressLint("RestrictedApi")
    @Test fun webSignInAndLanAccessHaveIndependentDefaultsAndNeverStartWeb() {
        val authKey = PreferKey.webAuthEnabled
        val lanKey = PreferKey.webLanAccess
        val device = ServiceAutoStart.preferences(context)
        val saved = device.all
        val tokenRequired = AppConfig.jsSourceApiTokenRequired
        scenario?.close()
        scenario = null
        assertFalse("Web must be stopped before changing access settings", WebService.isRun)
        try {
            device.edit().remove(authKey).remove(lanKey).commit()
            // Old values in ordinary preferences must not override the device settings.
            prefs.edit().putBoolean(authKey, true).putBoolean(lanKey, false).commit()
            val intent = Intent(context, ConfigActivity::class.java)
                .putExtra("configTag", ConfigTag.OTHER_CONFIG)
            ActivityScenario.launch<ConfigActivity>(intent).use { settings ->
                fun checkOptions(auth: Boolean, lan: Boolean) {
                    instrumentation.waitForIdleSync()
                    settings.onActivity {
                        val fragment = it.supportFragmentManager.findFragmentByTag(ConfigTag.OTHER_CONFIG)
                            as OtherConfigFragment
                        assertEquals(auth, fragment.findPreference<SwitchPreference>(authKey)!!.isChecked)
                        assertEquals(lan, fragment.findPreference<SwitchPreference>(lanKey)!!.isChecked)
                        val list = fragment.listView
                        val adapter = list.adapter as PreferenceGroupAdapter
                        assertEquals(auth, adapter.getPreferenceAdapterPosition(PreferKey.webSessionMinutes) >= 0)
                        val position = adapter.getPreferenceAdapterPosition(lanKey)
                        assertTrue(position >= 0)
                        (list.layoutManager as LinearLayoutManager)
                            .scrollToPositionWithOffset(position, list.height / 8)
                    }
                    onView(withText(R.string.web_lan_access)).check(matches(isCompletelyDisplayed()))
                    onView(withText(R.string.web_auth_enabled)).check(matches(isCompletelyDisplayed()))
                    if (auth) onView(withText(R.string.web_session_minutes)).check(matches(isCompletelyDisplayed()))
                    assertEquals(auth, device.getBoolean(authKey, false))
                    assertEquals(lan, device.getBoolean(lanKey, true))
                    assertEquals(tokenRequired, AppConfig.jsSourceApiTokenRequired)
                    assertFalse(WebService.isRun)
                }
                checkOptions(auth = false, lan = true)
                if (AppConfig.jsSourceApiToken.isNullOrBlank()) screenshot("web-access-default")
                onView(withText(R.string.web_lan_access)).perform(click())
                checkOptions(auth = false, lan = false)
                settings.recreate()
                checkOptions(auth = false, lan = false)
                onView(withText(R.string.web_auth_enabled)).perform(click())
                checkOptions(auth = true, lan = false)
                settings.recreate()
                checkOptions(auth = true, lan = false)
                if (AppConfig.jsSourceApiToken.isNullOrBlank()) screenshot("web-sign-in-only")
                onView(withText(R.string.web_lan_access)).perform(click())
                checkOptions(auth = true, lan = true)
                onView(withText(R.string.web_auth_enabled)).perform(click())
                checkOptions(auth = false, lan = true)
                settings.recreate()
                checkOptions(auth = false, lan = true)
                assertTrue(prefs.getBoolean(authKey, false))
                assertFalse(prefs.getBoolean(lanKey, true))
            }
        } finally {
            device.edit().remove(authKey).remove(lanKey).apply {
                for (key in listOf(authKey, lanKey)) if (key in saved) putValue(key, saved[key])
            }.commit()
        }
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    @android.annotation.SuppressLint("RestrictedApi")
    @Suppress("DEPRECATION")
    @Test fun deniedMcpForegroundServiceResetsTheSwitchAndAddress() {
        val pkg = context.packageName
        val op = "FOREGROUND_SERVICE_SPECIAL_USE"
        fun shell(command: String): String {
            val fd = instrumentation.uiAutomation.executeShellCommand(command)
            return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        }

        val power = checkNotNull(context.getSystemService(PowerManager::class.java))
        val exempt = power.isIgnoringBatteryOptimizations(pkg)
        val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        val previous = AppLog.logs.mapNotNull { it.third }
        val message = context.getString(R.string.mcp_service_foreground_denied)
        val key = PreferKey.mcpService
        assertFalse(McpService.isRun)
        val original = shell("cmd appops get $pkg $op")
        org.junit.Assume.assumeTrue(original, original.contains(": default"))
        try {
            shell("pm grant $pkg android.permission.POST_NOTIFICATIONS")
            if (!exempt) shell("dumpsys deviceidle whitelist +$pkg")
            shell("cmd appops set $pkg $op deny")
            assertTrue(shell("cmd appops get $pkg $op").contains("$op: deny"))
            scenario!!.onActivity { main(it).findPreference<SwitchPreference>(key)!!.performClick() }
            awaitMain { fragment ->
                val toggle = fragment.findPreference<SwitchPreference>(key)!!
                AppLog.logs.any { (_, text, error) ->
                    text == message && error is SecurityException && error !in previous &&
                        error.message.orEmpty().contains(op)
                } && !toggle.isChecked && toggle.summary == context.getString(R.string.mcp_service_desc) &&
                    manager.getRunningServices(Int.MAX_VALUE).none {
                        it.service.className == McpService::class.java.name
                    }
            }
            assertFalse(prefs.getBoolean(key, true))
            assertFalse(McpService.isRun)
            assertEquals("", McpService.hostAddress)
        } finally {
            shell("cmd appops set $pkg $op default")
            if (!exempt) shell("dumpsys deviceidle whitelist -$pkg")
            context.stopService(Intent(context, McpService::class.java))
            assertTrue(shell("cmd appops get $pkg $op").contains(": default"))
        }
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
        val selected = setOf("autoTaskManage", PreferKey.mcpService, "about", "exit")
        val startup = ServiceAutoStart.preferences(context)
        val savedStartup = startup.all
        val webRunning = WebService.isRun
        val mcpRunning = McpService.isRun
        try {
            writePreferenceSnapshot(context, directory.absolutePath, "config") {
                putStringSet(PreferKey.myMoreItems, selected + retiredUpdateItems)
                putBoolean(PreferKey.webServiceAutoStart, true)
                putBoolean(PreferKey.mcpServiceAutoStart, true)
                putBoolean(PreferKey.webService, !webRunning)
                putBoolean(PreferKey.mcpService, !mcpRunning)
            }
            runBlocking(Dispatchers.IO) { Restore.restoreLocked(directory.absolutePath) }
            awaitMain { !it.findPreference<Preference>("autoTaskManage")!!.isVisible &&
                it.findPreference<Preference>("myMore")!!.isVisible &&
                !it.findPreference<Preference>("about")!!.isVisible &&
                !it.findPreference<Preference>("exit")!!.isVisible &&
                prefs.getStringSet(PreferKey.myMoreItems, null) == selected }
            assertEquals(selected, prefs.getStringSet(PreferKey.myMoreItems, emptySet()))
            assertEquals(savedStartup, startup.all)
            assertEquals(webRunning, prefs.getBoolean(PreferKey.webService, false))
            assertEquals(mcpRunning, prefs.getBoolean(PreferKey.mcpService, false))
            assertEquals(webRunning, WebService.isRun)
            assertEquals(mcpRunning, McpService.isRun)
            writePreferenceSnapshot(context, directory.absolutePath, "config") { putBoolean("enableReadRecord", true) }
            runBlocking(Dispatchers.IO) { Restore.restoreLocked(directory.absolutePath) }
            awaitMain { it.findPreference<Preference>("autoTaskManage")!!.isVisible &&
                !it.findPreference<Preference>("myMore")!!.isVisible &&
                it.findPreference<Preference>("about")!!.isVisible }
            scenario!!.recreate()
            awaitMain { it.findPreference<Preference>("autoTaskManage")!!.isVisible }
        } finally { directory.deleteRecursively() }
    }

    private fun assertNoUpdateRows() {
        updateTitles.forEach { onView(withText(it)).check(doesNotExist()) }
    }

    private fun assertAboutUpdateRows(screenshotName: String) {
        val aboutList = isDescendantOfA(withId(R.id.fl_fragment))
        updateTitles.forEach {
            onView(allOf(withText(it), aboutList)).check(matches(isCompletelyDisplayed()))
        }
        screenshot(screenshotName)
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
