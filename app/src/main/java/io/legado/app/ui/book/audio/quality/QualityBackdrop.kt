package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.widget.ImageView
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import io.legado.app.help.glide.BlurTransformation
import io.legado.app.model.BookCover
import kotlin.math.PI
import kotlin.math.sin

/** 三层背景：模糊封面（底）+ tint 层（α0.38）+ surface 层（α0.52），层序/透明度照 MD3。 */
class QualityBackdrop(
    private val context: Context,
    private val blurView: ImageView,
    private val tintView: View,
    private val surfaceView: View,
) {
    fun setCover(path: String?, sourceOrigin: String?) {
        if (path.isNullOrBlank()) {
            blurView.setImageDrawable(null)
            return
        }
        BookCover.load(context, path, sourceOrigin = sourceOrigin) {}
            .override(96, 96)
            .transform(BlurTransformation(25), CenterCrop())
            .into(blurView)
    }

    fun setColors(colors: QualityColors) {
        tintView.setBackgroundColor(colors.tint)
        surfaceView.setBackgroundColor(colors.surface)
        tintView.alpha = 0.38f
        surfaceView.alpha = 0.52f
    }

    /** 过渡期间（仅 API 31+）：模糊半径 0 → 48dp → 0；0 表示清掉。 */
    fun setTransitionBlur(fraction: Float) {
        if (Build.VERSION.SDK_INT < 31) return
        val r = 48f * context.resources.displayMetrics.density * sin(PI * fraction).toFloat()
        if (r > 0.5f) {
            blurView.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
        } else {
            blurView.setRenderEffect(null)
        }
    }

    fun clearEffect() {
        if (Build.VERSION.SDK_INT >= 31) blurView.setRenderEffect(null)
    }
}
