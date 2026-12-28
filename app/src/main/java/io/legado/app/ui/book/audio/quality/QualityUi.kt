package io.legado.app.ui.book.audio.quality

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.book.audio.AudioSubtitlePager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/**
 * 听书 / 沉浸听书共用的「质感视效」控制器。
 * 直接复用老 UI 的按钮实例（原 id / 原监听）：开启时把按钮移入新 UI 的两行位置并换样式，
 * 关闭时按保存的原父容器、原顺序、原 LayoutParams / 样式还原，老 UI 恢复原状。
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
    var onSpeedClick: (() -> Unit)? = null
    var onSeekStart: (() -> Unit)? = null
    var onSeekChanged: ((Int) -> Unit)? = null
    var onSeekStop: ((Int) -> Unit)? = null

    private class SavedState(
        val parent: ViewGroup, val index: Int, val params: ViewGroup.LayoutParams,
        val bg: Drawable?, val bgTint: ColorStateList?,
        val drawable: Drawable?, val imageTint: ColorStateList?,
        val text: CharSequence?, val textColor: ColorStateList?, val textSize: Float,
        val padding: IntArray,
    )

    private val saved = LinkedHashMap<View, SavedState>()
    private var colors: QualityColors? = null
    private var seedJob: Job? = null
    private var animator: ValueAnimator? = null
    private var coverPath: String? = null
    private var initialized = false
    private var quality = false
    private var coverPage: ConstraintLayout? = null
    private var hasSubtitle = false
    private var origCoverLp: ViewGroup.LayoutParams? = null
    private var origPagerLp: ViewGroup.LayoutParams? = null
    private var pagerBottomTarget = -1
    private var appliedGeom: CoverGeom? = null
    private var showSubtitleApplied: Boolean? = null

    /** 圆形封面在封面页内的几何（像素）：直径与顶部偏移。 */
    private data class CoverGeom(val size: Int, val top: Int)

    private val density get() = activity.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    fun init() {
        if (initialized) return
        initialized = true
        origCoverLp = pager.coverBinding.ivCover.layoutParams
        origPagerLp = binding.playerPager.layoutParams
        binding.qualityBgTint.alpha = 0.38f
        binding.qualityBgSurface.alpha = 0.52f
        binding.qualityPlay.setOnClickListener { onPlayClick?.invoke() }
        binding.qualityProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onSeekChanged?.invoke(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { onSeekStart?.invoke() }
            override fun onStopTrackingTouch(seekBar: SeekBar?) { onSeekStop?.invoke(seekBar?.progress ?: 0) }
        })
        initTypography()
        pager.onQualitySubtitle = { cur, next -> setSubtitleLines(cur, next) }
        pager.coverBinding.root.post { attachCoverSizing() }
        applyQualityMode(false)
    }

    private fun initTypography() {
        fun sp(view: TextView, size: Float) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            view.includeFontPadding = false
        }
        sp(binding.qualityChapter, 11f)
        sp(binding.qualityTimeCur, 11f)
        sp(binding.qualityTimeTotal, 11f)
        sp(pager.coverBinding.qualitySubCurrent, 17f)
        sp(pager.coverBinding.qualitySubNext, 16f)
        pager.coverBinding.qualitySubCurrent.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun applyQualityMode(animate: Boolean) {
        val target = AppConfig.qualityVisual
        if (!animate || !initialized || animator?.isRunning == true) {
            animator?.cancel()
            setState(target)
        } else {
            animateTo(target)
        }
    }

    fun isQuality(): Boolean = quality

    fun setCover(path: String?, sourceOrigin: String?) {
        coverPath = path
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
        seedJob = activity.lifecycleScope.launch {
            val seed = QualitySeed.extract(activity, path)
            val built = QualityScheme.build(seed, AppConfig.isNightTheme)
            colors = built
            applyColors(built)
        }
    }

    private fun applyColors(c: QualityColors) {
        backdrop.setColors(c)
        binding.qualityProgress.activeColor = c.onSurface
        binding.qualityProgress.inactiveColor = (c.onSurface and 0x00FFFFFF) or (0x61 shl 24)
        binding.qualityPlay.bindColors(c)
        binding.qualityTimeCur.setTextColor(c.onSurfaceVariant)
        binding.qualityTimeTotal.setTextColor(c.onSurfaceVariant)
        binding.qualityChapter.setTextColor(c.onSurfaceVariant)
        pager.coverBinding.qualitySubCurrent.setTextColor(c.onSurface)
        pager.coverBinding.qualitySubNext.setTextColor((c.onSurface and 0x00FFFFFF) or (0x80 shl 24))
        if (quality) applyQualityButtonColors(c)
        pager.setQualityMode(quality, c)
    }

    private fun applyQualityButtonColors(c: QualityColors) {
        val primary = ColorStateList.valueOf(c.onSurfaceVariant)
        (binding.ivTimer as ImageView).imageTintList = primary
        (binding.ivChapter as ImageView).imageTintList = primary
        (binding.ivPlayMode as ImageView).imageTintList = primary
        (binding.ivSkipPrevious as ImageView).imageTintList = primary
        (binding.ivSkipNext as ImageView).imageTintList = primary
        binding.tvSpeed.backgroundTintList = primary
        (binding.ivSkipPrevious.background as? GradientDrawable)?.setColor(c.surfaceContainerLow)
        (binding.ivSkipNext.background as? GradientDrawable)?.setColor(c.surfaceContainerLow)
    }

    private fun tonalBg(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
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
            padding = intArrayOf(v.paddingLeft, v.paddingTop, v.paddingRight, v.paddingBottom),
        )
    }

    private fun enterQuality() {
        val c = colors
        val vColor = c?.onSurfaceVariant ?: 0xFF43474E.toInt()
        val row1 = binding.qualityRow1
        val row2 = binding.qualityRow2
        listOf(binding.ivTimer, binding.tvSpeed, binding.ivPlayMode, binding.ivChapter).forEach { v ->
            if (!saved.containsKey(v)) saved[v] = capture(v)
            (v.parent as? ViewGroup)?.removeView(v)
            row2.addView(v, LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { setMargins(dp(10f), 0, dp(10f), 0) })
        }
        listOf(binding.ivSkipPrevious, binding.ivSkipNext).forEachIndexed { i, v ->
            if (!saved.containsKey(v)) saved[v] = capture(v)
            (v.parent as? ViewGroup)?.removeView(v)
            val lp = LinearLayout.LayoutParams(dp(48f), dp(48f)).apply { setMargins(dp(18f), 0, dp(18f), 0) }
            if (i == 0) row1.addView(v, 0, lp) else row1.addView(v, lp)
        }
        // row2: 图标 18dp 居中、透明容器
        listOf(binding.ivTimer, binding.ivChapter, binding.ivPlayMode).forEach { v ->
            val pad = dp(11f)
            v.setPadding(pad, pad, pad, pad)
            v.background = borderless()
        }
        (binding.ivTimer as ImageView).setImageResource(R.drawable.ic_md3_timer)
        (binding.ivChapter as ImageView).setImageResource(R.drawable.ic_md3_menu)
        binding.tvSpeed.text = ""
        binding.tvSpeed.background = ContextCompat.getDrawable(activity, R.drawable.ic_md3_speed)?.mutate()
        binding.tvSpeed.backgroundTintList = ColorStateList.valueOf(vColor)
        val padS = dp(11f)
        binding.tvSpeed.setPadding(padS, padS, padS, padS)
        binding.tvSpeed.stateListAnimator = null
        // row1: 上一章 / 下一章 tonal 圆形 + MD3 图标
        listOf(binding.ivSkipPrevious, binding.ivSkipNext).forEach { v ->
            val pad = dp(12f)
            v.setPadding(pad, pad, pad, pad)
            v.background = tonalBg(c?.surfaceContainerLow ?: 0xFFF2F3FA.toInt())
        }
        (binding.ivSkipPrevious as ImageView).setImageResource(R.drawable.ic_md3_fast_rewind)
        (binding.ivSkipNext as ImageView).setImageResource(R.drawable.ic_md3_fast_forward)
        if (c != null) applyQualityButtonColors(c)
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
            }
            v.setPadding(st.padding[0], st.padding[1], st.padding[2], st.padding[3])
        }
        saved.clear()
    }

    fun syncFromOld() {
        binding.qualityTimeCur.text = binding.tvDurTime.text
        binding.qualityTimeTotal.text = binding.tvAllTime.text
        val oldMax = binding.playerProgress.max
        if (binding.qualityProgress.max != oldMax) binding.qualityProgress.max = oldMax
        binding.qualityProgress.progress = binding.playerProgress.progress
    }

    fun setPlaying(playing: Boolean, animate: Boolean) {
        binding.qualityPlay.setPlaying(playing, animate)
    }

    fun setModeIcon(@Suppress("UNUSED_PARAMETER") resId: Int) = Unit

    fun setChapter(text: String?) {
        binding.qualityChapter.text = text.orEmpty()
        binding.qualityChapter.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
        if (initialized) {
            applyPagerBottom(quality)
            if (quality) refreshQualityGeometry()
        }
    }

    fun setSubtitleLines(cur: String?, next: String?) {
        val cb = pager.coverBinding
        val curBlank = cur.isNullOrBlank()
        val nextBlank = next.isNullOrBlank()
        hasSubtitle = !(curBlank && nextBlank)
        cb.qualitySubCurrent.text = cur.orEmpty()
        cb.qualitySubCurrent.visibility = if (curBlank) View.GONE else View.VISIBLE
        if (nextBlank) {
            cb.qualitySubNext.text = ""
            cb.qualitySubNext.visibility = View.GONE
        } else {
            cb.qualitySubNext.text = next
            cb.qualitySubNext.visibility = View.VISIBLE
        }
        if (quality) refreshQualityGeometry()
    }

    private fun oldViews(): List<View> = listOf(
        binding.ivBg, binding.vwBg, binding.tvSubTitle, binding.tvChapterIndex,
        binding.llPlayerProgress, binding.llPlayMenu, binding.tvTimer, binding.progressLoading,
    )

    private fun qualityViews(): List<View> = listOf(
        binding.qualityBackdrop, binding.qualityBottom, binding.qualityChapter,
        pager.coverBinding.qualityTextContainer,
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
            item.icon?.let { orig ->
                val d = DrawableCompat.wrap(orig.mutate())
                DrawableCompat.setTint(d, color)
                item.icon = d
            }
        }
    }

    private fun applyStatusBar(isQuality: Boolean) {
        // 新 UI 日间=浅背景→深色状态栏图标；夜间→浅色图标。老 UI 维持原样（toolBarTheme Dark → 浅色图标）
        val lightIcons = if (isQuality) !AppConfig.isNightTheme else false
        WindowInsetsControllerCompat(activity.window, activity.window.decorView).isAppearanceLightStatusBars = lightIcons
    }

    private fun setState(target: Boolean) {
        quality = target
        animator = null
        backdrop.clearEffect()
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
        applyPagerBottom(target)
        if (target) {
            refreshQualityGeometry()
        } else {
            restoreCoverLayout()
        }
        pager.setQualityMode(target, colors)
        applyTopBarColor(if (target) (colors?.onSurface ?: 0xFF191C20.toInt()) else -1)
        applyStatusBar(target)
        syncFromOld()
    }

    // ---------------- 几何：先算封面矩形，再做动画 ----------------

    private fun measureHeight(v: View, width: Int): Int {
        v.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return v.measuredHeight
    }

    /** 老 UI 底部（字幕标题 + 章节行 + 进度条 + 一行按钮）的高度。 */
    private fun measureOldBottomH(width: Int): Int =
        measureHeight(binding.tvSubTitle, width) +
            measureHeight(binding.tvChapterIndex, width) +
            measureHeight(binding.llPlayerProgress, width) +
            measureHeight(binding.llPlayMenu, width)

    /** 新 UI 底部（章节行 + 进度条 + 两行按钮）的高度。 */
    private fun measureNewBottomH(width: Int): Int {
        val chapter = if (binding.qualityChapter.text.isNullOrBlank()) 0 else measureHeight(binding.qualityChapter, width)
        return chapter + measureHeight(binding.qualityBottom, width)
    }

    /** 新底部比老底部高出多少（正数表示新 UI 占用的高度更多）。 */
    private fun measureBottomDelta(width: Int): Int =
        measureNewBottomH(width) - measureOldBottomH(width)

    /** 老 UI 的圆形几何：有字幕贴顶，无字幕在页内垂直居中。 */
    private fun oldGeom(pageOldH: Int, hasSub: Boolean): CoverGeom {
        val d = minOf(dp(260f), pageOldH)
        return if (hasSub) CoverGeom(d, 0) else CoverGeom(d, (pageOldH - d) / 2)
    }

    /**
     * 新 UI 的圆形几何 + 是否显示两行字幕：
     * 有字幕时圆形保持老 UI 的尺寸与位置；新字幕区 = 新页面高度 − 圆形直径（等于老歌词区 − 底部增高量）。
     * 字幕区不够则先隐藏字幕，再让圆形在新页面内居中（按老 UI 规则缩小）。
     */
    private fun qualityGeom(pageNewH: Int, pageOldH: Int, hasSub: Boolean): Pair<CoverGeom, Boolean> {
        if (hasSub) {
            val dOld = minOf(dp(260f), pageOldH)
            if (pageNewH - dOld >= dp(56f)) return CoverGeom(dOld, 0) to true
        }
        val d = minOf(dp(260f), pageNewH)
        return CoverGeom(d, (pageNewH - d) / 2) to false
    }

    /** 只改 player_pager 的底部约束：老 UI 对齐老标题，新 UI 对齐章节行/底部按钮容器。 */
    private fun applyPagerBottom(qualityMode: Boolean) {
        val pv = binding.playerPager
        val orig = origPagerLp ?: run {
            origPagerLp = pv.layoutParams
            pv.layoutParams
        }
        val target = when {
            !qualityMode -> R.id.tv_sub_title
            binding.qualityChapter.visibility == View.VISIBLE -> R.id.quality_chapter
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

    /** 新 UI 下把圆形封面锁到算出的几何（固定宽高与顶部偏移），不随字幕/按钮流式重排。 */
    private fun applyQualityCoverGeometry(g: CoverGeom) {
        if (appliedGeom == g) return
        val cover = pager.coverBinding.ivCover
        val src = origCoverLp as? ConstraintLayout.LayoutParams ?: return
        val lp = ConstraintLayout.LayoutParams(src)
        lp.width = dp(260f)
        lp.height = g.size
        lp.leftToLeft = ConstraintSet.PARENT_ID
        lp.rightToRight = ConstraintSet.PARENT_ID
        lp.topToTop = ConstraintSet.PARENT_ID
        lp.topMargin = g.top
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

    /** 按当前封面页高度与当前状态，重算并应用新 UI 的封面几何与字幕区可见性。 */
    private fun refreshQualityGeometry() {
        val root = coverPage ?: (pager.coverBinding.root as? ConstraintLayout) ?: return
        coverPage = root
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        if (!quality) {
            pager.coverBinding.qualityTextContainer.visibility = View.GONE
            return
        }
        val delta = measureBottomDelta(w)
        val newPageH = h
        val oldPageH = newPageH + delta
        val (g, showSub) = qualityGeom(newPageH, oldPageH, hasSubtitle)
        applyQualityCoverGeometry(g)
        if (showSubtitleApplied != showSub) {
            showSubtitleApplied = showSub
            pager.coverBinding.qualityTextContainer.visibility = if (showSub) View.VISIBLE else View.GONE
        }
    }

    private fun animateTo(target: Boolean) {
        animator?.cancel()
        val root = pager.coverBinding.root as? ConstraintLayout
        val cover = pager.coverBinding.ivCover
        val w = root?.width ?: 0
        val h = root?.height ?: 0
        if (root == null || w <= 0 || h <= 0) {
            setState(target)
            return
        }
        // 先把两边状态的封面几何都算出来，再切换状态，动画只在这两组矩形之间做
        val delta = measureBottomDelta(w)
        val oldPageH: Int
        val newPageH: Int
        if (quality) {
            newPageH = h
            oldPageH = h + delta
        } else {
            oldPageH = h
            newPageH = (h - delta).coerceAtLeast(1)
        }
        val gOld = oldGeom(oldPageH, hasSubtitle)
        val gNew = qualityGeom(newPageH, oldPageH, hasSubtitle).first
        val gFrom = if (quality) gNew else gOld
        val gTo = if (target) gNew else gOld
        val showSubNew = qualityGeom(newPageH, oldPageH, hasSubtitle).second
        setState(target)
        if (target) {
            // setState 时封面页高度还是旧值，这里直接落最终几何，动画以算好的目标矩形为基准
            appliedGeom = null
            applyQualityCoverGeometry(gNew)
            showSubtitleApplied = showSubNew
            pager.coverBinding.qualityTextContainer.visibility = if (showSubNew) View.VISIBLE else View.GONE
        }
        val dy0 = (gFrom.top + gFrom.size / 2f) - (gTo.top + gTo.size / 2f)
        val s0 = if (gTo.size > 0) gFrom.size.toFloat() / gTo.size else 1f
        if (target) {
            oldViews().forEach { it.visibility = View.VISIBLE; it.alpha = 1f }
            pager.coverBinding.lyricViewX.visibility = View.VISIBLE
            pager.coverBinding.lyricViewX.alpha = 1f
        } else {
            qualityViews().forEach { if (it !== pager.coverBinding.qualityTextContainer) { it.visibility = View.VISIBLE; it.alpha = 1f } }
        }
        cover.translationY = dy0
        cover.scaleX = s0
        cover.scaleY = s0
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                val inv = 1f - t
                cover.translationY = dy0 * inv
                cover.scaleX = 1f + (s0 - 1f) * inv
                cover.scaleY = cover.scaleX
                if (target) {
                    oldViews().forEach { it.alpha = inv }
                    pager.coverBinding.lyricViewX.alpha = inv
                    qualityViews().forEach { it.alpha = t }
                } else {
                    qualityViews().forEach { it.alpha = inv }
                    oldViews().forEach { it.alpha = t }
                    pager.coverBinding.lyricViewX.alpha = t
                }
                backdrop.setTransitionBlur(sin(PI * t).toFloat())
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    resetCoverMotion(cover)
                    backdrop.clearEffect()
                    setState(target)
                }
                override fun onAnimationCancel(animation: Animator) {
                    resetCoverMotion(cover)
                    backdrop.clearEffect()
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

    fun release() {
        seedJob?.cancel()
        animator?.cancel()
        backdrop.clearEffect()
    }
}
