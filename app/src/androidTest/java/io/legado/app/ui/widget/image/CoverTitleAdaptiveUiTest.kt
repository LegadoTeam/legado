package io.legado.app.ui.widget.image

import android.content.Intent
import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.view.View
import android.widget.NumberPicker
import java.io.File
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.model.BookCover
import io.legado.app.ui.about.AboutActivity
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.config.ConfigTag
import io.legado.app.ui.config.CoverConfigFragment
import io.legado.app.ui.config.CoverFontConfigFragment
import io.legado.app.ui.file.HandleFileActivity
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.R
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.externalFiles
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.lib.theme.accentColor
import org.hamcrest.Matcher
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoverTitleAdaptiveUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = context.defaultSharedPreferences
    private val saved = HashMap(preferences.all)
    private var oldUseDefault = AppConfig.useDefaultCover
    private var scenario: ActivityScenario<AboutActivity>? = null
    private var cover: CoverImageView? = null

    @Before
    fun setUp() {
        preferences.edit()
            .putBoolean(PreferKey.useDefaultCover, false)
            .putBoolean(PreferKey.coverShowName, true)
            .putBoolean(PreferKey.coverShowNameN, true)
            .putBoolean(PreferKey.coverShowAuthor, false)
            .putBoolean(PreferKey.coverShowAuthorN, false)
            .putBoolean(PreferKey.coverHorizontal, false)
            .putBoolean(PreferKey.coverTitleAdaptive, true)
            .putBoolean(PreferKey.coverKeepPunctuation, true)
            .putBoolean(PreferKey.coverCustomFontSize, false)
            .remove(PreferKey.coverFont)
            .putInt(PreferKey.coverTitleLargeSize, 100)
            .putInt(PreferKey.coverTitleSmallSize, 100)
            .putInt(PreferKey.coverAuthorLargeSize, 100)
            .putInt(PreferKey.coverAuthorSmallSize, 100)
            .commit()
        AppConfig.useDefaultCover = false
        BookCover.upDefaultCover()
        scenario = ActivityScenario.launch(AboutActivity::class.java)
        scenario!!.onActivity { activity ->
            val root = FrameLayout(activity)
            val view = CoverImageView(activity)
            root.addView(view, FrameLayout.LayoutParams(240, 320))
            activity.setContentView(root)
            cover = view
            view.load(path = null, name = "适配封面标题ABCDEFG", author = null)
        }
    }

    @After
    fun tearDown() {
        scenario?.close()
        preferences.edit().clear().apply { saved.forEach { (key, value) -> putValue(key, value) } }.commit()
        AppConfig.useDefaultCover = oldUseDefault
        BookCover.upDefaultCover()
    }

    @Test
    fun adaptiveToggleChangesTheActualRenderedCover() {
        for (horizontal in listOf(false, true)) {
            preferences.edit().putBoolean(PreferKey.coverHorizontal, horizontal)
                .putBoolean(PreferKey.coverTitleAdaptive, true).commit()
            instrumentation.runOnMainSync { BookCover.upDefaultCover(); cover!!.invalidate() }
            val adaptive = renderedCover()
            screenshot("cover-title-${if (horizontal) "horizontal" else "vertical"}-on")
            preferences.edit().putBoolean(PreferKey.coverTitleAdaptive, false).commit()
            instrumentation.runOnMainSync { BookCover.upDefaultCover(); cover!!.invalidate() }
            val fixed = renderedCover()
            screenshot("cover-title-${if (horizontal) "horizontal" else "vertical"}-off")
            assertFalse("adaptive setting must change rendered title pixels, horizontal=$horizontal",
                adaptive.contentEquals(fixed))
            assertTrue("both renders contain visible cover pixels", adaptive.any { it != 0 } && fixed.any { it != 0 })
        }
    }

    @Test
    fun customSizesChangeActualPixelsAndDisablingRestoresBothOriginalStyles() {
        for (horizontal in listOf(false, true)) for (adaptive in listOf(false, true)) {
            preferences.edit().putBoolean(PreferKey.coverHorizontal, horizontal)
                .putBoolean(PreferKey.coverTitleAdaptive, adaptive)
                .putBoolean(PreferKey.coverCustomFontSize, false)
                .putBoolean(PreferKey.coverShowAuthor, true)
                .putBoolean(PreferKey.coverShowAuthorN, true).commit()
            val original = renderText("风雪长夜里的第一卷山海传奇", "长名字作者示例")
            preferences.edit().putBoolean(PreferKey.coverCustomFontSize, true)
                .putInt(PreferKey.coverTitleLargeSize, 145).putInt(PreferKey.coverTitleSmallSize, 150)
                .putInt(PreferKey.coverAuthorLargeSize, 130).putInt(PreferKey.coverAuthorSmallSize, 150).commit()
            val changed = renderText("风雪长夜里的第一卷山海传奇", "长名字作者示例")
            assertFalse("custom sizes must change pixels: horizontal=$horizontal adaptive=$adaptive",
                original.contentEquals(changed))
            screenshot("cover-custom-$horizontal-$adaptive")
            preferences.edit().putBoolean(PreferKey.coverCustomFontSize, false).commit()
            val restored = renderText("风雪长夜里的第一卷山海传奇", "长名字作者示例")
            screenshot("cover-original-$horizontal-$adaptive")
            assertArrayEquals("disabled sizes preserve the original style exactly", original, restored)
        }
    }

    @Test
    fun eachTitleAndAuthorSizeReachesHorizontalAndVerticalRendering() {
        val samples = listOf(
            Triple(PreferKey.coverTitleLargeSize, "山海", "作者"),
            Triple(PreferKey.coverTitleSmallSize, "风雪长夜里的第一卷山海传奇天地悠悠", "作者"),
            Triple(PreferKey.coverAuthorLargeSize, "山海", "作者"),
            Triple(PreferKey.coverAuthorSmallSize, "山海", "这是一位名字特别长的作者用来检查字号"),
        )
        for (horizontal in listOf(false, true)) for ((key, title, author) in samples) {
            preferences.edit().putBoolean(PreferKey.coverHorizontal, horizontal)
                .putBoolean(PreferKey.coverTitleAdaptive, true)
                .putBoolean(PreferKey.coverShowAuthor, true)
                .putBoolean(PreferKey.coverShowAuthorN, true)
                .putBoolean(PreferKey.coverCustomFontSize, true).apply {
                    samples.forEach { putInt(it.first, 100) }
                }.commit()
            val original = renderText(title, author)
            preferences.edit().putInt(key, 160).commit()
            val changed = renderText(title, author)
            assertFalse("$key must affect actual pixels: horizontal=$horizontal", original.contentEquals(changed))
        }
    }

    @Test
    fun equalCustomNumbersGiveEqualGlyphGeometryInEveryLayout() {
        for (horizontal in listOf(false, true)) for (adaptive in listOf(false, true)) {
            preferences.edit().putBoolean(PreferKey.coverHorizontal, horizontal)
                .putBoolean(PreferKey.coverTitleAdaptive, adaptive)
                .putBoolean(PreferKey.coverShowAuthor, true)
                .putBoolean(PreferKey.coverShowAuthorN, true)
                .putBoolean(PreferKey.coverCustomFontSize, true)
                .putInt(PreferKey.coverTitleLargeSize, 100).putInt(PreferKey.coverTitleSmallSize, 100)
                .putInt(PreferKey.coverAuthorLargeSize, 100).putInt(PreferKey.coverAuthorSmallSize, 100).commit()
            for (author in listOf(false, true)) {
                fun glyphs(text: String) = glyphBounds(renderText(
                    if (author) "" else text, if (author) text else "", textOnly = true))
                val reference = glyphs("H").single()
                // Android trims spaces before ellipsizing. Its outline can join the final H,
                // so compare that suffix with the same untruncated large-size H + ellipsis.
                val suffix = if (horizontal && author) glyphs("H\u2026").sortedBy { it.left } else emptyList()
                val repeated = glyphs("H ".repeat(if (author) 12 else 6).trim()).let {
                    if (horizontal && author) it.sortedBy { glyph -> glyph.left } else it
                }
                screenshot("cover-equal-glyphs-$horizontal-$adaptive-$author")
                assertTrue("long text must render repeated glyphs", repeated.size >= 3)
                assertTrue("long text retains multiple complete H glyphs", repeated.size - suffix.size >= 2)
                repeated.forEachIndexed { index, glyph ->
                    val expected = if (index >= repeated.size - suffix.size)
                        suffix[index - (repeated.size - suffix.size)] else reference
                    val label = "equal glyph size: horizontal=$horizontal adaptive=$adaptive author=$author"
                    // Fractional baselines and centered alignment can shift raster edges by one pixel.
                    assertTrue("$label width ${expected.width()} vs ${glyph.width()}",
                        kotlin.math.abs(expected.width() - glyph.width()) <= 1)
                    assertTrue("$label height ${expected.height()} vs ${glyph.height()}",
                        kotlin.math.abs(expected.height() - glyph.height()) <= 1)
                }
            }
            screenshot("cover-equal-size-$horizontal-$adaptive")
        }
    }

    private fun glyphBounds(pixels: IntArray): List<Rect> {
        val width = cover!!.width
        val height = pixels.size / width
        val visited = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        val bounds = mutableListOf<Rect>()
        for (start in pixels.indices) {
            if (visited[start] || Color.alpha(pixels[start]) < 128) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            val rect = Rect(start % width, start / width, start % width + 1, start / width + 1)
            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                rect.union(x, y, x + 1, y + 1)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val next = ny * width + nx
                    if (!visited[next] && Color.alpha(pixels[next]) >= 128) {
                        visited[next] = true
                        queue[tail++] = next
                    }
                }
            }
            // Ignore the ellipsis dots in a truncated horizontal author.
            if (rect.height() >= 8) bounds.add(rect)
        }
        return bounds
    }

    @Test
    fun selectedFontChangesTitleAndAuthorPixelsAndDefaultRestoresEveryLayout() {
        val font = File("/system/fonts/NotoSerif-Regular.ttf")
        assertTrue("the emulator provides the serif font fixture", font.isFile)
        val readerFont = ReadBookConfig.textFont
        val readerTitleFont = ReadBookConfig.titleFont
        val systemTypeface = AppConfig.systemTypefaces
        preferences.edit().putBoolean(PreferKey.coverShowAuthor, true)
            .putBoolean(PreferKey.coverShowAuthorN, true).commit()
        for (horizontal in listOf(false, true)) for (adaptive in listOf(false, true)) {
            preferences.edit().putBoolean(PreferKey.coverHorizontal, horizontal)
                .putBoolean(PreferKey.coverTitleAdaptive, adaptive).commit()
            for (author in listOf(false, true)) {
                val title = if (author) "" else "Cover Style ABC"
                val authorName = if (author) "Author ABC" else ""
                preferences.edit().remove(PreferKey.coverFont).commit()
                val original = renderText(title, authorName, textOnly = true)
                preferences.edit().putString(PreferKey.coverFont, font.absolutePath).commit()
                val changed = renderText(title, authorName, textOnly = true)
                assertFalse("selected font reaches horizontal=$horizontal adaptive=$adaptive author=$author",
                    original.contentEquals(changed))
                assertTrue(BookCover.fontCacheKey.isNotEmpty())
                preferences.edit().remove(PreferKey.coverFont).commit()
                assertArrayEquals("default restores the original font and pixels", original,
                    renderText(title, authorName, textOnly = true))
                assertEquals("", BookCover.fontCacheKey)
            }
        }
        assertEquals(readerFont, ReadBookConfig.textFont)
        assertEquals(readerTitleFont, ReadBookConfig.titleFont)
        assertEquals(systemTypeface, AppConfig.systemTypefaces)
    }

    @Test
    fun fontSizeMenuPersistsAllFourPickersAcrossRecreation() {
        scenario?.close()
        scenario = null
        val sizes = listOf(PreferKey.coverTitleLargeSize to R.string.cover_title_large_size,
            PreferKey.coverTitleSmallSize to R.string.cover_title_small_size,
            PreferKey.coverAuthorLargeSize to R.string.cover_author_large_size,
            PreferKey.coverAuthorSmallSize to R.string.cover_author_small_size)
        ActivityScenario.launch<ConfigActivity>(Intent(context, ConfigActivity::class.java)
            .putExtra("configTag", ConfigTag.COVER_CONFIG)).use { settings ->
            lateinit var owner: ConfigActivity
            settings.onActivity {
                owner = it
                (it.supportFragmentManager.findFragmentByTag(ConfigTag.COVER_CONFIG) as CoverConfigFragment)
                    .scrollToPreference(ConfigTag.COVER_FONT_CONFIG)
            }
            onView(withText(R.string.cover_font_config)).perform(click())
            scrollCoverStylePreference(PreferKey.coverCustomFontSize)
            onView(withText(R.string.cover_custom_font_size)).perform(click())
            sizes.forEachIndexed { index, (key, label) ->
                scrollCoverStylePreference(key)
                onView(withText(label)).perform(click())
                onView(withId(R.id.number_picker)).perform(object : ViewAction {
                    override fun getDescription() = "select cover font percentage"
                    override fun getConstraints(): Matcher<View> = isAssignableFrom(NumberPicker::class.java)
                    override fun perform(uiController: UiController, view: View) {
                        (view as NumberPicker).value = 110 + index * 10
                        uiController.loopMainThreadUntilIdle()
                    }
                })
                onView(withId(android.R.id.button1)).perform(click())
            }
            var before: ConfigActivity? = null
            instrumentation.runOnMainSync {
                before = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<ConfigActivity>().single()
                before!!.recreate()
            }
            val restored = awaitSettingsPage(ConfigTag.COVER_FONT_CONFIG) {
                val page = it.supportFragmentManager.findFragmentByTag(ConfigTag.COVER_FONT_CONFIG)
                it !== before && page is CoverFontConfigFragment && page.isResumed
            }
            assertTrue(preferences.getBoolean(PreferKey.coverCustomFontSize, false))
            sizes.forEachIndexed { index, (key, _) -> assertEquals(110 + index * 10, preferences.getInt(key, 0)) }
            screenshot("cover-font-settings-restored")
            // In two-pane mode the scenario owns the recreated page itself. Otherwise
            // wait for the parent to finish restarting before ActivityScenario.close().
            if (before !== owner) {
                instrumentation.runOnMainSync { restored.finish() }
                awaitSettingsPage(ConfigTag.COVER_CONFIG) {
                    val page = it.supportFragmentManager.findFragmentByTag(ConfigTag.COVER_CONFIG)
                    it === owner && page is CoverConfigFragment && page.isResumed
                }
                screenshot("cover-font-settings-returned")
            }
        }
    }

    private fun awaitSettingsPage(tag: String, matches: (ConfigActivity) -> Boolean): ConfigActivity {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (SystemClock.uptimeMillis() < deadline) {
            var page: ConfigActivity? = null
            instrumentation.runOnMainSync {
                page = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<ConfigActivity>().firstOrNull {
                        it.hasWindowFocus() && matches(it)
                    }
            }
            page?.let { return it }
            SystemClock.sleep(50)
        }
        throw AssertionError("Settings page did not resume and regain focus: $tag")
    }

    private fun renderText(title: String, author: String, textOnly: Boolean = false): IntArray {
        instrumentation.runOnMainSync {
            BookCover.upDefaultCover()
            cover!!.load(path = null, name = title, author = author)
            cover!!.invalidate()
        }
        val field = CoverImageView::class.java.getDeclaredField("currentNameBitmap").apply { isAccessible = true }
        val deadline = SystemClock.uptimeMillis() + 5000
        while (SystemClock.uptimeMillis() < deadline) {
            var pixels: IntArray? = null
            instrumentation.runOnMainSync {
                val view = cover!!
                if (view.width <= 0 || view.height <= 0) return@runOnMainSync
                val expected = coverBitmapCacheKey(title, author, view.width, view.height,
                    BookCover.drawBookNameHorizontal, BookCover.drawBookAuthor,
                    context.backgroundColor, context.accentColor, BookCover.adaptiveTitleSize,
                    BookCover.fontSizes, BookCover.fontCacheKey)
                // The text cache can be ready while Glide is still loading the cover background.
                val ready = view.drawable != null && (field.get(view) as? Pair<*, *>)?.first == expected
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                if (ready) pixels = if (textOnly)
                    ((field.get(view) as Pair<*, *>).second as Bitmap).getPixels() else bitmap.getPixels()
                bitmap.recycle()
            }
            if (pixels != null) return pixels!!
            SystemClock.sleep(50)
        }
        error("requested cover settings did not render")
    }

    @Test
    fun recordCoverPreferencesCopyBothSelectedImagesThroughTheActivityResult() {
        scenario?.close()
        scenario = null
        preferences.edit().remove(PreferKey.readRecordCover).remove(PreferKey.readRecordCoverDark).commit()
        val image = File.createTempFile("record-cover-selection", ".png", context.cacheDir)
        Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(49, 123, 191))
            image.outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) }
            recycle()
        }
        val existing = File(context.externalFiles, "covers").listFiles()?.map { it.name }.orEmpty().toSet()
        val copied = mutableSetOf<File>()
        var selections = 0
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className != HandleFileActivity::class.java.name) return null
                assertEquals(HandleFileContract.IMAGE, intent.getIntExtra("mode", -1))
                selections++
                val result = Intent().setData(FileProvider.getUriForFile(
                    context, "${context.packageName}.fileProvider", image))
                    .putExtra("value", intent.getStringExtra("value"))
                // A recreated contract has no transient requestCode; the persisted value still routes the result.
                val restoredResult = HandleFileContract().parseResult(Activity.RESULT_OK, result)
                assertEquals(0, restoredResult.requestCode)
                assertEquals(result.data, restoredResult.uri)
                assertEquals(intent.getStringExtra("value"), restoredResult.value)
                assertTrue(restoredResult.value in listOf(PreferKey.readRecordCover, PreferKey.readRecordCoverDark))
                return Instrumentation.ActivityResult(Activity.RESULT_OK, result)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch<ConfigActivity>(Intent(context, ConfigActivity::class.java)
                .putExtra("configTag", ConfigTag.COVER_CONFIG)).use { settings ->
                for ((key, label) in listOf(PreferKey.readRecordCover to R.string.read_record_cover_day,
                    PreferKey.readRecordCoverDark to R.string.read_record_cover_night)) {
                    settings.onActivity {
                        (it.supportFragmentManager.findFragmentByTag(ConfigTag.COVER_CONFIG) as CoverConfigFragment)
                            .scrollToPreference(key)
                    }
                    onView(withText(label)).perform(click())
                    val deadline = SystemClock.uptimeMillis() + 5000
                    while (preferences.getString(key, null) == null && SystemClock.uptimeMillis() < deadline) {
                        instrumentation.waitForIdleSync()
                        SystemClock.sleep(50)
                    }
                    val path = checkNotNull(preferences.getString(key, null))
                    val file = File(path)
                    if (file.name !in existing) copied.add(file)
                    assertEquals(File(context.externalFiles, "covers"), file.parentFile)
                    assertArrayEquals(image.readBytes(), file.readBytes())
                }
                assertEquals(2, selections)
                screenshot("reading-history-cover-settings")
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            copied.forEach { it.delete() }
            image.delete()
        }
    }

    @Test
    fun coverSettingsToggleUpdatesRuntimeImmediately() {
        scenario?.close()
        scenario = null
        ActivityScenario.launch<ConfigActivity>(Intent(context, ConfigActivity::class.java)
            .putExtra("configTag", ConfigTag.COVER_FONT_CONFIG)).use {
            scrollCoverStylePreference(PreferKey.coverTitleAdaptive)
            onView(withText(R.string.cover_title_adaptive)).perform(click())
            assertFalse(preferences.getBoolean(PreferKey.coverTitleAdaptive, true))
            assertFalse(BookCover.adaptiveTitleSize)
            screenshot("cover-title-setting-off")
            onView(withText(R.string.cover_title_adaptive)).perform(click())
            assertTrue(preferences.getBoolean(PreferKey.coverTitleAdaptive, false))
            assertTrue(BookCover.adaptiveTitleSize)
            screenshot("cover-title-setting-on")
        }
    }

    private fun scrollCoverStylePreference(key: String) {
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ConfigActivity>().single()
            (activity.supportFragmentManager.findFragmentByTag(ConfigTag.COVER_FONT_CONFIG)
                as CoverFontConfigFragment).scrollToPreference(key)
        }
        instrumentation.waitForIdleSync()
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun renderedCover(): IntArray {
        Thread.sleep(1500)
        repeat(40) {
            var pixels: IntArray? = null
            instrumentation.runOnMainSync {
                val view = cover!!
                if (view.width <= 0 || view.height <= 0) return@runOnMainSync
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                pixels = bitmap.getPixels()
                bitmap.recycle()
            }
            if (pixels?.any { it != 0 } == true) return pixels!!
            Thread.sleep(100)
        }
        error("cover did not render")
    }

    private fun Bitmap.getPixels(): IntArray {
        val values = IntArray(width * height)
        getPixels(values, 0, width, 0, 0, width, height)
        return values
    }
}

private fun SharedPreferences.Editor.putValue(key: String, value: Any?) {
    when (value) {
        is Boolean -> putBoolean(key, value)
        is Int -> putInt(key, value)
        is Long -> putLong(key, value)
        is Float -> putFloat(key, value)
        is String -> putString(key, value)
        is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
    }
}
