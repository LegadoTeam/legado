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
 *
 * 手势走标准 ViewGroup 拦截链路（onInterceptTouchEvent + onTouchEvent）：
 * 先放行 DOWN，MOVE 阶段判定方向；横向达标才拦截并让子 View 收到 CANCEL，
 * 避免子 View（字幕列表 / 歌词 View）已持有触摸后容器在 dispatch 层抢不回手势。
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
    // 横向切页阈值固定 36dp（px 按密度换算），不按触摸 slop 浮动，避免轻扫/误滑口径改变
    private val horizontalThreshold = 36f * context.resources.displayMetrics.density
    private var swipeAllowed = false
    private var downX = 0f
    private var downY = 0f
    private var deciding = true
    /** 本手势已被容器接管（拦截了子 View 的触摸），后续 MOVE/UP 由 onTouchEvent 处理。 */
    private var intercepted = false
    /** 本手势已完成一次切页，后续 MOVE 帧不再重复 setCurrentItem。 */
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

    /** 判定本次移动是否以横向为主且达到切页阈值；达标返回 true。 */
    private fun isHorizontalSwipe(e: MotionEvent): Boolean {
        val dx = e.x - downX
        val dy = e.y - downY
        val absX = abs(dx)
        val absY = abs(dy)
        // 纵向为主：本手势不再考虑左右切页，交还给子 View 滚动字幕
        if (absY > touchSlop && absY >= absX * 1.1f) {
            deciding = false
            return false
        }
        return absX >= horizontalThreshold && absX > absY * 1.2f
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (!swipeAllowed) return super.onInterceptTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                deciding = true
                intercepted = false
                swipeConsumed = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!intercepted && deciding && isHorizontalSwipe(e)) {
                    intercepted = true
                    cancelChildTouch()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resetGesture()
        }
        return super.onInterceptTouchEvent(e)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!swipeAllowed) return super.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                deciding = true
                intercepted = false
                swipeConsumed = false
                // 子 View 不消费 DOWN 时（新 UI 封面页无可滚子 View），由容器持有后续手势，
                // 否则 MOVE 不会再回到容器，封面页横向滑动无法切页。
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!swipeConsumed) {
                    // intercepted：已在 onIntercept 接管，方向当时已判定，按当前位移方向切页；
                    // 否则是容器自持有（DOWN 被容器消费），再做一次达标判定。
                    val shouldPage = intercepted || (deciding && isHorizontalSwipe(e))
                    if (shouldPage) {
                        deciding = false
                        cancelChildTouch()
                        val target = currentItem + if (e.x - downX < 0f) 1 else -1
                        if (target in 0..1) {
                            setCurrentItem(target, true)
                            swipeConsumed = true
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resetGesture()
        }
        return true
    }

    private fun resetGesture() {
        deciding = false
        intercepted = false
        swipeConsumed = false
    }
}
