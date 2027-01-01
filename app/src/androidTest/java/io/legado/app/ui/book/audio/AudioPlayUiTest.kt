package io.legado.app.ui.book.audio

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.databinding.ViewAudioCoverPageBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.model.AudioPlay
import io.legado.app.model.BookCover
import io.legado.app.service.AudioPlayService
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioPlayUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val longTitle = "A long episode title ".repeat(12)

    @Test
    fun speedButtonOpensSliderAndFollowsBookSwitchWithoutPlayback() {
        assertFalse(AudioPlayService.isRun)
        val originalBook = AudioPlay.book
        val source = AudioPlay.bookSource
        val chapter = AudioPlay.durChapter
        val chapterIndex = AudioPlay.durChapterIndex
        val chapterPos = AudioPlay.durChapterPos
        val audioSize = AudioPlay.durAudioSize
        val chapterCount = AudioPlay.chapterSize
        val simulatedCount = AudioPlay.simulatedChapterSize
        val playUrl = AudioPlay.durPlayUrl
        val mediaUrl = AudioPlay.durMediaUrl
        val lyric = AudioPlay.durLyric
        val defaultCover = AppConfig.useDefaultCover
        val qualityVisual = AppConfig.qualityVisual
        val speed = AudioPlayService.playSpeed
        val minutes = AudioPlayService.timeMinute
        val chapters = AudioPlayService.chapterToStop
        val mode = AudioPlay.playMode
        val inBookshelf = AudioPlay.inBookshelf
        val file = File.createTempFile("audio-cover-", ".png", context.cacheDir)
        val first = Book(bookUrl = "${file.path}-1", name = "Audio with cover", author = file.name,
            type = BookType.audio, totalChapterNum = 1, coverUrl = file.path)
        val second = first.copy(bookUrl = "${file.path}-2", name = "Audio without cover",
            coverUrl = null, readConfig = null)
            .apply { setPlaySpeed(0.5f) }
        fun intent(book: Book) = Intent(context, AudioPlayActivity::class.java)
            .putExtra("bookUrl", book.bookUrl)

        try {
            AppConfig.useDefaultCover = false
            AppConfig.qualityVisual = true
            val cover = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            cover.eraseColor(Color.rgb(32, 92, 142))
            file.outputStream().use { cover.compress(Bitmap.CompressFormat.PNG, 100, it) }
            cover.recycle()
            for (book in listOf(first, second)) {
                appDb.bookDao.insert(book)
                appDb.bookChapterDao.insert(BookChapter(bookUrl = book.bookUrl, url = "episode",
                    title = longTitle, end = 123000L))
            }
            ActivityScenario.launch<AudioPlayActivity>(intent(first)).use { scenario ->
                scenario.await("first cover") {
                    val image = it.findViewById<ImageView>(R.id.iv_cover).drawable
                    image != null && image !== BookCover.defaultDrawable &&
                        it.findViewById<ImageView>(R.id.iv_bg).drawable != null
                }
                scenario.onActivity { AudioPlay.setChapterStop(99) }
                scenario.checkSpeed(1f)
                onView(withId(R.id.tv_timer)).check(matches(isCompletelyDisplayed()))
                scenario.screenshot("audio-speed-normal")
                onView(withId(R.id.tv_speed)).perform(click())
                // 质感视效下倍速弹窗已改为底部 BottomSheetDialog，不再是旧的 PopupWindow。
                onView(withId(R.id.speed_value)).inRoot(isDialog())
                    .check(matches(withText("%.1fX".format(1f))))
                scenario.screenshot("audio-speed-popup")
                onView(withId(R.id.speed_slider)).inRoot(isDialog()).perform(click())
                pressBack()
                val selected = AudioPlayService.playSpeed
                assertTrue("The slider must change the speed", selected > 1f)
                scenario.checkSpeed(selected)
                scenario.onActivity {
                    AudioPlay.setTimer(180)
                    instrumentation.callActivityOnNewIntent(it, intent(second))
                }
                scenario.await("second book without the old cover or background") {
                    AudioPlay.book?.bookUrl == second.bookUrl &&
                        it.findViewById<ImageView>(R.id.iv_cover).drawable === BookCover.defaultDrawable &&
                        it.findViewById<ImageView>(R.id.iv_bg).drawable == null
                }
                scenario.checkSpeed(0.5f)
                // 切回经典样式后仍应显示原来的倍速文字
                AppConfig.qualityVisual = false
                scenario.recreate()
                scenario.checkSpeed(0.5f)
                onView(withId(R.id.tv_timer)).check(matches(isCompletelyDisplayed()))
                scenario.screenshot("audio-speed-no-cover")
                assertFalse(AudioPlayService.isRun)
            }
        } finally {
            AppConfig.useDefaultCover = defaultCover
            AppConfig.qualityVisual = qualityVisual
            AudioPlay.book = null
            AudioPlay.setSpeed(speed)
            if (originalBook != null) AudioPlay.replaceBook(originalBook)
            AudioPlay.setBookSource(source)
            AudioPlay.durChapter = chapter
            AudioPlay.durChapterIndex = chapterIndex
            AudioPlay.durChapterPos = chapterPos
            AudioPlay.durAudioSize = audioSize
            AudioPlay.chapterSize = chapterCount
            AudioPlay.simulatedChapterSize = simulatedCount
            AudioPlay.durPlayUrl = playUrl
            AudioPlay.durMediaUrl = mediaUrl
            AudioPlay.durLyric = lyric
            AudioPlay.inBookshelf = inBookshelf
            AudioPlay.playMode = mode
            if (chapters > 0) AudioPlay.setChapterStop(chapters) else AudioPlay.setTimer(minutes)
            appDb.bookDao.delete(first, second)
            file.delete()
        }
    }

    @Test
    fun narrowPortraitAndWideLandscapeFitLargeTextAndTimer() {
        val checkLayout = FutureTask<Unit> {
            for ((width, height) in listOf(320 to 568, 840 to 420)) {
                val config = Configuration().apply {
                    screenWidthDp = width
                    screenHeightDp = height
                    orientation = if (width < height) {
                        Configuration.ORIENTATION_PORTRAIT
                    } else {
                        Configuration.ORIENTATION_LANDSCAPE
                    }
                    fontScale = 2f
                }
                val themed = ContextThemeWrapper(
                    context.createConfigurationContext(config), R.style.AppTheme_Light
                )
                val density = themed.resources.displayMetrics.density
                val layout = ActivityAudioPlayBinding.inflate(LayoutInflater.from(themed))
                with(layout) {
                    fitPlaybackControls { false }
                    tvSpeed.text = "3.0X"
                    tvTimer.text = themed.getString(R.string.audio_stop_chapters, 99)
                    tvTimer.visibility = View.VISIBLE
                    tvSubTitle.text = longTitle
                    tvChapterIndex.text = themed.getString(R.string.audio_chapter_progress, 12, 320)
                    tvChapterIndex.visibility = View.VISIBLE
                    val w = (width * density).roundToInt()
                    val h = (height * density).roundToInt()
                    // A second layout applies the measured space left by the play button.
                    repeat(2) {
                        llPlayMenu.requestLayout()
                        root.requestLayout()
                        root.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
                        root.layout(0, 0, w, h)
                    }
                    assertEquals((48 * density).roundToInt(), tvSpeed.width)
                    assertFits(tvSpeed)
                    // The pager stays between the timer and subtitle in both orientations.
                    assertTrue(playerPager.height > 0)
                    assertTrue(playerPager.top >= tvTimer.bottom)
                    assertTrue(playerPager.bottom <= tvSubTitle.top + 1)
                    val coverPage = ViewAudioCoverPageBinding.inflate(
                        LayoutInflater.from(themed), root as ViewGroup, false
                    )
                    val cover = coverPage.ivCover
                    val lyrics = coverPage.lyricViewX
                    for (showLyrics in listOf(false, true)) {
                        lyrics.visibility = if (showLyrics) View.VISIBLE else View.GONE
                        coverPage.root.measure(
                            MeasureSpec.makeMeasureSpec(playerPager.width, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(playerPager.height, MeasureSpec.EXACTLY)
                        )
                        coverPage.root.layout(0, 0, playerPager.width, playerPager.height)
                        assertTrue(cover.width > 0 && cover.height > 0)
                        assertTrue(cover.left >= -1 && cover.right <= playerPager.width + 1)
                        assertTrue(cover.top >= -1 && cover.bottom <= playerPager.height + 1)
                        if (showLyrics) {
                            assertTrue(lyrics.width > 0 && lyrics.height > 0)
                            if (width < height) {
                                assertTrue(cover.bottom <= lyrics.top + 1)
                            } else {
                                assertTrue(cover.right <= lyrics.left + 1 || lyrics.right <= cover.left + 1)
                            }
                        }
                    }
                    assertTrue(tvSubTitle.bottom <= llPlayerProgress.top + 1)
                    val controls = listOf(ivTimer, tvSpeed, ivSkipPrevious, fabPlayStop.parent as View,
                        ivSkipNext, ivPlayMode, ivChapter).sortedBy { it.left }
                    assertTrue(controls.first().left >= 0 && controls.last().right <= llPlayMenu.width)
                    controls.zipWithNext { a, b -> assertTrue(a.right <= b.left) }
                    if (width == 840) assertEquals((46 * density).roundToInt(), ivTimer.width)
                }
            }
        }
        instrumentation.runOnMainSync(checkLayout)
        checkLayout.get()
    }

    private fun ActivityScenario<AudioPlayActivity>.checkSpeed(expected: Float) {
        val label = String.format(Locale.ROOT, "%.1fX", expected)
        await("speed $label") { activity ->
            val button = activity.findViewById<TextView>(R.id.tv_speed)
            val expectedDescription = activity.getString(R.string.speed_control, expected)
            button.contentDescription.toString() == expectedDescription &&
                if (AppConfig.qualityVisual) button.text.isEmpty() else button.text.toString() == label
        }
        await("speed button visible") { it.findViewById<View>(R.id.tv_speed).isShown }
        onView(withId(R.id.tv_speed)).check(matches(isCompletelyDisplayed()))
        onActivity {
            val button = it.findViewById<TextView>(R.id.tv_speed)
            assertTrue(button.isClickable && button.isFocusable)
            assertEquals(it.getString(R.string.speed_control, expected), button.contentDescription)
            if (AppConfig.qualityVisual) {
                assertTrue("Quality speed button uses an icon instead of text", button.text.isEmpty())
                assertTrue("Quality speed button keeps its icon background", button.background != null)
            } else {
                assertEquals(label, button.text.toString())
                assertFits(button)
            }
        }
    }

    private fun assertFits(button: TextView) {
        val layout = checkNotNull(button.layout)
        assertEquals(1, layout.lineCount)
        assertEquals(0, layout.getEllipsisCount(0))
        assertEquals(button.text.length, layout.getLineEnd(0))
        val available = button.width - button.compoundPaddingLeft - button.compoundPaddingRight
        assertTrue(layout.getLineWidth(0) <= available + 1)
        assertTrue(layout.height <= button.height - button.compoundPaddingTop - button.compoundPaddingBottom)
    }

    private fun ActivityScenario<AudioPlayActivity>.await(
        description: String,
        ready: (AudioPlayActivity) -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + 15000
        do {
            var done = false
            onActivity { done = ready(it) }
            if (done) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private fun ActivityScenario<AudioPlayActivity>.screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val rendered = CountDownLatch(1)
        onActivity {
            val decor = it.window.decorView
            decor.postOnAnimation { decor.postOnAnimation { rendered.countDown() } }
        }
        assertTrue(rendered.await(5, TimeUnit.SECONDS))
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
