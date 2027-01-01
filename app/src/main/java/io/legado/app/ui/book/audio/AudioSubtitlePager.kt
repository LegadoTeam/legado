package io.legado.app.ui.book.audio

import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.ui.book.audio.quality.QualityColors
import io.legado.app.databinding.ItemAudioSubtitleBinding
import io.legado.app.databinding.ViewAudioCoverPageBinding
import io.legado.app.databinding.ViewAudioSubtitlePageBinding
import io.legado.app.lib.theme.ThemeStore
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.dpToPx
import kotlin.math.roundToInt

/**
 * 听书与沉浸听书共用的横向分页：
 * 第 0 页是旋转封面与当前字幕，向左滑到第 1 页展示全部字幕并可直接点选播放。
 * 没有字幕时禁止切页；用户停止滑动 [IDLE_RETURN_MS] 后自动回到当前播放字幕。
 */
class AudioSubtitlePager(
    pagerView: SubtitleViewPager?,
    private val onSelectSubtitle: (Int) -> Unit,
) {
    private val pager = requireNotNull(pagerView)
    val coverBinding: ViewAudioCoverPageBinding =
        ViewAudioCoverPageBinding.inflate(LayoutInflater.from(pager.context))
    val subtitleBinding: ViewAudioSubtitlePageBinding =
        ViewAudioSubtitlePageBinding.inflate(LayoutInflater.from(pager.context))

    private val pagerAdapter = CoverAndSubtitleAdapter()
    private val subtitleAdapter = SubtitleAdapter()
    /** 分页切换回调：true 表示切到完整字幕页，false 表示切回封面页。 */
    var onPageChanged: ((Boolean) -> Unit)? = null
    /** 字幕上下滑动回调：新 UI 借此触发顶栏/底部渐进模糊与自动隐藏。 */
    var onSubtitleUserScroll: (() -> Unit)? = null
    /** 页面滑动进度回调（用于让章节名跟随页面一起滑入） */
    var onPageScrolled: ((Float) -> Unit)? = null
    private var lines: List<String> = emptyList()
    private var entryFlags: List<Boolean> = emptyList()
    private var activeIndex = -1
    private var scrollAnchorIndex = -1
    private var chapterSwitching = false
    private var userInteracting = false
    /** 正在平滑滚向的行号：同一目标滚动期间不重复发起，避免冲过头再弹回。 */
    private var scrollingTo = -1
    private var shownIndex = -1
    private var qualityMode = false
    private var qualityColors: QualityColors? = null
    var onQualitySubtitle: ((String?, String?) -> Unit)? = null
    private var lastUserTouchAt = 0L
    /** 程序滚动（自动换段跟位 / 空闲归位）标记：期间触发的 onScrolled / SETTLING 不算用户操作。 */
    private var autoScrolling = false
    private val autoReturnToActive = Runnable {
        if (!isShowingSubtitleList || userInteracting) return@Runnable
        if (SystemClock.uptimeMillis() - lastUserTouchAt < IDLE_RETURN_MS) return@Runnable
        scrollToActive(smooth = true)
    }

    /**
     * 实时提供「圆形页约束下的真实高度」（= 底栏顶边 − pager 顶边）。
     * 切到字幕页后 pager 本身被撑高，圆形页那份 View 的实测高度也跟着变，
     * 但底栏顶边位置不变，所以这个差值随时能算出圆形页原本该有多高。
     * 布局约束一律不动；两页高度一致时定位自然重合，万一不一致由动画平滑衔接。
     */
    var circularPageHeightProvider: (() -> Int)? = null
    private var lastAnchorOffset = -1

    private fun anchorOffset(view: View): Int {
        val circularH = if (qualityMode && isShowingSubtitleList) {
            circularPageHeightProvider?.invoke() ?: 0
        } else 0
        val effectiveH = if (circularH > 0) circularH else view.height
        return (effectiveH * .32f).roundToInt()
    }

    /** 外部几何（底栏位置等）变化后调用：锚点变了就用 MD3 动画平滑衔接，不生硬跳。 */
    fun onAnchorGeometryChanged() {
        if (!qualityMode || !isShowingSubtitleList) return
        syncAnchorOffset(subtitleBinding.rvSubtitleList)
    }

    private fun syncAnchorOffset(rv: RecyclerView) {
        val offset = anchorOffset(rv)
        val previous = lastAnchorOffset
        lastAnchorOffset = offset
        if (previous >= 0 && offset != previous) {
            scrollToActive(smooth = true)
        }
    }

    init {
        // 预加载的页面视图需要在 ViewPager2 内部 RecyclerView 中以全尺寸布局
        fun pageParams() = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        coverBinding.root.layoutParams = pageParams()
        subtitleBinding.root.layoutParams = pageParams()
        pager.adapter = pagerAdapter
        pager.offscreenPageLimit = 1
        pager.setSwipeAllowed(false)
        pager.addOnPageChangeCallback(object : androidx.viewpager2.widget.ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
                onPageScrolled?.invoke(position + positionOffset)
            }
            override fun onPageSelected(position: Int) {
                val showingList = position == 1
                if (showingList) {
                    // 进入字幕页用 MD3 曲线平滑归位到实时字幕，不再瞬时定位造成上下跳
                    userInteracting = false
                    lastUserTouchAt = 0L
                    subtitleBinding.rvSubtitleList.doOnLayout {
                        if (isShowingSubtitleList) scrollToActive(smooth = true)
                    }
                    subtitleBinding.rvSubtitleList.doOnNextLayout {
                        if (isShowingSubtitleList) scrollToActive(smooth = true)
                    }
                    scheduleAutoReturn()
                } else {
                    subtitleBinding.rvSubtitleList.removeCallbacks(autoReturnToActive)
                    // 取消封面页 LyricViewX 可能残留的拖拽时间线与百分比
                    val now = SystemClock.uptimeMillis()
                    MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0).apply {
                        coverBinding.lyricViewX.dispatchTouchEvent(this)
                        recycle()
                    }
                }
                onPageChanged?.invoke(showingList)
            }
        })
        subtitleBinding.rvSubtitleList.apply {
            layoutManager = LinearLayoutManager(pager.context)
            adapter = subtitleAdapter
            // 关闭 item 变更动画，选中高亮即时生效，避免与列表平滑滚动叠加造成割裂
            itemAnimator = null
            // MD3 spacedBy 8dp：item 之间各留 4dp 纵向间距
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: Rect,
                    view: View,
                    parent: RecyclerView,
                    state: RecyclerView.State,
                ) {
                    val gap = 4.dpToPx()
                    outRect.top = gap
                    outRect.bottom = gap
                }
            })
            addOnLayoutChangeListener { rv, _, _, _, _, _, _, _, _ ->
                // 尾部留白 = 当前高度 - 锚点偏移，使章节末尾字幕也能停在实时字幕的同一高度
                val offset = anchorOffset(rv)
                val bottomSpace = (rv.height - offset).coerceAtLeast(0)
                if (rv.paddingBottom != bottomSpace) {
                    rv.setPadding(rv.paddingStart, rv.paddingTop, rv.paddingEnd, bottomSpace)
                }
                // 高度/底栏尺寸变化导致锚点改变时，用与点击字幕相同的 MD3 动画衔接
                if (qualityMode && isShowingSubtitleList) {
                    val previous = lastAnchorOffset
                    lastAnchorOffset = offset
                    if (previous >= 0 && offset != previous) scrollToActive(smooth = true)
                }
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        autoScrolling = false
                        userInteracting = true
                        noteUserActivity()
                    }
                    MotionEvent.ACTION_MOVE -> onSubtitleUserScroll?.invoke()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        userInteracting = false
                        noteUserActivity()
                        scheduleAutoReturn()
                    }
                }
                false
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    // 只对用户滚动（拖拽中或刚松手）隐藏底栏；程序换段跟位/空闲归位触发的滚动不隐藏
                    if (autoScrolling) return
                    val recent = SystemClock.uptimeMillis() - lastUserTouchAt < IDLE_RETURN_MS
                    if (dy != 0 && (userInteracting || recent)) onSubtitleUserScroll?.invoke()
                }
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    when (newState) {
                        // 程序平滑滚动也会进 SETTLING，不能当成用户活动来刷新 lastUserTouchAt
                        RecyclerView.SCROLL_STATE_DRAGGING, RecyclerView.SCROLL_STATE_SETTLING ->
                            if (!autoScrolling) noteUserActivity()
                        RecyclerView.SCROLL_STATE_IDLE -> {
                            autoScrolling = false
                            scrollingTo = -1
                            scheduleAutoReturn()
                        }
                    }
                }
            })
        }
        pager.viewTreeObserver.addOnPreDrawListener {
            applySubtitleRowFade()
            true
        }
    }

    /** 质感模式完整字幕页：由 QualityUi 设置的逐行淡出系数；null 时全部恢复不透明。 */
    var subtitleRowFade: ((View) -> Float)? = null

    private fun applySubtitleRowFade() {
        val fade = subtitleRowFade
        val rv = subtitleBinding.rvSubtitleList
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val a = fade?.invoke(child) ?: 1f
            if (child.alpha != a) child.alpha = a
        }
    }

    /**
     * 换章开始：旧章的字幕先留在原位但不可点、清掉选中索引，
     * 等新歌词解析出结果再决定是替换还是退回封面，避免空列表把界面闪回封面。
     */
    fun beginChapterSwitch() {
        chapterSwitching = true
        val previous = activeIndex
        activeIndex = -1
        updateHighlight(previous, active = false)
    }

    fun endChapterSwitch() {
        chapterSwitching = false
        // 换章结束时补一次字幕刷新，让「加载中/无字幕 → 首次加载出字幕」也走有/无字幕几何动画
        notifyQualitySubtitle()
    }

    fun setSubtitles(newLines: List<String>, newEntryFlags: List<Boolean> = emptyList()) {
        val cleaned = newLines.map { s -> s.trim().takeUnless { it.isEmpty() || it.equals("null", true) } ?: "" }
        val cleanedFlags = if (newEntryFlags.size == cleaned.size) newEntryFlags else emptyList()
        if (lines == cleaned && entryFlags == cleanedFlags) return
        lines = cleaned
        entryFlags = cleanedFlags
        shownIndex = -1
        subtitleAdapter.notifyDataSetChanged()
        // 固定两页、只切换是否允许用户滑动，避免动态 notifyDataSetChanged
        // 导致复用同一预加载封面视图时发生重复 attach。
        pager.setSwipeAllowed(lines.isNotEmpty())
        if (lines.isEmpty()) {
            activeIndex = -1
            scrollAnchorIndex = -1
            if (pager.currentItem != 0) pager.setCurrentItem(0, false)
            subtitleBinding.rvSubtitleList.removeCallbacks(autoReturnToActive)
        } else if (activeIndex !in lines.indices) {
            activeIndex = -1
            scrollAnchorIndex = -1
            subtitleBinding.rvSubtitleList.scrollToPosition(0)
        }
        notifyQualitySubtitle()
    }

    fun setQualityMode(enabled: Boolean, colors: QualityColors?) {
        if (qualityMode == enabled && qualityColors == colors) return
        qualityMode = enabled
        qualityColors = colors
        subtitleBinding.tvSubtitleListTitle.visibility = if (enabled) View.GONE else View.VISIBLE
        subtitleAdapter.notifyDataSetChanged()
        notifyQualitySubtitle()
    }

    fun notifyQualitySubtitle() {
        if (!qualityMode) return
        // 跳过章首入口行与空白行，避免章节名在圆形字幕区重复出现
        val start = shownIndex.coerceIn(0, lines.lastIndex.coerceAtLeast(0))
        val visible = (start until lines.size).mapNotNull { i ->
            if (entryFlags.getOrNull(i) == true) null else lines[i].takeIf { it.isNotBlank() }
        }
        onQualitySubtitle?.invoke(visible.getOrNull(0), visible.getOrNull(1))
    }

    /**
     * @param index 当前应当停留/定位的字幕行（显示下标）；
     * @param showHighlight 是否点亮高亮。停止态仍锚定到目标行，但不点亮任何一行。
     */
    fun setActiveIndex(
        index: Int,
        scrollToActive: Boolean = false,
        showHighlight: Boolean = true,
        smoothOnAutoChange: Boolean = false,
    ) {
        // 换章期间旧列表的时间轴已经失效，不再按新进度去点亮旧行
        if (chapterSwitching) return
        if (index in lines.indices) scrollAnchorIndex = index
        shownIndex = if (index in lines.indices) index else -1
        notifyQualitySubtitle()
        if (index !in lines.indices) {
            activeIndex = -1
            return
        }
        // 章节标题/章首入口行与其余空白行不参与实时高亮：点它可以播，但不点亮任何一行；
        // 定位锚点照常滚动到该行，避免拖到开头时列表停在第一段正文
        val entryRow = entryFlags.getOrNull(index) == true
        val blankRow = lines[index].isBlank()
        val targetHighlight = if (showHighlight && !entryRow && !blankRow) index else -1
        if (targetHighlight == activeIndex && targetHighlight != -1 && !scrollToActive) {
            scrollIfRequested(scrollToActive, smoothOnAutoChange)
            return
        }
        if (targetHighlight !in lines.indices) {
            if (activeIndex != -1) {
                val previous = activeIndex
                activeIndex = -1
                updateHighlight(previous, active = false)
                alignHighlights(-1)
            }
        } else if (targetHighlight != activeIndex) {
            val previous = activeIndex
            activeIndex = targetHighlight
            // 直接更新 ViewHolder 高亮，不调用 notifyItemChanged：
            // 避免高亮切换触发 RecyclerView 重新布局，与平滑滚动叠加造成选中段落和其他段落不同步
            updateHighlight(previous, active = false)
            updateHighlight(activeIndex, active = true)
            // 以 adapterPosition 为准整体对齐一次，避免旧 holder 被回收后残留第二个选中
            alignHighlights(activeIndex)
            // 布局还没跑完时上面这次对齐拿不到可靠位置，等这一轮布局结束后再精确对齐一次
            subtitleBinding.rvSubtitleList.doOnNextLayout { alignHighlights(activeIndex) }
        }
        scrollIfRequested(scrollToActive, smoothOnAutoChange)
        notifyQualitySubtitle()
    }

    private fun scrollIfRequested(scrollToActive: Boolean, smoothOnAutoChange: Boolean) {
        val idle = !userInteracting &&
            SystemClock.uptimeMillis() - lastUserTouchAt >= IDLE_RETURN_MS
        if (scrollToActive || (isShowingSubtitleList && idle)) {
            scrollToActive(smooth = scrollToActive || smoothOnAutoChange)
        }
    }

    /** 让当前可见行的高亮严格等于 [index]，防止两个实时状态同时亮。 */
    private fun alignHighlights(index: Int) {
        val recyclerView = subtitleBinding.rvSubtitleList
        for (i in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(i)) as? SubtitleViewHolder
                ?: continue
            // 布局过程中位置尚未确定（NO_POSITION）时不要动，
            // 否则会把 onBindViewHolder 刚按 position 点亮的行误清掉
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) continue
            holder.setActive(position == index)
        }
    }

    private fun updateHighlight(index: Int, active: Boolean) {
        if (index !in lines.indices) return
        val holder = subtitleBinding.rvSubtitleList
            .findViewHolderForAdapterPosition(index) as? SubtitleViewHolder ?: return
        holder.setActive(active)
    }

    fun showSubtitleList() {
        if (lines.isNotEmpty()) {
            pager.setCurrentItem(1, true)
            scrollToActive(smooth = false)
        }
    }

    fun showCover() {
        pager.setCurrentItem(0, true)
    }


    val isShowingSubtitleList: Boolean
        get() = lines.isNotEmpty() && pager.currentItem == 1

    val hasSubtitleLines: Boolean get() = lines.isNotEmpty()
    val isChapterSwitching: Boolean get() = chapterSwitching

    private fun noteUserActivity() {
        lastUserTouchAt = SystemClock.uptimeMillis()
        subtitleBinding.rvSubtitleList.removeCallbacks(autoReturnToActive)
    }

    private fun scheduleAutoReturn() {
        subtitleBinding.rvSubtitleList.removeCallbacks(autoReturnToActive)
        // 定位行独立于高亮下标：停止后高亮被清空不能影响空闲归位
        if (isShowingSubtitleList && scrollAnchorIndex in lines.indices) {
            subtitleBinding.rvSubtitleList.postDelayed(autoReturnToActive, IDLE_RETURN_MS)
        }
    }

    private fun scrollToActive(smooth: Boolean, targetIndex: Int = scrollAnchorIndex) {
        val index = targetIndex
        if (index !in lines.indices) return
        subtitleBinding.rvSubtitleList.removeCallbacks(autoReturnToActive)
        val recyclerView = subtitleBinding.rvSubtitleList
        val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val offset = anchorOffset(recyclerView)
        if (!smooth) {
            // 归位动画进行中不被实时进度跟位的瞬时定位打断
            if (qualityMode && recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE) return
            // 直接定位：走同一条路径，不留下"先推到下沿"的中间态
            recyclerView.stopScroll()
            scrollingTo = -1
            autoScrolling = true
            layoutManager.scrollToPositionWithOffset(index, offset)
            return
        }
        // 同一目标正在平滑滚动时不要重复发起：
        // 每次 stopScroll 再按半途位置重算，会先冲过头再被下一次修正回来
        if (recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE && scrollingTo == index) return
        val view = layoutManager.findViewByPosition(index)
        if (view == null) {
            recyclerView.stopScroll()
            scrollingTo = -1
            autoScrolling = true
            if (qualityMode) {
                // MD3 ReadAloudPlayerScreen / AudioPlayScreen：目标行不在视口内时不跨整章滚过去，
                // 先瞬时落到目标行下方约 8% 视口高度处，再用 520ms FastOutSlowIn 短距离滚入 32% 位置。
                // 点击与空闲自动回归共用此路径；全程标记 autoScrolling，不影响底部栏隐藏/恢复逻辑。
                val approach = (recyclerView.height * .08f).roundToInt().coerceAtLeast(1)
                layoutManager.scrollToPositionWithOffset(index, offset + approach)
                recyclerView.doOnNextLayout {
                    if (!isShowingSubtitleList || scrollAnchorIndex != index) return@doOnNextLayout
                    val target = layoutManager.findViewByPosition(index) ?: return@doOnNextLayout
                    val dy = target.top - offset
                    if (kotlin.math.abs(dy) <= 1) return@doOnNextLayout
                    recyclerView.stopScroll()
                    scrollingTo = index
                    autoScrolling = true
                    recyclerView.smoothScrollBy(
                        0,
                        dy,
                        PathInterpolator(0.4f, 0f, 0.2f, 1f),
                        SCROLL_DURATION_MS,
                    )
                }
            } else {
                layoutManager.scrollToPositionWithOffset(index, offset)
            }
            return
        }
        val dy = view.top - offset
        // 新 UI 对齐 MD3 abs(scrollDistance) > 1f；老 UI 维持半行阈值不变
        val minDelta = if (qualityMode) 1 else (view.height * .5f).roundToInt().coerceAtLeast(1)
        if (kotlin.math.abs(dy) < minDelta) return
        recyclerView.stopScroll()
        scrollingTo = index
        autoScrolling = true
        recyclerView.smoothScrollBy(
            0,
            dy,
            // MD3 FastOutSlowInEasing(0.4, 0, 0.2, 1)：先快后慢、收尾平滑
            PathInterpolator(0.4f, 0f, 0.2f, 1f),
            SCROLL_DURATION_MS,
        )
    }

    private inner class CoverAndSubtitleAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = 2

        override fun getItemViewType(position: Int): Int = position

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view: View = if (viewType == 0) coverBinding.root else subtitleBinding.root
            return object : RecyclerView.ViewHolder(view) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
    }

    private inner class SubtitleAdapter : RecyclerView.Adapter<SubtitleViewHolder>() {
        override fun getItemCount(): Int = lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SubtitleViewHolder {
            return SubtitleViewHolder(
                ItemAudioSubtitleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
        }

        override fun onBindViewHolder(holder: SubtitleViewHolder, position: Int) {
            holder.bind(lines[position], position == activeIndex, entryFlags.getOrNull(position) == true)
        }
    }

    private inner class SubtitleViewHolder(
        private val binding: ItemAudioSubtitleBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        private val accent = ThemeStore.accentColor(binding.root.context)
        private val highlight = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(ColorUtils.withAlpha(accent, .20f))
            cornerRadius = 12.dpToPx().toFloat()
        }
        private val normalTextColor = ContextCompat.getColor(
            binding.root.context,
            R.color.md_white_1000,
        )
        private val rippleForeground = binding.root.context.obtainStyledAttributes(
            intArrayOf(android.R.attr.selectableItemBackground)
        ).let { ta -> ta.getDrawable(0).also { ta.recycle() } }
        private var roundedRipple: RippleDrawable? = null
        private var roundedRippleColor = 0
        private var entry = false

        /** MD3 字幕行圆角矩形波纹：RoundedCornerShape(16.dp) 裁剪 + onSurface 12% state layer。 */
        private fun qualityRipple(): RippleDrawable {
            val color = qualityColors?.onSurface?.let { ColorUtils.withAlpha(it, .12f) }
                ?: ContextCompat.getColor(binding.root.context, R.color.md_white_1000)
                    .let { ColorUtils.withAlpha(it, .12f) }
            val cached = roundedRipple
            if (cached != null && roundedRippleColor == color) return cached
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16.dpToPx().toFloat()
                setColor(0xFFFFFFFF.toInt())
            }
            return RippleDrawable(ColorStateList.valueOf(color), null, mask).also {
                roundedRipple = it
                roundedRippleColor = color
            }
        }

        fun bind(text: String, active: Boolean, entry: Boolean) {
            this.entry = entry
            binding.tvSubtitleItem.apply {
                contentDescription = if (text.isNotBlank()) {
                    context.getString(R.string.audio_subtitle_jump, text)
                } else {
                    null
                }
                // 按压波纹与当前朗读位置分开处理：入口行无波纹
                foreground = if (entry) null else rippleForeground
                // 新 UI 改走圆角矩形背景波纹（绘制在文字之下），老 UI 保留默认长条前景波纹
                if (qualityMode) foreground = null
                this.text = text.ifEmpty { " " }
                setOnClickListener {
                    // 换章期间旧行仍可见但时间轴已失效，点击不能再用旧时间跳转
                    if (chapterSwitching) return@setOnClickListener
                    val position = bindingAdapterPosition
                    if (position == RecyclerView.NO_POSITION) return@setOnClickListener
                    // 点击后立即固定高亮并在空闲期内保持用户选择，不被中间进度打断
                    lastUserTouchAt = SystemClock.uptimeMillis()
                    userInteracting = false
                    setActiveIndex(position)
                    if (qualityMode) {
                        // MD3 点击字幕：所点行立即以 FastOutSlowIn 520ms 滚到视口 32% 位置
                        scrollToActive(smooth = true, targetIndex = position)
                        scheduleAutoReturn()
                    }
                    onSelectSubtitle(position)
                }
            }
            setActive(active)
        }

        fun setActive(active: Boolean) {
            val lit = active && !entry
            val q = qualityMode
            val qc = qualityColors
            binding.tvSubtitleItem.apply {
                if (q) {
                    // MD3 字幕页样式：无高亮背景，当前项 onSurface，其它 onSurfaceVariant α0.5；
                    // 圆角矩形波纹作为 background，保证绘制在文字之下、入口行不响应
                    background = if (entry) null else qualityRipple()
                    val base = if (active) (qc?.onSurface ?: 0xFF000000.toInt())
                    else (qc?.onSurfaceVariant ?: 0xFF444444.toInt())
                    setTextColor(if (active) base else ((base and 0x00FFFFFF) or (0x80 shl 24)))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setPadding(12.dpToPx(), 12.dpToPx(), 12.dpToPx(), 12.dpToPx())
                    // 行高取 M3 titleLarge 角色行高比 28/22≈1.273（覆盖 XML 固定 lineSpacingExtra）
                    setLineSpacing(0f, 28f / 22f)
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                } else {
                    // 选中与未选中保持同一字号和字重，避免高亮切换改变行高导致列表抖动
                    setTextColor(if (lit) accent else normalTextColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setPadding(12.dpToPx(), 14.dpToPx(), 12.dpToPx(), 14.dpToPx())
                    typeface = android.graphics.Typeface.DEFAULT
                    background = if (lit) highlight else null
                }
            }
        }
    }

    companion object {
        /** 对齐 MD3 胶囊的无操作时长，连续滑动期间不打断用户操作。 */
        private const val IDLE_RETURN_MS = 3000L
        private const val SCROLL_DURATION_MS = 520
    }
}
