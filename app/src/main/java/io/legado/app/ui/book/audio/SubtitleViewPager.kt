package io.legado.app.ui.book.audio

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.viewpager2.widget.ViewPager2
import kotlin.math.abs

/**
 * 封面与完整字幕的分页容器：只有明确的横向滑动才会切页，
 * 竖向滑动交给字幕列表处理，避免轻微横移打断上下滚动。
 */
class SubtitleViewPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewPager2(context, attrs) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val horizontalThreshold = 36f * context.resources.displayMetrics.density
    private var swipeAllowed = false
    private var downX = 0f
    private var downY = 0f
    private var deciding = true
    private var swipeConsumed = false

    /** 无字幕时禁止切页；有字幕时仍需横向位移达到阈值才切换。 */
    fun setSwipeAllowed(allowed: Boolean) {
        swipeAllowed = allowed
        // 始终关闭 ViewPager2 自身的触摸拖拽，改由本类按方向锁定后做程序化切页，
        // 这样内部横向 RecyclerView 不会因几个像素的横移抢走竖向滚动手势。
        isUserInputEnabled = false
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                deciding = true
                swipeConsumed = false
                isUserInputEnabled = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (swipeConsumed) return true
                if (swipeAllowed && deciding) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val absX = abs(dx)
                    val absY = abs(dy)
                    if (absY > touchSlop && absY >= absX * 1.1f) {
                        // 竖向为主：本手势不再考虑左右切页，交给子View滚动字幕
                        deciding = false
                    } else if (absX >= horizontalThreshold && absX > absY * 1.2f) {
                        deciding = false
                        swipeConsumed = true
                        val target = currentItem + if (dx < 0f) 1 else -1
                        if (target in 0..1) setCurrentItem(target, true)
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                deciding = false
                isUserInputEnabled = false
                if (swipeConsumed) {
                    swipeConsumed = false
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
