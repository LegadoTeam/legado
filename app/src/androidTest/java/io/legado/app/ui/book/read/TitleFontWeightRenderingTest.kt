package io.legado.app.ui.book.read

import android.app.UiModeManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.Spanned
import android.text.style.TtsSpan
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.pressBack
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ReviewRule
import io.legado.app.databinding.ItemReviewCommentBinding
import io.legado.app.help.HighlightGeometry
import io.legado.app.help.HighlightMatcher
import io.legado.app.help.HighlightTextBuilder
import io.legado.app.help.book.BookContent
import io.legado.app.help.HighlightStyle
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ReadTipConfig
import io.legado.app.help.config.ReaderInfoTemplate
import io.legado.app.help.config.ThemeConfig
import io.legado.app.help.config.parseReadConfigObject
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.lib.theme.bottomBackground
import io.legado.app.model.ReadBook
import io.legado.app.model.ImageProvider
import io.legado.app.model.analyzeRule.ReviewRuleParser
import io.legado.app.model.localBook.TextFile
import io.legado.app.ui.book.read.config.ClickActionConfigDialog
import io.legado.app.ui.book.read.config.ReadStyleDialog
import io.legado.app.ui.book.read.page.ContentTextView
import io.legado.app.ui.book.read.page.HighlightDraw
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.BatteryLevelSpan
import io.legado.app.ui.book.read.page.entities.TextLine
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.entities.column.TextBaseColumn
import io.legado.app.ui.book.read.page.provider.HighlightSpacing
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.entities.column.TextColumn
import io.legado.app.ui.book.read.page.entities.column.BaseColumn
import io.legado.app.ui.book.read.page.entities.column.ImageColumn
import io.legado.app.ui.book.read.page.entities.column.ReviewColumn
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.ui.book.read.page.provider.LineColumnLayout
import io.legado.app.utils.GSON
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.dpToPx
import io.legado.app.utils.eventObservable
import io.legado.app.utils.getPrefString
import io.legado.app.utils.getTextWidthsCompat
import io.legado.app.utils.isNightMode
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.putPrefString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlin.math.floor

@RunWith(AndroidJUnit4::class)
class TitleFontWeightRenderingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val savedConfigs = ReadBookConfig.configList.map { it.copy() }
    private val savedShare = ReadBookConfig.shareConfig.copy()
    private val savedShareLayout = ReadBookConfig.shareLayout
    private val savedStyle = ReadBookConfig.readStyleSelect
    private val savedComic = ReadBookConfig.isComic
    private val savedSystemTypeface = AppConfig.systemTypefaces
    private val configFiles = listOf(File(ReadBookConfig.configFilePath), File(ReadBookConfig.shareConfigFilePath))
        .associateWith { it.takeIf(File::exists)?.readBytes() }
    private var scenario: ActivityScenario<ReadBookActivity>? = null
    private var book: Book? = null
    private var textFile: File? = null

    @Before
    fun setUp() {
        instrumentation.runOnMainSync {
            ReadBookConfig.isComic = false
            ReadBookConfig.readStyleSelect = 0
            ReadBookConfig.shareLayout = false
            ReadBookConfig.configList.clear()
            repeat(6) { ReadBookConfig.configList += ReadBookConfig.Config() }
            ReadBookConfig.shareConfig = ReadBookConfig.Config()
            AppConfig.systemTypefaces = 0
        }
    }

    @After
    fun tearDown() {
        scenario?.close()
        book?.let { appDb.bookDao.delete(it) }
        textFile?.delete()
        TextFile.clear()
        instrumentation.runOnMainSync {
            ReadBookConfig.configList.clear()
            ReadBookConfig.configList.addAll(savedConfigs)
            ReadBookConfig.shareConfig = savedShare
            ReadBookConfig.shareLayout = savedShareLayout
            ReadBookConfig.readStyleSelect = savedStyle
            ReadBookConfig.isComic = savedComic
            AppConfig.systemTypefaces = savedSystemTypeface
            ChapterProvider.upStyle()
        }
        configFiles.forEach { (file, bytes) ->
            if (bytes == null) file.delete() else file.writeBytes(bytes)
        }
    }

    @Test
    fun legacyAndIndependentWeightsReachTheActualPaintAndCanvas() {
        instrumentation.runOnMainSync {
            for (bodyWeight in 0..2) {
                ReadBookConfig.durConfig = parseReadConfigObject("""{"textBold":$bodyWeight}""").getOrThrow()
                ChapterProvider.upStyle()
                assertFontWeight(ChapterProvider.titlePaint.typeface, listOf(700, 900, 400)[bodyWeight])
                assertFontWeight(ChapterProvider.contentPaint.typeface, listOf(400, 700, 300)[bodyWeight])
            }
            ReadBookConfig.textBold = 1
            ChapterProvider.upStyle()
            val bodyPixels = renderedPixels(ChapterProvider.contentPaint)
            val titlePixels = mutableListOf<IntArray>()
            for ((setting, weight) in listOf(0 to 400, 1 to 700, 2 to 300)) {
                ReadBookConfig.titleBold = setting
                ChapterProvider.upStyle()
                assertFontWeight(ChapterProvider.titlePaint.typeface, weight)
                assertFontWeight(ChapterProvider.titleNumberPaint.typeface, weight)
                assertTrue("Changing title weight must not redraw body glyphs differently",
                    bodyPixels.contentEquals(renderedPixels(ChapterProvider.contentPaint)))
                titlePixels += renderedPixels(ChapterProvider.titlePaint)
            }
            assertFalse("Normal and bold title glyphs must differ", titlePixels[0].contentEquals(titlePixels[1]))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                assertFalse("Normal and light system title glyphs must differ", titlePixels[0].contentEquals(titlePixels[2]))
            }
            // A separate installed title font follows the same independent weight selection.
            val serif = File("/system/fonts/NotoSerif-Regular.ttf")
            assertTrue("The emulator must provide its regular Noto Serif font fixture", serif.isFile)
            ReadBookConfig.titleFont = serif.absolutePath
            ReadBookConfig.titleBold = 0
            ChapterProvider.upStyle()
            assertEquals(serif.absolutePath, ReadBookConfig.titleFont)
            assertFontWeight(ChapterProvider.titlePaint.typeface, 400)
            assertTrue(bodyPixels.contentEquals(renderedPixels(ChapterProvider.contentPaint)))
            ReadBookConfig.textBold = 2
            ChapterProvider.upStyle()
            assertFontWeight(ChapterProvider.titlePaint.typeface, 400)
            assertFontWeight(ChapterProvider.contentPaint.typeface, 300)
        }
    }

    @Test
    fun highlightPillKeepsEndGlyphsInsideItsBorderAndUsesThePageMargins() {
        launchReader()
        val savedOptimize = AppConfig.optimizeRender
        try {
            scenario!!.onActivity { activity ->
                val width = activity.findViewById<ReadView>(R.id.read_view).curPage
                    .findViewById<ContentTextView>(R.id.content_text_view).width
                for (optimized in listOf(false, true)) {
                    AppConfig.optimizeRender = optimized
                    for (size in listOf(20, 50)) {
                        for (margin in listOf(0, 24)) {
                            ReadBookConfig.textSize = size
                            ReadBookConfig.paddingLeft = margin
                            ReadBookConfig.paddingRight = margin
                            ChapterProvider.upStyle()
                            val paint = ChapterProvider.contentPaint
                            val textSize = paint.textSize
                            val lineHeight = ceil(textSize * 1.5f).toInt()
                            val top = ChapterProvider.paddingTop.toFloat()
                            val height = ceil(top + lineHeight * 2).toInt()
                            val page = TextPage(text = "多恐怖吗顶\n上", height = height.toFloat())
                            // A wrapped run at the left margin and a single glyph at the right.
                            for ((row, text) in listOf("多恐怖吗顶", "上").withIndex()) {
                                val widths = FloatArray(text.length).also {
                                    paint.getTextWidthsCompat(text, it, ChapterProvider.getReviewWidth(false))
                                }
                                var x = if (row == 0) ChapterProvider.paddingLeft.toFloat()
                                else width - ChapterProvider.paddingRight - widths.sum()
                                val y = top + row * lineHeight
                                val line = TextLine(text = text, startX = x, lineTop = y,
                                    lineBase = y + textSize, lineBottom = y + lineHeight)
                                text.forEachIndexed { index, char ->
                                    line.addColumn(TextColumn(x, x + widths[index], char.toString()))
                                    x += widths[index]
                                }
                                page.addLine(line)
                            }
                            page.upRenderHeight()
                            page.isCompleted = true
                            val view = ContentTextView(activity, null).apply {
                                layout(0, 0, width, height)
                                setContent(page)
                            }
                            val columns = page.lines.flatMap { it.columns }.filterIsInstance<TextColumn>()
                            val positions = columns.map { it.start to it.end }
                            fun render(style: HighlightStyle): Bitmap {
                                columns.forEach { it.highlightStyle = style }
                                return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                    .also { view.draw(Canvas(it)) }
                            }
                            val glyphs = render(HighlightStyle(textColor = Color.BLACK, bold = true))
                            val fill = Color.rgb(32, 144, 80)
                            // Nonzero transparent ARGB hides ink without disabling its style.
                            val background = render(HighlightStyle(fill = fill,
                                fillShape = HighlightStyle.FillShape.PILL, textColor = 1, bold = true))
                            val legacy = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            try {
                                // Save the actual production-view rendering even if an assertion fails.
                                val result = render(HighlightStyle(fill = fill,
                                    fillShape = HighlightStyle.FillShape.PILL, textColor = Color.BLACK, bold = true))
                                try {
                                    File(context.getExternalFilesDir("ui-regression"),
                                        "highlight-pill-$size-$margin-$optimized.png").outputStream().use {
                                        assertTrue(result.compress(Bitmap.CompressFormat.PNG, 100, it))
                                    }
                                } finally { result.recycle() }
                                // The unchanged low-level renderer supplies a negative control:
                                // using bare text bounds must still reproduce the reported overlap.
                                val canvas = Canvas(legacy)
                                for (line in page.lines) {
                                    val band = HighlightGeometry.fillBand(line.lineBase, textSize,
                                        line.lineBottom, HighlightStyle.FillShape.PILL, 1f.dpToPx())
                                    HighlightDraw.drawFillRun(canvas, line.lineStart, line.lineEnd,
                                        band.top, band.bottom, fill, HighlightStyle.FillShape.PILL)
                                }
                                var inkPixels = 0
                                var oldBorderCollisions = 0
                                for (y in 0 until height) for (x in 0 until width) {
                                    if (Color.alpha(glyphs.getPixel(x, y)) < 240) continue
                                    inkPixels++
                                    val alpha = Color.alpha(background.getPixel(x, y))
                                    assertTrue("Glyph crosses capsule: size=$size margin=$margin optimized=$optimized ($x,$y) alpha=$alpha",
                                        alpha in 70..110)
                                    if (Color.alpha(legacy.getPixel(x, y)) !in 70..110) oldBorderCollisions++
                                }
                                assertTrue("The fixture must draw actual Chinese glyphs", inkPixels > 50)
                                assertTrue("The original capsule must cross some glyph pixels", oldBorderCollisions > 0)
                                if (margin == 24 && textSize > 60f) {
                                    val x = floor(ChapterProvider.visibleRect.left).toInt() - 2
                                    val line = page.lines.first()
                                    val band = HighlightGeometry.fillBand(line.lineBase, textSize,
                                        line.lineBottom, HighlightStyle.FillShape.PILL, 1f.dpToPx())
                                    assertTrue("The left cap must survive the old 10px clipping limit",
                                        Color.alpha(background.getPixel(x, ((band.top + band.bottom) / 2).toInt())) > 0)
                                }
                                assertEquals("Highlights must not move text columns", positions,
                                    columns.map { it.start to it.end })
                            } finally {
                                glyphs.recycle()
                                background.recycle()
                                legacy.recycle()
                                page.recycleRecorders()
                            }
                        }
                    }
                }
            }
        } finally {
            instrumentation.runOnMainSync { AppConfig.optimizeRender = savedOptimize }
        }
    }

    @Test
    fun fillOnlyPillKeepsGlyphsInsideItsBorderWithActualWholeLineDrawing() {
        launchReader()
        val savedOptimize = AppConfig.optimizeRender
        val savedColor = ReadBookConfig.textColor
        try {
            scenario!!.onActivity { activity ->
                val width = activity.findViewById<ReadView>(R.id.read_view).curPage
                    .findViewById<ContentTextView>(R.id.content_text_view).width
                ReadBookConfig.textSize = 32
                ChapterProvider.upStyle()
                val paint = ChapterProvider.contentPaint
                val textSize = paint.textSize
                val top = ChapterProvider.paddingTop.toFloat()
                val height = ceil(top + textSize * 2).toInt()
                for (optimized in listOf(false, true)) for (scale in listOf(0.5f, 1f, 2f))
                    for (justified in listOf(false, true)) {
                    AppConfig.optimizeRender = optimized
                    val text = "顶上多恐怖吗"
                    val words = text.map(Char::toString)
                    val advances = FloatArray(text.length).also {
                        paint.getTextWidthsCompat(text, it, ChapterProvider.getReviewWidth(false))
                    }
                    val desiredWidth = advances.sum()
                    val layoutWidth = if (justified) ChapterProvider.visibleWidth.toFloat() else desiredWidth
                    val start = (width - layoutWidth) / 2f
                    val caseLabel = "optimized=$optimized scale=$scale justified=$justified"
                    val line = TextLine(text = text, startX = start, lineTop = top,
                        lineBase = top + textSize * 1.2f, lineBottom = height.toFloat())
                    if (justified) {
                        LineColumnLayout.justified(words, advances.toList(), layoutWidth, desiredWidth, start,
                            onJustify = { startX, gap, wordSpacing ->
                                line.startX = startX
                                if (wordSpacing) line.wordSpacing = gap else {
                                    line.extraLetterSpacingOffsetX = -gap / 2f
                                    line.extraLetterSpacing = gap / textSize
                                }
                            }) { index, xStart, xEnd, _ ->
                            line.addColumn(TextColumn(xStart, xEnd, words[index]))
                        }
                        assertTrue("The fixture must exercise actual justification: $caseLabel",
                            line.extraLetterSpacing > 0f)
                    } else {
                        var x = start
                        for (index in words.indices) {
                            line.addColumn(TextColumn(x, x + advances[index], words[index]))
                            x += advances[index]
                        }
                    }
                    val page = TextPage(text = text, height = height.toFloat()).apply {
                        addLine(line)
                        upRenderHeight()
                        isCompleted = true
                    }
                    val view = ContentTextView(activity, null).apply {
                        layout(0, 0, width, height)
                        setContent(page)
                    }
                    val columns = line.columns.filterIsInstance<TextColumn>()
                    val positions = columns.map { it.start to it.end }
                    fun render(color: Int, fill: Int): Bitmap {
                        ReadBookConfig.durConfig.setCurTextColor(color)
                        columns.forEach { it.highlightStyle = HighlightStyle(fill = fill,
                            fillShape = HighlightStyle.FillShape.PILL, pillPaddingScale = scale) }
                        line.invalidate()
                        assertEquals("Fill alone must preserve the actual whole-line drawing path: $caseLabel",
                            optimized, line.checkFastDraw())
                        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            .also { view.draw(Canvas(it)) }
                    }
                    val fill = Color.rgb(32, 144, 80)
                    val glyphs = render(Color.BLACK, 0)
                    val background = render(1, fill)
                    val result = render(Color.BLACK, fill)
                    try {
                        File(context.getExternalFilesDir("ui-regression"),
                            "highlight-pill-fill-only-$optimized-$scale-$justified.png").outputStream().use {
                            assertTrue(result.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                        var ink = 0
                        for (y in 0 until height) for (pixelX in 0 until width) {
                            if (Color.alpha(glyphs.getPixel(pixelX, y)) < 240) continue
                            ink++
                            assertTrue("Fast-drawn glyph crosses the capsule: $caseLabel ($pixelX,$y)",
                                Color.alpha(background.getPixel(pixelX, y)) in 70..110)
                            assertTrue("The highlight must not move the fast-drawn glyphs: $caseLabel ($pixelX,$y)",
                                Color.red(result.getPixel(pixelX, y)) < 20)
                        }
                        assertTrue("The fixture must draw actual Chinese glyphs: $caseLabel", ink > 50)
                        assertEquals("The highlight must not move text columns: $caseLabel",
                            positions, columns.map { it.start to it.end })
                    } finally {
                        listOf(glyphs, background, result).forEach(Bitmap::recycle)
                        page.recycleRecorders()
                    }
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                AppConfig.optimizeRender = savedOptimize
                ReadBookConfig.durConfig.setCurTextColor(savedColor)
            }
        }
    }

    @Test
    fun highlightPillLeavesTransparentReviewImagesClearOnBothSides() {
        launchReader()
        // The unmodified SVG supplied with https://github.com/LegadoTeam/legado/issues/1255.
        val svg = instrumentation.context.assets.open("issue1255-transparent-cat.svg")
            .bufferedReader().use { it.readText() }
        val src = "https://fixture.invalid/issue1255-transparent-cat.svg"
        val plainSrc = """$src,{"style":"text"}"""
        val reviewSrc = """$src,{"style":"TEXT","reviewCount":"88","click":"review"}"""
        val fixtureFiles = listOf(src, plainSrc, reviewSrc).map { BookHelp.getImage(book!!, it) }
        fixtureFiles.forEach { it.parentFile!!.mkdirs(); it.writeText(svg) }
        val imageFile = fixtureFiles.first()
        val savedOptimize = AppConfig.optimizeRender
        val savedZhLayout = ReadBookConfig.useZhLayout
        val savedAdaptStyle = AppConfig.adaptSpecialStyle
        var hardwareView: ContentTextView? = null
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.reviewIconSvg = svg
                val width = activity.findViewById<ReadView>(R.id.read_view).curPage
                    .findViewById<ContentTextView>(R.id.content_text_view).width
                for ((paddingScale, iconScale) in listOf(0.5f to 100, 1f to 180, 2f to 200))
                    for (optimized in listOf(false, true)) for (size in listOf(20, 50)) for (withSpace in listOf(false, true)) {
                    AppConfig.optimizeRender = optimized
                    ReadBookConfig.reviewIconScale = iconScale
                    ReadBookConfig.textSize = size
                    ChapterProvider.upStyle()
                    fixtureFiles.forEach { ImageProvider.remove(it.absolutePath) }
                    val caseLabel = "size=$size optimized=$optimized space=$withSpace padding=$paddingScale icon=$iconScale"
                    val textSize = ChapterProvider.contentPaint.textSize
                    val iconWidth = ceil(ChapterProvider.getReviewWidth(false))
                    val rowText = if (withSpace) " 顶上 " else "顶上"
                    val lineHeight = ceil(textSize * 2.1f)
                    assertNotNull("The author's SVG must decode through the real review icon provider: $caseLabel",
                        ChapterProvider.getReviewIconBitmap(88, iconWidth.toInt(), lineHeight.toInt()))
                    val decodedImage = ImageProvider.getImage(book!!, src, iconWidth.toInt(), lineHeight.toInt())
                    assertEquals("The image column must decode the SVG instead of using an error placeholder: $caseLabel",
                        iconWidth.toInt(), decodedImage.width)
                    assertEquals("The decoded SVG must keep its aspect ratio: $caseLabel",
                        80f / 90f, decodedImage.width.toFloat() / decodedImage.height, 0.03f)
                    ReadBookConfig.titleMode = 2
                    ReadBookConfig.paragraphIndent = ""
                    ReadBookConfig.useZhLayout = optimized
                    AppConfig.adaptSpecialStyle = true
                    val fixtureChapter = BookChapter(bookUrl = book!!.bookUrl,
                        url = "highlight-spacing-fixture", index = 10000, title = "Spacing")
                    ChapterProvider.setReviewProviders({ index, id ->
                        if (index == fixtureChapter.index && id == 1) 88 else 0
                    }, null, fixtureChapter.index)
                    val plainImage = """<img src="$plainSrc">"""
                    val reviewImage = "<img src='$reviewSrc'>"
                    val contents = listOf(plainImage + rowText,
                        plainImage + rowText + plainImage,
                        "<usehtml><p>$reviewImage$rowText$reviewImage</p></usehtml>")
                    fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
                        withTimeout(30_000) {
                            for (ignored in chapter.layoutChannel) Unit
                            while (!chapter.isCompleted) yield()
                        }
                        chapter
                    }
                    fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(
                        chapter.pages.flatMap { it.lines }.map {
                            HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd)
                        })
                    val scope = CoroutineScope(Dispatchers.Default)
                    val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!,
                        fixtureChapter, fixtureChapter.title, BookContent(false, contents, null),
                        fixtureChapter.index + 1, saveChapterData = false))
                    assertEquals("TEXT fixtures must parse three actual inline images: $caseLabel", 3,
                        base.pages.flatMap { it.lines }.filterNot { it.isHtml }
                            .sumOf { line -> line.columns.count { it is ImageColumn } })
                    val fill = Color.rgb(32, 144, 80)
                    val style = HighlightStyle(bold = true, fill = fill,
                        fillShape = HighlightStyle.FillShape.PILL, pillPaddingScale = paddingScale)
                    val ranges = Regex("顶上").findAll(canonical(base)).map {
                        HighlightMatcher.Range(it.range.first, it.range.last + 1, style)
                    }.toList()
                    val spacing = HighlightSpacing.resolve(base, ranges)
                    assertTrue("Actual layout must reserve capsule space: $caseLabel", spacing.columns.isNotEmpty())
                    val spaced = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                    assertEquals("Spacing must preserve canonical anchors: $caseLabel", canonical(base), canonical(spaced))
                    assertEquals("Spacing must preserve title boundary: $caseLabel", base.layoutTitleLength, spaced.layoutTitleLength)
                    assertEquals("Spacing must be idempotent against the retained baseline: $caseLabel",
                        spacing, HighlightSpacing.resolve(checkNotNull(spaced.highlightSpacingBase), ranges))
                    val baselinePage = base.pages.single()
                    val spacedLines = spaced.pages.flatMap { it.lines }
                    assertEquals("TEXT, native review and HTML paragraphs must remain present: $caseLabel",
                        3, spacedLines.count { it.isParagraphEnd })
                    assertTrue("The first paragraph must use a real native review column: $caseLabel",
                        spacedLines.first { it.isParagraphEnd }.columns.last() is ReviewColumn)
                    assertTrue("The last paragraph must use real HTML text columns: $caseLabel", spacedLines.last().isHtml)
                    val originalColumns = base.pages.flatMap { it.lines }.flatMap { it.columns }
                    val spacedColumns = spaced.pages.flatMap { it.lines }.flatMap { it.columns }
                    assertEquals("Spacing must preserve logical columns: $caseLabel", originalColumns.size, spacedColumns.size)
                    originalColumns.zip(spacedColumns).forEach { (before, after) ->
                        if (before is ImageColumn || before is ReviewColumn) {
                            assertEquals("Spacing must preserve actual image widths: $caseLabel",
                                before.end - before.start, after.end - after.start, 0.001f)
                        }
                    }
                    spacedLines.forEach { line ->
                        assertEquals("Spacing must preserve font size: $caseLabel", textSize, line.textPaint.textSize, 0f)
                        assertTrue("Reserved slots must fit the content width: $caseLabel",
                            line.columns.last().end <= width - ChapterProvider.paddingRight + 1f)
                        line.columns.filter { it is ImageColumn || it is ReviewColumn }.forEach {
                            assertTrue("Touch coordinates must follow the drawn image: $caseLabel", it.isTouch((it.start + it.end) / 2f))
                        }
                    }
                    // Stack actual page renders for pixel inspection; layout coordinates stay untouched.
                    var nextPageY = 0
                    val pageOffsets = spaced.pages.map { page ->
                        nextPageY.also { nextPageY += ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt() + 2 }
                    }
                    val height = maxOf(nextPageY, ceil(baselinePage.height).toInt())
                    val views = spaced.pages.map { page ->
                        ContentTextView(activity, null).apply {
                            layout(0, 0, width, height)
                            setContent(page)
                        }
                    }
                    val columns = spacedLines.flatMap { it.columns }
                    val positions = columns.map { it.start to it.end }
                    val textColumns = columns.filterIsInstance<TextBaseColumn>().filter { it.charData != " " }
                    fun render(color: Int, withFill: Boolean): Bitmap {
                        textColumns.forEach {
                            it.highlightStyle = HighlightStyle(textColor = color, bold = true,
                                fill = if (withFill) fill else 0, fillShape = HighlightStyle.FillShape.PILL,
                                pillPaddingScale = paddingScale)
                        }
                        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                            val canvas = Canvas(bitmap)
                            views.forEachIndexed { index, view ->
                                canvas.save()
                                canvas.translate(0f, pageOffsets[index].toFloat())
                                view.draw(canvas)
                                canvas.restore()
                            }
                        }
                    }
                    val baselineView = ContentTextView(activity, null).apply {
                        layout(0, 0, width, height)
                        setContent(baselinePage)
                    }
                    baselinePage.lines.flatMap { it.columns }.filterIsInstance<TextBaseColumn>().forEach {
                        it.highlightStyle = HighlightStyle(textColor = 1, bold = true)
                    }
                    val baselineIcons = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        .also { baselineView.draw(Canvas(it)) }
                    val icons = render(1, false)
                    val glyphs = render(Color.BLACK, false)
                    val background = render(1, true)
                    val result = render(Color.BLACK, true)
                    val legacy = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    val flattened = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    try {
                        // Negative control: the original expanded capsule behind the same SVG pixels.
                        val canvas = Canvas(legacy)
                        for (line in baselinePage.lines) {
                            val highlighted = line.columns.filterIsInstance<TextBaseColumn>()
                                .filter { it.charData != " " }
                            val band = HighlightGeometry.fillBand(line.lineBase - line.lineTop,
                                textSize, line.height, HighlightStyle.FillShape.PILL, 1f.dpToPx())
                            val padding = (band.bottom - band.top) / 2
                            HighlightDraw.drawFillRun(canvas, highlighted.first().start - padding,
                                highlighted.last().end + padding, line.lineTop + band.top,
                                line.lineTop + band.bottom, fill, HighlightStyle.FillShape.PILL)
                            Canvas(flattened).apply {
                                save()
                                clipRect(line.columns.first().end, line.lineTop + band.top,
                                    line.columns.last().start, line.lineTop + band.bottom)
                                HighlightDraw.drawFillRun(this, highlighted.first().start - padding,
                                    highlighted.last().end + padding, line.lineTop + band.top,
                                    line.lineTop + band.bottom, fill, HighlightStyle.FillShape.PILL)
                                restore()
                            }
                        }
                        canvas.drawBitmap(baselineIcons, 0f, 0f, null)
                        Canvas(flattened).drawBitmap(baselineIcons, 0f, 0f, null)
                        for ((name, bitmap) in listOf("fixed" to result, "flattened" to flattened)) {
                            File(context.getExternalFilesDir("ui-regression"),
                                "highlight-transparent-$size-$optimized-$withSpace-$paddingScale-$iconScale-$name.png").outputStream().use {
                                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        }
                        for ((row, line) in spacedLines.withIndex()) {
                            val pageOffset = pageOffsets[line.textPage.index]
                            for (icon in line.columns.filter { it is ImageColumn || it is ReviewColumn }) {
                                var transparent = 0
                                var visibleInk = 0
                                for (y in pageOffset + ceil(line.lineTop).toInt() until pageOffset + floor(line.lineBottom).toInt()) {
                                    for (x in icon.start.toInt() until icon.end.toInt()) {
                                        val before = icons.getPixel(x, y)
                                        if (Color.alpha(before) == 0) transparent++
                                        // Thin SVG strokes at small sizes are primarily antialiased.
                                        if (Color.alpha(before) >= 128) visibleInk++
                                        assertEquals("SVG changed: $caseLabel row=$row ($x,$y)",
                                            before, background.getPixel(x, y))
                                    }
                                }
                                assertTrue("The real SVG must retain transparent areas: $caseLabel row=$row x=${icon.start} count=$transparent",
                                    transparent > 100)
                                assertTrue("The real SVG must draw visible ink: $caseLabel row=$row x=${icon.start} count=$visibleInk",
                                    visibleInk > 10)
                            }
                            var ink = 0
                            val highlighted = line.columns.filterIsInstance<TextBaseColumn>()
                                .filter { it.charData != " " }
                            if (highlighted.isEmpty()) continue
                            for (y in pageOffset + ceil(line.lineTop).toInt() until pageOffset + floor(line.lineBottom).toInt()) {
                                for (x in highlighted.first().start.toInt() until highlighted.last().end.toInt()) {
                                    if (Color.alpha(glyphs.getPixel(x, y)) < 240) continue
                                    ink++
                                    assertTrue("Adjacent icons must not push the cap through text glyphs: $caseLabel row=$row ($x,$y)",
                                        Color.alpha(background.getPixel(x, y)) in 70..110)
                                }
                            }
                            assertTrue("Real Chinese glyphs must be rendered: $caseLabel row=$row", ink > 50)
                            run {
                                val band = HighlightGeometry.fillBand(line.lineBase - line.lineTop, textSize,
                                    line.height, HighlightStyle.FillShape.PILL, 1f.dpToPx())
                                val middle = pageOffset + (line.lineTop + (band.top + band.bottom) / 2f).toInt()
                                val shoulder = pageOffset + (line.lineTop + band.top + (band.bottom - band.top) * 0.08f).toInt()
                                fun edges(bitmap: Bitmap, y: Int): Pair<Int, Int> {
                                    val xs = 0 until width
                                    fun filled(x: Int) = Color.alpha(bitmap.getPixel(x, y)) > 30 &&
                                        bitmap.getPixel(x, y) != icons.getPixel(x, y)
                                    return xs.first(::filled) to xs.last(::filled)
                                }
                                val centerEdges = edges(background, middle)
                                val shoulderEdges = edges(background, shoulder)
                                assertTrue("Left cap must be visibly curved: $caseLabel row=$row middle=$centerEdges shoulder=$shoulderEdges",
                                    shoulderEdges.first - centerEdges.first >= 2)
                                assertTrue("Right cap must be visibly curved: $caseLabel row=$row middle=$centerEdges shoulder=$shoulderEdges",
                                    centerEdges.second - shoulderEdges.second >= 2)
                            }
                        }
                        if (!withSpace) {
                            val line = baselinePage.lines[1]
                            val band = HighlightGeometry.fillBand(line.lineBase - line.lineTop,
                                textSize, line.height, HighlightStyle.FillShape.PILL, 1f.dpToPx())
                            val middle = (line.lineTop + (band.top + band.bottom) / 2f).toInt()
                            val shoulder = (line.lineTop + band.top + (band.bottom - band.top) * 0.08f).toInt()
                            fun oldEdges(y: Int): Pair<Int, Int> {
                                val xs = ceil(line.columns.first().end).toInt() until floor(line.columns.last().start).toInt()
                                fun filled(x: Int) = Color.alpha(flattened.getPixel(x, y)) > 30 &&
                                    flattened.getPixel(x, y) != baselineIcons.getPixel(x, y)
                                return xs.first(::filled) to xs.last(::filled)
                            }
                            val centerEdges = oldEdges(middle)
                            val shoulderEdges = oldEdges(shoulder)
                            assertTrue("Unspaced clipped caps must fail the same curvature check: $caseLabel",
                                shoulderEdges.first - centerEdges.first < 2 || centerEdges.second - shoulderEdges.second < 2)
                            for (icon in listOf(line.columns.first(), line.columns.last())) {
                                var overlap = 0
                                for (y in ceil(line.lineTop).toInt() until floor(line.lineBottom).toInt())
                                    for (x in ceil(icon.start).toInt() until floor(icon.end).toInt())
                                        if (legacy.getPixel(x, y) != baselineIcons.getPixel(x, y)) overlap++
                                assertTrue("Unspaced expanded caps must overlap the SVG: $caseLabel", overlap > 0)
                            }
                        }
                        assertEquals("Drawing must not mutate laid-out columns: $caseLabel", positions,
                            columns.map { it.start to it.end })
                        if (optimized && size == 50 && withSpace && paddingScale == 2f) {
                            val view = views.first()
                            view.setBackgroundColor(Color.WHITE)
                            activity.addContentView(view, ViewGroup.LayoutParams(width, height))
                            assertTrue("The final preview must use hardware rendering", view.isHardwareAccelerated)
                            hardwareView = view
                        }
                    } finally {
                        listOf(icons, glyphs, background, result, legacy, flattened, baselineIcons).forEach(Bitmap::recycle)
                        spaced.pages.forEach(TextPage::recycleRecorders)
                        baselinePage.recycleRecorders()
                    }
                }
            }
            screenshot("highlight-transparent-hardware")
        } finally {
            instrumentation.runOnMainSync {
                hardwareView?.let { (it.parent as? ViewGroup)?.removeView(it) }
                AppConfig.optimizeRender = savedOptimize
                ReadBookConfig.useZhLayout = savedZhLayout
                AppConfig.adaptSpecialStyle = savedAdaptStyle
                ChapterProvider.clearReviewProviders()
                fixtureFiles.forEach { ImageProvider.remove(it.absolutePath) }
            }
            fixtureFiles.forEach(File::delete)
        }
    }

    @Test
    fun paragraphIndentHasNoDecorationWhileBodySpacesAndHangingPunctuationStayHighlighted() {
        launchReader()
        val savedZh = ReadBookConfig.useZhLayout
        val savedJustify = ReadBookConfig.textFullJustify
        val savedHanging = ReadBookConfig.hangingPunctuation
        val savedAdapt = AppConfig.adaptSpecialStyle
        val image = File(context.cacheDir, "highlight-indent.png")
        Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).let { bitmap ->
            try {
                bitmap.eraseColor(Color.BLUE)
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.titleMode = 2
                ReadBookConfig.textSize = 24
                context.putPrefBoolean(PreferKey.hangingPunctuation, true)
                AppConfig.adaptSpecialStyle = true
                ChapterProvider.clearReviewProviders()
                val fixture = BookChapter(bookUrl = book!!.bookUrl, url = "highlight-indent", index = 10003)
                val decoration = Color.MAGENTA
                val fullStyle = HighlightStyle(underline = HighlightStyle.Underline(color = decoration),
                    strike = HighlightStyle.Deco(decoration), box = HighlightStyle.Deco(decoration),
                    emphasis = HighlightStyle.Deco(Color.CYAN))
                for (mode in listOf("static", "zh", "html")) for (justify in listOf(false, true))
                    for (indentCount in listOf(0, 2, 4)) for (metrics in listOf(false, true)) {
                    val indent = ChapterProvider.indentChar.repeat(indentCount)
                    val style = fullStyle.copy(underline = fullStyle.underline.takeUnless { justify },
                        fontSize = 36f.takeIf { metrics }, letterSpacing = 0.2f.takeIf { metrics })
                    ReadBookConfig.paragraphIndent = indent
                    ReadBookConfig.useZhLayout = mode == "zh"
                    context.putPrefBoolean(PreferKey.textFullJustify, justify)
                    ChapterProvider.upStyle()
                    val text = "“正文　 内部空格仍应高亮，段落需要自动换行。".repeat(5)
                    val src = "${image.absolutePath},{\"style\":\"text\"}"
                    val img = if (mode == "html") "<img src='$src'>" else """<img src="$src">"""
                    val contents = if (mode == "html") listOf("<usehtml><p>　 $img$text</p></usehtml>")
                        else listOf(indent + img + text, indent + text)
                    val scope = CoroutineScope(Dispatchers.Default)
                    val base = ChapterProvider.getTextChapterAsync(scope,
                        book!!, fixture, "Indent", BookContent(false, contents, null), fixture.index + 1,
                        saveChapterData = false)
                    runBlocking { withTimeout(30_000) {
                        for (ignored in base.layoutChannel) Unit
                        while (!base.isCompleted) yield()
                    } }
                    val label = "$mode justify=$justify indent=$indentCount metrics=$metrics"
                    val baseLines = base.pages.flatMap { it.lines }
                    val canonical = HighlightTextBuilder.build(baseLines.map {
                        HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
                    val ranges = listOf(HighlightMatcher.Range(0, canonical.length, style))
                    val chapter = if (metrics) {
                        val spacing = HighlightSpacing.resolve(base, ranges)
                        for (line in baseLines) {
                            var position = line.chapterPosition
                            for (column in line.columns) {
                                if ((column as? TextBaseColumn)?.isParagraphIndent == true) {
                                    assertTrue("Indent must not receive font metrics: $label", spacing[position]?.metricStyle == null)
                                }
                                position += column.positionLength
                            }
                        }
                        checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)).also { result ->
                            runBlocking { withTimeout(30_000) {
                                for (ignored in result.layoutChannel) Unit
                                while (!result.isCompleted) yield()
                            } }
                        }
                    } else base
                    val lines = chapter.pages.flatMap { it.lines }
                    val columns = lines.flatMap { it.columns }.filterIsInstance<TextBaseColumn>()
                    fun bodyStarts(rows: List<TextLine>) = rows.filter { line ->
                        line.columns.any { (it as? TextBaseColumn)?.isParagraphIndent == true }
                    }.map { line ->
                        val first = line.columns.first { (it as? TextBaseColumn)?.isParagraphIndent != true }
                        // A wider hanging quote consumes more blank indent, while the body stays aligned.
                        (if (line.hangingPunctuation) first.end else first.start) - line.columns.first().start
                    }
                    val originalStarts = bodyStarts(baseLines)
                    val actualStarts = bodyStarts(lines)
                    assertEquals("Paragraph indent count: $label", originalStarts.size, actualStarts.size)
                    originalStarts.zip(actualStarts).forEach { (expected, actual) ->
                        assertEquals("Body stays aligned after hanging punctuation: $label", expected, actual, 0.02f)
                    }
                    assertEquals(label, if (mode == "html") 0 else indentCount * 2,
                        columns.count { it.isParagraphIndent })
                    assertTrue("Image must be laid out: $label", lines.any { line -> line.columns.any { it is ImageColumn } })
                    assertTrue("Fixture must wrap: $label", lines.size > 2)
                    for (page in chapter.pages) {
                        val width = ChapterProvider.viewWidth
                        val height = ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt()
                        val view = ContentTextView(activity, null).apply { layout(0, 0, width, height); setContent(page) }
                        val styles = HighlightMatcher.resolve(chapter.getReadLength(page.index), page.lines.map { line ->
                            HighlightMatcher.LineSpec(line.charSize, line.columns.map { it.positionLength },
                                line.isParagraphEnd, line.isTitle,
                                line.columns.map { (it as? TextBaseColumn)?.isParagraphIndent == true })
                        }, ranges)
                        page.lines.forEachIndexed { row, line -> line.columns.forEachIndexed { col, column ->
                            if (column is TextBaseColumn) {
                                column.highlightStyle = styles[row][col]
                                assertEquals(label, !column.isParagraphIndent, column.highlightStyle != null)
                            }
                        } }
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        try {
                            view.draw(Canvas(bitmap))
                            val pixels = IntArray(width * height)
                            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                            assertTrue("Actual decorations must be visible: $label", pixels.count {
                                Color.alpha(it) > 100 && Color.red(it) > 180 &&
                                    Color.blue(it) > 180 && Color.green(it) < 100
                            } > 20)
                            if (justify) assertTrue("Emphasis dots must actually draw: $label", pixels.count {
                                Color.alpha(it) > 100 && Color.red(it) < 100 &&
                                    Color.blue(it) > 180 && Color.green(it) > 180
                            } > 3)
                            for (line in page.lines) for (column in line.columns.filterIsInstance<TextBaseColumn>()) {
                                if (!column.isParagraphIndent) continue
                                for (y in ceil(line.lineTop).toInt().coerceAtLeast(0) until line.lineBottom.toInt().coerceAtMost(height))
                                    for (x in ceil(column.start + 3).toInt().coerceAtLeast(0) until (column.end - 3).toInt().coerceAtMost(width)) {
                                        val pixel = bitmap.getPixel(x, y)
                                        assertFalse("Decoration leaked into indent: $label ($x,$y)",
                                            Color.alpha(pixel) > 100 && Color.blue(pixel) > 180 &&
                                                (Color.red(pixel) > 180 && Color.green(pixel) < 100 ||
                                                    Color.red(pixel) < 100 && Color.green(pixel) > 180))
                                    }
                            }
                            if (page.index == 0 && indentCount == 2) File(context.getExternalFilesDir("ui-regression"),
                                "highlight-indent-$mode-$justify${if (metrics) "-metrics" else ""}.png").outputStream().use {
                                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        } finally { bitmap.recycle(); page.recycleRecorders() }
                    }
                    assertEquals(label, canonical, HighlightTextBuilder.build(lines.map {
                        HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) }))
                    assertTrue("Real body space stays styled: $label", columns.any {
                        !it.isParagraphIndent && it.charData == ChapterProvider.indentChar && it.highlightStyle == style })
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ReadBookConfig.useZhLayout = savedZh
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                context.putPrefBoolean(PreferKey.hangingPunctuation, savedHanging)
                AppConfig.adaptSpecialStyle = savedAdapt
                ImageProvider.remove(image.absolutePath)
            }
            image.delete()
        }
    }

    @Test
    fun paddedCapsulesStayContinuousAcrossOverlappingTextStyles() {
        launchReader()
        val savedZh = ReadBookConfig.useZhLayout
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
            withTimeout(30_000) { for (ignored in chapter.layoutChannel) Unit; while (!chapter.isCompleted) yield() }
            chapter
        }
        fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(chapter.pages.flatMap { it.lines }
            .map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.titleMode = 2
                ReadBookConfig.textSize = 26
                ReadBookConfig.paddingLeft = 16
                ReadBookConfig.paddingRight = 16
                ReadBookConfig.letterSpacing = 0f
                AppConfig.adaptSpecialStyle = true
                context.putPrefBoolean(PreferKey.textFullJustify, true)
                val dialogue = "“快点，洗脸刷牙，然后穿上衣服，我们九点就要出发了。”"
                for (mode in listOf("static", "zh", "html")) {
                    ReadBookConfig.useZhLayout = mode == "zh"
                    ChapterProvider.upStyle()
                    val content = "前${dialogue}后"
                    val contents = if (mode == "html") listOf("<usehtml><p>$content</p></usehtml>")
                        else listOf(ReadBookConfig.paragraphIndent + content)
                    val scope = CoroutineScope(Dispatchers.Default)
                    val fixture = BookChapter(bookUrl = book!!.bookUrl, url = "capsule-overlays", index = 10009)
                    val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!, fixture,
                        "Capsule overlays", BookContent(false, contents, null), fixture.index + 1, saveChapterData = false))
                    val original = canonical(base)
                    val start = original.indexOf(dialogue)
                    val end = start + dialogue.length
                    val innerStart = original.indexOf("洗脸刷牙")
                    val innerEnd = innerStart + "洗脸刷牙".length
                    assertTrue(start >= 0 && innerStart > start && innerEnd < end)
                    for (variant in listOf("default", "12dp", "12dp-no-layout", "different-fill", "different-padding")) {
                        val split = variant.startsWith("different")
                        val noLayoutPadding = variant == "12dp-no-layout"
                        val style = HighlightStyle(fill = Color.MAGENTA, fillShape = HighlightStyle.FillShape.PILL,
                            pillPaddingScale = 0.5f, horizontalPadding = 12f.takeUnless { variant == "default" },
                            reserveTextSpace = !noLayoutPadding && variant != "default",
                            textColor = Color.BLACK)
                        fun overlay(text: String, overlayStyle: HighlightStyle): HighlightMatcher.Range {
                            val offset = original.indexOf(text)
                            assertTrue(offset >= start)
                            return HighlightMatcher.Range(offset, offset + text.length, overlayStyle)
                        }
                        val ranges = mutableListOf(HighlightMatcher.Range(start, end, style),
                            overlay("“", HighlightStyle(italic = true)),
                            overlay("。”", HighlightStyle(bold = true)),
                            overlay("快点", HighlightStyle(textColor = Color.BLUE)),
                            overlay("洗脸刷牙", HighlightStyle(bold = true)),
                            overlay("穿上衣服", HighlightStyle(italic = true)),
                            overlay("九点", HighlightStyle(underline = HighlightStyle.Underline(color = Color.GREEN))))
                        when (variant) {
                            "different-fill" -> ranges += overlay("洗脸刷牙", style.copy(fill = Color.CYAN))
                            "different-padding" -> ranges += overlay("洗脸刷牙", HighlightStyle(horizontalPadding = 24f,
                                reserveTextSpace = true))
                        }
                        val label = "$mode $variant"
                        val spacing = HighlightSpacing.resolve(base, ranges)
                        if (variant == "12dp-no-layout") {
                            assertTrue("Default padding does not add text spans: $label", spacing.columns.isEmpty())
                        } else if (variant != "default") {
                            val before = spacing.columns.filterValues { it.before > 0f }.keys
                            val after = spacing.columns.filterValues { it.after > 0f }.keys
                            assertEquals("Only real background starts reserve padding: $label",
                                if (split) setOf(start, innerStart, innerEnd) else setOf(start), before)
                            assertEquals("Text overlays cannot add interior padding: $label",
                                if (split) setOf(innerStart - 1, innerEnd - 1, end - 1) else setOf(end - 1), after)
                        }
                        val chapter = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                        assertEquals("Reflow preserves all text: $label", original, canonical(chapter))
                        var continuousLines = 0
                        var distinctBoundaries = 0
                        var blueTextPixels = 0
                        var greenUnderlinePixels = 0
                        var cyanFillPixels = 0
                        for (page in chapter.pages) {
                            val width = ChapterProvider.viewWidth
                            val height = ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt()
                            val view = ContentTextView(activity, null).apply { layout(0, 0, width, height); setContent(page) }
                            assertEquals("No view background may hide holes in a capsule", null, view.background)
                            val resolved = HighlightMatcher.resolve(chapter.getReadLength(page.index), page.lines.map { line ->
                                HighlightMatcher.LineSpec(line.charSize, line.columns.map { it.positionLength },
                                    line.isParagraphEnd, line.isTitle,
                                    line.columns.map { (it as? TextBaseColumn)?.isParagraphIndent == true })
                            }, ranges)
                            page.lines.forEachIndexed { row, line -> line.columns.forEachIndexed { col, column ->
                                if (column is TextBaseColumn) column.highlightStyle = resolved[row][col]
                            } }
                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            try {
                                view.draw(Canvas(bitmap))
                                assertEquals("The real page canvas retains transparent margins", 0, Color.alpha(bitmap.getPixel(0, 0)))
                                if (page.index == 0) File(context.getExternalFilesDir("ui-regression"),
                                    "highlight-capsule-overlays-$mode-$variant.png").outputStream().use {
                                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                                }
                                for (line in page.lines) {
                                    val selected = line.columns.filterIsInstance<TextBaseColumn>()
                                        .filter { it.highlightStyle?.fill?.let { fill -> fill != 0 } == true }
                                    if (selected.isEmpty()) continue
                                    val band = HighlightGeometry.fillBand(line.lineBase - line.lineTop,
                                        line.textPaint.textSize, line.height, HighlightStyle.FillShape.PILL, 1f.dpToPx())
                                    if (!split && selected.size > 2) {
                                        // An interior end cap leaves holes near the shoulder even if its middle touches.
                                        val y = (line.lineTop + band.top + (band.bottom - band.top) * 0.15f).toInt()
                                        for (x in ceil(selected.first().end).toInt()..floor(selected.last().start).toInt()) {
                                            assertTrue("Background is continuous inside one dialogue: $label ($x,$y)",
                                                Color.alpha(bitmap.getPixel(x, y)) > 40)
                                        }
                                        continuousLines++
                                        if (variant == "12dp") {
                                            val ink = Rect()
                                            var inkLeft = Float.POSITIVE_INFINITY
                                            var inkRight = Float.NEGATIVE_INFINITY
                                            for (column in selected) {
                                                val paint = HighlightDraw.obtainTextPaint(line.textPaint, column.highlightStyle!!, 0, column.charData)
                                                try {
                                                    paint.getTextBounds(column.charData, 0, column.charData.length, ink)
                                                    val origin = column.start + ((column as? TextColumn)?.drawOffset ?: 0f)
                                                    inkLeft = minOf(inkLeft, origin + ink.left)
                                                    inkRight = maxOf(inkRight, origin + ink.right)
                                                } finally { HighlightDraw.recycleTextPaint(paint) }
                                            }
                                            val middle = (line.lineTop + (band.top + band.bottom) / 2f).toInt()
                                            val edges = (0 until width).filter { x ->
                                                val pixel = bitmap.getPixel(x, middle)
                                                Color.alpha(pixel) > 40 && Color.red(pixel) > 180 && Color.blue(pixel) > 180 && Color.green(pixel) < 100
                                            }
                                            assertTrue("Both real end caps remain visible: $label", edges.size >= 2)
                                            assertEquals("Actual first-glyph left padding: $label", 12f.dpToPx(), inkLeft - edges.first(), 1.5f)
                                            assertEquals("Actual last-glyph right padding: $label", 12f.dpToPx(), edges.last() - inkRight, 1.5f)
                                        }
                                    }
                                    if (split) for ((previous, next) in selected.zipWithNext()) {
                                        val previousStyle = previous.highlightStyle!!
                                        val nextStyle = next.highlightStyle!!
                                        if (previousStyle.fill == nextStyle.fill &&
                                            previousStyle.resolvedHorizontalPadding == nextStyle.resolvedHorizontalPadding) continue
                                        val middle = (line.lineTop + (band.top + band.bottom) / 2f).toInt()
                                        assertTrue("Distinct backgrounds/padding keep separate caps: $label",
                                            (ceil(previous.end).toInt()..floor(next.start).toInt()).any { x ->
                                                Color.alpha(bitmap.getPixel(x, middle)) < 10
                                            })
                                        distinctBoundaries++
                                    }
                                    for (y in ceil(line.lineTop).toInt() until ceil(line.renderBottom()).toInt().coerceAtMost(height))
                                        for (x in 0 until width) {
                                            val pixel = bitmap.getPixel(x, y)
                                            if (Color.alpha(pixel) > 100 && Color.blue(pixel) > 180 && Color.red(pixel) < 60 && Color.green(pixel) < 60) blueTextPixels++
                                            if (Color.alpha(pixel) > 100 && Color.green(pixel) > 180 && Color.red(pixel) < 60 && Color.blue(pixel) < 60) greenUnderlinePixels++
                                            if (Color.alpha(pixel) > 40 && Color.blue(pixel) > 180 && Color.green(pixel) > 180 && Color.red(pixel) < 60) cyanFillPixels++
                                        }
                                }
                            } finally { bitmap.recycle(); page.recycleRecorders() }
                        }
                        if (!split) assertTrue("Real wrapped lines were checked: $label", continuousLines >= 2)
                        if (split) assertTrue("A real internal cap boundary was checked: $label", distinctBoundaries > 0)
                        assertTrue("The inner text-color rule still draws blue glyphs: $label", blueTextPixels > 10)
                        assertTrue("The inner underline rule still draws a green line: $label", greenUnderlinePixels > 10)
                        if (variant == "different-fill") assertTrue("A different background is not merged away: $label", cyanFillPixels > 10)
                    }
                    base.pages.forEach(TextPage::recycleRecorders)
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ReadBookConfig.useZhLayout = savedZh
                AppConfig.adaptSpecialStyle = savedAdapt
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                ChapterProvider.upStyle()
            }
        }
    }

    @Test
    fun plainTextPillInsetsDoNotAddToParagraphIndent() {
        launchReader()
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        val savedZh = ReadBookConfig.useZhLayout
        val savedIndent = ReadBookConfig.paragraphIndent
        val savedLeft = ReadBookConfig.paddingLeft
        val savedRight = ReadBookConfig.paddingRight
        fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
            withTimeout(30_000) { for (ignored in chapter.layoutChannel) Unit; while (!chapter.isCompleted) yield() }
            chapter
        }
        try {
            scenario!!.onActivity {
                ReadBookConfig.titleMode = 2
                ReadBookConfig.textSize = 20
                ReadBookConfig.paragraphIndent = ChapterProvider.indentChar.repeat(2)
                ReadBookConfig.paddingLeft = 16
                ReadBookConfig.paddingRight = 16
                AppConfig.adaptSpecialStyle = true
                ChapterProvider.clearReviewProviders()
                val control = "未高亮段落用于对照，保留相同的段首缩进和换行。".repeat(3)
                val highlighted = "中间内容带有高亮样式，首行不应重复计算段首缩进。".repeat(5)
                val after = "后续段落用于确认其它段落的排版位置保持稳定。".repeat(3)
                val fixture = BookChapter(bookUrl = book!!.bookUrl, url = "text-paragraph-insets", index = 10010)
                val style = HighlightStyle(fill = Color.MAGENTA,
                    fillShape = HighlightStyle.FillShape.PILL, horizontalPadding = 32f,
                    reserveTextSpace = true)
                for (mode in listOf("static", "zh")) for (justify in listOf(false, true)) {
                    ReadBookConfig.useZhLayout = mode == "zh"
                    context.putPrefBoolean(PreferKey.textFullJustify, justify)
                    ChapterProvider.upStyle()
                    val scope = CoroutineScope(Dispatchers.Default)
                    val contents = listOf(
                        ReadBookConfig.paragraphIndent + control,
                        ReadBookConfig.paragraphIndent + highlighted,
                        ReadBookConfig.paragraphIndent + after,
                    )
                    val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!, fixture,
                        "Paragraphs", BookContent(false, contents, null), fixture.index + 1, saveChapterData = false))
                    val original = HighlightTextBuilder.build(base.pages.flatMap { it.lines }
                        .map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
                    val start = original.indexOf("高亮样式")
                    assertTrue("The highlighted range must exist: $mode justify=$justify", start >= 0)
                    val spacing = HighlightSpacing.resolve(base,
                        listOf(HighlightMatcher.Range(start, start + "高亮样式".length, style)))
                    assertTrue("The test must exercise a paragraph edge inset: $mode justify=$justify",
                        spacing.edgePadding(start, start + "高亮样式".length) > ChapterProvider.paddingLeft)
                    val chapter = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                    val baseParagraphs = base.pages.flatMap { it.lines }.groupBy { it.paragraphNum }
                    val highlightedParagraph = baseParagraphs.values.single { lines ->
                        lines.joinToString("") { it.text }.contains(highlighted)
                    }
                    val paragraphNum = highlightedParagraph.first().paragraphNum
                    val actualParagraph = chapter.pages.flatMap { it.lines }.filter { it.paragraphNum == paragraphNum }
                    val baseFirst = highlightedParagraph.first { line ->
                        line.columns.any { (it as? TextBaseColumn)?.isParagraphIndent == true }
                    }
                    val actualFirst = actualParagraph.first { line ->
                        line.columns.any { (it as? TextBaseColumn)?.isParagraphIndent == true }
                    }
                    fun bodyStart(line: TextLine) = line.columns
                        .filterIsInstance<TextBaseColumn>()
                        .first { !it.isParagraphIndent }
                        .start
                    assertEquals("Plain text highlight must keep the original paragraph indent: $mode justify=$justify",
                        bodyStart(baseFirst), bodyStart(actualFirst), 0.02f)
                    base.pages.forEach(TextPage::recycleRecorders)
                    chapter.pages.forEach(TextPage::recycleRecorders)
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                AppConfig.adaptSpecialStyle = savedAdapt
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                ReadBookConfig.useZhLayout = savedZh
                ReadBookConfig.paragraphIndent = savedIndent
                ReadBookConfig.paddingLeft = savedLeft
                ReadBookConfig.paddingRight = savedRight
                ChapterProvider.clearReviewProviders()
                ChapterProvider.upStyle()
            }
        }
    }

    @Test
    fun htmlPillInsetsDoNotReflowUnhighlightedParagraphsInTheSameBlock() {
        launchReader()
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        val image = File(context.cacheDir, "highlight-paragraph-control.png")
        val imageSrc = "${image.absolutePath},{\"style\":\"text\"}"
        val cachedImage = BookHelp.getImage(book!!, imageSrc)
        Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).let { bitmap ->
            try {
                bitmap.eraseColor(Color.BLUE)
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
        BookHelp.writeImage(book!!, imageSrc, image.readBytes())
        fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
            withTimeout(30_000) { for (ignored in chapter.layoutChannel) Unit; while (!chapter.isCompleted) yield() }
            chapter
        }
        fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(chapter.pages.flatMap { it.lines }
            .map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
        fun assertUnchangedParagraphs(base: TextChapter, actual: TextChapter, paragraphs: Set<Int>, label: String) {
            val original = base.pages.flatMap { it.lines }.filter { it.paragraphNum in paragraphs }
            val changed = actual.pages.flatMap { it.lines }.filter { it.paragraphNum in paragraphs }
            assertTrue("The control paragraph must contain actual text: $label", original.isNotEmpty())
            assertEquals("Unhighlighted paragraph keeps its line breaks: $label",
                original.map { it.chapterPosition to it.text }, changed.map { it.chapterPosition to it.text })
            original.zip(changed).forEach { (before, after) ->
                assertEquals("Unhighlighted paragraph keeps its origin: $label", before.startX, after.startX, 0.02f)
                assertEquals("Existing HTML spans keep line height: $label", before.height, after.height, 0.02f)
                assertEquals("Existing HTML spans keep the baseline: $label",
                    before.lineBase - before.lineTop, after.lineBase - after.lineTop, 0.02f)
                assertEquals(before.columns.size, after.columns.size)
                before.columns.zip(after.columns).forEach { (old, current) ->
                    assertEquals("Column type stays intact: $label", old.javaClass, current.javaClass)
                    assertEquals("Unhighlighted glyph/image start: $label", old.start, current.start, 0.02f)
                    assertEquals("Unhighlighted glyph/image end: $label", old.end, current.end, 0.02f)
                }
            }
        }
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.titleMode = 2
                ReadBookConfig.textSize = 20
                ReadBookConfig.letterSpacing = 0.12f
                context.putPrefBoolean(PreferKey.textFullJustify, false)
                AppConfig.adaptSpecialStyle = true
                ChapterProvider.clearReviewProviders()
                val fixture = BookChapter(bookUrl = book!!.bookUrl, url = "html-paragraph-insets", index = 10009)
                for ((direction, words) in listOf("ltr" to "甲乙 abc שלום 丙丁 ", "rtl" to "שלום 12 abc עולם ")) {
                    val control = words.repeat(3)
                    val highlighted = words.repeat(14)
                    val after = words.repeat(5)
                    val html = "<usehtml><blockquote><p><b>$control</b><img src='$imageSrc'>尾</p>" +
                        "<p>$highlighted</p></blockquote><p>$after</p></usehtml>"
                    for ((left, right) in listOf(0 to 32, 32 to 0)) {
                        ReadBookConfig.paddingLeft = left
                        ReadBookConfig.paddingRight = right
                        ChapterProvider.upStyle()
                        val scope = CoroutineScope(Dispatchers.Default)
                        val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!, fixture,
                            "Paragraphs", BookContent(false, listOf(html), null), fixture.index + 1, saveChapterData = false))
                        val original = canonical(base)
                        val start = original.indexOf(highlighted)
                        val end = start + highlighted.length
                        val afterStart = original.indexOf(after, end)
                        assertTrue("All three HTML paragraphs must be present", start > 0 && afterStart >= end)
                        val paragraphs = base.pages.flatMap { it.lines }.groupBy { it.paragraphNum }
                        val highlightedParagraph = paragraphs.values.single { lines -> lines.joinToString("") { it.text }.contains(highlighted) }
                        val paragraphNumber = highlightedParagraph.first().paragraphNum
                        val originalImages = base.pages.flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<ImageColumn>()
                        assertEquals("The control contains a real inline image", 1, originalImages.size)
                        val label = "$direction margins=$left/$right"
                        val style = HighlightStyle(fill = Color.rgb(32, 144, 80),
                            fillShape = HighlightStyle.FillShape.PILL)
                        val ranges = listOf(HighlightMatcher.Range(start, end, style))
                        val spacing = HighlightSpacing.resolve(base, ranges)
                        val chapter = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                        assertEquals("Reflow preserves canonical anchors: $label", original, canonical(chapter))
                        assertUnchangedParagraphs(base, chapter, paragraphs.keys - paragraphNumber, label)
                        val highlightedLines = chapter.pages.flatMap { it.lines }
                            .filter { it.paragraphNum == paragraphNumber }
                        assertTrue("The highlighted paragraph must exercise wrapping: $label", highlightedLines.size > 1)
                        val inset = ceil(spacing.edgePadding(highlightedParagraph.first().chapterPosition,
                            highlightedParagraph.last().let { it.chapterPosition + it.charSize })).toInt()
                        val leftEdge = maxOf(ChapterProvider.paddingLeft, inset).toFloat()
                        val rightEdge = ChapterProvider.viewWidth - maxOf(ChapterProvider.paddingRight, inset)
                        val oldFirst = highlightedParagraph.first().columns.first()
                        val expectedShift = if (direction == "ltr") (inset - ChapterProvider.paddingLeft).coerceAtLeast(0)
                            else -(inset - ChapterProvider.paddingRight).coerceAtLeast(0)
                        assertEquals("Keep the existing blockquote inset in the paragraph direction: $label",
                            oldFirst.start + expectedShift, highlightedLines.first().columns.first().start, 0.02f)
                        highlightedLines.flatMap { it.columns }.forEach { column ->
                            val low = minOf(column.start, column.end)
                            val high = maxOf(column.start, column.end)
                            assertTrue("The capsule still has left/right page clearance: $label " +
                                "actual=$low/$high expected=$leftEdge/$rightEdge type=${column.javaClass.simpleName}",
                                low >= leftEdge - 1f && high <= rightEdge + 1f)
                        }
                        val restored = awaitLayout(checkNotNull(chapter.layoutWithHighlightSpacing(scope, HighlightSpacing())))
                        assertUnchangedParagraphs(base, restored, paragraphs.keys, "restored $label")
                        if (left == 0 && right == 32) {
                            val page = chapter.pages.first()
                            val height = ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt()
                            val view = ContentTextView(activity, null).apply { layout(0, 0, ChapterProvider.viewWidth, height); setContent(page) }
                            page.lines.forEach { line ->
                                line.columns.filterIsInstance<TextBaseColumn>().forEach { column ->
                                    column.highlightStyle = style.takeIf { line.paragraphNum == paragraphNumber }
                                }
                                line.invalidate()
                            }
                            Bitmap.createBitmap(ChapterProvider.viewWidth, height, Bitmap.Config.ARGB_8888).let { bitmap ->
                                try {
                                    view.draw(Canvas(bitmap))
                                    File(context.getExternalFilesDir("ui-regression"),
                                        "highlight-html-paragraph-$direction.png").outputStream().use {
                                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                                    }
                                } finally { bitmap.recycle() }
                            }
                        }
                        restored.pages.forEach(TextPage::recycleRecorders)
                        chapter.pages.forEach(TextPage::recycleRecorders)
                        base.pages.forEach(TextPage::recycleRecorders)
                    }
                }
            }
        } finally {
            image.delete()
            cachedImage.delete()
            instrumentation.runOnMainSync {
                AppConfig.adaptSpecialStyle = savedAdapt
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                ChapterProvider.clearReviewProviders()
                ChapterProvider.upStyle()
            }
        }
    }

    @Test
    fun independentHorizontalPaddingReservesRealEdgesAcrossReaderLayouts() {
        launchReader()
        val savedZh = ReadBookConfig.useZhLayout
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        val savedOptimize = AppConfig.optimizeRender
        val savedHanging = ReadBookConfig.hangingPunctuation
        val image = File(context.cacheDir, "highlight-horizontal-padding.png")
        val imageSrc = "${image.absolutePath},{\"style\":\"text\"}"
        val cachedImage = BookHelp.getImage(book!!, imageSrc)
        Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).let { bitmap ->
            try {
                bitmap.eraseColor(Color.BLUE)
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
        BookHelp.writeImage(book!!, imageSrc, image.readBytes())
        fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
            withTimeout(30_000) { for (ignored in chapter.layoutChannel) Unit; while (!chapter.isCompleted) yield() }
            chapter
        }
        fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(chapter.pages.flatMap { it.lines }
            .map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.titleMode = 2
                ReadBookConfig.paddingLeft = 0
                ReadBookConfig.paddingRight = 0
                ReadBookConfig.paragraphIndent = ChapterProvider.indentChar.repeat(2)
                ReadBookConfig.textSize = 20
                context.putPrefBoolean(PreferKey.hangingPunctuation, true)
                AppConfig.adaptSpecialStyle = true
                AppConfig.optimizeRender = true
                ReadBookConfig.letterSpacing = 0.2f
                val short = "甲乙👩‍💻"
                val long = "“" + "真实左右空白不能挤压字形或覆盖旁边图标".repeat(3)
                val fixture = BookChapter(bookUrl = book!!.bookUrl, url = "horizontal-padding", index = 10008)
                ChapterProvider.setReviewProviders({ index, id ->
                    if (index == fixture.index && id == 2) 88 else 0
                }, null, fixture.index)
                val styles = listOf(
                    HighlightStyle(fill = Color.MAGENTA),
                    HighlightStyle(fill = Color.MAGENTA, fillShape = HighlightStyle.FillShape.PILL, pillPaddingScale = 0.5f),
                    HighlightStyle(fill = Color.MAGENTA, fillShape = HighlightStyle.FillShape.PILL, pillPaddingScale = 1.25f),
                    HighlightStyle(box = HighlightStyle.Deco(Color.MAGENTA)))
                var nativeHtmlImageWidths: List<Float>? = null
                for (mode in listOf("static", "zh", "html")) for (justify in listOf(false, true)) {
                    ReadBookConfig.useZhLayout = mode == "zh"
                    context.putPrefBoolean(PreferKey.textFullJustify, justify)
                    ChapterProvider.upStyle()
                    val decoded = ImageProvider.getImage(book!!, imageSrc, 24, 24)
                    assertEquals("Real fixture image must decode, not an error icon", Color.BLUE, decoded.getPixel(12, 12))
                    val img = if (mode == "html") "<img src='$imageSrc'>" else """<img src="$imageSrc">"""
                    val paragraphs = listOf("前$short${img}后", if (mode == "html") "前${img}$long" else long)
                    val contents = if (mode == "html") listOf("<usehtml>" + paragraphs.joinToString("") { "<p>$it</p>" } + "</usehtml>")
                        else paragraphs.map { ReadBookConfig.paragraphIndent + it }
                    val scope = CoroutineScope(Dispatchers.Default)
                    val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!, fixture,
                        "Padding", BookContent(false, contents, null), fixture.index + 1, saveChapterData = false))
                    val original = canonical(base)
                    if (mode == "html") {
                        val imageWidths = base.pages.flatMap { it.lines }.flatMap { it.columns }
                            .filterIsInstance<ImageColumn>().map { it.end - it.start }
                        assertEquals("Both real inline image fixtures must be present", 2, imageWidths.size)
                        assertTrue("The long HTML image must exercise a wrapped line", base.pages.flatMap { it.lines }
                            .any { !it.isParagraphEnd && it.columns.any { column -> column is ImageColumn } })
                        if (!justify) nativeHtmlImageWidths = imageWidths else {
                            assertEquals("Justified HTML keeps each inline image", nativeHtmlImageWidths!!.size, imageWidths.size)
                            nativeHtmlImageWidths!!.zip(imageWidths).forEach { (expected, actual) ->
                                assertEquals("Justification must not stretch inline images", expected, actual, 0.01f)
                            }
                        }
                    }
                    val fixedMarginCurves = mutableListOf<Int>()
                    for ((styleIndex, originalStyle) in styles.withIndex()) {
                        val measuredGaps = mutableListOf<Float>()
                        val measuredCurves = mutableListOf<Int>()
                        for (gap in listOf(0f, 4f, 24f)) {
                            val style = originalStyle.copy(horizontalPadding = gap,
                                reserveTextSpace = true,
                                fontSize = 30f.takeUnless { styleIndex == 0 },
                                letterSpacing = (-0.1f).takeIf { styleIndex == 3 }, textColor = 1)
                            val ranges = listOf(short, long).map { text ->
                                val start = original.indexOf(text)
                                assertTrue("Fixture anchor must exist: $mode $text", start >= 0)
                                HighlightMatcher.Range(start, start + text.length, style)
                            }
                            val spacing = HighlightSpacing.resolve(base, ranges)
                            val chapter = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                            val label = "$mode justify=$justify style=$styleIndex gap=$gap"
                            assertEquals(label, original, canonical(chapter))
                            if (styleIndex == 0) {
                                assertFalse("Padding alone must inherit font metrics: $label", spacing.hasTextMetrics)
                                assertEquals("Only four boundary cells need padding spans: $label", 4, spacing.columns.size)
                                assertTrue("Every boundary uses the full native run width: $label",
                                    spacing.columns.values.all { it.contentWidth != null })
                                if (!justify) {
                                    val native = base.pages.flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<TextBaseColumn>()
                                    val padded = chapter.pages.flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<TextBaseColumn>()
                                    native.zip(padded).forEach { (before, after) ->
                                        assertEquals("Same native glyph with inherited spacing: $label", before.charData, after.charData)
                                        assertEquals("Padding alone keeps native advances: $label ${before.charData}",
                                            before.end - before.start, after.end - after.start, 0.02f)
                                    }
                                }
                            }
                            val originalIcons = base.pages.flatMap { it.lines }.flatMap { it.columns }
                                .filter { it is ImageColumn || it is ReviewColumn }.map { it.end - it.start }
                            val actualIcons = chapter.pages.flatMap { it.lines }.flatMap { it.columns }
                                .filter { it is ImageColumn || it is ReviewColumn }.map { it.end - it.start }
                            assertEquals("Keep each real icon: $label", originalIcons.size, actualIcons.size)
                            originalIcons.zip(actualIcons).forEach { (expected, actual) ->
                                assertEquals("Padding must not shrink images/review icons: $label", expected, actual, 0.01f)
                            }
                            val repeated = awaitLayout(checkNotNull(chapter.layoutWithHighlightSpacing(scope, spacing)))
                            assertEquals("Repeated reflow must not add padding: $label",
                                chapter.pages.flatMap { it.lines }.flatMap { it.columns }.map { it.start to it.end },
                                repeated.pages.flatMap { it.lines }.flatMap { it.columns }.map { it.start to it.end })
                            repeated.pages.forEach(TextPage::recycleRecorders)
                            assertEquals("Boundary emoji remains one glyph: $label", 1,
                                chapter.pages.flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<TextBaseColumn>()
                                    .count { it.charData == "👩‍💻" })
                            var checkedShort = false
                            var checkedReview = false
                            var checkedWrap = false
                            for (page in chapter.pages) {
                                val width = ChapterProvider.viewWidth
                                val height = ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt()
                                val view = ContentTextView(activity, null).apply { layout(0, 0, width, height); setContent(page) }
                                val resolved = HighlightMatcher.resolve(chapter.getReadLength(page.index), page.lines.map { line ->
                                    HighlightMatcher.LineSpec(line.charSize, line.columns.map { it.positionLength },
                                        line.isParagraphEnd, line.isTitle,
                                        line.columns.map { (it as? TextBaseColumn)?.isParagraphIndent == true })
                                }, ranges)
                                page.lines.forEachIndexed { row, line -> line.columns.forEachIndexed { col, column ->
                                    if (column is TextBaseColumn) column.highlightStyle = resolved[row][col]
                                } }
                                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                try {
                                    view.draw(Canvas(bitmap))
                                    fun colored(x: Int, y: Int): Boolean {
                                        val pixel = bitmap.getPixel(x, y)
                                        return Color.alpha(pixel) > 30 && Color.red(pixel) > 180 &&
                                            Color.blue(pixel) > 180 && Color.green(pixel) < 100
                                    }
                                    for (line in page.lines) {
                                        val selected = line.columns.filterIsInstance<TextBaseColumn>().filter { it.highlightStyle == style }
                                        if (selected.isEmpty()) continue
                                        val first = selected.first()
                                        val last = selected.last()
                                        val size = HighlightDraw.textSize(line.textPaint.textSize, style)
                                        val band = HighlightGeometry.fillBand(line.lineBase - line.lineTop, size,
                                            line.height, style.resolvedFillShape, 1f.dpToPx())
                                        val cap = if (style.fill != 0 && style.resolvedFillShape == HighlightStyle.FillShape.PILL)
                                            (band.bottom - band.top) / 2f * style.resolvedPillPaddingScale else 0f
                                        var inkLeft = Float.POSITIVE_INFINITY
                                        var inkRight = Float.NEGATIVE_INFINITY
                                        var left = Float.POSITIVE_INFINITY
                                        var right = Float.NEGATIVE_INFINITY
                                        for (column in selected) {
                                            val paint = HighlightDraw.obtainTextPaint(line.textPaint, style, 0, column.charData)
                                            try {
                                                val ink = Rect()
                                                paint.getTextBounds(column.charData, 0, column.charData.length, ink)
                                                val origin = column.start + ((column as? TextColumn)?.drawOffset ?: 0f) +
                                                    if (Build.VERSION.SDK_INT >= 35) paint.letterSpacing * paint.textSize * 0.5f else 0f
                                                val minimum = if (cap > 0f) HighlightGeometry.pillClearance(cap,
                                                    line.lineBase - line.lineTop + ink.top, line.lineBase - line.lineTop + ink.bottom,
                                                    band.top, band.bottom, 1f.dpToPx()) else if (style.box != null) 1f.dpToPx() else 0f
                                                inkLeft = minOf(inkLeft, origin + ink.left)
                                                inkRight = maxOf(inkRight, origin + ink.right)
                                                left = minOf(left, origin + ink.left - maxOf(gap.dpToPx(), minimum))
                                                right = maxOf(right, origin + ink.right + maxOf(gap.dpToPx(), minimum))
                                            } finally { HighlightDraw.recycleTextPaint(paint) }
                                        }
                                        val capWidthDeficit = (cap * 2f - (right - left)).coerceAtLeast(0f) / 2f
                                        left -= capWidthDeficit
                                        right += capWidthDeficit
                                        assertTrue("Full left boundary stays on the page: $label $left", left >= -0.01f)
                                        assertTrue("Full right boundary stays on the page: $label $right", right <= width + 0.01f)
                                        val firstIndex = line.columns.indexOf(first)
                                        val lastIndex = line.columns.indexOf(last)
                                        line.columns.getOrNull(firstIndex - 1)?.let { neighbor ->
                                            assertTrue("Left neighbour keeps its space: $label", left >= neighbor.end - 0.01f)
                                        }
                                        line.columns.getOrNull(lastIndex + 1)?.let { neighbor ->
                                            assertTrue("Right neighbour keeps its space: $label", right <= neighbor.start + 0.01f)
                                            if (neighbor is ReviewColumn) checkedReview = true
                                        }
                                        if (!line.isParagraphEnd) checkedWrap = true
                                        val middle = (line.lineTop + (band.top + band.bottom) / 2f).toInt()
                                        val edgePixels = (floor(left).toInt().coerceAtLeast(0)..ceil(right).toInt().coerceAtMost(width - 1))
                                            .filter { colored(it, middle) }
                                        assertTrue("Actual boundary pixels must be present: $label", edgePixels.size >= 2)
                                        assertEquals("Drawn left edge: $label", left, edgePixels.first().toFloat(), 1.5f)
                                        assertEquals("Drawn right edge: $label", right, edgePixels.last().toFloat(), 1.5f)
                                        if (gap == 24f) {
                                            assertEquals("Actual requested left blank distance: $label", gap.dpToPx(), inkLeft - edgePixels.first(), 1.5f)
                                            assertEquals("Actual requested right blank distance: $label", gap.dpToPx(), edgePixels.last() - inkRight, 1.5f)
                                        }
                                        if (first.charData == "甲") {
                                            checkedShort = true
                                            measuredGaps += inkLeft - edgePixels.first()
                                            if (cap > 0f && gap == 0f) assertTrue("Explicit margin can reduce legacy clearance without changing curvature: $label",
                                                measuredGaps.last() < inkLeft - first.start + cap - 1f)
                                        }
                                        selected.firstOrNull { it.charData == "👩‍💻" }?.let { emoji ->
                                            val glyph = Bitmap.createBitmap(width, ceil(line.height).toInt(), Bitmap.Config.ARGB_8888)
                                            val expected = Bitmap.createBitmap(width, glyph.height, Bitmap.Config.ARGB_8888)
                                            val glyphStyle = style.copy(textColor = Color.BLACK)
                                            val paint = HighlightDraw.obtainTextPaint(line.textPaint, glyphStyle, Color.BLACK, emoji.charData)
                                            try {
                                                emoji.highlightStyle = glyphStyle
                                                emoji.draw(view, Canvas(glyph))
                                                val offset = if (Build.VERSION.SDK_INT >= 35) paint.letterSpacing * paint.textSize * 0.5f else 0f
                                                Canvas(expected).drawText(emoji.charData, emoji.start + offset, line.lineBase - line.lineTop, paint)
                                                assertTrue("Padded boundary emoji must draw as a complete native glyph: $label", glyph.sameAs(expected))
                                            } finally {
                                                emoji.highlightStyle = style
                                                HighlightDraw.recycleTextPaint(paint)
                                                glyph.recycle(); expected.recycle()
                                            }
                                        }
                                        if (cap > 0f) {
                                            val shoulder = (line.lineTop + band.top + (band.bottom - band.top) * 0.05f).toInt()
                                            val shoulderPixels = edgePixels.first()..edgePixels.last()
                                            val edge = shoulderPixels.first { colored(it, shoulder) }
                                            val curve = edge - edgePixels.first()
                                            assertTrue("Real pill curve remains visible: $label curve=$curve", curve >= 2)
                                            val rightEdge = shoulderPixels.last { colored(it, shoulder) }
                                            assertTrue("Real right curve remains visible: $label", edgePixels.last() - rightEdge >= 2)
                                            if (first.charData == "甲") measuredCurves += curve
                                        }
                                        for (icon in line.columns.filter { it is ImageColumn }) {
                                            var bluePixels = 0
                                            for (y in ceil(line.lineTop).toInt() until floor(line.lineBottom).toInt())
                                                for (x in ceil(icon.start).toInt() until floor(icon.end).toInt()) {
                                                    assertFalse("Padding must not paint the image slot: $label", colored(x, y))
                                                    if (bitmap.getPixel(x, y) == Color.BLUE) bluePixels++
                                                }
                                            assertTrue("The actual image pixels remain visible: $label", bluePixels > 20)
                                        }
                                    }
                                    if (page.index == 0) File(context.getExternalFilesDir("ui-regression"),
                                        "highlight-horizontal-$mode-$justify-$styleIndex-${gap.toInt()}.png").outputStream().use {
                                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                                    }
                                } finally { bitmap.recycle(); page.recycleRecorders() }
                            }
                            assertTrue("Short run and actual image neighbors were checked: $label", checkedShort)
                            assertTrue("Wrapped run was checked: $label", checkedWrap)
                            assertTrue("Native review neighbor was checked: $label", checkedReview)
                        }
                        assertTrue("Large margin adds real blank space: $mode $justify $styleIndex", measuredGaps.last() > measuredGaps.first() + 2f)
                        if (measuredCurves.isNotEmpty()) {
                            measuredCurves.forEach { assertEquals("Margin must not retune curvature: $mode $justify",
                                measuredCurves.first().toFloat(), it.toFloat(), 1.5f) }
                            fixedMarginCurves += measuredCurves.last()
                        }
                    }
                    assertTrue("Fixed margin still permits visibly different curvatures: $mode $justify",
                        fixedMarginCurves[1] > fixedMarginCurves[0] + 2)
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ReadBookConfig.useZhLayout = savedZh
                AppConfig.adaptSpecialStyle = savedAdapt
                AppConfig.optimizeRender = savedOptimize
                context.putPrefBoolean(PreferKey.hangingPunctuation, savedHanging)
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                ChapterProvider.clearReviewProviders()
                ImageProvider.remove(cachedImage.absolutePath)
            }
            cachedImage.delete()
            image.delete()
        }
    }

    @Test
    fun highlightFontMetricsReflowWithoutChangingAnchorsAndFitTheRenderedLines() {
        launchReader()
        val savedZh = ReadBookConfig.useZhLayout
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        val font = listOf("/system/fonts/DroidSansMono.ttf", "/system/fonts/NotoSerif-Regular.ttf")
            .first { File(it).isFile }
        fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
            withTimeout(30_000) { for (ignored in chapter.layoutChannel) Unit; while (!chapter.isCompleted) yield() }
            chapter
        }
        fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(chapter.pages.flatMap { it.lines }
            .map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.titleMode = 2
                ReadBookConfig.paragraphIndent = ""
                ReadBookConfig.textSize = 20
                context.putPrefBoolean(PreferKey.textFullJustify, false)
                AppConfig.adaptSpecialStyle = true
                ChapterProvider.upStyle()
                for (mode in listOf("static", "zh", "html")) for (justify in listOf(false, true)) {
                    context.putPrefBoolean(PreferKey.textFullJustify, justify)
                    ReadBookConfig.useZhLayout = mode == "zh"
                    val scope = CoroutineScope(Dispatchers.Default)
                    val fixture = BookChapter(bookUrl = book!!.bookUrl, url = "highlight-font-$mode", index = 10004)
                    val text = "字号 abc　👩‍💻 字距与换行。".repeat(8)
                    val content = if (mode == "html") "<usehtml><p>$text</p></usehtml>" else text
                    val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!, fixture,
                        "Metrics", BookContent(false, listOf(content), null), fixture.index + 1, saveChapterData = false))
                    val original = canonical(base)
                    assertEquals("Base layout must keep each ZWJ emoji in one column: $mode", 8,
                        base.pages.flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<TextBaseColumn>()
                            .count { it.charData == "👩‍💻" })
                    val legacy = HighlightStyle(fontPath = font)
                    assertTrue(HighlightSpacing.resolve(base,
                        listOf(HighlightMatcher.Range(0, original.length, legacy))).isEmpty)
                    for ((size, gap) in listOf(12f to -0.1f, 48f to null, 36f to 0.3f)) {
                        val style = legacy.copy(fontSize = size, letterSpacing = gap, textColor = Color.BLACK)
                        val spacing = HighlightSpacing.resolve(base,
                            listOf(HighlightMatcher.Range(0, original.length, style)))
                        assertTrue(spacing.hasTextMetrics)
                        val chapter = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                        val label = "$mode justify=$justify size=$size gap=$gap"
                        assertEquals(label, original, canonical(chapter))
                        assertEquals("Metric layout must preserve complete glyph clusters: $label", 8,
                            chapter.pages.flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<TextBaseColumn>()
                                .count { it.charData == "👩‍💻" })
                        if (size > 20) {
                            assertTrue(label, chapter.pages.sumOf { it.lines.size } > base.pages.sumOf { it.lines.size })
                            assertTrue(label, chapter.pages.first().lines.first().height > base.pages.first().lines.first().height)
                        }
                        for (page in chapter.pages) {
                            val width = ChapterProvider.viewWidth
                            val height = ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt()
                            val view = ContentTextView(activity, null).apply { layout(0, 0, width, height); setContent(page) }
                            for (line in page.lines) for (column in line.columns.filterIsInstance<TextBaseColumn>()) {
                                column.highlightStyle = style
                                val paint = HighlightDraw.obtainTextPaint(line.textPaint, style, Color.BLACK, column.charData)
                                try {
                                    assertTrue("Glyph must fit above baseline: $label", line.lineBase + paint.fontMetrics.ascent >= line.lineTop - 1f)
                                    assertTrue("Glyph must fit below baseline: $label", line.lineBase + paint.fontMetrics.descent <= line.lineBottom + 1f)
                                    assertTrue("Advance must remain finite and preserve zero-width units: $label",
                                        (column.end - column.start).let { it.isFinite() && it >= 0f })
                                    if (column.charData == "👩‍💻") {
                                        val glyphHeight = ceil(line.height).toInt()
                                        val actual = Bitmap.createBitmap(width, glyphHeight, Bitmap.Config.ARGB_8888)
                                        val expected = Bitmap.createBitmap(width, glyphHeight, Bitmap.Config.ARGB_8888)
                                        try {
                                            column.draw(view, Canvas(actual))
                                            val offset = if (Build.VERSION.SDK_INT >= 35) paint.letterSpacing * paint.textSize * 0.5f else 0f
                                            Canvas(expected).drawText("👩‍💻", column.start + offset, line.lineBase - line.lineTop, paint)
                                            assertTrue("Rendered emoji must match one complete native glyph run: $label", actual.sameAs(expected))
                                        } finally { actual.recycle(); expected.recycle() }
                                    }
                                } finally { HighlightDraw.recycleTextPaint(paint) }
                            }
                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            try {
                                view.draw(Canvas(bitmap))
                                val pixels = IntArray(width * height)
                                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                                assertTrue("Actual glyphs must be visible: $label", pixels.count { Color.alpha(it) > 200 } > 50)
                                if (size == 48f && page.index == 0) File(context.getExternalFilesDir("ui-regression"),
                                    "highlight-font-metrics-$mode-$justify.png").outputStream().use {
                                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                                }
                            } finally { bitmap.recycle(); page.recycleRecorders() }
                        }
                    }
                    base.pages.forEach(TextPage::recycleRecorders)
                }
                val fallback = HighlightStyle(fontPath = "/missing/font.ttf", fontSize = 42f, letterSpacing = 0.2f)
                val paint = HighlightDraw.obtainTextPaint(ChapterProvider.contentPaint, fallback, Color.BLACK, "正文")
                try {
                    assertEquals(HighlightDraw.textSize(0f, fallback), paint.textSize, 0.01f)
                    assertEquals(0.2f, paint.letterSpacing, 0.001f)
                } finally { HighlightDraw.recycleTextPaint(paint) }
            }
        } finally {
            instrumentation.runOnMainSync {
                ReadBookConfig.useZhLayout = savedZh
                AppConfig.adaptSpecialStyle = savedAdapt
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                ChapterProvider.invalidateHighlightTypeface(font)
            }
        }
    }

    @Test
    fun highlightMetricsPreserveSpacingBreaksAndPunctuationOffsets() {
        launchReader()
        val savedZh = ReadBookConfig.useZhLayout
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        val savedCompression = ReadBookConfig.punctuationCompress.key
        fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
            withTimeout(30_000) { for (ignored in chapter.layoutChannel) Unit; while (!chapter.isCompleted) yield() }
            chapter
        }
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.titleMode = 2
                ReadBookConfig.paragraphIndent = ""
                ReadBookConfig.textSize = 20
                ReadBookConfig.letterSpacing = 0.1f
                context.putPrefBoolean(PreferKey.textFullJustify, false)
                AppConfig.adaptSpecialStyle = true
                ChapterProvider.upStyle()
                val scope = CoroutineScope(Dispatchers.Default)
                for (mode in listOf("static", "zh", "html")) {
                    ReadBookConfig.useZhLayout = mode == "zh"
                    fun layout(text: String): TextChapter {
                        val fixture = BookChapter(bookUrl = book!!.bookUrl, url = "metrics-contract-$mode", index = 10005)
                        val content = if (mode == "html") "<usehtml><p>$text</p></usehtml>" else text
                        return awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!, fixture,
                            "Metrics", BookContent(false, listOf(content), null), fixture.index + 1, saveChapterData = false))
                    }
                    val base = layout("甲".repeat(80))
                    val distances = mutableListOf<Float>()
                    val lineCounts = mutableListOf<Int>()
                    for (gap in listOf(-0.2f, 0f, 0.3f)) {
                        val style = HighlightStyle(fontSize = 20f, letterSpacing = gap, textColor = Color.BLACK)
                        val spacing = HighlightSpacing.resolve(base, listOf(HighlightMatcher.Range(0, 80, style)))
                        val chapter = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                        val page = chapter.pages.first()
                        val row = page.lines.first { it.columns.size >= 4 }
                        val columns = row.columns.filterIsInstance<TextBaseColumn>()
                        val paint = Paint(row.textPaint).apply { letterSpacing = 0f }
                        val expected = paint.measureText("甲") + gap * paint.textSize
                        val distance = columns[2].start - columns[1].start
                        assertEquals("Actual adjacent origins include letter spacing: $mode/$gap", expected, distance, 1.1f)
                        distances += distance
                        lineCounts += chapter.pages.sumOf { it.lines.size }
                        page.lines.forEach { it.columns.filterIsInstance<TextBaseColumn>().forEach { it.highlightStyle = style } }
                        val width = ChapterProvider.viewWidth
                        val height = ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt()
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        try {
                            ContentTextView(activity, null).apply { layout(0, 0, width, height); setContent(page) }.draw(Canvas(bitmap))
                            for (column in columns.take(4)) {
                                val left = floor(column.start).toInt().coerceIn(0, width - 1)
                                val right = ceil(column.end).toInt().coerceIn(left + 1, width)
                                val top = floor(row.lineTop).toInt().coerceIn(0, height - 1)
                                val bottom = ceil(row.lineBottom).toInt().coerceIn(top + 1, height)
                                assertTrue("Each spaced glyph must render: $mode/$gap", (left until right).any { x ->
                                    (top until bottom).any { y -> Color.alpha(bitmap.getPixel(x, y)) > 200 }
                                })
                            }
                        } finally { bitmap.recycle(); chapter.pages.forEach(TextPage::recycleRecorders) }
                    }
                    assertTrue("Spacing must change separation, not just shift all glyphs: $mode", distances.zipWithNext().all { it.first < it.second })
                    assertTrue("Positive spacing must wrap sooner: $mode", lineCounts.last() > lineCounts.first())
                    val inherited = HighlightSpacing.resolve(base, listOf(HighlightMatcher.Range(0, 80, HighlightStyle(fontSize = 20f))))
                    val inheritedChapter = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, inherited)))
                    val inheritedColumns = inheritedChapter.pages.first().lines.first().columns
                    val paint = Paint(ChapterProvider.contentPaint).apply { letterSpacing = 0f }
                    assertEquals("Size-only override retains body spacing: $mode", paint.measureText("甲") + paint.textSize * 0.1f,
                        inheritedColumns[2].start - inheritedColumns[1].start, 1.1f)

                    for (text in listOf("hello hello hello ".repeat(12), "甲乙（丙丁）戊己".repeat(12))) {
                        val semanticBase = layout(text)
                        val spacing = HighlightSpacing.resolve(semanticBase,
                            listOf(HighlightMatcher.Range(0, text.length, HighlightStyle(fontSize = 20f))))
                        val spanned = spacing.withSpans(text, 0) as Spanned
                        assertTrue("Metric-only styling must preserve semantic characters", spanned.getSpans(0,
                            spanned.length, android.text.style.ReplacementSpan::class.java).isEmpty())
                        val result = awaitLayout(checkNotNull(semanticBase.layoutWithHighlightSpacing(scope, spacing)))
                        assertEquals("Equal metrics retain word and punctuation breaks: $mode", semanticBase.pages.flatMap { it.lines }.map { it.text },
                            result.pages.flatMap { it.lines }.map { it.text })
                        result.pages.forEach(TextPage::recycleRecorders)
                        semanticBase.pages.forEach(TextPage::recycleRecorders)
                    }
                    if (mode != "html") for (compression in listOf("all", "adjacentLineEnd")) {
                        context.putPrefString(PreferKey.punctuationCompress, compression)
                        ChapterProvider.upStyle()
                        val text = "甲（乙）丙".repeat(30)
                        val punctuationBase = layout(text)
                        val ranges = text.indices.filter { text[it] == '（' || text[it] == '）' }.map {
                            HighlightMatcher.Range(it, it + 1, HighlightStyle(fontSize = 5f))
                        }
                        val spacing = HighlightSpacing.resolve(punctuationBase, ranges)
                        val result = awaitLayout(checkNotNull(punctuationBase.layoutWithHighlightSpacing(scope, spacing)))
                        val punctuation = result.pages.flatMap { it.lines }.flatMap { it.columns }.filterIsInstance<TextColumn>()
                            .filter { it.charData == "（" || it.charData == "）" }
                        assertTrue(punctuation.isNotEmpty())
                        punctuation.forEach {
                            assertEquals("Overridden punctuation must not inherit body trim: $mode/$compression", 0f, it.drawOffset, 0f)
                            assertTrue(it.end > it.start)
                        }
                        result.pages.forEach(TextPage::recycleRecorders)
                        punctuationBase.pages.forEach(TextPage::recycleRecorders)
                    }
                    context.putPrefString(PreferKey.punctuationCompress, "none")
                    ChapterProvider.upStyle()
                    inheritedChapter.pages.forEach(TextPage::recycleRecorders)
                    base.pages.forEach(TextPage::recycleRecorders)
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ReadBookConfig.useZhLayout = savedZh
                AppConfig.adaptSpecialStyle = savedAdapt
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                context.putPrefString(PreferKey.punctuationCompress, savedCompression)
            }
        }
    }

    @Test
    fun wrappedFillOnlyCapsKeepVisibleEndsWithZeroPageMargins() {
        launchReader()
        val savedOptimize = AppConfig.optimizeRender
        val savedZhLayout = ReadBookConfig.useZhLayout
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        val savedColor = ReadBookConfig.textColor
        try {
            scenario!!.onActivity { activity ->
                ReadBookConfig.titleMode = 2
                ReadBookConfig.paragraphIndent = ""
                ReadBookConfig.paddingLeft = 0
                ReadBookConfig.paddingRight = 0
                ReadBookConfig.textSize = 32
                context.putPrefBoolean(PreferKey.textFullJustify, true)
                AppConfig.adaptSpecialStyle = true
                ChapterProvider.clearReviewProviders()
                ChapterProvider.upStyle()
                val text = "顶上多恐怖吗".repeat(6)
                val chapter = BookChapter(bookUrl = book!!.bookUrl, url = "capsule-page-edges", index = 10002)
                fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(chapter.pages
                    .flatMap { it.lines }.map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
                fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
                    withTimeout(30_000) {
                        for (ignored in chapter.layoutChannel) Unit
                        while (!chapter.isCompleted) yield()
                    }
                    chapter
                }
                for (mode in listOf("static", "zh", "html")) for (optimized in listOf(false, true)) {
                    ReadBookConfig.useZhLayout = mode == "zh"
                    AppConfig.optimizeRender = optimized
                    val scope = CoroutineScope(Dispatchers.Default)
                    val content = if (mode == "html") "<usehtml><p>$text</p></usehtml>" else text
                    val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!, chapter,
                        "Edges", BookContent(false, listOf(content), null), chapter.index + 1, saveChapterData = false))
                    val fill = Color.rgb(32, 144, 80)
                    val style = HighlightStyle(fill = fill, fillShape = HighlightStyle.FillShape.PILL)
                    val spacing = HighlightSpacing.resolve(base, listOf(HighlightMatcher.Range(0, canonical(base).length, style)))
                    assertTrue("Pure text has no image/review token insets", spacing.columns.isEmpty())
                    assertFalse("Paragraph margins alone still require a layout", spacing.isEmpty)
                    val spaced = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                    assertEquals(canonical(base), canonical(spaced))
                    val caseLabel = "mode=$mode optimized=$optimized"
                    assertTrue("Fixture must soft-wrap: $caseLabel", spaced.pages.sumOf { it.lines.size } > 1)
                    for (page in spaced.pages) {
                        val width = ChapterProvider.viewWidth
                        val height = ceil(maxOf(page.height, page.renderHeight.toFloat())).toInt()
                        val view = ContentTextView(activity, null).apply {
                            layout(0, 0, width, height)
                            setContent(page)
                        }
                        val columns = page.lines.flatMap { it.columns }.filterIsInstance<TextBaseColumn>()
                        val positions = columns.map { it.start to it.end }
                        fun render(color: Int, fill: Int): Bitmap {
                            ReadBookConfig.durConfig.setCurTextColor(color)
                            columns.forEach { it.highlightStyle = style.copy(fill = fill) }
                            page.lines.forEach { line ->
                                line.invalidate()
                                assertEquals("Keep actual whole-line drawing when supported: $caseLabel",
                                    optimized && mode != "html", line.checkFastDraw())
                            }
                            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                .also { view.draw(Canvas(it)) }
                        }
                        val glyphs = render(Color.BLACK, 0)
                        val background = render(1, fill)
                        val result = render(Color.BLACK, fill)
                        try {
                            File(context.getExternalFilesDir("ui-regression"),
                                "highlight-wrapped-zero-margin-$mode-$optimized-${page.index}.png").outputStream().use {
                                assertTrue(result.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                            var ink = 0
                            for (y in 0 until height) for (x in 0 until width) {
                                if (Color.alpha(glyphs.getPixel(x, y)) < 240) continue
                                ink++
                                assertTrue("Reflowed glyph must stay inside the border: $caseLabel ($x,$y)",
                                    Color.alpha(background.getPixel(x, y)) in 70..110)
                            }
                            assertTrue(ink > 50)
                            for (line in page.lines) {
                                val band = HighlightGeometry.fillBand(line.lineBase - line.lineTop,
                                    line.textPaint.textSize, line.height, HighlightStyle.FillShape.PILL, 1f.dpToPx())
                                val middle = (line.lineTop + (band.top + band.bottom) / 2f).toInt()
                                val shoulder = (line.lineTop + band.top + (band.bottom - band.top) * 0.08f).toInt()
                                fun edges(y: Int): Pair<Int, Int> {
                                    fun filled(x: Int) = Color.alpha(background.getPixel(x, y)) > 30
                                    return (0 until width).first(::filled) to (0 until width).last(::filled)
                                }
                                val mid = edges(middle)
                                val top = edges(shoulder)
                                assertTrue("Left wrap cap must remain visible: $caseLabel mid=$mid top=$top", top.first - mid.first >= 2)
                                assertTrue("Right wrap cap must remain visible: $caseLabel mid=$mid top=$top", mid.second - top.second >= 2)
                                assertTrue("Both end caps must fit the page: $caseLabel", mid.first > 0 && mid.second < width - 1)
                            }
                            assertEquals(positions, columns.map { it.start to it.end })
                        } finally {
                            listOf(glyphs, background, result).forEach(Bitmap::recycle)
                            page.recycleRecorders()
                        }
                    }
                    base.pages.forEach(TextPage::recycleRecorders)
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                AppConfig.optimizeRender = savedOptimize
                ReadBookConfig.useZhLayout = savedZhLayout
                AppConfig.adaptSpecialStyle = savedAdapt
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                ReadBookConfig.durConfig.setCurTextColor(savedColor)
            }
        }
    }

    @Test
    fun reviewSummaryRebindsPagesOnlyOnColumnChangesAndPreservesTheSpokenPosition() {
        launchReader()
        val applySummary = ReadBookActivity::class.java.getDeclaredMethod(
            "applyReviewSummary", String::class.java, Int::class.javaPrimitiveType,
            ReviewRuleParser.SummaryResult::class.java
        ).apply { isAccessible = true }
        val beginLoad = ReadBookActivity::class.java.getDeclaredMethod(
            "beginReviewSummaryLoad", String::class.java
        ).apply { isAccessible = true }
        val appliedKey = ReadBookActivity::class.java.getDeclaredField("reviewSummaryAppliedKey")
            .apply { isAccessible = true }
        scenario!!.onActivity { activity ->
            val reader = activity.findViewById<ReadView>(R.id.read_view)
            val page = reader.curPage.textPage
            val title = page.lines.first { it.isReviewTitle && it.isParagraphEnd }
            val last = page.textChapter.pages.flatMap { it.lines }.last { !it.isTitle && it.isParagraphEnd }
            val lastId = last.paragraphNum - last.reviewTitleOffset
            val spoken = page.lines.first { it.charSize > 1 }
            val position = spoken.chapterPosition + 1
            val savedPosition = ReadBook.durChapterPos
            assertFalse(reader.isScroll)
            assertTrue(last.textPage !== page)

            fun apply(key: String, titleCount: Int, lastCount: Int, redraw: Boolean) {
                // A full horizontal upContent rebinds the adjacent views synchronously.
                val marker = TextPage()
                reader.prevPage.setContent(marker)
                val counts = mapOf(-1 to titleCount, lastId to lastCount).filterValues { it > 0 }
                applySummary.invoke(activity, key, page.chapterIndex,
                    ReviewRuleParser.SummaryResult(counts, mapOf(-1 to key)))
                assertEquals("Page rebind for $key", redraw, reader.prevPage.textPage !== marker)
                assertEquals(titleCount, (title.columns.last() as? ReviewColumn)?.count ?: 0)
                assertEquals(lastCount, (last.columns.last() as? ReviewColumn)?.count ?: 0)
                assertEquals(key, ChapterProvider.getReviewKeyById(-1, page.chapterIndex))
                assertEquals(key, appliedKey.get(activity))
                assertEquals(position, ReadBook.durChapterPos)
                assertTrue(reader.curPage.textPage === page && spoken.isReadAloud)
            }

            try {
                ReadBook.durChapterPos = position
                page.upPageAloudSpan(spoken.pagePosition + 1)
                apply("initial", 3, 1, redraw = true)
                apply("new detail key", 3, 1, redraw = false)
                apply("last page changed", 3, 2, redraw = true)
                apply("removed", 0, 0, redraw = true)
                apply("restored", 4, 0, redraw = true)
                beginLoad.invoke(activity, "superseded")
                assertTrue(title.columns.none { it is ReviewColumn })
                beginLoad.invoke(activity, "empty")
                apply("empty", 0, 0, redraw = true)
                apply("empty again", 0, 0, redraw = false)
            } finally {
                page.removePageAloudSpan()
                ReadBook.durChapterPos = savedPosition
                ChapterProvider.clearReviewProviders()
            }
        }
    }

    @Test
    fun cachedReviewReturnsWhileAnotherChapterSummaryIsStillLoading() {
        launchReader()
        val originalSource = ReadBook.bookSource
        val originalPosition = ReadBook.durChapterPos
        val firstRequests = AtomicInteger()
        val secondRequested = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val item = if (session.uri == "/slow") {
                    secondRequested.countDown()
                    check(releaseSecond.await(20, TimeUnit.SECONDS))
                    """{"index":1,"data":"other","count":9}"""
                } else {
                    firstRequests.incrementAndGet()
                    """{"index":1,"data":"0","count":7}"""
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", """{"items":[$item]}""")
            }
        }
        // Keep the first page laid out and switch the chapter used by the reader's summary loader.
        appDb.bookChapterDao.insert(
            BookChapter(bookUrl = checkNotNull(book).bookUrl, index = 1, url = "slow", title = "Chapter 2")
        )
        val loading = ReadBookActivity::class.java.getDeclaredField("reviewSummaryLoadingKey")
            .apply { isAccessible = true }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.listeningPort}"
            val source = BookSource(
                bookSourceUrl = base,
                bookSourceName = "段评切章",
                ruleReview = ReviewRule(
                    enabled = true,
                    reviewSummaryUrl = "$base/{{baseUrl}}",
                    summaryListRule = "@js:JSON.parse(src).items",
                    summaryParagraphIndexRule = "index",
                    summaryParagraphDataRule = "data",
                    summaryCountRule = "count",
                ),
            )
            scenario!!.onActivity { reader ->
                ReadBook.bookSource = source
                reader.contentLoadFinish()
            }
            awaitReader { ChapterProvider.getReviewKeyById(1, 0) == "0" }
            lateinit var line: TextLine
            scenario!!.onActivity { reader ->
                line = reader.findViewById<ReadView>(R.id.read_view).curPage.textPage.lines
                    .first { !it.isTitle && it.isParagraphEnd }
                assertEquals(7, (line.columns.last() as? ReviewColumn)?.count)
                ReadBook.durChapterPos = line.chapterPosition + 1
                ReadBook.durChapterIndex = 1
                reader.contentLoadFinish()
            }
            assertTrue("Second chapter request", secondRequested.await(10, TimeUnit.SECONDS))
            scenario!!.onActivity { reader ->
                assertTrue(line.columns.none { it is ReviewColumn })
                ReadBook.durChapterIndex = 0
                reader.contentLoadFinish()
                // Returning to the cached chapter must restore its columns before the slow response.
                assertEquals(7, (line.columns.last() as? ReviewColumn)?.count)
                assertEquals("0", ChapterProvider.getReviewKeyById(1, 0))
            }
            releaseSecond.countDown()
            awaitReader { loading.get(it) == null }
            scenario!!.onActivity { reader ->
                assertTrue(line.textPage === reader.findViewById<ReadView>(R.id.read_view).curPage.textPage)
                assertEquals(1, firstRequests.get())
                assertEquals(7, (line.columns.last() as? ReviewColumn)?.count)
                assertEquals("0", ChapterProvider.getReviewKeyById(1, 0))
                assertEquals(line.chapterPosition + 1, ReadBook.durChapterPos)
            }
            screenshot("review-summary-returned")
        } finally {
            releaseSecond.countDown()
            instrumentation.runOnMainSync {
                ReadBook.durChapterIndex = 0
                ReadBook.durChapterPos = originalPosition
                ReadBook.bookSource = originalSource
                ChapterProvider.clearReviewProviders()
            }
            server.stop()
        }
    }

    @Test
    fun capsuleControllerRestoresItsBaselineAndRejectsQueuedWorkAfterBookSwitch() {
        launchReader()
        awaitReader { ReadBook.curTextChapter?.highlightRuleMatchesJob?.isActive != true }
        val originalBook = checkNotNull(ReadBook.book)
        val baseline = checkNotNull(ReadBook.curTextChapter)
        val callback = ReadBook.callBack
        val originalPosition = ReadBook.durChapterPos
        val line = baseline.pages.flatMap { it.lines }.first { !it.isTitle && it.isParagraphEnd }
        val end = line.chapterPosition + line.charSize
        val range = HighlightMatcher.Range(end - 2, end,
            HighlightStyle(fill = Color.GREEN, fillShape = HighlightStyle.FillShape.PILL))
        fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(chapter.pages
            .flatMap { it.lines }.map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
        val originalText = canonical(baseline)
        var job: kotlinx.coroutines.Job? = null
        fun awaitJob() = runBlocking { withTimeout(30_000) { checkNotNull(job).join() } }
        try {
            scenario!!.onActivity {
                // Exercise the real controller without a view requesting different styles meanwhile.
                ReadBook.callBack = null
                ChapterProvider.setReviewProviders({ index, _ ->
                    if (index == baseline.chapter.index) 88 else 0
                }, null, baseline.chapter.index)
                ReadBook.durChapterPos = end - 2
                assertFalse(ReadBook.upHighlightSpacing(baseline, listOf(range)))
                job = baseline.highlightSpacingJob
            }
            awaitJob()
            scenario!!.onActivity {
                val spaced = checkNotNull(ReadBook.curTextChapter)
                assertTrue("The controller must publish a new measured chapter", spaced !== baseline)
                assertTrue(spaced.isCompleted && spaced.highlightSpacing.columns.isNotEmpty())
                assertEquals(originalText, canonical(spaced))
                assertEquals("Reflow must preserve the latest character anchor", end - 2, ReadBook.durChapterPos)
                assertFalse(ReadBook.upHighlightSpacing(spaced, emptyList()))
                job = spaced.highlightSpacingJob
            }
            awaitJob()
            val otherBook = originalBook.copy(bookUrl = "${originalBook.bookUrl}-switched")
            val otherChapter = baseline.copy(chapter = baseline.chapter.copy(bookUrl = otherBook.bookUrl))
            scenario!!.onActivity {
                assertTrue("Removing the style must restore the retained baseline", ReadBook.curTextChapter === baseline)
                assertFalse(ReadBook.upHighlightSpacing(baseline, listOf(range)))
                job = baseline.highlightSpacingJob
                // Switch in the same Main turn, before the queued worker can publish anything.
                ReadBook.book = otherBook
                ReadBook.curTextChapter = otherChapter
                ReadBook.durChapterPos = 7
            }
            awaitJob()
            scenario!!.onActivity {
                assertTrue("Old-book work must not replace the new book", ReadBook.book === otherBook)
                assertTrue("Old-book work must not replace its chapter", ReadBook.curTextChapter === otherChapter)
                assertEquals(7, ReadBook.durChapterPos)
                assertEquals(null, baseline.highlightSpacingJob)
            }
        } finally {
            instrumentation.runOnMainSync {
                job?.cancel()
                ReadBook.book = originalBook
                ReadBook.curTextChapter = baseline
                ReadBook.durChapterPos = originalPosition
                ReadBook.callBack = callback
                ChapterProvider.clearReviewProviders()
            }
        }
    }

    @Test
    fun capsuleSpacingWrapsAndRepaginatesWithoutChangingTextOrAccumulatingInsets() {
        launchReader()
        val src = "https://fixture.invalid/issue1255-wrapping.svg"
        val imageSrc = """$src,{"style":"text"}"""
        val imageFile = BookHelp.getImage(book!!, imageSrc)
        imageFile.parentFile!!.mkdirs()
        imageFile.writeText(instrumentation.context.assets.open("issue1255-transparent-cat.svg")
            .bufferedReader().use { it.readText() })
        val savedZhLayout = ReadBookConfig.useZhLayout
        val savedAdapt = AppConfig.adaptSpecialStyle
        val savedJustify = ReadBookConfig.textFullJustify
        try {
            scenario!!.onActivity {
                ReadBookConfig.titleMode = 2
                ReadBookConfig.paragraphIndent = ""
                ReadBookConfig.textSize = 20
                ReadBookConfig.reviewIconScale = 100
                AppConfig.adaptSpecialStyle = true
                ChapterProvider.upStyle()
                val chapter = BookChapter(bookUrl = book!!.bookUrl, url = "spacing-wrap", index = 10001)
                ChapterProvider.setReviewProviders({ index, _ ->
                    if (index == chapter.index) 88 else 0
                }, null, chapter.index)
                val paint = ChapterProvider.contentPaint
                val image = """<img src="$imageSrc">"""
                // Leave less than one glyph of spare width before reserving the capsule and review slot.
                val count = ((ChapterProvider.visibleWidth - paint.measureText("顶上") -
                    paint.measureText(ChapterProvider.srcReplaceStr)) / paint.measureText("前")).toInt() - 1
                assertTrue(count > 1)
                val paragraph = "前".repeat(count) + image + "顶上"
                fun canonical(chapter: TextChapter) = HighlightTextBuilder.build(chapter.pages
                    .flatMap { it.lines }.map { HighlightTextBuilder.LineInput(it.text, it.isParagraphEnd) })
                fun awaitLayout(chapter: TextChapter): TextChapter = runBlocking {
                    withTimeout(30_000) {
                        for (ignored in chapter.layoutChannel) Unit
                        while (!chapter.isCompleted) yield()
                    }
                    chapter
                }
                for (zhLayout in listOf(false, true)) for (justify in listOf(false, true)) {
                    ReadBookConfig.useZhLayout = zhLayout
                    context.putPrefBoolean(PreferKey.textFullJustify, justify)
                    val scope = CoroutineScope(Dispatchers.Default)
                    val base = awaitLayout(ChapterProvider.getTextChapterAsync(scope, book!!,
                        chapter, "Spacing", BookContent(false, List(90) { paragraph }, null),
                        chapter.index + 1, saveChapterData = false))
                    assertEquals("Every paragraph must contain its actual inline image", 90,
                        base.pages.flatMap { it.lines }.sumOf { line -> line.columns.count { it is ImageColumn } })
                    val originalText = canonical(base)
                    val style = HighlightStyle(fill = Color.GREEN,
                        fillShape = HighlightStyle.FillShape.PILL, pillPaddingScale = 2f)
                    val ranges = Regex("顶上").findAll(originalText).map {
                        HighlightMatcher.Range(it.range.first, it.range.last + 1, style)
                    }.toList()
                    val spacing = HighlightSpacing.resolve(base, ranges)
                    val spaced = awaitLayout(checkNotNull(base.layoutWithHighlightSpacing(scope, spacing)))
                    val repeated = awaitLayout(checkNotNull(spaced.layoutWithHighlightSpacing(scope, spacing)))
                    val restored = awaitLayout(checkNotNull(spaced.layoutWithHighlightSpacing(scope, HighlightSpacing())))
                    val caseLabel = "zh=$zhLayout justify=$justify"
                    assertEquals("Canonical text must survive wrapping: $caseLabel", originalText, canonical(spaced))
                    assertEquals("Canonical text must survive removing the style: $caseLabel", originalText, canonical(restored))
                    assertTrue("Extra measured advance must wrap lines: $caseLabel",
                        spaced.pages.sumOf { it.lines.size } > base.pages.sumOf { it.lines.size })
                    assertTrue("Wrapped lines must repaginate: $caseLabel", spaced.pageSize > base.pageSize)
                    fun geometry(chapter: TextChapter) = chapter.pages.flatMap { it.lines }.map { line ->
                        line.chapterPosition to line.columns.map { it.start to it.end }
                    }
                    assertEquals("Repeated layout must not add space again: $caseLabel", geometry(spaced), geometry(repeated))
                    assertEquals("Removing capsule styling must restore original layout: $caseLabel", geometry(base), geometry(restored))
                    val anchor = ranges[40].start
                    val anchoredPage = checkNotNull(spaced.getPageByReadPos(anchor))
                    assertTrue("Saved character position must select the same paragraph: $caseLabel",
                        anchoredPage.lines.any { anchor in it.chapterIndices })
                    assertEquals("Matched text must remain unchanged: $caseLabel", "顶上", canonical(spaced).substring(anchor, anchor + 2))
                    spaced.pages.flatMap { it.lines }.forEach { line ->
                        assertTrue("Wrapped text and native icons must fit the page: $caseLabel",
                            line.columns.last().end <= ChapterProvider.viewWidth - ChapterProvider.paddingRight + 1f)
                        line.columns.filter { it is ImageColumn || it is ReviewColumn }.forEach { column ->
                            assertTrue(column.isTouch((column.start + column.end) / 2f))
                        }
                    }
                    listOf(base, spaced, repeated, restored).forEach { it.pages.forEach(TextPage::recycleRecorders) }
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ReadBookConfig.useZhLayout = savedZhLayout
                AppConfig.adaptSpecialStyle = savedAdapt
                context.putPrefBoolean(PreferKey.textFullJustify, savedJustify)
                ChapterProvider.clearReviewProviders()
                ImageProvider.remove(imageFile.absolutePath)
            }
            imageFile.delete()
        }
    }

    @Test
    fun savedStylesSharedLayoutAndZipImportKeepSeparateWeights() {
        ReadBookConfig.configList[0].apply { titleBold = 0; textBold = 1 }
        ReadBookConfig.configList[1].apply { titleBold = 2; textBold = 0 }
        ReadBookConfig.shareConfig.apply { titleBold = 1; textBold = 2 }
        ReadBookConfig.saveNow()
        ReadBookConfig.configList[0].titleBold = -1
        ReadBookConfig.shareConfig.titleBold = -1
        ReadBookConfig.initConfigs()
        ReadBookConfig.initShareConfig()
        assertEquals(0, ReadBookConfig.titleBold)
        assertEquals(1, ReadBookConfig.textBold)
        ReadBookConfig.readStyleSelect = 1
        assertEquals(2, ReadBookConfig.titleBold)
        ReadBookConfig.shareLayout = true
        val sharedExport = ReadBookConfig.getExportConfig()
        assertEquals(1, sharedExport.titleBold)
        assertEquals(2, sharedExport.textBold)
        val bytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry(ReadBookConfig.configFileName))
                zip.write(GSON.toJson(sharedExport).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
        val imported = ReadBookConfig.import(bytes)
        assertEquals(1, imported.titleBold)
        assertEquals(2, imported.textBold)
        ReadBookConfig.durConfig = imported
        ReadBookConfig.saveNow()
        ReadBookConfig.initConfigs()
        ReadBookConfig.initShareConfig()
        assertEquals(1, ReadBookConfig.titleBold)
        ReadBookConfig.shareLayout = false
        assertEquals(1, ReadBookConfig.titleBold)
        ReadBookConfig.readStyleSelect = 0
        assertEquals(0, ReadBookConfig.titleBold)
    }

    @Test
    fun numberedBatteryCanBeChosenRenderedUpdatedAndRestored() {
        ReadTipConfig.headerMode = 1
        ReadTipConfig.tipHeaderLeftTemplate = ""
        ReadTipConfig.tipHeaderMiddleTemplate = ReaderInfoTemplate.BATTERY_ICON
        ReadTipConfig.tipHeaderRightTemplate = ReaderInfoTemplate.BATTERY
        launchReader()
        scenario!!.onActivity { ReadStyleDialog().showNow(it.supportFragmentManager, "battery-style") }
        onView(withId(R.id.tv_tip)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.ll_header_left)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.edit_template)).inRoot(isDialog()).perform(replaceText(""), closeSoftKeyboard())
        onView(withText(ReaderInfoTemplate.BATTERY_NUMBER_ICON)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.edit_template)).inRoot(isDialog())
            .check(matches(withText(ReaderInfoTemplate.BATTERY_NUMBER_ICON)))
        screenshot("battery-number-template-choice")
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        dismissSettings()
        awaitReader { it.bottomDialog == 0 && ReadTipConfig.tipHeaderLeftTemplate == ReaderInfoTemplate.BATTERY_NUMBER_ICON }
        scenario!!.onActivity { activity ->
            val readView = activity.findViewById<ReadView>(R.id.read_view)
            val imageDir = context.getExternalFilesDir("ui-regression")
            // Check the legacy icon on real Android Paint, independent of helper signatures.
            val ordinarySpan = BatteryLevelSpan(50)
            val legacyPaint = Paint().apply { textSize = 20f }
            val defaultWidth = ordinarySpan.getSize(legacyPaint, "", 0, 0, null)
            legacyPaint.typeface = Typeface.MONOSPACE
            assertEquals(defaultWidth, ordinarySpan.getSize(legacyPaint, "", 0, 0, null))
            legacyPaint.textSize = 40f
            assertTrue(ordinarySpan.getSize(legacyPaint, "", 0, 0, null) > defaultWidth)
            val widths = mutableListOf<Int>()
            var previous: IntArray? = null
            for (level in listOf(0, 7, 85, 100)) {
                readView.upBattery(level)
                val view = readView.curPage.findViewById<TextView>(R.id.tv_header_left)
                val text = view.text as Spanned
                val span = text.getSpans(0, text.length, BatteryLevelSpan::class.java).single()
                assertEquals(BatteryLevelSpan(level, true), span)
                assertEquals("$level%", text.getSpans(0, text.length, TtsSpan::class.java)
                    .single().args.getString(TtsSpan.ARG_TEXT))
                val ordinary = readView.curPage.findViewById<TextView>(R.id.tv_header_middle).text as Spanned
                assertEquals(BatteryLevelSpan(level), ordinary.getSpans(0, ordinary.length, BatteryLevelSpan::class.java).single())
                assertEquals("$level%", readView.curPage.findViewById<TextView>(R.id.tv_header_right).text.toString())
                val paint = Paint(view.paint).apply { color = Color.BLACK }
                val fm = Paint.FontMetricsInt()
                val width = span.getSize(paint, text, 0, text.length, fm)
                widths.add(width)
                val bitmap = Bitmap.createBitmap(width + 4, fm.bottom - fm.top + 4, Bitmap.Config.ARGB_8888)
                val pixels = IntArray(bitmap.width * bitmap.height)
                try {
                    span.draw(Canvas(bitmap), text, 0, text.length, 2f, 0, 2 - fm.top, bitmap.height, paint)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    assertTrue("Even zero battery must draw its outline and readable number", pixels.count { Color.alpha(it) > 100 } > 8)
                    previous?.let { assertFalse("Live battery values must change actual pixels", it.contentEquals(pixels)) }
                    File(imageDir, "battery-number-$level.png").outputStream().use {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
                previous = pixels
            }
            assertEquals("Changing digit count must not move neighbouring reader information", 1, widths.distinct().size)
        }
        screenshot("battery-number-reader")
        ReadBookConfig.saveNow()
        scenario!!.recreate()
        awaitReader { !it.findViewById<ReadView>(R.id.read_view).curPage.textPage.isMsgPage }
        assertEquals(ReaderInfoTemplate.BATTERY_NUMBER_ICON, ReadTipConfig.tipHeaderLeftTemplate)
        scenario!!.onActivity {
            it.findViewById<ReadView>(R.id.read_view).upBattery(85)
            val text = it.findViewById<ReadView>(R.id.read_view).curPage.findViewById<TextView>(R.id.tv_header_left).text as Spanned
            assertEquals(BatteryLevelSpan(85, true), text.getSpans(0, text.length, BatteryLevelSpan::class.java).single())
        }
        screenshot("battery-number-reader-restored")
    }

    @Test
    fun reviewDialogResolvesParentIdsAcrossReplyPages() {
        val source = BookSource(
            bookSourceUrl = "https://review-pages.invalid",
            bookSourceName = "段评回复分页",
            mainJs = """
                function getReviewSummary() { return []; }
                function getReviewDetail() {
                    return { items: [{ id: "root", name: "作者", content: { text: "主评", replyCount: 4 } }] };
                }
                function getReviewReplies(chapter, book, paraIndex, paraData, reviewId, page) {
                    if (page == 1) return { items: [
                        { name: "小舟", content: { text: "同意", replyToId: "b" } },
                        { id: "a", name: "甲", content: "第一条" }
                    ] };
                    return { items: [
                        { name: "小舟", content: { text: "同意", replyToId: "a" } },
                        { id: "b", name: "乙", content: "第二条" }
                    ] };
                }
            """.trimIndent(),
        )
        launchReader()
        awaitReader { it.hasWindowFocus() }
        try {
            lateinit var list: RecyclerView
            scenario!!.onActivity { reader ->
                ReadBook.bookSource = source
                reader.onReviewClick(paragraphNum = 1, count = 5, chapterIndex = 0)
                val dialog = reader.supportFragmentManager.fragments.filterIsInstance<ReviewDetailDialog>().single()
                list = dialog.requireView().findViewById(R.id.recycler_view)
            }
            fun checkRow(position: Int, content: String, click: Boolean = false) {
                awaitReader {
                    val row = list.findViewHolderForAdapterPosition(position)?.itemView
                    if (row == null) {
                        if ((list.adapter?.itemCount ?: 0) > position) list.scrollToPosition(position)
                        return@awaitReader false
                    }
                    row.isShown && ItemReviewCommentBinding.bind(row).tvContent.text.toString() == content
                }
                if (click) scenario!!.onActivity {
                    assertTrue(checkNotNull(list.findViewHolderForAdapterPosition(position)).itemView.performClick())
                }
            }
            checkRow(1, context.getString(R.string.review_more_replies, 4), click = true)
            checkRow(1, "同意")
            checkRow(3, context.getString(R.string.review_more_replies, 2), click = true)
            checkRow(1, "第一条")
            checkRow(2, "回复 甲：同意")
            checkRow(3, "第二条")
            checkRow(4, "回复 乙：同意")
            scenario!!.onActivity { assertEquals(5, list.adapter?.itemCount) }
            screenshot("review-dialog-reply-pages")
        } finally {
            instrumentation.runOnMainSync {
                if (ReadBook.bookSource === source) ReadBook.bookSource = null
            }
        }
    }

    @Test
    fun reviewDialogUsesDayThemeAndReaderBrightness() {
        checkReviewDialog("review-dialog-day", night = false, followPage = false, brightness = 0.36f)
    }

    @Test
    fun reviewDialogUsesNightThemeAndSystemBrightness() {
        checkReviewDialog("review-dialog-night", night = true, followPage = false,
            brightness = BRIGHTNESS_OVERRIDE_NONE)
    }

    @Test
    fun reviewDialogFollowsLightPageInNightMode() {
        checkReviewDialog("review-dialog-page", night = true, followPage = true, brightness = 0.12f)
    }

    private fun checkReviewDialog(name: String, night: Boolean, followPage: Boolean, brightness: Float) {
        val originalMode = context.getPrefString(PreferKey.themeMode)
        val originalDelegate = AppCompatDelegate.getDefaultNightMode()
        val preferences = context.defaultSharedPreferences
        val originalFollow = preferences.all[PreferKey.readBarStyleFollowPage] as? Boolean
        val pageColor = if (night && !followPage) "#172032" else "#D3E4C5"
        val pageText = if (night && !followPage) Color.WHITE else Color.rgb(31, 62, 41)
        val source = BookSource(
            bookSourceUrl = "https://review-dialog.invalid",
            bookSourceName = "段评配色",
            mainJs = """
                function getReviewSummary() { return []; }
                function getReviewDetail() {
                    return { items: [
                        { name: "山岚", badge: "作者", content: {
                            text: "这一段藏着上一章的线索。", time: "刚刚", likeCount: 12
                        }, replies: [{
                            name: "小舟", content: { replyToName: "山岚", text: "是那封信吗？" }
                        }] },
                        { name: "青禾", content: { text: "我也记得那段对话。", time: "昨天", likeCount: 5 } }
                    ] };
                }
            """.trimIndent(),
        )
        try {
            instrumentation.runOnMainSync {
                context.putPrefString(PreferKey.themeMode, if (night) "2" else "1")
                ThemeConfig.applyDayNightInit(context)
                AppConfig.readBarStyleFollowPage = followPage
                if (followPage) {
                    // A color-looking image path must not opt the dialog into page colors.
                    for ((type, value) in listOf(1 to pageColor, 2 to pageColor, 0 to "invalid")) {
                        ReadBookConfig.durConfig.setCurBg(type, value)
                        val fallback = ReviewDialogPalette.current(context)
                        assertEquals(context.backgroundColor, fallback.background)
                        assertEquals(context.bottomBackground, fallback.toolbarBackground)
                    }
                }
                ReadBookConfig.durConfig.setCurBg(0, pageColor)
                ReadBookConfig.durConfig.setCurTextColor(pageText)
            }
            launchReader()
            awaitReader { it.hasWindowFocus() }
            lateinit var dialog: ReviewDetailDialog
            scenario!!.onActivity { reader ->
                assertEquals(night, AppConfig.isNightTheme)
                ReadBook.bookSource = source
                reader.window.attributes = reader.window.attributes.apply { screenBrightness = brightness }
                reader.onReviewClick(paragraphNum = 1, count = 3, chapterIndex = 0)
                dialog = reader.supportFragmentManager.fragments
                    .filterIsInstance<ReviewDetailDialog>().single()
            }
            fun firstRow() = dialog.requireView().findViewById<RecyclerView>(R.id.recycler_view)
                .findViewHolderForAdapterPosition(0)?.itemView
            awaitReader {
                val message = dialog.requireView().findViewById<TextView>(R.id.tv_msg)
                check(!message.isShown) { "Failed to load local reviews: ${message.text}" }
                val row = firstRow() ?: return@awaitReader false
                row.isShown && row.width > 0 &&
                    row.findViewById<TextView>(R.id.tv_content).text.toString() == "这一段藏着上一章的线索。"
            }
            screenshot(name)
            scenario!!.onActivity { reader ->
                val window = checkNotNull(dialog.requireDialog().window)
                assertEquals(brightness, window.attributes.screenBrightness, 0f)
                val root = dialog.requireView()
                val background = reviewSurface(root)
                val toolbar = reviewSurface(root.findViewById(R.id.tool_bar))
                assertEquals(if (followPage) Color.parseColor(pageColor) else reader.backgroundColor, background)
                assertEquals(night && !followPage, ColorUtils.calculateLuminance(background) < 0.5)
                if (!followPage) assertEquals(reader.bottomBackground, toolbar)
                val item = ItemReviewCommentBinding.bind(checkNotNull(firstRow()))
                if (followPage) assertEquals(pageText, item.tvContent.currentTextColor)
                for (label in listOf(item.tvName, item.tvContent, item.tvTime, item.tvLikeCount)) {
                    assertTrue(label.isShown)
                    assertTrue(ColorUtils.calculateContrast(label.currentTextColor, background) >= 4.5)
                }
                val count = checkNotNull(root.findViewWithTag<TextView>("review_count_tag"))
                assertTrue(ColorUtils.calculateContrast(count.currentTextColor, toolbar) >= 4.5)
                val badge = item.llBadges.getChildAt(0) as TextView
                assertTrue(ColorUtils.calculateContrast(badge.currentTextColor, reviewSurface(badge)) >= 4.5)
            }
        } finally {
            instrumentation.runOnMainSync {
                if (ReadBook.bookSource === source) ReadBook.bookSource = null
            }
            try {
                scenario?.close()
                scenario = null
            } finally {
                instrumentation.runOnMainSync {
                    if (originalFollow == null) {
                        preferences.edit().remove(PreferKey.readBarStyleFollowPage).apply()
                    } else AppConfig.readBarStyleFollowPage = originalFollow
                    context.putPrefString(PreferKey.themeMode, originalMode)
                    ThemeConfig.applyDayNightInit(context)
                    AppCompatDelegate.setDefaultNightMode(originalDelegate)
                }
            }
        }
    }

    private fun reviewSurface(view: View): Int {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.translate(-(view.width / 2).toFloat(), -(view.height / 2).toFloat())
            checkNotNull(view.background).draw(canvas)
            bitmap.getPixel(0, 0)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun readerFollowsSystemNightAndRefreshesThroughTheNormalThemeNotification() {
        // This test changes an emulator-wide setting. Leave real devices and custom schedules alone.
        assumeTrue(Build.HARDWARE in listOf("ranchu", "goldfish") || Build.MODEL.startsWith("sdk_gphone"))
        val manager = checkNotNull(context.getSystemService(UiModeManager::class.java))
        val originalMode = when (manager.nightMode) {
            UiModeManager.MODE_NIGHT_NO -> "no"
            UiModeManager.MODE_NIGHT_YES -> "yes"
            UiModeManager.MODE_NIGHT_AUTO -> "auto"
            else -> null
        }
        assumeTrue(originalMode != null)
        val originalPreference = context.getPrefString(PreferKey.themeMode)
        val originalDelegate = AppCompatDelegate.getDefaultNightMode()
        val dayColor = "#D3E4C5"
        val nightColor = "#172032"
        val events = eventObservable<String>(EventBus.RECREATE)
        var refreshes = 0
        val observer = Observer<String> { refreshes++ }
        fun setSystemMode(mode: String) {
            val output = instrumentation.uiAutomation.executeShellCommand("cmd uimode night $mode")
            ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
            instrumentation.waitForIdleSync()
        }
        try {
            instrumentation.runOnMainSync {
                for ((mode, delegate) in listOf("1" to AppCompatDelegate.MODE_NIGHT_NO,
                    "2" to AppCompatDelegate.MODE_NIGHT_YES, "3" to AppCompatDelegate.MODE_NIGHT_NO,
                    "0" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)) {
                    context.putPrefString(PreferKey.themeMode, mode)
                    ThemeConfig.applyDayNightInit(context)
                    assertEquals(delegate, AppCompatDelegate.getDefaultNightMode())
                }
                ReadBookConfig.durConfig.bgStr = dayColor
                ReadBookConfig.durConfig.bgStrNight = nightColor
            }
            launchReader()
            instrumentation.runOnMainSync { events.observeForever(observer) }
            val bookUrl = checkNotNull(book).bookUrl
            val originalNight = context.resources.configuration.isNightMode
            for ((step, night) in listOf(!originalNight, originalNight).withIndex()) {
                val mode = if (night) "yes" else "no"
                val expectedColor = Color.parseColor(if (night) nightColor else dayColor)
                setSystemMode(mode)
                // The system may temporarily leave ActivityScenario without an Activity during relaunch.
                val deadline = SystemClock.uptimeMillis() + 20_000
                while (true) {
                    var ready = false
                    instrumentation.runOnMainSync {
                        val reader = LifecycleHelp.getTopActivity() as? ReadBookActivity ?: return@runOnMainSync
                        val view = reader.findViewById<ReadView>(R.id.read_view)
                        val page = view.curPage.textPage
                        ready = reader.resources.configuration.isNightMode == night &&
                            AppConfig.isNightTheme == night && reader.hasWindowFocus() &&
                            !page.isMsgPage && page.textChapter.chapter.bookUrl == bookUrl &&
                            page.textChapter.isCompleted &&
                            (view.background as? ColorDrawable)?.color == expectedColor
                    }
                    if (ready) break
                    assertTrue("Timed out waiting for system night $mode", SystemClock.uptimeMillis() < deadline)
                    SystemClock.sleep(50)
                }
                instrumentation.runOnMainSync { assertEquals(step + 1, refreshes) }
                screenshot("reader-system-night-$mode")
            }
            scenario?.close()
            scenario = null
        } finally {
            instrumentation.runOnMainSync { events.removeObserver(observer) }
            try {
                setSystemMode(checkNotNull(originalMode))
            } finally {
                instrumentation.runOnMainSync {
                    context.putPrefString(PreferKey.themeMode, originalPreference)
                    ThemeConfig.applyDayNight(context)
                    AppCompatDelegate.setDefaultNightMode(originalDelegate)
                }
            }
        }
    }

    @Test
    fun informationPanelChangesOnlyTitleAndRestoresTheSelectedValue() {
        ReadBookConfig.textBold = 1
        launchReader()
        scenario!!.onActivity {
            ReadStyleDialog().showNow(it.supportFragmentManager, "title-weight-style")
        }
        // Reveal the item within its horizontal scroller without starting Android's edge-back gesture.
        onView(withId(R.id.tv_tip)).inRoot(isDialog()).perform(scrollTo())
        onView(withId(R.id.tv_tip)).inRoot(isDialog()).check(matches(isCompletelyDisplayed()))
        screenshot("title-weight-information-entry")
        onView(withId(R.id.tv_tip)).inRoot(isDialog()).perform(click())
        onView(withId(R.id.ll_title_font_weight)).inRoot(isDialog()).check(matches(isDisplayed()))
        val weights = context.resources.getStringArray(R.array.text_font_weight)
        chooseTitleWeight(weights[0], 0, 400)
        screenshot("title-weight-settings-normal")
        chooseTitleWeight(weights[1], 1, 700)
        chooseTitleWeight(weights[2], 2, 300)
        chooseTitleWeight(context.getString(R.string.title_font_weight_follow), -1, 900)
        chooseTitleWeight(weights[0], 0, 400)
        dismissSettings()
        awaitReader { ReadBook.curTextChapter?.isCompleted == true && it.bottomDialog == 0 }
        screenshot("title-weight-reader-normal-body-bold")
        ReadBookConfig.saveNow()
        scenario!!.recreate()
        awaitReader { !it.findViewById<ReadView>(R.id.read_view).curPage.textPage.isMsgPage }
        scenario!!.onActivity {
            assertEquals(0, ReadBookConfig.titleBold)
            assertFontWeight(ChapterProvider.titlePaint.typeface, 400)
            assertFontWeight(ChapterProvider.contentPaint.typeface, 700)
            ReadStyleDialog().showNow(it.supportFragmentManager, "title-weight-style")
        }
        onView(withId(R.id.tv_tip)).inRoot(isDialog()).perform(scrollTo())
        onView(withId(R.id.tv_tip)).inRoot(isDialog())
            .check(matches(isCompletelyDisplayed())).perform(click())
        onView(withId(R.id.tv_title_font_weight)).inRoot(isDialog()).check(matches(withText(weights[0])))
        screenshot("title-weight-settings-restored")
        dismissSettings()
    }

    private fun chooseTitleWeight(label: String, setting: Int, weight: Int) {
        onView(withId(R.id.ll_title_font_weight)).inRoot(isDialog()).perform(click())
        onView(withText(label)).inRoot(isDialog()).perform(click())
        awaitReader { ReadBookConfig.titleBold == setting && ChapterProvider.titlePaint.typeface.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.weight == weight
            else it.isBold == (weight >= 700)
        } }
        assertEquals(1, ReadBookConfig.textBold)
        instrumentation.runOnMainSync { assertFontWeight(ChapterProvider.contentPaint.typeface, 700) }
    }

    private fun launchReader() {
        val file = File.createTempFile("title-weight-", ".txt", context.cacheDir).also { textFile = it }
        file.writeText((0 until 60).joinToString("\n") {
            "Line $it: the body remains bold while the heading uses its own font weight."
        })
        val fixture = Book(bookUrl = file.absolutePath, originName = file.name, name = file.name,
            charset = "UTF-8", type = BookType.local or BookType.text, totalChapterNum = 1)
            .apply { setPageAnim(PageAnim.noAnim) }
        book = fixture
        appDb.bookDao.insert(fixture)
        appDb.bookChapterDao.insert(BookChapter(bookUrl = fixture.bookUrl, url = "title-weight-chapter",
            title = "Chapter 1 Independent Title", start = 0L, end = file.length()))
        scenario = ActivityScenario.launch(Intent(context, ReadBookActivity::class.java)
            .putExtra("bookUrl", fixture.bookUrl))
        scenario!!.onActivity { activity ->
            activity.supportFragmentManager.fragments.filterIsInstance<ClickActionConfigDialog>()
                .forEach { it.view?.findViewById<View>(R.id.iv_close)?.performClick() }
        }
        awaitReader {
            val page = it.findViewById<ReadView>(R.id.read_view).curPage.textPage
            ReadBook.book?.bookUrl == fixture.bookUrl && ReadBook.curTextChapter?.isCompleted == true &&
                !page.isMsgPage && page.lines.any { it.isTitle } && it.bottomDialog == 0
        }
    }

    private fun dismissSettings() {
        onView(withId(R.id.ll_title_font_weight)).inRoot(isDialog()).perform(scrollTo(), pressBack())
        onView(withId(R.id.tv_tip)).inRoot(isDialog()).perform(pressBack())
    }

    private fun assertFontWeight(typeface: Typeface, weight: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) assertEquals(weight, typeface.weight)
        else assertEquals(weight >= 700, typeface.isBold)
    }

    private fun renderedPixels(paint: Paint): IntArray {
        val bitmap = Bitmap.createBitmap(640, 100, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawText("Heading WMWM abcdef", 8f, 75f, Paint(paint).apply {
                color = Color.BLACK
                textSize = 48f
            })
            return IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                assertTrue("The real paint must render nonempty glyphs", it.any { pixel -> Color.alpha(pixel) > 0 })
            }
        } finally { bitmap.recycle() }
    }

    private fun awaitReader(condition: (ReadBookActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        do {
            var ready = false
            scenario!!.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Reader did not reach the expected title font weight state")
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val frames = CountDownLatch(1)
        scenario!!.onActivity { activity ->
            activity.window.decorView.postOnAnimation {
                activity.window.decorView.postOnAnimation { frames.countDown() }
            }
        }
        assertTrue("The screen must render after scrolling or changing settings", frames.await(5, TimeUnit.SECONDS))
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
}
