package io.legado.app.ui.book.audio.quality

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import kotlin.math.roundToInt

/**
 * MD3 风格开关（View 版）：52×32dp 轨道 + 24/28dp 滑块，选中时轨道/滑块换色并浮现勾选图标。
 * 整行卡片也可点击切换，开关自身保留独立点击与读屏语义。
 */
class Md3Switch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var checkedState = false

    var isChecked: Boolean
        get() = checkedState
        set(value) {
            if (checkedState == value) return
            checkedState = value
            animateTo(value)
        }

    var onCheckedChange: ((Boolean) -> Unit)? = null

    var trackOnColor: Int = 0xFF6750A4.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var trackOffColor: Int = 0xFFE7E0EC.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var thumbOnColor: Int = 0xFFFFFFFF.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var thumbOffColor: Int = 0xFF79747E.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var outlineColor: Int = 0xFF79747E.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var checkColor: Int = 0xFF21005D.toInt()
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val trackWidth = 52f * density
    private val trackHeight = 32f * density
    private val outlineWidth = 2f * density
    private val minTouchHeight = 48f * density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val checkPath = Path()
    private val easing = PathInterpolator(0.2f, 0f, 0f, 1f)
    private var fraction = 0f
    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnClickListener { toggle() }
    }

    /** 程序写入选中态；[animate] 为 false 时直接落到终态，用于弹窗首次绑定。 */
    fun setChecked(checked: Boolean, animate: Boolean) {
        if (checkedState == checked) return
        checkedState = checked
        if (animate) {
            animateTo(checked)
        } else {
            animator?.cancel()
            fraction = if (checked) 1f else 0f
            invalidate()
        }
    }

    private fun toggle() {
        checkedState = !checkedState
        animateTo(checkedState)
        onCheckedChange?.invoke(checkedState)
    }

    private fun animateTo(checked: Boolean) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(fraction, if (checked) 1f else 0f).apply {
            duration = 200L
            interpolator = easing
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize(trackWidth.roundToInt(), widthMeasureSpec)
        val height = resolveSize(minTouchHeight.roundToInt(), heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val cy = height / 2f
        val trackLeft = (width - trackWidth) / 2f
        val trackTop = cy - trackHeight / 2f
        val f = fraction.coerceIn(0f, 1f)
        val alpha = if (isEnabled) 1f else 0.38f
        val radius = trackHeight / 2f

        trackPaint.style = Paint.Style.FILL
        trackPaint.color = applyAlpha(lerpArgb(trackOffColor, trackOnColor, f), alpha)
        rect.set(trackLeft, trackTop, trackLeft + trackWidth, trackTop + trackHeight)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        if (f < 1f) {
            val inset = outlineWidth / 2f
            trackPaint.style = Paint.Style.STROKE
            trackPaint.strokeWidth = outlineWidth
            trackPaint.color = applyAlpha(outlineColor, (1f - f) * alpha)
            rect.set(
                trackLeft + inset,
                trackTop + inset,
                trackLeft + trackWidth - inset,
                trackTop + trackHeight - inset,
            )
            canvas.drawRoundRect(rect, radius - inset, radius - inset, trackPaint)
        }

        val thumbRadius = lerpFloat(24f, 28f, f) * density / 2f
        val thumbCx = trackLeft + lerpFloat(16f, 36f, f) * density
        thumbPaint.color = applyAlpha(lerpArgb(thumbOffColor, thumbOnColor, f), alpha)
        canvas.drawCircle(thumbCx, cy, thumbRadius, thumbPaint)

        if (f > 0.5f) {
            val checkAlpha = ((f - 0.5f) / 0.5f).coerceIn(0f, 1f)
            val scale = thumbRadius / (14f * density)
            checkPath.reset()
            checkPath.moveTo(thumbCx - 5.5f * density * scale, cy + 0.5f * density * scale)
            checkPath.lineTo(thumbCx - 1.5f * density * scale, cy + 4.5f * density * scale)
            checkPath.lineTo(thumbCx + 6f * density * scale, cy - 3.5f * density * scale)
            checkPaint.color = applyAlpha(checkColor, checkAlpha * alpha)
            checkPaint.strokeWidth = 2f * density * scale
            canvas.drawPath(checkPath, checkPaint)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = checkedState
    }

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.isChecked = checkedState
    }

    private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}
