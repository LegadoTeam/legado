package io.legado.app.ui.book.audio.quality

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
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
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import android.view.MenuItem
import androidx.lifecycle.lifecycleScope
import androidx.core.view.ViewCompat
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.constant.Theme
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.theme.getToolbarTextColor
import io.legado.app.ui.book.audio.AudioSubtitlePager
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.applyTint
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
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
    /** 进度提供器：返回 (当前进度, 上限)，由各 Activity 按服务真实状态提供；切换皮肤时据此对齐两条，不做后台常驻同步。 */
    var progressProvider: (() -> Pair<Int, Int>)? = null
    /** 切换皮肤对齐两条进度后一次性回调，Activity 据此回填左侧时间/百分比文本（不建监听、不后台常驻）。 */
    var onProgressRestored: (() -> Unit)? = null
    /** 回封面页后刷新定时气泡显隐（Activity 侧按定时状态重跑 upTimerText）。 */
    var onTimerRefresh: (() -> Unit)? = null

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
    private var subtitleTextAnimator: ValueAnimator? = null
    private var lastSubCur: String? = null
    private var lastSubNext: String? = null
    /** 当前播放模式图标资源 id；随机模式不加粗，其余三种轻微加粗。 */
    var playModeResId: Int = 0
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
    private var timerHiddenByList = false
    /** 气泡是否被完整字幕页临时隐藏（Activity 刷新定时气泡时据此压制）。 */
    val isTimerHiddenByList: Boolean get() = timerHiddenByList
    private var cachedOldBottomH = -1
    private var origCoverLp: ViewGroup.LayoutParams? = null
    private var origPagerLp: ViewGroup.LayoutParams? = null
    private var origSubTitleLp: ViewGroup.LayoutParams? = null
    private var origSubParent: ViewGroup? = null
    private var origSubIndex: Int = -1
    private var origTitleTextColor: Int = -1
    private var origSubTitleTextColor: Int = -1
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
    private var landscapeSplit = false
    /** 紧凑一行：横屏或封面字幕全藏时，七个按钮单排；false 为竖屏两行。 */
    private var compactControls = false
    /** 几何重排重入保护：布局回调/动画回调并发进入时直接跳过，避免同步递归栈溢出。 */
    private var geometryBusy = false
    /** 定时气泡实测高度（px）；为 0 表示气泡未占位。 */
    private var timerBarH = 0
    private val timerTopMargin get() = dp(10f)
    /** 气泡外缘与圆形外圈的纵向最小间距（px）；气泡居左、圆居中，横向已错开，纵向只留 6dp。 */
    private val timerGap get() = dp(6f)

    /** 封面圆最大/最小直径（px）。 */
    private val maxCoverD get() = dp(260f)
    private val minCoverD get() = dp(120f)
    /** g1 顶边↔圆、g2 圆↔字幕、g3 字幕↔章名 的最小间隙（px），富余三段联动均分。 */
    private val minGap get() = dp(16f)

    private data class CoverGeom(
        val size: Int,
        val top: Int,
        val gapTop: Int = 0,        // g1 顶边↔圆
        val gapCoverSub: Int = 0,   // g2 圆↔字幕
        val gapSubChapter: Int = 0, // g3 字幕↔章名
    )

    private val density get() = activity.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    /** 第二排小图标：统一有效图形尺寸（dp）与容器边长（dp）。 */
    private val iconTargetDp = 15f
    private val iconBoxDp = 36f

    /**
     * 按矢量真实有效包围盒归一化：超采样渲染 → 扫描非透明像素的 tight 矩形 → 裁掉透明边 →
     * 等比缩放到 [targetDp] → 按图形自身中心居中到 [boxDp] 方形透明位图。
     * 只作用于新 UI 的临时位图，退出新 UI 时由 capture 快照还原原始矢量。
     */
    private fun normalizeIcon(src: Drawable?, targetDp: Float, boxDp: Float, bold: Boolean = false): Drawable? {
        if (src == null) return null
        val boxPx = dp(boxDp)
        val iw = src.intrinsicWidth.coerceAtLeast(1)
        val ih = src.intrinsicHeight.coerceAtLeast(1)
        val ss = 4
        val bw = iw * ss
        val bh = ih * ss
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        src.setBounds(0, 0, bw, bh)
        src.draw(canvas)
        var pixels = IntArray(bw * bh)
        bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        // 轻微加粗：超采样位图上做一轮 8 邻域膨胀（1px ≈ 视觉 0.25px），线条向外略扩
        if (bold) pixels = dilate(pixels, bw, bh)
        bmp.setPixels(pixels, 0, bw, 0, 0, bw, bh)
        var l = bw; var t = bh; var r = -1; var b = -1
        for (y in 0 until bh) {
            val row = y * bw
            for (x in 0 until bw) {
                if ((pixels[row + x] ushr 24) > 10) {
                    if (x < l) l = x
                    if (x > r) r = x
                    if (y < t) t = y
                    if (y > b) b = y
                }
            }
        }
        if (r < 0) return src // 全透明兜底：返回原图
        val tw = r - l + 1
        val th = b - t + 1
        val tight = Bitmap.createBitmap(bmp, l, t, tw, th)
        val targetPx = targetDp * density
        val scale = targetPx / maxOf(tw, th)
        val nw = (tw * scale).toInt().coerceAtLeast(1)
        val nh = (th * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(tight, nw, nh, true)
        val out = Bitmap.createBitmap(boxPx, boxPx, Bitmap.Config.ARGB_8888)
        val oc = Canvas(out)
        oc.drawBitmap(scaled, (boxPx - nw) / 2f, (boxPx - nh) / 2f, null)
        return BitmapDrawable(activity.resources, out)
    }

    /** 8 邻域形态学膨胀：邻接任一不透明像素的透明像素补成不透明，仅用于播放模式图标轻微加粗。 */
    private fun dilate(src: IntArray, w: Int, h: Int): IntArray {
        val out = src.copyOf()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                if ((src[idx] ushr 24) > 10) continue
                var hit = false
                outer@ for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dy == 0 && dx == 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until w && ny in 0 until h &&
                            (src[ny * w + nx] ushr 24) > 10
                        ) {
                            hit = true
                            break@outer
                        }
                    }
                }
                if (hit) out[idx] = 0xFF000000.toInt()
            }
        }
        return out
    }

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
        origTitleTextColor = toolbarTextColor(tb.title, 0)
        origSubTitleTextColor = toolbarTextColor(tb.subtitle, 1)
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
            // 完整字幕页不显示定时气泡；切回封面页后按定时状态刷新恢复（仅新皮肤）
            if (quality) {
                if (showingList) {
                    timerHiddenByList = true
                    binding.tvTimer.visibility = View.GONE
                } else {
                    timerHiddenByList = false
                    onTimerRefresh?.invoke()
                }
            }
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
        // 行高取 M3 角色行高比：bodyLarge 24/16=1.5、bodyMedium 20/14≈1.429（行高比按 M3 角色，不除以自身字号）
        cb.qualitySubCurrent.setLineSpacing(0f, 24f / 16f)
        cb.qualitySubNext.setLineSpacing(0f, 20f / 14f)
    }

    private fun withAlpha(argb: Int, alpha: Float): Int =
        (argb and 0x00FFFFFF) or (((alpha * 255).toInt().coerceIn(0, 255)) shl 24)

    /** 顶/底部控件区遮罩：压在字幕列表背后，控件显示时挡住滑入控件区的字幕；随控件动画同步淡出。 */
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
        // 多段梯度：靠屏幕边缘最深，靠近字幕一侧渐隐到透明，过渡更柔和（MD3 式渐进遮罩）
        val veilColors = listOf(0.92f, 0.45f, 0.10f, 0f).map { withAlpha(s, it) }.toIntArray()
        topVeil?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            veilColors,
        )
        bottomVeil?.background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            veilColors,
        )
    }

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

    /** 播放模式切换后，新 UI 下把新模式矢量重新归一化；老 UI 由 Activity 直接 setImageResource。 */
    fun refreshPlayModeIcon(resId: Int) {
        if (!quality) return
        playModeResId = resId
        val src = ContextCompat.getDrawable(activity, resId)
        (binding.ivPlayMode as ImageView).setImageDrawable(
            normalizeIcon(src, iconTargetDp * 0.95f, iconBoxDp, resId != R.drawable.ic_play_mode_random)
        )
    }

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
        val pill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(c.surfaceContainer)
            // 全圆头胶囊：给一个大于半高的固定半径，Canvas 绘制时自动收敛为高度一半。
            // 不用 post 取 height/2：进入新 UI 时气泡常为 GONE，post 时高度为 0 会退回直角。
            cornerRadius = dp(24f).toFloat()
        }
        binding.tvTimer.background = pill
        binding.tvTimer.setTextColor(c.onSurface)
        binding.tvTimer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        binding.tvTimer.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        binding.tvTimer.compoundDrawableTintList = ColorStateList.valueOf(c.onSurface)
        binding.tvTimer.compoundDrawablePadding = dp(4f)
        binding.tvTimer.gravity = Gravity.CENTER_VERTICAL
        binding.tvTimer.compoundDrawablesRelative.getOrNull(0)?.setBounds(0, 0, dp(14f), dp(14f))
        val p = dp(8f)
        binding.tvTimer.setPadding(p, dp(3f), p, dp(3f))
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

    /**
     * 按紧凑状态把七个按钮归位：
     * 紧凑态（横屏 / 封面字幕全藏）单排进 quality_row_compact，顺序 定时·倍速·上一章·播放·下一章·模式·目录；
     * 两行态回到 row1（上一章/播放/下一章）+ row2（定时/倍速/模式/目录）。
     * 按钮固定 36/48dp 正方形，弹簧 spacer 只占间隙，按钮本身不吃权重。
     */
    private fun layoutControls() {
        val compact = compactControls
        val row1 = binding.qualityRow1
        val row2 = binding.qualityRow2
        val compactRow = binding.qualityRowCompact
        if (compact) {
            row1.visibility = View.GONE
            row2.visibility = View.GONE
            compactRow.visibility = View.VISIBLE
            compactRow.removeAllViews()
            // 紧凑一行：小按钮 42dp、播放键 54dp；按钮组居中，相邻用固定小间距（不再用弹簧把按钮顶到两端）
            val smallLp = LinearLayout.LayoutParams(dp(42f), dp(42f))
            val playLp = LinearLayout.LayoutParams(dp(54f), dp(54f))
            val gapLp = LinearLayout.LayoutParams(dp(10f), dp(1f))
            val order = listOf(
                binding.ivTimer, binding.tvSpeed, binding.ivSkipPrevious,
                binding.qualityPlay, binding.ivSkipNext, binding.ivPlayMode, binding.ivChapter,
            )
            order.forEachIndexed { i, v ->
                if (i > 0) compactRow.addView(View(activity), gapLp)
                val lp = if (v === binding.qualityPlay) playLp else smallLp
                if (v === binding.qualityPlay) {
                    reparent(v, compactRow, LinearLayout.LayoutParams(lp))
                } else {
                    moveTo(v, compactRow, LinearLayout.LayoutParams(lp))
                }
            }
        } else {
            compactRow.visibility = View.GONE
            row1.visibility = View.VISIBLE
            row2.visibility = View.VISIBLE
            val bigLp = LinearLayout.LayoutParams(dp(48f), dp(48f)).apply {
                setMargins(dp(24f), 0, dp(24f), 0)
                gravity = Gravity.CENTER
            }
            // row1 顺序：上一章 / 播放 / 下一章；播放键为新 UI 自建视图，不走老快照
            reparent(binding.qualityPlay, row1, LinearLayout.LayoutParams(dp(72f), dp(72f)))
            moveTo(binding.ivSkipPrevious, row1, bigLp, 0)
            moveTo(binding.ivSkipNext, row1, LinearLayout.LayoutParams(bigLp))
            val btnLp = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply {
                setMargins(dp(14f), 0, dp(14f), 0)
            }
            listOf(binding.ivTimer, binding.tvSpeed, binding.ivPlayMode, binding.ivChapter).forEach {
                moveTo(it, row2, LinearLayout.LayoutParams(btnLp))
            }
            // 老按钮已离开紧凑行，清掉残留弹簧占位
            compactRow.removeAllViews()
        }
    }

    /** 仅改父容器，不走老 UI 快照还原；用于新 UI 自建控件组在通栏底部与横屏左栏之间搬运。 */
    private fun reparent(v: View, target: ViewGroup, lp: ViewGroup.LayoutParams) {
        (v.parent as? ViewGroup)?.removeView(v)
        target.addView(v, lp)
    }

    /** 横屏把控件组（章节名/进度条/时间/按钮行）搬进左半竖列；退出横屏搬回通栏 qualityBottom 与原位。 */
    private fun layoutLandscapeControls(intoLeft: Boolean) {
        val split = binding.root.findViewById<ViewGroup>(R.id.quality_land_split) ?: return
        val left = split.findViewById<LinearLayout>(R.id.quality_land_left)
        val bottom = binding.qualityBottom
        val matchLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        if (intoLeft && left != null) {
            // 章节名搬进左栏最顶，压在进度条上方；记录原父/原序便于退出还原
            val sub = binding.tvSubTitle
            (sub.parent as? ViewGroup)?.let { p ->
                origSubParent = p
                origSubIndex = p.indexOfChild(sub)
            }
            val subLp = LinearLayout.LayoutParams(matchLp)
            (sub.parent as? ViewGroup)?.removeView(sub)
            left.addView(sub, 0, subLp)
            sub.gravity = Gravity.START
            sub.setPadding(dp(16f), dp(4f), dp(16f), dp(6f))
            reparent(binding.qualityProgress, left, matchLp)
            reparent(binding.qualityTimeRow, left, LinearLayout.LayoutParams(matchLp))
            reparent(binding.qualityRowCompact, left, LinearLayout.LayoutParams(matchLp))
            // 横屏控件组在左栏底部：导航栏 inset 跟随左栏，避免三键导航遮住底部按钮
            left.applyNavigationBarPadding()
        } else {
            // 章节名先还原回原父原序，再恢复约束布局参数与居中样式
            val sub = binding.tvSubTitle
            val p = origSubParent
            if (p != null) {
                (sub.parent as? ViewGroup)?.removeView(sub)
                p.addView(sub, origSubIndex.coerceAtMost(p.childCount))
                origSubTitleLp?.let { sub.layoutParams = it }
            }
            sub.gravity = Gravity.CENTER
            sub.setPadding(dp(24f), dp(4f), dp(24f), dp(6f))
            origSubParent = null
            origSubIndex = -1
            reparent(binding.qualityProgress, bottom, LinearLayout.LayoutParams(matchLp))
            reparent(binding.qualityTimeRow, bottom, LinearLayout.LayoutParams(matchLp))
            reparent(binding.qualityRowCompact, bottom, LinearLayout.LayoutParams(matchLp))
            // 退出横屏：清掉左栏上的导航栏 inset 监听与残留底部 padding，避免竖屏复用
            left?.let {
                ViewCompat.setOnApplyWindowInsetsListener(it, null)
                it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, 0)
            }
        }
    }

    /** 原位复用老按钮与老时间文本，仅改位置与样式；不新建副本。 */
    private fun enterQuality() {
        val c = colors
        val vColor = c?.onSurfaceVariant ?: 0xFF43474E.toInt()
        val timeRow = binding.qualityTimeRow

        // 时间/百分比直接复用老 TextView（解决拖动时不更新的问题）；
        // 左侧当前时间/百分比占满剩余宽度并贴左，右侧总时长/100% 自然宽度被挤到最右
        val leftLp = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ).apply { gravity = Gravity.START }
        val rightLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        moveTo(binding.tvDurTime, timeRow, leftLp)
        moveTo(binding.tvAllTime, timeRow, rightLp)
        // 在 capture 之后才改字号，保证切回老 UI 还原原字号
        listOf(binding.tvDurTime, binding.tvAllTime).forEach {
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            it.includeFontPadding = false
            it.setTextColor(vColor)
        }

        layoutControls()
        // 第二排四个小图标按真实有效包围盒归一化：统一有效尺寸、按图形自身中心居中；
        // 上一首/下一首属第一行大按钮，不在此列。
        val timerSrc = ContextCompat.getDrawable(activity, R.drawable.ic_timer_black_24dp)
        val chapterSrc = ContextCompat.getDrawable(activity, R.drawable.ic_chapter_list)
        val speedSrc = ContextCompat.getDrawable(activity, R.drawable.ic_md3_speed)
        (binding.ivTimer as ImageView).apply {
            background = borderless()
            setPadding(0, 0, 0, 0)
            setImageDrawable(normalizeIcon(timerSrc, iconTargetDp, iconBoxDp))
        }
        (binding.ivChapter as ImageView).apply {
            background = borderless()
            setPadding(0, 0, 0, 0)
            // 目录图标在统一尺寸基础上再缩到 ×0.8，居中框不变
            setImageDrawable(normalizeIcon(chapterSrc, iconTargetDp * 0.8f, iconBoxDp))
        }
        (binding.ivPlayMode as ImageView).apply {
            background = borderless()
            setPadding(0, 0, 0, 0)
            // 循环模式图标在统一尺寸基础上再缩到 ×0.95，居中框不变；随机不加粗，其余三种轻微加粗
            val modeSrc = ContextCompat.getDrawable(activity, playModeResId)
            setImageDrawable(
                normalizeIcon(modeSrc, iconTargetDp * 0.95f, iconBoxDp, playModeResId != R.drawable.ic_play_mode_random)
            )
        }
        binding.tvSpeed.apply {
            text = ""
            background = normalizeIcon(speedSrc, iconTargetDp, iconBoxDp)
            backgroundTintList = ColorStateList.valueOf(vColor)
            setPadding(0, 0, 0, 0)
            stateListAnimator = null
        }
        // 第一行：MD3 SkipPrevious / SkipNext（上一章 / 下一章）
        listOf(binding.ivSkipPrevious, binding.ivSkipNext).forEach { v ->
            val pad = dp(8f)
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
        placeTimerInCover()
    }

    /** 新皮肤：定时气泡进封面页顶部（靠左、距顶 10dp），随封面页一起滑动；pager 顶部改贴标题栏。退出时按保存快照还原父容器与约束。 */
    private fun placeTimerInCover() {
        val coverRoot = pager.coverBinding.root as? ConstraintLayout ?: return
        val timerLp = ConstraintLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topToTop = ConstraintSet.PARENT_ID
            topMargin = timerTopMargin
            startToStart = ConstraintSet.PARENT_ID
            marginStart = dp(16f)
            endToEnd = ConstraintSet.PARENT_ID
            marginEnd = dp(16f)
            horizontalBias = 0f
        }
        moveTo(binding.tvTimer, coverRoot, timerLp)
        // pager 原顶部约束挂在气泡上；气泡搬进封面页后，pager 顶部改贴标题栏【下沿】（不是顶部），避免上穿压住标题栏
        val pv = binding.playerPager
        (pv.layoutParams as? ConstraintLayout.LayoutParams)?.let { src ->
            val lp = ConstraintLayout.LayoutParams(src)
            lp.topToTop = ConstraintLayout.LayoutParams.UNSET
            lp.topToBottom = R.id.title_bar
            lp.topMargin = 0
            pv.layoutParams = lp
        }
        refreshTimerBar()
    }

    /** 按气泡当前可见性与文本实测高度；不可见时占位清零，供几何避让计算。 */
    private fun refreshTimerBar() {
        val t = binding.tvTimer
        if (t.visibility != View.VISIBLE) {
            timerBarH = 0
            return
        }
        // 宽度按 pager 宽减左右 16dp margin 固定测量，避免换行次数随测量规格浮动
        val w = (rootWidth() - dp(32f)).coerceAtLeast(dp(48f))
        t.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        timerBarH = t.measuredHeight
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
        // 还原 tv_sub_title 老样式（文本由 Activity 的章节事件继续驱动）；
        // 老 UI 该章节名行常驻可见，新 UI 下曾被按章节空/字幕列表页隐藏，退出时一并还原可见性，避免回老 UI 后章节名缺失。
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
            visibility = View.VISIBLE
        }
        restoreTimerStyle()
        restoreTopBarColor()
        // 兜底：退出新 UI 时若章节名还留在横屏左栏，先搬回原父原序，避免老 UI 章节名缺失
        val sub = binding.tvSubTitle
        origSubParent?.let { p ->
            if (sub.parent !== p) {
                (sub.parent as? ViewGroup)?.removeView(sub)
                p.addView(sub, origSubIndex.coerceAtMost(p.childCount))
            }
        }
        origSubParent = null
        origSubIndex = -1
        restoreSubTitleLayout()
        timerBarH = 0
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
        // 章节大小尚未回灌时老进度条 max=0，此时不覆盖新条，避免新条被清零成 0%
        if (oldMax <= 0) return
        if (binding.qualityProgress.max != oldMax) binding.qualityProgress.max = oldMax
        binding.qualityProgress.progress = binding.playerProgress.progress
        binding.qualityProgress.bufferProgress = binding.playerProgress.secondaryProgress
    }

    /** 切换皮肤瞬间：以服务真实进度同时对齐新老两条，避免各自残留旧值；不后台常驻。 */
    fun syncBothToService() {
        val provider = progressProvider ?: return
        val (svcProgress, svcMax) = provider()
        if (svcMax <= 0) return
        val p = svcProgress.coerceIn(0, svcMax)
        binding.playerProgress.max = svcMax
        binding.qualityProgress.max = svcMax
        binding.playerProgress.progress = p
        binding.qualityProgress.progress = p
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
        // 横屏分栏时章节名已搬进左栏 LinearLayout，约束布局参数交由搬运逻辑管理，这里跳过避免覆盖
        if (landscapeSplit) return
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
        val textChanged = cur != lastSubCur || next != lastSubNext
        if (quality && !animating && !changed && newHasSub && textChanged) {
            // 逐行推进：整段字幕块按 MD3 AnimatedContent 交叉淡入 + 上下 1/3 位移切换
            animateSubtitleTextChange(cur, next)
        } else {
            cb.qualitySubCurrent.text = cur.orEmpty()
            cb.qualitySubNext.text = next.orEmpty()
        }
        lastSubCur = cur
        lastSubNext = next
        if (quality && !animating) {
            if (changed) animateCoverForSubtitleChange() else {
                refreshQualityGeometry()
                syncOrientation()
            }
        }
    }

    /** MD3 封面字幕段切换：旧块淡出上移、新块淡入下移，400ms FastOutSlowIn，位移为块高 1/3。 */
    private fun animateSubtitleTextChange(cur: String?, next: String?) {
        val cb = pager.coverBinding
        val container = cb.qualityTextContainer
        val h = container.height
        if (h <= 0) {
            cb.qualitySubCurrent.text = cur.orEmpty()
            cb.qualitySubNext.text = next.orEmpty()
            return
        }
        subtitleTextAnimator?.cancel()
        val slide = h / 3f
        subtitleTextAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400L
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            var swapped = false
            addUpdateListener {
                val t = it.animatedValue as Float
                if (t < 0.5f) {
                    val p = t / 0.5f
                    container.alpha = 1f - p
                    container.translationY = -slide * p
                } else {
                    if (!swapped) {
                        swapped = true
                        cb.qualitySubCurrent.text = cur.orEmpty()
                        cb.qualitySubNext.text = next.orEmpty()
                    }
                    val p = (t - 0.5f) / 0.5f
                    container.alpha = p
                    container.translationY = slide * (1f - p)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = resetSubtitleMotion(container, cur, next)
                override fun onAnimationCancel(animation: Animator) = resetSubtitleMotion(container, cur, next)
            })
            start()
        }
    }

    private fun resetSubtitleMotion(container: View, cur: String?, next: String?) {
        container.alpha = 1f
        container.translationY = 0f
        // 动画被打断/取消时兜底落地最终文本，避免新一轮同文本不再触发导致字幕停在旧值
        val cb = pager.coverBinding
        cb.qualitySubCurrent.text = cur.orEmpty()
        cb.qualitySubNext.text = next.orEmpty()
    }

    /** 章节间「有字幕 ↔ 无字幕」切换时，圆形按开关同样的 320ms 曲线平滑移动。 */
    private fun animateCoverForSubtitleChange() {
        val root = coverPage ?: return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        val delta = measureBottomDelta(w)
        val newPageH = availableCoverH(h)
        val oldPageH = newPageH + delta
        val (gFrom, _) = qualityGeom(newPageH, oldPageH, !hasSubtitle)
        var (gTo, planTo) = qualityGeom(newPageH, oldPageH, hasSubtitle)
        // 字幕显隐切换可能横跨紧凑/两行态；控件组高度变了，重排后按新高度重算目标几何
        // 竖屏一律两行；紧凑一行仅横屏分栏时启用。无字幕/字幕藏完不再强制压成一行。
        val newCompact = landscapeSplit
        if (newCompact != compactControls) {
            compactControls = newCompact
            layoutControls()
            val delta2 = measureBottomDelta(w)
            val nph2 = availableCoverH(h)
            val oph2 = nph2 + delta2
            gTo = qualityGeom(nph2, oph2, hasSubtitle).first
        }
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
        binding.titleBar.setSubTitleTextColor(color)
        val tb = binding.titleBar.toolbar
        // 首帧若导航/溢出图标尚未装配，先补一次原始副本，避免还原时把图标置空
        if (origNavIcon == null) {
            origNavIcon = tb.navigationIcon?.constantState?.newDrawable()
        }
        if (origOverflowIcon == null) {
            origOverflowIcon = tb.overflowIcon?.constantState?.newDrawable()
        }
        // 替换实例：在原始副本上 wrap+setTint 后塞回，避免原地 mutate 被恒定状态/主题重置回原色
        origNavIcon?.let { src ->
            val d = DrawableCompat.wrap(src.constantState?.newDrawable() ?: src.mutate())
            DrawableCompat.setTint(d, color)
            tb.navigationIcon = d
        }
        origOverflowIcon?.let { src ->
            val d = DrawableCompat.wrap(src.constantState?.newDrawable() ?: src.mutate())
            DrawableCompat.setTint(d, color)
            tb.overflowIcon = d
        }
        val menu = tb.menu
        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            if (!origMenuItemIcons.containsKey(item)) {
                origMenuItemIcons[item] = item.icon?.constantState?.newDrawable()
            }
            origMenuItemIcons[item]?.let { src ->
                val d = DrawableCompat.wrap(src.constantState?.newDrawable() ?: src.mutate())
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

    /**
     * 取顶栏标题/副标题原始色。书名常晚于 init 加载回来，按文本匹配会落空，
     * 故文本为空时按 TextView 位置兜底（0=标题，1=副标题），避免退出新皮肤时原始色丢成 -1 不还原。
     */
    private fun toolbarTextColor(expected: CharSequence?, index: Int): Int {
        val tb = binding.titleBar.toolbar
        val tvs = (0 until tb.childCount).mapNotNull { tb.getChildAt(it) as? TextView }
        expected?.takeIf { it.isNotEmpty() }?.let { e ->
            tvs.firstOrNull { it.text?.toString() == e.toString() }?.let { return it.currentTextColor }
        }
        return tvs.getOrNull(index)?.currentTextColor ?: -1
    }

    private fun restoreTopBarColor() {
        // 标题/副标题不写死晚到书名时抓到的兜底原色：书名由 observe 异步回填，init 抓取时往往还是空串，
        // 兜底色会失真；这里直接按主题前景重算，与 TitleBar.applyForegroundColor 同一取色口径，绕过其透明前置位早退。
        val themeText = activity.getToolbarTextColor(binding.titleBar.usesTransparentForeground)
        binding.titleBar.setTitleTextColor(themeText)
        binding.titleBar.setSubTitleTextColor(themeText)
        val tb = binding.titleBar.toolbar
        // 塞回进入前保存的未染色副本，去掉新 UI 阶段包的 tint 实例
        origNavIcon?.let { tb.navigationIcon = it }
        origOverflowIcon?.let { tb.overflowIcon = it }
        origMenuItemIcons.forEach { (item, icon) -> icon?.let { item.icon = it } }
        origMenuItemIcons.clear()
        // 重放系统主题着色：标题/副标题/导航/溢出按主题前景重算，菜单图标按 toolBarTheme 重染，
        // 避免退出新 UI 后标题与“更多”等菜单图标停留在 onSurface 色、不恢复老主题色。
        binding.titleBar.applyForegroundColor()
        binding.titleBar.menu.applyTint(
            activity, Theme.Dark, transparentBar = binding.titleBar.usesTransparentForeground
        )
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
            layoutLandscapeControls(false)
            pager.setLandscapeSplit(false)
            landscapeSplit = false
            binding.playerPager.visibility = View.VISIBLE
            binding.root.findViewById<View>(R.id.quality_land_split)?.visibility = View.GONE
            restoreCoverLayout()
            timerHiddenByList = false
        }
        pager.setQualityMode(target, colors)
        if (target) colors?.let { refreshTopBarColor() } else restoreTopBarColor()
        // 动画期间由 updateListener 按背景亮度过半切换，避免起始帧闪一下
        if (!animating) applyStatusBar(target)
        if (!animating) backdrop.settle(target)
        syncFromOld()
        // 切换瞬间以服务真实进度同时对齐新老两条，避免各自残留旧值
        syncBothToService()
        // 两条对齐后一次性回填左侧时间/百分比文本，避免切换后停在初始 0%/0:00
        onProgressRestored?.invoke()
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

    /** 字幕展示计划：从最下面一行逐行隐藏，至少 2 行，不足则全部隐藏。 */
    private data class SubtitlePlan(val currentLines: Int, val nextLines: Int) {
        val show: Boolean get() = currentLines + nextLines >= 2
    }

    /** 字幕块高（px）：行高对齐 MD3——当前段 24dp/行、下一段 22dp/行，两段间隔 8dp。 */
    private fun subtitleHeight(plan: SubtitlePlan): Int {
        if (!plan.show) return 0
        var h = plan.currentLines * dp(24f)
        if (plan.nextLines > 0) h += dp(8f) + plan.nextLines * dp(22f)
        return h
    }

    /** 气泡避让的圆顶下限（px）：气泡距顶 margin + 气泡高 + 气泡↔圆 6dp；无气泡为 0。 */
    private fun timerNeeded(): Int =
        if (timerBarH > 0) timerTopMargin + timerBarH + timerGap else 0

    /** 封面分配区高度（气泡在 g1 段内占位，不预先刨出分配区）。 */
    private fun availableCoverH(h: Int): Int = h.coerceAtLeast(minCoverD)

    /**
     * 纯函数几何：圆优先保最大 260dp，字幕逐档试探（3+3→…→2+0），
     * g1/g2/g3 三间隙在 ≥16dp 前提下联动均分；藏完字幕仍不足才缩圆（最小 120dp）。
     * g1 为顶边↔圆顶；气泡插在 g1 段内，气泡底↔圆顶不足 6dp 时把圆顶补足到避让下限。
     * 同一台手机、同一状态下输入确定，圆直径与位置唯一确定。
     */
    private fun qualityGeom(pageNewH: Int, pageOldH: Int, hasSub: Boolean): Pair<CoverGeom, SubtitlePlan> {
        val A = pageNewH.coerceAtLeast(minCoverD)
        val needed = timerNeeded()
        if (hasSub) {
            for (plan in SUBTITLE_PLANS) {
                val s = subtitleHeight(plan)
                if (maxCoverD + s + 3 * minGap <= A) {
                    val d = maxCoverD
                    val free = A - d - s - 3 * minGap
                    val extra = free / 3
                    val rem = free - extra * 3
                    val g1 = minGap + extra + rem
                    val g2 = minGap + extra
                    val g3 = minGap + extra
                    val top = maxOf(g1, needed)
                    return CoverGeom(d, top, g1, g2, g3) to plan
                }
            }
            // 字幕全藏完：圆在分配区内居中，再按气泡避让下限补足
            val d = maxCoverD.coerceIn(minCoverD, A)
            val top = maxOf((A - d) / 2, needed)
            return CoverGeom(d, top) to SubtitlePlan(0, 0)
        }
        // 无字幕：在当前新页分配区高 A 内排布——优先取最大 260dp；放得下且上下有空隙则垂直居中，
        // A<260 放不下才缩到 A 撑满（富余 0 自然贴边），A≤120 取最小下限；气泡避让下限照常叠加。
        val d = maxCoverD.coerceIn(minCoverD, A)
        val top = maxOf((A - d) / 2, needed)
        return CoverGeom(d, top) to SubtitlePlan(0, 0)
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
        // 字幕块按 g2/g3 间隙锚定：圆底↔字幕 g2、字幕↔章名 g3
        val container = pager.coverBinding.qualityTextContainer
        (container.layoutParams as? ConstraintLayout.LayoutParams)?.let { clp ->
            clp.topMargin = g.gapCoverSub
            clp.bottomMargin = g.gapSubChapter
            container.layoutParams = clp
        }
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
        if (animating || !quality || geometryBusy) return
        val root = coverPage ?: (pager.coverBinding.root as? ConstraintLayout) ?: return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        geometryBusy = true
        try {
            refreshTimerBar()
            var delta = measureBottomDelta(w)
            var newPageH = availableCoverH(h)
            var oldPageH = newPageH + delta
            var (g, plan) = qualityGeom(newPageH, oldPageH, hasSubtitle)
            // 紧凑态：仅横屏分栏；竖屏两行。无字幕/字幕藏完不再强制压成一行。
            val newCompact = landscapeSplit
            if (newCompact != compactControls) {
                compactControls = newCompact
                layoutControls()
                delta = measureBottomDelta(w)
                newPageH = availableCoverH(h)
                oldPageH = newPageH + delta
                val re = qualityGeom(newPageH, oldPageH, hasSubtitle)
                g = re.first
                plan = re.second
            }
            applyQualityCoverGeometry(g)
            applySubtitlePlan(plan)
            if (landscapeSplit) applyLandscapeCoverGeometry()
        } finally {
            geometryBusy = false
        }
    }

    /** 气泡显隐/文本变化后由 Activity 回调：重测气泡高并重排；关闭气泡时纯函数几何自动回原位。 */
    fun onTimerAppearanceChanged() {
        refreshQualityGeometry()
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
            newPageHBefore = availableCoverH(h)
            oldPageHBefore = h + deltaBefore
        } else {
            oldPageHBefore = h
            newPageHBefore = (h - deltaBefore).coerceAtLeast(1)
        }
        val gFromRaw = if (quality) {
            qualityGeom(newPageHBefore, oldPageHBefore, hasSubtitle).first
        } else {
            oldGeom(oldPageHBefore, hasSubtitle)
        }
        // 起点圆心以封面真实布局位置为准校准：切换前封面仍挂在旧状态 LayoutParams 上，
        // 用真实 top/直径兜底公式口径，避免首帧按假想位置偏移再被动画拉回，造成先跳一下。
        val gFrom = if (cover.height > 0) {
            gFromRaw.copy(top = cover.top, size = cover.height)
        } else gFromRaw

        animating = true
        setState(target)
        // 终点几何在 setState 之后按新样式与新按钮位置重算，避免动画结束跳变
        val hAfter = root.height
        val deltaAfter = measureBottomDelta(w)
        val newPageH: Int
        val oldPageH: Int
        if (target) {
            newPageH = availableCoverH(hAfter)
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
            // 不在布局回调内同步改 LP，post 到下一帧再重算几何，切断 layout→回调→改 LP→再 layout 的重入链
            if (quality) root.post { if (quality) refreshQualityGeometry() }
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
            // 横屏恒紧凑一行，控件组搬进左半竖列底部
            compactControls = true
            layoutControls()
            layoutLandscapeControls(true)
            binding.playerPager.visibility = View.GONE
            split.visibility = View.VISIBLE
            // 可见性复位用 post 兜底：再次进横屏时 split 可能已 laid out，doOnLayout 不再回调，
            // 只挂在 doOnLayout 里会让封面 root 一直卡在 INVISIBLE 而消失。
            pager.coverBinding.root.post {
                if (landscapeSplit) pager.coverBinding.root.visibility = View.VISIBLE
            }
            split.doOnLayout {
                if (!landscapeSplit) return@doOnLayout
                applyLandscapeCoverGeometry()
                pager.coverBinding.root.visibility = View.VISIBLE
                pager.coverBinding.ivCover.doOnLayout {
                    if (!landscapeSplit) return@doOnLayout
                    animateCoverFromRect(from)
                }
            }
        } else if (land && split != null && landscapeSplit) {
            applyLandscapeCoverGeometry()
        } else if (landscapeSplit) {
            val from = coverRectInParent()
            layoutLandscapeControls(false)
            pager.setLandscapeSplit(false)
            landscapeSplit = false
            pager.coverBinding.root.visibility = View.INVISIBLE
            binding.playerPager.visibility = View.VISIBLE
            split?.visibility = View.GONE
            refreshQualityGeometry()
            // post 兜底复位可见性：子 View 布局回调若不来，封面 root 不会卡在 INVISIBLE
            pager.coverBinding.root.post {
                if (!landscapeSplit && quality) pager.coverBinding.root.visibility = View.VISIBLE
            }
            pager.coverBinding.ivCover.doOnLayout {
                if (landscapeSplit || !quality) return@doOnLayout
                pager.coverBinding.root.visibility = View.VISIBLE
                animateCoverFromRect(from)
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
        // 刚搬进左半时尚未测量，宽高为 0 时先返回，由 split/cover 的 doOnLayout 下一帧再触发，
        // 不在此挂 doOnLayout 自回调，避免布局遍历中重入。
        if (w <= 0 || h <= 0) return
        if (geometryBusy) return
        geometryBusy = true
        try {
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
        } finally {
            geometryBusy = false
        }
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
        // 不使用负 margin 手动拉长 pager：底栏淡出结束后真正 GONE 收起占位，
        // pager 底部约束随 0 高底栏由 ConstraintLayout 自动撑满，空间让渡交给布局，
        // 避免 rv 高度重算后锚点偏移导致顶部留白。
        if (visible) v.visibility = View.VISIBLE
        bottomHideAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (visible) 320L else 240L
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener {
                val t = it.animatedValue as Float
                v.alpha = fromA + (toA - fromA) * t
                v.translationY = fromY + (toY - fromY) * t
                bottomVeil?.alpha = v.alpha
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!visible) v.visibility = View.GONE
                }
                override fun onAnimationCancel(animation: Animator) {
                    v.visibility = if (visible) View.VISIBLE else View.GONE
                }
            })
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
        // 返回转场期间保留背景模糊，不摘掉 RenderEffect，避免模糊位图源瞬间露成清晰图
        // （释放 effect 只在 release() 退出页面时做）
        // 共享元素只需把圆形封面归位到老 UI 几何；不切换整个界面、不重建 ViewPager，
        // 这样跨窗口共享元素动画与老 UI 完全一致，也不会出现瞬间变回老 UI 或透亮帧
        if (landscapeSplit) {
            layoutLandscapeControls(false)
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
        subtitleTextAnimator?.cancel()
        bottomHideAnimator?.cancel()
        bottomHandler.removeCallbacks(restoreBottom)
        backdrop.clearEffect()
    }
}
