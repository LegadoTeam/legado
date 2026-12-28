package io.legado.app.ui.book.audio.quality

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Space
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import android.view.MenuItem
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.book.audio.AudioSubtitlePager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * 听书 / 沉浸听书共用的「质感视效」控制器。
 * 严格原位复用老按钮与老文本 id（原监听不变）：只把老视图移动到新 UI 的位置并改样式，
 * 关闭时按保存的原父容器、原顺序、原 LayoutParams / 样式完整还原，老 UI 零改动。
 */
class QualityUi(
    private val activity: BaseActivity<*>,
    private val binding: ActivityAudioPlayBinding,
    private val pager: AudioSubtitlePager,
) {
    private val backdrop by lazy {
        QualityBackdrop(activity, binding.qualityBgBlur, binding.qualityBgTint, binding.qualityBgSurface)
    }
    var onPlayClick: (() -> Unit)? = null
    var onLongClickPlay: (() -> Unit)? = null
    var onSeekStart: (() -> Unit)? = null
    var onSeekChanged: ((Int) -> Unit)? = null
    var onSeekStop: ((Int) -> Unit)? = null

    private class SavedState(
        val parent: ViewGroup, val index: Int, val params: ViewGroup.LayoutParams,
        val bg: Drawable?, val bgTint: ColorStateList?,
        val drawable: Drawable?, val imageTint: ColorStateList?,
        val text: CharSequence?, val textColor: ColorStateList?, val textSize: Float,
        val includeFontPadding: Boolean,
        val padding: IntArray,
    )

    private val saved = LinkedHashMap<View, SavedState>()
    /** 记录老按钮父容器的完整子 View 顺序，退出时按快照重排，保证顺序零偏差。 */
    private val origChildOrder = LinkedHashMap<ViewGroup, List<View>>()
    private var colors: QualityColors? = null
    private var seedJob: Job? = null
    private var animator: ValueAnimator? = null
    private var animCurrentT = 0f
    private var orientationCoverAnimator: ValueAnimator? = null
    private var subtitleChangeAnimator: ValueAnimator? = null
    private var bottomHideAnimator: ValueAnimator? = null
    private val bottomHandler = Handler(Looper.getMainLooper())
    private var coverPath: String? = null
    private var coverOrigin: String? = null
    private var initialized = false
    private var quality = false
    private var animating = false
    private var bottomHidden = false
    private var hasSubtitle = false
    private var chapterText: String? = null
    private var showingSubtitleList = false
    private var cachedOldBottomH = -1
    private var origCoverLp: ViewGroup.LayoutParams? = null
    private var origPagerLp: ViewGroup.LayoutParams? = null
    private var origSubTitleLp: ViewGroup.LayoutParams? = null
    private var origTitleTextColor: Int = -1
    private var origNavIcon: Drawable? = null
    private var origOverflowIcon: Drawable? = null
    private val origMenuItemIcons = LinkedHashMap<MenuItem, Drawable?>()
    private var origLightStatusBars = false
    private var statusBarLightApplied: Boolean? = null
    private var origTimerBg: Drawable? = null
    private var origTimerTextColors: ColorStateList? = null
    private var origTimerCompoundTint: ColorStateList? = null
    private var origTimerTextSize: Float = 0f
    private var origTimerTypeface: Typeface? = null
    private var origTimerCompoundPadding: Int = 0
    private var origTimerPadding: IntArray? = null
    private var appliedGeom: CoverGeom? = null
    private var showSubtitleApplied: Boolean? = null
    private var topVeil: View? = null
    private var bottomVeil: View? = null
    private var timeSpacer: View? = null
    private var landscapeSplit = false

    private data class CoverGeom(val size: Int, val top: Int)

    private val density get() = activity.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    fun init() {
        if (initialized) return
        initialized = true
        origCoverLp = pager.coverBinding.ivCover.layoutParams
        origPagerLp = binding.playerPager.layoutParams
        origSubTitleLp = binding.tvSubTitle.layoutParams
        origTimerBg = binding.tvTimer.background
        origTimerTextColors = binding.tvTimer.textColors
        origTimerCompoundTint = binding.tvTimer.compoundDrawableTintList
        origTimerTextSize = binding.tvTimer.textSize
        origTimerTypeface = binding.tvTimer.typeface
        origTimerCompoundPadding = binding.tvTimer.compoundDrawablePadding
        // 图标与文字共中线（新老 UI 一致修正，不改字号/颜色）
        binding.tvTimer.gravity = Gravity.CENTER_VERTICAL
        origTimerPadding = intArrayOf(
            binding.tvTimer.paddingLeft, binding.tvTimer.paddingTop,
            binding.tvTimer.paddingRight, binding.tvTimer.paddingBottom,
        )
        origLightStatusBars = WindowInsetsControllerCompat(
            activity.window, activity.window.decorView,
        ).isAppearanceLightStatusBars
        val tb = binding.titleBar.toolbar
        origTitleTextColor = findTitleTextColor()
        // 保存未着色的 Drawable 副本：mutate() 多数实现返回 this，直接存引用会被后续 tint 污染
        origNavIcon = tb.navigationIcon?.constantState?.newDrawable()
        origOverflowIcon = tb.overflowIcon?.constantState?.newDrawable()

        binding.qualityPlay.setOnClickListener { onPlayClick?.invoke() }
        binding.qualityPlay.setOnLongClickListener {
            onLongClickPlay?.invoke()
            true
        }
        binding.qualityProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onSeekChanged?.invoke(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { onSeekStart?.invoke() }
            override fun onStopTrackingTouch(seekBar: SeekBar?) { onSeekStop?.invoke(seekBar?.progress ?: 0) }
        })
        initTypography()
        addHazeVeils()
        pager.onQualitySubtitle = { cur, next -> setSubtitleLines(cur, next) }
        pager.onSubtitleUserScroll = { onSubtitleUserScroll() }
        pager.onPageScrolled = { offset ->
            binding.tvSubTitle.translationX = if (quality) -offset * binding.tvSubTitle.width else 0f
        }
        pager.onPageChanged = { showingList ->
            showingSubtitleList = showingList
            applyChapterVisibility()
            // 切回圆形页时立刻恢复底部栏，不等 650ms 延迟
            if (!showingList && bottomHidden) {
                bottomHandler.removeCallbacks(restoreBottom)
                restoreBottom.run()
            }
        }
        pager.coverBinding.root.post { attachCoverSizing() }
        applyQualityMode(false)
    }

    private fun initTypography() {
        fun sp(view: TextView, size: Float) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            view.includeFontPadding = false
        }
        // MD3 ReadAloudPlayerScreen.CoverPage: bodyLargeEmphasized(17sp Medium) + bodyMedium(16sp)
        val cb = pager.coverBinding
        sp(cb.qualitySubCurrent, 17f)
        sp(cb.qualitySubNext, 16f)
        cb.qualitySubCurrent.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        cb.qualitySubCurrent.gravity = Gravity.START
        cb.qualitySubNext.gravity = Gravity.START
        cb.qualitySubCurrent.maxLines = 3
        cb.qualitySubNext.maxLines = 3
        // MD3 Typography.withLineHeightRatio：bodyLargeEmphasized 17sp×1.5≈25.5sp，
        // bodyMedium 16sp×1.4286≈22.9sp；TextView 默认行高约 1.2em，补差值
        cb.qualitySubCurrent.setLineSpacing(dp(5.1f).toFloat(), 1f)
        cb.qualitySubNext.setLineSpacing(dp(3.7f).toFloat(), 1f)
        // 点击字幕区跳完整字幕页
        cb.qualityTextContainer.setOnClickListener { pager.showSubtitleList() }
    }

    /** 顶栏/底部的渐进模糊遮罩：对应 MD3 HazeProgressive.verticalGradient(1→0 / 0→1)。 */
    private fun addHazeVeils() {
        val root = binding.root as ConstraintLayout
        val top = View(activity).apply {
            id = View.generateViewId()
            alpha = 0f
            visibility = View.GONE
        }
        val bottom = View(activity).apply {
            id = View.generateViewId()
            alpha = 0f
            visibility = View.GONE
        }
        root.addView(top, 2, ConstraintLayout.LayoutParams(0, dp(88f)).apply {
            startToStart = ConstraintSet.PARENT_ID
            endToEnd = ConstraintSet.PARENT_ID
            topToTop = ConstraintSet.PARENT_ID
        })
        root.addView(bottom, 3, ConstraintLayout.LayoutParams(0, dp(120f)).apply {
            startToStart = ConstraintSet.PARENT_ID
            endToEnd = ConstraintSet.PARENT_ID
            bottomToBottom = ConstraintSet.PARENT_ID
        })
        topVeil = top
        bottomVeil = bottom
        updateVeilColors()
    }

    private fun updateVeilColors() {
        val s = colors?.surface ?: 0xFF191C20.toInt()
        topVeil?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(withAlpha(s, 0.88f), withAlpha(s, 0f)),
        )
        bottomVeil?.background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(withAlpha(s, 0.9f), withAlpha(s, 0f)),
        )
    }

    private fun withAlpha(argb: Int, alpha: Float): Int =
        (argb and 0x00FFFFFF) or (((alpha * 255).toInt().coerceIn(0, 255)) shl 24)

    fun applyQualityMode(animate: Boolean) {
        val target = AppConfig.qualityVisual
        val durationScale = Settings.Global.getFloat(
            activity.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        val running = animator?.isRunning == true
        if (!animate || !initialized || durationScale <= 0f) {
            animator?.cancel()
            setState(target)
        } else if (running) {
            // 连点开关：背景/透明度与圆形封面都从当前实际视觉状态反向出发，不跳变
            val cover = pager.coverBinding.ivCover
            animateTo(
                target,
                startT = (1f - animCurrentT).coerceIn(0f, 1f),
                startOffsetY = cover.translationY,
                startScale = cover.scaleX,
            )
        } else {
            animateTo(target)
        }
    }

    fun isQuality(): Boolean = quality

    fun isLandscapeSplit(): Boolean = landscapeSplit

    fun setCover(path: String?, sourceOrigin: String?) {
        coverPath = path
        coverOrigin = sourceOrigin
        backdrop.setCover(path, sourceOrigin)
        reloadColors()
    }

    fun onNightChanged() {
        if (initialized) {
            reloadColors()
            applyStatusBar(quality)
            if (quality) colors?.let { applyColors(it) }
        }
    }

    private fun reloadColors() {
        seedJob?.cancel()
        val path = coverPath
        val origin = coverOrigin
        seedJob = activity.lifecycleScope.launch {
            val seed = QualitySeed.extract(activity, path, origin)
            val built = QualityScheme.build(seed, AppConfig.isNightTheme)
            colors = built
            applyColors(built)
        }
    }

    private fun applyColors(c: QualityColors) {
        backdrop.setColors(c)
        updateVeilColors()
        binding.qualityProgress.activeColor = c.onSurface
        binding.qualityProgress.inactiveColor = withAlpha(c.onSurface, 0.38f)
        binding.qualityPlay.bindColors(c)
        pager.coverBinding.qualitySubCurrent.setTextColor(c.onSurface)
        pager.coverBinding.qualitySubNext.setTextColor(withAlpha(c.onSurface, 0.5f))
        if (quality) {
            binding.tvDurTime.setTextColor(c.onSurfaceVariant)
            binding.tvAllTime.setTextColor(c.onSurfaceVariant)
            applyChapterStyle(c)
            applyTimerStyle(c)
            applyQualityButtonColors(c)
            refreshTopBarColor()
        }
        pager.setQualityMode(quality, c)
    }

    private fun applyTimerStyle(c: QualityColors) {
        binding.tvTimer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8f).toFloat()
            setColor(c.surfaceContainer)
        }
        binding.tvTimer.setTextColor(c.onSurface)
        binding.tvTimer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        binding.tvTimer.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        binding.tvTimer.compoundDrawableTintList = ColorStateList.valueOf(c.onSurface)
        binding.tvTimer.compoundDrawablePadding = dp(4f)
        binding.tvTimer.gravity = Gravity.CENTER_VERTICAL
        binding.tvTimer.compoundDrawablesRelative.getOrNull(0)?.setBounds(0, 0, dp(14f), dp(14f))
        val p = dp(8f)
        binding.tvTimer.setPadding(p, dp(4f), p, dp(4f))
    }

    private fun restoreTimerStyle() {
        binding.tvTimer.background = origTimerBg
        origTimerTextColors?.let { binding.tvTimer.setTextColor(it) }
        binding.tvTimer.compoundDrawableTintList = origTimerCompoundTint
        if (origTimerTextSize > 0f) {
            binding.tvTimer.setTextSize(TypedValue.COMPLEX_UNIT_PX, origTimerTextSize)
        }
        origTimerTypeface?.let { binding.tvTimer.typeface = it }
        binding.tvTimer.compoundDrawablePadding = origTimerCompoundPadding
        origTimerPadding?.let {
            binding.tvTimer.setPadding(it[0], it[1], it[2], it[3])
        }
    }

    private fun applyQualityButtonColors(c: QualityColors) {
        val variant = ColorStateList.valueOf(c.onSurfaceVariant)
        (binding.ivTimer as ImageView).imageTintList = variant
        (binding.ivChapter as ImageView).imageTintList = variant
        (binding.ivPlayMode as ImageView).imageTintList = variant
        binding.tvSpeed.backgroundTintList = variant
        (binding.ivSkipPrevious as ImageView).imageTintList = variant
        (binding.ivSkipNext as ImageView).imageTintList = variant
        (binding.ivSkipPrevious.background as? GradientDrawable)?.setColor(c.surfaceContainerLow)
        (binding.ivSkipNext.background as? GradientDrawable)?.setColor(c.surfaceContainerLow)
    }

    private fun borderless(): Drawable? = TypedValue().let { tv ->
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        ContextCompat.getDrawable(activity, tv.resourceId)
    }

    private fun capture(v: View): SavedState {
        val img = v as? ImageView
        val tv = v as? TextView
        return SavedState(
            parent = v.parent as ViewGroup,
            index = (v.parent as ViewGroup).indexOfChild(v),
            params = v.layoutParams,
            bg = v.background,
            bgTint = v.backgroundTintList,
            drawable = img?.drawable,
            imageTint = img?.imageTintList,
            text = tv?.text,
            textColor = tv?.textColors,
            textSize = tv?.textSize ?: 0f,
            includeFontPadding = tv?.includeFontPadding ?: true,
            padding = intArrayOf(v.paddingLeft, v.paddingTop, v.paddingRight, v.paddingBottom),
        )
    }

    private fun moveTo(v: View, target: ViewGroup, lp: ViewGroup.LayoutParams, index: Int = -1) {
        if (!saved.containsKey(v)) {
            (v.parent as? ViewGroup)?.let { parent ->
                if (!origChildOrder.containsKey(parent)) {
                    origChildOrder[parent] = (0 until parent.childCount).map { parent.getChildAt(it) }
                }
            }
            saved[v] = capture(v)
        }
        (v.parent as? ViewGroup)?.removeView(v)
        if (index >= 0) target.addView(v, index, lp) else target.addView(v, lp)
    }

    /** 原位复用老按钮与老时间文本，仅改位置与样式；不新建副本。 */
    private fun enterQuality() {
        val c = colors
        val vColor = c?.onSurfaceVariant ?: 0xFF43474E.toInt()
        val row1 = binding.qualityRow1
        val row2 = binding.qualityRow2
        val timeRow = binding.qualityTimeRow

        // 时间/百分比直接复用老 TextView（解决拖动时不更新的问题）
        val timeLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        moveTo(binding.tvDurTime, timeRow, timeLp)
        // 当前时间在左、总时长/100% 在右（与 MD3 一致）
        timeSpacer = Space(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }.also { timeRow.addView(it) }
        moveTo(binding.tvAllTime, timeRow, LinearLayout.LayoutParams(timeLp))
        // 在 capture 之后才改字号，保证切回老 UI 还原原字号
        listOf(binding.tvDurTime, binding.tvAllTime).forEach {
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            it.includeFontPadding = false
            it.setTextColor(vColor)
        }

        val btnLp = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply {
            setMargins(dp(14f), 0, dp(14f), 0)
        }
        listOf(binding.ivTimer, binding.tvSpeed, binding.ivPlayMode, binding.ivChapter).forEach { v ->
            moveTo(v, row2, LinearLayout.LayoutParams(btnLp))
        }
        val landscape = activity.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val bigLp = LinearLayout.LayoutParams(dp(48f), dp(48f)).apply {
            setMargins(if (landscape) dp(8f) else dp(24f), 0, if (landscape) dp(8f) else dp(24f), 0)
            if (landscape) weight = 1f
            gravity = if (landscape) Gravity.START else Gravity.CENTER
        }
        val nextLp = LinearLayout.LayoutParams(bigLp).apply {
            if (landscape) gravity = Gravity.END
        }
        // 第一行顺序固定为「上一章 / 播放 / 下一章」，播放键来自 XML 已在中间
        moveTo(binding.ivSkipPrevious, row1, bigLp, 0)
        moveTo(binding.ivSkipNext, row1, nextLp)
        // 第二行：MD3 SmallAnimatedButton 规格（容器 36dp、有效图标 18dp）；
        // 四个图标在 24dp viewport 内有效像素约 18/24，故统一 6dp padding → 24dp 图标框 → 18dp 有效像素
        val iconPad = dp(6f)
        listOf(binding.ivTimer, binding.ivChapter, binding.ivPlayMode).forEach { v ->
            v.background = borderless()
            v.setPadding(iconPad, iconPad, iconPad, iconPad)
        }
        binding.tvSpeed.text = ""
        binding.tvSpeed.background = ContextCompat.getDrawable(activity, R.drawable.ic_md3_speed)?.mutate()
        binding.tvSpeed.backgroundTintList = ColorStateList.valueOf(vColor)
        binding.tvSpeed.setPadding(iconPad, iconPad, iconPad, iconPad)
        binding.tvSpeed.stateListAnimator = null
        // 定时图标保持老资源，目录用 MD3 Tune（切换经典）图标，播放模式保持老图标
        (binding.ivChapter as ImageView).setImageResource(R.drawable.ic_md3_tune)
        // 第一行：MD3 SkipPrevious / SkipNext（上一章 / 下一章）
        listOf(binding.ivSkipPrevious, binding.ivSkipNext).forEach { v ->
            val pad = dp(12f)
            v.setPadding(pad, pad, pad, pad)
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c?.surfaceContainerLow ?: 0xFFF2F3FA.toInt())
            }
        }
        (binding.ivSkipPrevious as ImageView).setImageResource(R.drawable.ic_md3_skip_previous)
        (binding.ivSkipNext as ImageView).setImageResource(R.drawable.ic_md3_skip_next)
        if (c != null) applyQualityButtonColors(c)
        applyChapterStyle(c)
        colors?.let { applyTimerStyle(it) }
    }

    private fun applyChapterStyle(c: QualityColors?) {
        binding.tvSubTitle.apply {
            // 比圆形未选中字幕（16sp）小 2 个字号
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(c?.onSurfaceVariant ?: 0xFF49454F.toInt())
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dp(24f), dp(4f), dp(24f), dp(6f))
            includeFontPadding = false
        }
    }

    private fun exitQuality() {
        saved.entries.sortedBy { it.value.index }.forEach { (v, st) ->
            (v.parent as? ViewGroup)?.removeView(v)
            st.parent.addView(v, st.index.coerceAtMost(st.parent.childCount), st.params)
            v.background = st.bg
            v.backgroundTintList = st.bgTint
            if (v is ImageView) {
                v.setImageDrawable(st.drawable)
                v.imageTintList = st.imageTint
            }
            if (v is TextView) {
                st.text?.let { v.text = it }
                st.textColor?.let { v.setTextColor(it) }
                if (st.textSize > 0f) v.setTextSize(TypedValue.COMPLEX_UNIT_PX, st.textSize)
                v.includeFontPadding = st.includeFontPadding
            }
            v.setPadding(st.padding[0], st.padding[1], st.padding[2], st.padding[3])
        }
        saved.clear()
        timeSpacer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        timeSpacer = null
        // 按进入前的完整子 View 顺序重排，杜绝 spacer 与按钮错位
        origChildOrder.forEach { (parent, order) ->
            order.forEachIndexed { index, child ->
                if (child.parent === parent) {
                    if (parent.getChildAt(index) !== child) {
                        parent.removeView(child)
                        parent.addView(child, index.coerceAtMost(parent.childCount))
                    }
                } else {
                    parent.addView(child, index.coerceAtMost(parent.childCount))
                }
            }
        }
        origChildOrder.clear()
        // 还原 tv_sub_title 老样式（文本由 Activity 的章节事件继续驱动）
        binding.tvSubTitle.apply {
            val st = savedSubTitle
            if (st != null) {
                setTextSize(TypedValue.COMPLEX_UNIT_PX, st.textSize)
                st.textColor?.let { setTextColor(it) }
                setPadding(st.padding[0], st.padding[1], st.padding[2], st.padding[3])
                maxLines = st.maxLines
                gravity = st.gravity
                includeFontPadding = st.includeFontPadding
            }
        }
        restoreTimerStyle()
        restoreTopBarColor()
        restoreSubTitleLayout()
    }

    private data class SubTitleStyle(
        val textSize: Float, val textColor: ColorStateList?, val padding: IntArray,
        val maxLines: Int, val gravity: Int, val includeFontPadding: Boolean,
    )

    private var savedSubTitle: SubTitleStyle? = null

    private fun saveSubTitleStyleIfNeeded() {
        if (savedSubTitle != null) return
        binding.tvSubTitle.let {
            savedSubTitle = SubTitleStyle(
                it.textSize, it.textColors,
                intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom),
                it.maxLines, it.gravity, it.includeFontPadding,
            )
        }
    }

    /** 只同步自建进度条，不拷贝任何老 TextView 的文本。 */
    fun syncFromOld() {
        val oldMax = binding.playerProgress.max
        if (binding.qualityProgress.max != oldMax) binding.qualityProgress.max = oldMax
        binding.qualityProgress.progress = binding.playerProgress.progress
        binding.qualityProgress.bufferProgress = binding.playerProgress.secondaryProgress
    }

    fun setPlaying(playing: Boolean, animate: Boolean) {
        binding.qualityPlay.setPlaying(playing, animate)
        // 播放态即取消加载圈，避免播放成功但 upLoading(false) 未送达时一直转圈
        if (playing) binding.qualityPlay.setLoading(false)
    }

    fun setLoading(loading: Boolean) {
        binding.qualityPlay.setLoading(loading)
    }

    fun setChapter(text: String?) {
        chapterText = text.orEmpty()
        if (quality) {
            binding.tvSubTitle.text = chapterText
            applyChapterVisibility()
            if (!animating) refreshQualityGeometry()
        }
    }

    private fun applyChapterVisibility() {
        if (!quality) return
        val visible = !chapterText.isNullOrBlank() && !showingSubtitleList
        binding.tvSubTitle.visibility = if (visible) View.VISIBLE else View.GONE
        applySubTitleLayout()
    }

    private fun applySubTitleLayout() {
        val orig = origSubTitleLp as? ConstraintLayout.LayoutParams ?: return
        val showChapter = binding.tvSubTitle.visibility == View.VISIBLE
        val lp = ConstraintLayout.LayoutParams(orig)
        if (quality) {
            lp.width = ConstraintLayout.LayoutParams.MATCH_PARENT
            lp.startToStart = ConstraintSet.PARENT_ID
            lp.endToStart = ConstraintLayout.LayoutParams.UNSET
            lp.startToEnd = ConstraintLayout.LayoutParams.UNSET
            lp.endToEnd = ConstraintSet.PARENT_ID
            lp.topToBottom = ConstraintLayout.LayoutParams.UNSET
            lp.bottomToTop = if (showChapter) R.id.quality_bottom else ConstraintLayout.LayoutParams.UNSET
            lp.bottomToBottom = if (showChapter) ConstraintLayout.LayoutParams.UNSET else R.id.quality_bottom
            lp.horizontalWeight = 0f
        }
        if (binding.tvSubTitle.layoutParams !== lp && (quality || binding.tvSubTitle.layoutParams !== orig)) {
            binding.tvSubTitle.layoutParams = if (quality) lp else orig
        }
    }

    private fun restoreSubTitleLayout() {
        val orig = origSubTitleLp ?: return
        if (binding.tvSubTitle.layoutParams !== orig) binding.tvSubTitle.layoutParams = orig
    }

    fun setSubtitleLines(cur: String?, next: String?) {
        // 换章中间态字幕会短暂清空，此时不重算几何，避免圆形上下闪
        if (pager.isChapterSwitching) return
        val cb = pager.coverBinding
        val curBlank = cur.isNullOrBlank()
        val nextBlank = next.isNullOrBlank()
        val newHasSub = !(curBlank && nextBlank)
        val changed = newHasSub != hasSubtitle
        hasSubtitle = newHasSub
        cb.qualitySubCurrent.text = cur.orEmpty()
        cb.qualitySubNext.text = next.orEmpty()
        if (quality && !animating) {
            if (changed) animateCoverForSubtitleChange() else {
                refreshQualityGeometry()
                syncOrientation()
            }
        }
    }

    /** 章节间「有字幕 ↔ 无字幕」切换时，圆形按开关同样的 320ms 曲线平滑移动。 */
    private fun animateCoverForSubtitleChange() {
        val root = coverPage ?: return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        val delta = measureBottomDelta(w)
        val newPageH = h
        val oldPageH = newPageH + delta
        val (gFrom, _) = qualityGeom(newPageH, oldPageH, !hasSubtitle)
        val (gTo, planTo) = qualityGeom(newPageH, oldPageH, hasSubtitle)
        val cover = pager.coverBinding.ivCover
        val dy0 = (gFrom.top + gFrom.size / 2f) - (gTo.top + gTo.size / 2f)
        val s0 = if (gTo.size > 0) gFrom.size.toFloat() / gTo.size else 1f
        if (!landscapeSplit) applyQualityCoverGeometry(gTo)
        applySubtitlePlan(planTo)
        subtitleChangeAnimator?.cancel()
        cover.translationY = dy0
        cover.scaleX = s0
        cover.scaleY = s0
        subtitleChangeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener {
                val inv = 1f - (it.animatedValue as Float)
                cover.translationY = dy0 * inv
                cover.scaleX = 1f + (s0 - 1f) * inv
                cover.scaleY = cover.scaleX
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = resetCoverMotion(cover)
                override fun onAnimationCancel(animation: Animator) = resetCoverMotion(cover)
            })
            start()
        }
    }

    /** 老背景层保留 iv_bg；新背景层 quality_backdrop 盖在上面，动画期间连续过渡。 */
    private fun oldViews(): List<View> = listOf(
        binding.vwBg, binding.tvChapterIndex, binding.llPlayerProgress, binding.llPlayMenu,
    )

    private fun qualityViews(): List<View> = listOf(
        binding.qualityBackdrop, binding.qualityBottom, pager.coverBinding.qualityTextContainer,
    )

    private fun applyTopBarColor(color: Int) {
        binding.titleBar.setTitleTextColor(color)
        val tb = binding.titleBar.toolbar
        tb.navigationIcon?.let { orig ->
            val d = DrawableCompat.wrap(orig.mutate())
            DrawableCompat.setTint(d, color)
            tb.navigationIcon = d
        }
        tb.overflowIcon?.let { orig ->
            val d = DrawableCompat.wrap(orig.mutate())
            DrawableCompat.setTint(d, color)
            tb.overflowIcon = d
        }
        val menu = tb.menu
        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            if (!origMenuItemIcons.containsKey(item)) {
                origMenuItemIcons[item] = item.icon?.constantState?.newDrawable()
            }
            item.icon?.let { orig ->
                val d = DrawableCompat.wrap(orig.mutate())
                DrawableCompat.setTint(d, color)
                item.icon = d
            }
        }
    }

    /** 菜单 inflate 后调用，补齐菜单图标着色。 */
    fun refreshTopBarColor() {
        if (!quality) return
        colors?.let { applyTopBarColor(it.onSurface) }
    }

    private fun findTitleTextColor(): Int {
        val tb = binding.titleBar.toolbar
        for (i in 0 until tb.childCount) {
            val v = tb.getChildAt(i)
            if (v is TextView && v.text?.toString() == tb.title?.toString()) return v.currentTextColor
        }
        return -1
    }

    private fun restoreTopBarColor() {
        if (origTitleTextColor != -1) binding.titleBar.setTitleTextColor(origTitleTextColor)
        val tb = binding.titleBar.toolbar
        tb.navigationIcon = origNavIcon
        tb.overflowIcon = origOverflowIcon
        origMenuItemIcons.forEach { (item, icon) -> item.icon = icon }
        origMenuItemIcons.clear()
    }

    private fun setStatusBarLight(light: Boolean) {
        if (statusBarLightApplied == light) return
        statusBarLightApplied = light
        WindowInsetsControllerCompat(activity.window, activity.window.decorView).isAppearanceLightStatusBars = light
    }

    private fun applyStatusBar(isQuality: Boolean) {
        // 新 UI 与 MD3 一致：日间深色图标、夜间浅色图标；老 UI 恢复进入前的原主题状态
        setStatusBarLight(if (isQuality) !AppConfig.isNightTheme else origLightStatusBars)
    }

    private fun setState(target: Boolean) {
        quality = target
        animator = null
        bottomHidden = false
        bottomHandler.removeCallbacks(restoreBottom)
        bottomHideAnimator?.cancel()
        binding.qualityBottom.alpha = 1f
        binding.qualityBottom.translationY = 0f
        binding.tvSubTitle.translationX = 0f
        (binding.playerPager.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            if (lp.bottomMargin != 0) {
                lp.bottomMargin = 0
                binding.playerPager.layoutParams = lp
            }
        }
        bottomVeil?.alpha = if (target) 1f else 0f
        topVeil?.alpha = if (target) 1f else 0f
        bottomVeil?.visibility = if (target) View.VISIBLE else View.GONE
        topVeil?.visibility = if (target) View.VISIBLE else View.GONE

        if (target) {
            saveSubTitleStyleIfNeeded()
            if (cachedOldBottomH < 0) cachedOldBottomH = measureOldBottomH(rootWidth())
        } else {
            cachedOldBottomH = -1
        }
        if (target) enterQuality() else exitQuality()

        oldViews().forEach {
            it.visibility = if (target) View.GONE else View.VISIBLE
            it.alpha = 1f
        }
        qualityViews().forEach {
            it.visibility = if (target) View.VISIBLE else View.GONE
            it.alpha = 1f
        }
        pager.coverBinding.lyricViewX.visibility = if (target) View.GONE else View.VISIBLE
        pager.coverBinding.lyricViewX.alpha = 1f
        applySubTitleLayout()
        applyPagerBottom(target)
        applyChapterVisibility()
        if (target) {
            refreshQualityGeometry()
            syncOrientation()
        } else {
            pager.setLandscapeSplit(false)
            landscapeSplit = false
            binding.playerPager.visibility = View.VISIBLE
            binding.root.findViewById<View>(R.id.quality_land_split)?.visibility = View.GONE
            restoreCoverLayout()
        }
        pager.setQualityMode(target, colors)
        if (target) colors?.let { refreshTopBarColor() } else restoreTopBarColor()
        // 动画期间由 updateListener 按背景亮度过半切换，避免起始帧闪一下
        if (!animating) applyStatusBar(target)
        if (!animating) backdrop.settle(target)
        syncFromOld()
    }

    // ---------------- 几何：先算，再切，再动画 ----------------

    private fun rootWidth(): Int = (binding.root as ConstraintLayout).width

    private fun measureHeight(v: View, width: Int, force: Boolean = false): Int {
        if (!force && v.visibility == View.GONE) return 0
        v.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return v.measuredHeight
    }

    /** 老 UI 底部高度：必须在按钮仍在老容器里时测量并缓存，绝不测空容器。 */
    private fun measureOldBottomH(width: Int): Int =
        measureHeight(binding.tvSubTitle, width, true) +
            measureHeight(binding.tvChapterIndex, width, true) +
            measureHeight(binding.llPlayerProgress, width, true) +
            measureHeight(binding.llPlayMenu, width, true)

    /** 新 UI 底部高度：章节行 + 进度条/时间/两行按钮（force 保证切换前 GONE 时也能测准）。 */
    private fun measureNewBottomH(width: Int): Int =
        measureHeight(binding.tvSubTitle, width, true) + measureHeight(binding.qualityBottom, width, true)

    private fun measureBottomDelta(width: Int): Int =
        measureNewBottomH(width) - (if (cachedOldBottomH >= 0) cachedOldBottomH else measureOldBottomH(width))

    private fun oldGeom(pageOldH: Int, hasSub: Boolean): CoverGeom {
        val d = min(dp(260f), pageOldH)
        return if (hasSub) CoverGeom(d, 0) else CoverGeom(d, (pageOldH - d) / 2)
    }

    /**
     * 先缩圆再让字幕区吸收：按钮增高 delta 优先由圆形缩小承担（最多 20dp），
     * 这样 delta≤20dp 时字幕区高度与老 UI 完全一致；剩余 delta 才由字幕区吸收，
     * 字幕区仍不足 64dp 才隐藏两行字幕并按老 UI 规则让圆居中。
     */
    /** 字幕展示计划：从最下面一行逐行隐藏，至少 2 行，不足则全部隐藏。 */
    private data class SubtitlePlan(val currentLines: Int, val nextLines: Int) {
        val show: Boolean get() = currentLines + nextLines >= 2
    }

    private fun subtitleHeight(plan: SubtitlePlan): Int {
        if (!plan.show) return 0
        var h = plan.currentLines * dp(25.5f)
        if (plan.nextLines > 0) h += dp(8f) + plan.nextLines * dp(22.9f)
        return h
    }

    /**
     * 圆形位置/大小与字幕行数先算再动画：
     * 1) 圆形保持老 UI 直径与顶部位置不变；
     * 2) 从最下面一行逐行隐藏（3+3→3+2→3+1→3+0→2+0），少于 2 行则全部隐藏；
     * 3) 全部隐藏后仍不足才缩小圆形（最小 120dp）；
     * 4) 无字幕时圆形顶点仍按老页规则算，中心不随 pager 高度变化而弹跳。
     */
    private fun qualityGeom(pageNewH: Int, pageOldH: Int, hasSub: Boolean): Pair<CoverGeom, SubtitlePlan> {
        val dOld = min(dp(260f), pageOldH)
        if (hasSub) {
            val space = pageNewH - dOld
            for (plan in SUBTITLE_PLANS) {
                if (subtitleHeight(plan) <= space) return CoverGeom(dOld, 0) to plan
            }
            val minD = dp(120f)
            val d = maxOf(minD, minOf(dOld, pageNewH))
            return CoverGeom(d, (pageNewH - d) / 2) to SubtitlePlan(0, 0)
        }
        val topOld = (pageOldH - dOld) / 2
        return CoverGeom(dOld, topOld) to SubtitlePlan(0, 0)
    }

    private fun applySubtitlePlan(plan: SubtitlePlan) {
        val cb = pager.coverBinding
        showSubtitleApplied = plan.show
        cb.qualityTextContainer.visibility = if (plan.show) View.VISIBLE else View.GONE
        cb.qualitySubCurrent.maxLines = plan.currentLines.coerceAtLeast(1)
        cb.qualitySubNext.maxLines = plan.nextLines.coerceAtLeast(1)
        cb.qualitySubCurrent.visibility = if (plan.currentLines > 0) View.VISIBLE else View.GONE
        cb.qualitySubNext.visibility = if (plan.nextLines > 0) View.VISIBLE else View.GONE
    }

    companion object {
        private val SUBTITLE_PLANS = listOf(
            SubtitlePlan(3, 3), SubtitlePlan(3, 2), SubtitlePlan(3, 1),
            SubtitlePlan(3, 0), SubtitlePlan(2, 0),
        )
    }

    private fun applyPagerBottom(qualityMode: Boolean) {
        val pv = binding.playerPager
        val orig = origPagerLp ?: run {
            origPagerLp = pv.layoutParams
            pv.layoutParams
        }
        val target = when {
            !qualityMode -> R.id.tv_sub_title
            binding.tvSubTitle.visibility == View.VISIBLE -> R.id.tv_sub_title
            else -> R.id.quality_bottom
        }
        if (target == pagerBottomTarget) return
        if (!qualityMode) {
            pv.layoutParams = orig
        } else {
            val src = orig as? ConstraintLayout.LayoutParams ?: return
            val lp = ConstraintLayout.LayoutParams(src)
            lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
            lp.bottomToTop = target
            pv.layoutParams = lp
        }
        pagerBottomTarget = target
    }

    private var pagerBottomTarget = -1

    private fun applyQualityCoverGeometry(g: CoverGeom) {
        if (appliedGeom == g) return
        val cover = pager.coverBinding.ivCover
        val src = origCoverLp as? ConstraintLayout.LayoutParams ?: return
        val lp = ConstraintLayout.LayoutParams(src)
        lp.width = g.size
        lp.height = g.size
        lp.topMargin = g.top
        lp.bottomMargin = 0
        lp.leftToLeft = ConstraintSet.PARENT_ID
        lp.rightToRight = ConstraintSet.PARENT_ID
        lp.topToTop = ConstraintSet.PARENT_ID
        lp.topToBottom = ConstraintLayout.LayoutParams.UNSET
        lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
        lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
        lp.verticalBias = 0f
        cover.layoutParams = lp
        appliedGeom = g
    }

    private fun restoreCoverLayout() {
        val cover = pager.coverBinding.ivCover
        val orig = origCoverLp ?: return
        if (cover.layoutParams !== orig) cover.layoutParams = orig
        appliedGeom = null
        showSubtitleApplied = null
    }

    private fun refreshQualityGeometry() {
        if (animating || !quality) return
        val root = coverPage ?: (pager.coverBinding.root as? ConstraintLayout) ?: return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        val delta = measureBottomDelta(w)
        val newPageH = h
        val oldPageH = newPageH + delta
        val (g, plan) = qualityGeom(newPageH, oldPageH, hasSubtitle)
        applyQualityCoverGeometry(g)
        applySubtitlePlan(plan)
        if (landscapeSplit) applyLandscapeCoverGeometry()
    }

    private fun animateTo(
        target: Boolean,
        startT: Float = 0f,
        startOffsetY: Float? = null,
        startScale: Float? = null,
    ) {
        animator?.cancel()
        orientationCoverAnimator?.cancel()
        subtitleChangeAnimator?.cancel()
        val root = pager.coverBinding.root as? ConstraintLayout
        val cover = pager.coverBinding.ivCover
        val w = root?.width ?: 0
        val h = root?.height ?: 0
        if (root == null || w <= 0 || h <= 0) {
            setState(target)
            return
        }
        // 先算起点几何（切换前状态）
        if (target && cachedOldBottomH < 0) cachedOldBottomH = measureOldBottomH(w)
        val deltaBefore = measureBottomDelta(w)
        val oldPageHBefore: Int
        val newPageHBefore: Int
        if (quality) {
            newPageHBefore = h
            oldPageHBefore = h + deltaBefore
        } else {
            oldPageHBefore = h
            newPageHBefore = (h - deltaBefore).coerceAtLeast(1)
        }
        val gFrom = if (quality) {
            qualityGeom(newPageHBefore, oldPageHBefore, hasSubtitle).first
        } else {
            oldGeom(oldPageHBefore, hasSubtitle)
        }

        animating = true
        setState(target)
        // 终点几何在 setState 之后按新样式与新按钮位置重算，避免动画结束跳变
        val hAfter = root.height
        val deltaAfter = measureBottomDelta(w)
        val newPageH: Int
        val oldPageH: Int
        if (target) {
            newPageH = hAfter
            oldPageH = newPageH + deltaAfter
        } else {
            oldPageH = hAfter
            newPageH = (hAfter - deltaAfter).coerceAtLeast(1)
        }
        val (gNew, planNew) = qualityGeom(newPageH, oldPageH, hasSubtitle)
        val gTo = if (target) gNew else oldGeom(oldPageH, hasSubtitle)
        if (target && !landscapeSplit) applyQualityCoverGeometry(gNew)
        applySubtitlePlan(planNew)

        val dy0 = (gFrom.top + gFrom.size / 2f) - (gTo.top + gTo.size / 2f)
        val s0 = if (gTo.size > 0) gFrom.size.toFloat() / gTo.size else 1f
        val fromOffsetY = startOffsetY ?: dy0
        val fromScale = startScale ?: s0
        if (target) {
            oldViews().forEach { it.visibility = View.VISIBLE; it.alpha = 1f }
            pager.coverBinding.lyricViewX.visibility = View.VISIBLE
            pager.coverBinding.lyricViewX.alpha = 1f
        } else {
            qualityViews().forEach {
                if (it !== pager.coverBinding.qualityTextContainer) { it.visibility = View.VISIBLE; it.alpha = 1f }
            }
        }
        // 模糊连续过渡：0=老 UI，1=MD3；新→老与老→新走同一条曲线
        val fromT = if (target) 0f else 1f
        val toT = if (target) 1f else 0f
        val t0 = startT.coerceIn(0f, 1f)
        animCurrentT = t0
        val bgStart = fromT + (toT - fromT) * t0
        backdrop.setTransitionProgress(bgStart)
        binding.vwBg.alpha = 1f - bgStart
        topVeil?.visibility = View.VISIBLE
        bottomVeil?.visibility = View.VISIBLE
        topVeil?.alpha = bgStart
        bottomVeil?.alpha = bgStart
        setStatusBarLight(if (bgStart >= 0.5f) !AppConfig.isNightTheme else origLightStatusBars)

        val a = ValueAnimator.ofFloat(t0, 1f).apply {
            duration = (320L * (1f - t0)).toLong().coerceAtLeast(60L)
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                animCurrentT = t
                val inv = 1f - t
                // 封面位移/缩放按当前段单独归一化，连点反向时从实际视觉状态连续出发
                val coverF = if (t0 < 1f) ((t - t0) / (1f - t0)).coerceIn(0f, 1f) else 1f
                val coverInv = 1f - coverF
                cover.translationY = fromOffsetY * coverInv
                cover.scaleX = 1f + (fromScale - 1f) * coverInv
                cover.scaleY = cover.scaleX
                val bgT = fromT + (toT - fromT) * t
                backdrop.setTransitionProgress(bgT)
                binding.vwBg.alpha = 1f - bgT
                topVeil?.alpha = bgT
                bottomVeil?.alpha = bgT
                // 背景亮度过半时切换状态栏图标，避免过渡前半段图标与背景对比不足
                setStatusBarLight(if (bgT >= 0.5f) !AppConfig.isNightTheme else origLightStatusBars)
                if (target) {
                    oldViews().forEach { it.alpha = inv }
                    pager.coverBinding.lyricViewX.alpha = inv
                    qualityViews().forEach { it.alpha = t }
                } else {
                    qualityViews().forEach { it.alpha = inv }
                    oldViews().forEach { it.alpha = t }
                    pager.coverBinding.lyricViewX.alpha = t
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animating = false
                    resetCoverMotion(cover)
                    setState(target)
                }
                override fun onAnimationCancel(animation: Animator) {
                    animating = false
                    resetCoverMotion(cover)
                    // 动画被中断时归位可见性，避免新旧两套视图同时 VISIBLE 暴露老 UI
                    setState(quality)
                }
            })
        }
        animator = a
        a.start()
    }

    private fun resetCoverMotion(cover: View) {
        cover.translationX = 0f
        cover.translationY = 0f
        cover.scaleX = 1f
        cover.scaleY = 1f
    }

    private fun attachCoverSizing() {
        val root = pager.coverBinding.root as? ConstraintLayout ?: return
        coverPage = root
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (quality) refreshQualityGeometry()
        }
    }

    private var coverPage: ConstraintLayout? = null

    // ---------------- 横屏左封面 + 右全部字幕 ----------------

    /** 横屏新 UI 有字幕时左封面+右全部字幕；无字幕或竖屏保持单页圆形居中，切换时圆形做位置/尺寸过渡。 */
    fun syncOrientation() {
        val split = binding.root.findViewById<ViewGroup>(R.id.quality_land_split)
        // 无字幕不切两栏，圆形直接按老 UI 规则全屏居中
        val land = quality && hasSubtitle && pager.hasSubtitleLines &&
            activity.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (land && split != null && !landscapeSplit) {
            val from = coverRectInParent()
            pager.coverBinding.root.visibility = View.INVISIBLE
            pager.setLandscapeSplit(true, split)
            landscapeSplit = true
            binding.playerPager.visibility = View.GONE
            split.visibility = View.VISIBLE
            split.doOnLayout {
                if (!landscapeSplit) return@doOnLayout
                applyLandscapeCoverGeometry()
                pager.coverBinding.ivCover.doOnLayout {
                    if (!landscapeSplit) return@doOnLayout
                    animateCoverFromRect(from)
                    pager.coverBinding.root.visibility = View.VISIBLE
                }
            }
        } else if (land && split != null && landscapeSplit) {
            applyLandscapeCoverGeometry()
        } else if (landscapeSplit) {
            val from = coverRectInParent()
            pager.setLandscapeSplit(false)
            landscapeSplit = false
            pager.coverBinding.root.visibility = View.INVISIBLE
            binding.playerPager.visibility = View.VISIBLE
            split?.visibility = View.GONE
            refreshQualityGeometry()
            pager.coverBinding.ivCover.doOnLayout {
                if (landscapeSplit || !quality) return@doOnLayout
                animateCoverFromRect(from)
                pager.coverBinding.root.visibility = View.VISIBLE
            }
        } else if (quality && !hasSubtitle) {
            refreshQualityGeometry()
        }
    }

    private fun coverRectInParent(): RectF {
        val cover = pager.coverBinding.ivCover
        return RectF(cover.left.toFloat(), cover.top.toFloat(), cover.right.toFloat(), cover.bottom.toFloat())
    }

    /** 两个圆形位置/尺寸之间做 320ms 补间，首帧即落在起点，无跳变。 */
    private fun animateCoverFromRect(from: RectF) {
        val cover = pager.coverBinding.ivCover
        val to = RectF(cover.left.toFloat(), cover.top.toFloat(), cover.right.toFloat(), cover.bottom.toFloat())
        val dx = from.centerX() - to.centerX()
        val dy = from.centerY() - to.centerY()
        val s = if (to.width() > 0f) from.width() / to.width() else 1f
        orientationCoverAnimator?.cancel()
        cover.translationX = dx
        cover.translationY = dy
        cover.scaleX = s
        cover.scaleY = s
        orientationCoverAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener {
                val inv = 1f - (it.animatedValue as Float)
                cover.translationX = dx * inv
                cover.translationY = dy * inv
                cover.scaleX = 1f + (s - 1f) * inv
                cover.scaleY = cover.scaleX
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = resetCoverMotion(cover)
                override fun onAnimationCancel(animation: Animator) = resetCoverMotion(cover)
            })
            start()
        }
    }

    fun applyLandscapeSplit() = syncOrientation()

    private fun applyLandscapeCoverGeometry() {
        val page = pager.coverBinding.root
        val w = page.width
        val h = page.height
        if (w <= 0 || h <= 0) return
        val d = minOf(min(dp(260f), w - dp(32f)), h - dp(32f)).coerceAtLeast(dp(120f))
        val cover = pager.coverBinding.ivCover
        val src = origCoverLp as? ConstraintLayout.LayoutParams ?: return
        val lp = ConstraintLayout.LayoutParams(src)
        lp.width = d
        lp.height = d
        lp.startToStart = ConstraintSet.PARENT_ID
        lp.endToEnd = ConstraintSet.PARENT_ID
        lp.topToTop = ConstraintSet.PARENT_ID
        lp.bottomToBottom = ConstraintSet.PARENT_ID
        lp.leftToLeft = ConstraintSet.PARENT_ID
        lp.rightToRight = ConstraintSet.PARENT_ID
        lp.topMargin = 0
        lp.bottomMargin = 0
        lp.marginStart = 0
        lp.marginEnd = 0
        lp.verticalBias = 0.5f
        cover.layoutParams = lp
        pager.coverBinding.qualityTextContainer.visibility = View.GONE
    }

    // ---------------- 字幕滚动时底部渐进隐藏（MD3 ReadAloudPlayerScreen） ----------------

    private val restoreBottom = Runnable {
        if (!quality) return@Runnable
        bottomHidden = false
        animateBottomBar(visible = true)
    }

    fun onSubtitleUserScroll() {
        if (!quality || animating) return
        // 只有完整字幕页（或横屏左右分栏）的用户滚动才隐藏底部栏；
        // 圆形页拖动进度条会触发字幕列表 scrollToActive，不能误隐藏进度条与按钮
        if (!showingSubtitleList && !landscapeSplit) return
        bottomHandler.removeCallbacks(restoreBottom)
        if (!bottomHidden) {
            bottomHidden = true
            animateBottomBar(visible = false)
        }
        bottomHandler.postDelayed(restoreBottom, 650L)
    }

    private fun animateBottomBar(visible: Boolean) {
        bottomHideAnimator?.cancel()
        val v = binding.qualityBottom
        val fromA = v.alpha
        val fromY = v.translationY
        val toA = if (visible) 1f else 0f
        val toY = if (visible) 0f else v.height / 5f
        val fromMargin = (binding.playerPager.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
        val toMargin = if (visible) 0 else -v.height
        bottomHideAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (visible) 320L else 240L
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener {
                val t = it.animatedValue as Float
                v.alpha = fromA + (toA - fromA) * t
                v.translationY = fromY + (toY - fromY) * t
                (binding.playerPager.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    lp.bottomMargin = (fromMargin + (toMargin - fromMargin) * t).toInt()
                    binding.playerPager.layoutParams = lp
                }
                bottomVeil?.alpha = v.alpha
            }
            start()
        }
    }

    /** 返回小圆形共享元素前调用：取消动画、归位封面与老 UI，保证转场采样到原矩形。 */
    fun prepareForSharedReturn() {
        animator?.cancel()
        orientationCoverAnimator?.cancel()
        subtitleChangeAnimator?.cancel()
        bottomHideAnimator?.cancel()
        bottomHandler.removeCallbacks(restoreBottom)
        animating = false
        resetCoverMotion(pager.coverBinding.ivCover)
        backdrop.clearEffect()
        // 共享元素只需把圆形封面归位到老 UI 几何；不切换整个界面、不重建 ViewPager，
        // 这样跨窗口共享元素动画与老 UI 完全一致，也不会出现瞬间变回老 UI 或透亮帧
        if (landscapeSplit) {
            pager.setLandscapeSplit(false)
            landscapeSplit = false
            binding.playerPager.visibility = View.VISIBLE
            binding.root.findViewById<View>(R.id.quality_land_split)?.visibility = View.GONE
        }
        restoreCoverLayout()
    }

    fun release() {
        seedJob?.cancel()
        animator?.cancel()
        orientationCoverAnimator?.cancel()
        subtitleChangeAnimator?.cancel()
        bottomHideAnimator?.cancel()
        bottomHandler.removeCallbacks(restoreBottom)
        backdrop.clearEffect()
    }
}
