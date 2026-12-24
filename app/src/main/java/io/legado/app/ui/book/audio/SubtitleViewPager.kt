package io.legado.app.ui.book.audio

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlin.math.abs

/**
 * 封面与完整字幕的分页容器：只有明确的横向滑动才会切页，
 * 竖向滑动交给字幕列表处理，避免轻微横移打断上下滚动。
 * ViewPager2 为 final 类，故用容器代理其触摸手势与分页接口。
 */
class SubtitleViewPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val viewPager = ViewPager2(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        isUserInputEnabled = false
    }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val horizontalThreshold = 36f * context.resources.displayMetrics.density
    private var swipeAllowed = false
    private var downX = 0f
    private var downY = 0f
    private var deciding = true
    private var swipeConsumed = false

    init {
        addView(viewPager)
    }

    var adapter: RecyclerView.Adapter<*>?
        get() = viewPager.adapter
        set(value) {
            viewPager.adapter = value
        }

    var offscreenPageLimit: Int
        get() = viewPager.offscreenPageLimit
        set(value) {
            viewPager.offscreenPageLimit = value
        }

    val currentItem: Int get() = viewPager.currentItem

    fun setCurrentItem(item: Int, smoothScroll: Boolean) {
        viewPager.setCurrentItem(item, smoothScroll)
    }

    fun addOnPageChangeCallback(callback: ViewPager2.OnPageChangeCallback) {
        viewPager.registerOnPageChangeCallback(callback)
    }

    /** 横向手势接管前取消子 View 正在进行的拖拽，避免 LyricViewX 选中横线与百分比残留。 */
    private fun cancelChildTouch() {
        val now = SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, downX, downY, 0).apply {
            viewPager.dispatchTouchEvent(this)
            recycle()
        }
    }

    /** 无字幕时禁止切页；有字幕时仍需横向位移达到阈值才切换。 */
    fun setSwipeAllowed(allowed: Boolean) {
        swipeAllowed = allowed
        // 关闭 ViewPager2 自身触摸拖拽，由本容器按方向锁定后做程序化切页，
        // 避免内部横向 RecyclerView 因轻微横移抢走竖向滚动手势。
        viewPager.isUserInputEnabled = false
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                deciding = true
                swipeConsumed = false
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
                        cancelChildTouch()
                        val target = currentItem + if (dx < 0f) 1 else -1
                        if (target in 0..1) setCurrentItem(target, true)
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                deciding = false
                if (swipeConsumed) {
                    swipeConsumed = false
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
