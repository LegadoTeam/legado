package io.legado.app.help

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import io.legado.app.ui.widget.image.CircleImageView

/**
 * 纯圆形封面过渡：先一次性算好起止两个圆形在容器中的中心与直径，
 * 动画只插值位移与等比缩放，不做逐帧布局、不插值旋转角度。
 * 圆形封面在过渡期间保持当前角度不变，结束后由调用方从该角度继续旋转。
 */
object CircleCoverTransition {

    /** [fromScreen] / [toScreen] 均为屏幕坐标 [left, top, width, height]。 */
    fun animate(
        container: ViewGroup,
        drawable: Drawable?,
        fromScreen: IntArray,
        toScreen: IntArray,
        angle: Float,
        onFirstFrame: (() -> Unit)? = null,
        onEnd: () -> Unit,
    ): Animator? {
        if (fromScreen.size != 4 || toScreen.size != 4) return null
        val fromSize = minOf(fromScreen[2], fromScreen[3])
        val toSize = minOf(toScreen[2], toScreen[3])
        if (fromSize <= 0 || toSize <= 0) return null
        val containerPos = intArrayOf(0, 0)
        container.getLocationOnScreen(containerPos)
        val fromCenterX = fromScreen[0] + fromScreen[2] / 2f - containerPos[0]
        val fromCenterY = fromScreen[1] + fromScreen[3] / 2f - containerPos[1]
        val toCenterX = toScreen[0] + toScreen[2] / 2f - containerPos[0]
        val toCenterY = toScreen[1] + toScreen[3] / 2f - containerPos[1]
        val startLeft = fromCenterX - fromSize / 2f
        val startTop = fromCenterY - fromSize / 2f
        val targetScale = toSize.toFloat() / fromSize
        // 无 gravity 的子 View 会按容器的 padding 落位，用 translation 补偿，保证屏幕坐标对得上
        val padX = container.paddingLeft.toFloat()
        val padY = container.paddingTop.toFloat()
        val ghost = CircleImageView(container.context).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            setImageDrawable(drawable)
            layoutParams = FrameLayout.LayoutParams(fromSize, fromSize)
            translationX = startLeft - padX
            translationY = startTop - padY
            rotation = angle
            pivotX = fromSize / 2f
            pivotY = fromSize / 2f
        }
        container.addView(ghost)
        var firstFrame = true
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION_MS
            // 与 5 点前的实现保持同一条曲线：起步加速、收尾平顺，全程连贯不顿
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener {
                // 第一帧圆形已经在原位置画出来了，这时才让原封面让位，避免中间闪白
                if (firstFrame) {
                    firstFrame = false
                    onFirstFrame?.invoke()
                }
                val t = it.animatedValue as Float
                // 缩放以中心为支点，因此必须插值中心位置，再减去未缩放时的半宽
                val centerX = fromCenterX + (toCenterX - fromCenterX) * t
                val centerY = fromCenterY + (toCenterY - fromCenterY) * t
                ghost.translationX = centerX - fromSize / 2f - padX
                ghost.translationY = centerY - fromSize / 2f - padY
                val scale = 1f + (targetScale - 1f) * t
                ghost.scaleX = scale
                ghost.scaleY = scale
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    container.removeView(ghost)
                    onEnd()
                }

                override fun onAnimationCancel(animation: Animator) {
                    container.removeView(ghost)
                }
            })
            start()
        }
    }

    /** 取 View 在屏幕中的 [left, top, width, height]。 */
    fun screenBounds(view: View): IntArray {
        val location = intArrayOf(0, 0)
        view.getLocationOnScreen(location)
        return intArrayOf(location[0], location[1], view.width, view.height)
    }

    private const val DURATION_MS = 320L
}
