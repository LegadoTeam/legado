package io.legado.app.ui.book.read.page.provider

import io.legado.app.help.config.DEFAULT_SVG_SCALE
import io.legado.app.help.config.MAX_SVG_SCALE
import io.legado.app.help.config.MIN_SVG_SCALE
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.normalizeSvgScale
import io.legado.app.help.config.parseReadConfigObject
import io.legado.app.model.matchingBitmapCacheKeys
import io.legado.app.model.scaleSvgDimensions
import io.legado.app.model.svgBitmapCacheKey
import io.legado.app.utils.GSON
import io.legado.app.utils.calculateSvgBitmapSize
import io.legado.app.utils.fromJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SvgFormulaScaleLayoutTest {

    @Test
    fun `svgScale defaults to 100 clamps to 50_400 and round-trips through json and map`() {
        val defaultConfig = ReadBookConfig.Config()
        assertEquals(100, defaultConfig.svgScale)
        assertEquals(100, defaultConfig.toMap()["svgScale"])

        val legacyParsed = parseReadConfigObject("{}").getOrThrow()
        assertEquals(100, normalizeSvgScale(legacyParsed.svgScale))

        val configured = defaultConfig.copy(svgScale = 300)
        val restored = GSON.fromJsonObject<ReadBookConfig.Config>(GSON.toJson(configured)).getOrThrow()
        assertEquals(300, restored.svgScale)
        assertEquals(300, restored.toMap()["svgScale"])

        assertEquals(DEFAULT_SVG_SCALE, normalizeSvgScale(0))
        assertEquals(DEFAULT_SVG_SCALE, normalizeSvgScale(-25))
        assertEquals(MIN_SVG_SCALE, normalizeSvgScale(10))
        assertEquals(MIN_SVG_SCALE, normalizeSvgScale(50))
        assertEquals(250, normalizeSvgScale(250))
        assertEquals(MAX_SVG_SCALE, normalizeSvgScale(400))
        assertEquals(MAX_SVG_SCALE, normalizeSvgScale(999))
    }

    @Test
    fun `svg scale config and dialog refresh contracts stay independent from review icon scale`() {
        val configSource = projectFile(
            "src/main/java/io/legado/app/help/config/ReadBookConfig.kt"
        ).readText().normalizeLines()
        val dialogSource = projectFile(
            "src/main/java/io/legado/app/ui/book/read/config/BgTextConfigDialog.kt"
        ).readText().normalizeLines()
        val layoutXml = projectFile(
            "src/main/res/layout/dialog_read_bg_text.xml"
        ).readText().normalizeLines()

        assertTrue(configSource.contains("var svgScale: Int = 100"))
        assertTrue(configSource.contains("config.svgScale = value.coerceIn(MIN_SVG_SCALE, MAX_SVG_SCALE)"))
        assertTrue(configSource.contains("exportConfig.svgScale = shareConfig.svgScale"))
        assertTrue(configSource.contains("\"svgScale\" to svgScale"))

        assertTrue(layoutXml.contains("@+id/tv_svg_scale"))
        assertTrue(dialogSource.contains("ReadBookConfig.svgScale = scale"))
        assertTrue(dialogSource.contains("ImageProvider.clear()"))
        assertTrue(dialogSource.contains("postEvent(EventBus.UP_CONFIG, arrayListOf(5))"))
    }

    @Test
    fun `width aspect ratio helper fixes landscape portrait percentage and removes inverted destructuring`() {
        assertEquals(300 to 68, scaleImageDimensionsToWidth(96, 22, 300))
        assertEquals(288 to 66, scaleImageDimensionsToWidth(96, 22, 288))
        assertEquals(864 to 198, scaleImageDimensionsToWidth(96, 22, 864))
        assertEquals(110 to 480, scaleImageDimensionsToWidth(22, 96, 110))
        assertEquals(300 to 300, scaleImageDimensionsToWidth(100, 100, 300))
        assertEquals(50 to 1, scaleImageDimensionsToWidth(500, 1, 50))
        assertEquals(1200 to 900, scaleImageDimensionsToWidth(80000, 60000, 1200))

        val layoutSource = projectFile(
            "src/main/java/io/legado/app/ui/book/read/page/provider/TextChapterLayout.kt"
        ).readText().normalizeLines()
        assertFalse(layoutSource.contains("val (sizeHeight, sizeWidth) = imgSize"))
        assertFalse(layoutSource.contains("import androidx.core.util.component1"))
        assertFalse(layoutSource.contains("import androidx.core.util.component2"))
        assertEquals(
            8,
            Regex("scaleImageToWidth\\(imgSize,").findAll(layoutSource).count()
        )
    }

    @Test
    fun `svg scaling and bitmap cache keys isolate multi-size vector renders`() {
        assertEquals(96 to 22, scaleSvgDimensions(96, 22, 100))
        assertEquals(192 to 44, scaleSvgDimensions(96, 22, 200))
        assertEquals(288 to 66, scaleSvgDimensions(96, 22, 300))
        assertEquals(48 to 11, scaleSvgDimensions(96, 22, 50))
        assertEquals(48 to 11, scaleSvgDimensions(96, 22, 20))
        assertEquals(384 to 88, scaleSvgDimensions(96, 22, 600))

        assertEquals(288 to 66, calculateSvgBitmapSize(96, 22, 288, 66))
        assertEquals(297 to 68, calculateSvgBitmapSize(96, 22, 300, 68))

        val path = "/cache/book/images/formula.svg"
        val key1x = svgBitmapCacheKey(path, 96, 22)
        val key3x = svgBitmapCacheKey(path, 288, 66)
        assertNotEquals(key1x, key3x)

        val keys = setOf(
            path,
            key1x,
            key3x,
            "/cache/book/images/formula.svg2@96x22",
            "/cache/book/images/other.png",
        )
        assertEquals(
            listOf(path, key1x, key3x),
            matchingBitmapCacheKeys(keys, path),
        )
    }

    @Test
    fun `inline formula routing and slot width prevent single-glyph horizontal squishing`() {
        // Short inline formula x_i at 250% (55x48) stays inline when line height is 70px
        assertTrue(shouldAutoInlineImage(55, 48, 70f))
        // Enlarged formula (288x66) goes to standalone setTypeImage
        assertFalse(shouldAutoInlineImage(288, 66, 70f))
        // Tall stacked fraction (48x76) falls back to standalone setTypeImage on compact lines
        assertFalse(shouldAutoInlineImage(48, 76, 46f))

        // Wide short formula (76x22) keeps its full 76px width instead of shrinking to 1em (60px)
        assertEquals(
            76f,
            calculateInlineImageSlotWidth(
                imgWidth = 76,
                imgHeight = 22,
                defaultGlyphWidth = 60f,
                lineTextHeight = 70f,
                maxLineWidth = 980f,
            ),
            0.001f,
        )

        // Short variable x_i at 250% (55x48) uses its true 55px width
        assertEquals(
            55f,
            calculateInlineImageSlotWidth(
                imgWidth = 55,
                imgHeight = 48,
                defaultGlyphWidth = 60f,
                lineTextHeight = 70f,
                maxLineWidth = 980f,
            ),
            0.001f,
        )

        // Explicit style="text" on tall/square badge (80x90) caps height to 1em so legacy inline badges stay compact
        val badgeWidth = calculateInlineImageSlotWidth(
            imgWidth = 80,
            imgHeight = 90,
            defaultGlyphWidth = 66f,
            lineTextHeight = 70f,
            maxLineWidth = 980f,
            explicitTextStyle = true,
        )
        assertEquals(80f * (66f / 90f), badgeWidth, 0.01f)
        assertTrue(badgeWidth <= 66f)

        // Ultra-wide inline image under global TEXT mode clamps to maxLineWidth
        assertEquals(
            900f,
            calculateInlineImageSlotWidth(
                imgWidth = 1560,
                imgHeight = 60,
                defaultGlyphWidth = 60f,
                lineTextHeight = 70f,
                maxLineWidth = 900f,
            ),
            0.001f,
        )
    }

    private fun String.normalizeLines(): String = replace("\r\n", "\n")

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
