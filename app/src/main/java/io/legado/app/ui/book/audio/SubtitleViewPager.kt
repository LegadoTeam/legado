package io.legado.app.ui.book.audio

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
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
    private val coverHorizontalThreshold = 24f * context.resources.displayMetrics.density
    private var swipeAllowed = false
    private var downX = 0f
    private var downY = 0f
    private var deciding = true
    private var swipeConsumed = false
    /** 触点是否落在 LyricViewX 内：只有该区老 UI 才有上下拖拽，需严格竖向优先。 */
    private var downInLyricArea = false
    private val lyricRect = Rect()
    private var lyricView: View? = null

    fun bindLyricView(view: View?) {
        lyricView = view
    }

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
                // 拖动条上方整块区域都可左右滑；仅 LyricViewX 内需要保留老 UI 的上下拖拽
                val lv = lyricView
                downInLyricArea = lv != null && lv.visibility == View.VISIBLE &&
                    lv.getGlobalVisibleRect(lyricRect) &&
                    lyricRect.contains(event.rawX.toInt(), event.rawY.toInt())
            }

            MotionEvent.ACTION_MOVE -> {
                if (swipeConsumed) return true
                if (swipeAllowed && deciding) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val absX = abs(dx)
                    val absY = abs(dy)
                    // 歌词拖拽区严格竖向优先（保证老 UI 上下滑动不受影响）；
                    // 圆形/封面区放宽横向判定，让拖动条上方任意位置都能顺滑左右切页。
                    val verticalRatio = if (downInLyricArea) 1.1f else 2f
                    val horizontalRatio = if (downInLyricArea) 1.2f else 0.8f
                    val hThreshold = if (downInLyricArea) horizontalThreshold else coverHorizontalThreshold
                    if (absY > touchSlop * (if (downInLyricArea) 1f else 1.5f) && absY >= absX * verticalRatio) {
                        // 竖向为主：本手势不再考虑左右切页，交给子View滚动字幕
                        deciding = false
                    } else if (absX >= hThreshold && absX > absY * horizontalRatio) {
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
