package io.legado.app.ui.book.read.page

import android.content.Context
import android.graphics.drawable.LayerDrawable
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isGone
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import io.legado.app.R
import io.legado.app.constant.AppConst.timeFormat
import io.legado.app.data.entities.BookHighlight
import io.legado.app.data.entities.Bookmark
import io.legado.app.databinding.ViewBookPageBinding
import io.legado.app.help.HighlightStyle
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ReadTipConfig
import io.legado.app.help.config.ReaderInfoValues
import io.legado.app.lib.theme.accentColor
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.page.entities.TextLine
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.entities.TextPos
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.ui.widget.BatteryView
import io.legado.app.utils.activity
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.applyStatusBarPadding
import io.legado.app.utils.dpToPx
import io.legado.app.utils.gone
import io.legado.app.utils.visible
import io.legado.app.utils.setOnApplyWindowInsetsListenerCompat
import io.legado.app.utils.setTextIfNotEqual
import splitties.views.backgroundColor
import java.util.Date

internal object BookmarkIndicatorGeometry {
    fun marginRight(rootPaddingRight: Int, headerPaddingRight: Int, indicatorPaddingRight: Int): Int =
        rootPaddingRight + headerPaddingRight - indicatorPaddingRight

    fun top(baseline: Int, height: Int, paddingBottom: Int, minTop: Int): Int =
        (baseline - height + paddingBottom).coerceAtLeast(minTop)
}

/**
 * 页面视图
 */
class PageView(context: Context) : FrameLayout(context) {

    private val binding = ViewBookPageBinding.inflate(LayoutInflater.from(context), this, true)
    private val readBookActivity get() = activity as? ReadBookActivity
    private var battery = 100
    private var readerInfoValues = ReaderInfoValues(battery = 100)
    private var readerInfoViews = emptyArray<ReaderInfoView>()
    private var isMainView = false
    private var bookmarkIndicatorVisible = false
    var isScroll = false
    internal val contentViewTop: Float
        get() = binding.vwRoot.top + binding.contentTextView.top.toFloat()

    internal fun closePdfRenderer() = binding.contentTextView.closePdfRenderer()
    internal fun cancelHighlightTap() = binding.contentTextView.cancelHighlightTap()

    val headerHeight: Int
        get() {
            val h1 = if (binding.vwStatusBar.isGone) 0 else binding.vwStatusBar.height
            val h2 = if (binding.llHeader.isGone) 0 else binding.llHeader.height
            return h1 + h2 + binding.vwRoot.paddingTop
        }
    val imgBgPaddingStart: Int
        get() {
            return binding.vwRoot.paddingStart
        }
    fun bookmarkIndicatorMarginRight(indicatorPaddingRight: Int): Int =
        BookmarkIndicatorGeometry.marginRight(
            binding.vwRoot.paddingRight,
            binding.llHeader.paddingRight,
            indicatorPaddingRight,
        )

    fun bookmarkIndicatorTop(height: Int, paddingBottom: Int): Int {
        val baseline = binding.llHeader.top + binding.tvHeaderRight.top +
                binding.tvHeaderRight.baseline
        return BookmarkIndicatorGeometry.top(
            baseline,
            height,
            paddingBottom,
            binding.vwRoot.paddingTop,
        )
    }

    init {
        if (!isInEditMode) {
            binding.pageBookmarkIndicator.setColorFilter(context.accentColor)
            upStyle()
            binding.vwStatusBar.applyStatusBarPadding()
            binding.vwNavigationBar.applyNavigationBarPadding()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        upBg()
    }

    fun upStyle() = binding.run {
        upTipStyle()
        ReadBookConfig.let {
            val textColor = it.textColor
            val tipColor = with(ReadTipConfig) {
                if (tipColor == 0) textColor else tipColor
            }
            val tipDividerColor = with(ReadTipConfig) {
                when (tipDividerColor) {
                    -1 -> ContextCompat.getColor(context, R.color.divider)
                    0 -> textColor
                    else -> tipDividerColor
                }
            }
            tvHeaderLeft.setColor(tipColor)
            tvHeaderMiddle.setColor(tipColor)
            tvHeaderRight.setColor(tipColor)
            tvFooterLeft.setColor(tipColor)
            tvFooterMiddle.setColor(tipColor)
            tvFooterRight.setColor(tipColor)
            vwTopDivider.backgroundColor = tipDividerColor
            vwBottomDivider.backgroundColor = tipDividerColor
            upStatusBar()
            upNavigationBar()
            upPaddingDisplayCutouts()
            llHeader.setPadding(
                it.headerPaddingLeft.dpToPx(),
                it.headerPaddingTop.dpToPx(),
                it.headerPaddingRight.dpToPx(),
                it.headerPaddingBottom.dpToPx()
            )
            llFooter.setPadding(
                it.footerPaddingLeft.dpToPx(),
                it.footerPaddingTop.dpToPx(),
                it.footerPaddingRight.dpToPx(),
                it.footerPaddingBottom.dpToPx()
            )
            vwTopDivider.gone(llHeader.isGone || !it.showHeaderLine)
            vwBottomDivider.gone(llFooter.isGone || !it.showFooterLine)
        }
        readerInfoValues = readerInfoValues.copy(
            time = timeFormat.format(Date(System.currentTimeMillis())),
            battery = battery,
        )
        renderReaderInfo()
    }

    /**
     * 显示状态栏时隐藏header
     */
    fun upStatusBar() = with(binding.vwStatusBar) {
//        setPadding(paddingLeft, context.statusBarHeight, paddingRight, paddingBottom)
        isGone = ReadBookConfig.hideStatusBar || readBookActivity?.isInMultiWindow == true
    }

    fun upNavigationBar() {
        binding.vwNavigationBar.isGone = ReadBookConfig.hideNavigationBar
    }

    fun upPaddingDisplayCutouts() {
        if (ReadBookConfig.isNineBgImg) {
            ViewCompat.setOnApplyWindowInsetsListener(binding.vwRoot, null)
            return
        }
        if (AppConfig.paddingDisplayCutouts) {
            binding.vwRoot.setOnApplyWindowInsetsListenerCompat { _, windowInsets ->
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
                binding.vwRoot.setPadding(
                    insets.left,
                    if (binding.vwStatusBar.isGone) insets.top else 0,
                    insets.right,
                    insets.bottom
                )
                if (isMainView) {
                    readBookActivity?.upBookmarkIndicator()
                }
                windowInsets
            }
        } else {
            ViewCompat.setOnApplyWindowInsetsListener(binding.vwRoot, null)
            binding.vwRoot.setPadding(0, 0, 0, 0)
        }
    }

    /**
     * 更新阅读信息
     */
    private fun upTipStyle() = binding.run {
        llHeader.isGone = when (ReadTipConfig.headerMode) {
            1 -> false
            2 -> true
            else -> !ReadBookConfig.hideStatusBar
        }
        llFooter.isGone = when (ReadTipConfig.footerMode) {
            1 -> true
            else -> false
        }
        readerInfoViews = with(ReadTipConfig) {
            arrayOf(
                ReaderInfoView(
                    tvHeaderLeft,
                    effectiveTemplate(tipHeaderLeftTemplate, tipHeaderLeft),
                ),
                ReaderInfoView(
                    tvHeaderMiddle,
                    effectiveTemplate(tipHeaderMiddleTemplate, tipHeaderMiddle),
                ),
                ReaderInfoView(
                    tvHeaderRight,
                    effectiveTemplate(tipHeaderRightTemplate, tipHeaderRight),
                ),
                ReaderInfoView(
                    tvFooterLeft,
                    effectiveTemplate(tipFooterLeftTemplate, tipFooterLeft),
                ),
                ReaderInfoView(
                    tvFooterMiddle,
                    effectiveTemplate(tipFooterMiddleTemplate, tipFooterMiddle),
                ),
                ReaderInfoView(
                    tvFooterRight,
                    effectiveTemplate(tipFooterRightTemplate, tipFooterRight),
                ),
            )
        }
        readerInfoViews.forEach { readerInfoView ->
            readerInfoView.view.apply {
                isBattery = false
                typeface = ChapterProvider.typeface
                textSize = ReadTipConfig.tipTextSize.toFloat()
            }
        }
    }

    private fun renderReaderInfo() {
        readerInfoViews.forEach { readerInfoView ->
            val view = readerInfoView.view
            val template = readerInfoView.template
            if (view === binding.tvHeaderRight) {
                view.minimumWidth = 0
                if (bookmarkIndicatorVisible) {
                    view.minimumWidth = 32.dpToPx()
                    view.setTextIfNotEqual(" ")
                    view.contentDescription = context.getString(R.string.bookmark)
                    view.isGone = false
                    return@forEach
                }
                view.contentDescription = null
            }
            if (view === binding.tvFooterLeft) {
                view.isInvisible = template.isEmpty()
            } else {
                view.isGone = template.isEmpty()
            }
            if (template.isNotEmpty()) {
                view.setTextIfNotEqual(
                    ReaderInfoTemplateRenderer.render(template, readerInfoValues)
                )
            }
        }
    }

    fun showBookmarkIndicator(show: Boolean) {
        val showInHeader = show && !binding.llHeader.isGone
        if (bookmarkIndicatorVisible != showInHeader) {
            bookmarkIndicatorVisible = showInHeader
            renderReaderInfo()
        }
        binding.pageBookmarkIndicator.isVisible = show
        if (show) {
            binding.pageBookmarkIndicator.run {
                val width = if (showInHeader) 32 else 20
                val height = if (showInHeader) 32 else 40
                updateLayoutParams {
                    this.width = width.dpToPx()
                    this.height = height.dpToPx()
                }
                val padding = if (showInHeader) 4.dpToPx() else 0
                setPadding(padding, padding, padding, padding)
                setImageResource(
                    if (showInHeader) R.drawable.ic_bookmark_filled
                    else R.drawable.ic_bookmark_long
                )
                importantForAccessibility = if (showInHeader) {
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                } else {
                    View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                }
            }
            doOnLayout {
                if (binding.pageBookmarkIndicator.isVisible) {
                    binding.pageBookmarkIndicator.run {
                        if (showInHeader) {
                            translationX = (
                                this@PageView.width -
                                    bookmarkIndicatorMarginRight(paddingRight) - right
                                ).toFloat()
                            translationY = (
                                bookmarkIndicatorTop(layoutParams.height, paddingBottom) - top
                                ).toFloat()
                        } else {
                            translationX = (
                                this@PageView.width - binding.vwRoot.paddingRight - right
                                ).toFloat()
                            translationY = (headerHeight - top).toFloat()
                        }
                    }
                }
            }
        }
    }

    private data class ReaderInfoView(
        val view: BatteryView,
        val template: String,
    )

    /**
     * 更新背景
     */
    fun upBg() {
        binding.vwRoot.background = LayerDrawable(
            arrayOf(
                ReadBookConfig.bgMeanColor.toDrawable(),
                ReadBookConfig.bg
            )
        )
        upBgAlpha()
    }

    /**
     * 更新背景透明度
     */
    fun upBgAlpha() {
        ReadBookConfig.bg?.alpha = (ReadBookConfig.bgAlpha / 100f * 255).toInt()
        binding.vwRoot.invalidate()
    }

    /**
     * 更新时间信息
     */
    fun upTime() {
        readerInfoValues = readerInfoValues.copy(
            time = timeFormat.format(Date(System.currentTimeMillis())),
        )
        renderReaderInfo()
    }

    /**
     * 更新电池信息
     */
    fun upBattery(battery: Int) {
        this.battery = battery.coerceIn(0, 100)
        readerInfoValues = readerInfoValues.copy(battery = this.battery)
        renderReaderInfo()
    }

    /**
     * 设置内容
     */
    fun setContent(
        textPage: TextPage,
        resetPageOffset: Boolean = true,
        chapterPosition: Int = ReadBook.durChapterPos,
    ) {
        if (isMainView && !isScroll) {
            setProgress(textPage)
        } else {
            post {
                setProgress(textPage)
            }
        }
        if (resetPageOffset) {
            resetPageOffset()
        }
        binding.contentTextView.setContent(textPage)
        if (resetPageOffset && isMainView && isScroll) {
            binding.contentTextView.restorePageOffset(chapterPosition)
        }
    }

    fun invalidateContentView() {
        binding.contentTextView.invalidate()
    }

    /**
     * 设置无障碍文本
     */
    fun setContentDescription(content: String) {
        binding.contentTextView.contentDescription = content
    }

    /**
     * 重置滚动位置
     */
    fun resetPageOffset() {
        binding.contentTextView.resetPageOffset()
    }

    /**
     * 设置进度
     */
    fun setProgress(textPage: TextPage) = textPage.apply {
        val readProgress = readProgress
        val totalPages = if (textChapter.isCompleted) {
            pageSize.toString()
        } else {
            val pageSizeInt = pageSize
            if (pageSizeInt <= 0) "-" else "~$pageSizeInt"
        }
        readerInfoValues = readerInfoValues.copy(
            bookName = ReadBook.book?.name.orEmpty(),
            chapterTitle = title,
            page = index.plus(1).toString(),
            totalPages = totalPages,
            readProgress = readProgress,
            chapter = chapterIndex.plus(1).toString(),
            totalChapters = chapterSize.toString(),
        )
        renderReaderInfo()
    }

    fun setAutoPager(autoPager: AutoPager?) {
        binding.contentTextView.setAutoPager(autoPager)
    }

    /**
     * 自动翻页倒计时进度条(墨水屏模式)
     */
    fun upAutoPageCountdown(elapsed: Int?, total: Int) {
        if (elapsed == null) {
            binding.pbAutoPageCountdown.gone()
            return
        }
        binding.pbAutoPageCountdown.run {
            if (max != total) {
                max = total
            }
            setProgressCompat(elapsed.coerceIn(0, total), false)
            visible()
        }
    }

    fun submitRenderTask() {
        binding.contentTextView.submitRenderTask()
    }

    fun setIsScroll(value: Boolean) {
        isScroll = value
        binding.contentTextView.setIsScroll(value)
    }

    /**
     * 滚动事件
     */
    fun scroll(offset: Int) {
        binding.contentTextView.scroll(offset, fromReader = true)
    }

    fun isAtChapterTop(): Boolean {
        return binding.contentTextView.isAtChapterTop()
    }

    /**
     * 更新是否开启选择功能
     */
    fun upSelectAble(selectAble: Boolean) {
        binding.contentTextView.selectAble = selectAble
    }

    /**
     * 优先处理页面内单击
     * @return true:已处理, false:未处理
     */
    fun onClick(x: Float, y: Float): Boolean {
        return binding.contentTextView.click(x - imgBgPaddingStart, y - headerHeight)
    }

    /**
     * 长按事件
     */
    fun longPress(
        x: Float, y: Float,
        select: (textPos: TextPos) -> Unit,
    ) {
        return binding.contentTextView.longPress(x - imgBgPaddingStart, y - headerHeight, select)
    }

    /**
     * 选择文本
     */
    fun selectText(
        x: Float, y: Float,
        select: (textPos: TextPos) -> Unit,
    ) {
        return binding.contentTextView.selectText(x - imgBgPaddingStart, y - headerHeight, select)
    }

    fun getReadAloudDragTargets() = binding.contentTextView.getReadAloudDragTargets().map {
        it.copy(top = it.top + contentViewTop, bottom = it.bottom + contentViewTop, screenTop = it.screenTop + contentViewTop, screenBottom = it.screenBottom + contentViewTop)
    }

    fun getCurVisiblePage(): TextPage {
        return binding.contentTextView.getCurVisiblePage()
    }

    fun getReadPosition(): Pair<Int, TextLine>? {
        return binding.contentTextView.getReadPosition()
    }

    fun getReadAloudPos(): Pair<Int, TextLine>? {
        return binding.contentTextView.getReadAloudPos()
    }

    fun markAsMainView() {
        isMainView = true
        binding.contentTextView.isMainView = true
    }

    fun selectStartMove(x: Float, y: Float) {
        binding.contentTextView.selectStartMove(x - imgBgPaddingStart, y - headerHeight)
    }

    fun selectStartMoveIndex(
        relativePagePos: Int,
        lineIndex: Int,
        charIndex: Int
    ) {
        binding.contentTextView.selectStartMoveIndex(relativePagePos, lineIndex, charIndex)
    }

    fun selectStartMoveIndex(textPos: TextPos) {
        binding.contentTextView.selectStartMoveIndex(textPos)
    }

    fun selectEndMove(x: Float, y: Float) {
        binding.contentTextView.selectEndMove(x - imgBgPaddingStart, y - headerHeight)
    }

    fun selectEndMoveIndex(
        relativePagePos: Int,
        lineIndex: Int,
        charIndex: Int
    ) {
        binding.contentTextView.selectEndMoveIndex(relativePagePos, lineIndex, charIndex)
    }

    fun selectEndMoveIndex(textPos: TextPos) {
        binding.contentTextView.selectEndMoveIndex(textPos)
    }

    fun getReverseStartCursor(): Boolean {
        return binding.contentTextView.reverseStartCursor
    }

    fun getReverseEndCursor(): Boolean {
        return binding.contentTextView.reverseEndCursor
    }

    fun isLongScreenShot(): Boolean {
        return binding.contentTextView.longScreenshot
    }

    fun resetReverseCursor() {
        binding.contentTextView.resetReverseCursor()
    }

    fun cancelSelect(clearSearchResult: Boolean = false) {
        binding.contentTextView.cancelSelect(clearSearchResult)
    }

    fun createBookmark(): Bookmark? {
        return binding.contentTextView.createBookmark()
    }

    fun createHighlight(style: HighlightStyle): BookHighlight? {
        return binding.contentTextView.createHighlight(style)
    }

    fun relativePage(relativePagePos: Int): TextPage {
        return binding.contentTextView.relativePage(relativePagePos)
    }

    val textPage get() = binding.contentTextView.textPage

    val selectedText: String get() = binding.contentTextView.getSelectedText()

    val selectStartPos get() = binding.contentTextView.selectStart
}
