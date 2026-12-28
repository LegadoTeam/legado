package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.widget.ImageView
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import io.legado.app.help.glide.BlurTransformation
import io.legado.app.model.BookCover

/**
 * MD3 CoverBlurBackdrop 的原生实现：
 * 512×512 解码 + CenterCrop + 48dp 高斯模糊（API 31+ RenderEffect 与 Compose Modifier.blur 同源），
 * 再叠 tint α0.38 + surface α0.52。
 * 开关切换时模糊半径从老 UI 等效模糊连续收敛到 48dp，两个方向都连续。
 */
class QualityBackdrop(
    private val context: Context,
    private val blurView: ImageView,
    private val tintView: View,
    private val surfaceView: View,
) {
    private val density get() = context.resources.displayMetrics.density

    fun setCover(path: String?, sourceOrigin: String?) {
        val builder = BookCover.load(context, path, sourceOrigin = sourceOrigin)
        if (Build.VERSION.SDK_INT >= 31) {
            // 与 MD3 CoverBlurBackdrop 完全一致：Size(512,512) + ContentScale.Crop + blur(48.dp)
            builder.override(512, 512).transform(CenterCrop()).into(blurView)
            applyBlur(MD3_BLUR_DP)
        } else {
            // API<31 无 RenderEffect：192px 降采样 + stackBlur(25) 近似 48dp@3x 全屏等效模糊
            builder.override(192, 192).transform(CenterCrop(), BlurTransformation(25)).into(blurView)
        }
    }

    fun setColors(colors: QualityColors) {
        tintView.setBackgroundColor(colors.tint)
        surfaceView.setBackgroundColor(colors.surface)
    }

    /** 0 = 完全老 UI，1 = 完全 MD3；两个方向共用同一条连续曲线。 */
    fun setTransitionProgress(t: Float) {
        val f = t.coerceIn(0f, 1f)
        blurView.alpha = f
        tintView.alpha = 0.38f * f
        surfaceView.alpha = 0.52f * f
        if (Build.VERSION.SDK_INT >= 31) {
            applyBlur(OLD_BLUR_DP + (MD3_BLUR_DP - OLD_BLUR_DP) * f)
        }
    }

    fun settle(qualityMode: Boolean) {
        setTransitionProgress(if (qualityMode) 1f else 0f)
        if (!qualityMode) clearEffect()
    }

    private fun applyBlur(dpRadius: Float) {
        if (Build.VERSION.SDK_INT < 31) return
        val r = dpRadius * density
        if (r > 0.5f) {
            blurView.setRenderEffect(
                android.graphics.RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
            )
        } else {
            blurView.setRenderEffect(null)
        }
    }

    fun clearEffect() {
        if (Build.VERSION.SDK_INT >= 31) blurView.setRenderEffect(null)
    }

    companion object {
        /** 老 UI BookCover.loadBlur 使用 stackBlur(25)，在 3x 屏约等效 8dp 高斯。 */
        private const val OLD_BLUR_DP = 8f
        private const val MD3_BLUR_DP = 48f
    }
}
