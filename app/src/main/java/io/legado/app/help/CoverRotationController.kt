package io.legado.app.help

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.widget.image.CircleImageView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 圆形封面的缓慢旋转控制器。
 *
 * 所有书籍、音频听书与沉浸听书共用 [AppConfig.coverRotation] 开关；
 * 播放时匀速旋转，暂停时停在当前角度，关闭开关时平滑转回正角，不做突变。
 */
class CoverRotationController(
    private val cover: View,
    private val isPlaying: () -> Boolean,
    initialAngle: Float = 0f,
    /** 把当前角度发布到 [immersiveAngle]，供被遮挡的另一页封面跟随。 */
    private val publishAngle: Boolean = false,
) {
    private var angle = if (initialAngle.isFinite()) initialAngle else 0f
    private var rotationAnimator: ValueAnimator? = null
    private var settleAnimator: ValueAnimator? = null
    private var rotating = false
    private var rotationEnabled = true
    private var suspended = false
    private var obscured = false

    init {
        applyAngle()
    }

    /** 圆图控件只转内部图像，避免 View 包围盒随角度变化影响共享元素采样。 */
    private fun applyAngle() {
        val circle = cover as? CircleImageView
        if (circle != null) circle.contentRotation = angle else cover.rotation = angle
        if (publishAngle) immersiveAngle = angle
    }

    /** 当前角度，用于打开沉浸听书时做封面过渡的连续衔接。 */
    val currentAngle: Float get() = angle

    /** 共享元素转场期间冻结旋转：避免控制器与转场动画同时驱动同一角度造成卡顿或跳变。 */
    fun setSuspended(value: Boolean) {
        suspended = value
        sync()
    }

    /** 从另一个页面返回时对齐封面角度，并从该角度无缝续转。 */
    fun setAngle(value: Float) {
        if (!value.isFinite()) return
        angle = value
        applyAngle()
        if (!suspended && !obscured && rotationAnimator?.isRunning == true) {
            rotationAnimator?.cancel()
            rotationAnimator = null
            rotating = false
            startRotation()
        }
    }

    /**
     * 控件不可见（浮窗隐藏、被沉浸听书页遮挡）时停掉旋转，重新可见后再从当前角度续转。
     * 与 [setSuspended] 分开：转场期间的冻结优先，这里只处理可见性。
     */
    fun setObscured(value: Boolean) {
        obscured = value
        sync()
    }

    /** 播放状态或偏好发生变化时调用，保持动画状态与设置一致。 */
    fun sync() {
        rotationEnabled = AppConfig.coverRotation
        if (suspended || obscured) {
            rotationAnimator?.cancel()
            rotationAnimator = null
            settleAnimator?.cancel()
            settleAnimator = null
            rotating = false
            return
        }
        if (rotationEnabled && isPlaying()) {
            startRotation()
        } else {
            stopRotation(settleToUpright = !rotationEnabled)
        }
    }

    private fun startRotation() {
        if (rotating && rotationAnimator?.isRunning == true) return
        settleAnimator?.cancel()
        settleAnimator = null
        rotationAnimator?.cancel()
        if (rotationAnimator == null || !rotationAnimator!!.isRunning) {
            // 从当前角度再转一圈，重复首尾视觉重合，循环没有跳变。
            rotationAnimator = ValueAnimator.ofFloat(angle, angle + 360f).apply {
                duration = ROTATION_DURATION_MS
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener {
                    angle = it.animatedValue as Float
                    applyAngle()
                }
            }
        }
        rotating = true
        rotationAnimator?.start()
    }

    private fun stopRotation(settleToUpright: Boolean) {
        rotationAnimator?.cancel()
        rotationAnimator = null
        rotating = false
        if (!settleToUpright) return
        val target = (angle / 360f).roundToInt() * 360f
        val distance = abs(target - angle)
        if (distance < .5f) {
            angle = target
            applyAngle()
            return
        }
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(angle, target).apply {
            duration = (180L + distance / 360f * 260f).toLong().coerceIn(180L, 500L)
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                angle = it.animatedValue as Float
                applyAngle()
            }
            start()
        }
    }

    fun dispose() {
        rotationAnimator?.cancel()
        settleAnimator?.cancel()
        rotationAnimator = null
        settleAnimator = null
        rotating = false
    }

    companion object {
        private const val ROTATION_DURATION_MS = 20_000L
        const val EXTRA_COVER_ROTATION = "coverRotationAngle"

        /**
         * 沉浸听书大封面的当前角度：阅读页小封面在被遮挡期间跟随它，
         * 退出转场开始前两端就已经是同一个角度，不需要在可见时二次写入。
         */
        var immersiveAngle = Float.NaN
    }
}

// getLocationOnScreen maps the rotated origin. Locate the cover from its
// unrotated container so its centre stays fixed as the artwork turns.
internal fun View.coverBoundsOnScreenWithoutRotation(): IntArray {
    val container = parent as? View ?: return intArrayOf(0, 0, 0, 0)
    val bounds = intArrayOf(0, 0, width, height)
    container.getLocationOnScreen(bounds)
    bounds[0] += x.roundToInt() - container.scrollX
    bounds[1] += y.roundToInt() - container.scrollY
    return bounds
}

/**
 * 返回过渡中封面的描边透明度：前 40% 保持不透明，之后用 smoothstep 平滑淡到 0。
 * 两端斜率为 0，所以开始变淡和真正落点都不会突然掉一下，落点正好没有描边。
 */
fun coverBorderFadeAlpha(progress: Float): Float {
    val from = .4f
    if (progress <= from) return 1f
    val u = ((progress - from) / (1f - from)).coerceIn(0f, 1f)
    return 1f - u * u * (3f - 2f * u)
}
