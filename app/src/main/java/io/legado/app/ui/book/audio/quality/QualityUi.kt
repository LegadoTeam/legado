package io.legado.app.ui.book.audio.quality

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Rect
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
    private var lastCoverKey = -1
    private var hasSubtitle = false

    private val density get() = activity.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    fun init() {
        if (initialized) return
        initialized = true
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
        if (quality) {
            lastCoverKey = -1
            applyCoverConstraints(true)
        }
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
        lastCoverKey = -1
        applyCoverConstraints(target)
        pager.setQualityMode(target, colors)
        applyTopBarColor(if (target) (colors?.onSurface ?: 0xFF191C20.toInt()) else -1)
        applyStatusBar(target)
        syncFromOld()
    }

    private fun animateTo(target: Boolean) {
        animator?.cancel()
        val cover = pager.coverBinding.ivCover
        val oldRect = Rect(cover.left, cover.top, cover.right, cover.bottom)
        setState(target)
        binding.root.post {
            if (quality != target) return@post
            val newRect = Rect(cover.left, cover.top, cover.right, cover.bottom)
            if (newRect.width() <= 0 || newRect.height() <= 0) return@post
            val dx0 = oldRect.exactCenterX() - newRect.exactCenterX()
            val dy0 = oldRect.exactCenterY() - newRect.exactCenterY()
            val s0 = oldRect.width().toFloat() / newRect.width()
            if (target) {
                oldViews().forEach { it.visibility = View.VISIBLE; it.alpha = 1f }
                pager.coverBinding.lyricViewX.visibility = View.VISIBLE
                pager.coverBinding.lyricViewX.alpha = 1f
            } else {
                qualityViews().forEach { if (it !== pager.coverBinding.qualityTextContainer) { it.visibility = View.VISIBLE; it.alpha = 1f } }
            }
            cover.translationX = dx0
            cover.translationY = dy0
            cover.scaleX = s0
            cover.scaleY = s0
            val a = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
                addUpdateListener { va ->
                    val t = va.animatedValue as Float
                    val inv = 1f - t
                    cover.translationX = dx0 * inv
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
            if (quality) applyCoverConstraints(true)
        }
    }

    /** 新 UI 封面：优先显示圆形下方两行字幕；高度不足时先隐藏字幕，再让圆形按剩余高度收缩。状态不变时不重排，防重复布局。 */
    private fun applyCoverConstraints(qualityMode: Boolean) {
        val root = coverPage ?: (pager.coverBinding.root as? ConstraintLayout) ?: return
        coverPage = root
        val h = root.height
        val showTexts = qualityMode && hasSubtitle && (h <= 0 || h >= dp(372f))
        val key = when {
            !qualityMode -> 0
            showTexts -> 2
            else -> 1
        }
        if (key == lastCoverKey) return
        lastCoverKey = key
        pager.coverBinding.qualityTextContainer.visibility = if (showTexts) View.VISIBLE else View.GONE
        val set = ConstraintSet().apply { clone(root) }
        if (!qualityMode) {
            set.connect(R.id.iv_cover, ConstraintSet.BOTTOM, R.id.lyricViewX, ConstraintSet.TOP, 0)
        } else if (showTexts) {
            set.connect(R.id.iv_cover, ConstraintSet.BOTTOM, R.id.quality_text_container, ConstraintSet.TOP, 0)
        } else {
            set.connect(R.id.iv_cover, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, 0)
        }
        set.applyTo(root)
    }

    fun release() {
        seedJob?.cancel()
        animator?.cancel()
        backdrop.clearEffect()
    }
}
