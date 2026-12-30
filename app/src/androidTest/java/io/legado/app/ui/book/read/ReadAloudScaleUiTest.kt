package io.legado.app.ui.book.read

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.Rect
import android.os.SystemClock
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.ImageView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.preference.SeekBarPreference
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.CoverRotationController
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.coverBoundsOnScreenWithoutRotation
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.TextFile
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.book.read.config.ClickActionConfigDialog
import io.legado.app.ui.book.read.config.ReadAloudControlsDialog
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.dpToPx
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Actual reader layout and touch bounds; this fixture does not test service lifecycle. */
@RunWith(AndroidJUnit4::class)
class ReadAloudScaleUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefs = context.defaultSharedPreferences
    private val savedMenuHelp = LocalConfig.all["readMenuHelpVersion"]
    private val savedPrefs = listOf(PreferKey.readAloudControlsPause, PreferKey.readAloudControlsSize,
        PreferKey.readAloudControlsRealtime, PreferKey.readAloudControlsPosition,
        PreferKey.readAloudControlsAutoHide,
        PreferKey.readAloudControlsDrag, PreferKey.readAloudControlsDock, PreferKey.readAloudControlsOpacity,
        PreferKey.readAloudControlsX, PreferKey.readAloudControlsY, "readAloudControlsWidth",
        PreferKey.readAloudControlsImmersive, PreferKey.coverRotation)
        .associateWith { prefs.all[it] }
    private val savedRunning = BaseReadAloudService.isRun
    private val savedPaused = BaseReadAloudService.pause
    private val savedFollowing = BaseReadAloudService.followReadAloudPosition
    private val savedNightMode = AppCompatDelegate.getDefaultNightMode()
    private var scenario: ActivityScenario<ReadBookActivity>? = null
    private var book: Book? = null
    private var textFile: File? = null

    @Before fun setUp() {
        prefs.edit().putBoolean(PreferKey.readAloudControlsPause, true)
            // This fixture measures controls; independent follow/visibility behavior is tested separately.
            .putBoolean(PreferKey.readAloudControlsRealtime, false)
            .putBoolean(PreferKey.readAloudControlsPosition, true)
            .putBoolean(PreferKey.readAloudControlsAutoHide, false)
            .putBoolean(PreferKey.readAloudControlsDrag, false)
            .putBoolean(PreferKey.readAloudControlsDock, false)
            // 本文件测的是长条/正圆样式，胶囊样式由 capsuleStyle... 用例单独覆盖
            .putBoolean(PreferKey.readAloudControlsImmersive, false)
            .remove("readAloudControlsWidth").remove(PreferKey.readAloudControlsOpacity).commit()
        LocalConfig.edit().putInt("readMenuHelpVersion", 1).commit()
        val file = File.createTempFile("aloud-menu-", ".txt", context.cacheDir).also { textFile = it }
        file.writeText((0..60).joinToString("\n") { "Reader content line $it for the playback menu regression." })
        val fixture = Book(bookUrl = file.absolutePath, originName = file.name, name = file.name,
            charset = "UTF-8", type = BookType.local or BookType.text, totalChapterNum = 1)
            .apply { setPageAnim(PageAnim.noAnim) }
        book = fixture
        appDb.bookDao.insert(fixture)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = fixture.bookUrl, url = "aloud-menu-chapter",
            title = "Playback controls", start = 0L, end = file.length()))
        scenario = ActivityScenario.launch(Intent(context, ReadBookActivity::class.java)
            .putExtra("bookUrl", fixture.bookUrl))
        scenario!!.onActivity { activity ->
            activity.supportFragmentManager.fragments.filterIsInstance<ClickActionConfigDialog>()
                .forEach { it.view?.findViewById<View>(R.id.iv_close)?.performClick() }
        }
        await("reader content") {
            ReadBook.book?.bookUrl == fixture.bookUrl && ReadBook.curTextChapter?.isCompleted == true &&
                !it.findViewById<ReadView>(R.id.read_view).curPage.textPage.isMsgPage && it.bottomDialog == 0
        }
    }

    @After fun tearDown() {
        instrumentation.runOnMainSync {
            playbackFlag("isRun", savedRunning)
            playbackFlag("pause", savedPaused)
            if (savedFollowing) BaseReadAloudService.restoreReadAloudFollow()
            else BaseReadAloudService.detachReadAloudFollow()
        }
        scenario?.close()
        book?.let {
            appDb.bookChapterDao.delByBook(it.bookUrl)
            appDb.bookDao.delete(it)
        }
        textFile?.delete()
        TextFile.clear()
        LocalConfig.edit().apply {
            if (savedMenuHelp == null) remove("readMenuHelpVersion")
            else putInt("readMenuHelpVersion", savedMenuHelp as Int)
        }.commit()
        instrumentation.runOnMainSync { AppCompatDelegate.setDefaultNightMode(savedNightMode) }
        prefs.edit().apply {
            savedPrefs.forEach { (key, value) ->
                when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Float -> putFloat(key, value)
                }
            }
        }.commit()
    }

    @Test fun widthControlsWholeBarAndCircleWithMatchingTouchBounds() {
        val evidence = StringBuilder()
        for (selectedWidth in listOf(null, 288, 144, 120, 432)) {
            val widthDp = selectedWidth ?: 196
            prefs.edit().apply {
                if (selectedWidth == null) {
                    remove(PreferKey.readAloudControlsSize)
                    remove(PreferKey.readAloudControlsWidth)
                } else {
                    putInt(PreferKey.readAloudControlsWidth, selectedWidth)
                }
            }.commit()
            if (selectedWidth == null) {
                assertEquals("Unset width uses the new 196dp default", 196, readAloudControlWidth(prefs))
            }
            scenario!!.onActivity {
                playbackFlag("isRun", true)
                BaseReadAloudService.detachReadAloudFollow()
                it.showReadAloudControls()
            }
            await("position bar visible") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
            screenshot("aloud-scale-position-$widthDp")
            var expectedHeight = 0
            val bounds = Rect()
            val clicks = IntArray(2)
            scenario!!.onActivity { activity ->
                val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
                val density = activity.resources.displayMetrics.density
                val parent = bar.parent as View
                val expectedWidth = minOf(
                    widthDp.dpToPx(),
                    (parent.width - 32.dpToPx()).coerceAtLeast(120.dpToPx()),
                )
                expectedHeight = (expectedWidth / .74f / 6f).roundToInt()
                evidence.appendLine("requested=$widthDp actual=${bar.width}x${bar.height} expected=${expectedWidth}x$expectedHeight")
                File(context.getExternalFilesDir("ui-regression"), "aloud-scale-bounds.txt").writeText(evidence.toString())
                assertEquals("Long control must use the selected total width", expectedWidth, bar.width)
                assertEquals("Height follows the control's width/height ratio", expectedHeight, bar.height)
                assertEquals(1f, bar.scaleX, 0f)
                assertEquals(1f, bar.scaleY, 0f)
                // 内容尺寸跟着实际宽度走：同样实际宽度要和首版（用户宽度 288 → 实际 213dp）一样大
                val contentScale = expectedWidth.toFloat() / (213 * density)
                val compact = contentScale < .65f
                val icon = activity.findViewById<View>(R.id.iv_back_to_speech)
                val firstLabel = activity.findViewById<TextView>(R.id.tv_back_to_speech)
                if (compact) {
                    assertEquals("Icons give way when the content would be too small",
                        View.GONE, icon.visibility)
                } else {
                    assertEquals("Icon keeps the 20dp it had at the same actual width",
                        View.VISIBLE, icon.visibility)
                    val iconDp = icon.layoutParams.width / density
                    assertTrue("Icon size follows the actual width: $iconDp dp",
                        kotlin.math.abs(iconDp - 20f * contentScale) <= 1f)
                }
                val expectedTextPx = (if (compact) 19f else 14f) * contentScale * density
                assertEquals("Label keeps its size at the same actual width",
                    expectedTextPx, firstLabel.textSize, 1f)
                assertTrue(bar.getGlobalVisibleRect(bounds))
                // An odd width can be centered on a half pixel; visible integer bounds round outward.
                val globalTransform = Matrix()
                bar.transformMatrixToGlobal(globalTransform)
                val transformedBounds = RectF(0f, 0f, bar.width.toFloat(), bar.height.toFloat())
                globalTransform.mapRect(transformedBounds)
                val expectedBounds = Rect().also { transformedBounds.roundOut(it) }
                assertEquals("The complete transformed control must remain visible", expectedBounds, bounds)
                listOf(R.id.ll_back_to_speech, R.id.ll_read_from_here).forEachIndexed { index, id ->
                    val action = activity.findViewById<View>(id)
                    val label = if (index == 0) R.string.back_to_speaking_position else R.string.read_aloud_from_here
                    assertEquals("The action retains its full accessible label even without the icon",
                        activity.getString(label), action.contentDescription.toString())
                    action.setOnClickListener { clicks[index]++ }
                }
                for (id in listOf(R.id.tv_back_to_speech, R.id.tv_read_from_here)) {
                    val text = activity.findViewById<TextView>(id)
                    val layout = checkNotNull(text.layout)
                    val label = if (id == R.id.tv_back_to_speech) R.string.read_aloud_back_short
                        else R.string.read_aloud_here_short
                    assertEquals(activity.getString(label), text.text.toString())
                    assertEquals("Each label must use a single line", 1, layout.lineCount)
                    assertEquals("The entire label must fit", text.text.length, layout.getLineEnd(0))
                    assertTrue("Text must fit vertically", layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                    for (line in 0 until layout.lineCount) {
                        assertEquals("Action text must remain complete", 0, layout.getEllipsisCount(line))
                        assertTrue("Action text must fit horizontally",
                            layout.getLineWidth(line) <= text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1)
                    }
                }
            }
            tap(bounds.left + bounds.width() * .25f, bounds.exactCenterY())
            tap(bounds.left + bounds.width() * .75f, bounds.exactCenterY())
            tap(bounds.exactCenterX(), bounds.top - 3f)
            scenario!!.onActivity {
                assertEquals("Only the first visible action should receive its tap", 1, clicks[0])
                assertEquals("Only the second visible action should receive its tap", 1, clicks[1])
                it.findViewById<ReadMenu>(R.id.read_menu).runMenuOut(anim = false)
            }
            for (paused in listOf(false, true)) {
                scenario!!.onActivity {
                    playbackFlag("pause", paused)
                    BaseReadAloudService.restoreReadAloudFollow()
                    it.showReadAloudControls()
                }
                await("pause control visible") { it.findViewById<View>(R.id.iv_pause_aloud).isShown }
                screenshot("aloud-scale-circle-$widthDp-$paused")
                scenario!!.onActivity { activity ->
                    val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
                    val pause = activity.findViewById<ImageView>(R.id.iv_pause_aloud)
                    assertEquals("Circle follows the same scale", expectedHeight, bar.width)
                    assertEquals(expectedHeight, bar.height)
                    assertEquals(expectedHeight, pause.width)
                    assertEquals(expectedHeight, pause.height)
                    assertCircleIconPixels(pause, "aloud-scale-icon-$widthDp-$paused", evidence)
                }
            }
        }
        File(context.getExternalFilesDir("ui-regression"), "aloud-scale-bounds.txt").writeText(evidence.toString())
    }

    @Test fun transparentBackgroundKeepsActionsLegibleWhenTogglingPositionControls() {
        prefs.edit().putBoolean(PreferKey.qualityVisual, true)
            .putInt(PreferKey.readAloudControlsOpacity, 0)
            .putBoolean(PreferKey.readAloudControlsPause, false).commit()
        scenario!!.onActivity { activity ->
            playbackFlag("isRun", true)
            playbackFlag("pause", true)
            BaseReadAloudService.detachReadAloudFollow()
            activity.showReadAloudControls()
        }
        await("position controls visible") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
        prefs.edit().putBoolean(PreferKey.readAloudControlsPosition, false).commit()
        await("position controls hidden") { !it.findViewById<View>(R.id.read_aloud_float_bar_container).isVisible }
        // The preference listener must restore the bar without reopening the reader or resuming.
        prefs.edit().putBoolean(PreferKey.readAloudControlsPosition, true).commit()
        await("position controls restored") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
        screenshot("aloud-transparent-restored")
        scenario!!.onActivity {
            assertTrue(BaseReadAloudService.pause)
            assertFalse(BaseReadAloudService.followReadAloudPosition)
            assertFalse(it.findViewById<View>(R.id.iv_pause_aloud).isShown)
        }
        // 背景透明度 0：图标和文字本身必须完全不透明，且不再各自带色块
        assertActionsHaveNoOwnBackdrop(0)
        // 默认背景不透明度：同样不带独立底色，靠背景本身保证可读
        prefs.edit().putInt(PreferKey.readAloudControlsOpacity, 90).commit()
        await("default opacity applied") { activity ->
            Color.alpha(
                (activity.findViewById<View>(R.id.read_aloud_float_bar_container).background
                    as GradientDrawable).color!!.defaultColor) == 229
        }
        screenshot("aloud-transparent-default-opacity")
        assertActionsHaveNoOwnBackdrop(229)
        // 深浅正文各留一张证据：正文颜色由主题决定，浮窗只保证自身可读
        prefs.edit().putInt(PreferKey.readAloudControlsOpacity, 0).commit()
        instrumentation.runOnMainSync {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        }
        instrumentation.waitForIdleSync()
        await("dark reader content") {
            val configuration = it.resources.configuration
            configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES &&
                ReadBook.book != null && ReadBook.curTextChapter?.isCompleted == true &&
                !it.findViewById<ReadView>(R.id.read_view).curPage.textPage.isMsgPage && it.bottomDialog == 0
        }
        scenario!!.onActivity { activity ->
            playbackFlag("isRun", true)
            playbackFlag("pause", true)
            BaseReadAloudService.detachReadAloudFollow()
            activity.showReadAloudControls()
        }
        await("dark position controls visible") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
        screenshot("aloud-transparent-dark-body")
        assertActionsHaveNoOwnBackdrop(0)
        prefs.edit().putInt(PreferKey.readAloudControlsOpacity, 90).commit()
        await("dark default opacity applied") { activity ->
            Color.alpha(
                (activity.findViewById<View>(R.id.read_aloud_float_bar_container).background
                    as GradientDrawable).color!!.defaultColor) == 229
        }
        screenshot("aloud-transparent-default-opacity-dark-body")
        assertActionsHaveNoOwnBackdrop(229)
    }

    /**
     * 长条样式不给图标和文字单独的底色或阴影，但质感开启时外框统一使用胶囊 8dp 阴影；
     * 可读性仍靠「背景不透明度」，所以这里同时检查外框阴影和背景 alpha，以及图标/文字没有额外色块。
     */
    private fun assertActionsHaveNoOwnBackdrop(expectedBackgroundAlpha: Int) {
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            assertEquals(1f, bar.alpha, 0f)
            assertEquals(8.dpToPx().toFloat(), bar.elevation, 0f)
            assertEquals(expectedBackgroundAlpha,
                Color.alpha((bar.background as GradientDrawable).color!!.defaultColor))
            for (id in listOf(R.id.iv_back_to_speech, R.id.iv_read_from_here)) {
                val icon = activity.findViewById<ImageView>(id)
                assertTrue("Icon stays visible", icon.isShown)
                assertNull("Icon keeps no independent backdrop", icon.background)
                assertTrue("Icon keeps a tappable area", icon.width > 0 && icon.height > 0)
            }
            for (id in listOf(R.id.tv_back_to_speech, R.id.tv_read_from_here)) {
                val label = activity.findViewById<TextView>(id)
                assertTrue("Label stays visible", label.isShown)
                assertEquals("Label text keeps full opacity", 255, Color.alpha(label.currentTextColor))
                assertEquals("Label keeps no shadow", 0f, label.shadowRadius, 0f)
                val spans = (label.text as? Spanned)?.getSpans(
                    0, label.text.length, BackgroundColorSpan::class.java)
                assertTrue("Label keeps no independent backdrop", spans.isNullOrEmpty())
                assertTrue("Label keeps a tappable area", label.width > 0 && label.height > 0)
            }
        }
    }

    @Test fun rotatingCoverKeepsItsReturnTargetAfterLayout() {
        prefs.edit().putBoolean(PreferKey.readAloudControlsImmersive, true)
            .putBoolean(PreferKey.coverRotation, true)
            .putFloat(PreferKey.readAloudControlsX, .93f)
            .putFloat(PreferKey.readAloudControlsY, .75f).commit()
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            playbackFlag("pause", true)
            BaseReadAloudService.restoreReadAloudFollow()
            it.showReadAloudControls()
        }
        await("collapsed capsule before return") {
            val cover = it.findViewById<View>(R.id.iv_capsule_cover)
            val bar = it.findViewById<View>(R.id.read_aloud_float_bar_container)
            cover.isShown && cover.width > 0 && bar.width <= bar.height + 8.dpToPx() &&
                it.findViewById<View>(R.id.iv_capsule_pause).alpha == 0f
        }
        val frame = CountDownLatch(1)
        val evidence = StringBuilder()
        var started = false
        var expanded = false
        var targetError = Float.POSITIVE_INFINITY
        var diameterError = Float.POSITIVE_INFINITY
        var handoffCenterX = 0f
        var handoffCenterY = 0f
        var handoffDiameter = 0f
        val animationsEnabled = android.os.Build.VERSION.SDK_INT >= 26 &&
            ValueAnimator.areAnimatorsEnabled()
        scenario!!.onActivity { activity ->
            val cover = activity.findViewById<View>(R.id.iv_capsule_cover)
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            val field = ReadBookActivity::class.java.getDeclaredField("aloudControls\$delegate")
            field.isAccessible = true
            val controls = (field.get(activity) as Lazy<*>).value as ReadAloudControls
            controls.pauseRotationForTransition()
            controls.setCoverRotationAngle(0f)
            val origin = cover.displayBoundsOnScreen()
            val originCenterX = origin[0] + origin[2] / 2f
            val originCenterY = origin[1] + origin[3] / 2f
            for (angle in listOf(0f, 90f, 180f, 270f)) {
                controls.setCoverRotationAngle(angle)
                val bounds = cover.displayBoundsOnScreen()
                assertEquals("Rotation keeps cover centre X", originCenterX,
                    bounds[0] + bounds[2] / 2f, 1f)
                assertEquals("Rotation keeps cover centre Y", originCenterY,
                    bounds[1] + bounds[3] / 2f, 1f)
                assertEquals("Rotation keeps cover diameter", origin[2], bounds[2], 1f)
                assertEquals("Rotation keeps cover height", origin[3], bounds[3], 1f)
                evidence.appendLine("angle=$angle target=${bounds.contentToString()}")
            }
            val collapsedWidth = bar.width
            val animatorField = ReadAloudControls::class.java.getDeclaredField("returnCoverAnimator")
            animatorField.isAccessible = true
            controls.onReturnFromImmersive()
            val size = 180.dpToPx()
            controls.animateCoverReturn(intArrayOf(20, 80, size, size), 270f)
            bar.doOnPreDraw {
                expanded = bar.width > collapsedWidth
                val animator = animatorField.get(controls) as? ValueAnimator
                val ghost = if (animator != null) controls.returnGhostView else null
                started = cover.alpha == 0f && animator != null && ghost != null
                if (animator != null && ghost != null) {
                    // Seek to the last frame before cleanup, then compare display bounds and centres.
                    animator.currentPlayTime = animator.duration
                    val parent = IntArray(2).also((bar.parent as View)::getLocationOnScreen)
                    val target = cover.displayBoundsOnScreen()
                    val targetCenterX = target[0] + target[2] / 2f
                    val targetCenterY = target[1] + target[3] / 2f
                    val ghostCenterX = parent[0] + ghost.x + ghost.width / 2f
                    val ghostCenterY = parent[1] + ghost.y + ghost.height / 2f
                    val dx = ghostCenterX - targetCenterX
                    val dy = ghostCenterY - targetCenterY
                    handoffCenterX = targetCenterX
                    handoffCenterY = targetCenterY
                    handoffDiameter = target[2]
                    targetError = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    diameterError = kotlin.math.abs(ghost.width - target[2]).toFloat()
                    evidence.appendLine("expanded=${target.contentToString()} ghost=${ghost.width} dx=$dx dy=$dy diameterDelta=$diameterError")
                    animator.end()
                }
                frame.countDown()
            }
            bar.invalidate()
        }
        assertTrue(frame.await(5, TimeUnit.SECONDS))
        assertTrue("The target must be measured after the capsule expands", expanded)
        if (animationsEnabled) {
            assertTrue("Overlay should take over while the real cover is hidden", started)
            assertTrue("Return centre differs by $targetError px", targetError <= 1f)
            assertTrue("Return diameter differs by $diameterError px", diameterError <= 1f)
        }
        await("cover restored after return") {
            val cover = it.findViewById<View>(R.id.iv_capsule_cover)
            cover.isShown && cover.alpha == 1f
        }
        if (animationsEnabled) {
            scenario!!.onActivity { activity ->
                val cover = activity.findViewById<View>(R.id.iv_capsule_cover)
                val finalBounds = cover.displayBoundsOnScreen()
                val finalCenterX = finalBounds[0] + finalBounds[2] / 2f
                val finalCenterY = finalBounds[1] + finalBounds[3] / 2f
                assertEquals("Final cover centre X matches handoff", handoffCenterX, finalCenterX, 1f)
                assertEquals("Final cover centre Y matches handoff", handoffCenterY, finalCenterY, 1f)
                assertEquals("Final cover diameter matches handoff", handoffDiameter, finalBounds[2], 1f)
            }
        }
        screenshot("aloud-capsule-return")
        scenario!!.onActivity {
            var checks = 0
            val controller = CoverRotationController(View(it), isPlaying = { checks++; false })
            try {
                controller.setObscured(true)
                controller.setSuspended(false)
                controller.sync()
                assertEquals(0, checks)
                controller.setObscured(false)
                assertEquals(1, checks)
            } finally {
                controller.dispose()
            }
        }
        evidence.appendLine("overlay=$started restored=true hiddenPlaybackChecks=0")
        File(context.getExternalFilesDir("ui-regression"), "aloud-capsule-return.txt")
            .writeText(evidence.toString())
    }

    @Test fun preExpandedCoverUsesDisplayedCoverForReturnHandoff() {
        prefs.edit().putBoolean(PreferKey.readAloudControlsImmersive, true)
            .putBoolean(PreferKey.coverRotation, true)
            .putFloat(PreferKey.readAloudControlsX, .93f)
            .putFloat(PreferKey.readAloudControlsY, .75f).commit()
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            playbackFlag("pause", true)
            BaseReadAloudService.restoreReadAloudFollow()
            it.showReadAloudControls()
        }
        await("collapsed capsule before pre-expand") {
            val cover = it.findViewById<View>(R.id.iv_capsule_cover)
            val bar = it.findViewById<View>(R.id.read_aloud_float_bar_container)
            cover.isShown && cover.width > 0 && bar.width <= bar.height + 8.dpToPx() &&
                it.findViewById<View>(R.id.iv_capsule_pause).alpha == 0f
        }
        val frame = CountDownLatch(1)
        val evidence = StringBuilder()
        var started = false
        var targetError = Float.POSITIVE_INFINITY
        var diameterError = Float.POSITIVE_INFINITY
        val animationsEnabled = android.os.Build.VERSION.SDK_INT >= 26 &&
            ValueAnimator.areAnimatorsEnabled()
        scenario!!.onActivity { activity ->
            val cover = activity.findViewById<View>(R.id.iv_capsule_cover)
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            val field = ReadBookActivity::class.java.getDeclaredField("aloudControls\$delegate")
            field.isAccessible = true
            val controls = (field.get(activity) as Lazy<*>).value as ReadAloudControls
            val animatorField = ReadAloudControls::class.java.getDeclaredField("returnCoverAnimator")
            animatorField.isAccessible = true
            controls.pauseRotationForTransition()
            controls.setCoverRotationAngle(0f)
            controls.ensureExpandedForImmersive()
            bar.doOnPreDraw {
                controls.onReturnFromImmersive()
                val size = 180.dpToPx()
                controls.animateCoverReturn(intArrayOf(20, 80, size, size), 270f)
                bar.doOnPreDraw {
                    val animator = animatorField.get(controls) as? ValueAnimator
                    val ghost = if (animator != null) controls.returnGhostView else null
                    started = cover.alpha == 0f && animator != null && ghost != null
                    if (animator != null && ghost != null) {
                        animator.currentPlayTime = animator.duration
                        val parent = IntArray(2).also((bar.parent as View)::getLocationOnScreen)
                        val target = cover.displayBoundsOnScreen()
                        val targetCenterX = target[0] + target[2] / 2f
                        val targetCenterY = target[1] + target[3] / 2f
                        val ghostCenterX = parent[0] + ghost.x + ghost.width / 2f
                        val ghostCenterY = parent[1] + ghost.y + ghost.height / 2f
                        targetError = maxOf(
                            kotlin.math.abs(ghostCenterX - targetCenterX),
                            kotlin.math.abs(ghostCenterY - targetCenterY),
                        )
                        diameterError = kotlin.math.abs(ghost.width - target[2]).toFloat()
                        evidence.appendLine("expanded=${target.contentToString()} ghost=${ghost.width} targetError=$targetError diameterDelta=$diameterError")
                        animator.end()
                    }
                    frame.countDown()
                }
                bar.invalidate()
            }
        }
        assertTrue(frame.await(5, TimeUnit.SECONDS))
        if (animationsEnabled) {
            assertTrue("Overlay should take over while the real cover is hidden", started)
            assertTrue("Return centre differs by $targetError px", targetError <= 1f)
            assertTrue("Return diameter differs by $diameterError px", diameterError <= 1f)
        }
        await("cover restored after pre-expanded return") {
            val cover = it.findViewById<View>(R.id.iv_capsule_cover)
            cover.isShown && cover.alpha == 1f
        }
        File(context.getExternalFilesDir("ui-regression"), "aloud-capsule-return-expanded.txt")
            .writeText(evidence.toString())
    }

    /** 默认为胶囊样式：可拖动，闲置几秒收起成圆，点圆再展开；高度仍按控件宽高比。 */
    @Test fun capsuleStyleIsDefaultAndCollapsesBackToCircle() {
        prefs.edit().remove(PreferKey.readAloudControlsImmersive)
            .remove(PreferKey.readAloudControlsSize)
            .remove(PreferKey.readAloudControlsWidth)
            .remove(PreferKey.readAloudControlsX)
            .remove(PreferKey.readAloudControlsY)
            .putBoolean(PreferKey.readAloudControlsDrag, true)
            .commit()
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            playbackFlag("pause", true)
            BaseReadAloudService.restoreReadAloudFollow()
            it.showReadAloudControls()
        }
        await("expanded capsule visible") { activity ->
            val cover = activity.findViewById<View>(R.id.iv_capsule_cover)
            cover.isShown && cover.width > 0 &&
                !activity.findViewById<View>(R.id.ll_legacy_controls).isShown
        }
        var beforeX = 0f
        var beforeY = 0f
        var startX = 0f
        var startY = 0f
        scenario!!.onActivity { activity ->
            val root = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            val cover = activity.findViewById<View>(R.id.iv_capsule_cover)
            val pause = activity.findViewById<View>(R.id.iv_capsule_pause)
            val parent = root.parent as View
            // 与实现同一口径：用户宽度，但不超过父容器可用宽度，且不小于最小宽度
            val expectedWidth = minOf(
                196.dpToPx(),
                (parent.width - 32.dpToPx()).coerceAtLeast(120.dpToPx()),
            )
            val expectedHeight = (expectedWidth / .74f / 6f).roundToInt()
            assertFalse("统一开关关闭长条样式时不再叠一条长条",
                activity.findViewById<View>(R.id.ll_legacy_controls).isShown)
            assertEquals("胶囊高度仍按控件宽高比", expectedHeight, root.height)
            assertEquals("封面保持正方形", cover.width, cover.height)
            assertTrue("封面不超过控件高度", cover.height <= root.height)
            assertTrue("播放按钮不超过控件高度", pause.height <= root.height)
            assertTrue("展开态按钮可见", pause.isShown)
            assertEquals("展开态按钮完全显示", 1f, pause.alpha, 0f)
            beforeX = root.x
            beforeY = root.y
            val location = IntArray(2)
            cover.getLocationOnScreen(location)
            startX = location[0] + cover.width / 2f
            startY = location[1] + cover.height / 2f
        }

        // A vertical gesture lets us distinguish real movement from the capsule shrinking on X.
        drag(startX, startY, startX, startY - 64.dpToPx())
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            val pause = activity.findViewById<View>(R.id.iv_capsule_pause)
            assertEquals("Verify the drag while the capsule is still expanded", 1f, pause.alpha, 0f)
            assertEquals("A vertical drag must retain the capsule's X", beforeX, bar.x, 1f)
            assertTrue("The capsule must move up before collapsing", bar.y < beforeY - 24.dpToPx())

            val parent = bar.parent as View
            val insets = ViewCompat.getRootWindowInsets(parent)?.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val left = insets?.left ?: 0
            val top = insets?.top ?: 0
            val availableX = parent.width - (insets?.right ?: 0) - bar.width - left
            val availableY = parent.height - (insets?.bottom ?: 0) - bar.height - top
            assertEquals("Releasing the capsule must save normalized X",
                (bar.x - left) / availableX.coerceAtLeast(1),
                prefs.getFloat(PreferKey.readAloudControlsX, Float.NaN), .001f)
            assertEquals("Releasing the capsule must save normalized Y",
                (bar.y - top) / availableY.coerceAtLeast(1),
                prefs.getFloat(PreferKey.readAloudControlsY, Float.NaN), .001f)
        }
        screenshot("aloud-capsule-expanded")

        // 数秒无操作后收起：宽度收到「封面 + 左右留白」，按钮让位，封面仍是正方形
        await("capsule collapsed to a circle") { activity ->
            val root = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            val cover = activity.findViewById<View>(R.id.iv_capsule_cover)
            val pause = activity.findViewById<View>(R.id.iv_capsule_pause)
            val slack = (8 * activity.resources.displayMetrics.density).roundToInt()
            root.width <= root.height + slack && cover.width == cover.height &&
                cover.height >= root.height - slack && pause.alpha == 0f
        }
        screenshot("aloud-capsule-collapsed")
        scenario!!.onActivity { it.findViewById<View>(R.id.iv_capsule_cover).performClick() }
        await("capsule expanded after tapping the circle") {
            it.findViewById<View>(R.id.iv_capsule_pause).alpha == 1f
        }
        screenshot("aloud-capsule-expanded-again")
    }

    @Test fun legacySizeAndSelectedWidthSurviveSettingsAndReaderRecreation() {
        prefs.edit().putInt(PreferKey.readAloudControlsSize, 72).remove("readAloudControlsWidth").commit()
        assertEquals("Legacy size converts to the original 432dp width", 432, readAloudControlWidth(prefs))
        scenario!!.onActivity {
            ReadAloudControlsDialog().show(it.supportFragmentManager, "scale-settings")
        }
        await("width preference") { activity ->
            val dialog = activity.supportFragmentManager.findFragmentByTag("scale-settings")
            val fragment = dialog?.childFragmentManager?.findFragmentByTag("controls")
                as? ReadAloudControlsDialog.ControlsPreferenceFragment
            fragment?.findPreference<SeekBarPreference>("readAloudControlsWidth") != null
        }
        screenshot("aloud-scale-legacy-settings")
        scenario!!.onActivity { activity ->
            val dialog = activity.supportFragmentManager.findFragmentByTag("scale-settings") as ReadAloudControlsDialog
            val fragment = dialog.childFragmentManager.findFragmentByTag("controls")
                as ReadAloudControlsDialog.ControlsPreferenceFragment
            val width = checkNotNull(fragment.findPreference<SeekBarPreference>("readAloudControlsWidth"))
            assertEquals("Old 72dp height maps to the original long width", 432, width.value)
            assertEquals(120, width.min)
            assertEquals(432, width.max)
            width.value = 120
            dialog.dismiss()
        }
        await("settings dismissed") { it.bottomDialog == 0 }
        assertEquals("Explicit selected width overrides legacy size", 120, readAloudControlWidth(prefs))
        scenario!!.recreate()
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            BaseReadAloudService.detachReadAloudFollow()
            it.showReadAloudControls()
        }
        await("restored position control") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
        screenshot("aloud-scale-restored-120")
        scenario!!.onActivity { activity ->
            assertEquals(120, prefs.getInt("readAloudControlsWidth", -1))
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            assertEquals((120 * activity.resources.displayMetrics.density).roundToInt(), bar.width)
        }
    }

    @Test fun draggedPositionSurvivesDisablingDragAndResetRestoresDefault() {
        for (pauseControl in listOf(false, true)) verifyLockedPosition(pauseControl)
    }

    private fun verifyLockedPosition(pauseControl: Boolean) {
        val controlId = if (pauseControl) R.id.iv_pause_aloud else R.id.ll_back_to_speech
        prefs.edit().remove(PreferKey.readAloudControlsX).remove(PreferKey.readAloudControlsY)
            .putBoolean(PreferKey.readAloudControlsDrag, true)
            .putBoolean(PreferKey.readAloudControlsPause, true)
            .putInt(PreferKey.readAloudControlsWidth, 120).commit()
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            if (pauseControl) BaseReadAloudService.restoreReadAloudFollow()
            else BaseReadAloudService.detachReadAloudFollow()
            it.showReadAloudControls(resetPosition = true)
        }
        await("movable control visible") { it.findViewById<View>(controlId).isShown }
        screenshot("aloud-lock-default-$pauseControl")

        var defaultX = 0f
        var defaultY = 0f
        var startGlobalX = 0f
        var startGlobalY = 0f
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            defaultX = bar.x
            defaultY = bar.y
            val location = IntArray(2)
            bar.getLocationOnScreen(location)
            startGlobalX = location[0] + bar.width / 2f
            startGlobalY = location[1] + bar.height / 2f
        }
        // Move inside the real control bounds; the production listener stores normalized coordinates on ACTION_UP.
        drag(startGlobalX, startGlobalY, startGlobalX - 48.dpToPx(), startGlobalY - 72.dpToPx())
        var movedX = 0f
        var movedY = 0f
        var storedX = 0f
        var storedY = 0f
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            movedX = bar.x
            movedY = bar.y
            storedX = prefs.getFloat(PreferKey.readAloudControlsX, Float.NaN)
            storedY = prefs.getFloat(PreferKey.readAloudControlsY, Float.NaN)
            assertTrue("Drag must move the real control", movedX < defaultX - 24.dpToPx() && movedY < defaultY - 24.dpToPx())
            assertTrue("Drag must persist normalized X", storedX.isFinite() && storedX != .5f)
            assertTrue("Drag must persist normalized Y", storedY.isFinite() && storedY >= 0f)
        }

        prefs.edit().putBoolean(PreferKey.readAloudControlsDrag, false).commit()
        scenario!!.onActivity { it.showReadAloudControls() }
        await("control remains visible after disabling drag") { it.findViewById<View>(controlId).isShown }
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            assertEquals("Disabling drag must retain X", movedX, bar.x, 1f)
            assertEquals("Disabling drag must retain Y", movedY, bar.y, 1f)
        }

        // With dragging disabled the same real gesture must leave both the view and stored coordinates unchanged.
        var movedGlobalX = 0f
        var movedGlobalY = 0f
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            val location = IntArray(2)
            bar.getLocationOnScreen(location)
            movedGlobalX = location[0] + bar.width / 2f
            movedGlobalY = location[1] + bar.height / 2f
        }
        drag(movedGlobalX, movedGlobalY, movedGlobalX + 48.dpToPx(), movedGlobalY + 48.dpToPx())
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            assertEquals("Disabled drag must ignore movement on X", movedX, bar.x, 1f)
            assertEquals("Disabled drag must ignore movement on Y", movedY, bar.y, 1f)
            assertEquals(storedX, prefs.getFloat(PreferKey.readAloudControlsX, Float.NaN), 0f)
            assertEquals(storedY, prefs.getFloat(PreferKey.readAloudControlsY, Float.NaN), 0f)
        }
        screenshot("aloud-lock-retained-$pauseControl")

        scenario!!.onActivity { it.showReadAloudControls(resetPosition = true) }
        await("control remains visible after reset") {
            it.findViewById<View>(controlId).isShown &&
                !prefs.contains(PreferKey.readAloudControlsX) && !prefs.contains(PreferKey.readAloudControlsY)
        }
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            assertFalse("Reset must remove stored X", prefs.contains(PreferKey.readAloudControlsX))
            assertFalse("Reset must remove stored Y", prefs.contains(PreferKey.readAloudControlsY))
            assertEquals("Reset must restore default X", defaultX, bar.x, 1f)
            assertEquals("Reset must restore default Y", defaultY, bar.y, 1f)
            File(context.getExternalFilesDir("ui-regression"), "aloud-lock-$pauseControl.txt").writeText(
                "default=$defaultX,$defaultY moved=$movedX,$movedY stored=$storedX,$storedY " +
                    "lockedGestureUnchanged=true reset=${bar.x},${bar.y} coordinatesRemoved=true")
        }
        screenshot("aloud-lock-reset-$pauseControl")
    }

    @Test fun oldSmallWidthIsClampedAndOpacityDefaultsOnlyWhenUnset() {
        prefs.edit().putInt("readAloudControlsWidth", 40).remove(PreferKey.readAloudControlsOpacity).commit()
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            BaseReadAloudService.detachReadAloudFollow()
            it.showReadAloudControls()
        }
        await("clamped control") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
        screenshot("aloud-scale-old40-clamped120-opacity90")
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            assertEquals((120 * activity.resources.displayMetrics.density).roundToInt(), bar.width)
            assertEquals("Unset opacity uses 90 percent", 229,
                Color.alpha((bar.background as GradientDrawable).color!!.defaultColor))
            ReadAloudControlsDialog().show(activity.supportFragmentManager, "new-defaults")
        }
        await("new settings") { activity ->
            val dialog = activity.supportFragmentManager.findFragmentByTag("new-defaults")
            val fragment = dialog?.childFragmentManager?.findFragmentByTag("controls")
                as? ReadAloudControlsDialog.ControlsPreferenceFragment
            fragment?.findPreference<SeekBarPreference>(PreferKey.readAloudControlsOpacity) != null
        }
        scenario!!.onActivity { activity ->
            val dialog = activity.supportFragmentManager.findFragmentByTag("new-defaults") as ReadAloudControlsDialog
            val fragment = dialog.childFragmentManager.findFragmentByTag("controls")
                as ReadAloudControlsDialog.ControlsPreferenceFragment
            assertEquals(120, fragment.findPreference<SeekBarPreference>("readAloudControlsWidth")!!.value)
            assertEquals(120, prefs.getInt("readAloudControlsWidth", -1))
            val opacity = fragment.findPreference<SeekBarPreference>(PreferKey.readAloudControlsOpacity)!!
            assertEquals(90, opacity.value)
            opacity.value = 30
            dialog.dismiss()
        }
        await("new settings dismissed") { it.bottomDialog == 0 }
        scenario!!.recreate()
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            BaseReadAloudService.detachReadAloudFollow()
            it.showReadAloudControls()
        }
        await("explicit opacity restored") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
        screenshot("aloud-scale-explicit-opacity30")
        scenario!!.onActivity { activity ->
            val bar = activity.findViewById<View>(R.id.read_aloud_float_bar_container)
            assertEquals("Explicit opacity remains unchanged", 30, prefs.getInt(PreferKey.readAloudControlsOpacity, -1))
            assertEquals(76, Color.alpha((bar.background as GradientDrawable).color!!.defaultColor))
            ReadAloudControlsDialog().show(activity.supportFragmentManager, "saved-opacity")
        }
        await("saved opacity preference") { activity ->
            val dialog = activity.supportFragmentManager.findFragmentByTag("saved-opacity")
            val fragment = dialog?.childFragmentManager?.findFragmentByTag("controls")
                as? ReadAloudControlsDialog.ControlsPreferenceFragment
            fragment?.findPreference<SeekBarPreference>(PreferKey.readAloudControlsOpacity)?.value == 30
        }
        scenario!!.onActivity {
            (it.supportFragmentManager.findFragmentByTag("saved-opacity") as ReadAloudControlsDialog).dismiss()
        }
    }

    private fun View.displayBoundsOnScreen(): FloatArray {
        val layout = coverBoundsOnScreenWithoutRotation()
        val width = layout[2] * scaleX
        val height = layout[3] * scaleY
        val centerX = layout[0] + layout[2] / 2f
        val centerY = layout[1] + layout[3] / 2f
        return floatArrayOf(centerX - width / 2f, centerY - height / 2f, width, height)
    }

    /** Render the actual ImageButton, then measure its nontransparent icon pixels, not its view box. */
    private fun assertCircleIconPixels(pause: ImageView, name: String, evidence: StringBuilder) {
        val content = Rect(pause.paddingLeft, pause.paddingTop,
            pause.width - pause.paddingRight, pause.height - pause.paddingBottom)
        val drawableBounds = RectF(pause.drawable.bounds)
        pause.imageMatrix.mapRect(drawableBounds)
        drawableBounds.offset(pause.paddingLeft.toFloat(), pause.paddingTop.toFloat())
        assertTrue("The complete drawable must fit the inner circle",
            drawableBounds.left >= content.left - 1 && drawableBounds.top >= content.top - 1 &&
                drawableBounds.right <= content.right + 1 && drawableBounds.bottom <= content.bottom + 1)
        val bitmap = Bitmap.createBitmap(pause.width, pause.height, Bitmap.Config.ARGB_8888)
        try {
            pause.draw(Canvas(bitmap))
            val pixels = Rect(pause.width, pause.height, 0, 0)
            var maxAlpha = 0
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                val alpha = Color.alpha(bitmap.getPixel(x, y))
                maxAlpha = maxOf(maxAlpha, alpha)
                if (alpha > 16) {
                    pixels.left = minOf(pixels.left, x)
                    pixels.top = minOf(pixels.top, y)
                    pixels.right = maxOf(pixels.right, x + 1)
                    pixels.bottom = maxOf(pixels.bottom, y + 1)
                }
            }
            evidence.appendLine("$name view=${pause.width}x${pause.height} content=$content drawable=$drawableBounds pixels=$pixels")
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            File(context.getExternalFilesDir("ui-regression"), "aloud-scale-bounds.txt").writeText(evidence.toString())
            assertTrue("The icon must remain visibly rendered", pixels.width() >= 2 && pixels.height() >= 2)
            // Tiny icons may consist entirely of antialiased edges.
            if (pixels.width() >= 8) assertEquals("The playback icon must stay opaque", 255, maxAlpha)
            assertTrue("Actual icon pixels must stay inside the padded circle", content.contains(pixels))
        } finally { bitmap.recycle() }
    }

    private fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float, eventTime: Long) {
            MotionEvent.obtain(downTime, eventTime, action, x, y, 0).let {
                try { instrumentation.sendPointerSync(it) } finally { it.recycle() }
            }
        }
        send(MotionEvent.ACTION_DOWN, fromX, fromY, downTime)
        repeat(4) { index ->
            val fraction = (index + 1) / 4f
            send(MotionEvent.ACTION_MOVE, fromX + (toX - fromX) * fraction,
                fromY + (toY - fromY) * fraction, downTime + (index + 1) * 40L)
        }
        send(MotionEvent.ACTION_UP, toX, toY, downTime + 200L)
        instrumentation.waitForIdleSync()
    }

    private fun tap(x: Float, y: Float) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x, y, 0).let {
                try { instrumentation.sendPointerSync(it) } finally { it.recycle() }
            }
        }
        instrumentation.waitForIdleSync()
    }

    private fun playbackFlag(name: String, value: Boolean) {
        BaseReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
            .setBoolean(null, value)
    }

    private fun await(description: String, condition: (ReadBookActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30000
        do {
            var ready = false
            scenario!!.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val rendered = CountDownLatch(1)
        scenario!!.onActivity {
            val decor = it.window.decorView
            decor.postOnAnimation { decor.postOnAnimation { rendered.countDown() } }
        }
        assertTrue(rendered.await(5, TimeUnit.SECONDS))
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
