package io.legado.app.ui.association

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.MenuItem
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.core.content.FileProvider
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.rosemoe.sora.widget.CodeEditor
import io.legado.app.R
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceBlacklist
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RssSource
import io.legado.app.help.config.AppConfig
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.ui.code.CodeEditActivity
import io.legado.app.ui.code.CodeTextTransfer
import io.legado.app.ui.widget.code.EditSafety
import io.legado.app.ui.widget.dialog.CodeDialog
import io.legado.app.ui.widget.text.AutoCompleteTextView
import io.legado.app.utils.GSON
import io.legado.app.utils.defaultSharedPreferences
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.not
import org.hamcrest.Description
import org.hamcrest.TypeSafeMatcher
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class SourceImportFilterUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefs = context.defaultSharedPreferences
    private val prefKeys = listOf(PreferKey.importReplaceSource, PreferKey.importRememberGroup,
        PreferKey.importLastGroup, PreferKey.importLastGroupAdd,
        PreferKey.importLastGroupBookSource, PreferKey.importLastGroupBookSourceAdd,
        PreferKey.importLastGroupRssSource, PreferKey.importLastGroupRssSourceAdd,
        PreferKey.autoBackup)
    private val savedPrefs = prefKeys.associateWith { prefs.all[it] }
    private val savedRules = appDb.replaceRuleDao.findEnabledBySourceScope()
    private val id = UUID.randomUUID().toString()
    private val files = arrayListOf<File>()
    private val urls = arrayListOf<String>()
    private val rule = ReplaceRule(name = "Import filter $id", pattern = "Edited-$id",
        replacement = "Derived-$id", isRegex = false, scopeSource = true, scopeContent = false)

    @Before fun setUp() {
        prefs.edit().remove(PreferKey.importRememberGroup).remove(PreferKey.importLastGroup)
            .remove(PreferKey.importLastGroupAdd)
            .remove(PreferKey.importLastGroupBookSource)
            .remove(PreferKey.importLastGroupBookSourceAdd)
            .remove(PreferKey.importLastGroupRssSource)
            .remove(PreferKey.importLastGroupRssSourceAdd)
            .putBoolean(PreferKey.importReplaceSource, false)
            .putBoolean(PreferKey.autoBackup, false).commit()
        savedRules.forEach { appDb.replaceRuleDao.insert(it.copy(isEnabled = false)) }
        appDb.replaceRuleDao.insert(rule)
    }

    @After fun tearDown() {
        urls.forEach {
            appDb.bookSourceDao.delete(it)
            appDb.rssSourceDao.delete(it)
            val normalized = BookSourceUrlNormalizer.normalize(it)
            if (normalized.isNotEmpty()) {
                appDb.bookSourceBlacklistDao.delete(normalized)
            }
        }
        appDb.replaceRuleDao.delete(rule)
        savedRules.forEach { appDb.replaceRuleDao.insert(it) }
        files.forEach { it.delete() }
        prefs.edit().apply {
            savedPrefs.forEach { (key, value) ->
                when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is String -> putString(key, value)
                }
            }
        }.commit()
    }

    @Test fun bookFilteringKeepsCandidatesThroughEditReplacementAndRecreation() = filtering(false)

    @Test fun rssFilteringKeepsCandidatesThroughEditReplacementAndRecreation() = filtering(true)

    @Test fun bookImportWithOnlyBlacklistedItemsKeepsSelectionAndAllowsBannerRestore() {
        val blockedUrls = listOf(url("blocked-0"), url("blocked-1"))
        appDb.bookSourceBlacklistDao.insert(
            blockedUrls.mapIndexed { idx, rawUrl ->
                BookSourceBlacklist(
                    normalizedUrl = BookSourceUrlNormalizer.normalize(rawUrl),
                    bookSourceUrl = rawUrl,
                    bookSourceName = "Blacklisted $idx",
                    reason = "LOW_SIMILARITY",
                )
            }
        )
        val candidates = listOf(
            source(false, blockedUrls[0], "Blacklisted Alpha", "Blocked", "reason 0"),
            source(false, blockedUrls[1], "Blacklisted Beta", "Blocked", "reason 1"),
        )
        withImport(false, candidates) { host ->
            host.selection(false, false)
            main {
                assertTrue(host.view<TextView>(R.id.tv_blacklist_banner).isShown)
                assertEquals(
                    context.getString(R.string.select_all_count, 0, 2),
                    host.view<TextView>(R.id.tv_footer_left).text.toString(),
                )
            }
            // 未开启「仅看黑名单」时，批量全选不勾选黑名单项，保持原有选择不变
            host.click(R.id.tv_footer_left)
            host.selection(false, false)

            // 过滤结果仅含黑名单项时，明确显示「选择结果」且批量点击不改变原有选择
            host.query("Blacklisted", 0, 1)
            host.footer(0, 2, 0, all = false)
            host.click(R.id.tv_footer_left)
            host.selection(false, false)

            // 点击黑名单横幅切换至「仅看黑名单」后，允许显式全选/取消全选恢复
            host.click(R.id.tv_blacklist_banner)
            host.footer(0, 2, 0, all = false)
            host.click(R.id.tv_footer_left)
            host.selection(true, true)
            host.footer(2, 2, 2, all = true)
            host.click(R.id.tv_footer_left)
            host.selection(false, false)
            host.footer(0, 2, 0, all = false)
        }
    }

    @Test fun longPressEditsOnlyTheFilteredBookSourceAfterRecreation() = longPressEdit(false)

    @Test fun longPressEditsOnlyTheFilteredRssSourceAfterRecreation() = longPressEdit(true)

    private fun longPressEdit(rss: Boolean) {
        val otherUrl = url("other")
        val targetUrl = url("long-press-target")
        val script = "// 多行导入预览 long draft\n".repeat(700)
        val target = source(rss, targetUrl, "Twin")
        if (target is RssSource) target.jsLib = script else (target as BookSource).jsLib = script
        withImport(rss, listOf(source(rss, otherUrl, "Twin"), target)) { host ->
            host.query("Twin", 0, 1)
            host.rowClick(0, R.id.cb_source_name)
            host.query("long-press-target", 1)
            host.selection(false, true)
            val other = host.original(0)
            val original = host.original(1)
            val edited = original.replace("Twin", "Saved target")
            assertTrue(EditSafety.isTooLongForInline(original) && !EditSafety.requiresSafeEditor(original))
            val previousHost = main { host.parent.requireActivity() }
            host.editFirstVisibleRow(original) { activity, editor ->
                // A syntactically valid object without a source URL must remain editable.
                main { editor.text.replace(0, editor.text.length, "{}") }
                onView(withId(R.id.menu_save)).perform(click())
                main {
                    assertFalse(activity.isFinishing)
                    assertTrue(editor.hasWindowFocus())
                    assertEquals("{}", editor.text.toString())
                }
                assertEquals(original, host.original(1))
                main { editor.text.replace(0, editor.text.length, edited) }
                // Recreate the caller, leaving the real editor and its pending result intact.
                main { previousHost.recreate() }
                await("Import host was not recreated behind the editor") { main { previousHost.isDestroyed } }
                onView(withId(R.id.menu_save)).perform(click())
                await("Import host did not resume") { host.scenario.state == Lifecycle.State.RESUMED }
                host.findParent()
                assertNotSame(previousHost, main { host.parent.requireActivity() })
            }
            host.assertQuery("long-press-target", 1)
            host.selection(false, true)
            assertEquals(other, host.original(0))
            assertEquals(edited, host.original(1))
            assertNull(storedGroup(rss, targetUrl))
            screenshot("source-long-press-saved-$rss")

            host.editFirstVisibleRow(edited) { activity, editor ->
                main {
                    editor.text.replace(0, editor.text.length, edited.replace("Saved target", "Discarded"))
                    editor.setSelection(0, 1)
                    activity.finish()
                }
                onView(withText(R.string.no)).inRoot(isDialog()).perform(click())
            }
            host.selection(false, true)
            assertEquals(other, host.original(0))
            assertEquals(edited, host.original(1))
            host.click(R.id.tv_ok)
            host.awaitFinished()
        }
        assertNull(storedGroup(rss, otherUrl))
        if (rss) {
            val saved = checkNotNull(appDb.rssSourceDao.getByKey(targetUrl))
            assertEquals("Saved target", saved.sourceName)
            assertEquals(script, saved.jsLib)
        } else {
            val saved = checkNotNull(appDb.bookSourceDao.getBookSource(targetUrl))
            assertEquals("Saved target", saved.bookSourceName)
            assertEquals(script, saved.jsLib)
        }
    }

    @Test fun onlineAutoImportKeepsOnePreviewAndItsStateAfterRecreation() {
        for (rss in listOf(false, true)) {
            val candidates = listOf(
                source(rss, url("auto-$rss/hidden"), "Hidden", "Other", ""),
                source(rss, url("auto-$rss/keep"), "Keep", "Wanted", ""),
            )
            val body = GSON.toJson(candidates).toByteArray(Charsets.UTF_8)
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 15_000
                val worker = Thread {
                    server.accept().use { client ->
                        client.soTimeout = 10_000
                        val reader = client.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        client.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.US_ASCII))
                            write(body)
                            flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
                val uri = Uri.parse("legado://import/auto").buildUpon()
                    .appendQueryParameter("src", "http://127.0.0.1:${server.localPort}/source.json").build()
                val intent = Intent(context, OnLineImportActivity::class.java)
                    .setAction(Intent.ACTION_VIEW).setData(uri)
                ActivityScenario.launch<OnLineImportActivity>(intent).use { scenario ->
                    val host = ImportHost(scenario, rss)
                    host.findParent()
                    host.awaitReady()
                    host.query("Keep", 1)
                    host.rowClick(0, R.id.cb_source_name)
                    host.selection(true, false)
                    val preview = host.open(0, 1)
                    val edited = GSON.toJson(source(rss, url("auto-$rss/edited"), "Kept edit", "Wanted", ""))
                    main { preview.binding.codeView.setText(edited) }
                    onView(withId(R.id.menu_save)).inRoot(isDialog()).perform(click())
                    host.awaitReady()
                    host.query("Kept edit", 1)
                    host.recreate()
                    scenario.onActivity { activity ->
                        assertEquals(1, activity.supportFragmentManager.fragments
                            .filterIsInstance<DialogFragment>().size)
                    }
                    host.assertQuery("Kept edit", 1)
                    host.selection(true, false)
                    val restored = host.open(0, 1)
                    main {
                        assertEquals(edited, restored.currentOriginalCode())
                        restored.dismiss()
                    }
                    host.awaitReady()
                    screenshot("source-filter-auto-restored-$rss")
                    host.click(R.id.tv_cancel)
                    host.awaitFinished()
                }
                worker.join(1_000)
            }
        }
    }

    private fun filtering(rss: Boolean) {
        val candidateUrls = (0..2).map { url("$rss/candidate-$it") }
        val editedUrl = url("$rss/edited")
        val candidates = listOf(
            source(rss, candidateUrls[0], "Hidden", "Other", "hidden comment"),
            source(rss, candidateUrls[1], "Twin", "Precise,Shared", "OnlyNeedle"),
            source(rss, candidateUrls[2], "Twin", "PreciseSuffix,Shared", "other comment"),
        )
        val existing = source(rss, candidateUrls[2], "Old stored name", "Existing", "old", 1)
        if (rss) appDb.rssSourceDao.insert(existing as RssSource)
        else appDb.bookSourceDao.insert(existing as BookSource)
        withImport(rss, candidates) { host ->
            host.selection(true, true, true)
            host.rejectStaleRowAfterQuery("OnlyNeedle", 1)
            host.selection(true, true, true)
            host.query("TWIN", 1, 2)
            host.footer(2, 2, 3, all = true)
            host.click(R.id.tv_footer_left)
            host.selection(true, false, false)
            host.footer(0, 2, 1, all = false)
            screenshot("source-filter-count-$rss")
            if (!rss) {
                host.query("Hidden", 0)
                host.rowClick(0, R.id.cb_source_name)
                host.query("TWIN", 1, 2)
                host.menu(R.id.menu_select_new_source)
                host.selection(false, true, false)
                host.menu(R.id.menu_select_update_source)
                host.selection(false, true, true)
                host.query("Hidden", 0)
                host.rowClick(0, R.id.cb_source_name)
                host.query("TWIN", 1, 2)
            } else {
                host.click(R.id.tv_footer_left)
            }
            host.selection(true, true, true)
            host.rowClick(0, R.id.cb_source_name)
            host.selection(true, false, true)
            host.query("CANDIDATE-1", 1)
            host.query("group:Precise", 1)
            host.query("Shared", 1, 2)
            host.query("OnlyNeedle", 1)
            host.recreate()
            host.assertQuery("OnlyNeedle", 1)
            host.selection(true, false, true)
            host.query("does-not-exist")
            main {
                assertEquals(context.getString(R.string.import_no_results),
                    host.view<TextView>(R.id.tv_msg).text.toString())
                assertTrue(host.view<TextView>(R.id.tv_msg).isShown)
                assertFalse(host.view<View>(R.id.tv_footer_left).isEnabled)
            }
            host.footer(0, 0, 2, all = rss)
            host.selection(true, false, true)
            host.query("", 0, 1, 2)
            host.query("OnlyNeedle", 1)
            val preview = host.open(0, 1)
            val edited = GSON.toJson(source(rss, editedUrl, "Edited-$id", "Edited group", "edited comment"))
            main {
                assertTrue(preview.currentOriginalCode().contains(candidateUrls[1]))
                assertFalse(preview.currentOriginalCode().contains(candidateUrls[0]))
                preview.binding.codeView.setText(edited)
            }
            onView(withId(R.id.menu_save)).inRoot(isDialog()).perform(click())
            host.awaitReady()
            host.assertQuery("OnlyNeedle")
            host.selection(true, false, true)
            host.query("Edited-$id", 1)
            host.menu(R.id.menu_replace_source)
            host.awaitReady()
            host.assertQuery("Edited-$id")
            host.query("Derived-$id", 1)
            val derivedPreview = host.open(0, 1)
            main {
                assertTrue(derivedPreview.currentOriginalCode().contains("Edited-$id"))
                assertTrue(derivedPreview.binding.codeView.text.toString().contains("Derived-$id"))
                derivedPreview.dismiss()
            }
            host.awaitReady()
            host.selection(true, false, true)
            host.menu(R.id.menu_replace_source)
            host.awaitReady()
            host.assertQuery("Derived-$id")
            host.query("", 0, 1, 2)
            // Clear every selection through the actual footer, then import only original index 1.
            host.click(R.id.tv_footer_left)
            host.click(R.id.tv_footer_left)
            host.selection(false, false, false)
            host.query("Edited-$id", 1)
            host.rowClick(0, R.id.cb_source_name)
            host.selection(false, true, false)
            host.setGroup("Imported group", false)
            host.click(R.id.tv_ok)
            await("Edited $rss source was not imported") { storedGroup(rss, editedUrl) == "Imported group" }
            host.awaitFinished()
        }
        assertNull(storedGroup(rss, candidateUrls[0]))
        assertNull(storedGroup(rss, candidateUrls[1]))
        assertEquals("Existing", storedGroup(rss, candidateUrls[2]))
        assertEquals("Old stored name", if (rss) appDb.rssSourceDao.getByKey(candidateUrls[2])?.sourceName
            else appDb.bookSourceDao.getBookSource(candidateUrls[2])?.bookSourceName)
        val savedName = if (rss) appDb.rssSourceDao.getByKey(editedUrl)?.sourceName
            else appDb.bookSourceDao.getBookSource(editedUrl)?.bookSourceName
        assertEquals("Edited-$id", savedName)
    }

    @Test fun specialFiltersMatchManagementGroupAndLoginSemantics() {
        for (rss in listOf(false, true)) {
            val candidates = listOf("未分组", "Ungrouped", "RSS", "rss").mapIndexed { index, group ->
                source(rss, url("$rss/metadata-$index"), group = group).also {
                    when (it) {
                        is BookSource -> when (index) {
                            0 -> { it.mainJs = "function login() {}"; it.loginUi = "[{\"name\":\"account\"}]" }
                            1 -> it.loginUrl = "https://login.invalid"
                        }
                        is RssSource -> if (index == 1) it.loginUrl = "https://login.invalid"
                    }
                }
            }
            withImport(rss, candidates) { host ->
                host.query("group:RSS", 2)
                host.query("group:rss", 3)
                host.query(context.getString(R.string.no_group), 0)
                host.query(context.getString(R.string.need_login), *if (rss) intArrayOf(1) else intArrayOf(0, 1))
                host.click(R.id.tv_cancel)
                host.awaitFinished()
            }
        }
    }

    @Test fun customGroupInputFitsLargeTextAndImportsTheFullSingleLine() {
        val suggestion = "Group-${id.take(8)}"
        appDb.rssSourceDao.insert(source(true, url("group/seed"), group = suggestion) as RssSource)
        val target = url("group/long")
        val longName = "长分组名称".repeat(24)
        withImport(true, listOf(source(true, target))) { host ->
            host.menu(R.id.menu_remember_source_group)
            host.inspectGroupDialog(null, false)
            val editor = onView(withId(R.id.edit_view)).inRoot(isDialog())
            val evidence = File(context.getExternalFilesDir("ui-regression"), "source-group-input.txt")
            lateinit var input: AutoCompleteTextView
            editor.check { view, error ->
                if (error != null) throw error
                input = view as AutoCompleteTextView
            }
            screenshot("source-group-input")
            val dimensions = main {
                // Recreate the former wrap_content input with the dialog's theme and width.
                val previous = AutoCompleteTextView(input.context)
                previous.measure(View.MeasureSpec.makeMeasureSpec(input.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                val density = input.resources.displayMetrics.density
                val report = "density=$density width=${input.width}px " +
                    "previousWrapContent=${previous.measuredHeight}px current=${input.height}px"
                assertTrue(report, previous.measuredHeight > 0)
                assertTrue(report, input.height >= (48 * density).roundToInt())
                assertEquals((12 * density).roundToInt(), input.paddingStart)
                assertEquals(input.paddingStart, input.paddingEnd)
                assertEquals((6 * density).roundToInt(), input.paddingTop)
                assertEquals(input.paddingTop, input.paddingBottom)
                report
            }
            evidence.writeText("$dimensions\n")
            editor.check(matches(isCompletelyDisplayed())).perform(click())
            await("Group suggestions did not open") { main { input.isPopupShowing } }
            screenshot("source-group-dropdown")
            onData(equalTo<Any>(suggestion)).inRoot(isPlatformPopup()).perform(click())
            editor.check(matches(withText(suggestion)))

            main { input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f) }
            editor.perform(replaceText(longName), closeSoftKeyboard())
                .check(matches(isCompletelyDisplayed()))
            screenshot("source-group-large-text")
            evidence.appendText(main {
                val layout = checkNotNull(input.layout)
                val available = input.height - input.compoundPaddingTop - input.compoundPaddingBottom
                val report = "36sp height=${input.height}px text=${layout.height}px available=${available}px"
                assertEquals(1, layout.lineCount)
                assertTrue(report, layout.getLineWidth(0) > input.width)
                assertTrue(report, layout.height <= available)
                report
            })
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            host.group(longName, false)
            assertEquals(longName, AppConfig.importLastGroup(AppConfig.ImportGroupType.RSS_SOURCE))
            host.click(R.id.tv_ok)
            await("Long group name was not imported intact") { storedGroup(true, target) == longName }
        }
    }

    @Test fun groupMemoryIsOptInPerSourceTypeAndDisablingClearsIt() {
        val bookType = AppConfig.ImportGroupType.BOOK_SOURCE
        val rssType = AppConfig.ImportGroupType.RSS_SOURCE
        assertFalse("The unset preference must default to OFF", AppConfig.importRememberGroup)
        val first = url("group/default-off")
        withImport(false, listOf(source(false, first))) { host ->
            host.group(null, false)
            host.setGroup("Once", false)
            assertNull(AppConfig.importLastGroup(bookType))
            host.click(R.id.tv_ok)
            await("One-time replacement group was not imported") { storedGroup(false, first) == "Once" }
        }
        val second = url("group/remember-add")
        withImport(true, listOf(source(true, second))) { host ->
            host.group(null, false)
            host.menu(R.id.menu_remember_source_group)
            assertTrue(AppConfig.importRememberGroup)
            host.setGroup("Rss add", true)
            assertEquals("Rss add", AppConfig.importLastGroup(rssType))
            assertTrue(AppConfig.importLastGroupAdd(rssType))
            assertNull(AppConfig.importLastGroup(bookType))
            host.click(R.id.tv_ok)
            await("Remembered add group was not applied") {
                storedGroup(true, second) == "Original,Rss add"
            }
        }
        val third = url("group/book-separate")
        withImport(false, listOf(source(false, third))) { host ->
            host.group(null, false)
            host.setGroup("Book replace", false)
            assertEquals("Book replace", AppConfig.importLastGroup(bookType))
            assertFalse(AppConfig.importLastGroupAdd(bookType))
            assertEquals("Rss add", AppConfig.importLastGroup(rssType))
            assertTrue(AppConfig.importLastGroupAdd(rssType))
            host.click(R.id.tv_ok)
            await("Book group was not applied") {
                storedGroup(false, third) == "Book replace"
            }
        }
        val fourth = url("group/rss-keeps-own")
        withImport(true, listOf(source(true, fourth))) { host ->
            host.group("Rss add", true)
            host.inspectGroupDialog("Rss add", true)
            screenshot("source-remembered-group-rss")
            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
            host.menu(R.id.menu_remember_source_group)
            host.group(null, false)
            assertFalse(AppConfig.importRememberGroup)
            assertNull(AppConfig.importLastGroup(bookType))
            assertNull(AppConfig.importLastGroup(rssType))
            assertFalse(AppConfig.importLastGroupAdd(bookType))
            assertFalse(AppConfig.importLastGroupAdd(rssType))
            host.click(R.id.tv_ok)
            await("Disabling memory must preserve the source's own group") {
                storedGroup(true, fourth) == "Original"
            }
        }
        withImport(false, listOf(source(false, url("group/after-disable")))) { host ->
            host.group(null, false)
            host.menu(R.id.menu_remember_source_group)
            host.group(null, false)
            assertNull(AppConfig.importLastGroup(bookType))
            host.click(R.id.tv_cancel)
        }
    }

    @Test fun legacyGlobalGroupIsMigratedToPerTypeKeysOnFirstImport() {
        val bookType = AppConfig.ImportGroupType.BOOK_SOURCE
        val rssType = AppConfig.ImportGroupType.RSS_SOURCE
        // 模拟旧版全局分组记忆：仅存旧全局键，新类型键缺失
        prefs.edit()
            .putBoolean(PreferKey.importRememberGroup, true)
            .putString(PreferKey.importLastGroup, "Legacy")
            .putBoolean(PreferKey.importLastGroupAdd, true)
            .commit()
        val bookUrl = url("group/legacy-book")
        withImport(false, listOf(source(false, bookUrl))) { host ->
            host.group("Legacy", true)
            assertEquals("Legacy", AppConfig.importLastGroup(bookType))
            assertTrue(AppConfig.importLastGroupAdd(bookType))
            // 迁移完成后旧全局键应被移除
            assertNull(prefs.getString(PreferKey.importLastGroup, null))
            assertNull(prefs.getString(PreferKey.importLastGroupAdd, null))
            host.click(R.id.tv_cancel)
        }
        val rssUrl = url("group/legacy-rss")
        withImport(true, listOf(source(true, rssUrl))) { host ->
            host.group("Legacy", true)
            assertEquals("Legacy", AppConfig.importLastGroup(rssType))
            assertTrue(AppConfig.importLastGroupAdd(rssType))
            host.click(R.id.tv_cancel)
        }
    }

    @Test fun clearedGroupDoesNotResurrectFromLegacyKeyAfterReopen() {
        val bookType = AppConfig.ImportGroupType.BOOK_SOURCE
        prefs.edit()
            .putBoolean(PreferKey.importRememberGroup, true)
            .putString(PreferKey.importLastGroup, "Legacy")
            .putBoolean(PreferKey.importLastGroupAdd, true)
            .commit()
        val bookUrl = url("group/legacy-clear")
        withImport(false, listOf(source(false, bookUrl))) { host ->
            host.group("Legacy", true)
            host.setGroup("", false)
            assertNull(AppConfig.importLastGroup(bookType))
            host.click(R.id.tv_cancel)
        }
        // 重新打开导入弹窗，分组不应再从旧全局键恢复
        withImport(false, listOf(source(false, url("group/legacy-clear-2")))) { host ->
            host.group(null, false)
            assertNull(AppConfig.importLastGroup(bookType))
            assertFalse(AppConfig.importLastGroupAdd(bookType))
            host.click(R.id.tv_cancel)
        }
    }

    @Test fun legacyGroupDoesNotOverwriteTypeThatKeptOnlyAddFlag() {
        val bookType = AppConfig.ImportGroupType.BOOK_SOURCE
        // 书源类型：组名键已清空、仅保留添加方式键；旧全局分组仍在
        prefs.edit()
            .putBoolean(PreferKey.importRememberGroup, true)
            .putString(PreferKey.importLastGroup, "Legacy")
            .putBoolean(PreferKey.importLastGroupAdd, true)
            .putBoolean(PreferKey.importLastGroupBookSourceAdd, true)
            .commit()
        val bookUrl = url("group/legacy-mixed")
        withImport(false, listOf(source(false, bookUrl))) { host ->
            // 组名不被旧分组覆盖，保留下来的添加方式标志不被改写
            host.group(null, true)
            assertNull(AppConfig.importLastGroup(bookType))
            assertTrue(AppConfig.importLastGroupAdd(bookType))
            host.click(R.id.tv_cancel)
        }
    }

    private fun source(rss: Boolean, url: String, name: String = "Group fixture",
        group: String = "Original", comment: String = "", time: Long = 100): Any =
        if (rss) RssSource(sourceUrl = url, sourceName = name, sourceGroup = group,
            sourceComment = comment, ruleArticles = "article", lastUpdateTime = time)
        else BookSource(bookSourceUrl = url, bookSourceName = name, bookSourceGroup = group,
            bookSourceComment = comment, searchUrl = "/search", lastUpdateTime = time)

    private fun url(path: String) = "https://filter-$id.invalid/$path".also { urls.add(it) }

    private fun storedGroup(rss: Boolean, url: String): String? = if (rss)
        appDb.rssSourceDao.getByKey(url)?.sourceGroup else appDb.bookSourceDao.getBookSource(url)?.bookSourceGroup

    private fun withImport(rss: Boolean, sources: List<Any>, action: (ImportHost) -> Unit) {
        val file = File(context.cacheDir, "source-filter-$id-${files.size}.json")
        files.add(file)
        file.writeText(GSON.toJson(sources))
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileProvider", file)
        val intent = Intent(context, FileAssociationActivity::class.java).apply {
            this.action = Intent.ACTION_SEND
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ActivityScenario.launch<FileAssociationActivity>(intent).use { scenario ->
            val host = ImportHost(scenario, rss)
            host.findParent()
            host.awaitReady()
            try { action(host) } finally { host.closeMenus() }
        }
    }

    private inner class ImportHost(val scenario: ActivityScenario<out FragmentActivity>, val rss: Boolean) {
        lateinit var parent: DialogFragment
        private val book get() = ViewModelProvider(parent)[ImportBookSourceViewModel::class.java]
        private val feed get() = ViewModelProvider(parent)[ImportRssSourceViewModel::class.java]
        fun <T : View> view(id: Int): T = parent.requireView().findViewById(id)
        private fun toolbar() = view<Toolbar>(R.id.tool_bar)
        private fun indices() = (view<RecyclerView>(R.id.recycler_view).adapter as RecyclerAdapter<*, *>).getItems()

        fun findParent() = await("Import dialog missing: rss=$rss") {
            var found: DialogFragment? = null
            scenario.onActivity { activity ->
                found = activity.supportFragmentManager.fragments.filterIsInstance<DialogFragment>()
                    .find { if (rss) it is ImportRssSourceDialog else it is ImportBookSourceDialog }
            }
            found?.also { parent = it } != null
        }

        fun awaitReady() = await("Import dialog not ready: rss=$rss") {
            main { parent.view != null && view<View>(R.id.tv_ok).isEnabled &&
                parent.dialog?.window?.decorView?.hasWindowFocus() == true }
        }

        fun query(query: String, vararg expected: Int) {
            main { view<SearchView>(R.id.source_import_search).setQuery(query, false) }
            assertQuery(query, *expected)
        }

        fun assertQuery(query: String, vararg expected: Int) {
            await("Filter '$query' did not resolve ${expected.toList()}: rss=$rss") {
                main { indices() == expected.toList() }
            }
            main {
                assertEquals(query, view<SearchView>(R.id.source_import_search).query.toString())
                assertEquals(query, if (rss) feed.searchQuery else book.searchQuery)
            }
        }

        fun selection(vararg expected: Boolean) = main {
            assertEquals("Selection must use original indices: rss=$rss", expected.toList(),
                if (rss) feed.selectStatus.toList() else book.selectStatus.toList())
        }

        fun footer(selected: Int, visible: Int, total: Int, all: Boolean) = main {
            assertEquals(context.getString(if (all) R.string.import_unselect_results
                else R.string.import_select_results, selected, visible, total),
                view<TextView>(R.id.tv_footer_left).text.toString())
        }

        fun click(id: Int) { main { assertTrue(view<View>(id).performClick()) } }

        fun rowClick(position: Int, id: Int, longPress: Boolean = false) {
            await("Filtered row $position is not laid out: rss=$rss") {
                main { view<RecyclerView>(R.id.recycler_view).let {
                    !it.hasPendingAdapterUpdates() && it.findViewHolderForAdapterPosition(position) != null
                } }
            }
            main {
                val row = view<RecyclerView>(R.id.recycler_view)
                    .findViewHolderForAdapterPosition(position)!!.itemView.findViewById<View>(id)
                if (longPress) assertTrue(row.performLongClick()) else row.performClick()
            }
        }

        fun original(index: Int) = main {
            checkNotNull(if (rss) feed.originalSourceJson(index) else book.originalSourceJson(index))
        }

        fun editFirstVisibleRow(expected: String, action: (CodeEditActivity, CodeEditor) -> Unit) {
            rowClick(0, R.id.cb_source_name, longPress = true)
            var resumed: CodeEditActivity? = null
            await("Long press did not open the source editor: rss=$rss") {
                main {
                    resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<CodeEditActivity>().firstOrNull()
                    val editor = resumed?.findViewById<CodeEditor>(R.id.editText)
                    editor != null && editor.isEditable && editor.hasWindowFocus() && editor.text.isNotEmpty()
                }
            }
            val activity = checkNotNull(resumed)
            val editor = main { activity.findViewById<CodeEditor>(R.id.editText) }
            try {
                val path = main {
                    assertEquals(expected, editor.text.toString())
                    assertFalse(activity.intent.hasExtra("text"))
                    assertTrue(activity.intent.getBooleanExtra("useTextFile", false))
                    checkNotNull(activity.intent.getStringExtra("textFile"))
                }
                assertEquals(expected, CodeTextTransfer.read(context, path))
                action(activity, editor)
                awaitReady()
                assertFalse("Editor input file leaked: rss=$rss", File(path).exists())
            } finally {
                main {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        editor.text.replace(0, editor.text.length, expected)
                        activity.finish()
                    }
                }
            }
        }

        fun rejectStaleRowAfterQuery(query: String, originalIndex: Int) {
            await("Initial row is not laid out") {
                main { view<RecyclerView>(R.id.recycler_view).let {
                    !it.hasPendingAdapterUpdates() && it.findViewHolderForAdapterPosition(0) != null
                } }
            }
            main {
                val holder = view<RecyclerView>(R.id.recycler_view).findViewHolderForAdapterPosition(0)!!
                view<SearchView>(R.id.source_import_search).setQuery(query, false)
                assertEquals(listOf(originalIndex), indices())
                assertEquals(RecyclerView.NO_POSITION, holder.bindingAdapterPosition)
                holder.itemView.findViewById<View>(R.id.cb_source_name).performClick()
                holder.itemView.performClick()
                holder.itemView.findViewById<View>(R.id.tv_open).performClick()
                parent.childFragmentManager.executePendingTransactions()
                assertTrue(parent.childFragmentManager.fragments.none { it is CodeDialog })
            }
            assertQuery(query, originalIndex)
        }

        fun menu(id: Int) {
            val title = main { toolbar().menu.findItem(id).title.toString() }
            main { toolbar().showOverflowMenu() }
            await("Import overflow missing") { main { toolbar().isOverflowMenuShowing } }
            onData(object : TypeSafeMatcher<Any>() {
                override fun describeTo(description: Description) { description.appendText(title) }
                override fun matchesSafely(item: Any) = item is MenuItem && item.itemId == id
            }).inRoot(isPlatformPopup()).perform(click())
        }

        fun closeMenus() = main {
            if (::parent.isInitialized) parent.view?.findViewById<Toolbar>(R.id.tool_bar)?.dismissPopupMenus()
        }

        fun open(position: Int, originalIndex: Int): CodeDialog {
            rowClick(position, R.id.tv_open)
            var code: CodeDialog? = null
            await("Source code preview missing: rss=$rss") {
                main {
                    code = parent.childFragmentManager.fragments.filterIsInstance<CodeDialog>().firstOrNull()
                    code?.dialog?.window?.decorView?.hasWindowFocus() == true
                }
            }
            return checkNotNull(code).also { main { assertEquals(originalIndex.toString(), it.requestId) } }
        }

        fun recreate() { scenario.recreate(); findParent(); awaitReady() }

        fun awaitFinished() = await("Dismissed import host must finish") {
            scenario.state == Lifecycle.State.DESTROYED
        }

        fun group(expected: String?, add: Boolean) = main {
            assertEquals(expected, if (rss) feed.groupName else book.groupName)
            assertEquals(add, if (rss) feed.isAddGroup else book.isAddGroup)
            val title = expected?.takeIf { it.isNotBlank() }?.let {
                val t = context.getString(R.string.diy_edit_source_group_title, it)
                if (add) "+$t" else t
            } ?: context.getString(R.string.diy_source_group)
            assertEquals(title, toolbar().menu.findItem(R.id.menu_new_group).title.toString())
            assertEquals(AppConfig.importRememberGroup, toolbar().menu.findItem(R.id.menu_remember_source_group).isChecked)
            assertNull(toolbar().menu.findItem(R.id.menu_remember_source_group).icon)
            val menuIds = (0 until toolbar().menu.size()).map { toolbar().menu.getItem(it).itemId }
            assertEquals(menuIds.indexOf(R.id.menu_show_comment) + 1,
                menuIds.indexOf(R.id.menu_remember_source_group))
        }

        fun inspectGroupDialog(expected: String?, add: Boolean) {
            onView(withId(R.id.menu_new_group)).inRoot(isDialog()).perform(click())
            onView(withId(R.id.edit_view)).inRoot(isDialog()).check(matches(withText(expected.orEmpty())))
            onView(withId(R.id.sw_add_group)).inRoot(isDialog()).check(matches(if (add) isChecked() else not(isChecked())))
        }

        fun setGroup(value: String, add: Boolean) {
            val current = main { (if (rss) feed.groupName else book.groupName) to
                (if (rss) feed.isAddGroup else book.isAddGroup) }
            inspectGroupDialog(current.first, current.second)
            onView(withId(R.id.edit_view)).inRoot(isDialog()).perform(replaceText(value))
            if (current.second != add) onView(withId(R.id.sw_add_group)).inRoot(isDialog()).perform(click())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            group(value, add)
        }
    }

    private fun <T> main(action: () -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync { result = action() }
        @Suppress("UNCHECKED_CAST") return result as T
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        assertTrue(message, condition())
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        checkNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
            try {
                File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { bitmap.recycle() }
        }
    }
}
