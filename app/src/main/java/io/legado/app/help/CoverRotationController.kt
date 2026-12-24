package io.legado.app.help

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import io.legado.app.help.config.AppConfig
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
) {
    private var angle = if (initialAngle.isFinite()) initialAngle else 0f
    private var rotationAnimator: ValueAnimator? = null
    private var settleAnimator: ValueAnimator? = null
    private var rotating = false
    private var rotationEnabled = true
    private var suspended = false

    init {
        cover.rotation = angle
    }

    /** 当前角度，用于打开沉浸听书时做封面过渡的连续衔接。 */
    val currentAngle: Float get() = angle

    /** 共享元素转场期间冻结旋转：避免控制器与转场动画同时驱动同一角度造成卡顿或跳变。 */
    fun setSuspended(value: Boolean) {
        suspended = value
        if (value) {
            rotationAnimator?.cancel()
            rotationAnimator = null
            settleAnimator?.cancel()
            settleAnimator = null
            rotating = false
        } else {
            sync()
        }
    }

    /** 从另一个页面返回时恢复该页面封面的旋转角度。 */
    fun setAngle(value: Float) {
        if (!value.isFinite()) return
        angle = value
        cover.rotation = angle
    }

    /**
     * 共享元素转场前把封面平滑归正到最近的 360° 整数倍并暂停旋转。
     * 旋转角归正后封面外接框与 View bounds 重合，避免转场缩放时越界乱跳；
     * 调用方在转场结束后通过 [setSuspended] false 恢复旋转。
     */
    fun settleToUpright(onSettled: (Float) -> Unit = {}) {
        rotationAnimator?.cancel()
        rotationAnimator = null
        settleAnimator?.cancel()
        settleAnimator = null
        rotating = false
        // 直接置位，避免 setSuspended(true) 取消正在进行的归正动画
        suspended = true
        val target = (angle / 360f).roundToInt() * 360f
        val distance = abs(target - angle)
        if (distance < .5f) {
            angle = target
            cover.rotation = angle
            onSettled(angle)
            return
        }
        settleAnimator = ValueAnimator.ofFloat(angle, target).apply {
            duration = (160L + distance / 360f * 180f).toLong().coerceIn(160L, 340L)
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                angle = it.animatedValue as Float
                cover.rotation = angle
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    angle = target
                    cover.rotation = angle
                    settleAnimator = null
                    onSettled(angle)
                }

                override fun onAnimationCancel(animation: Animator) {
                    settleAnimator = null
                }
            })
            start()
        }
    }

    /** 播放状态或偏好发生变化时调用，保持动画状态与设置一致。 */
    fun sync() {
        rotationEnabled = AppConfig.coverRotation
        if (suspended) {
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
                    cover.rotation = angle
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
            cover.rotation = angle
            return
        }
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(angle, target).apply {
            duration = (180L + distance / 360f * 260f).toLong().coerceIn(180L, 500L)
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                angle = it.animatedValue as Float
                cover.rotation = angle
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
    }
}
