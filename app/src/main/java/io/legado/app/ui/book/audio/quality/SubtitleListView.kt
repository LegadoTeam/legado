package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/** 字幕列表底部连续渐变遮罩的参数，坐标相对字幕列表自身。 */
data class SubtitleFadeMask(
    val top: Float,
    val height: Float,
    val alpha: Float,
)

/**
 * 完整字幕列表：在绘制层上用一条竖向渐变对整块列表做 DST_IN 遮罩，
 * 按屏幕位置连续淡出字幕文字，不按字幕段落边界整段切分。
 * 只影响字幕文本所在层，不触碰背景模糊和页面布局约束。
 */
class SubtitleListView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RecyclerView(context, attrs, defStyleAttr) {

    var fadeMaskProvider: ((View) -> SubtitleFadeMask?)? = null

    private val maskPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    // 字幕底部淡出曲线：0/8%/31%/62%/92%/100% -> 0/0.35/0.62/0.78/0.92/0.95
    private val maskPositions = floatArrayOf(0f, 0.08f, 0.31f, 0.62f, 0.92f, 1f)
    private val maskFadeAmounts = floatArrayOf(0f, 0.35f, 0.62f, 0.78f, 0.92f, 0.95f)
    private val maskColors = IntArray(6)
    private var cachedTop = Float.NaN
    private var cachedHeight = Float.NaN
    private var cachedAlpha = Float.NaN

    override fun dispatchDraw(canvas: Canvas) {
        val mask = fadeMaskProvider?.invoke(this)
        if (mask == null || mask.height <= 0f || mask.alpha <= 0f || width <= 0 || height <= 0) {
            super.dispatchDraw(canvas)
            return
        }

        val top = mask.top
        val bottom = top + mask.height
        val alpha = mask.alpha.coerceIn(0f, 1f)
        if (top != cachedTop || bottom != cachedHeight || alpha != cachedAlpha) {
            for (i in maskColors.indices) {
                val keep = (1f - alpha * maskFadeAmounts[i]).coerceIn(0f, 1f)
                maskColors[i] = ((keep * 255f).roundToInt().coerceIn(0, 255) shl 24) or 0x00FFFFFF
            }
            maskPaint.shader = LinearGradient(
                0f,
                top,
                0f,
                bottom,
                maskColors,
                maskPositions,
                Shader.TileMode.CLAMP,
            )
            cachedTop = top
            cachedHeight = bottom
            cachedAlpha = alpha
        }

        val save = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        super.dispatchDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
        canvas.restoreToCount(save)
    }
}
