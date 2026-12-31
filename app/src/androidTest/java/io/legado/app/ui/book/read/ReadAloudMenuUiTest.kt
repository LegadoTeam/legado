package io.legado.app.ui.book.read

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.GeneralLocation
import androidx.test.espresso.action.GeneralClickAction
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.Tap
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.HttpTTS
import io.legado.app.help.TTS
import io.legado.app.help.TextSelectMenuConfig
import io.legado.app.help.TextViewTagHandler.Companion.HR_PLACE_CHAR
import io.legado.app.help.TextViewTagHandler.Companion.HR_PLACE_STR
import io.legado.app.help.book.BookContent
import io.legado.app.help.book.BookHelp
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.AppConfig
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.BackupConfig
import io.legado.app.help.storage.Restore
import io.legado.app.model.CacheBook
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.TextFile
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.CacheBookService
import io.legado.app.service.TTSReadAloudService
import io.legado.app.service.HttpReadAloudService
import io.legado.app.ui.book.audio.ImmersiveListenActivity
import io.legado.app.ui.book.read.config.ClickActionConfigDialog
import io.legado.app.ui.book.read.config.ReadAloudControlsDialog
import io.legado.app.ui.book.read.config.ReadAloudConfigDialog
import io.legado.app.ui.book.read.page.entities.column.TextBaseColumn
import io.legado.app.ui.book.read.page.entities.column.TextHtmlColumn
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.entities.TextLine
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.dpToPx
import io.legado.app.utils.eventObservable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real reader gestures; stop tests run the production service with its speech engine shut down. */
@RunWith(AndroidJUnit4::class)
class ReadAloudMenuUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefs = context.defaultSharedPreferences
    private val savedMenuHelp = LocalConfig.all["readMenuHelpVersion"]
    private val savedPreferences = listOf(PreferKey.readAloudControlsPause,
        PreferKey.readAloudControlsRealtime, PreferKey.readAloudControlsPosition,
        PreferKey.readAloudControlsAutoHide, PreferKey.readAloudFollowManualPage,
        PreferKey.readAloudControlsDrag, PreferKey.readAloudControlsDock, PreferKey.readAloudControlsWidth,
        PreferKey.readAloudControlsImmersive,
        PreferKey.readAloudControlsX, PreferKey.readAloudControlsY,
        PreferKey.readAloudWakeLock, PreferKey.ttsTimer, PreferKey.readAloudStart,
        PreferKey.preDownloadNum, PreferKey.cronet, PreferKey.recordLog,
        PreferKey.readAloudByPage, PreferKey.systemSpeechPunctuation, PreferKey.contentSelectSpeakMod,
        PreferKey.textSelectMenuConfig, PreferKey.longPressSelectParagraph, PreferKey.twoFingerReplacePreview,
        PreferKey.streamReadAloudAudio, PreferKey.qualityVisual).associateWith { prefs.all[it] }
    private val savedRunning = BaseReadAloudService.isRun
    private val savedPaused = BaseReadAloudService.pause
    private val savedFollowing = BaseReadAloudService.followReadAloudPosition
    private var scenario: ActivityScenario<ReadBookActivity>? = null
    private var book: Book? = null
    private var textFile: File? = null
    private var serviceStarted = false
    private var speechServer: NanoHTTPD? = null
    private var speechSource: BookSource? = null
    private var speechChapters = emptyList<BookChapter>()
    private val notificationPermission = "android.permission.POST_NOTIFICATIONS"
    private val wasBatteryExempt = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .isIgnoringBatteryOptimizations(context.packageName)

    @Before fun setUp() {
        prefs.edit().putBoolean(PreferKey.readAloudControlsPause, true)
            .putBoolean(PreferKey.readAloudControlsRealtime, false)
            .putBoolean(PreferKey.readAloudControlsPosition, true)
            .putBoolean(PreferKey.readAloudControlsAutoHide, false)
            .putBoolean(PreferKey.readAloudFollowManualPage, false)
            // 本文件按长条样式校验按钮与手势，胶囊样式由 ReadAloudScaleUiTest 单独覆盖
            .putBoolean(PreferKey.readAloudControlsImmersive, false)
            .putBoolean(PreferKey.qualityVisual, true)
            // 上一条用例可能把浮窗拖到屏幕中间，翻页手势会落在浮窗上，这里回到默认位置
            .putBoolean(PreferKey.readAloudControlsDrag, false)
            .remove(PreferKey.readAloudControlsX).remove(PreferKey.readAloudControlsY).commit()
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
        // 排版完成后，阅读器还会同步一次朗读状态。等这一章同步完再操作播放控件。
        val events = eventObservable<TextChapter>(EventBus.TEXT_CHAPTER_READY)
        var readyChapter: TextChapter? = null
        val observer = Observer<TextChapter> {
            if (it.chapter.bookUrl == fixture.bookUrl) readyChapter = it
        }
        instrumentation.runOnMainSync { events.observeForever(observer) }
        try {
            scenario = ActivityScenario.launch(Intent(context, ReadBookActivity::class.java)
                .putExtra("bookUrl", fixture.bookUrl))
            scenario!!.onActivity { activity ->
                activity.supportFragmentManager.fragments.filterIsInstance<ClickActionConfigDialog>()
                    .forEach { it.view?.findViewById<View>(R.id.iv_close)?.performClick() }
            }
            await("reader content") {
                ReadBook.book?.bookUrl == fixture.bookUrl && readyChapter != null &&
                    ReadBook.curTextChapter === readyChapter && readyChapter?.isCompleted == true &&
                    !it.findViewById<ReadView>(R.id.read_view).curPage.textPage.isMsgPage && it.bottomDialog == 0
            }
        } finally {
            instrumentation.runOnMainSync { events.removeObserver(observer) }
        }
    }

    @After fun tearDown() {
        // 模拟播放的用例也可能间接启动真实服务，先等它销毁再恢复静态标记。
        if (serviceStarted || !savedRunning) {
            val stopped = context.stopService(Intent(context, TTSReadAloudService::class.java))
            if (serviceStarted || stopped) {
                await("test service destroyed") { readAloudService() == null && !BaseReadAloudService.isRun }
            }
        }
        if (serviceStarted && !wasBatteryExempt) shell("dumpsys deviceidle whitelist -${context.packageName}")
        instrumentation.runOnMainSync {
            playbackFlag("isRun", savedRunning)
            playbackFlag("pause", savedPaused)
            if (savedFollowing) BaseReadAloudService.restoreReadAloudFollow()
            else BaseReadAloudService.detachReadAloudFollow()
        }
        scenario?.close()
        speechServer?.stop()
        speechSource?.let { appDb.bookSourceDao.delete(it) }
        book?.let {
            speechChapters.forEach { chapter ->
                CacheBook.errorDownloadMap.remove(chapter.primaryStr())
                CacheBook.successDownloadSet.remove(chapter.primaryStr())
                BookHelp.delContent(it, chapter)
            }
            appDb.bookChapterDao.delByBook(it.bookUrl)
            appDb.bookDao.delete(it)
        }
        textFile?.delete()
        TextFile.clear()
        LocalConfig.edit().apply {
            if (savedMenuHelp == null) remove("readMenuHelpVersion")
            else putInt("readMenuHelpVersion", savedMenuHelp as Int)
        }.commit()
        prefs.edit().apply {
            savedPreferences.forEach { (key, value) ->
                when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                }
            }
        }.commit()
    }

    @Test fun fixedPlayingControlLongPressStopsTheService() = verifyLongPressStops(paused = false, movable = false, width = 288)

    @Test fun fixedPausedControlLongPressStopsTheService() = verifyLongPressStops(paused = true, movable = false, width = 288)

    @Test fun movablePlayingControlLongPressStopsTheService() = verifyLongPressStops(paused = false, movable = true, width = 120)

    @Test fun movablePausedControlLongPressStopsTheService() = verifyLongPressStops(paused = true, movable = true, width = 120)

    private fun startReadAloudService(paused: Boolean, movable: Boolean = false, width: Int = 288): TTSReadAloudService {
        serviceStarted = true
        // Grant for this disposable instrumentation session; revocation kills the target process.
        shell("pm grant ${context.packageName} $notificationPermission")
        shell("dumpsys deviceidle whitelist +${context.packageName}")
        scenario!!.onActivity { activity ->
            prefs.edit().putBoolean(PreferKey.readAloudControlsDrag, movable)
                .putBoolean(PreferKey.readAloudControlsDock, false)
                .putInt(PreferKey.readAloudControlsWidth, width)
                .putFloat(PreferKey.readAloudControlsX, .5f)
                .putFloat(PreferKey.readAloudControlsY, .7f)
                .putBoolean(PreferKey.readAloudWakeLock, false)
                .putInt(PreferKey.ttsTimer, 0).commit()
            ReadBook.book!!.setTtsEngine("")
            ReadAloud.upReadAloudClass()
            activity.startService(Intent(activity, TTSReadAloudService::class.java).setAction(IntentAction.pause))
        }
        await("real service starts") { readAloudService() != null && BaseReadAloudService.isRun }
        var service: TTSReadAloudService? = null
        scenario!!.onActivity { activity ->
            service = checkNotNull(readAloudService())
            // Keep the real service lifecycle/commands; voice availability is outside this gesture test.
            service!!.clearTTS()
            if (paused) ReadAloud.pause(activity) else ReadAloud.resume(activity)
            activity.showReadAloudControls()
        }
        await("pause control and requested playback state") {
            BaseReadAloudService.isRun && BaseReadAloudService.pause == paused &&
                it.findViewById<View>(R.id.iv_pause_aloud).isShown
        }
        return checkNotNull(service)
    }

    private fun verifyLongPressStops(paused: Boolean, movable: Boolean, width: Int) {
        val service = startReadAloudService(paused, movable, width)
        onView(withId(R.id.iv_pause_aloud)).perform(click())
        await("short tap changes pause state") { BaseReadAloudService.isRun && BaseReadAloudService.pause != paused }
        onView(withId(R.id.iv_pause_aloud)).perform(click())
        await("second tap restores pause state") { BaseReadAloudService.isRun && BaseReadAloudService.pause == paused }
        if (movable) {
            var beforeY = 0f
            scenario!!.onActivity { beforeY = it.findViewById<View>(R.id.read_aloud_float_bar_container).y }
            // A slow drag lasts beyond the long-press timeout and must not stop or toggle playback.
            onView(withId(R.id.iv_pause_aloud)).perform(GeneralSwipeAction(Swipe.SLOW,
                GeneralLocation.CENTER, { view ->
                    GeneralLocation.CENTER.calculateCoordinates(view).also { it[1] -= 96.dpToPx() }
                }, Press.FINGER))
            scenario!!.onActivity {
                assertTrue("Drag moves the control", it.findViewById<View>(R.id.read_aloud_float_bar_container).y < beforeY - 48.dpToPx())
                assertTrue("Dragging must keep the service alive", BaseReadAloudService.isRun)
                assertEquals("Dragging must not toggle playback", paused, BaseReadAloudService.pause)
                assertTrue("Drag stores the new position", prefs.getFloat(PreferKey.readAloudControlsY, .7f) < .7f)
            }
        }
        val label = "aloud-stop-paused-$paused-movable-$movable-width-$width"
        screenshot("$label-before")
        try {
            onView(withId(R.id.iv_pause_aloud)).perform(longClick())
            await("long press destroys service (paused=$paused, movable=$movable)", 5000) {
                !BaseReadAloudService.isRun && readAloudService() == null
            }
            scenario!!.onActivity {
                assertEquals(Lifecycle.State.DESTROYED, service.lifecycle.currentState)
                assertTrue("Stopped service remains paused", BaseReadAloudService.pause)
                assertFalse("Stopped controls disappear", it.findViewById<View>(R.id.read_aloud_float_bar_container).isVisible)
            }
        } finally {
            screenshot("$label-after")
            File(context.getExternalFilesDir("ui-regression"), "$label-state.txt").writeText(
                "width=$width, shortTapToggled=true, shortTapRestored=true, running=${BaseReadAloudService.isRun}, paused=${BaseReadAloudService.pause}, lifecycle=${service.lifecycle.currentState}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : BaseReadAloudService> readAloudService(type: Class<T>): T? {
        val services = LifecycleHelp::class.java.getDeclaredField("services").apply { isAccessible = true }
            .get(LifecycleHelp) as List<WeakReference<*>>
        return services.mapNotNull { it.get() }.filter { type.isInstance(it) }.map(type::cast).singleOrNull()
    }

    private fun readAloudService() = readAloudService(TTSReadAloudService::class.java)

    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
    }

    @Test fun immersiveMenuPreservesPausedSessionAndDoesNotAdvancePastTheSpokenPage() =
        verifyImmersiveMenu(quality = true)

    @Test fun classicImmersiveMenuPreservesPausedSessionAndDoesNotAdvancePastTheSpokenPage() =
        verifyImmersiveMenu(quality = false)

    private fun verifyImmersiveMenu(quality: Boolean) {
        prefs.edit().putBoolean(PreferKey.qualityVisual, quality).commit()
        instrumentation.waitForIdleSync()
        val service = startReadAloudService(paused = true)
        preparePausedPage(service, 0)
        val session = speechSession(service)
        scenario!!.onActivity { it.showReadAloudDialog() }
        await("aloud dialog visible") { it.bottomDialog == 1 }
        onView(withId(R.id.ll_immersive_listen)).inRoot(isDialog()).perform(click())
        try {
            val playId = if (quality) R.id.quality_play else R.id.fab_play_stop
            val progressId = if (quality) R.id.quality_progress else R.id.player_progress
            onView(withId(playId)).check(matches(isDisplayed()))
            onView(withId(progressId)).check(matches(isDisplayed()))
            instrumentation.runOnMainSync {
                assertTrue(BaseReadAloudService.immersiveListenActive)
                assertEquals(ImmersiveListenActivity::class.java, BaseReadAloudService.readAloudUiActivity)
                assertTrue(readAloudService() === service)
                assertTrue(BaseReadAloudService.pause)
                assertEquals(session, speechSession(service))
                val chapter = checkNotNull(service.textChapter)
                assertTrue(chapter.pageSize >= 3)
                val secondPage = checkNotNull(chapter.getPage(1)).chapterPosition
                // A progress callback can already have moved the reader before the next page tick.
                service.upTtsProgress(secondPage)
                assertEquals(1, ReadBook.durPageIndex)
                service.moveToSpeechPage(secondPage + 1)
                assertEquals(1, service.pageIndex)
                assertEquals(1, ReadBook.durPageIndex)
                assertEquals(secondPage, ReadBook.durChapterPos)
            }
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                val screenshotName = if (quality) "aloud-immersive-paused.png" else "aloud-immersive-paused-classic.png"
                File(context.getExternalFilesDir("ui-regression"), screenshotName).outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { bitmap.recycle() }
        } finally {
            pressBack()
        }
        await("reader resumed with the same paused service") {
            !BaseReadAloudService.immersiveListenActive &&
                BaseReadAloudService.readAloudUiActivity == ReadBookActivity::class.java &&
                readAloudService() === service && BaseReadAloudService.pause && it.bottomDialog == 0
        }
        await("reader displays the spoken page while still paused") {
            val chapter = ReadBook.curTextChapter ?: return@await false
            val visible = it.findViewById<ReadView>(R.id.read_view).curPage.textPage
            ReadBook.durPageIndex == 1 && visible === chapter.getPage(1) &&
                ReadBook.durChapterPos == visible.chapterPosition && BaseReadAloudService.pause
        }
        screenshot("aloud-immersive-return")
    }

    @Test fun returningFromAloudDialogKeepsControlsHiddenUntilMainMenuCloses() {
        for (paused in listOf(false, true)) {
            scenario!!.onActivity { activity ->
                playbackFlag("isRun", true)
                playbackFlag("pause", paused)
                BaseReadAloudService.restoreReadAloudFollow()
                activity.showReadAloudControls()
            }
            await("pause control visible") { it.findViewById<View>(R.id.iv_pause_aloud).isShown }
            scenario!!.onActivity { it.showReadAloudDialog() }
            await("aloud dialog visible") { it.bottomDialog == 1 }
            scenario!!.onActivity { assertFalse(it.findViewById<View>(R.id.read_aloud_float_bar_container).isVisible) }
            onView(withId(R.id.ll_main_menu)).inRoot(isDialog()).perform(click())
            await("returned to main menu") { it.bottomDialog == 0 && it.findViewById<ReadMenu>(R.id.read_menu).isVisible }
            screenshot("aloud-main-menu-paused-$paused")
            scenario!!.onActivity {
                assertFalse("Playback controls must remain hidden over the main menu",
                    it.findViewById<View>(R.id.read_aloud_float_bar_container).isVisible)
                it.findViewById<ReadMenu>(R.id.read_menu).runMenuOut(anim = false)
            }
            await("controls return after menu closes") { it.findViewById<View>(R.id.iv_pause_aloud).isShown }
        }
    }

    @Test fun independentSwitchesDefaultOnAndPreserveExplicitPauseOff() {
        prefs.edit().remove(PreferKey.readAloudControlsRealtime).remove(PreferKey.readAloudControlsPause)
            .remove(PreferKey.readAloudControlsPosition).commit()
        scenario!!.onActivity { ReadAloudControlsDialog().showNow(it.supportFragmentManager, "controls-defaults") }
        onView(withText(R.string.read_aloud_controls_realtime)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.read_aloud_controls_pause)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.read_aloud_controls_position)).inRoot(isDialog()).check(matches(isDisplayed()))
        assertTrue(prefs.getBoolean(PreferKey.readAloudControlsRealtime, false))
        assertTrue(prefs.getBoolean(PreferKey.readAloudControlsPause, false))
        assertTrue(prefs.getBoolean(PreferKey.readAloudControlsPosition, false))
        val positions = ArrayList<Int>()
        for (title in listOf(R.string.read_aloud_controls_realtime, R.string.read_aloud_controls_pause,
            R.string.read_aloud_controls_position)) {
            onView(withText(title)).inRoot(isDialog()).check { view, _ ->
                positions += IntArray(2).also(view::getLocationOnScreen)[1]
            }
        }
        assertTrue(positions[0] < positions[1] && positions[1] < positions[2])
        screenshot("aloud-independent-switches")
        onView(withText(R.string.read_aloud_controls_pause)).inRoot(isDialog()).perform(click())
        onView(withText(R.string.read_aloud_controls_pause)).inRoot(isDialog())
            .perform(androidx.test.espresso.action.ViewActions.pressBack())
        scenario!!.onActivity { ReadAloudControlsDialog().showNow(it.supportFragmentManager, "controls-reopen") }
        assertFalse("Opening settings must retain explicit false", prefs.getBoolean(PreferKey.readAloudControlsPause, true))
        onView(withText(R.string.read_aloud_controls_pause)).inRoot(isDialog())
            .perform(androidx.test.espresso.action.ViewActions.pressBack())
        scenario!!.onActivity {
            playbackFlag("isRun", true)
            BaseReadAloudService.restoreReadAloudFollow()
            it.showReadAloudControls()
        }
        await("pause switch hides the attached control") {
            !it.findViewById<View>(R.id.read_aloud_float_bar_container).isVisible
        }
        scenario!!.onActivity { BaseReadAloudService.detachReadAloudFollow() }
        await("position control is independent of pause switch") { it.findViewById<View>(R.id.ll_back_to_speech).isShown }
        prefs.edit().putBoolean(PreferKey.readAloudControlsPosition, false)
            .putBoolean(PreferKey.readAloudControlsPause, true).commit()
        await("position switch hides the detached control") {
            !it.findViewById<View>(R.id.read_aloud_float_bar_container).isVisible
        }
        scenario!!.onActivity { BaseReadAloudService.restoreReadAloudFollow() }
        await("pause control is independent of position switch") { it.findViewById<View>(R.id.iv_pause_aloud).isShown }
    }

    @Test fun returningToLiveSpeechRestoresFollowButDisabledRealtimeKeepsManualReturn() {
        val service = startReadAloudService(paused = false)
        scenario!!.onActivity {
            val chapter = checkNotNull(ReadBook.curTextChapter)
            assertTrue(chapter.pageSize >= 3)
            val speechStart = chapter.getPage(0)!!.lines.first { line -> !line.isTitle }.chapterPosition + 1
            BaseReadAloudService.updateReadAloudChapterIndex(ReadBook.durChapterIndex)
            service.upTtsProgress(speechStart)
        }
        await("service progress highlights the actual first page") {
            ReadBook.durPageIndex == 0 && ReadBook.curTextChapter!!.getPage(0)!!.hasReadAloudSpan
        }
        for (paused in listOf(false, true)) {
            scenario!!.onActivity { if (paused) ReadAloud.pause(it) else ReadAloud.resume(it) }
            await("requested playback state") { BaseReadAloudService.pause == paused }
            prefs.edit().putBoolean(PreferKey.readAloudControlsRealtime, true).commit()
            swipePage(next = true)
            await("manual departure stays detached after navigation (paused=$paused)") {
                ReadBook.durPageIndex == 1 && !ReadAloud.followReadAloudPosition &&
                    it.findViewById<View>(R.id.ll_back_to_speech).isShown
            }
            prefs.edit().putBoolean(PreferKey.readAloudControlsPause, false).commit()
            swipePage(next = false)
            await("return restores follow and highlight without overriding pause switch") {
                ReadBook.durPageIndex == 0 && ReadAloud.followReadAloudPosition &&
                    ReadBook.curTextChapter!!.getPage(0)!!.hasReadAloudSpan &&
                    !it.findViewById<View>(R.id.read_aloud_float_bar_container).isVisible
            }
            assertEquals("Restoring follow must not change playback state", paused, BaseReadAloudService.pause)
            prefs.edit().putBoolean(PreferKey.readAloudControlsPause, true).commit()
            await("pause control reappears on its own switch") { it.findViewById<View>(R.id.iv_pause_aloud).isShown }
            screenshot("aloud-realtime-return-paused-$paused")
        }
        prefs.edit().putBoolean(PreferKey.readAloudControlsRealtime, false).commit()
        swipePage(next = true)
        await("leave with realtime off") { ReadBook.durPageIndex == 1 && !ReadAloud.followReadAloudPosition }
        swipePage(next = false)
        await("realtime off keeps manual return at the speech page") {
            ReadBook.durPageIndex == 0 && !ReadAloud.followReadAloudPosition &&
                it.findViewById<View>(R.id.ll_back_to_speech).isShown
        }
        screenshot("aloud-realtime-off-manual-return")
        onView(withId(R.id.ll_back_to_speech)).perform(click())
        await("original position action still restores follow") {
            ReadAloud.followReadAloudPosition && ReadBook.curTextChapter!!.getPage(0)!!.hasReadAloudSpan
        }
        prefs.edit().putBoolean(PreferKey.readAloudControlsRealtime, true).commit()
        swipePage(next = true)
        await("reader is ahead of the speech cursor") { ReadBook.durPageIndex == 1 && !ReadAloud.followReadAloudPosition }
        scenario!!.onActivity {
            val nextSpeechStart = ReadBook.curTextChapter!!.getPage(1)!!.lines.first().chapterPosition + 1
            service.upTtsProgress(nextSpeechStart)
        }
        await("speech progress catches the displayed page and restores following") {
            ReadBook.durPageIndex == 1 && ReadAloud.followReadAloudPosition &&
                ReadBook.curTextChapter!!.getPage(1)!!.hasReadAloudSpan
        }
        assertTrue("Paused cursor updates must not start playback", BaseReadAloudService.pause)
    }

    @Test fun returnAfterPausedManualPageTurnUsesPreparedCursorWithoutRestartingSpeech() {
        prefs.edit().putBoolean(PreferKey.readAloudFollowManualPage, true)
            .putBoolean(PreferKey.readAloudByPage, false).commit()
        val service = startReadAloudService(paused = false)
        val chapter = checkNotNull(ReadBook.curTextChapter)
        assertTrue(chapter.pageSize >= 3)
        val spoken = chapter.getPage(0)!!.lines.first { !it.isTitle }.chapterPosition + 1
        scenario!!.onActivity {
            BaseReadAloudService.updateReadAloudChapterIndex(ReadBook.durChapterIndex)
            service.upTtsProgress(spoken)
        }
        await("the reader observes speech on the first page") {
            ReadBook.durChapterPos == spoken && chapter.getPage(0)!!.hasReadAloudSpan
        }
        onView(withId(R.id.iv_pause_aloud)).perform(click())
        await("speech paused and the old highlight cleared") {
            BaseReadAloudService.pause && !chapter.getPage(0)!!.hasReadAloudSpan
        }

        // A paused page turn prepares the new position without another engine callback.
        val prepared = chapter.getReadLength(1)
        swipePage(next = true)
        await("manual page turn updates the paused service cursor") {
            ReadBook.durPageIndex == 1 && ReadAloud.followReadAloudPosition &&
                ReadAloud.readAloudChapterStart == prepared && BaseReadAloudService.pause
        }
        val session = speechSession(service)
        scenario!!.onActivity { ReadBook.skipToPage(2) }
        await("seeking detaches the reader from the prepared page") {
            ReadBook.durPageIndex == 2 && !ReadAloud.followReadAloudPosition &&
                it.findViewById<View>(R.id.ll_back_to_speech).isShown
        }
        onView(withId(R.id.ll_back_to_speech)).perform(click())
        await("return highlights the prepared page instead of the last spoken page") {
            val page = it.findViewById<ReadView>(R.id.read_view).curPage.textPage
            ReadAloud.followReadAloudPosition && ReadBook.durChapterPos == prepared &&
                page === chapter.getPage(1) && page.lines.first().isReadAloud
        }
        screenshot("aloud-paused-manual-page-return")
        scenario!!.onActivity {
            assertTrue(BaseReadAloudService.pause)
            assertEquals(prepared, ReadAloud.readAloudChapterStart)
            assertEquals(session, speechSession(service))
        }
    }

    @Test fun initialSpeechChoiceUsesTheNativeDialogAndSurvivesSettingsBackup() {
        prefs.edit().remove(PreferKey.readAloudStart).commit()
        assertTrue(AppConfig.readAloudStartAtSentence)
        scenario!!.onActivity { ReadAloudConfigDialog().showNow(it.supportFragmentManager, "aloud-start-config") }
        var startOrder = -1
        var controlsOrder = -1
        scenario!!.onActivity { activity ->
            val dialog = activity.supportFragmentManager.findFragmentByTag("aloud-start-config") as ReadAloudConfigDialog
            dialog.childFragmentManager.executePendingTransactions()
            val fragment = dialog.childFragmentManager.fragments.single() as
                ReadAloudConfigDialog.ReadAloudPreferenceFragment
            val screen = fragment.preferenceScreen
            val category = screen.getPreference(0) as androidx.preference.PreferenceGroup
            for (index in 0 until category.preferenceCount) {
                when (category.getPreference(index).key) {
                    PreferKey.readAloudStart -> startOrder = index
                    "readAloudControls" -> controlsOrder = index
                }
            }
            fragment.scrollToPreference("readAloudControls")
            category.findPreference<androidx.preference.Preference>(PreferKey.readAloudStart)!!.performClick()
        }
        assertTrue(startOrder >= 0)
        assertEquals("Initial start appears immediately above playback controls", startOrder + 1, controlsOrder)
        onView(withText(R.string.read_aloud_start_page)).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("aloud-start-options-default-sentence")
        onView(withText(R.string.read_aloud_start_page)).inRoot(isDialog()).perform(click())
        assertFalse(AppConfig.readAloudStartAtSentence)
        onView(withText(R.string.read_aloud_start)).check(matches(isDisplayed()))
        screenshot("aloud-start-page-choice")
        pressBack()
        val directory = File(context.cacheDir, "aloud-start-backup-${System.nanoTime()}")
        val unpacked = File(directory, "unpacked").apply { mkdirs() }
        val savedIgnore = HashMap(BackupConfig.ignoreConfig)
        val savedLatest = prefs.all[PreferKey.onlyLatestBackup]
        val menuConfig = TextSelectMenuConfig(listOf("aloudFromHere", "copy"), listOf("aloud")).normalized()
        try {
            BackupConfig.contentKeys.forEach { BackupConfig.ignoreConfig[it] = true }
            BackupConfig.ignoreConfig[BackupConfig.settingContentKey] = false
            prefs.edit().putBoolean(PreferKey.onlyLatestBackup, true)
                .putString(PreferKey.textSelectMenuConfig, menuConfig.toJson())
                .putString(PreferKey.systemSpeechPunctuation, "comma")
                .putBoolean(PreferKey.readAloudByPage, false)
                .putInt(PreferKey.contentSelectSpeakMod, 1).commit()
            runBlocking(Dispatchers.IO) { Backup.backupLocked(context, directory.path, uploadWebDav = false) }
            val archive = directory.listFiles()!!.single { it.extension == "zip" }
            ZipFile(archive).use { zip ->
                val entry = zip.getEntry("config.xml") ?: error("Settings missing from real backup")
                File(unpacked, "config.xml").outputStream().use { output -> zip.getInputStream(entry).copyTo(output) }
            }
            prefs.edit().putString(PreferKey.readAloudStart, "sentence")
                .remove(PreferKey.systemSpeechPunctuation)
                .remove(PreferKey.textSelectMenuConfig).putBoolean(PreferKey.readAloudByPage, true)
                .putInt(PreferKey.contentSelectSpeakMod, 0).commit()
            runBlocking(Dispatchers.IO) { Restore.restoreLocked(unpacked.path) }
            assertFalse("Real settings restore preserves page start", AppConfig.readAloudStartAtSentence)
            assertEquals(menuConfig, loadTextSelectMenuConfig(context))
            assertFalse(prefs.getBoolean(PreferKey.readAloudByPage, true))
            assertEquals("comma", prefs.getString(PreferKey.systemSpeechPunctuation, null))
            assertEquals(1, prefs.getInt(PreferKey.contentSelectSpeakMod, -1))
            scenario!!.onActivity { ReadAloudConfigDialog().showNow(it.supportFragmentManager, "aloud-start-restored") }
            scenario!!.onActivity { activity ->
                val dialog = activity.supportFragmentManager.findFragmentByTag("aloud-start-restored") as ReadAloudConfigDialog
                dialog.childFragmentManager.executePendingTransactions()
                val fragment = dialog.childFragmentManager.fragments.single() as ReadAloudConfigDialog.ReadAloudPreferenceFragment
                val preference = fragment.findPreference<androidx.preference.ListPreference>(PreferKey.readAloudStart)!!
                assertEquals("page", preference.value)
                fragment.scrollToPreference("readAloudControls")
                preference.performClick()
            }
            onView(withText(R.string.read_aloud_start_sentence)).inRoot(isDialog()).check(matches(isDisplayed()))
            screenshot("aloud-start-options-restored-page")
            onView(withText(R.string.read_aloud_start_sentence)).inRoot(isDialog()).perform(click())
            assertTrue(AppConfig.readAloudStartAtSentence)
            screenshot("aloud-start-sentence-choice")
            pressBack()
        } finally {
            BackupConfig.ignoreConfig.clear()
            BackupConfig.ignoreConfig.putAll(savedIgnore)
            prefs.edit().apply {
                if (savedLatest == null) remove(PreferKey.onlyLatestBackup)
                else putBoolean(PreferKey.onlyLatestBackup, savedLatest as Boolean)
            }.commit()
            directory.deleteRecursively()
        }
    }

    private fun withCrossPageSystemSpeech(
        first: String,
        option: Int,
        value: String,
        verify: (TTSReadAloudService, RecordingSpeech, UtteranceProgressListener) -> Unit
    ) {
        prefs.edit().remove(PreferKey.systemSpeechPunctuation)
            .putBoolean(PreferKey.readAloudByPage, false).commit()
        val dialog = ReadAloudConfigDialog()
        lateinit var punctuation: androidx.preference.ListPreference
        scenario!!.onActivity {
            dialog.showNow(it.supportFragmentManager, "system-speech-punctuation")
            dialog.childFragmentManager.executePendingTransactions()
            val fragment = dialog.childFragmentManager.fragments.single() as
                ReadAloudConfigDialog.ReadAloudPreferenceFragment
            punctuation = checkNotNull(fragment.findPreference<androidx.preference.ListPreference>(
                PreferKey.systemSpeechPunctuation
            ))
            assertEquals("auto", punctuation.value)
            val byPage = checkNotNull(fragment.findPreference<androidx.preference.TwoStatePreference>(
                PreferKey.readAloudByPage
            ))
            byPage.isChecked = true
            assertFalse(punctuation.isEnabled)
            byPage.isChecked = false
            assertTrue(punctuation.isEnabled)
            fragment.scrollToPreference(PreferKey.systemSpeechPunctuation)
            punctuation.performClick()
        }
        if (value == "comma") {
            onView(withText(R.string.system_speech_punctuation_sentence)).inRoot(isDialog())
                .check(matches(isDisplayed()))
            screenshot("system-speech-punctuation-options")
            onView(withText(R.string.system_speech_punctuation_sentence)).inRoot(isDialog()).perform(click())
            assertEquals("sentence", prefs.getString(PreferKey.systemSpeechPunctuation, null))
            scenario!!.onActivity { punctuation.performClick() }
        }
        onView(withText(option)).inRoot(isDialog()).perform(click())
        assertEquals(value, prefs.getString(PreferKey.systemSpeechPunctuation, null))
        if (value == "paragraph") screenshot("system-speech-paragraph-selected")
        scenario!!.onActivity { dialog.dismissNow() }

        val file = checkNotNull(textFile)
        file.writeText("$first\n下一自然段。")
        val fixture = checkNotNull(book)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = fixture.bookUrl, url = "aloud-menu-chapter",
            title = "Playback controls", start = 0L, end = file.length()))
        scenario!!.onActivity {
            TextFile.clear()
            ReadBook.clearTextChapter()
            ReadBook.loadContent(resetPageOffset = true)
        }
        await("the configured speech fixture spans multiple rendered pages") {
            ReadBook.curTextChapter?.let { chapter ->
                chapter.isCompleted && chapter.pageSize > 1 && chapter.paragraphs.any {
                    it.text.contains(first) && it.firstLine.textPage !== it.lastLine.textPage
                }
            } == true
        }
        val service = startReadAloudService(paused = false)
        val recorder = RecordingSpeech(context)
        fun field(name: String) = TTSReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
        try {
            scenario!!.onActivity { activity ->
                field("textToSpeech").set(service, recorder)
                field("ttsInitFinish").setBoolean(service, true)
                val chapter = checkNotNull(ReadBook.curTextChapter)
                val paragraph = chapter.paragraphs.first { it.text.contains(first) }
                val position = paragraph.chapterPosition + paragraph.text.indexOf(first)
                val page = chapter.getPageIndexByCharIndex(position)
                ReadAloud.play(activity, pageIndex = page, startPos = position - chapter.getReadLength(page))
            }
            verify(service, recorder, field("ttsUtteranceListener").get(service) as UtteranceProgressListener)
        } finally {
            scenario!!.onActivity { service.clearTTS() }
            recorder.shutdown()
        }
    }

    @Test fun systemSpeechParagraphKeepsMultiSentenceQuotesAndParenthesesAcrossPages() {
        val crossing = "括号里的内容，跨页也不断句。".repeat(160)
        val first = "“Sentence one. (First aside. $crossing Second aside.) Sentence two.”"
        assertTrue(first.length < TextToSpeech.getMaxSpeechInputLength())
        withCrossPageSystemSpeech(
            first, R.string.system_speech_punctuation_paragraph, "paragraph"
        ) { _, recorder, _ ->
            await("both natural paragraphs reach the speech engine") {
                recorder.calls.lastOrNull()?.text?.trimStart() == "下一自然段。"
            }
            val calls = synchronized(recorder.calls) { recorder.calls.toList() }
            assertEquals(2, calls.size)
            assertEquals(first, calls.first().text)
            assertEquals("下一自然段。", calls.last().text.trimStart())
            assertTrue(calls.all { it.last })
            assertEquals(calls.first().position + first.length + 1, calls.last().position)
        }
    }

    @Test fun systemSpeechPunctuationUsesTheSettingsChoiceAndKeepsTheCrossPageHighlight() {
        val crossing = "跨页朗读仍然需要保留整段高亮".repeat(160)
        val first = "先读，接着读。$crossing，读完了。"
        withCrossPageSystemSpeech(
            first, R.string.system_speech_punctuation_comma, "comma"
        ) { service, recorder, listener ->
            await("the chosen punctuation creates four utterances in the first paragraph") {
                recorder.calls.size >= 5
            }
            val calls = synchronized(recorder.calls) { recorder.calls.toList() }
            assertEquals(listOf("先读，", "接着读。", "$crossing，", "读完了。"),
                calls.take(4).map { it.text })
            assertEquals(listOf(false, false, false, true), calls.take(4).map { it.last })
            val utterance = calls[2]
            val chapter = checkNotNull(ReadBook.curTextChapter)
            val nextPage = chapter.getPageIndexByCharIndex(utterance.position) + 1
            val boundary = chapter.getReadLength(nextPage)
            val offset = boundary - utterance.position
            assertTrue(offset in 1 until utterance.text.lastIndex)
            val paragraphIndex = service.nowSpeak
            calls.take(2).forEach {
                listener.onStart(it.id)
                listener.onDone(it.id)
            }
            listener.onStart(utterance.id)
            listener.onRangeStart(utterance.id, offset, offset + 1, 0)
            await("speech follows the actual position while highlighting the full paragraph") {
                ReadBook.durPageIndex == nextPage && ReadAloud.readAloudChapterStart == boundary &&
                    aloudHighlightMatchesPosition(boundary)
            }
            assertEquals(paragraphIndex, service.nowSpeak)
            screenshot("system-speech-punctuation-cross-page")

            scenario!!.onActivity { ReadAloud.pause(it) }
            await("speech pauses within the current natural paragraph") { BaseReadAloudService.pause }
            recorder.calls.clear()
            scenario!!.onActivity { ReadAloud.resume(it) }
            await("the service resumes from the current utterance offset") { recorder.calls.isNotEmpty() }
            val resumed = recorder.calls.first()
            assertEquals(utterance.position, resumed.position)
            assertEquals(utterance.text, resumed.text)
        }
    }

    @Test fun wholeParagraphQueueAndActualRangesPreserveExactHighlightsWithoutRestart() {
        val file = checkNotNull(textFile)
        var firstParagraph = "先读完的句子。" + "当前句子需要连续阅读并且跨过多个页面".repeat(180) + "。"
        val secondParagraph = "下一段也要保持原来的朗读顺序。".repeat(160)
        file.writeText("$firstParagraph\n$secondParagraph")
        val fixture = checkNotNull(book)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = fixture.bookUrl, url = "aloud-menu-chapter",
            title = "Playback controls", start = 0L, end = file.length()))
        scenario!!.onActivity {
            TextFile.clear()
            ReadBook.clearTextChapter()
            ReadBook.loadContent(resetPageOffset = true)
        }
        await("long paragraph spans actual reader pages") {
            ReadBook.curTextChapter?.isCompleted == true && ReadBook.curTextChapter!!.pageSize > 3 &&
                it.findViewById<ReadView>(R.id.read_view).curPage.textPage.textChapter === ReadBook.curTextChapter
        }
        scenario!!.onActivity {
            val chapter = ReadBook.curTextChapter!!
            val boundary = chapter.getReadLength(1)
            val paragraph = chapter.paragraphs.first { boundary in it.chapterIndices }
            val offset = boundary - paragraph.chapterPosition - paragraph.text.indexOf("先读完的句子。")
            firstParagraph = firstParagraph.replaceRange(offset - 1, offset + 2, "养老院")
            file.writeText("$firstParagraph\n$secondParagraph")
            TextFile.clear()
            ReadBook.clearTextChapter()
            ReadBook.loadContent(resetPageOffset = true)
        }
        await("the reported word straddles a real rendered page boundary") {
            val chapter = ReadBook.curTextChapter
            chapter?.isCompleted == true && chapter.pageSize > 3 &&
                chapter.getPage(0)!!.text.endsWith("养") && chapter.getPage(1)!!.text.startsWith("老院")
        }
        val service = startReadAloudService(paused = false)
        val recorder = RecordingSpeech(context)
        fun field(name: String) = TTSReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
        scenario!!.onActivity {
            field("textToSpeech").set(service, recorder)
            field("ttsInitFinish").setBoolean(service, true)
        }
        val listener = field("ttsUtteranceListener").get(service) as UtteranceProgressListener
        var previousId: String? = null
        try {
            for (splitByPage in listOf(false, true)) for (mode in listOf("sentence", "page")) {
                prefs.edit().putString(PreferKey.readAloudStart, mode)
                    .putBoolean(PreferKey.readAloudByPage, splitByPage).commit()
                recorder.calls.clear()
                var expected = 0
                var requested = 0
                val previousSession = (field("playbackSessionId").get(service) as AtomicLong).get()
                scenario!!.onActivity { activity ->
                    val chapter = ReadBook.curTextChapter!!
                    requested = chapter.getReadLength(1)
                    val paragraph = chapter.paragraphs.first { requested in it.chapterIndices }
                    expected = if (mode == "page") requested else paragraph.chapterPosition +
                        io.legado.app.service.findReadAloudSentenceStart(paragraph.text, requested - paragraph.chapterPosition)
                    ReadAloud.play(activity, pageIndex = 1,
                        rewindToSentenceStart = AppConfig.readAloudStartAtSentence)
                }
                await("real TTS preparation and queued paragraphs") {
                    (field("playbackSessionId").get(service) as AtomicLong).get() > previousSession &&
                        service.readAloudNumber == expected && recorder.calls.size >= 2 &&
                        recorder.calls.first().position == expected && recorder.calls.last().last &&
                        recorder.calls.last().id.split(':')[2].toInt() == service.contentList.lastIndex
                }
                val calls = synchronized(recorder.calls) { recorder.calls.toList() }
                previousId?.let { staleId ->
                    listener.onStart(staleId)
                    listener.onRangeStart(staleId, 123, 124, 0)
                    instrumentation.waitForIdleSync()
                    assertEquals("Old queued callbacks cannot move the new session", expected,
                        ReadAloud.readAloudChapterStart)
                }
                previousId = calls.first().id
                assertEquals(expected, calls.first().position)
                if (!splitByPage && mode == "sentence") {
                    assertTrue("A word crossing the page reaches TTS in a single utterance",
                        calls.first().text.contains("养老院"))
                }
                assertEquals(ReadBook.curTextChapter!!.getPageIndexByCharIndex(expected), service.pageIndex)
                assertEquals(TextToSpeech.QUEUE_FLUSH, calls.first().mode)
                assertTrue(calls.drop(1).all { it.mode == TextToSpeech.QUEUE_ADD })
                val expectedQueued = service.contentList.drop(service.nowSpeak).mapIndexed { index, text ->
                    if (index == 0) text.substring(service.paragraphStartPos) else text
                }.joinToString("")
                assertEquals("Paragraph queuing neither repeats nor drops spoken characters", expectedQueued,
                    calls.joinToString("") { it.text })
                assertTrue(calls.all { it.text.length <= TextToSpeech.getMaxSpeechInputLength() })
                val byParagraph = calls.groupBy { it.id.split(':')[2].toInt() }
                assertEquals((service.nowSpeak..service.contentList.lastIndex).toList(), byParagraph.keys.toList())
                byParagraph.forEach { (index, parts) ->
                    val offset = if (index == service.nowSpeak) service.paragraphStartPos else 0
                    assertEquals(service.contentList[index].substring(offset), parts.joinToString("") { it.text })
                    assertTrue(parts.last().last)
                    assertTrue(parts.dropLast(1).none { it.last })
                    parts.zipWithNext().forEach { (left, right) ->
                        assertEquals(left.position + left.text.length, right.position)
                    }
                    if (splitByPage || index == service.nowSpeak) assertEquals(1, parts.size)
                }
                val session = (field("playbackSessionId").get(service) as AtomicLong).get()
                val stops = recorder.stops
                val staleInit = field("ttsInitGeneration").getLong(service) - 1
                scenario!!.onActivity {
                    dispatchTtsInit(service, staleInit, TextToSpeech.SUCCESS)
                    dispatchTtsInit(service, staleInit, TextToSpeech.ERROR)
                }
                assertEquals("A cleared engine's late initialization cannot requeue active speech",
                    session, (field("playbackSessionId").get(service) as AtomicLong).get())
                assertEquals(calls.size, recorder.calls.size)
                listener.onStart(calls.first().id)
                await("initial highlight matches the configured paragraph or page range") {
                    ReadAloud.readAloudChapterStart == expected && ReadBook.durChapterPos == expected &&
                        aloudHighlightMatchesPosition(expected)
                }
                val samePagePosition = expected + 3
                listener.onRangeStart(calls.first().id, 3, 4, 0)
                await("a range updates the real cursor while preserving the configured highlight") {
                    ReadAloud.readAloudChapterStart == samePagePosition && aloudHighlightMatchesPosition(samePagePosition)
                }
                screenshot("aloud-start-$mode-split-$splitByPage-exact-character")
                if (!splitByPage) {
                    val chapter = ReadBook.curTextChapter!!
                    val boundary = chapter.getReadLength(chapter.getPageIndexByCharIndex(expected) + 1)
                    assertTrue("A queued paragraph must contain both sides of the real page boundary",
                        boundary > calls.first().position && boundary + 1 < calls.first().position + calls.first().text.length)
                    listener.onRangeStart(calls.first().id, boundary - calls.first().position,
                        boundary - calls.first().position + 1, 0)
                    await("a real range crosses the page inside the same utterance") {
                        ReadBook.durChapterPos == boundary && aloudHighlightMatchesPosition(boundary)
                    }
                    assertEquals("Range following never requeues the paragraph", calls.size, recorder.calls.size)
                }
                var next = calls[1]
                assertTrue("A complete paragraph finishes with one final callback", calls.first().last)
                val paragraphBefore = service.nowSpeak
                listener.onDone(calls.first().id)
                instrumentation.waitForIdleSync()
                assertEquals("A final utterance advances exactly one prepared paragraph",
                    paragraphBefore + 1, service.nowSpeak)
                // Without ranges, only actual paragraph starts provide a new speech position.
                listener.onStart(next.id)
                await("range-less engine follows the next paragraph at its actual start") {
                    ReadAloud.readAloudChapterStart == next.position && ReadBook.durChapterPos == next.position &&
                        ReadBook.durPageIndex == ReadBook.curTextChapter!!.getPageIndexByCharIndex(next.position) &&
                        aloudHighlightMatchesPosition(next.position)
                }
                assertEquals("Page following does not stop the audio endpoint", stops, recorder.stops)
                assertEquals("Page following preserves the queued speech session", session,
                    (field("playbackSessionId").get(service) as AtomicLong).get())
                if (!splitByPage) {
                    val chapter = ReadBook.curTextChapter!!
                    val page = chapter.getPageIndexByCharIndex(next.position)
                    val boundary = chapter.getReadLength(page + 1)
                    val firstStop = chapter.getContent().indexOf('。', boundary - 1) + 1
                    assertFalse("The first stop is inside the second paragraph", next.last)
                    assertEquals(firstStop, next.position + next.text.length)
                    listener.onDone(next.id)
                    next = calls[2]
                    assertEquals(firstStop, next.position)
                    listener.onStart(next.id)
                    await("without ranges the next chunk turns the page and keeps the natural paragraph") {
                        ReadBook.durPageIndex == page + 1 && ReadBook.durChapterPos == firstStop &&
                            service.nowSpeak == paragraphBefore + 1 && aloudHighlightMatchesPosition(firstStop)
                    }
                    assertEquals(firstStop, service.readAloudNumber)
                    assertEquals(calls[1].text.length, service.paragraphStartPos)
                    assertEquals(stops, recorder.stops)
                    assertEquals(calls.size, recorder.calls.size)
                    assertEquals(session, (field("playbackSessionId").get(service) as AtomicLong).get())
                }
                assertFalse(BaseReadAloudService.pause)
                screenshot("aloud-start-$mode-split-$splitByPage-next-page")
                File(context.getExternalFilesDir("ui-regression"), "aloud-start-$mode-split-$splitByPage-queue.txt").writeText(
                    "requested=$requested, actual=$expected, session=$session, stops=$stops\n" +
                        calls.joinToString("\n") { "${it.id}: mode=${it.mode}, length=${it.text.length}" })
                val pageBeforeSwipe = ReadBook.durPageIndex
                val downTime = SystemClock.uptimeMillis()
                fun touch(view: ReadView, action: Int, x: Float) {
                    MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                        view.width * x, view.height * .4f, 0).also {
                        view.dispatchTouchEvent(it)
                        it.recycle()
                    }
                }
                scenario!!.onActivity { touch(it.findViewById(R.id.read_view), MotionEvent.ACTION_DOWN, .8f) }
                listener.onRangeStart(next.id, 3, 4, 0)
                instrumentation.waitForIdleSync()
                assertEquals(next.position + 3, ReadAloud.readAloudChapterStart)
                scenario!!.onActivity {
                    val view = it.findViewById<ReadView>(R.id.read_view)
                    touch(view, MotionEvent.ACTION_MOVE, .5f)
                    touch(view, MotionEvent.ACTION_MOVE, .2f)
                    touch(view, MotionEvent.ACTION_UP, .2f)
                }
                await("a same-page range during touch-down does not swallow the manual page turn") {
                    ReadBook.durPageIndex == pageBeforeSwipe + 1 && !ReadAloud.followReadAloudPosition
                }
                if (!splitByPage) {
                    await("manual page turns retain the entire spoken paragraph highlight") {
                        aloudHighlightMatchesPosition(next.position + 3)
                    }
                    assertEquals("Manual page turns do not restart speech", session,
                        (field("playbackSessionId").get(service) as AtomicLong).get())
                    assertEquals(calls.size, recorder.calls.size)
                    screenshot("aloud-detached-$mode-whole-paragraph")
                }
            }
        } finally {
            scenario!!.onActivity { service.clearTTS() }
            recorder.shutdown()
        }
    }

    @Test fun deviceEngineKeepsDetachedCrossPageParagraphHighlighted() {
        val engine = InstrumentationRegistry.getArguments().getString("readAloudTestEngine")
        assumeTrue("A configured device TTS engine is required", !engine.isNullOrBlank())
        val file = checkNotNull(textFile)
        file.writeText("跨页朗读测试，养老院这个词应连续朗读，手动翻页仍保持整段高亮。".repeat(240) + "\n下一自然段。")
        val fixture = checkNotNull(book)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = fixture.bookUrl, url = "aloud-menu-chapter",
            title = "Playback controls", start = 0L, end = file.length()))
        prefs.edit().putBoolean(PreferKey.readAloudByPage, false)
            .putBoolean(PreferKey.recordLog, true)
            .putBoolean(PreferKey.readAloudFollowManualPage, false)
            .putBoolean(PreferKey.readAloudControlsRealtime, false).commit()
        scenario!!.onActivity {
            it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            TextFile.clear()
            ReadBook.clearTextChapter()
            ReadBook.loadContent(resetPageOffset = true)
        }
        await("device fixture spans at least three rendered pages") {
            ReadBook.curTextChapter?.isCompleted == true && ReadBook.curTextChapter!!.pageSize >= 3
        }
        shell("pm grant ${context.packageName} $notificationPermission")
        shell("dumpsys deviceidle whitelist +${context.packageName}")
        serviceStarted = true
        scenario!!.onActivity { activity ->
            ReadBook.book!!.setTtsEngine(org.json.JSONObject()
                .put("title", "Device regression").put("value", engine).toString())
            ReadAloud.upReadAloudClass()
            ReadAloud.play(activity, startPos = ReadBook.curTextChapter!!.paragraphs.first { it.length > 4000 }.chapterPosition)
        }
        await("device engine starts real speech with a highlighted paragraph") {
            val service = readAloudService() ?: return@await false
            val listener = TTSReadAloudService::class.java.getDeclaredField("ttsUtteranceListener")
                .apply { isAccessible = true }.get(service)
            val started = listener.javaClass.getDeclaredField("startCallbackLogged")
                .apply { isAccessible = true }.getBoolean(listener)
            started && BaseReadAloudService.isPlay() && aloudHighlightMatchesPosition(ReadAloud.readAloudChapterStart)
        }
        val service = checkNotNull(readAloudService())
        val session = TTSReadAloudService::class.java.getDeclaredField("playbackSessionId")
            .apply { isAccessible = true }.get(service) as AtomicLong
        val initialSession = session.get()
        repeat(2) { index ->
            swipePage(next = true)
            await("device speech keeps the detached page ${index + 1} highlighted") {
                ReadBook.durPageIndex == index + 1 && !ReadAloud.followReadAloudPosition &&
                    aloudHighlightMatchesPosition(ReadAloud.readAloudChapterStart)
            }
            assertEquals("Manual browsing preserves the real engine session", initialSession, session.get())
            assertFalse(BaseReadAloudService.pause)
            scenario!!.onActivity { activity ->
                val page = activity.findViewById<ReadView>(R.id.read_view).curPage.textPage
                assertTrue("Displayed page is the browsed chapter page", page === ReadBook.curTextChapter!!.getPage(ReadBook.durPageIndex))
                assertTrue("Displayed page retains highlighted lines", page.lines.all { it.isReadAloud })
            }
            screenshot("aloud-device-$engine-page-${index + 1}", ReadBookConfig.textAccentColor)
        }
        scenario!!.onActivity { ReadAloud.pause(it) }
        await("pause clears the whole cross-page highlight") {
            BaseReadAloudService.pause && ReadBook.curTextChapter!!.pages.none { it.hasReadAloudSpan }
        }
        scenario!!.onActivity { ReadAloud.resume(it) }
        await("resume restores the spoken paragraph without moving the browsed page") {
            BaseReadAloudService.isPlay() && ReadBook.durPageIndex == 2 &&
                aloudHighlightMatchesPosition(ReadAloud.readAloudChapterStart)
        }
        scenario!!.onActivity { ReadAloud.stop(it) }
        await("stop clears all cross-page highlights") {
            !BaseReadAloudService.isRun && ReadBook.curTextChapter!!.pages.none { it.hasReadAloudSpan }
        }
    }

    @Test fun oversizedParagraphUsesOnlyTheEngineLimitAndKeepsItsSingleParagraphCursor() {
        val file = checkNotNull(textFile)
        val beforeComma = "甲".repeat(3999) + "😀" + "乙".repeat(3500) + "，"
        file.writeText(beforeComma + "养老院完整长段落".repeat(300) + "。\n最后一段。")
        val fixture = checkNotNull(book)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = fixture.bookUrl, url = "aloud-menu-chapter",
            title = "Playback controls", start = 0L, end = file.length()))
        prefs.edit().putBoolean(PreferKey.readAloudByPage, false).commit()
        scenario!!.onActivity {
            TextFile.clear()
            ReadBook.clearTextChapter()
            ReadBook.loadContent(resetPageOffset = true)
        }
        await("oversized paragraph laid out by the reader") {
            ReadBook.curTextChapter?.isCompleted == true &&
                ReadBook.curTextChapter!!.paragraphs.any { it.length > TextToSpeech.getMaxSpeechInputLength() }
        }
        val service = startReadAloudService(paused = false)
        val recorder = RecordingSpeech(context)
        fun field(name: String) = TTSReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
        try {
            scenario!!.onActivity { activity ->
                field("textToSpeech").set(service, recorder)
                field("ttsInitFinish").setBoolean(service, true)
                val start = ReadBook.curTextChapter!!.paragraphs.first { it.length > 4000 }.chapterPosition
                ReadAloud.play(activity, pageIndex = 0, startPos = start)
            }
            await("all maximum-sized chunks and final paragraph queued") {
                recorder.calls.size >= 4 && recorder.calls.last().id.split(':')[2].toInt() == service.contentList.lastIndex
            }
            val calls = synchronized(recorder.calls) { recorder.calls.toList() }
            assertEquals(service.contentList.drop(service.nowSpeak).joinToString(""), calls.joinToString("") { it.text })
            assertTrue(calls.all { it.text.length <= TextToSpeech.getMaxSpeechInputLength() })
            val commaChunk = calls.first { it.text.endsWith('，') }
            assertFalse(commaChunk.last)
            assertEquals(commaChunk.position + commaChunk.text.length, calls[calls.indexOf(commaChunk) + 1].position)
            assertTrue(calls.any { it.text.length > ReadBook.curTextChapter!!.pages.maxOf { page -> page.text.length } })
            assertFalse(calls.any { Character.isHighSurrogate(it.text.last()) || Character.isLowSurrogate(it.text.first()) })
            assertFalse(calls.first().last)
            val paragraphBefore = service.nowSpeak
            val listener = field("ttsUtteranceListener").get(service) as UtteranceProgressListener
            listener.onDone(calls.first().id)
            instrumentation.waitForIdleSync()
            assertEquals("Only the paragraph's final chunk advances the paragraph cursor", paragraphBefore, service.nowSpeak)
        } finally {
            scenario!!.onActivity { service.clearTTS() }
            recorder.shutdown()
        }
    }

    @Test fun htmlRuleConsumesOnePositionAfterAHeading() {
        // The rule draws three dashes but occupies a single character in the chapter.
        val heading = "标题\n"
        val page = TextPage(text = heading + HR_PLACE_CHAR + "\n正文")
        val rule = TextLine(text = HR_PLACE_CHAR + "\n", pagePosition = heading.length, isHtml = true)
        rule.addColumn(TextHtmlColumn(0f, 100f, HR_PLACE_STR, 16f, null, null))
        page.addLine(TextLine(text = heading, isHtml = true, isParagraphEnd = true))
        page.addLine(rule)
        assertEquals(heading.length, page.getPosByLineColumn(1, 0))
        assertEquals(heading.length + 1, page.getPosByLineColumn(1, 1))
    }

    @Test fun selectedReadFromHereUsesStoredOffsetsAfterHtmlAndPlainHeadings() {
        val fixture = checkNotNull(book)
        val savedAdapt = AppConfig.adaptSpecialStyle
        try {
            AppConfig.adaptSpecialStyle = true
            val contents = listOf(
                "<usehtml><h1>标题</h1><br><p>甲😀读乙</p></usehtml>",
                "[newpage]", "　　小标题", "　　甲😀测乙"
            )
            val chapter = runBlocking {
                withTimeout(30_000) {
                    val layout = ChapterProvider.getTextChapterAsync(
                        this, fixture, BookChapter(bookUrl = fixture.bookUrl, url = "selection-offset"),
                        "", BookContent(false, contents, null), 1, saveChapterData = false
                    )
                    for (ignored in layout.layoutChannel) Unit
                    layout
                }
            }
            scenario!!.onActivity {
                for (marker in listOf("读", "测")) {
                    val page = chapter.pages.single { marker in it.text }
                    val lineIndex = page.lines.indexOfFirst { marker in it.text }
                    val line = page.lines[lineIndex]
                    assertEquals(marker == "读", line.isHtml)
                    val column = line.columns.indexOfFirst { it is TextBaseColumn && it.charData == marker }
                    assertTrue(column > 0)
                    val position = page.getPosByLineColumn(lineIndex, column)
                    assertEquals(chapter.getContent().indexOf(marker), page.chapterPosition + position)
                    assertTrue(chapter.getNeedReadAloud(page.index, false, position).startsWith(marker + "乙"))
                    page.upPageAloudSpan(position)
                    assertEquals(marker + "乙", line.columns.filterIsInstance<TextBaseColumn>()
                        .filter { it.isReadAloud }.joinToString("") { it.charData })
                    chapter.upParagraphAloudSpan(line.chapterPosition)
                    assertTrue(line.isReadAloud)
                    assertTrue(page.lines.take(lineIndex).none { it.isReadAloud })
                    assertTrue(line.columns.filterIsInstance<TextBaseColumn>().all { it.isReadAloud })
                    chapter.upParagraphAloudSpan(page.chapterPosition + position)
                    assertEquals(marker + "乙", line.columns.filterIsInstance<TextBaseColumn>()
                        .filter { it.isReadAloud }.joinToString("") { it.charData })
                }
                val message = TextPage(text = "提示\n甲读乙").format()
                assertEquals(message.text.indexOf("读"), message.getPosByLineColumn(1, 1))
            }
        } finally {
            AppConfig.adaptSpecialStyle = savedAdapt
        }
    }

    @Test fun selectedReadFromHereStartsAtTheFirstCharacterRegardlessOfLegacyMode() {
        val service = startReadAloudService(paused = false)
        val recorder = RecordingSpeech(context)
        val selectedRecorder = RecordingSpeech(context)
        fun field(name: String) = TTSReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
        scenario!!.onActivity { activity ->
            field("textToSpeech").set(service, recorder)
            field("ttsInitFinish").setBoolean(service, true)
            val helper = TTS()
            TTS::class.java.getDeclaredField("textToSpeech").apply { isAccessible = true }.set(helper, selectedRecorder)
            ReadBookActivity::class.java.getDeclaredField("tts").apply { isAccessible = true }.set(activity, helper)
        }
        val listener = field("ttsUtteranceListener").get(service) as UtteranceProgressListener
        try {
            for (legacyMode in listOf(0, 1)) for (byPage in listOf(false, true)) {
                prefs.edit().putInt(PreferKey.contentSelectSpeakMod, legacyMode)
                    .putString(PreferKey.readAloudStart, if (byPage) "page" else "sentence")
                    .putBoolean(PreferKey.readAloudByPage, byPage).commit()
                recorder.calls.clear()
                val selected = selectBodyWord()
                screenshot("aloud-selection-mode-$legacyMode-page-$byPage-menu")
                onView(withText(R.string.read_aloud_from_here)).inRoot(isPlatformPopup()).perform(click())
                await("selection menu prepares the actual service at the first selected UTF-16 position") {
                    recorder.calls.isNotEmpty() && service.readAloudNumber == selected.position &&
                        recorder.calls.first().position == selected.position
                }
                assertEquals(selected.paragraphTail, recorder.calls.first().text)
                assertTrue("Continuation includes unselected text", recorder.calls.first().text.length > selected.text.length)
                assertEquals(legacyMode, prefs.getInt(PreferKey.contentSelectSpeakMod, -1))
                assertTrue("Independent action does not use the selected-text helper", selectedRecorder.calls.isEmpty())
                listener.onStart(recorder.calls.first().id)
                await("selection highlight starts exactly at the selected character") { exactAloudStart(selected.position) }
            }
            prefs.edit().putInt(PreferKey.contentSelectSpeakMod, 0).commit()
            val selected = selectBodyWord()
            val session = (field("playbackSessionId").get(service) as AtomicLong).get()
            val queued = recorder.calls.size
            onView(withText(R.string.read_aloud)).inRoot(isPlatformPopup()).perform(click())
            await("legacy selection-only action reaches its own speech endpoint") { selectedRecorder.calls.any { it.text.isNotEmpty() } }
            assertEquals(selected.text, selectedRecorder.calls.filter { it.text.isNotEmpty() }.joinToString("") { it.text })
            assertEquals("Legacy selection-only speech does not replace the book queue", queued, recorder.calls.size)
            assertEquals(session, (field("playbackSessionId").get(service) as AtomicLong).get())
        } finally {
            scenario!!.onActivity { service.clearTTS() }
            recorder.shutdown()
        }
    }

    @Test fun selectedReadFromHereUsesTheBooksHttpEngineInBufferedAndStreamingModes() {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        // A real decodable clip keeps the first paragraph active while its start is inspected.
        val dataSize = 8000 * 2 * 20
        val wav = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + dataSize); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000)
            putShort(2); putShort(16); put("data".toByteArray()); putInt(dataSize)
        }.array()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                requests.add(session.parameters["text"]?.firstOrNull().orEmpty())
                return newFixedLengthResponse(Response.Status.OK, "audio/wav", wav.inputStream(), wav.size.toLong())
            }
        }.also { it.start() }
        val engine = HttpTTS(name = "Selection HTTP ${System.nanoTime()}",
            url = "http://127.0.0.1:${server.listeningPort}/speech?text={{java.encodeURI(speakText)}}")
        appDb.httpTTSDao.insert(engine)
        shell("pm grant ${context.packageName} $notificationPermission")
        shell("dumpsys deviceidle whitelist +${context.packageName}")
        try {
            for (streaming in listOf(false, true)) {
                prefs.edit().putBoolean(PreferKey.cronet, false)
                    .putBoolean(PreferKey.streamReadAloudAudio, streaming)
                    .putBoolean(PreferKey.readAloudByPage, false)
                    .putBoolean(PreferKey.readAloudWakeLock, false)
                    .putInt(PreferKey.ttsTimer, 0).putInt(PreferKey.contentSelectSpeakMod, 0)
                    .putString(PreferKey.readAloudStart, "sentence").commit()
                requests.clear()
                scenario!!.onActivity { ReadBook.book!!.setTtsEngine(engine.id.toString()) }
                val selected = selectBodyWord()
                onView(withText(R.string.read_aloud_from_here)).inRoot(isPlatformPopup()).perform(click())
                await("selection starts the configured HTTP service and sends the exact continuation") {
                    readAloudService(HttpReadAloudService::class.java) != null && requests.isNotEmpty()
                }
                assertEquals(selected.paragraphTail, requests.first())
                assertEquals(engine.id, ReadAloud.httpTTS?.id)
                assertEquals(null, readAloudService())
                scenario!!.onActivity {
                    val service = checkNotNull(readAloudService(HttpReadAloudService::class.java))
                    val paragraph = service.textChapter!!.getParagraphs(false)[service.nowSpeak]
                    assertEquals(selected.position, paragraph.chapterPosition + service.paragraphStartPos)
                    if (streaming) {
                        // Simulate consecutive HTTP media callbacks at the first character of page 2.
                        val secondPage = checkNotNull(service.textChapter!!.getPage(1)).chapterPosition
                        val previous = BaseReadAloudService.immersiveListenActive
                        try {
                            BaseReadAloudService.immersiveListenActive = true
                            service.updateSpeechPage(secondPage)
                            service.updateSpeechPage(secondPage + 1)
                            assertEquals(1, ReadBook.durPageIndex)
                            assertEquals(1, service.pageIndex)
                            assertEquals(secondPage + 1, ReadBook.durChapterPos)
                        } finally {
                            BaseReadAloudService.immersiveListenActive = previous
                        }
                    }
                }
                context.stopService(Intent(context, HttpReadAloudService::class.java))
                await("HTTP service stopped before next playback mode") {
                    readAloudService(HttpReadAloudService::class.java) == null && !BaseReadAloudService.isRun
                }
                // A distinct engine key avoids hitting the previous mode's persistent audio cache.
                engine.url += "&streaming=$streaming"
                appDb.httpTTSDao.update(engine)
            }
        } finally {
            context.stopService(Intent(context, HttpReadAloudService::class.java))
            await("HTTP selection service cleaned up") { readAloudService(HttpReadAloudService::class.java) == null }
            scenario!!.onActivity { ReadBook.book!!.setTtsEngine(""); ReadAloud.upReadAloudClass() }
            appDb.httpTTSDao.delete(engine)
            server.stop()
            if (!wasBatteryExempt) shell("dumpsys deviceidle whitelist -${context.packageName}")
        }
    }

    private data class SelectedSpeech(val position: Int, val text: String, val paragraphTail: String)

    private fun selectBodyWord(): SelectedSpeech {
        prefs.edit().putBoolean(PreferKey.longPressSelectParagraph, false)
            .putString(PreferKey.textSelectMenuConfig,
                TextSelectMenuConfig(listOf("aloudFromHere", "aloud")).normalized().toJson()).commit()
        val coordinates = FloatArray(2)
        scenario!!.onActivity { activity ->
            val page = activity.findViewById<ReadView>(R.id.read_view).curPage
            val line = page.textPage.lines.first { !it.isTitle && it.text.contains("content") }
            val column = line.columns.filterIsInstance<TextBaseColumn>().first { it.charData == "c" }
            val location = IntArray(2).also(page.findViewById<View>(R.id.content_text_view)::getLocationOnScreen)
            coordinates[0] = location[0] + (column.start + column.end) / 2
            coordinates[1] = location[1] + (line.lineTop + line.lineBottom) / 2
        }
        onView(withId(R.id.read_view)).perform(GeneralClickAction(Tap.LONG, { coordinates }, Press.FINGER))
        await("long press exposes the real selection popup") {
            it.textActionMenu.isShowing && it.findViewById<ReadView>(R.id.read_view).isTextSelected
        }
        var result: SelectedSpeech? = null
        scenario!!.onActivity { activity ->
            val view = activity.findViewById<ReadView>(R.id.read_view)
            val start = view.curPage.selectStartPos
            val page = view.curPage.relativePage(start.relativePagePos)
            val position = page.chapterPosition + page.getPosByLineColumn(start.lineIndex, start.columnIndex)
            val paragraph = ReadBook.curTextChapter!!.getParagraphs(prefs.getBoolean(PreferKey.readAloudByPage, false))
                .first { position in it.chapterIndices }
            assertTrue("Selection is after the sentence/page start", position > paragraph.chapterPosition)
            result = SelectedSpeech(position, view.getSelectText(), paragraph.text.substring(position - paragraph.chapterPosition))
        }
        return checkNotNull(result)
    }

    private fun aloudHighlightMatchesPosition(position: Int): Boolean {
        val chapter = ReadBook.curTextChapter ?: return false
        if (!prefs.getBoolean(PreferKey.readAloudByPage, false)) {
            val paragraph = chapter.paragraphs.firstOrNull {
                position >= it.chapterPosition && position < it.lastLine.chapterPosition + it.lastLine.charSize
            } ?: return false
            if (paragraph.firstLine.textPage === paragraph.lastLine.textPage) return exactAloudStart(position)
            return chapter.pages.all { page ->
                page.hasReadAloudSpan == page.lines.any { it.paragraphNum == paragraph.realNum } &&
                    page.lines.all { line ->
                        val highlighted = line.paragraphNum == paragraph.realNum
                        line.isReadAloud == highlighted &&
                            line.columns.filterIsInstance<TextBaseColumn>().all { it.isReadAloud == highlighted }
                    }
            }
        }
        return exactAloudStart(position)
    }

    private fun exactAloudStart(position: Int): Boolean {
        val chapter = ReadBook.curTextChapter ?: return false
        val page = chapter.getPageByReadPos(position) ?: return false
        val line = page.lines.firstOrNull {
            position >= it.chapterPosition && position < it.chapterPosition + it.charSize
        } ?: return false
        if (!page.hasReadAloudSpan || !line.isReadAloud) return false
        var offset = line.chapterPosition
        return page.lines.takeWhile { it !== line }.none { it.isReadAloud } && line.columns.all { column ->
            val end = offset + column.positionLength
            val correct = column !is TextBaseColumn || column.isReadAloud == (end > position)
            offset = end
            correct
        }
    }

    private data class SpokenCall(val text: String, val mode: Int, val id: String) {
        val position get() = id.substringBeforeLast(':').substringAfterLast(':').toInt()
        val last get() = id.substringAfterLast(':').toBoolean()
    }

    private class RecordingSpeech(context: Context) : TextToSpeech(context, null) {
        val calls = Collections.synchronizedList(mutableListOf<SpokenCall>())
        @Volatile var stops = 0
        override fun speak(text: CharSequence, queueMode: Int, params: Bundle?, utteranceId: String?): Int {
            calls.add(SpokenCall(text.toString(), queueMode, utteranceId.orEmpty()))
            return SUCCESS
        }
        override fun stop(): Int { stops++; return SUCCESS }
    }

    @Test fun crossChapterReturnPreservesTheLiveSessionWithCachedAndDownloadedText() =
        verifyCrossChapterReturn(awaitLoad = false)

    @Test fun awaitingChapterLayoutCannotRestartSpeechWhenTheReaderCatchesUp() =
        verifyCrossChapterReturn(awaitLoad = true)

    @Test fun speechOwnsThePendingChapterOnReaderExit() = verifyPendingSpeechExit(false)

    @Test fun paragraphSpeechOwnsThePendingChapterOnReaderExit() = verifyPendingSpeechExit(true)

    @Test fun manualDownloadCompletesWithoutReopeningTheExitedReaderDuringSpeech() =
        verifyPendingSpeechExit(paragraph = false, manualCache = true)

    private fun verifyPendingSpeechExit(paragraph: Boolean, manualCache: Boolean = false) {
        val requests = AtomicInteger()
        val downloading = CountDownLatch(1)
        val release = CountDownLatch(1)
        openSpeechChapters("下一章交接正文。", requests, startIndex = 0) {
            if (manualCache) {
                downloading.countDown()
                check(release.await(15, TimeUnit.SECONDS))
            }
        }
        val service = startReadAloudService(paused = false)
        val recorder = RecordingSpeech(context)
        fun field(name: String) = TTSReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
        scenario!!.onActivity {
            field("textToSpeech").set(service, recorder)
            field("ttsInitFinish").setBoolean(service, true)
            if (paragraph) ReadAloud.playParagraph(it, 0) else ReadBook.readAloud()
        }
        await("speech starts on the first chapter") {
            service.textChapter?.chapter?.index == 0 &&
                synchronized(recorder.calls) { recorder.calls.any { it.text.contains("交接正文") } }
        }
        BookHelp.delContent(checkNotNull(book), speechChapters[1])
        val before = requests.get()
        try {
            if (manualCache) {
                CacheBook.start(context, checkNotNull(book), 1, 1)
                assertTrue(downloading.await(10, TimeUnit.SECONDS))
                assertTrue(CacheBookService.isRun)
            }
            scenario!!.onActivity {
                ReadBook.clearResourceChapters(1..1)
                recorder.calls.clear()
                // Unregister on the same main-loop turn, before the queued reader lookup starts.
                service.nextChapter()
                assertEquals(1, ReadBook.durChapterIndex)
                assertTrue(ReadBook.unregister(it))
            }
        } finally {
            release.countDown()
            if (manualCache) await("manual cache service finishes") { !CacheBookService.isRun }
        }
        if (manualCache) {
            val saved = BookHelp.getContent(checkNotNull(book), speechChapters[1])
            assertTrue(saved?.contains("交接正文") == true)
        }
        await("service alone loads and speaks the next chapter") {
            service.textChapter?.chapter?.index == 1 &&
                synchronized(recorder.calls) { recorder.calls.any { it.text.contains("交接正文") } }
        }
        instrumentation.waitForIdleSync()
        assertEquals(before + 1, requests.get())
        assertNull(ReadBook.callBack)
        assertNull(ReadBook.curTextChapter)
        assertNull(ReadBook.preDownloadTask)
        assertTrue(BaseReadAloudService.isPlay())
    }

    @Test fun failedLookaheadStopsOnlyWhenSpeechReachesItAndCanBeRetried() =
        verifySpeechLoadError(detachedParagraph = false)

    @Test fun detachedParagraphSpeechStopsOnDownloadFailureWithoutMovingTheReader() =
        verifySpeechLoadError(detachedParagraph = true)

    private fun verifySpeechLoadError(detachedParagraph: Boolean) {
        val requests = AtomicInteger()
        val failSecond = AtomicBoolean(true)
        openSpeechChapters("正常正文。", requests, startIndex = 0, failSecond = failSecond)
        val service = startReadAloudService(paused = false)
        val recorder = RecordingSpeech(context)
        fun field(name: String) = TTSReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
        scenario!!.onActivity {
            field("textToSpeech").set(service, recorder)
            field("ttsInitFinish").setBoolean(service, true)
            if (detachedParagraph) ReadAloud.playParagraph(it, 0) else ReadBook.readAloud()
        }
        await("the first chapter reaches TTS") {
            synchronized(recorder.calls) { recorder.calls.any { it.text.contains("正常正文") } }
        }
        // Invalidate just the next chapter while the first is still playing.
        BookHelp.delContent(checkNotNull(book), speechChapters[1])
        scenario!!.onActivity {
            ReadBook.clearResourceChapters(1..1)
            ReadBook.loadContent(1)
        }
        await("failed lookahead renders an error page") {
            val next = ReadBook.nextTextChapter
            next?.isCompleted == true && next.contentLoadFailed
        }
        val attempts = requests.get()
        val spoken = synchronized(recorder.calls) { recorder.calls.toList() }
        scenario!!.onActivity {
            assertTrue(attempts > 0)
            assertTrue(BaseReadAloudService.isPlay())
            assertEquals(0, ReadBook.durChapterIndex)
            val failed = checkNotNull(ReadBook.nextTextChapter)
            assertFalse(failed.hasBodyContent)
            assertEquals("", failed.getNeedReadAloud(0, false, 0))
            if (detachedParagraph) {
                ReadAloud.detachReadAloudFollow()
                ReadBook.clearResourceChapters(1..1) // force a fresh speech-only request
            }
        }
        val listener = field("ttsUtteranceListener").get(service) as UtteranceProgressListener
        spoken.forEach { listener.onDone(it.id) }
        await("the failed chapter stops speech") { !BaseReadAloudService.isRun && readAloudService() == null }
        assertEquals(spoken.size, recorder.calls.size)
        assertEquals(if (detachedParagraph) 0 else 1, ReadBook.durChapterIndex)
        if (detachedParagraph) {
            assertTrue(requests.get() > attempts)
        } else {
            assertTrue(ReadBook.curTextChapter?.contentLoadFailed == true)
            screenshot("aloud-stopped-on-content-error")
        }

        failSecond.set(false)
        scenario!!.onActivity {
            ReadBook.clearResourceChapters(1..1)
            ReadBook.loadContent(1)
        }
        await("retry returns speakable text for the same chapter") {
            val retried = if (detachedParagraph) ReadBook.nextTextChapter else ReadBook.curTextChapter
            retried?.isCompleted == true && retried.chapter.index == 1 && !retried.contentLoadFailed &&
                retried.hasBodyContent && retried.getNeedReadAloud(0, false, 0).contains("正常正文")
        }
    }

    private fun openSpeechChapters(
        body: String,
        requests: AtomicInteger,
        startIndex: Int = 1,
        failSecond: AtomicBoolean = AtomicBoolean(false),
        pageAnim: Int = PageAnim.noAnim,
        beforeSecondResponse: (() -> Unit)? = null,
    ) {
        scenario!!.close()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                requests.incrementAndGet()
                if (session.uri == "/chapter/1") beforeSecondResponse?.invoke()
                if (session.uri == "/chapter/1" && failSecond.get()) {
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "")
                        .apply { addHeader("Cache-Control", "no-store") }
                }
                return newFixedLengthResponse(Response.Status.OK, "text/plain", body)
                    .apply { addHeader("Cache-Control", "no-store") }
            }
        }.also { speechServer = it; it.start() }
        val base = "http://127.0.0.1:${server.listeningPort}"
        val source = BookSource(bookSourceUrl = "$base/source", bookSourceName = "Speech return fixture")
            .also { it.getContentRule().content = "@js:result"; speechSource = it }
        val previousBook = checkNotNull(book)
        appDb.bookChapterDao.delByBook(previousBook.bookUrl)
        appDb.bookDao.delete(previousBook)
        val fixture = previousBook.copy(bookUrl = "$base/book", tocUrl = "$base/toc",
            origin = source.bookSourceUrl, type = BookType.text,
            totalChapterNum = 3, durChapterIndex = startIndex, durChapterPos = 0, canUpdate = false).apply {
            setPageAnim(pageAnim)
            setUseReplaceRule(false)
            setReSegment(false)
        }
        book = fixture
        val chapters = (0..2).map { index ->
            BookChapter(bookUrl = fixture.bookUrl, url = "$base/chapter/$index", index = index,
                title = "Speech chapter $index", baseUrl = base)
        }.also { speechChapters = it }
        prefs.edit().putBoolean(PreferKey.cronet, false).putInt(PreferKey.preDownloadNum, 0)
            .putBoolean(PreferKey.readAloudByPage, false).commit()
        appDb.bookSourceDao.insert(source)
        appDb.bookDao.insert(fixture)
        appDb.bookChapterDao.delByBook(fixture.bookUrl)
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        chapters.forEach { BookHelp.saveText(fixture, it, body) }
        scenario = ActivityScenario.launch(Intent(context, ReadBookActivity::class.java)
            .putExtra("bookUrl", fixture.bookUrl).putExtra("inBookshelf", true))
        await("three-chapter speech fixture") {
            ReadBook.durChapterIndex == startIndex && ReadBook.curTextChapter?.isCompleted == true &&
                (startIndex == 0 || ReadBook.prevTextChapter?.isCompleted == true) &&
                ReadBook.nextTextChapter?.isCompleted == true &&
                it.findViewById<ReadView>(R.id.read_view).curPage.textPage.textChapter === ReadBook.curTextChapter
        }
    }

    private fun verifyCrossChapterReturn(awaitLoad: Boolean) {
        val requests = AtomicInteger()
        val body = (0..240).joinToString("\n") {
            "Paragraph $it has several sentences. The current utterance must continue. 阅读进度保持不变。"
        }
        openSpeechChapters(body, requests)
        val fixture = checkNotNull(book)
        val chapters = speechChapters
        val service = startReadAloudService(paused = false)
        for (download in listOf(false, true)) for (paused in listOf(false, true)) {
            val realtime = awaitLoad || !paused
            prefs.edit().putBoolean(PreferKey.readAloudControlsRealtime, realtime).commit()
            var speechStart = 0
            scenario!!.onActivity { activity ->
                val chapter = checkNotNull(ReadBook.curTextChapter)
                assertTrue(chapter.pageSize > 3)
                speechStart = chapter.getPage(1)!!.lines[2].chapterPosition + 2
                ReadAloud.play(activity, play = !paused, pageIndex = 1,
                    startPos = speechStart - chapter.getReadLength(1))
            }
            await("real service prepares the middle of the speaking page") {
                service.textChapter === ReadBook.curTextChapter &&
                    ReadAloud.readAloudChapterStart == speechStart
            }
            val beforePlaybackCommand = speechSession(service)[1]
            scenario!!.onActivity { activity ->
                if (paused) ReadAloud.pause(activity) else ReadAloud.resume(activity)
            }
            await("real pause/resume command finishes before the session snapshot") {
                BaseReadAloudService.pause == paused && speechSession(service)[1] != beforePlaybackCommand
            }
            scenario!!.onActivity { activity ->
                service.upTtsProgress(speechStart)
                activity.backToSpeakingPosition()
            }
            await("speaking cursor and requested state before departure") {
                BaseReadAloudService.pause == paused && ReadBook.durPageIndex == 1 &&
                    ReadAloud.followReadAloudPosition &&
                    ReadBook.curTextChapter!!.getPage(1)!!.hasReadAloudSpan
            }
            val session = speechSession(service)
            val expectedPosition = speechStart + 3
            scenario!!.onActivity {
                if (paused) ReadBook.moveToPrevChapter(true, toLast = false)
                else ReadBook.moveToNextChapter(true)
            }
            await("manual chapter departure keeps the service cursor") {
                ReadBook.durChapterIndex == (if (paused) 0 else 2) &&
                    ReadBook.curTextChapter?.isCompleted == true && !ReadAloud.followReadAloudPosition &&
                    it.findViewById<View>(R.id.ll_back_to_speech).isShown
            }
            assertEquals(session, speechSession(service))
            if (download) BookHelp.delContent(fixture, chapters[1])
            val requestCount = requests.get()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val held = AtomicBoolean()
            val originalCallback = checkNotNull(ReadBook.callBack)
            var awaiting: Deferred<Unit>? = null
            scenario!!.onActivity {
                ReadBook.callBack = object : ReadBook.CallBack by originalCallback {
                    override fun onLayoutPageCompleted(index: Int, page: TextPage) {
                        originalCallback.onLayoutPageCompleted(index, page)
                        if (page.chapterIndex == 1 && index == 1 && held.compareAndSet(false, true)) {
                            check(Looper.myLooper() != Looper.getMainLooper())
                            entered.countDown()
                            check(release.await(15, TimeUnit.SECONDS))
                        }
                    }

                    override fun contentLoadFinish() {
                        originalCallback.contentLoadFinish()
                        if (ReadBook.durChapterIndex == 1) completed.countDown()
                    }
                }
            }
            try {
                if (awaitLoad) {
                    // The await API is also used by reader navigation. Exercise its real layout consumer.
                    scenario!!.onActivity {
                        ReadBook.clearTextChapter()
                        ReadBook.durChapterIndex = 1
                        ReadBook.durChapterPos = speechStart
                    }
                    awaiting = CoroutineScope(Dispatchers.IO).async {
                        ReadBook.loadContentAwait(1, resetPageOffset = true)
                        Unit
                    }
                } else {
                    onView(withId(R.id.ll_back_to_speech)).perform(click())
                }
                assertTrue("Returned chapter reaches the real layout callback", entered.await(10, TimeUnit.SECONDS))
                await("target page is visible before chapter completion") {
                    ReadBook.durChapterIndex == 1 && ReadBook.durPageIndex == 1 &&
                        it.findViewById<ReadView>(R.id.read_view).curPage.textPage.textChapter === ReadBook.curTextChapter &&
                        (!realtime || ReadAloud.followReadAloudPosition)
                }
                assertEquals("Returning must not already restart the engine", session, speechSession(service))
                // The current utterance advances while chapter layout is still in progress.
                scenario!!.onActivity { service.upTtsProgress(expectedPosition) }
                release.countDown()
                assertTrue("Chapter completion is observed", completed.await(10, TimeUnit.SECONDS))
                awaiting?.let { runBlocking { withTimeout(10000) { it.await() } } }
                await("return restores the latest live position and highlight") {
                    ReadBook.durChapterIndex == 1 && ReadBook.curTextChapter?.isCompleted == true &&
                        ReadAloud.followReadAloudPosition &&
                        ReadBook.curTextChapter!!.getPage(ReadBook.durPageIndex)!!.hasReadAloudSpan &&
                        (!paused || awaitLoad || ReadBook.durChapterPos == expectedPosition)
                }
                instrumentation.waitForIdleSync()
                assertEquals("No play/stop or new utterance session on return", session, speechSession(service))
                assertEquals("The service cursor must not rewind", expectedPosition, ReadAloud.readAloudChapterStart)
                assertEquals("Playback and pause are preserved", paused, BaseReadAloudService.pause)
                if (download) assertTrue("The deleted chapter is really downloaded", requests.get() > requestCount)
                val label = "aloud-cross-chapter-await-$awaitLoad-download-$download-paused-$paused"
                screenshot(label)
                File(context.getExternalFilesDir("ui-regression"), "$label-state.txt").writeText(
                    "before=$session\nafter=${speechSession(service)}\n" +
                        "speechPosition=${ReadAloud.readAloudChapterStart}, visiblePosition=${ReadBook.durChapterPos}, " +
                        "following=${ReadAloud.followReadAloudPosition}, requests=${requests.get() - requestCount}")
            } finally {
                release.countDown()
                awaiting?.cancel()
                scenario!!.onActivity { ReadBook.callBack = originalCallback }
            }
        }
    }

    private fun dispatchTtsInit(service: TTSReadAloudService, generation: Long, status: Int) {
        TTSReadAloudService::class.java.getDeclaredMethod(
            "onTtsInitialized", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).apply { isAccessible = true }.invoke(service, generation, status)
    }

    private fun speechSession(service: TTSReadAloudService): List<Any> {
        fun generation(type: Class<*>, field: String) =
            (type.getDeclaredField(field).apply { isAccessible = true }.get(service) as AtomicLong).get()
        return listOf(generation(BaseReadAloudService::class.java, "readAloudGeneration"),
            generation(TTSReadAloudService::class.java, "playbackSessionId"),
            service.nowSpeak, service.readAloudNumber, service.paragraphStartPos, service.lifecycle.currentState)
    }

    private fun preparePausedPage(service: TTSReadAloudService, pageIndex: Int) {
        // A previous command can already have the same chapter and cursor. Wait for the new queue.
        val previousQueue = service.contentList
        scenario!!.onActivity { ReadBook.readAloud(play = false) }
        await("paused at the displayed page start") {
            val chapter = ReadBook.curTextChapter ?: return@await false
            val page = it.findViewById<ReadView>(R.id.read_view).curPage.textPage
            service.pageChanged && service.contentList !== previousQueue &&
                page === chapter.getPage(pageIndex) && service.textChapter === chapter &&
                BaseReadAloudService.pause && ReadAloud.followReadAloudPosition &&
                ReadAloud.readAloudChapterIndex == 0 && service.readAloudNumber == page.chapterPosition
        }
    }

    @Test fun delayedPausedPageCommandKeepsManualScrollDetached() {
        openScrollReader()
        val service = startReadAloudService(paused = true)
        val previousQueue = service.contentList
        scenario!!.onActivity {
            // Dispatch the service intent and scroll in one UI turn, before onStartCommand runs.
            ReadBook.readAloud(play = false)
            val page = it.findViewById<ReadView>(R.id.read_view).curPage
            page.scroll(-(page.textPage.height / 2).toInt())
            assertFalse(ReadAloud.followReadAloudPosition)
        }
        await("paused command reaches the service after scrolling") {
            service.pageChanged && service.contentList !== previousQueue &&
                service.textChapter === ReadBook.curTextChapter
        }
        assertFalse(ReadAloud.followReadAloudPosition)
        assertTrue(BaseReadAloudService.pause)
        await("floating action stays available after paused preparation") {
            it.findViewById<View>(R.id.ll_read_from_here).isShown
        }
    }

    @Test fun floatingReadFromHereStartsAtTheVisibleLineInsideASentence() =
        verifyFloatingReadFromHere(nextChapter = false, engineReadyBeforeClick = false)

    @Test fun floatingReadFromHereUsesTheFirstVisibleLineOfTheNextChapter() =
        verifyFloatingReadFromHere(nextChapter = true, engineReadyBeforeClick = true)

    private fun verifyFloatingReadFromHere(nextChapter: Boolean, engineReadyBeforeClick: Boolean) {
        val body = if (nextChapter) "这一章很短。" else (1..300).joinToString("") { "第${it}处继续朗读" }
        openSpeechChapters(body, AtomicInteger(), startIndex = 0, pageAnim = PageAnim.scrollPageAnim)
        prefs.edit().putString(PreferKey.readAloudStart, "sentence")
            .putBoolean(PreferKey.readAloudControlsRealtime, false).commit()
        scenario!!.onActivity {
            val view = it.findViewById<ReadView>(R.id.read_view)
            assertTrue(view.isScroll)
            if (!nextChapter) {
                // The chapter and page offsets must be different for this regression.
                view.curPage.scroll(-view.curPage.textPage.height.toInt() - 1)
                assertEquals(1, ReadBook.durPageIndex)
            }
        }
        val service = startReadAloudService(paused = true)
        val recorder = RecordingSpeech(context)
        fun field(name: String) = TTSReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun finishEngineInit() {
            dispatchTtsInit(service, field("ttsInitGeneration").getLong(service), TextToSpeech.SUCCESS)
            assertTrue(field("ttsInitFinish").getBoolean(service))
        }
        val expectedChapter = if (nextChapter) 1 else 0
        var expectedPosition = 0
        var expectedText = ""
        try {
            scenario!!.onActivity {
                field("textToSpeech").set(service, recorder)
                if (engineReadyBeforeClick) {
                    val pausedSession = speechSession(service)
                    finishEngineInit()
                    assertEquals("Engine readiness must not start playback after pause",
                        pausedSession, speechSession(service))
                    assertTrue(BaseReadAloudService.pause)
                }
            }
            preparePausedPage(service, if (nextChapter) 0 else 1)
            scenario!!.onActivity {
                val view = it.findViewById<ReadView>(R.id.read_view)
                val page = view.curPage.textPage
                // At the exact chapter boundary the reader still owns the preceding page.
                view.curPage.scroll(if (nextChapter) -page.height.toInt() else -(page.height / 2).toInt())
                assertEquals(0, ReadBook.durChapterIndex)
                assertEquals(page.index, ReadBook.durPageIndex)
                val (index, line) = checkNotNull(view.getReadAloudPos())
                assertEquals(expectedChapter, index)
                val chapter = checkNotNull(
                    if (nextChapter) ReadBook.nextTextChapter else ReadBook.curTextChapter
                )
                expectedPosition = line.chapterPosition
                val paragraph = chapter.paragraphs.first { expectedPosition in it.chapterIndices }
                if (!nextChapter) {
                    assertTrue(line.pagePosition > 0)
                    assertEquals(page.chapterPosition + line.pagePosition, expectedPosition)
                    assertTrue(expectedPosition > paragraph.chapterPosition)
                }
                expectedText = paragraph.text.substring(expectedPosition - paragraph.chapterPosition)
            }
            await("manual scroll shows the floating action without resuming") {
                BaseReadAloudService.pause && !ReadAloud.followReadAloudPosition &&
                    it.findViewById<View>(R.id.ll_read_from_here).isShown
            }
            assertTrue(recorder.calls.isEmpty())
            onView(withId(R.id.ll_read_from_here)).perform(click())
            if (!engineReadyBeforeClick) {
                await("explicit play prepares the visible line while the engine is starting") {
                    ReadAloud.followReadAloudPosition && service.readAloudNumber == expectedPosition
                }
                scenario!!.onActivity {
                    assertTrue(recorder.calls.isEmpty())
                    finishEngineInit()
                }
            }
            await("floating action starts a new queue at the visible chapter") {
                BaseReadAloudService.isPlay() && ReadAloud.followReadAloudPosition && recorder.calls.isNotEmpty()
            }
            assertEquals(expectedChapter, ReadBook.durChapterIndex)
            assertEquals(expectedPosition, ReadBook.durChapterPos)
            assertEquals(expectedChapter, ReadAloud.readAloudChapterIndex)
            assertEquals(expectedPosition, service.readAloudNumber)
            assertEquals(expectedPosition, recorder.calls.first().position)
            assertEquals(expectedText, recorder.calls.first().text)
        } finally {
            scenario!!.onActivity { service.clearTTS() }
            recorder.shutdown()
        }
    }

    @Test fun scrollHandoffsKeepTheViewportAndPausedSpeechCursorStable() {
        prefs.edit().putBoolean(PreferKey.twoFingerReplacePreview, false).commit()
        openScrollReader()
        val service = startReadAloudService(paused = true)
        preparePausedPage(service, pageIndex = 0)
        val session = speechSession(service)
        scenario!!.onActivity { activity ->
            val view = activity.findViewById<ReadView>(R.id.read_view)
            val page = view.curPage.textPage
            fun assertOffset(pixels: Int) {
                assertTrue(view.curPage.textPage === page)
                val visible = checkNotNull(view.getReadAloudPos()).second
                val line = page.lines.first { it.chapterPosition == visible.chapterPosition }
                assertEquals(pixels.toFloat(), line.lineTop - visible.lineTop, .01f)
            }
            var time = SystemClock.uptimeMillis()
            var down = time
            fun touch(action: Int, vararg fingers: Pair<Int, Int>) {
                time += 16
                if (action == MotionEvent.ACTION_DOWN) down = time
                val event = MotionEvent.obtain(down, time, action, fingers.size,
                    Array(fingers.size) { i -> MotionEvent.PointerProperties().apply {
                        id = fingers[i].first
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    } },
                    Array(fingers.size) { i -> MotionEvent.PointerCoords().apply {
                        x = view.width / 2f
                        y = fingers[i].second.toFloat()
                        pressure = 1f
                        size = 1f
                    } }, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            val middle = view.height / 2
            val top = view.height / 4
            touch(MotionEvent.ACTION_DOWN, 4 to middle)
            touch(MotionEvent.ACTION_POINTER_DOWN or second, 4 to middle, 19 to top)
            touch(MotionEvent.ACTION_POINTER_UP or second, 4 to middle, 19 to top)
            touch(MotionEvent.ACTION_UP, 4 to middle)
            activity.supportFragmentManager.executePendingTransactions()
            assertFalse(activity.findViewById<ReadMenu>(R.id.read_menu).isVisible)
            assertEquals(0, activity.bottomDialog)
            assertOffset(0)

            touch(MotionEvent.ACTION_DOWN, 4 to middle + top)
            touch(MotionEvent.ACTION_MOVE, 4 to middle)
            touch(MotionEvent.ACTION_MOVE, 4 to middle - 15)
            assertOffset(15)
            touch(MotionEvent.ACTION_POINTER_DOWN or second, 4 to middle - 15, 19 to top)
            // Android may reorder the indices on MOVE. Only id 19 contributes to scrolling.
            touch(MotionEvent.ACTION_MOVE, 19 to top - 10, 4 to middle + 40)
            assertOffset(25)
            touch(MotionEvent.ACTION_POINTER_UP, 19 to top - 10, 4 to middle + 40)
            touch(MotionEvent.ACTION_MOVE, 4 to middle + 34)
            assertOffset(31)
            // The latest finger can also arrive at index zero. Lifting an older finger
            // must not reset the origin or discard any movement of the active finger.
            touch(MotionEvent.ACTION_POINTER_DOWN, 7 to top, 4 to middle + 34)
            touch(MotionEvent.ACTION_MOVE, 4 to middle + 74, 7 to top - 5)
            assertOffset(36)
            touch(MotionEvent.ACTION_POINTER_UP, 4 to middle + 74, 7 to top - 10)
            touch(MotionEvent.ACTION_MOVE, 7 to top - 12)
            assertOffset(43)
            touch(MotionEvent.ACTION_CANCEL, 7 to top - 12)
            assertFalse(view.pageDelegate!!.isRunning)
        }
        await("manual scrolling leaves the paused session detached") {
            !ReadAloud.followReadAloudPosition && BaseReadAloudService.pause &&
                it.findViewById<View>(R.id.ll_read_from_here).isShown
        }
        assertEquals(session, speechSession(service))
        screenshot("aloud-scroll-pointer-handoff")
    }

    private fun openScrollReader() {
        scenario!!.onActivity {
            ReadBook.book!!.setPageAnim(PageAnim.scrollPageAnim)
            it.upPageAnim()
            ReadBook.clearTextChapter()
            ReadBook.loadContent(resetPageOffset = true)
        }
        await("scroll reader layout") {
            it.findViewById<ReadView>(R.id.read_view).isScroll &&
                ReadBook.curTextChapter?.isCompleted == true &&
                it.findViewById<ReadView>(R.id.read_view).curPage.textPage.textChapter === ReadBook.curTextChapter
        }
    }

    @Test fun scrollingBackRestoresRealtimeWithoutResettingTheViewport() {
        openScrollReader()
        val service = startReadAloudService(paused = true)
        var firstPageHeight = 0
        scenario!!.onActivity {
            val chapter = ReadBook.curTextChapter!!
            firstPageHeight = chapter.getPage(0)!!.height.toInt()
            BaseReadAloudService.updateReadAloudChapterIndex(ReadBook.durChapterIndex)
            service.upTtsProgress(chapter.getPage(0)!!.lines.first { line -> !line.isTitle }.chapterPosition + 1)
            prefs.edit().putBoolean(PreferKey.readAloudControlsRealtime, true).commit()
            it.findViewById<ReadView>(R.id.read_view).curPage.scroll(-firstPageHeight - 1)
            assertFalse("Detach must not be restored before the scroll finishes", ReadAloud.followReadAloudPosition)
        }
        await("scrolled page remains detached") {
            ReadBook.durPageIndex == 1 && !ReadAloud.followReadAloudPosition &&
                it.findViewById<View>(R.id.ll_back_to_speech).isShown
        }
        var returnedLineTop = 0f
        scenario!!.onActivity {
            val view = it.findViewById<ReadView>(R.id.read_view)
            view.curPage.scroll(firstPageHeight - 19)
            returnedLineTop = view.getReadAloudPos()!!.second.lineTop
        }
        await("scrolling back restores live state") {
            ReadAloud.followReadAloudPosition && ReadBook.durPageIndex == 0 &&
                ReadBook.curTextChapter!!.getPage(0)!!.hasReadAloudSpan &&
                it.findViewById<View>(R.id.iv_pause_aloud).isShown
        }
        scenario!!.onActivity {
            assertEquals("Automatic following preserves the returned scroll offset", returnedLineTop,
                it.findViewById<ReadView>(R.id.read_view).getReadAloudPos()!!.second.lineTop, .01f)
        }
        screenshot("aloud-realtime-scroll-return")
    }

    private fun swipePage(next: Boolean) {
        // Start within the page so Android's edge-back gesture does not consume the swipe.
        // Keep the gesture above the floating read-aloud controls, which can sit around 70% height.
        val offset = if (next) .3f else -.3f
        val before = ReadBook.durPageIndex
        repeat(2) {
            onView(withId(R.id.read_view)).perform(GeneralSwipeAction(Swipe.FAST,
                { view -> GeneralLocation.CENTER.calculateCoordinates(view).also {
                    it[0] += view.width * offset
                    it[1] -= view.height * .25f
                } },
                { view -> GeneralLocation.CENTER.calculateCoordinates(view).also {
                    it[0] -= view.width * offset
                    it[1] -= view.height * .25f
                } },
                Press.FINGER))
            val deadline = SystemClock.uptimeMillis() + 1000
            while (SystemClock.uptimeMillis() < deadline) {
                if (ReadBook.durPageIndex != before) return
                SystemClock.sleep(20)
            }
            instrumentation.waitForIdleSync()
        }
    }

    private fun playbackFlag(name: String, value: Boolean) {
        BaseReadAloudService::class.java.getDeclaredField(name).apply { isAccessible = true }
            .setBoolean(null, value)
    }

    private fun await(description: String, timeoutMillis: Long = 30000, condition: (ReadBookActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        do {
            var ready = false
            scenario!!.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        var state = ""
        scenario!!.onActivity {
            val view = it.findViewById<ReadView>(R.id.read_view)
            val controls = it.findViewById<View>(R.id.read_aloud_float_bar_container)
            state = "page=${ReadBook.durPageIndex}, chapter=${ReadBook.durChapterIndex}, " +
                "speechChapter=${ReadAloud.readAloudChapterIndex}, speechPosition=${ReadAloud.readAloudChapterStart}, " +
                "following=${ReadAloud.followReadAloudPosition}, running=${BaseReadAloudService.isRun}, " +
                "paused=${BaseReadAloudService.pause}, highlighted=${view.curPage.textPage.hasReadAloudSpan}, " +
                "selected=${view.isTextSelected}, controls=${controls.isShown}, " +
                "controlPosition=${controls.x},${controls.y}, dialog=${it.bottomDialog}"
        }
        val label = "aloud-timeout-${SystemClock.uptimeMillis()}"
        screenshot(label)
        File(context.getExternalFilesDir("ui-regression"), "$label-state.txt").writeText("$description\n$state")
        throw AssertionError("Timed out waiting for $description: $state")
    }

    private fun screenshot(name: String, expectedTextColor: Int? = null) {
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
            expectedTextColor?.let { color ->
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                assertTrue("The displayed page contains the configured highlight color ${Integer.toHexString(color)}",
                    pixels.count { it == color } > 100)
            }
        } finally { bitmap.recycle() }
    }
}
