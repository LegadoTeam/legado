package io.legado.app.ui.book.audio.quality

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import io.legado.app.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 复刻 MD3 AnimatedPlayPauseButton：72dp 容器（暂停为正圆，播放为 8 瓣花形 + 旋转 30°）+
 * 36dp 图标（播放/暂停 5 点轮廓 morph + 90° 旋转），容器/图标颜色 300ms FastOutSlowIn 渐变。
 */
class QualityPlayPauseButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val containerPath = Path()
    private val iconPath = Path()
    private val easing = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private var progress = 0f
    private var playing = false
    private var containerColor = Color.WHITE
    private var contentColor = Color.BLACK
    private var colors: QualityColors? = null
    private var animator: ValueAnimator? = null
    private var loadingAnimator: ValueAnimator? = null
    private var loading = false
    private var loadingAngle = 0f
    private val density = resources.displayMetrics.density

    init {
        // 取色完成前先用 fallback 色板，避免首帧白底黑图标
        bindColors(QualityScheme.build(QualityScheme.FALLBACK_SEED, io.legado.app.help.config.AppConfig.isNightTheme))
        updateAccessibility()
    }

    /** MD3 AnimatedPlayPauseButton 的加载态：56dp / 3dp 圆形进度，颜色随 contentColor。 */
    fun setLoading(value: Boolean) {
        if (loading == value) return
        loading = value
        updateAccessibility()
        loadingAnimator?.cancel()
        loadingAnimator = null
        if (value) startLoadingAnimator()
        invalidate()
    }

    private fun startLoadingAnimator() {
        loadingAnimator?.cancel()
        loadingAnimator = ValueAnimator.ofFloat(loadingAngle, loadingAngle + 360f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                loadingAngle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun bindColors(value: QualityColors?) {
        colors = value
        if (animator?.isRunning != true) applyColors(progress)
        invalidate()
    }

    fun setPlaying(playing: Boolean, animate: Boolean) {
        this.playing = playing
        updateAccessibility()
        val target = if (playing) 1f else 0f
        animator?.cancel()
        if (!animate || progress == target) {
            progress = target
            applyColors(target)
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 300L
            interpolator = easing
            addUpdateListener {
                progress = it.animatedValue as Float
                applyColors(progress)
                invalidate()
            }
            start()
        }
    }

    private fun applyColors(p: Float) {
        val c = colors ?: return
        containerColor = lerpArgb(c.secondaryContainer, c.primaryContainer, p)
        contentColor = lerpArgb(c.onSecondaryContainer, c.onPrimaryContainer, p)
    }

    private fun updateAccessibility() {
        val desc = context.getString(when {
            loading -> R.string.is_loading
            playing -> R.string.pause
            else -> R.string.audio_play
        })
        if (contentDescription != desc) contentDescription = desc
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val state = when {
                loading -> context.getString(R.string.is_loading)
                playing -> context.getString(R.string.audio_play_t)
                else -> null
            }
            if (stateDescription != state) stateDescription = state
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Button::class.java.name
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val radius = minOf(w, h) / 2f
        buildContainer(cx, cy, radius, progress)
        paint.color = containerColor
        canvas.drawPath(containerPath, paint)

        val iconScale = minOf(w, h) / 42f
        buildIcon(iconScale, progress)
        paint.color = contentColor
        canvas.save()
        canvas.rotate(90f * progress, cx, cy)
        canvas.translate(cx - 12f * iconScale, cy - 12f * iconScale)
        canvas.drawPath(iconPath, paint)
        canvas.restore()

        if (loading) {
            // 圈半径随当前按钮尺寸自适应：48dp 紧凑行与 72dp 两行态都不超出按钮轮廓
            val stroke = 3f * density
            val r = (minOf(w, h) / 2f - stroke - 2f * density).coerceAtLeast(4f * density)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.strokeCap = Paint.Cap.BUTT
            paint.color = contentColor
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, loadingAngle, 90f, false, paint)
            paint.style = Paint.Style.FILL
        }
    }

    private fun buildContainer(cx: Float, cy: Float, radius: Float, p: Float) {
        containerPath.reset()
        val baseRadius = radius * (1f - 0.055f * p)
        val lobe = radius * 0.055f * p
        val rotation = 30f * p / 180f * PI.toFloat()
        val samples = 128
        for (i in 0..samples) {
            val sourceAngle = i.toFloat() / samples * 2f * PI.toFloat() - PI.toFloat() / 2f
            val angle = sourceAngle + rotation
            val r = baseRadius + lobe * cos(8f * sourceAngle)
            val x = cx + r * cos(angle)
            val y = cy + r * sin(angle)
            if (i == 0) containerPath.moveTo(x, y) else containerPath.lineTo(x, y)
        }
        containerPath.close()
    }

    private fun buildIcon(scale: Float, p: Float) {
        iconPath.reset()
        for (sub in 0 until 2) {
            val from = PLAY_POINTS[sub]
            val to = PAUSE_POINTS[sub]
            for (i in from.indices) {
                val x = (from[i][0] + (to[i][0] - from[i][0]) * p) * scale
                val y = (from[i][1] + (to[i][1] - from[i][1]) * p) * scale
                if (i == 0) iconPath.moveTo(x, y) else iconPath.lineTo(x, y)
            }
            iconPath.close()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 新老切换会 reparent 本视图：onDetachedFromWindow 取消了动画但 loading 仍为 true，
        // 重新 attach 后若仍处加载态，直接续转，避免出现「圆圈在但不动」。
        if (loading && loadingAnimator?.isRunning != true) startLoadingAnimator()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        loadingAnimator?.cancel()
        loadingAnimator = null
        super.onDetachedFromWindow()
    }

    companion object {
        private val PLAY_POINTS = arrayOf(
            arrayOf(floatArrayOf(8f, 5f), floatArrayOf(8f, 12f), floatArrayOf(19f, 12f), floatArrayOf(19f, 12f), floatArrayOf(8f, 5f)),
            arrayOf(floatArrayOf(8f, 12f), floatArrayOf(8f, 19f), floatArrayOf(19f, 12f), floatArrayOf(19f, 12f), floatArrayOf(8f, 12f)),
        )
        private val PAUSE_POINTS = arrayOf(
            arrayOf(floatArrayOf(5f, 6f), floatArrayOf(5f, 10f), floatArrayOf(19f, 10f), floatArrayOf(19f, 6f), floatArrayOf(5f, 6f)),
            arrayOf(floatArrayOf(5f, 14f), floatArrayOf(5f, 18f), floatArrayOf(19f, 18f), floatArrayOf(19f, 14f), floatArrayOf(5f, 14f)),
        )
    }
}
