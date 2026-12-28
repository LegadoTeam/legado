package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.SeekBar

/** MD3 风格进度条：2dp 轨道 + 4dp 刻度 + 拖动放大 1.35x（保留 SeekBar 接口）。 */
class QualitySeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : SeekBar(context, attrs) {
    var activeColor: Int = Color.BLACK
    var inactiveColor: Int = 0x61000000
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        progressDrawable = ColorDrawable(Color.TRANSPARENT)
        thumb = ColorDrawable(Color.TRANSPARENT)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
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
        val trackH = 2f * density
        val radius = trackH / 2f
        val fraction = if (max > 0) (progress.toFloat() / max).coerceIn(0f, 1f) else 0f
        val progressX = w * fraction
        val active = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor; strokeCap = Paint.Cap.BUTT; strokeWidth = trackH
        }
        val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inactiveColor; strokeCap = Paint.Cap.ROUND; strokeWidth = 1.5f * density
        }
        canvas.save()
        val clip = Path().apply {
            addRoundRect(RectF(0f, cy - radius, w, cy + radius), radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(clip)
        var x = 0f
        val spacing = 4f * density
        val halfTick = 1f * density
        while (x <= w) {
            canvas.drawLine(x, cy - halfTick, x, cy + halfTick, tick)
            x += spacing
        }
        if (progressX > 0f) canvas.drawLine(0f, cy, progressX, cy, active)
        canvas.restore()
    }
}
