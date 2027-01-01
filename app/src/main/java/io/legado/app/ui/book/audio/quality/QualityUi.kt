package io.legado.app.ui.book.audio.quality

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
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
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.constant.Theme
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.theme.getToolbarTextColor
import io.legado.app.ui.book.audio.AudioSubtitlePager
import io.legado.app.utils.applyTint
import io.legado.app.utils.spToPx
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
        val padding: IntArray, val visibility: Int,
    )

    private val saved = LinkedHashMap<View, SavedState>()
    /** 记录老按钮父容器的完整子 View 顺序，退出时按快照重排，保证顺序零偏差。 */
    private val origChildOrder = LinkedHashMap<ViewGroup, List<View>>()
    private var colors: QualityColors? = null
    private var seedJob: Job? = null
    private var animator: ValueAnimator? = null
    private var animCurrentT = 0f
    private var subtitleChangeAnimator: ValueAnimator? = null
    private var subtitleTextAnimator: ValueAnimator? = null
    private var subtitleOldLayer: BitmapDrawable? = null
    private var subtitleMotionGeneration = 0
    private var lastSubCur: String? = null
    private var lastSubNext: String? = null
    private class SubtitleSnapshot(val bitmap: Bitmap, val left: Int, val top: Int)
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
    /** 歌词列表是否非空（有无字幕）；不看当前两句文本是否空行。空间挤掉字幕由 plan.show 单独判定。 */
    private var hasSubtitle = false
    private var chapterText: String? = null
    private var showingSubtitleList = false
    private var isUserSeeking = false
    private var timerHiddenByList = false
    /** 气泡是否被完整字幕页临时隐藏（Activity 刷新定时气泡时据此压制）。 */
    val isTimerHiddenByList: Boolean get() = timerHiddenByList
    private var cachedOldBottomH = -1
    private var origCoverLp: ViewGroup.LayoutParams? = null
    private var origPagerLp: ViewGroup.LayoutParams? = null
    private var origSubTitleLp: ViewGroup.LayoutParams? = null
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
    private var origTimerContentDescription: CharSequence? = null
    private var appliedGeom: CoverGeom? = null
    private var showSubtitleApplied: Boolean? = null
    private var appliedSubtitlePlan: SubtitlePlan? = null
    /** 几何输入签名：root/字幕/气泡/底栏等输入未变时跳过整轮重算，避免布局回调每帧重复 measure。 */
    private var cachedGeomSignature: String? = null
    private var topVeil: View? = null
    private var bottomVeil: View? = null
    /** 几何重排重入保护：布局回调/动画回调并发进入时直接跳过，避免同步递归栈溢出。 */
    private var geometryBusy = false
    /** 入场第一轮布局是否已稳定：未稳定前冻结字幕上滑动画，避免动画中的测量打乱约束链。 */
    private var entryLayoutSettled = false
    private var entrySettleCheckPosted = false
    /** 入场字幕冻结至少持续到该时间（uptimeMillis）。 */
    private var entrySubtitleFreezeUntil = 0L
    /** 定时气泡实测高度（px）；为 0 表示气泡未占位。 */
    private var timerBarH = 0
    private val timerTopMargin get() = dp(10f)

    /** 上一帧采用的合法页面高度与几何；切换/布局中间态底部栏未占位、pager 被测大时沿用上一帧。 */
    private var lastValidRootH = 0
    private var lastValidGeom: CoverGeom? = null
    private var lastValidPlan: SubtitlePlan? = null

    /** 老→新一次性就位标记：底栏量出真实高度后执行且只执行一次。 */
    private var enterLayoutDone = false

    /** 封面圆最大直径（px）；宽高同尺寸，按 min(宽,高) 内切裁切，不设最小直径下限。 */
    private val maxCoverD get() = dp(260f)
    /** g1 顶边↔圆、g2 圆↔字幕、g3 字幕↔章名 的最小间隙（px），富余三段联动均分。 */
    private val minGap get() = dp(16f)

    /** 是否横屏；几何与排布按此分叉，旋转后由布局回调 post 重算。 */
    private val isLandscape: Boolean
        get() = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private data class CoverGeom(
        val size: Int,
        val top: Int,
        val gapTop: Int = 0,        // g1 顶边↔圆
        val gapCoverSub: Int = 0,   // g2 圆↔字幕
        val gapSubChapter: Int = 0, // g3 字幕↔章名
        val visible: Boolean = false,   // 字幕块是否可见
        val landscapeSplit: Boolean = false, // 横屏且字幕可见：圆左区、字幕右区
        val topAlign: Boolean = false,  // 横屏字幕紧张：块置顶，避免第一行被居中挤出可视区
        val timerH: Int = 0,            // 定时气泡可见高度：参与 changed 判定，气泡显隐也能触发圆形过渡
    )

    private val density get() = activity.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    /** 第二排小图标：统一有效图形尺寸（dp）与容器边长（dp）。 */
    private val iconTargetDp = 15f
    private val iconBoxDp = 36f

    /** 归一化图标缓存：切换开关时 5 个图标不必重复 4x 超采样逐像素重算，避免主线程卡帧。 */
    private val normalizedIconCache = HashMap<String, Drawable>()

    /**
     * 按矢量真实有效包围盒归一化：超采样渲染 → 扫描非透明像素的 tight 矩形 → 裁掉透明边 →
     * 等比缩放到 [targetDp] → 按图形自身中心居中到 [boxDp] 方形透明位图。
     * 只作用于新 UI 的临时位图，退出新 UI 时由 capture 快照还原原始矢量。
     */
    private fun normalizeIcon(src: Drawable?, targetDp: Float, boxDp: Float, bold: Boolean = false): Drawable? {
        if (src == null) return null
        val key = "${src.constantState ?: src.hashCode()}|$targetDp|$boxDp|$bold"
        normalizedIconCache[key]?.let { return it }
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
        val result = BitmapDrawable(activity.resources, out)
        normalizedIconCache[key] = result
        return result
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
        entrySubtitleFreezeUntil = SystemClock.uptimeMillis() + ENTRY_SUBTITLE_FREEZE_MS
        origCoverLp = pager.coverBinding.ivCover.layoutParams
        origPagerLp = binding.playerPager.layoutParams
        origSubTitleLp = binding.tvSubTitle.layoutParams
        origTimerBg = binding.tvTimer.background
        origTimerTextColors = binding.tvTimer.textColors
        origTimerCompoundTint = binding.tvTimer.compoundDrawableTintList
        origTimerTextSize = binding.tvTimer.textSize
        origTimerTypeface = binding.tvTimer.typeface
        origTimerCompoundPadding = binding.tvTimer.compoundDrawablePadding
        origTimerContentDescription = binding.tvTimer.contentDescription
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
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
                onSeekStart?.invoke()
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                onSeekStop?.invoke(seekBar?.progress ?: 0)
                isUserSeeking = false
            }
        })
        // 读屏聚焦进度条时拼接当前时间/百分比；读取现有文本，不额外改 UI 或刷新频率
        binding.qualityProgress.accessibilityValueProvider = {
            val current = binding.tvDurTime.text?.toString().orEmpty()
            val total = binding.tvAllTime.text?.toString().orEmpty()
            when {
                current.isNotBlank() && total.isNotBlank() -> "$current / $total"
                current.isNotBlank() -> current
                total.isNotBlank() -> total
                else -> null
            }
        }
        initTypography()
        addHazeVeils()
        pager.onQualitySubtitle = { cur, next -> setSubtitleLines(cur, next) }
        pager.onSubtitleUserScroll = { onSubtitleUserScroll() }
        // 章名已搬进封面页，随封面页整体滑动，无需手动做 translationX 跟随
        pager.onPageScrolled = { _ -> }
        pager.onPageChanged = { showingList ->
            val anchorChanged = showingSubtitleList != showingList
            showingSubtitleList = showingList
            applyChapterVisibility()
            // 气泡随封面页一起左右滑出，不必手动 GONE：GONE 会让圆顶锚点退化到页顶，
            // 翻页时圆与字幕上下弹一次；只压制文本刷新，切回封面页再刷新文字
            if (quality) {
                if (showingList) {
                    timerHiddenByList = true
                } else {
                    timerHiddenByList = false
                    onTimerRefresh?.invoke()
                }
                if (anchorChanged) {
                    applyPagerBottom(true)
                    applySubtitleBottomScrim()
                    cachedGeomSignature = null
                    forceLayoutRoot()
                }
            }
            // 切回圆形页时立刻恢复底部栏，不等 650ms 延迟
            if (!showingList && bottomHidden) {
                bottomHandler.removeCallbacks(restoreBottom)
                bottomHidden = false
                animateBottomBar(visible = true)
            }
        }
        pager.coverBinding.root.post { attachCoverSizing() }
        binding.qualityBottom.doOnLayout { applySubtitleBottomScrim() }
        applyQualityMode(false)
    }

    private fun initTypography() {
        val cb = pager.coverBinding
        // 封面两段：current 16sp Medium、next 14sp Regular；两段段距 14dp。
        // current 行高绝对值保持 24sp（ratio=24/16），只缩字号、行距不收。
        configureSubtitle(cb.qualitySubCurrent, 16f, 24f / 16f,
            Typeface.create("sans-serif-medium", Typeface.NORMAL))
        configureSubtitle(cb.qualitySubNext, 14f, 20f / 14f, Typeface.DEFAULT)
    }

    /** 固定行高绝对值对齐 Compose：行高=字号×角色比；不用倍率乘 FontMetrics 自然行高，避免中文自然行高偏大将行盒二次撑松。 */
    private fun configureSubtitle(v: TextView, fontSizeSp: Float, lineHeightRatio: Float, tf: Typeface) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
        v.includeFontPadding = false
        v.typeface = tf
        v.gravity = Gravity.START
        v.maxLines = 3
        val fm = v.paint.fontMetrics
        val natural = fm.descent - fm.ascent
        val target = (fontSizeSp * lineHeightRatio).spToPx()
        v.setLineSpacing(target - natural, 1f)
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
        applySubtitleBottomScrim()
    }

    /**
     * 仅完整字幕页：底栏自身带遮挡背景，内容是「后方实时背景」的采样合成
     * （模糊封面 centerCrop → tint α0.38 → surface α0.52，与 QualityBackdrop 同口径），
     * 再自上而下渐变 alpha：上边缘透明隐约透字，下边缘实色挡住字幕。
     * 作为 qualityBottom 自身背景，天然随 translationY / alpha 一起下移淡出；
     * 面板消失一半时，留下的下半部分仍是真背景色而不是固定 surface 色，露出部分就是真背景与字幕。
     * 圆形页不设背景。
     */
    private fun applySubtitleBottomScrim() {
        if (!quality || !showingSubtitleList) {
            binding.qualityBottom.background = null
            return
        }
        val c = colors
        val src = (binding.qualityBgBlur.drawable as? BitmapDrawable)?.bitmap
        val panelW = binding.qualityBottom.width.takeIf { it > 0 } ?: rootWidth()
        val panelH = binding.qualityBottom.height.takeIf { it > 0 } ?: dp(180f)
        val rootW = (binding.root as? View)?.width?.takeIf { it > 0 } ?: panelW
        val rootH = (binding.root as? View)?.height?.takeIf { it > 0 } ?: panelH
        if (src == null || src.isRecycled || c == null || panelW <= 0 || panelH <= 0) {
            // 封面未就绪时退回 surface 渐变，加载完 setCover 会重建
            val s = c?.surface ?: 0xFF191C20.toInt()
            binding.qualityBottom.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                listOf(0f, 0.10f, 0.45f, 0.92f).map { withAlpha(s, it) }.toIntArray(),
            )
            return
        }
        // 与 quality_bg_blur 的 centerCrop 对齐，取底栏所在屏幕区域对应的源矩形
        val scale = max(rootW.toFloat() / src.width, rootH.toFloat() / src.height)
        val dx = (rootW - src.width * scale) / 2f
        val dy = (rootH - src.height * scale) / 2f
        val panelTop = binding.qualityBottom.top.toFloat() + binding.qualityBottom.translationY
        val sx = ((0f - dx) / scale).coerceIn(0f, src.width - 1f)
        val sy = ((panelTop - dy) / scale).coerceIn(0f, src.height - 1f)
        val sw = (panelW / scale).coerceIn(1f, src.width - sx)
        val sh = (panelH / scale).coerceIn(1f, src.height - sy)
        val srcRect = Rect(sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt())
        // 先降采样到极小的位图再放大，模拟 48dp 强模糊，得到连续的真背景色
        val tiny = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888)
        val tinyCanvas = Canvas(tiny)
        tinyCanvas.drawBitmap(src, srcRect, Rect(0, 0, tiny.width, tiny.height), null)
        val out = Bitmap.createBitmap(panelW, panelH, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(out)
        val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
        outCanvas.drawBitmap(tiny, null, Rect(0, 0, panelW, panelH), blurPaint)
        // 与 QualityBackdrop.setTransitionProgress(1f) 一致的 tint / surface 叠加
        outCanvas.drawColor(withAlpha(c.tint, 0.38f))
        outCanvas.drawColor(withAlpha(c.surface, 0.52f))
        // 自上而下渐变 alpha：上透明、下不透明，DST_IN 保留底色
        val maskPaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(
                0f, 0f, 0f, panelH.toFloat(),
                intArrayOf(0x00000000.toInt(), 0xFFFFFFFF.toInt()),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        outCanvas.drawRect(0f, 0f, panelW.toFloat(), panelH.toFloat(), maskPaint)
        binding.qualityBottom.background = BitmapDrawable(activity.resources, out)
    }

    fun applyQualityMode(animate: Boolean) {
        cachedGeomSignature = null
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

    fun setCover(path: String?, sourceOrigin: String?) {
        coverPath = path
        coverOrigin = sourceOrigin
        backdrop.setCover(path, sourceOrigin)
        reloadColors()
        // Glide 异步加载模糊封面，加载完成后按真背景重建字幕页底栏遮罩
        binding.qualityBgBlur.post { applySubtitleBottomScrim() }
        binding.qualityBgBlur.postDelayed({ applySubtitleBottomScrim() }, 300L)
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
        applyTimerAccessibility()
    }

    /** 仅新 UI：把当前剩余分钟/集数拼进读屏描述，并提示长按关闭；退出新 UI 还原老描述。 */
    private fun applyTimerAccessibility() {
        val timer = binding.tvTimer
        if (!quality) return
        val text = timer.text?.toString()?.trim().orEmpty()
        val desc = if (timer.visibility == View.VISIBLE && text.isNotEmpty()) {
            activity.getString(R.string.audio_timer_accessibility, text)
        } else {
            origTimerContentDescription
        }
        if (timer.contentDescription != desc) timer.contentDescription = desc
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
        binding.tvTimer.contentDescription = origTimerContentDescription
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
            visibility = v.visibility,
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
     * 按钮归位到两行：row1（上一章/播放/下一章）+ row2（定时/倍速/模式/目录）。
     * 按钮固定 36/48dp 正方形，弹簧 spacer 只占间隙，按钮本身不吃权重。
     */
    private fun layoutControls() {
        val row1 = binding.qualityRow1
        val row2 = binding.qualityRow2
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
    }

    /** 仅改父容器，不走老 UI 快照还原；用于新 UI 自建控件组归位到底部两行。 */
    private fun reparent(v: View, target: ViewGroup, lp: ViewGroup.LayoutParams) {
        (v.parent as? ViewGroup)?.removeView(v)
        target.addView(v, lp)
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
        placeChapterInCover()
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

    /** 新皮肤：章名进封面页底部通栏，随封面页一起滑动；退出时按保存快照还原主链。横竖屏一致。 */
    private fun placeChapterInCover() {
        val coverRoot = pager.coverBinding.root as? ConstraintLayout ?: return
        val chapterLp = ConstraintLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            startToStart = ConstraintSet.PARENT_ID
            endToEnd = ConstraintSet.PARENT_ID
            bottomToBottom = ConstraintSet.PARENT_ID
        }
        moveTo(binding.tvSubTitle, coverRoot, chapterLp)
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
            val isTimer = v === binding.tvTimer
            (v.parent as? ViewGroup)?.removeView(v)
            st.parent.addView(v, st.index.coerceAtMost(st.parent.childCount), st.params)
            v.background = st.bg
            v.backgroundTintList = st.bgTint
            if (v is ImageView) {
                v.setImageDrawable(st.drawable)
                v.imageTintList = st.imageTint
            }
            if (v is TextView) {
                // 定时气泡是运行时状态视图：文本/可见性都交回 upTimerText 按服务当前值刷新，
                // 不用进新 UI 前的快照覆盖（进入前可能 GONE，退出还原会把已开定时的气泡压没）。
                if (!isTimer) st.text?.let { v.text = it }
                st.textColor?.let { v.setTextColor(it) }
                if (st.textSize > 0f) v.setTextSize(TypedValue.COMPLEX_UNIT_PX, st.textSize)
                v.includeFontPadding = st.includeFontPadding
            }
            v.setPadding(st.padding[0], st.padding[1], st.padding[2], st.padding[3])
            if (!isTimer) v.visibility = st.visibility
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
        // 还原 tv_sub_title 老样式；文本由 Activity 章节信息回填，可见性按老 UI 常驻，
        // 不用进新 UI 前的快照压成 GONE，避免回老 UI 后章节名缺失。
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
        restoreSubTitleLayout()
        timerBarH = 0
    }

    private data class SubTitleStyle(
        val text: CharSequence?, val textSize: Float, val textColor: ColorStateList?,
        val padding: IntArray,
        val maxLines: Int, val gravity: Int, val includeFontPadding: Boolean,
        val visibility: Int,
    )

    private var savedSubTitle: SubTitleStyle? = null

    private fun saveSubTitleStyleIfNeeded() {
        if (savedSubTitle != null) return
        binding.tvSubTitle.let {
            savedSubTitle = SubTitleStyle(
                it.text, it.textSize, it.textColors,
                intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom),
                it.maxLines, it.gravity, it.includeFontPadding, it.visibility,
            )
        }
    }

    /** 只同步自建进度条，不拷贝任何老 TextView 的文本。 */
    fun syncFromOld() {
        val oldMax = binding.playerProgress.max
        // 章节大小尚未回灌时老进度条 max=0，此时不覆盖新条，避免新条被清零成 0%
        if (oldMax <= 0) return
        if (binding.qualityProgress.max != oldMax) binding.qualityProgress.max = oldMax
        // 用户拖动期间不覆盖滑块值，避免后台播放进度事件把进度条拽回旧位置
        if (!isUserSeeking) {
            binding.qualityProgress.progress = binding.playerProgress.progress
        }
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
        cachedGeomSignature = null
        if (quality) {
            binding.tvSubTitle.text = chapterText
            applyChapterVisibility()
            if (!animating) refreshGeometryAnimated()
        }
    }

    private fun applyChapterVisibility() {
        if (!quality) return
        // 章名已进封面页：字幕页 root 不含章名，封面页恒显；空标题用空格占位保留一行高度，不 GONE 收起
        binding.tvSubTitle.visibility = View.VISIBLE
        if (chapterText.isNullOrBlank()) binding.tvSubTitle.text = " "
    }

    private fun applySubTitleLayout() {
        if (quality) return // 章名已进封面页，约束由 placeChapterInCover 与几何函数维护，不再套主链 LP
        val orig = origSubTitleLp as? ConstraintLayout.LayoutParams ?: return
        if (binding.tvSubTitle.layoutParams !== orig) binding.tvSubTitle.layoutParams = orig
    }

    private fun restoreSubTitleLayout() {
        val orig = origSubTitleLp ?: return
        if (binding.tvSubTitle.layoutParams !== orig) binding.tvSubTitle.layoutParams = orig
    }

    fun setSubtitleLines(cur: String?, next: String?) {
        // 换章中间态字幕会短暂清空，此时不重算几何，避免圆形上下闪
        if (pager.isChapterSwitching) return
        val cb = pager.coverBinding
        // 有无字幕只看歌词列表是否非空：真没字幕，或空间被挤掉才算无字幕；
        // 全篇空行/空格、当前两句暂时空都仍算有字幕，文本空只占位，不触发布局切换。
        val newHasSub = pager.hasSubtitleLines
        val changed = newHasSub != hasSubtitle
        hasSubtitle = newHasSub
        // 仅有无字幕翻转才影响几何；普通字幕推进不改容器高度，不失效早退缓存
        if (changed) cachedGeomSignature = null
        val textChanged = cur != lastSubCur || next != lastSubNext
        val canAnimate = quality && !animating && !changed && newHasSub && textChanged &&
            entryLayoutSettled && SystemClock.uptimeMillis() >= entrySubtitleFreezeUntil &&
            canPlaySubtitleTransition(cur)
        if (canAnimate) {
            animateSubtitleTextChange(cur, next)
        } else {
            if (quality && !changed && textChanged) stopSubtitleTextAnimation()
            if (!quality || changed || textChanged) {
                cb.qualitySubCurrent.text = cur.orEmpty()
                cb.qualitySubNext.text = next.orEmpty()
            }
        }
        lastSubCur = cur
        lastSubNext = next
        if (quality && !animating) {
            if (changed) {
                // 章节有/无字幕切换（圆下来又上去）：复位字幕容器残留动画状态，
                // 并按最终空间重算一次，与回前台 setState(true)+refreshQualityGeometry 的刷新一致
                stopSubtitleTextAnimation()
                animateCoverForSubtitleChange()
                refreshQualityGeometry()
                syncOrientation()
            }
            // 高度不变的正常字幕推进只换文本，不重算几何，避免每句重复测量耗电
        }
    }

    /** 只有容器正常显示、几何稳定且为自动朗读逐段推进时才播放换段过渡。 */
    private fun canPlaySubtitleTransition(cur: String?): Boolean {
        if (showingSubtitleList || isUserSeeking) return false
        val container = pager.coverBinding.qualityTextContainer
        if (container.visibility != View.VISIBLE) return false
        if (container.width <= 0 || container.height <= 0) return false
        // 新当前段必须正好是上一次的下一段，才算自然推进；点选、拖动跳段不播放
        val prevNext = lastSubNext
        if (prevNext.isNullOrBlank() || cur != prevNext) return false
        return true
    }

    /**
     * MD3 AnimatedContent 整块换段：旧块淡出上移、新块淡入从下方回到原位，
     * 400ms FastOutSlowIn，位移为字幕容器高度的 1/3，两块同时开始同时结束。
     * 容器本身不位移；旧块用容器 ViewOverlay 快照保留，新块复用现有两个 TextView。
     */
    private fun animateSubtitleTextChange(cur: String?, next: String?) {
        val cb = pager.coverBinding
        val container = cb.qualityTextContainer
        val snapshot = captureSubtitleSnapshot()
        if (snapshot == null) {
            stopSubtitleTextAnimation()
            cb.qualitySubCurrent.text = cur.orEmpty()
            cb.qualitySubNext.text = next.orEmpty()
            return
        }
        // 若上一段过渡还在播，快照已包含其当前画面，新过渡从当前画面接着走
        stopSubtitleTextAnimation()
        cb.qualitySubCurrent.text = cur.orEmpty()
        cb.qualitySubNext.text = next.orEmpty()
        val generation = subtitleMotionGeneration
        container.doOnLayout {
            if (generation != subtitleMotionGeneration) return@doOnLayout
            startSubtitleTransition(snapshot)
        }
    }

    /** 把容器里此刻可见的字幕画面（含过渡中途的位移和透明度）合成透明位图，作为旧块。 */
    private fun captureSubtitleSnapshot(): SubtitleSnapshot? {
        val cb = pager.coverBinding
        val container = cb.qualityTextContainer
        if (container.width <= 0 || container.height <= 0) return null
        val views = listOf(cb.qualitySubCurrent, cb.qualitySubNext).filter {
            it.visibility == View.VISIBLE && it.alpha > 0f && it.width > 0 && it.height > 0
        }
        val old = subtitleOldLayer
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE
        for (v in views) {
            val l = (v.left + v.translationX).roundToInt()
            val t = (v.top + v.translationY).roundToInt()
            left = min(left, l)
            top = min(top, t)
            right = max(right, l + v.width)
            bottom = max(bottom, t + v.height)
        }
        if (old != null) {
            val b = old.bounds
            if (b.width() > 0 && b.height() > 0) {
                left = min(left, b.left)
                top = min(top, b.top)
                right = max(right, b.right)
                bottom = max(bottom, b.bottom)
            }
        }
        if (right <= left || bottom <= top) return null
        val bitmap = Bitmap.createBitmap(right - left, bottom - top, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        for (v in views) {
            canvas.save()
            canvas.translate(v.left - left + v.translationX, v.top - top + v.translationY)
            val a = v.alpha.coerceIn(0f, 1f)
            if (a < 1f) {
                canvas.saveLayerAlpha(0f, 0f, v.width.toFloat(), v.height.toFloat(), (a * 255f).roundToInt())
            }
            v.draw(canvas)
            if (a < 1f) canvas.restore()
            canvas.restore()
        }
        if (old != null && old.alpha > 0) {
            canvas.save()
            canvas.translate(-left.toFloat(), -top.toFloat())
            old.draw(canvas)
            canvas.restore()
        }
        return SubtitleSnapshot(bitmap, left, top)
    }

    private fun startSubtitleTransition(snapshot: SubtitleSnapshot) {
        val cb = pager.coverBinding
        val container = cb.qualityTextContainer
        if (container.width <= 0 || container.height <= 0) {
            resetSubtitleVisual()
            return
        }
        val slide = container.height / 3f
        val layer = BitmapDrawable(activity.resources, snapshot.bitmap).apply {
            setBounds(
                snapshot.left,
                snapshot.top,
                snapshot.left + snapshot.bitmap.width,
                snapshot.top + snapshot.bitmap.height,
            )
            alpha = 255
        }
        subtitleOldLayer = layer
        container.overlay.add(layer)
        cb.qualitySubCurrent.translationY = slide
        cb.qualitySubNext.translationY = slide
        cb.qualitySubCurrent.alpha = 0f
        cb.qualitySubNext.alpha = 0f
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400L
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { anim ->
                applySubtitleTransitionFrame(snapshot, slide, anim.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (subtitleTextAnimator !== animation) return
                    finishSubtitleTransition()
                }
            })
        }
        subtitleTextAnimator = animator
        animator.start()
    }

    private fun applySubtitleTransitionFrame(snapshot: SubtitleSnapshot, slide: Float, t: Float) {
        val cb = pager.coverBinding
        val old = subtitleOldLayer
        if (old != null) {
            val dy = (-slide * t).roundToInt()
            old.setBounds(
                snapshot.left,
                snapshot.top + dy,
                snapshot.left + snapshot.bitmap.width,
                snapshot.top + snapshot.bitmap.height + dy,
            )
            old.alpha = ((1f - t) * 255f).roundToInt().coerceIn(0, 255)
        }
        val offset = slide * (1f - t)
        cb.qualitySubCurrent.translationY = offset
        cb.qualitySubNext.translationY = offset
        cb.qualitySubCurrent.alpha = t
        cb.qualitySubNext.alpha = t
    }

    private fun finishSubtitleTransition() {
        subtitleTextAnimator = null
        removeSubtitleOldLayer()
        resetSubtitleVisual()
    }

    private fun stopSubtitleTextAnimation() {
        subtitleMotionGeneration++
        val animator = subtitleTextAnimator
        subtitleTextAnimator = null
        animator?.removeAllUpdateListeners()
        animator?.removeAllListeners()
        animator?.cancel()
        removeSubtitleOldLayer()
        resetSubtitleVisual()
    }

    private fun removeSubtitleOldLayer() {
        val layer = subtitleOldLayer
        subtitleOldLayer = null
        if (layer != null) pager.coverBinding.qualityTextContainer.overlay.remove(layer)
    }

    private fun resetSubtitleVisual() {
        val cb = pager.coverBinding
        cb.qualityTextContainer.alpha = 1f
        cb.qualityTextContainer.translationY = 0f
        cb.qualitySubCurrent.translationY = 0f
        cb.qualitySubNext.translationY = 0f
        cb.qualitySubCurrent.alpha = 1f
        cb.qualitySubNext.alpha = 1f
    }

    /** 章节间「有字幕 ↔ 无字幕」切换时，圆形按开关同样的 320ms 曲线平滑移动。 */
    private fun animateCoverForSubtitleChange() {
        val root = coverPage ?: (pager.coverBinding.root as? ConstraintLayout) ?: return
        if (root.width <= 0 || root.height <= 0) return
        val delta = measureBottomDelta(root.width)
        val newPageH = availableCoverH(root.height)
        val oldPageH = newPageH + delta
        val (gFrom, _) = qualityGeom(newPageH, oldPageH, !hasSubtitle)
        val (gTo, planTo) = qualityGeom(newPageH, oldPageH, hasSubtitle)
        // 先采旧落点，再让字幕容器显隐并强制布局；否则无字幕→有字幕时
        // applySubtitlePlan 内 forceLayoutCover 已把圆排到终点，起点=终点导致动画位移为 0
        val cover = pager.coverBinding.ivCover
        val gFromReal = if (cover.height > 0) gFrom.copy(top = cover.top, size = cover.height,
            visible = gFrom.visible, landscapeSplit = gFrom.landscapeSplit, topAlign = gFrom.topAlign) else gFrom
        applySubtitlePlan(planTo)
        animateCoverGeometry(gFromReal, gTo, fromReal = true)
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

    private fun setState(
        target: Boolean,
        deferEnterLayout: Boolean = false,
        geometrySettled: Boolean = false,
    ) {
        quality = target
        animator = null
        bottomHidden = false
        // 老→新动画落定时几何已在 completeEnterTransition 就位，不清缓存，避免末尾重复重算
        if (!(geometrySettled && target)) cachedGeomSignature = null
        bottomHandler.removeCallbacks(restoreBottom)
        bottomHideAnimator?.cancel()
        binding.qualityBottom.alpha = 1f
        binding.qualityBottom.translationY = 0f
        binding.qualityBottom.visibility = View.VISIBLE
        applySubtitleBottomScrim()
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

        if (deferEnterLayout) {
            // 老→新动画：先只装填新底栏并让它按真实内容量出高度；
            // 此帧保持老视图可见、pager 底边与封面链不变，避免中间态撑高把圆顶偏上弹。
            oldViews().forEach { it.visibility = View.VISIBLE; it.alpha = 1f }
            qualityViews().forEach { it.visibility = View.VISIBLE; it.alpha = 0f }
            pager.coverBinding.lyricViewX.visibility =
                if (pager.hasSubtitleLines) View.VISIBLE else View.GONE
            pager.coverBinding.lyricViewX.alpha = 1f
        } else {
            oldViews().forEach {
                it.visibility = if (target) View.GONE else View.VISIBLE
                it.alpha = 1f
            }
            qualityViews().forEach {
                // 字幕容器按已应用档位保持可见性：无字幕时不要翻回 VISIBLE 再翻 GONE，
                // 否则动画结束 setState(true) 会重排整条链，让圆从动画终点再跳到最终落点
                val show = if (it === pager.coverBinding.qualityTextContainer) {
                    target && showSubtitleApplied != false
                } else target
                it.visibility = if (show) View.VISIBLE else View.GONE
                it.alpha = 1f
            }
            pager.coverBinding.lyricViewX.visibility =
                if (target || !pager.hasSubtitleLines) View.GONE else View.VISIBLE
            pager.coverBinding.lyricViewX.alpha = 1f
            if (!(geometrySettled && target)) {
                applySubTitleLayout()
                applyPagerBottom(target)
                applyChapterVisibility()
                if (target) {
                    refreshQualityGeometry()
                    syncOrientation()
                } else {
                    binding.playerPager.visibility = View.VISIBLE
                    restoreCoverLayout()
                    timerHiddenByList = false
                }
            }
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

    /** 新 UI 底部高度：进度条/时间/两行按钮（章名已进封面页，不计入主链底部高度）。 */
    private fun measureNewBottomH(width: Int): Int =
        measureHeight(binding.qualityBottom, width, true)

    private fun measureBottomDelta(width: Int): Int =
        measureNewBottomH(width) - (if (cachedOldBottomH >= 0) cachedOldBottomH else measureOldBottomH(width))

    private fun oldGeom(pageOldH: Int, hasSub: Boolean): CoverGeom {
        val d = min(dp(260f), pageOldH)
        return if (hasSub) CoverGeom(d, 0) else CoverGeom(d, (pageOldH - d) / 2)
    }

    /** 字幕展示计划：从最下面一行逐行隐藏；至少 1 行，不足则全部隐藏。 */
    private data class SubtitlePlan(val currentLines: Int, val nextLines: Int) {
        val show: Boolean get() = currentLines + nextLines >= 1
    }

    /** 字幕块高（px）：行高对齐 MD3——当前段 24dp/行、下一段 22dp/行，两段间隔 8dp。 */
    private fun subtitleHeight(plan: SubtitlePlan): Int {
        if (!plan.show) return 0
        var h = plan.currentLines * dp(24f)
        if (plan.nextLines > 0) h += dp(8f) + plan.nextLines * dp(22f)
        return h
    }

    /** 封面分配区高度（仅防 0，不设最小直径下限）。 */
    private fun availableCoverH(h: Int): Int = h.coerceAtLeast(1)

    /**
     * 圆的宽高/位置交约束链引擎分配，代码不写直径与顶坐标；本函数只决策字幕能放几行（降级档位）。
     * 横竖屏字幕逐档一致：降到 1+0 再全藏；藏完只显示居中圆。
     * 字幕可见：圆在分配区间内垂直居中；横屏圆左区、字幕右区。
     * 字幕不可见（无数据 / 全藏）：横竖屏一律水平垂直居中。气泡高度同步扣除，避免档位偏乐观与显隐漏判。
     */
    /** 章名占用的底部高度：约束链始终为章名预留这一行，公式同步扣除，避免圆与章名重叠。 */
    private val chapterBarH: Int
        get() = binding.tvSubTitle.height.takeIf { it > 0 } ?: (dp(14f) + dp(10f))

    /** 定时气泡占用的顶部高度：气泡 GONE 时为 0，可见时实测高度，与章名一起从可用高度扣除。 */
    private val timerOffsetH: Int
        get() = if (binding.tvTimer.visibility == View.VISIBLE) timerBarH else 0

    private fun qualityGeom(pageNewH: Int, pageOldH: Int, hasSub: Boolean): Pair<CoverGeom, SubtitlePlan> {
        val A = pageNewH.coerceAtLeast(1)
        val timerH = timerOffsetH
        val usable = if (isLandscape) A else (A - chapterBarH - timerH).coerceAtLeast(1)
        val dOld = min(maxCoverD, pageOldH)
        if (hasSub) {
            for (plan in SUBTITLE_PLANS) {
                val s = subtitleHeight(plan)
                // 横屏左右并排：封面在左区、字幕在右区，纵向互不叠加，字幕只按右区高度校验；竖屏上下堆叠：圆高 + 字幕高 + 双间隙
                val needH = if (isLandscape) s + 2 * minGap else dOld + s + 2 * minGap
                if (needH <= usable) {
                    // 圆在约束链分配的区间内垂直居中，不贴顶；代码只决策字幕档位
                    val top = (usable - dOld) / 2
                    // 横屏右区：块高接近可用高（上下余量不足）时置顶，保证首行可见，不居中裁切
                    val topAlign = isLandscape && s >= A - minGap
                    val geom = CoverGeom(dOld, top, 0, minGap, minGap, visible = true, landscapeSplit = isLandscape, topAlign = topAlign, timerH = timerH)
                    return geom to plan
                }
            }
            // 字幕全藏完：圆在「气泡 → 章名顶」区间内居中（已扣气泡与章名高度，随高收缩）
            val d = min(dOld, usable)
            val top = (usable - d) / 2
            return CoverGeom(d, top, visible = false, timerH = timerH) to SubtitlePlan(0, 0)
        }
        // 无字幕：同样为气泡与章名留出高度，圆在其上区间居中、随高收缩
        val usableOld = if (isLandscape) pageOldH else (pageOldH - chapterBarH - timerH).coerceAtLeast(1)
        val d = min(dOld, usableOld)
        val topOld = (usableOld - d) / 2
        return CoverGeom(d, topOld, visible = false, timerH = timerH) to SubtitlePlan(0, 0)
    }

    private fun applySubtitlePlan(plan: SubtitlePlan) {
        if (appliedSubtitlePlan == plan && showSubtitleApplied == plan.show) return
        val showChanged = appliedSubtitlePlan?.show != plan.show
        appliedSubtitlePlan = plan
        showSubtitleApplied = plan.show
        val cb = pager.coverBinding
        cb.qualityTextContainer.visibility = if (plan.show) View.VISIBLE else View.GONE
        cb.qualitySubCurrent.maxLines = plan.currentLines.coerceAtLeast(1)
        cb.qualitySubNext.maxLines = plan.nextLines.coerceAtLeast(1)
        cb.qualitySubCurrent.visibility = if (plan.currentLines > 0) View.VISIBLE else View.GONE
        cb.qualitySubNext.visibility = if (plan.nextLines > 0) View.VISIBLE else View.GONE
        // 无字幕→有字幕时容器从 GONE 恢复、maxLines 从 1 放宽，需主动重测，
        // 否则 wrap_content 的 TextView 会沿用 1 行旧高度，长字幕被裁到只剩 1 行。
        if (showChanged && plan.show) {
            cb.qualityTextContainer.requestLayout()
            cb.qualitySubCurrent.requestLayout()
            cb.qualitySubNext.requestLayout()
            forceLayoutCover()
        }
    }

    companion object {
        private const val ENTRY_SUBTITLE_FREEZE_MS = 320L
        /** 横竖屏一致：逐行降到 1+0，再不行全藏、圆居中。 */
        private val SUBTITLE_PLANS = listOf(
            SubtitlePlan(3, 3), SubtitlePlan(3, 2), SubtitlePlan(3, 1),
            SubtitlePlan(3, 0), SubtitlePlan(2, 0), SubtitlePlan(1, 0),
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
            showingSubtitleList -> ConstraintSet.PARENT_ID // 试验版：完整字幕页撑到屏幕底边，面板浮在上层
            else -> R.id.quality_bottom // 圆形页仍挂底部栏，排布与快定稿版完全一致
        }
        // 顶边锚点统一收敛到标题栏下沿：无论是否早退，直接打开新 UI 与老→新切换都走同一条约束，
        // 避免从 orig 重建时顶边挂回已搬进封面页的 @id/tv_timer，pager 被撑高到整屏。
        fun ensureTopAnchor() {
            val cur = pv.layoutParams as? ConstraintLayout.LayoutParams ?: return
            if (cur.topToBottom == R.id.title_bar && cur.topMargin == 0) return
            val lp = ConstraintLayout.LayoutParams(cur)
            lp.topToTop = ConstraintLayout.LayoutParams.UNSET
            lp.topToBottom = R.id.title_bar
            lp.topMargin = 0
            pv.layoutParams = lp
        }
        if (target == pagerBottomTarget) {
            if (qualityMode) ensureTopAnchor()
            return
        }
        if (!qualityMode) {
            pv.layoutParams = orig
        } else {
            ensureTopAnchor()
            val src = pv.layoutParams as? ConstraintLayout.LayoutParams ?: return
            val lp = ConstraintLayout.LayoutParams(src)
            lp.bottomMargin = 0
            if (target == ConstraintSet.PARENT_ID) {
                lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
                lp.bottomToBottom = ConstraintSet.PARENT_ID
            } else {
                lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
                lp.bottomToTop = target
            }
            pv.layoutParams = lp
        }
        pagerBottomTarget = target
    }

    private var pagerBottomTarget = -2

    /** 字幕页/圆形页离散切换后同步解算主链，避免中间态高度被下一帧采到。 */
    private fun forceLayoutRoot() {
        val parentRoot = binding.root as? ConstraintLayout ?: return
        if (parentRoot.width <= 0 || parentRoot.height <= 0) return
        parentRoot.measure(
            View.MeasureSpec.makeMeasureSpec(parentRoot.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(parentRoot.height, View.MeasureSpec.EXACTLY),
        )
        parentRoot.layout(parentRoot.left, parentRoot.top, parentRoot.right, parentRoot.bottom)
        forceLayoutCover()
    }

    private fun applyQualityCoverGeometry(g: CoverGeom) {
        if (appliedGeom == g) return
        val cover = pager.coverBinding.ivCover
        val container = pager.coverBinding.qualityTextContainer
        val src = origCoverLp as? ConstraintLayout.LayoutParams ?: return
        val lp = ConstraintLayout.LayoutParams(src)
        // 圆宽高/位置交约束链：宽 260、高 0dp 吃约束，CircleImageView 按 min(宽,高) 内切；代码不写直径与顶坐标
        lp.bottomMargin = 0
        // 纵向权重默认清零：仅竖屏有字幕时按 圆区:字幕区=0.65:0.35 预留区间
        lp.verticalWeight = 0f
        // 先清全部边约束，再按当前状态挂，避免残留上一方向/状态的约束
        lp.leftToLeft = ConstraintLayout.LayoutParams.UNSET
        lp.rightToRight = ConstraintLayout.LayoutParams.UNSET
        lp.startToStart = ConstraintLayout.LayoutParams.UNSET
        lp.endToEnd = ConstraintLayout.LayoutParams.UNSET
        lp.startToEnd = ConstraintLayout.LayoutParams.UNSET
        lp.endToStart = ConstraintLayout.LayoutParams.UNSET
        // 圆顶挂气泡底边：气泡可见时圆在气泡下方；气泡 GONE 时约束退化，圆贴 parent 顶（紧贴 TAR）
        lp.topToTop = ConstraintLayout.LayoutParams.UNSET
        lp.topToBottom = binding.tvTimer.id
        lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
        lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
        when {
            g.landscapeSplit -> {
                // 横屏有字幕：圆落左区，左区内垂直居中；底边挂章名顶，章名在底部通栏
                lp.startToStart = ConstraintSet.PARENT_ID
                lp.endToStart = container.id
                lp.bottomToTop = binding.tvSubTitle.id
                lp.verticalBias = 0.5f
            }
            else -> {
                // 竖屏统一一条链：页顶 → 圆 → 字幕容器 → 章名 → 页底。
                // 字幕容器 GONE 时退化为 0 尺寸点，链自动把圆底连到章名顶，圆在剩余空间居中缩小，
                // 不会压住贴底章名；无需分叉两套约束。
                lp.leftToLeft = ConstraintSet.PARENT_ID
                lp.rightToRight = ConstraintSet.PARENT_ID
                lp.bottomToTop = container.id
                lp.verticalBias = 0.5f
                lp.verticalWeight = 0.65f
            }
        }
        cover.layoutParams = lp

        // 字幕块约束：横屏可见落右区；竖屏可见挂圆下方；不可见时 gone，约束不参与排布
        (container.layoutParams as? ConstraintLayout.LayoutParams)?.let { clp ->
            clp.startToStart = ConstraintLayout.LayoutParams.UNSET
            clp.endToEnd = ConstraintLayout.LayoutParams.UNSET
            clp.startToEnd = ConstraintLayout.LayoutParams.UNSET
            clp.endToStart = ConstraintLayout.LayoutParams.UNSET
            clp.topToBottom = ConstraintLayout.LayoutParams.UNSET
            clp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
            clp.verticalWeight = 0f
            when {
                g.landscapeSplit -> {
                    // 右区：贴圆右侧、占剩余宽；底边挂章名顶；空间够垂直居中，紧张时置顶保证首行可见
                    clp.width = 0
                    clp.startToEnd = cover.id
                    clp.endToEnd = ConstraintSet.PARENT_ID
                    clp.topToTop = ConstraintSet.PARENT_ID
                    clp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
                    clp.bottomToTop = if (g.topAlign) ConstraintLayout.LayoutParams.UNSET else binding.tvSubTitle.id
                    clp.topMargin = 0
                    clp.bottomMargin = 0
                }
                else -> {
                    // 竖屏统一链：圆下方到章名之间；GONE 时链穿过容器点，圆底直接接章名顶
                    clp.width = 0
                    clp.startToStart = ConstraintSet.PARENT_ID
                    clp.endToEnd = ConstraintSet.PARENT_ID
                    clp.topToBottom = cover.id
                    clp.bottomToTop = binding.tvSubTitle.id
                    clp.topMargin = g.gapCoverSub
                    clp.bottomMargin = g.gapSubChapter
                    clp.verticalWeight = 0.35f
                }
            }
            container.layoutParams = clp
        }

        // 章名：封面页底部通栏，始终只挂底边、不挂上锚点：
        // 高度由自身 wrap_content + maxLines=1 固定，定位不随圆/字幕容器权重链中间态浮动；
        // 链由字幕容器 bottomToTop=章名顶 维持，仍在同一页内随封面页滑动
        (binding.tvSubTitle.layoutParams as? ConstraintLayout.LayoutParams)?.let { chp ->
            chp.startToStart = ConstraintSet.PARENT_ID
            chp.endToEnd = ConstraintSet.PARENT_ID
            chp.bottomToBottom = ConstraintSet.PARENT_ID
            chp.topToTop = ConstraintLayout.LayoutParams.UNSET
            chp.topToBottom = ConstraintLayout.LayoutParams.UNSET
            chp.bottomMargin = 0
            binding.tvSubTitle.layoutParams = chp
        }
        appliedGeom = g
    }

    private fun restoreCoverLayout() {
        val cover = pager.coverBinding.ivCover
        val orig = origCoverLp ?: return
        if (cover.layoutParams !== orig) cover.layoutParams = orig
        appliedGeom = null
        showSubtitleApplied = null
        appliedSubtitlePlan = null
        cachedGeomSignature = null
    }

    private fun computeGeom(): Pair<CoverGeom, SubtitlePlan>? {
        val root = coverPage ?: (pager.coverBinding.root as? ConstraintLayout) ?: return null
        if (root.width <= 0 || root.height <= 0) return null
        refreshTimerBar()
        val stableH = stableRootHeight(root.height)
        val delta = measureBottomDelta(root.width)
        val newPageH = availableCoverH(stableH)
        val oldPageH = newPageH + delta
        // 中间态高度被钳制时沿用上一帧合法几何，避免公式把圆推到屏幕外，下一帧布局稳定后自动恢复。
        val prevGeom = lastValidGeom
        val prevPlan = lastValidPlan
        if (stableH != root.height && prevGeom != null && prevPlan != null) {
            return prevGeom to prevPlan
        }
        val result = qualityGeom(newPageH, oldPageH, hasSubtitle)
        lastValidRootH = stableH
        lastValidGeom = result.first
        lastValidPlan = result.second
        return result
    }

    /** 中间态高度钳制：较上一帧放大超限时返回上一帧合法高度，供落地帧与动画终点锚点共用。 */
    private fun stableRootHeight(h: Int): Int {
        if (lastValidRootH > 0 && h > heightCeiling(lastValidRootH)) {
            return lastValidRootH
        }
        return h
    }

    /** 合法页面高度上限：较上一帧放大不超过 25% 且不少于 120dp，超出判为中间态测量值。 */
    private fun heightCeiling(prevH: Int): Int =
        max((prevH * 5) / 4, prevH + dp(120f))

    /** 几何输入签名：任一影响公式或约束的输入变化时都会变，用于跳过无结果的每帧重算。 */
    private fun geomSignature(): String {
        val root = coverPage ?: return ""
        if (root.width <= 0 || root.height <= 0) return ""
        val cb = pager.coverBinding
        return "${root.width}x${root.height}|hasSub=$hasSubtitle|land=$isLandscape|" +
            "chH=${binding.tvSubTitle.height}|timerVis=${binding.tvTimer.visibility}|timerBarH=$timerBarH|" +
            "bottomH=${binding.qualityBottom.height}|oldBottomH=$cachedOldBottomH"
    }

    private fun refreshQualityGeometry() {
        if (animating || !quality || geometryBusy) {
            return
        }
        val sig = geomSignature()
        if (sig.isNotEmpty() && sig == cachedGeomSignature && appliedGeom != null) return
        geometryBusy = true
        try {
            val result = computeGeom() ?: return
            val (g, plan) = result
            applyQualityCoverGeometry(g)
            applySubtitlePlan(plan)
            cachedGeomSignature = sig
        } finally {
            geometryBusy = false
        }
        scheduleEntrySettleCheck()
    }

    /** 几何相对上次发生变化时，对圆做 320ms 位移/缩放过渡；一致则直接套用。 */
    private fun refreshGeometryAnimated() {
        if (animating || !quality || geometryBusy) {
            return
        }
        val sig = geomSignature()
        if (sig.isNotEmpty() && sig == cachedGeomSignature && appliedGeom != null) return
        val result = computeGeom() ?: return
        val gTo = result.first
        val gFrom = appliedGeom
        geometryBusy = true
        try {
            val changed = gFrom != null && !sameGeom(gFrom, gTo)
            if (changed) {
                animateCoverGeometry(gFrom, gTo)
            } else {
                applyQualityCoverGeometry(gTo)
            }
            applySubtitlePlan(result.second)
            cachedGeomSignature = sig
        } finally {
            geometryBusy = false
        }
    }

    private fun sameGeom(a: CoverGeom, b: CoverGeom): Boolean =
        a.size == b.size && a.top == b.top && a.visible == b.visible &&
            a.landscapeSplit == b.landscapeSplit && a.topAlign == b.topAlign &&
            a.timerH == b.timerH

    /** 圆几何从 gFrom 平滑过渡到 gTo：translationY 补上下位移、scale 补直径差，结束归位。 */
    private fun animateCoverGeometry(gFrom: CoverGeom, gTo: CoverGeom, fromReal: Boolean = false) {
        val cover = pager.coverBinding.ivCover
        // 起点以上一态真实落点为准；换 LP 前封面仍在旧位置
        val gFromReal = if (!fromReal && cover.height > 0) gFrom.copy(top = cover.top, size = cover.height,
            visible = gFrom.visible, landscapeSplit = gFrom.landscapeSplit, topAlign = gFrom.topAlign) else gFrom
        applyQualityCoverGeometry(gTo)
        // 约束链落地位置与公式坐标不一致：同步解算一次，终点取引擎真实落点
        forceLayoutCover()
        val gToReal = if (cover.height > 0) gTo.copy(top = cover.top, size = cover.height,
            visible = gTo.visible, landscapeSplit = gTo.landscapeSplit, topAlign = gTo.topAlign) else gTo
        val dy0 = (gFromReal.top + gFromReal.size / 2f) - (gToReal.top + gToReal.size / 2f)
        val s0 = if (gToReal.size > 0) gFromReal.size.toFloat() / gToReal.size else 1f
        animateCoverDelta(dy0, s0)
    }

    /** 圆的 320ms translationY + scale 补间，从旧落点差值 dy0/s0 归位；几何切换与气泡显隐共用。 */
    private fun animateCoverDelta(dy0: Float, s0: Float) {
        val cover = pager.coverBinding.ivCover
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

    /**
     * 气泡显隐/文本变化后由 Activity 回调：统一走几何刷新链路。
     * timerH 参与 CoverGeom 与 sameGeom 判定，气泡显隐会触发 animateCoverGeometry 的真实落点差补间，
     * 同时按新可用高度重算字幕档位；气泡文本变但高度不变时不触发动画。
     */
    fun onTimerAppearanceChanged() {
        applyTimerAccessibility()
        if (!quality || animating || geometryBusy) return
        cachedGeomSignature = null
        // 完整字幕页期间封面页不可见：不播 320ms 过渡，直接静默落位；
        // 定时到点时圆已就位，滑回封面页不会看到动画尾巴
        if (showingSubtitleList) refreshQualityGeometry() else refreshGeometryAnimated()
    }

    private fun animateTo(
        target: Boolean,
        startT: Float = 0f,
        startOffsetY: Float? = null,
        startScale: Float? = null,
    ) {
        animator?.cancel()
        subtitleChangeAnimator?.cancel()
        stopSubtitleTextAnimation()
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
            gFromRaw.copy(top = cover.top, size = cover.height, visible = gFromRaw.visible,
                landscapeSplit = gFromRaw.landscapeSplit, topAlign = gFromRaw.topAlign)
        } else gFromRaw

        // 老→新：不钉圆、不分段。先装填底栏等它量出真实高度，再一次性切底边+挂链+单条补间。
        val enterOnce = target && !quality
        enterLayoutDone = false
        animating = true
        setState(target, deferEnterLayout = enterOnce)
        if (enterOnce) {
            val runOnce = {
                if (!enterLayoutDone) {
                    enterLayoutDone = true
                    completeEnterTransition(gFrom)
                }
            }
            binding.qualityBottom.doOnLayout { runOnce() }
            binding.qualityBottom.post { runOnce() }
            return
        }

        // 新→老：老布局一步还原到位，先同步解算外层主链，使 pager/封面页回到老 UI 最终高度，
        // 再采 cover.top/height 作为补间终点，避免只解算封面页采到未收敛的中间态而在末尾跳一下。
        if (!target) {
            (binding.root as? ConstraintLayout)?.let { parentRoot ->
                if (parentRoot.width > 0 && parentRoot.height > 0) {
                    parentRoot.measure(
                        View.MeasureSpec.makeMeasureSpec(parentRoot.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(parentRoot.height, View.MeasureSpec.EXACTLY),
                    )
                    parentRoot.layout(parentRoot.left, parentRoot.top, parentRoot.right, parentRoot.bottom)
                }
            }
        }
        val hAfter = stableRootHeight(root.height)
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
        val gToRaw = if (target) gNew else oldGeom(oldPageH, hasSubtitle)
        applySubtitlePlan(planNew)
        if (target) applyQualityCoverGeometry(gNew)
        forceLayoutCover()
        val gTo = if (cover.height > 0) {
            gToRaw.copy(top = cover.top, size = cover.height, visible = gToRaw.visible,
                landscapeSplit = gToRaw.landscapeSplit, topAlign = gToRaw.topAlign)
        } else gToRaw
        val dy0 = (gFrom.top + gFrom.size / 2f) - (gTo.top + gTo.size / 2f)
        val s0 = if (gTo.size > 0) gFrom.size.toFloat() / gTo.size else 1f
        if (!target) {
            qualityViews().forEach {
                if (it !== pager.coverBinding.qualityTextContainer) {
                    it.visibility = View.VISIBLE
                    it.alpha = 1f
                }
            }
        }
        startCrossfadeAnimator(target, startT, startOffsetY ?: dy0, startScale ?: s0)
    }

    /**
     * 老→新一次性就位：底栏已按真实内容量出高度（无需骨架/钉死/轮询），
     * 同一帧内切 pager 底边、强制解算主链，再让圆与字幕容器带同一个 dy0 一起补到最终落点。
     */
    private fun completeEnterTransition(gFrom: CoverGeom) {
        if (!animating || !quality) return
        val root = pager.coverBinding.root as? ConstraintLayout ?: return
        val cover = pager.coverBinding.ivCover
        val w = root.width
        // 先把 pager 底边切到已量准的真实底栏，并强制解算主布局，让 pager 一步到最终高度
        applyPagerBottom(true)
        applyChapterVisibility()
        val parentRoot = binding.root as? ConstraintLayout
        if (parentRoot != null && parentRoot.width > 0 && parentRoot.height > 0) {
            parentRoot.measure(
                View.MeasureSpec.makeMeasureSpec(parentRoot.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(parentRoot.height, View.MeasureSpec.EXACTLY),
            )
            parentRoot.layout(parentRoot.left, parentRoot.top, parentRoot.right, parentRoot.bottom)
        }
        val hAfter = stableRootHeight(root.height)
        val deltaAfter = measureBottomDelta(w)
        val newPageH = availableCoverH(hAfter)
        val oldPageH = newPageH + deltaAfter
        val (gNew, planNew) = qualityGeom(newPageH, oldPageH, hasSubtitle)
        applySubtitlePlan(planNew)
        applyQualityCoverGeometry(gNew)
        // 容器可见性已按最终档位落定，再强制解算一次整页，确保采到的圆落点是最终稳定值而非中间态
        if (parentRoot != null && parentRoot.width > 0 && parentRoot.height > 0) {
            parentRoot.measure(
                View.MeasureSpec.makeMeasureSpec(parentRoot.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(parentRoot.height, View.MeasureSpec.EXACTLY),
            )
            parentRoot.layout(parentRoot.left, parentRoot.top, parentRoot.right, parentRoot.bottom)
        }
        forceLayoutCover()
        // 无字幕/全藏时容器 GONE，统一链的最终落点是圆在「页顶→章名顶」区间居中（按新页高算，
        // 不是 gNew.top 的旧页高口径）；若引擎此刻给出中间态落点，以该最终落点为准，避免动画末尾跳变
        val targetTop = if (isLandscape) newPageH else (newPageH - chapterBarH - timerOffsetH).coerceAtLeast(1)
        val toTop = if (!gNew.visible) (targetTop - cover.height) / 2 else cover.top
        val dy0 = (gFrom.top + gFrom.size / 2f) - (toTop + cover.height / 2f)
        val s0 = if (cover.height > 0) gFrom.size.toFloat() / cover.height else 1f
        // 记下已落定的几何签名：动画结束后 setState 不再清缓存，同签名布局回调直接早退
        cachedGeomSignature = geomSignature()
        startCrossfadeAnimator(true, 0f, dy0, s0)
    }

    /** 单条 320ms 补间：圆、字幕容器、背景与两套视图透明度同步过渡，结束归位。 */
    private fun startCrossfadeAnimator(
        target: Boolean,
        startT: Float,
        startOffsetY: Float,
        startScale: Float,
    ) {
        val cover = pager.coverBinding.ivCover
        val container = pager.coverBinding.qualityTextContainer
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
                val coverF = if (t0 < 1f) ((t - t0) / (1f - t0)).coerceIn(0f, 1f) else 1f
                val coverInv = 1f - coverF
                cover.translationY = startOffsetY * coverInv
                cover.scaleX = 1f + (startScale - 1f) * coverInv
                cover.scaleY = cover.scaleX
                // 字幕容器与圆保持同一位移，避免在链内与圆脱节从上方跳入
                if (target) container.translationY = startOffsetY * coverInv
                val bgT = fromT + (toT - fromT) * t
                backdrop.setTransitionProgress(bgT)
                binding.vwBg.alpha = 1f - bgT
                topVeil?.alpha = bgT
                bottomVeil?.alpha = bgT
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
                    container.translationY = 0f
                    // 老→新几何已在 completeEnterTransition 落定，末尾只做状态落定，不重复重排整条链
                    setState(target, geometrySettled = target)
                }
                override fun onAnimationCancel(animation: Animator) {
                    animating = false
                    resetCoverMotion(cover)
                    container.translationY = 0f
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

    /** 是否正在新老切换过渡（供质感开关拦截连续点击）。 */
    fun isTransitioning(): Boolean = animating || animator?.isRunning == true

    /**
     * 约束链换 LP 后同步解算一次整页，读引擎给封面的真实 top/直径。
     * 动画补偿量必须以引擎真实落点为准，不能用 qualityGeom 的公式坐标，
     * 否则终点圆心偏上、动画先飞出屏幕再落回。
     */
    private fun forceLayoutCover() {
        val root = coverPage ?: (pager.coverBinding.root as? ConstraintLayout) ?: return
        if (root.width <= 0 || root.height <= 0) return
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(root.left, root.top, root.right, root.bottom)
    }

    private fun attachCoverSizing() {
        val root = pager.coverBinding.root as? ConstraintLayout ?: return
        coverPage = root
        // 对齐基线：布局回调内直接重算几何，不二次 post 到下一帧；
        // 改 LP 引发的重入由 refreshQualityGeometry 的 geometryBusy 守卫拦住。
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (quality) refreshQualityGeometry()
        }
        scheduleEntrySettleCheck()
    }

    /** 下一绘制帧校验几何签名未再变化，才认为入场布局稳定并放开字幕上滑动画。 */
    private fun scheduleEntrySettleCheck() {
        if (entryLayoutSettled || entrySettleCheckPosted || !quality) return
        val root = coverPage ?: return
        entrySettleCheckPosted = true
        root.postOnAnimation {
            entrySettleCheckPosted = false
            if (entryLayoutSettled || !quality) return@postOnAnimation
            if (root.width <= 0 || root.height <= 0) return@postOnAnimation
            val sig = geomSignature()
            if (sig.isNotEmpty() && sig == cachedGeomSignature && appliedGeom != null) {
                entryLayoutSettled = true
            } else {
                refreshQualityGeometry()
                scheduleEntrySettleCheck()
            }
        }
    }

    private var coverPage: ConstraintLayout? = null

    /** 横竖屏切换后刷新几何；不再做左右分栏，封面页/字幕页仍走 pager 上下堆叠。 */
    fun syncOrientation() {
        cachedGeomSignature = null
        if (quality) refreshQualityGeometry()
    }

    // ---------------- 字幕滚动时底部渐进隐藏（MD3 ReadAloudPlayerScreen） ----------------

    /** 读屏开启时底栏常驻，避免滚动隐藏造成无障碍焦点控件消失。 */
    private fun isScreenReaderActive(): Boolean {
        val am = activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am?.isEnabled == true && am.isTouchExplorationEnabled
    }

    /** MD3 ReadAloudPlayerScreen：用户停止滑动 1.2s 后自动恢复面板；字幕自动复位不触发。 */
    private val restoreBottom = Runnable {
        if (!quality || !showingSubtitleList || !bottomHidden) return@Runnable
        bottomHidden = false
        animateBottomBar(visible = true)
    }

    fun onSubtitleUserScroll() {
        if (!quality || animating || !showingSubtitleList) return
        if (isScreenReaderActive()) {
            bottomHandler.removeCallbacks(restoreBottom)
            if (bottomHidden) {
                bottomHidden = false
                animateBottomBar(visible = true)
            }
            return
        }
        // 只有完整字幕页的用户滚动才隐藏底部栏；AudioSubtitlePager 已区分用户手势与
        // 程序自动 scrollToActive，后者不会进到这里，因此字幕自动复位不会带出控制栏
        bottomHandler.removeCallbacks(restoreBottom)
        if (!bottomHidden) {
            bottomHidden = true
            animateBottomBar(visible = false)
        }
        bottomHandler.postDelayed(restoreBottom, 1200L)
    }

    private fun animateBottomBar(visible: Boolean) {
        bottomHideAnimator?.cancel()
        val v = binding.qualityBottom
        val fromA = v.alpha
        val fromY = v.translationY
        val toA = if (visible) 1f else 0f
        val toY = if (visible) 0f else v.height / 5f
        // 与 MD3 AnimatedVisibility 一致：收起 fadeOut(180)+slideOut(240)，回来 fadeIn(240)+slideIn(320)
        // 只动 alpha / translationY，绝不改 pager 底边、margin 或主链 LP：
        // 字幕页 pager 底边已固定挂 parent（TAR~屏幕底边），面板浮在上层，收放零布局影响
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
                    // INVISIBLE 不参与绘制与点击，但保持占位尺寸；主链不依赖它，不会引起重排
                    if (!visible) v.visibility = View.INVISIBLE
                }
                override fun onAnimationCancel(animation: Animator) {
                    v.visibility = if (visible) View.VISIBLE else View.INVISIBLE
                }
            })
            start()
        }
    }

    /** 返回小圆形共享元素前调用：取消动画、归位封面与老 UI，保证转场采样到原矩形。 */
    fun prepareForSharedReturn() {
        animator?.cancel()
        subtitleChangeAnimator?.cancel()
        bottomHideAnimator?.cancel()
        bottomHandler.removeCallbacks(restoreBottom)
        animating = false
        resetCoverMotion(pager.coverBinding.ivCover)
        // 返回转场期间保留背景模糊，不摘掉 RenderEffect，避免模糊位图源瞬间露成清晰图
        // （释放 effect 只在 release() 退出页面时做）
        // 共享元素只需把圆形封面归位到老 UI 几何；不切换整个界面、不重建 ViewPager，
        // 这样跨窗口共享元素动画与老 UI 完全一致，也不会出现瞬间变回老 UI 或透亮帧
        restoreCoverLayout()
    }

    fun release() {
        seedJob?.cancel()
        animator?.cancel()
        subtitleChangeAnimator?.cancel()
        stopSubtitleTextAnimation()
        bottomHideAnimator?.cancel()
        bottomHandler.removeCallbacks(restoreBottom)
        // 动画被直接取消时 listener 未必回调，兜底复位守卫，避免标记残留挡住后续重排
        animating = false
        geometryBusy = false
        backdrop.clearEffect()
    }
}
