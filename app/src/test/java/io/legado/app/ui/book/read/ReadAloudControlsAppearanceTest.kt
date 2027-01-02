package io.legado.app.ui.book.read

import android.app.Application
import android.graphics.Color
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.AppCompatImageView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
class ReadAloudControlsAppearanceTest {
    @Test fun opacityOnlyChangesSurfaceAndEveryIconUsesTheThemeForeground() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinearLayout(context).apply { background = GradientDrawable() }
        val pause = AppCompatImageButton(context)
        val capsulePause = AppCompatImageButton(context)
        val capsuleStop = AppCompatImageButton(context)
        val backIcon = AppCompatImageView(context)
        val hereIcon = AppCompatImageView(context)
        val backLabel = TextView(context)
        val hereLabel = TextView(context)
        val divider = View(context)
        val icons = listOf(pause, capsulePause, capsuleStop, backIcon, hereIcon)
        val labels = listOf(backLabel, hereLabel)

        for ((background, foreground) in listOf(Color.WHITE to Color.BLACK, Color.BLACK to Color.WHITE)) {
            for (opacity in listOf(0, 50, 100)) {
                // Recover even if the view retained the old whole-control alpha.
                root.alpha = .5f
                applyReadAloudControlStyle(root, icons, labels, divider, background, foreground, opacity, 1, false)
                assertEquals(1f, root.alpha, 0f)
                assertEquals(0f, root.elevation, 0f)
                val surface = (root.background as GradientDrawable).color!!.defaultColor
                assertEquals((opacity * 255 / 100f).toInt(), Color.alpha(surface))
                assertEquals(background and 0xffffff, surface and 0xffffff)
                for (image in icons) {
                    assertEquals(foreground, shadowOf(image.colorFilter as PorterDuffColorFilter).color)
                    assertEquals(1f, image.alpha, 0f)
                }
                for (label in labels) {
                    assertEquals(foreground, label.currentTextColor)
                }
            }
        }
    }
}
