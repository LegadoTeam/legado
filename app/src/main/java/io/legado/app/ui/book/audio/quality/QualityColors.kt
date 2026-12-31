package io.legado.app.ui.book.audio.quality

import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.dynamiccolor.MaterialDynamicColors
import com.materialkolor.hct.Hct
import com.materialkolor.scheme.SchemeTonalSpot
import kotlin.math.roundToInt

/** 「质感视效」新 UI 的语义色板：全部由封面种子色经 Material3 动态色板生成（与 MD3 同算法）。 */
data class QualityColors(
    val seed: Int,
    val surface: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val surfaceContainerLowest: Int,
    val surfaceContainerLow: Int,
    val surfaceContainer: Int,
    val surfaceContainerHigh: Int,
    val surfaceContainerHighest: Int,
    val outline: Int,
    val outlineVariant: Int,
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val secondaryContainer: Int,
    val onSecondaryContainer: Int,
) {
    val tint: Int get() = lerpArgb(secondaryContainer, seed, 0.42f)
}

fun lerpArgb(start: Int, stop: Int, fraction: Float): Int {
    fun ch(shift: Int): Int {
        val a = start shr shift and 0xFF
        val b = stop shr shift and 0xFF
        return (a + (b - a) * fraction).roundToInt().coerceIn(0, 255)
    }
    return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/** 给 ARGB 颜色叠加透明度（0f..1f），供新 UI 弹窗的描边、水波纹与禁用态统一取色。 */
internal fun applyAlpha(color: Int, alpha: Float): Int {
    val a = ((color ushr 24) and 0xFF) * alpha.coerceIn(0f, 1f)
    return (a.roundToInt().coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
}

object QualityScheme {
    /** MD3 ImageSeedColorExtractor 的 fallback 种子色（白/黑封面等取不到色时使用）。 */
    const val FALLBACK_SEED = 0xFF4285F4.toInt()

    fun build(seed: Int, isDark: Boolean): QualityColors {
        val scheme = SchemeTonalSpot(
            Hct.fromInt(seed),
            isDark,
            0.0,
            ColorSpec.SpecVersion.SPEC_2021,
        )
        val c = MaterialDynamicColors()
        return QualityColors(
            seed = seed,
            surface = c.surface.getArgb(scheme),
            onSurface = c.onSurface.getArgb(scheme),
            onSurfaceVariant = c.onSurfaceVariant.getArgb(scheme),
            surfaceContainerLowest = c.surfaceContainerLowest.getArgb(scheme),
            surfaceContainerLow = c.surfaceContainerLow.getArgb(scheme),
            surfaceContainer = c.surfaceContainer.getArgb(scheme),
            surfaceContainerHigh = c.surfaceContainerHigh.getArgb(scheme),
            surfaceContainerHighest = c.surfaceContainerHighest.getArgb(scheme),
            outline = c.outline.getArgb(scheme),
            outlineVariant = c.outlineVariant.getArgb(scheme),
            primary = c.primary.getArgb(scheme),
            onPrimary = c.onPrimary.getArgb(scheme),
            primaryContainer = c.primaryContainer.getArgb(scheme),
            onPrimaryContainer = c.onPrimaryContainer.getArgb(scheme),
            secondaryContainer = c.secondaryContainer.getArgb(scheme),
            onSecondaryContainer = c.onSecondaryContainer.getArgb(scheme),
        )
    }
}
