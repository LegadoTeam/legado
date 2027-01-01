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
import io.legado.app.ui.book.read.page.entities.TextPage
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
    private var isEInkMode = false
    private var scrollOffsetRemain = 0.0
    private var scrollOffset = 0
    private var lastTimeMillis = 0L
    private var isAdaptivePaging = false
    private var sessionBaseSeconds = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
    private var syncedAutoReadSpeed = sessionBaseSeconds
    private var pendingPageDirection: PageDirection? = null
    private var pendingMoveWasAutomatic = false
    private var isFillingAutomaticPage = false
    private var currentPageIdentity: AutoPageIdentity? = null
    private var currentPageMetrics: AutoPageContentMetrics? = null
    private val pageTiming = AutoPageTiming()
    private var canvasRecorder = CanvasRecorderFactory.create()
    private val paint by lazy { Paint() }

    /**
     * 倒计时回调(elapsed: 已流逝秒数, total: 总间隔秒数),仅瞬翻模式触发;null 表示停止
     */
    var countdownListener: ((elapsed: Int?, total: Int) -> Unit)? = null

    fun start() {
        if (isRunning) return
        isRunning = true
        instantPageTurns = useInstantPageTurns()
        isEInkMode = AppConfig.isEInkMode
        // E-ink advances by timed page turns even when the selected page animation is scroll.
        isAdaptivePaging = isEInkMode || !readView.isScroll
        sessionBaseSeconds = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
        syncedAutoReadSpeed = sessionBaseSeconds
        pendingPageDirection = null
        pendingMoveWasAutomatic = false
        isFillingAutomaticPage = false
        currentPageIdentity = null
        currentPageMetrics = null
        pageTiming.clear()
        readView.curPage.upSelectAble(false)
        val now = SystemClock.uptimeMillis()
        beginCurrentPage(now)
        if (instantPageTurns) {
            syncCountdown()
            startCountdownTick()
        } else {
            paint.color = ThemeStore.accentColor
            lastTimeMillis = now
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
        isEInkMode = false
        isAdaptivePaging = false
        pendingPageDirection = null
        pendingMoveWasAutomatic = false
        isFillingAutomaticPage = false
        currentPageIdentity = null
        currentPageMetrics = null
        readView.removeCallbacks(this)
        readView.curPage.upSelectAble(AppConfig.textSelectAble)
        countdownListener?.invoke(null, 0)
        readView.invalidate()
        progress = 0
        scrollOffsetRemain = 0.0
        scrollOffset = 0
        pageTiming.clear()
        canvasRecorder.invalidate()
        canvasRecorder.recycle()
    }

    fun pause() {
        if (!isRunning) {
            return
        }
        if (isPausing) return
        isPausing = true
        pageTiming.pause(SystemClock.uptimeMillis())
        readView.removeCallbacks(this)
    }

    /** Opening a reading menu during active auto-paging signals the user had not finished reading. */
    fun onMenuShow() {
        if (!isRunning || isPausing) {
            return
        }
        val now = SystemClock.uptimeMillis()
        isPausing = true
        pageTiming.pause(now)
        readView.removeCallbacks(this)
        applyExternalSpeedOverrideIfNeeded()
        if (isAdaptivePaging) {
            if (pageTiming.slowDownForMenu(sessionBaseSeconds)) {
                syncLearnedSpeedToConfig()
            }
        } else {
            slowDownScrollSpeed()
        }
    }

    /** Manual previous-page scroll tap/key in scroll mode slows down auto-page speed as well. */
    fun onManualScrollPrev() {
        if (!isRunning || !readView.isScroll) return
        applyExternalSpeedOverrideIfNeeded()
        if (isAdaptivePaging) {
            if (pageTiming.slowDown(sessionBaseSeconds)) {
                syncLearnedSpeedToConfig()
            }
            if (!isPausing && instantPageTurns) {
                syncCountdown()
                startCountdownTick()
            }
        } else {
            slowDownScrollSpeed()
        }
    }

    /** Explicit user slider change in AutoReadDialog overrides learned pace immediately. */
    fun onConfiguredSpeedChanged(speedSeconds: Int) {
        val configuredSeconds = speedSeconds.coerceIn(1, 120)
        sessionBaseSeconds = configuredSeconds
        syncedAutoReadSpeed = configuredSeconds
        if (!isRunning || !isAdaptivePaging) return
        pageTiming.resetLearning()
        reestimateCurrentPageDuration()
        if (!isPausing) {
            if (instantPageTurns) {
                syncCountdown()
                startCountdownTick()
            } else {
                lastTimeMillis = SystemClock.uptimeMillis()
                readView.invalidate()
            }
        }
    }

    fun resume() {
        if (!isRunning) {
            return
        }
        if (!isPausing) return
        isPausing = false
        val now = SystemClock.uptimeMillis()
        pageTiming.resume(now)
        if (syncPagingMode(now)) return
        applyExternalSpeedOverrideIfNeeded()
        instantPageTurns = useInstantPageTurns()
        if (instantPageTurns) {
            syncCountdown()
            startCountdownTick()
        } else {
            lastTimeMillis = now
            readView.invalidate()
        }
    }

    fun reset() {
        val now = SystemClock.uptimeMillis()
        readView.removeCallbacks(this)
        val currentEInkMode = AppConfig.isEInkMode
        val currentAdaptivePaging = currentEInkMode || !readView.isScroll
        val currentInstantPageTurns = useInstantPageTurns()
        val modeChanged = currentEInkMode != isEInkMode ||
                currentAdaptivePaging != isAdaptivePaging ||
                currentInstantPageTurns != instantPageTurns
        isEInkMode = currentEInkMode
        isAdaptivePaging = currentAdaptivePaging
        instantPageTurns = currentInstantPageTurns
        progress = 0
        scrollOffsetRemain = 0.0
        scrollOffset = 0
        canvasRecorder.invalidate()
        if (modeChanged) {
            sessionBaseSeconds = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
            syncedAutoReadSpeed = sessionBaseSeconds
            pageTiming.resetLearning()
        }
        if (!isRunning) {
            return
        }
        beginCurrentPage(now)
        if (instantPageTurns) {
            syncCountdown()
            startCountdownTick()
        } else {
            paint.color = ThemeStore.accentColor
            lastTimeMillis = now
            readView.invalidate()
        }
    }

    fun onPageMoveStarted(direction: PageDirection) {
        if (isRunning) {
            pendingPageDirection = direction
            pendingMoveWasAutomatic = isFillingAutomaticPage
        }
    }

    fun onPageMoveFailed() {
        pendingPageDirection = null
        pendingMoveWasAutomatic = false
    }

    /** Handles both successful turns and page-change callbacks emitted after layout refreshes. */
    fun onPageChanged() {
        if (!isRunning) {
            pendingPageDirection = null
            pendingMoveWasAutomatic = false
            progress = 0
            scrollOffsetRemain = 0.0
            scrollOffset = 0
            canvasRecorder.invalidate()
            return
        }

        val now = SystemClock.uptimeMillis()
        val direction = pendingPageDirection
        val moveWasAutomatic = pendingMoveWasAutomatic
        pendingPageDirection = null
        pendingMoveWasAutomatic = false
        if (direction == null) {
            onCurrentPageContentChanged()
            return
        }
        readView.removeCallbacks(this)

        val configuredSeconds = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
        val currentEInkMode = AppConfig.isEInkMode
        val currentAdaptivePaging = currentEInkMode || !readView.isScroll
        val currentInstantPageTurns = useInstantPageTurns()
        val modeChanged = currentEInkMode != isEInkMode || currentAdaptivePaging != isAdaptivePaging ||
                currentInstantPageTurns != instantPageTurns
        val baseChanged = configuredSeconds != syncedAutoReadSpeed
        if (isAdaptivePaging && !modeChanged && !baseChanged) {
            if (pageTiming.learnFromPageLeave(direction, moveWasAutomatic, now, sessionBaseSeconds)) {
                syncLearnedSpeedToConfig()
            }
        }
        if (modeChanged || baseChanged) {
            sessionBaseSeconds = configuredSeconds
            syncedAutoReadSpeed = configuredSeconds
            pageTiming.resetLearning()
        }
        isEInkMode = currentEInkMode
        isAdaptivePaging = currentAdaptivePaging
        instantPageTurns = currentInstantPageTurns

        progress = 0
        scrollOffsetRemain = 0.0
        scrollOffset = 0
        canvasRecorder.invalidate()
        beginCurrentPage(now)

        if (instantPageTurns) {
            syncCountdown()
            startCountdownTick()
        } else {
            lastTimeMillis = now
            readView.invalidate()
        }
    }

    /** Restart the page estimate after content is replaced without a directional turn. */
    fun onCurrentPageContentChanged() {
        if (!isRunning) return
        val now = SystemClock.uptimeMillis()
        if (syncPagingMode(now)) return
        if (!isAdaptivePaging) return

        val configuredSeconds = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
        val baseChanged = configuredSeconds != syncedAutoReadSpeed
        val currentPage = readView.pageFactory.curPage
        val metrics = currentPage.toAutoPageContentMetrics()
        val identity = pageIdentity(currentPage)
        if (!baseChanged && !hasAutoPageChanged(
                currentPageIdentity,
                identity,
                currentPageMetrics,
                metrics,
            )
        ) {
            return
        }
        if (currentPageIdentity != null && currentPageIdentity?.chapterIndex != identity.chapterIndex) {
            pageTiming.resetRevisitHistory()
        }
        if (baseChanged) {
            sessionBaseSeconds = configuredSeconds
            syncedAutoReadSpeed = configuredSeconds
            pageTiming.resetLearning()
        }
        readView.removeCallbacks(this)
        progress = 0
        scrollOffsetRemain = 0.0
        scrollOffset = 0
        canvasRecorder.invalidate()
        beginCurrentPage(now)
        if (instantPageTurns) {
            syncCountdown()
            startCountdownTick()
        } else {
            lastTimeMillis = now
            readView.invalidate()
        }
    }

    /** A late page-layout completion replaces the temporary fallback estimate. */
    fun onCurrentPageLayoutCompleted(page: TextPage) {
        if (!isRunning || !isAdaptivePaging) return
        if (page !== readView.pageFactory.curPage) return
        onCurrentPageContentChanged()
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
        if (!isRunning || isPausing) {
            return
        }

        val currentTime = SystemClock.uptimeMillis()
        if (syncPagingMode(currentTime) || instantPageTurns) return
        val elapsedTime = currentTime - lastTimeMillis
        lastTimeMillis = currentTime

        val readTime = if (isAdaptivePaging && !readView.isScroll) {
            pageTiming.pageDurationMillis.toDouble()
        } else {
            ReadBookConfig.autoReadSpeed.coerceAtLeast(1) * 1000.0
        }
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
                if (!fillNextAutomatically()) {
                    if (isBookEnd()) {
                        // 统一走阅读页停止流程:清理菜单/倒计时监听/屏幕超时
                        readView.callBack.autoPageStop()
                    } else {
                        // 章节未加载,跳过本帧进度,下帧重试
                        AppLog.putDebug("自动翻页等待章节加载")
                        progress = height
                    }
                }
            }
        }
    }

    private fun startCountdownTick() {
        readView.removeCallbacks(this)
        if (isRunning && !isPausing && instantPageTurns) {
            val remaining = pageTiming.remainingMillis(SystemClock.uptimeMillis())
            readView.postDelayed(this, remaining.coerceAtMost(1000L).coerceAtLeast(1L))
        }
    }

    /**
     * 绑定监听器后立即同步当前进度:切入墨水屏时进度条即显示,不等首个秒级 tick
     */
    fun syncCountdown() {
        if (isRunning && !isPausing && instantPageTurns) {
            val now = SystemClock.uptimeMillis()
            val total = ((pageTiming.pageDurationMillis + 999L) / 1000L)
                .toInt().coerceIn(1, 120)
            val elapsed = (pageTiming.elapsedMillis(now) / 1000L)
                .toInt().coerceIn(0, total)
            countdownListener?.invoke(
                elapsed,
                total,
            )
        }
    }

    override fun run() {
        if (!isRunning || isPausing) {
            return
        }
        val now = SystemClock.uptimeMillis()
        if (syncPagingMode(now) || !instantPageTurns) return
        applyExternalSpeedOverrideIfNeeded()
        val remaining = pageTiming.remainingMillis(now)
        syncCountdown()
        if (remaining <= 0L) {
            if (!fillNextAutomatically()) {
                if (isBookEnd()) {
                    // 统一走阅读页停止流程:清理菜单/倒计时监听/屏幕超时
                    readView.callBack.autoPageStop()
                    return
                }
                // 章节未加载:不停止,重置倒计时等下个 tick 重试(快速连按跨章时会撞上)
                AppLog.putDebug("自动翻页等待章节加载,重置倒计时")
                beginCurrentPage(now)
                syncCountdown()
            }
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

    private fun beginCurrentPage(nowMillis: Long) {
        if (!isAdaptivePaging) {
            currentPageIdentity = null
            currentPageMetrics = null
            return
        }
        val currentPage = readView.pageFactory.curPage
        currentPageIdentity = pageIdentity(currentPage)
        val metrics = currentPage.toAutoPageContentMetrics()
        currentPageMetrics = metrics
        val referenceCharacters = medianReferenceCharacters(
            listOf(
                readView.pageFactory.prevPage.toAutoPageContentMetrics(),
                metrics,
                readView.pageFactory.nextPage.toAutoPageContentMetrics(),
            )
        )
        val rawDurationSeconds = estimateAutoPageBaseSeconds(
            configuredSeconds = sessionBaseSeconds,
            metrics = metrics,
            referenceCharacters = referenceCharacters,
        )
        pageTiming.beginPage(rawDurationSeconds, metrics, nowMillis)
        if (isPausing) pageTiming.pause(nowMillis)
    }

    private fun pageIdentity(page: TextPage): AutoPageIdentity = AutoPageIdentity(
        chapterIndex = readView.currentChapter?.chapter?.index ?: page.textChapter.chapter.index,
        pageIndex = readView.pageIndex,
        pageStartPosition = if (page.isCompleted && page.lineSize > 0) {
            page.chapterPosition
        } else {
            null
        },
    )

    private fun syncPagingMode(nowMillis: Long): Boolean {
        val currentEInkMode = AppConfig.isEInkMode
        val currentAdaptivePaging = currentEInkMode || !readView.isScroll
        val currentInstantPageTurns = useInstantPageTurns()
        if (currentEInkMode == isEInkMode && currentAdaptivePaging == isAdaptivePaging &&
                currentInstantPageTurns == instantPageTurns
        ) {
            return false
        }

        isEInkMode = currentEInkMode
        isAdaptivePaging = currentAdaptivePaging
        instantPageTurns = currentInstantPageTurns
        sessionBaseSeconds = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
        syncedAutoReadSpeed = sessionBaseSeconds
        pageTiming.resetLearning()
        readView.removeCallbacks(this)
        progress = 0
        scrollOffsetRemain = 0.0
        scrollOffset = 0
        canvasRecorder.invalidate()
        beginCurrentPage(nowMillis)
        if (instantPageTurns) {
            syncCountdown()
            startCountdownTick()
        } else {
            lastTimeMillis = nowMillis
            readView.invalidate()
        }
        return true
    }

    private fun fillNextAutomatically(): Boolean {
        isFillingAutomaticPage = true
        return try {
            readView.fillPage(PageDirection.NEXT)
        } finally {
            isFillingAutomaticPage = false
        }
    }

    private fun applyExternalSpeedOverrideIfNeeded() {
        val configuredSeconds = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
        if (configuredSeconds == syncedAutoReadSpeed) return
        sessionBaseSeconds = configuredSeconds
        syncedAutoReadSpeed = configuredSeconds
        if (isAdaptivePaging) {
            pageTiming.resetLearning()
            reestimateCurrentPageDuration()
        }
    }

    private fun reestimateCurrentPageDuration() {
        val currentPage = readView.pageFactory.curPage
        val metrics = currentPage.toAutoPageContentMetrics()
        currentPageMetrics = metrics
        val referenceCharacters = medianReferenceCharacters(
            listOf(
                readView.pageFactory.prevPage.toAutoPageContentMetrics(),
                metrics,
                readView.pageFactory.nextPage.toAutoPageContentMetrics(),
            )
        )
        val rawDurationSeconds = estimateAutoPageBaseSeconds(
            configuredSeconds = sessionBaseSeconds,
            metrics = metrics,
            referenceCharacters = referenceCharacters,
        )
        pageTiming.updateRawDuration(rawDurationSeconds)
    }

    private fun syncLearnedSpeedToConfig() {
        val newSpeed = toConfiguredAutoReadSpeed(pageTiming.effectiveBaseSeconds(sessionBaseSeconds))
        syncedAutoReadSpeed = newSpeed
        if (ReadBookConfig.autoReadSpeed != newSpeed) {
            ReadBookConfig.autoReadSpeed = newSpeed
        }
        readView.callBack.onAutoPageSpeedChanged(newSpeed)
    }

    private fun slowDownScrollSpeed() {
        val current = ReadBookConfig.autoReadSpeed.coerceIn(1, 120)
        val slowed = toConfiguredAutoReadSpeed(computeSlowedAutoPageSeconds(current.toDouble()))
        sessionBaseSeconds = slowed
        syncedAutoReadSpeed = slowed
        if (ReadBookConfig.autoReadSpeed != slowed) {
            ReadBookConfig.autoReadSpeed = slowed
        }
        readView.callBack.onAutoPageSpeedChanged(slowed)
    }

}
