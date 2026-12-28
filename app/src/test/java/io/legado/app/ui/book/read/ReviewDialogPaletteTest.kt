package io.legado.app.ui.book.read

import android.graphics.Color
import com.google.android.material.color.utilities.ColorUtils.lstarFromArgb
import com.google.android.material.color.utilities.Contrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("RestrictedApi")
class ReviewDialogPaletteTest {
    private val day = 0xFFF6F3EA.toInt()
    private val night = 0xFF172032.toInt()
    private val accent = 0xFF333399.toInt()

    @Test
    fun `day and night keep independent theme surfaces and readable controls`() {
        val light = ReviewDialogPalette.resolve(day, night, accent, eInk = false)
        val dark = ReviewDialogPalette.resolve(night, day, accent, eInk = false)
        assertEquals(day, light.background)
        assertEquals(night, light.toolbarBackground)
        assertEquals(accent, light.accent)
        assertEquals(night, dark.background)
        assertEquals(day, dark.toolbarBackground)
        assertNotEquals(accent, dark.accent)
        assertTrue(dark.dimAmount > light.dimAmount)
        checkContrast(light)
        checkContrast(dark)
    }

    @Test
    fun `a dark page overrides a light theme and retains readable page text`() {
        val text = 0xFFB2D7B6.toInt()
        val palette = ReviewDialogPalette.resolve(day, day, accent, false, night to text)
        assertEquals(night, palette.background)
        assertEquals(text, palette.contentText)
        assertNotEquals(day, palette.toolbarBackground)
        assertNotEquals(night, palette.toolbarBackground)
        assertEquals(0.32f, palette.dimAmount, 0f)
        checkContrast(palette)
    }

    @Test
    fun `a light page overrides a dark theme and supplies opaque colors`() {
        val palette = ReviewDialogPalette.resolve(night, night, accent, false,
            0x44C0EDC6 to 0x2018231A)
        assertEquals(0xFFC0EDC6.toInt(), palette.background)
        assertEquals(0xFF18231A.toInt(), palette.contentText)
        assertEquals(0.16f, palette.dimAmount, 0f)
        checkContrast(palette)
    }

    @Test
    fun `low contrast page and accent colors are corrected even around mid grey`() {
        for (background in listOf(Color.BLACK, 0xFF737373.toInt(), 0xFF777777.toInt(), Color.WHITE)) {
            val palette = ReviewDialogPalette.resolve(
                day, day, background, false, background to background
            )
            checkContrast(palette)
        }
    }

    @Test
    fun `e-ink takes priority over the theme and page without dimming`() {
        val palette = ReviewDialogPalette.resolve(night, night, accent, true, night to day)
        assertEquals(Color.WHITE, palette.background)
        assertEquals(Color.WHITE, palette.toolbarBackground)
        assertEquals(Color.BLACK, palette.contentText)
        assertEquals(Color.BLACK, palette.accent)
        assertEquals(0f, palette.dimAmount, 0f)
        checkContrast(palette)
    }

    private fun checkContrast(palette: ReviewDialogPalette) = with(palette) {
        fun checkPair(text: Int, surface: Int) {
            assertEquals(255, text ushr 24)
            assertTrue(Contrast.ratioOfTones(lstarFromArgb(text), lstarFromArgb(surface)) >= 4.5)
        }
        checkPair(contentText, background)
        checkPair(secondaryText, background)
        checkPair(accent, background)
        checkPair(toolbarText, toolbarBackground)
        checkPair(badgeText, badgeBackground)
    }
}
