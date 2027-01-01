package io.legado.app.ui.book.read.page.delegate

import android.graphics.Canvas
import android.view.MotionEvent
import android.view.VelocityTracker
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isImage
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.FollowPointerTracker
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.provider.ChapterProvider

class ScrollPageDelegate(readView: ReadView) : PageDelegate(readView) {

    // 滑动追踪的时间
    private val velocityDuration = 1000

    //速度追踪器
    private val mVelocity: VelocityTracker = VelocityTracker.obtain()
    private val pointers = FollowPointerTracker()
    private val slopSquare get() = readView.pageSlopSquare2

    var noAnim: Boolean = false

    override fun onAnimStart(animationSpeed: Int) {
        readView.onScrollAnimStart()
        //惯性滚动
        mVelocity.computeCurrentVelocity(velocityDuration)
        fling(
            0, touchY.toInt(), 0, mVelocity.getYVelocity(pointers.activeId).toInt(),
            0, 0, -10 * viewHeight, 10 * viewHeight
        )
    }

    override fun onAnimStop() {
        readView.onScrollAnimStop()
    }

    override fun onTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                abortAnim()
                mVelocity.clear()
                pointers.begin(event.getPointerId(0))
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                pointers.pointerDown(event.getPointerId(event.actionIndex))
                rebase(event, event.actionIndex)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (pointers.pointerUp(event.getPointerId(event.actionIndex))) {
                    val index = event.findPointerIndex(pointers.activeId)
                    if (index >= 0) rebase(event, index)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                onScroll(event)
            }

            MotionEvent.ACTION_UP -> {
                onAnimStart(readView.defaultAnimationSpeed)
                pointers.clear()
            }

            MotionEvent.ACTION_CANCEL -> {
                pointers.clear()
                abortAnim()
            }
        }
    }

    private fun rebase(event: MotionEvent, index: Int) {
        // 交接时从新手指的当前位置继续滚动，速度也从这里重新采样。
        mVelocity.clear()
        readView.setStartPoint(event.getX(index), event.getY(index), false)
    }

    override fun onScroll() {
        curPage.scroll((touchY - lastY).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        // nothing
    }

    private fun onScroll(event: MotionEvent) {
        val index = event.findPointerIndex(pointers.activeId)
        if (index < 0) {
            // 遗漏了抬指事件时，先重新定位，避免把两指之间的距离计入滚动。
            pointers.begin(event.getPointerId(0))
            rebase(event, 0)
            return
        }
        mVelocity.addMovement(event)
        val pointX = event.getX(index)
        val pointY = event.getY(index)
        if (isMoved || readView.isLongScreenShot()) {
            readView.setTouchPoint(pointX, pointY, false)
        }
        if (!isMoved) {
            val deltaX = (pointX - startX).toInt()
            val deltaY = (pointY - startY).toInt()
            val distance = deltaX * deltaX + deltaY * deltaY
            isMoved = distance > slopSquare
            if (isMoved) {
                readView.markReadPositionChanged()
                readView.setStartPoint(pointX, pointY, false)
            }
        }
        if (isMoved) {
            isRunning = true
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            readView.setTouchPoint(scroller.currX.toFloat(), scroller.currY.toFloat(), false)
        } else if (isStarted) {
            onAnimStop()
            stopScroll()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mVelocity.recycle()
    }

    override fun abortAnim() {
        readView.onScrollAnimStop()
        isStarted = false
        isMoved = false
        isRunning = false
        if (!scroller.isFinished) {
            readView.isAbortAnim = true
            scroller.abortAnimation()
        } else {
            readView.isAbortAnim = false
        }
    }

    override fun nextPageByAnim(animationSpeed: Int) {
        if (readView.isAbortAnim) {
            readView.isAbortAnim = false
            return
        }
        if (noAnim) {
            curPage.scroll(calcNextPageOffset())
            return
        }
        readView.setStartPoint(0f, 0f, false)
        startScroll(0, 0, 0, calcNextPageOffset(), animationSpeed)
    }

    override fun prevPageByAnim(animationSpeed: Int) {
        if (readView.isAbortAnim) {
            readView.isAbortAnim = false
            return
        }
        readView.autoPager.onManualScrollPrev()
        if (noAnim) {
            curPage.scroll(calcPrevPageOffset())
            return
        }
        readView.setStartPoint(0f, 0f, false)
        startScroll(0, 0, 0, calcPrevPageOffset(), animationSpeed)
    }

    /**
     * 计算点击翻页保留一行的滚动距离
     * 图片页使用可视高度作为滚动距离
     */
    private fun calcNextPageOffset(): Int {
        val visibleHeight = ChapterProvider.visibleHeight
        val book = ReadBook.book
        if (book == null || book.isImage) {
            return -visibleHeight
        }
        val visiblePage = readView.getCurVisiblePage()
        val isTextStyle = book.getImageStyle().equals(Book.imgStyleText, true)
        if (!isTextStyle && visiblePage.hasImageOrEmpty()) {
            return -visibleHeight
        }
        // Within a row lines follow reading order. The right cell can be shorter than the left.
        val lastLineTop = if (visiblePage.hasTableRows) {
            visiblePage.lines.maxOf { it.lineTop }
        } else visiblePage.lines.lastOrNull()?.lineTop ?: return -visibleHeight
        val offset = lastLineTop.toInt() - ChapterProvider.paddingTop
        return -offset
    }

    private fun calcPrevPageOffset(): Int {
        val visibleHeight = ChapterProvider.visibleHeight
        val book = ReadBook.book
        if (book == null || book.isImage) {
            return visibleHeight
        }
        val visiblePage = readView.getCurVisiblePage()
        val isTextStyle = book.getImageStyle().equals(Book.imgStyleText, true)
        if (!isTextStyle && visiblePage.hasImageOrEmpty()) {
            return visibleHeight
        }
        val firstLineBottom = if (visiblePage.hasTableRows) {
            visiblePage.lines.minOf { it.lineBottom }
        } else visiblePage.lines.firstOrNull()?.lineBottom ?: return visibleHeight
        val offset = visibleHeight - (firstLineBottom.toInt() - ChapterProvider.paddingTop)
        return offset
    }
}
