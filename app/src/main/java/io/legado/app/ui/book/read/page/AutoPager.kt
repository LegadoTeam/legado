package io.legado.app.ui.book.read.page

import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import androidx.core.graphics.withClip
import io.legado.app.constant.AppLog
import io.legado.app.constant.PageAnim
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.lib.theme.ThemeStore
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.page.entities.PageDirection
import io.legado.app.utils.canvasrecorder.CanvasRecorderFactory
import io.legado.app.utils.canvasrecorder.recordIfNeeded

/**
 * 自动翻页
 */
class AutoPager(private val readView: ReadView) : Runnable {
    private var progress = 0
    var isRunning = false
        private set
    private var isPausing = false
    private var instantPageTurns = false
    private var scrollOffsetRemain = 0.0
    private var scrollOffset = 0
    private var lastTimeMillis = 0L
    private var canvasRecorder = CanvasRecorderFactory.create()
    private val paint by lazy { Paint() }

    /**
     * 倒计时回调(elapsed: 已流逝秒数, total: 总间隔秒数),仅瞬翻模式触发;null 表示停止
     */
    var countdownListener: ((elapsed: Int?, total: Int) -> Unit)? = null
    private var flipStartElapsed = 0

    fun start() {
        isRunning = true
        instantPageTurns = useInstantPageTurns()
        readView.curPage.upSelectAble(false)
        if (instantPageTurns) {
            flipStartElapsed = 0
            countdownListener?.invoke(0, ReadBookConfig.autoReadSpeed.coerceAtLeast(1))
            startCountdownTick()
        } else {
            paint.color = ThemeStore.accentColor
            lastTimeMillis = SystemClock.uptimeMillis()
            readView.invalidate()
        }
    }

    fun stop() {
        if (!isRunning) {
            return
        }
        isRunning = false
        isPausing = false
        instantPageTurns = false
        flipStartElapsed = 0
        readView.removeCallbacks(this)
        readView.curPage.upSelectAble(AppConfig.textSelectAble)
        countdownListener?.invoke(null, 0)
        readView.invalidate()
        // 清零滚动进度,避免重开沿用上次进度(内部进度在上方已通过 null 通知隐藏)
        reset()
        canvasRecorder.recycle()
    }

    fun pause() {
        if (!isRunning) {
            return
        }
        isPausing = true
        readView.removeCallbacks(this)
    }

    fun resume() {
        if (!isRunning) {
            return
        }
        isPausing = false
        instantPageTurns = useInstantPageTurns()
        if (instantPageTurns) {
            // 暂停恢复时立即同步一次当前进度,不等下一次 tick
            syncCountdown()
            startCountdownTick()
        } else {
            lastTimeMillis = SystemClock.uptimeMillis()
            readView.invalidate()
        }
    }

    fun reset() {
        readView.removeCallbacks(this)
        instantPageTurns = useInstantPageTurns()
        lastTimeMillis = SystemClock.uptimeMillis()
        progress = 0
        scrollOffsetRemain = 0.0
        scrollOffset = 0
        canvasRecorder.invalidate()
        // 仅运行中重置倒计时;stop() 后 reset 只做内部清理,不再发进度(否则进度条复现)
        if (!isRunning) {
            return
        }
        if (instantPageTurns) {
            // 手动翻页后倒计时重新计时,tick 循环继续
            flipStartElapsed = 0
            countdownListener?.invoke(0, ReadBookConfig.autoReadSpeed.coerceAtLeast(1))
            startCountdownTick()
        } else {
            paint.color = ThemeStore.accentColor
        }
    }

    fun upRecorder() {
        canvasRecorder.recycle()
        canvasRecorder = CanvasRecorderFactory.create()
    }

    fun onDraw(canvas: Canvas) {
        if (!isRunning || instantPageTurns) {
            return
        }

        if (readView.isScroll) {
            if (!isPausing) {
                readView.curPage.scroll(-scrollOffset)
                scrollOffset = 0
            }
        } else {
            val bottom = progress
            val width = readView.width

            canvasRecorder.recordIfNeeded(readView.nextPage)
            canvas.withClip(0, 0, width, bottom) {
                canvasRecorder.draw(this)
            }

            canvas.drawRect(
                0f,
                bottom.toFloat() - 1,
                width.toFloat(),
                bottom.toFloat(),
                paint
            )
            if (!isPausing) readView.postInvalidate()
        }

    }

    fun computeOffset() {
        if (!isRunning || isPausing || instantPageTurns) {
            return
        }

        val currentTime = SystemClock.uptimeMillis()
        val elapsedTime = currentTime - lastTimeMillis
        lastTimeMillis = currentTime

        val readTime = ReadBookConfig.autoReadSpeed * 1000.0
        val height = readView.height
        scrollOffsetRemain += height / readTime * elapsedTime
        if (scrollOffsetRemain < 1) {
            return
        }
        scrollOffset = scrollOffsetRemain.toInt()
        this.scrollOffsetRemain -= scrollOffset
        if (!readView.isScroll) {
            progress += scrollOffset
            if (progress >= height) {
                if (!readView.fillPage(PageDirection.NEXT)) {
                    if (isBookEnd()) {
                        // 统一走阅读页停止流程:清理菜单/倒计时监听/屏幕超时
                        readView.callBack.autoPageStop()
                    } else {
                        // 章节未加载,跳过本帧进度,下帧重试
                        AppLog.putDebug("自动翻页等待章节加载")
                        progress = height
                    }
                } else {
                    reset()
                }
            }
        }
    }

    private fun currentElapsed(): Int {
        val total = ReadBookConfig.autoReadSpeed.coerceAtLeast(1)
        return (flipStartElapsed + 1).coerceAtMost(total)
    }

    private fun startCountdownTick() {
        readView.removeCallbacks(this)
        if (isRunning && !isPausing && instantPageTurns) {
            readView.postDelayed(this, 1000L)
        }
    }

    /**
     * 绑定监听器后立即同步当前进度:切入墨水屏时进度条即显示,不等首个秒级 tick
     */
    fun syncCountdown() {
        if (isRunning && !isPausing && instantPageTurns) {
            countdownListener?.invoke(
                flipStartElapsed.coerceIn(0, ReadBookConfig.autoReadSpeed.coerceAtLeast(1)),
                ReadBookConfig.autoReadSpeed.coerceAtLeast(1)
            )
        }
    }

    override fun run() {
        if (!isRunning || isPausing) {
            return
        }

        val total = ReadBookConfig.autoReadSpeed.coerceAtLeast(1)
        if (currentElapsed() >= total) {
            countdownListener?.invoke(total, total)
            // 先归零,防止 fillPage 异步触发 reset 期间重复翻页
            flipStartElapsed = 0
            if (!readView.fillPage(PageDirection.NEXT)) {
                if (isBookEnd()) {
                    // 统一走阅读页停止流程:清理菜单/倒计时监听/屏幕超时
                    readView.callBack.autoPageStop()
                    return
                }
                // 章节未加载:不停止,重置倒计时等下个 tick 重试(快速连按跨章时会撞上)
                AppLog.putDebug("自动翻页等待章节加载,重置倒计时")
                countdownListener?.invoke(0, total)
            }
            // fillPage -> onPageChange -> reset():tick 循环已由 reset 续上
        } else {
            flipStartElapsed = currentElapsed()
            countdownListener?.invoke(flipStartElapsed, total)
        }
        startCountdownTick()
    }

    private fun useInstantPageTurns(): Boolean =
        AppConfig.isEInkMode
                || ReadBook.pageAnim() == PageAnim.ireaderPageAnim
                || ReadBook.pageAnim() == PageAnim.eInkPageAnim

    /**
     * 翻页失败时判断是真书末还是章节未加载:章节交界处 currentChapter/nextChapter 短暂为 null,
     * 快速翻页(音量键连按)时会撞上这个窗口,直接 stop 会误停自动翻页。
     * hasNextChapter() 在替换预览模式下也返回 false,保持原有停止行为。
     */
    private fun isBookEnd(): Boolean = !readView.hasNextChapter()

}
