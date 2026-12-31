package io.legado.app.ui.book.audio.quality

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * MD3 风格离散滑块（View 版）：4dp 轨道 + 20dp 圆形滑块 + 拖动光晕，步数较少时绘制刻度点。
 * 拖动中通过 [onValueChange] 只更新预览，松手才触发 [onValueChangeFinished] 提交设置；
 * 与 MD3 朗读页滑块一致，写入值时会按 [stepSize] 对齐并收敛到 [valueFrom]..[valueTo]。
 */
class Md3Slider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    /** 拖动及松手后圆点保留的实际位置；数值仍按步进取最近档位，视觉上不再回弹。 */
    private var draggingFraction: Float? = null

    var valueFrom: Float = 0f
        set(value) {
            field = value
            snapCurrentValue()
        }

    var valueTo: Float = 1f
        set(value) {
            field = value
            snapCurrentValue()
        }

    var stepSize: Float = 0f
        set(value) {
            field = value
            snapCurrentValue()
        }

    /** 当前值：写入时自动收敛到范围并按步长取整，不触发回调。 */
    var value: Float = 0f
        set(newValue) {
            val snapped = snap(newValue)
            if (activePointerId == MotionEvent.INVALID_POINTER_ID) draggingFraction = null
            if (field == snapped) {
                invalidate()
                return
            }
            field = snapped
            invalidate()
        }

    var activeColor: Int = 0xFF6750A4.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var inactiveColor: Int = 0xFFE7E0EC.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var thumbColor: Int = 0xFF6750A4.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var activeTickColor: Int = 0xFFFFFFFF.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var inactiveTickColor: Int = 0xFF49454F.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var onValueChange: ((Float) -> Unit)? = null
    var onValueChangeFinished: ((Float) -> Unit)? = null
    var valueLabelProvider: ((Float) -> CharSequence?)? = null

    private val density = resources.displayMetrics.density
    private val thumbRadius = 10f * density
    private val trackHalfHeight = 2f * density
    private val gap = 6f * density
    private val tickRadius = 1f * density
    private val haloRadius = 20f * density
    private val minTouchHeight = 48f * density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val easing = PathInterpolator(0.2f, 0f, 0f, 1f)
    private var pressFraction = 0f
    private var pressAnimator: ValueAnimator? = null

    init {
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        // 禁用态整体淡出而不是让每一笔半透明绘制，否则圆点与下方轨道重叠处会叠色变深。
        alpha = if (enabled) 1f else DISABLED_ALPHA
        if (!enabled) resetTouch()
        invalidate()
    }

    private fun snapCurrentValue() {
        val snapped = snap(value)
        if (value != snapped) value = snapped else invalidate()
    }

    private fun snap(raw: Float): Float {
        val low = minOf(valueFrom, valueTo)
        val high = maxOf(valueFrom, valueTo)
        val clamped = raw.coerceIn(low, high)
        if (stepSize <= 0f || high <= low) return clamped
        val intervals = ((high - low) / stepSize).roundToInt()
        if (intervals <= 0) return clamped
        val index = ((clamped - low) / stepSize).roundToInt().coerceIn(0, intervals)
        return (((low + index * stepSize) * 1000f).roundToInt() / 1000f).coerceIn(low, high)
    }

    private fun progress(): Float {
        draggingFraction?.let { return it }
        val span = valueTo - valueFrom
        if (span == 0f) return 0f
        return ((value - valueFrom) / span).coerceIn(0f, 1f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = resolveSize(minTouchHeight.roundToInt(), heightMeasureSpec)
        val width = getDefaultSize(suggestedMinimumWidth, widthMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                parent?.requestDisallowInterceptTouchEvent(true)
                animatePress(true)
                updateFromTouch(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) updateFromTouch(event.getX(index))
                return true
            }
            MotionEvent.ACTION_UP -> {
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) updateFromTouch(event.getX(index))
                resetTouch(keepFraction = true)
                onValueChangeFinished?.invoke(value)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                resetTouch()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun resetTouch(keepFraction: Boolean = false) {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        if (!keepFraction) draggingFraction = null
        parent?.requestDisallowInterceptTouchEvent(false)
        animatePress(false)
        invalidate()
    }

    private fun updateFromTouch(x: Float) {
        val usable = (width - 2f * thumbRadius).coerceAtLeast(1f)
        val fraction = ((x - thumbRadius) / usable).coerceIn(0f, 1f)
        draggingFraction = fraction
        val next = snap(valueFrom + fraction * (valueTo - valueFrom))
        if (next != value) {
            value = next
            onValueChange?.invoke(next)
        } else {
            invalidate()
        }
    }

    private fun animatePress(pressed: Boolean) {
        pressAnimator?.cancel()
        pressAnimator = ValueAnimator.ofFloat(pressFraction, if (pressed) 1f else 0f).apply {
            duration = if (pressed) 150L else 220L
            interpolator = easing
            addUpdateListener {
                pressFraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cy = h / 2f
        val left = thumbRadius
        val right = (w - thumbRadius).coerceAtLeast(left)
        val fraction = progress()
        val thumbX = left + (right - left) * fraction

        val inactiveStart = (thumbX + gap).coerceAtMost(right)
        if (inactiveStart < right) {
            trackPaint.color = inactiveColor
            rect.set(inactiveStart, cy - trackHalfHeight, right, cy + trackHalfHeight)
            canvas.drawRoundRect(rect, trackHalfHeight, trackHalfHeight, trackPaint)
        }
        val activeEnd = (thumbX - gap).coerceAtLeast(left)
        if (activeEnd > left) {
            trackPaint.color = activeColor
            rect.set(left, cy - trackHalfHeight, activeEnd, cy + trackHalfHeight)
            canvas.drawRoundRect(rect, trackHalfHeight, trackHalfHeight, trackPaint)
        }

        val intervals = if (stepSize > 0f && valueTo > valueFrom) {
            ((valueTo - valueFrom) / stepSize).roundToInt()
        } else {
            0
        }
        if (intervals in 1..MAX_TICKS) {
            for (i in 0..intervals) {
                val tickX = left + (right - left) * (i.toFloat() / intervals)
                if (abs(tickX - thumbX) < gap + tickRadius) continue
                tickPaint.color = if (tickX < thumbX) activeTickColor else inactiveTickColor
                canvas.drawCircle(tickX, cy, tickRadius, tickPaint)
            }
        }

        if (pressFraction > 0f) {
            haloPaint.color = applyAlpha(thumbColor, 0.12f * pressFraction)
            canvas.drawCircle(thumbX, cy, haloRadius, haloPaint)
        }
        thumbPaint.color = thumbColor
        canvas.drawCircle(thumbX, cy, thumbRadius * (1f + 0.10f * pressFraction), thumbPaint)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            minOf(valueFrom, valueTo),
            maxOf(valueFrom, valueTo),
            value,
        )
        val label = valueLabelProvider?.invoke(value)?.toString().orEmpty()
        if (label.isNotEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                info.stateDescription = label
            } else {
                val base = contentDescription?.toString().orEmpty()
                info.contentDescription = if (base.isEmpty()) label else "$base, $label"
            }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (isEnabled) {
            val delta = when (action) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> stepForAccessibility()
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -stepForAccessibility()
                else -> 0f
            }
            if (delta != 0f) {
                val next = snap(value + delta)
                if (next != value) {
                    value = next
                    onValueChange?.invoke(next)
                    onValueChangeFinished?.invoke(next)
                }
                return true
            }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    private fun stepForAccessibility(): Float =
        if (stepSize > 0f) stepSize else (valueTo - valueFrom) / 20f

    private companion object {
        const val MAX_TICKS = 24
        const val DISABLED_ALPHA = 0.38f
    }
}
