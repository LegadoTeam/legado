package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import io.legado.app.R

/** MD3 风格进度条：2dp 轨道 + 4dp 刻度 + 拖动放大 1.35x（保留 SeekBar 接口）。 */
class QualitySeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : SeekBar(context, attrs) {
    /** 读屏查询节点时返回当前时间/百分比文本；只影响无障碍朗读，不参与绘制或布局。 */
    var accessibilityValueProvider: (() -> CharSequence?)? = null
    var activeColor: Int = Color.BLACK
        set(value) {
            field = value
            activePaint.color = value
            invalidate()
        }
    var inactiveColor: Int = 0x61000000
        set(value) {
            field = value
            tickPaint.color = value
            bufferPaint.color = withAlpha(value, 0.42f)
            invalidate()
        }
    /** 缓冲进度：浅灰细条，不突兀（与 MD3 刻度轨道同高）。 */
    var bufferProgress: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private fun withAlpha(argb: Int, factor: Float): Int =
        (argb and 0x00FFFFFF) or ((((argb shr 24) and 0xFF) * factor).toInt().coerceIn(0, 255) shl 24)
    private val density = resources.displayMetrics.density
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = activeColor
        strokeCap = Paint.Cap.BUTT
        strokeWidth = 2f * density
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = inactiveColor
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.5f * density
    }
    private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = withAlpha(inactiveColor, 0.42f)
        strokeCap = Paint.Cap.BUTT
        strokeWidth = 2f * density
    }
    private val clipPath = Path()

    init {
        progressDrawable = ColorDrawable(Color.TRANSPARENT)
        thumb = ColorDrawable(Color.TRANSPARENT)
        contentDescription = context.getString(R.string.audio_play_progress)
        // 时长未加载前不设默认 100 的假刻度，加载后由同步逻辑写入真实时长
        max = 0
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val value = accessibilityValueProvider?.invoke()?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            info.stateDescription = value
        } else {
            info.contentDescription = "${context.getString(R.string.audio_play_progress)}, $value"
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 时长未知（max<=0）时不响应触摸，避免拖动改到假位置
        if (max <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleY(1.35f).setDuration(200).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animate().scaleY(1f).setDuration(200).start()
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cy = h / 2f
        val radius = density
        val fraction = if (max > 0) (progress.toFloat() / max).coerceIn(0f, 1f) else 0f
        val progressX = w * fraction
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(RectF(0f, cy - radius, w, cy + radius), radius, radius, Path.Direction.CW)
        canvas.clipPath(clipPath)
        var x = 0f
        val spacing = 4f * density
        val halfTick = 1f * density
        while (x <= w) {
            canvas.drawLine(x, cy - halfTick, x, cy + halfTick, tickPaint)
            x += spacing
        }
        val bufferX = if (max > 0) w * (bufferProgress.toFloat() / max).coerceIn(0f, 1f) else 0f
        if (bufferX > 0f) canvas.drawLine(0f, cy, bufferX, cy, bufferPaint)
        if (progressX > 0f) canvas.drawLine(0f, cy, progressX, cy, activePaint)
        canvas.restore()
    }
}
