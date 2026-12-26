package io.legado.app.ui.book.read

import android.content.Context
import android.graphics.Color
import androidx.annotation.ColorInt
import androidx.core.graphics.toColorInt
import com.google.android.material.color.utilities.ColorUtils.lstarFromArgb
import com.google.android.material.color.utilities.Contrast
import com.google.android.material.color.utilities.Hct
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.lib.theme.bottomBackground
import io.legado.app.utils.ColorUtils.stripAlpha

@Suppress("RestrictedApi")
internal data class ReviewDialogPalette(
    @param:ColorInt val background: Int,
    @param:ColorInt val toolbarBackground: Int,
    @param:ColorInt val toolbarText: Int,
    @param:ColorInt val contentText: Int,
    @param:ColorInt val secondaryText: Int,
    @param:ColorInt val accent: Int,
    @param:ColorInt val badgeBackground: Int,
    @param:ColorInt val badgeText: Int,
    val dimAmount: Float,
) {
    companion object {
        fun current(context: Context): ReviewDialogPalette {
            val eInk = AppConfig.isEInkMode
            // 与阅读栏一致，图片背景和无效颜色沿用当前应用主题。
            val page = if (!eInk && AppConfig.readBarStyleFollowPage) {
                ReadBookConfig.durConfig.takeIf { it.curBgType() == 0 }
            } else null
            val colors = page?.runCatching {
                curBgStr().toColorInt() to curTextColor()
            }?.getOrNull()
            return resolve(
                themeBackground = context.backgroundColor,
                themeToolbar = context.bottomBackground,
                themeAccent = context.accentColor,
                eInk = eInk,
                pageColors = colors,
            )
        }

        fun resolve(
            @ColorInt themeBackground: Int,
            @ColorInt themeToolbar: Int,
            @ColorInt themeAccent: Int,
            eInk: Boolean,
            pageColors: Pair<Int, Int>? = null,
        ): ReviewDialogPalette {
            if (eInk) {
                return ReviewDialogPalette(
                    background = Color.WHITE,
                    toolbarBackground = Color.WHITE,
                    toolbarText = Color.BLACK,
                    contentText = Color.BLACK,
                    secondaryText = Color.DKGRAY,
                    accent = Color.BLACK,
                    badgeBackground = 0xFFEBEBEB.toInt(),
                    badgeText = Color.BLACK,
                    dimAmount = 0f,
                )
            }

            val background = stripAlpha(pageColors?.first ?: themeBackground)
            val surface = Hct.fromInt(background)
            val dark = surface.tone < 50.0
            fun shifted(delta: Double) =
                Hct.from(surface.hue, surface.chroma, surface.tone + delta).toInt()
            val toolbar = if (pageColors == null) {
                stripAlpha(themeToolbar)
            } else {
                shifted(if (dark) 5.0 else -3.0)
            }
            val badge = shifted(if (dark) 10.0 else -7.0)
            val primary = if (dark) 0xFFE6E6E6.toInt() else 0xFF262626.toInt()
            val secondary = if (dark) 0xFFADADAD.toInt() else 0xFF606060.toInt()
            return ReviewDialogPalette(
                background = background,
                toolbarBackground = toolbar,
                toolbarText = readable(secondary, toolbar),
                contentText = readable(pageColors?.second ?: primary, background),
                secondaryText = readable(secondary, background),
                accent = readable(themeAccent, background),
                badgeBackground = badge,
                badgeText = readable(secondary, badge),
                dimAmount = if (dark) 0.32f else 0.16f,
            )
        }

        // 使用最终不透明颜色；中灰背景不能只按日夜模式选择前景。
        private fun readable(@ColorInt preferred: Int, @ColorInt background: Int): Int {
            val tone = lstarFromArgb(background)
            if (Contrast.ratioOfTones(lstarFromArgb(preferred), tone) >= 4.5) return stripAlpha(preferred)
            return if (Contrast.ratioOfTones(0.0, tone) >= 4.5) Color.BLACK else Color.WHITE
        }
    }
}
