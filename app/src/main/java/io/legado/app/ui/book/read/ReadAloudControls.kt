package io.legado.app.ui.book.read

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.TextViewCompat
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.databinding.ViewReadAloudFloatBarBinding
import io.legado.app.help.CoverRotationController
import io.legado.app.help.coverBorderFadeAlpha
import io.legado.app.lib.theme.ThemeStore
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.theme.bottomBackground
import io.legado.app.lib.theme.getPrimaryTextColor
import io.legado.app.model.BookCover
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.widget.image.CircleImageView
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.dpToPx
import kotlin.math.abs
import kotlin.math.roundToInt

/** Reader-only controls; positions are fractions of the safe viewport, so rotation stays reachable. */
class ReadAloudControls(
    private val binding: ViewReadAloudFloatBarBinding,
    private val refresh: () -> Unit,
    private val openImmersive: (View, Float) -> Unit = { _, _ -> },
) : SharedPreferences.OnSharedPreferenceChangeListener {
    private val bar = binding.root
    private val context = bar.context
    private val prefs = context.defaultSharedPreferences
    private val parent get() = bar.parent as ViewGroup
    private val legacy get() = binding.llLegacyControls
    private val capsule get() = binding.llImmersiveCapsule
    private var menuVisible = false
    private var hidden = false
    private var movement = 0f
    private var wasFollowing = true
    private var running = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var initialX = 0f
    private var initialY = 0f
    private var immersiveMode = false
    private var transitionPending = false
    /** 过渡期间冻结 position()：共享元素在过渡开始时采样目标，中途重排会让落点漂移。 */
    private var positionFrozen = false
    private var collapsed = false
    private var capsuleExpanded = 1f
    private var barWidth = 0
    private var barHeight = 0
    private var capsuleCollapsedWidth = 0
    private var capsuleExpandedWidth = 0
    private var capsuleButtonSize = 0
    private var capsuleGap = 0
    private var capsuleCoverSize = 0
    private var capsuleOpacity = 1f
    private var modeAnimator: ValueAnimator? = null
    /** 长条/胶囊/圆暂停形态过渡期间，由动画帧自己维护位置，禁止布局回调再用最终宽度覆盖。 */
    private var barFrameAnimating = false
    /** 当前动画帧要求的外框屏幕左边界，布局完成后按实际 left 精确落到这里。 */
    private var animatedBarLeft: Float? = null
    /** 胶囊容器动画期间应停留的屏幕左边界（容器自身可能因居中布局产生偏移）。 */
    private var animatedCapsuleScreenLeft: Float? = null
    /** 长条内容层动画期间固定的屏幕左边界，保证其布局范围覆盖固定不动的元素，不依赖关闭裁剪。 */
    private var animatedLegacyScreenLeft: Float? = null
    /** 形态过渡期间需要固定在指定屏幕中心点的长条元素（文字区/分隔线/圆暂停键）。 */
    private data class ScreenCenterPin(val view: View, val centerX: Float)
    private var screenCenterPins: List<ScreenCenterPin> = emptyList()
    /** 正在运行的切换动画目标：用于忽略朗读状态重复刷新对几何与固定元素的覆盖。 */
    private var transitionModeTarget: Pair<Boolean, Boolean>? = null
    private var transitionLegacyTarget: Boolean? = null
    private var collapseAnimator: ValueAnimator? = null
    private var returnCoverAnimator: ValueAnimator? = null
    private var returnCoverWaiting = false
    /** 当前返回动画的临时封面，仅用于动画交接与界面回归验证。 */
    internal var returnGhostView: CircleImageView? = null
        private set
    private var legacyAnimator: ValueAnimator? = null
    /** 长条态（含从此页/此处听）的外框宽度 px，圆键态宽度取 barHeight。 */
    private var legacyLongWidth = 0
    /** 上一帧长条内部形态：true=仅圆暂停键，false=长条；null 表示首次就位不做过渡。 */
    private var lastLegacyCompact: Boolean? = null
    /** 正在运行的长条形态动画目标；用于忽略重复 update() 对同一形态动画的打断。 */
    private var legacyAnimatingCompact: Boolean? = null
    private var lastCoverKey: String? = null
    private val capsuleRotation = CoverRotationController(
        binding.ivCapsuleCover,
        isPlaying = { BaseReadAloudService.isPlay() },
    )
    private var followingImmersive = false
    /** 跟随是否被放行：进入过渡时打开，落定恢复旋转时关掉，避免落定后被拉回旧角度。 */
    private var followEnabled = false
    /**
     * 沉浸听书在前台时小封面被完全遮住：每帧跟随大封面的当前角度。
     * 这样退出转场开始前两端就已经是同一个角度，不需要在小封面可见时再写一次。
     */
    private val followImmersiveAngle = object : Runnable {
        override fun run() {
            if (followEnabled && BaseReadAloudService.immersiveListenActive) {
                if (!followingImmersive) {
                    followingImmersive = true
                    capsuleRotation.setSuspended(true)
                }
                val shared = CoverRotationController.immersiveAngle
                if (shared.isFinite()) setCoverRotationAngle(shared)
                bar.postOnAnimation(this)
            } else {
                followingImmersive = false
                bar.postDelayed(this, 500L)
            }
        }
    }
    private val autoCollapse = Runnable {
        // 沉浸听书在前台时保持展开状态，返回后再重新开始计时收起
        if (BaseReadAloudService.immersiveListenActive) return@Runnable
        animateCollapse(true)
    }
    private val layoutListener = View.OnLayoutChangeListener { view, left, _, right, _, oldLeft, _, oldRight, _ ->
        if (view === parent && right - left != oldRight - oldLeft && bar.isVisible) {
            updateSize(immersiveMode)
        }
        if (barFrameAnimating) {
            // 形态过渡中布局刚按当前帧宽度完成重排，用实际 left 校准屏幕左边界，
            // 不能再调用按目标宽度算位置的 position()。
            val barLeft = animatedBarLeft ?: bar.x
            animatedBarLeft?.let { bar.translationX = it - bar.left }
            // 胶囊容器是居中布局，比外框窄时自身有额外 left 偏移，要单独扣掉。
            animatedCapsuleScreenLeft?.let {
                capsule.translationX = it - barLeft - capsule.left
            }
            // 长条内容层整体固定在进入终点/退出起点所在的完整宽度矩形内，默认裁剪下也不会切到内部元素。
            animatedLegacyScreenLeft?.let {
                legacy.translationX = it - barLeft
            }
            // 长条文字区和暂停键也已重排完成，按真实 left/width 重新钉回固定屏幕中心。
            applyScreenCenterPins()
        } else if (!dragging) {
            position()
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(this)
        bar.addOnLayoutChangeListener(layoutListener)
        parent.addOnLayoutChangeListener(layoutListener)
        bar.post(followImmersiveAngle)
        // 质感开收缩时封面放大铺满外圈：放开裁剪，以透明余量容纳放大的封面圆，避免裁到圆弧
        bar.clipChildren = false
        capsule.clipChildren = false
        listOf(
            bar, binding.ivPauseAloud, binding.llBackToSpeech, binding.llReadFromHere,
            binding.ivCapsuleCover, binding.ivCapsulePause, binding.ivCapsuleStop,
        ).forEach { it.setOnTouchListener(::onTouch) }
        binding.ivPauseAloud.setOnLongClickListener {
            ReadAloud.stop(context)
            true
        }
        binding.ivCapsulePause.setOnLongClickListener {
            ReadAloud.stop(context)
            true
        }
        binding.ivCapsulePause.setOnClickListener {
            resetAutoCollapse()
            if (BaseReadAloudService.pause) ReadAloud.resume(context) else ReadAloud.pause(context)
        }
        binding.ivCapsuleStop.setOnClickListener {
            resetAutoCollapse()
            ReadAloud.stop(context)
        }
        binding.ivCapsuleCover.setOnClickListener {
            resetAutoCollapse()
            if (transitionPending) return@setOnClickListener
            if (collapsed || capsuleExpanded < 1f) {
                animateCollapse(false)
            } else {
                transitionPending = true
                // 共享元素过渡期间锁定角度：圆封面只做位置与尺寸变化，不边转边缩
                pauseRotationForTransition()
                openImmersive(binding.ivCapsuleCover, capsuleRotation.currentAngle)
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == PreferKey.coverRotation) {
            capsuleRotation.sync()
        } else if (key == PreferKey.qualityVisual) {
            // 质感开关切换时立即重刷长条/胶囊底色、描边、阴影和透明度，无需等下一次 update
            applyControlStyle(immersiveMode)
        } else if (key == PreferKey.readAloudControlsOpacity) {
            applyControlStyle(immersiveMode)
            reveal()
        } else if (key == PreferKey.readAloudDragSeek || key?.startsWith("readAloudControls") == true) {
            if (key != PreferKey.readAloudControlsX && key != PreferKey.readAloudControlsY) reveal()
            else position()
        }
    }

    /** 胶囊定死的中性容器底色：不随封面、不随用户强调色派生，只按日夜切换。 */
    private val capsuleSurface: Int
        get() = if (AppConfig.isNightTheme) 0xFF1B2020.toInt() else 0xFFF2F2F7.toInt()

    /**
     * 统一应用长条/胶囊样式：
     * 质感开启用新 UI（中性底色 + 阴影、无描边），关闭用老 UI（跟随页面底色 + 描边）；
     * 两种模式的长条都遵守透明度偏好，胶囊的透明度由收起进度控制。
     */
    private fun applyControlStyle(immersive: Boolean) {
        val quality = AppConfig.qualityVisual
        val opacityPercent = prefs.getInt(PreferKey.readAloudControlsOpacity, 90).coerceIn(0, 100)
        capsuleOpacity = opacityPercent / 100f
        val background = context.bottomBackground
        // The light theme's default text color is translucent. Only fade the control surface.
        val foreground = ColorUtils.withAlpha(
            context.getPrimaryTextColor(ColorUtils.isColorLight(background)), 1f
        )
        if (quality) {
            bar.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24.dpToPx().toFloat()
                setColor(capsuleSurface)
            }
            bar.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 24.dpToPx().toFloat())
                }
            }
            bar.clipToOutline = false
            ViewCompat.setElevation(bar, 8.dpToPx().toFloat())
            binding.ivCapsuleCover.borderWidth = 0
        } else {
            // 老 UI：先恢复原始圆角背景，再由统一样式按页面底色、透明度和描边着色
            bar.background = ContextCompat.getDrawable(context, R.drawable.bg_read_aloud_float_bar)
            bar.outlineProvider = null
            bar.clipToOutline = false
            ViewCompat.setElevation(bar, 0f)
            binding.ivCapsuleCover.borderWidth = 0
        }
        applyReadAloudControlStyle(
            bar,
            listOf(
                binding.ivPauseAloud,
                binding.ivCapsulePause,
                binding.ivCapsuleStop,
                binding.ivBackToSpeech,
                binding.ivReadFromHere,
            ),
            listOf(binding.tvBackToSpeech, binding.tvReadFromHere),
            binding.vBarDivider,
            background, foreground,
            opacityPercent,
            if (quality) 0 else 1.dpToPx(),
            AppConfig.isEInkMode,
        )
        val cornerRadius = if (barHeight > 0) barHeight / 2f else 24.dpToPx().toFloat()
        val styledBg = bar.background.mutate() as GradientDrawable
        styledBg.cornerRadius = cornerRadius
        if (quality) {
            if (immersive) {
                // 胶囊由收起动画按 capsuleExpanded 控制整体透明度
                styledBg.setColor(capsuleSurface)
                styledBg.alpha = (capsuleExpanded * capsuleOpacity * 255).roundToInt().coerceIn(0, 255)
            } else {
                // 长条保留透明度设置；先把 Drawable alpha 归位，再写入带透明度的中性底色，
                // 避免收起动画残留的 drawable alpha 或后置 setAlpha 覆盖颜色里的透明度。
                styledBg.alpha = 255
                styledBg.setColor(ColorUtils.withAlpha(capsuleSurface, capsuleOpacity))
            }
        }
    }

    fun update(menuVisible: Boolean) {
        this.menuVisible = menuVisible
        val following = ReadAloud.followReadAloudPosition
        val isRun = BaseReadAloudService.isRun
        // 新开一次朗读（读完自动停止后再点朗读）时，控件要从完全展开状态出现
        val startNewRun = isRun != running
        if (startNewRun || following && !wasFollowing) {
            hidden = false
            movement = 0f
        }
        running = isRun
        wasFollowing = following
        val showPause = following && prefs.getBoolean(PreferKey.readAloudControlsPause, true)
        val immersive = showPause && AppConfig.readAloudControlsImmersive
        val shouldShow = ReadAloudBarVisibility.shouldShow(
            isRun, following, menuVisible, showPause,
            prefs.getBoolean(PreferKey.readAloudControlsPosition, true),
        ) && !hidden
        val wasVisible = bar.isVisible
        bar.isVisible = shouldShow
        // 浮窗不可见时停掉封面旋转，重新显示后从当前角度续转
        capsuleRotation.setObscured(!shouldShow || !immersive)
        if (!shouldShow || !immersive) {
            cancelCoverReturn()
        }
        if (!shouldShow) {
            bar.removeCallbacks(autoCollapse)
            collapseAnimator?.cancel()
            collapseAnimator = null
            return
        }
        if (immersive) loadCapsuleCover()
        // 播放/暂停图标始终跟随服务状态，即使正在做形态过渡也不能漏掉状态刷新。
        val iconRes = if (BaseReadAloudService.pause) R.drawable.ic_play_24dp else R.drawable.ic_pause_24dp
        val descRes = if (BaseReadAloudService.pause) R.string.resume else R.string.pause
        binding.ivPauseAloud.setImageResource(iconRes)
        binding.ivPauseAloud.contentDescription = context.getString(descRes)
        binding.ivCapsulePause.setImageResource(iconRes)
        binding.ivCapsulePause.contentDescription = context.getString(descRes)
        // 底色、质感视效和透明度偏好属于样式状态，动画期间重复 update() 也必须立即刷新，
        // 不能放在过渡保护提前返回之后，否则切换质感开关或调透明度会不生效。
        applyControlStyle(immersive)
        // 动画期间朗读状态/菜单收起等会重复触发 update()；目标形态没变时直接保留当前动画状态，
        // 不能让 updateSize(false) 和 settleLegacyCompact() 清掉内容层宽度与固定点。
        val runningModeTarget = transitionModeTarget
        val runningLegacyTarget = transitionLegacyTarget
        val sameRunningTarget = barFrameAnimating && (
            runningModeTarget?.let { it.first == immersive && it.second == showPause } == true ||
                (!immersive && runningLegacyTarget?.let { it == showPause } == true)
            )
        if (sameRunningTarget) return
        // 目标形态确实变了：先按原动画收尾，再按新目标重新布局，避免两条动画同时改同一组属性。
        if (barFrameAnimating) {
            if (transitionModeTarget != null) modeAnimator?.cancel()
            if (transitionLegacyTarget != null) legacyAnimator?.cancel()
        }
        val oldBarWidth = barWidth
        binding.ivPauseAloud.isVisible = showPause
        binding.llBackToSpeech.isVisible = !showPause
        binding.llReadFromHere.isVisible = !showPause
        binding.vBarDivider.isVisible = !showPause
        if (immersive != immersiveMode) {
            if (wasVisible) {
                switchMode(immersive, showPause)
            } else {
                // 控件从隐藏到首次显示时直接就位，避免从已隐藏的旧样式做一次无意义过渡
                immersiveMode = immersive
                collapsed = false
                capsuleExpanded = 1f
                legacy.isVisible = !immersive
                capsule.isVisible = immersive
                updateSize(immersive)
                settleLegacyCompact(showPause)
                position()
                if (immersive) resetAutoCollapse()
            }
        } else {
            // 控件重新出现或新开一次朗读时一律展开到位，避免沿用上次收起成圆的状态
            if (immersive && (!wasVisible || startNewRun)) {
                collapseAnimator?.cancel()
                collapseAnimator = null
                collapsed = false
                capsuleExpanded = 1f
            }
            updateSize(immersive)
            if (!immersive) {
                // 圆↔长条两个方向统一走动画（含长条→圆暂停键）：不再要求 wasVisible 或
                // lastLegacyCompact 已落定，首次显示/从沉浸页切回时也有宽度插值与交叉淡化。
                val animateLegacy = lastLegacyCompact != showPause
                if (animateLegacy) animateLegacyForm(showPause, oldBarWidth) else settleLegacyCompact(showPause)
            }
            position()
            if (immersive && (!wasVisible || startNewRun)) startAutoCollapseCountdown()
        }
        if (!immersive) {
            bar.removeCallbacks(autoCollapse)
            collapseAnimator?.cancel()
            collapseAnimator = null
        }
    }

    private fun loadCapsuleCover() {
        val book = ReadBook.book ?: return
        val path = book.getDisplayCover()
        val key = listOf(book.bookUrl, path, AppConfig.useDefaultCover, book.name, book.author)
            .joinToString("|")
        if (key == lastCoverKey) return
        lastCoverKey = key
        val cover = binding.ivCapsuleCover
        if (path.isNullOrBlank() || AppConfig.useDefaultCover) {
            // 和沉浸页大封面用同一张详情页封面快照，转起来是同一张图
            cover.post {
                val size = minOf(cover.width, cover.height).takeIf { it > 0 } ?: return@post
                BookCover.buildDetailSnapshot(context, book, size) { bmp ->
                    cover.setImageBitmap(bmp)
                }?.let { cover.setImageBitmap(it) }
            }
            return
        }
        BookCover.load(context, path, sourceOrigin = book.getCoverSourceOrigin())
            .into(cover)
    }

    private fun switchMode(immersive: Boolean, showPause: Boolean) {
        val from = if (immersive) legacy else capsule
        val to = if (immersive) capsule else legacy
        // 退出胶囊前先记录它真实的展开状态：已自动收成封面时按钮本来是隐藏/0 透明度，
        // 不能在这里被 updateSize(false) 和后续动画重新显示成 100%。
        val exitingCapsule = !immersive
        val oldLegacyCompact = lastLegacyCompact ?: true
        val exitPauseAlpha = if (exitingCapsule &&
            binding.ivCapsulePause.visibility == View.VISIBLE
        ) binding.ivCapsulePause.alpha else 0f
        val exitStopAlpha = if (exitingCapsule &&
            binding.ivCapsuleStop.visibility == View.VISIBLE
        ) binding.ivCapsuleStop.alpha else 0f
        val exitPauseScaleX = if (exitPauseAlpha > 0f) binding.ivCapsulePause.scaleX else 0f
        val exitPauseScaleY = if (exitPauseAlpha > 0f) binding.ivCapsulePause.scaleY else 0f
        val exitStopScaleX = if (exitStopAlpha > 0f) binding.ivCapsuleStop.scaleX else 0f
        val exitStopScaleY = if (exitStopAlpha > 0f) binding.ivCapsuleStop.scaleY else 0f
        val exitPauseTx = if (exitPauseAlpha > 0f) binding.ivCapsulePause.translationX else 0f
        val exitStopTx = if (exitStopAlpha > 0f) binding.ivCapsuleStop.translationX else 0f

        modeAnimator?.cancel()
        collapseAnimator?.cancel()
        legacyAnimator?.cancel()
        val fromWidth = barWidth.takeIf { it > 0 } ?: bar.width
        val startLeft = bar.x
        // 进入胶囊时，长条是要退出的内容：在 updateSize/可见性切换前按当前真实布局采样中心点。
        val outgoingLegacyPins = if (immersive) captureLegacyFormPins(oldLegacyCompact) else emptyList()
        collapseAnimator = null
        collapsed = false
        capsuleExpanded = 1f
        immersiveMode = immersive
        updateSize(immersive)
        if (!immersive) {
            // 退出胶囊时只显示目标形态的内容，避免非目标形态的文字或按钮在交叉淡化中闪现。
            binding.ivPauseAloud.apply {
                visibility = if (showPause) View.VISIBLE else View.GONE
                alpha = 1f
            }
            longGroup.forEach {
                it.visibility = if (showPause) View.GONE else View.VISIBLE
                it.alpha = 1f
            }
        } else {
            // update() 已按目标态改过子控件可见性；进入胶囊时恢复退出前的长条形态再整组淡出。
            binding.ivPauseAloud.apply {
                visibility = if (oldLegacyCompact) View.VISIBLE else View.GONE
                alpha = 1f
            }
            longGroup.forEach {
                it.visibility = if (oldLegacyCompact) View.GONE else View.VISIBLE
                it.alpha = 1f
            }
        }
        val toWidth = barWidth
        val targetLeft = preferredBarLeft(toWidth, barHeight)
        // 开关开启且长条→胶囊时，暂停/X 从胶囊封面右缘随进度向右滑出到最终落点；
        // 只作用于按钮自身的渐显段，不恢复旧版多扣 capsuleRawLeft 造成的 28px 偏移。
        // 关闭时位移为 0，保持固定落点原地渐显。
        val capsuleRevealShift = if (immersive && toWidth < fromWidth &&
            prefs.getBoolean(PreferKey.readAloudControlsButtonSlide, false)
        ) {
            capsuleButtonSize / 2f + capsuleGap
        } else 0f
        if (exitingCapsule) {
            // 胶囊退出时保留它当前的展开程度；updateSize(false) 会重置这些属性，这里恢复。
            binding.ivCapsulePause.apply {
                visibility = if (exitPauseAlpha > 0f) View.VISIBLE else View.GONE
                alpha = exitPauseAlpha
                scaleX = exitPauseScaleX
                scaleY = exitPauseScaleY
                translationX = exitPauseTx
            }
            binding.ivCapsuleStop.apply {
                visibility = if (exitStopAlpha > 0f) View.VISIBLE else View.GONE
                alpha = exitStopAlpha
                scaleX = exitStopScaleX
                scaleY = exitStopScaleY
                translationX = exitStopTx
            }
        } else {
            binding.ivCapsulePause.visibility = View.VISIBLE
            binding.ivCapsuleStop.visibility = View.VISIBLE
            binding.ivCapsulePause.scaleX = 1f
            binding.ivCapsulePause.scaleY = 1f
            binding.ivCapsuleStop.scaleX = 1f
            binding.ivCapsuleStop.scaleY = 1f
            binding.ivCapsulePause.translationX = 0f
            binding.ivCapsuleStop.translationX = 0f
            binding.ivCapsulePause.alpha = 0f
            binding.ivCapsuleStop.alpha = 0f
        }
        from.isVisible = true
        to.isVisible = true
        from.alpha = 1f
        val incomingLong = !immersive && !showPause
        if (incomingLong) {
            // 长条进入时两个文字区各自等外框包住自己的实际内容后再淡入，避免整组等到最后才出现。
            to.alpha = 1f
            longGroup.forEach { it.alpha = 0f }
        } else {
            to.alpha = 0f
        }
        barFrameAnimating = true
        animatedBarLeft = targetLeft
        // 形态过渡期间临时裁剪子控件：内容可提前淡入/延后淡出，超出外框的部分由裁剪挡住，
        // 不再只能靠「完全包住才淡入」和「35% 就淡光」兜底；落定后恢复 false 容纳质感封面放大。
        bar.clipChildren = true
        // 进入胶囊停在最终落点；退出胶囊停在起始落点。容器自身居中偏移由布局回调按实际 left 扣除。
        animatedCapsuleScreenLeft = if (immersive) targetLeft else startLeft
        // 过渡期间让长条内容层按目标/退出形态的完整宽度布局，不随外框中间宽度压缩；
        // 长条内容层固定在进入终点或退出起点所在的完整矩形内，文字区裁剪规则保持原样。
        val legacyTransitionWidth = when {
            immersive -> if (oldLegacyCompact) barHeight else legacyLongWidth
            showPause -> barHeight
            else -> toWidth
        }
        val legacyScreenLeft = if (immersive) startLeft else targetLeft
        animatedLegacyScreenLeft = legacyScreenLeft
        legacy.translationX = legacyScreenLeft - startLeft
        lockLegacyTransitionWidth(legacyTransitionWidth)
        val targetLongPins = if (incomingLong) {
            longGroupFinalCenterPins(targetLeft, toWidth)
        } else {
            emptyList()
        }
        screenCenterPins = if (immersive) {
            outgoingLegacyPins
        } else if (showPause) {
            listOf(ScreenCenterPin(binding.ivPauseAloud, compactPauseCenterX(targetLeft)))
        } else {
            targetLongPins
        }
        val incomingLongStarts = if (incomingLong) {
            longGroupIncomingStarts(startLeft, fromWidth, targetLeft, toWidth)
        } else {
            emptyList()
        }
        transitionModeTarget = immersive to showPause
        transitionLegacyTarget = null
        modeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val progress = it.animatedValue as Float
                val rawProgress = (it.currentPlayTime.toFloat() / it.duration.coerceAtLeast(1L))
                    .coerceIn(0f, 1f)
                val shrinking = toWidth < fromWidth
                // 收缩时旧内容先淡掉，避免外框已经缩进去、字还留在框外；
                // 展开时新内容等外框接近目标宽度后再淡入，避免提前出现在背景范围外。
                val fromAlpha = if (shrinking) {
                    // 长条→胶囊时延后长条内容淡出，与胶囊淡入交叉，消除中间空框
                    if (immersive) smoothAlpha(1f - progress / .55f) else shrinkOutAlpha(progress)
                } else {
                    1f - progress
                }
                // 仅胶囊→长条时让叠加的播放/X 图标提前淡出，避免停在长条中心形成残影；
                // 封面所在的胶囊容器仍按原来的 fromAlpha 淡出，不跟着提前消失。
                val exitingCapsuleToLong = exitingCapsule && !showPause
                val exitButtonAlpha = if (exitingCapsuleToLong) {
                    shrinkOutAlpha(progress)
                } else {
                    fromAlpha
                }
                val toAlpha = if (shrinking) {
                    progress
                } else {
                    expandInAlpha(progress)
                }
                from.alpha = fromAlpha
                if (incomingLong) {
                    to.alpha = 1f
                    longGroup.forEachIndexed { index, view ->
                        // 胶囊→长条的文字淡入改用未减速的真实时间进度：
                        // 原先进度经过 DecelerateInterpolator，后段很快接近 1，导致安全起点后的
                        // 淡入被压缩在很短时间内；这里只调整透明度时间分布，不改外框几何动画。
                        view.alpha = expandInAlphaByRawTime(
                            rawProgress,
                            incomingLongStarts.getOrElse(index) { .82f },
                        )
                    }
                } else {
                    to.alpha = toAlpha
                }
                // 叠加层按钮脱离胶囊容器，alpha 需跟随胶囊组一起淡入淡出；
                // 退出时从记录的实际透明度开始，收起态保持 0 而不是突然出现。
                if (immersiveMode) {
                    binding.ivCapsulePause.alpha = toAlpha
                    binding.ivCapsuleStop.alpha = toAlpha
                } else {
                    binding.ivCapsulePause.alpha = exitPauseAlpha * exitButtonAlpha
                    binding.ivCapsuleStop.alpha = exitStopAlpha * exitButtonAlpha
                }
                val currentWidth = (fromWidth + (toWidth - fromWidth) * progress).roundToInt()
                val currentLeft = startLeft + (targetLeft - startLeft) * progress
                applyAnimatedBarFrame(currentWidth, currentLeft)
                legacy.translationX = legacyScreenLeft - currentLeft
                // 进入的控件停在最终落点，退出的控件停在起始落点：只让外框左右边缘伸缩，
                // 内部封面/暂停/X 不随宽度动画滑动，也不做整组缩放。
                val capsuleScreenLeft = if (immersiveMode) targetLeft else startLeft
                val capsuleRawLeft = capsuleLayoutLeft(currentWidth)
                capsule.translationX = capsuleScreenLeft - currentLeft - capsuleRawLeft
                if (immersiveMode) {
                    // 按钮是 bar 的直接子 View、不随胶囊容器居中：共用最终屏幕落点换算，
                    // 不扣 capsuleRawLeft，消除长条→胶囊途中 28px 相对位移。
                    val buttonsTx = capsuleScreenLeft - currentLeft
                    // 渐显期间从胶囊封面右缘向右滑入最终落点，缓出落定；其余路径 shift 为 0，不改原定位。
                    val revealT = ((progress - .15f) / .75f).coerceIn(0f, 1f)
                    val revealEase = 1f - (1f - revealT) * (1f - revealT)
                    val revealTx = -capsuleRevealShift * (1f - revealEase)
                    binding.ivCapsulePause.translationX = buttonsTx + revealTx
                    binding.ivCapsuleStop.translationX = buttonsTx + revealTx
                } else {
                    binding.ivCapsulePause.translationX = exitPauseTx + startLeft - currentLeft
                    binding.ivCapsuleStop.translationX = exitStopTx + startLeft - currentLeft
                }
                applyScreenCenterPins()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    finishSwitchMode(showPause)
                }

                override fun onAnimationCancel(animation: Animator) {
                    finishSwitchMode(showPause)
                }
            })
            start()
        }
    }

    private fun finishSwitchMode(showPause: Boolean) {
        barFrameAnimating = false
        bar.clipChildren = false
        animatedBarLeft = null
        animatedCapsuleScreenLeft = null
        animatedLegacyScreenLeft = null
        transitionModeTarget = null
        transitionLegacyTarget = null
        legacy.translationX = 0f
        restoreLegacyMatchParent()
        clearScreenCenterPins()
        if (!immersiveMode) settleLegacyCompact(showPause)
        legacy.isVisible = !immersiveMode
        capsule.isVisible = immersiveMode
        legacy.alpha = 1f
        capsule.alpha = 1f
        capsule.translationX = 0f
        binding.ivCapsulePause.translationX = 0f
        binding.ivCapsuleStop.translationX = 0f
        if (immersiveMode) {
            applyCapsuleExpansion()
        } else {
            binding.ivCapsulePause.visibility = View.GONE
            binding.ivCapsuleStop.visibility = View.GONE
            binding.ivCapsulePause.alpha = 1f
            binding.ivCapsuleStop.alpha = 1f
            applyBarSize(barWidth, barHeight)
        }
        position()
        if (immersiveMode) resetAutoCollapse()
    }

    private fun updateSize(immersive: Boolean) {
        val width = minOf(
            readAloudControlWidth(prefs).dpToPx(),
            (parent.width - 32.dpToPx()).coerceAtLeast(MIN_BAR_WIDTH.dpToPx()),
        )
        // 内容缩放基准是首版的实际控件宽度（用户宽度 288 × 0.74 = 213dp）：
        // 宽度恢复成用户全宽后，同样的实际宽度要对应同样的图标、字号，不能按 288 折算。
        val scale = width / (288f * BAR_LEGACY_SHRINK).dpToPx()
        // 首版高度取「用户宽度 ÷ 6」，长条实际显示宽度是「用户宽度 × 0.74」，
        // 所以外形是 4.44 : 1（288 → 213 × 48）；宽度恢复成用户全宽后，
        // 高度按同一外形放大（288 → 288 × 65），既不拉长也不压扁。
        // 宽度下限取 120dp：85dp 时按比例只有 19dp 高，装不下胶囊里最小 20dp 的封面与按钮
        val height = (width / BAR_LEGACY_SHRINK / BAR_LEGACY_DIVISOR).roundToInt().coerceAtLeast(1)
        fun scaled(dp: Float) = (dp.dpToPx() * scale).roundToInt()

        if (immersive) {
            val cover = (height - scaled(6f)).coerceAtLeast(20.dpToPx())
            val button = (height * .80f).roundToInt().coerceAtLeast(20.dpToPx())
            val gap = scaled(4f)
            capsuleCoverSize = cover
            // 收起态外框收成正圆（宽=高=height），封面 cover=height-6 四周各留 3dp 对称居中；
            // 容器内边距归零，展开态左缝由封面 marginStart 留，按钮 gap 跟随封面。
            capsuleCollapsedWidth = height
            capsuleExpandedWidth = capsuleCollapsedWidth + gap + button * 2 + gap
            capsuleButtonSize = button
            capsuleGap = gap
            capsule.updateLayoutParams<FrameLayout.LayoutParams> {
                this.width = capsuleExpandedWidth
                this.height = height
                this.gravity = android.view.Gravity.CENTER_HORIZONTAL
            }
            capsule.setPadding(0, 0, 0, 0)
            binding.ivCapsuleCover.apply {
                minimumWidth = 0
                minimumHeight = 0
                updateLayoutParams<LinearLayout.LayoutParams> {
                    this.width = cover
                    this.height = cover
                    marginStart = 0
                }
            }
            // 叠加层按钮：固定展开态尺寸与左边距，脱离胶囊流，动画帧内只做 alpha/scale/translationX，
            // 不再逐帧改 LP，避免整链每帧重 measure。
            val coverStartFull = 3.dpToPx()
            val pauseLeft = coverStartFull + cover + gap
            val stopLeft = pauseLeft + button + gap
            binding.ivCapsulePause.updateLayoutParams<FrameLayout.LayoutParams> {
                this.width = button
                this.height = button
                marginStart = pauseLeft
            }
            binding.ivCapsuleStop.updateLayoutParams<FrameLayout.LayoutParams> {
                this.width = button
                this.height = button
                marginStart = stopLeft
            }
            barHeight = height
            applyCapsuleExpansion()
        } else {
            // 叠加层按钮脱离胶囊容器，胶囊隐藏时不会连带收起；非沉浸模式下显式 GONE 并复位动画属性。
            binding.ivCapsulePause.apply {
                visibility = View.GONE
                alpha = 1f
                scaleX = 1f
                scaleY = 1f
                translationX = 0f
            }
            binding.ivCapsuleStop.apply {
                visibility = View.GONE
                alpha = 1f
                scaleX = 1f
                scaleY = 1f
                translationX = 0f
            }
            legacy.updateLayoutParams<FrameLayout.LayoutParams> {
                this.width = FrameLayout.LayoutParams.MATCH_PARENT
                this.height = height
            }
            val showPause = binding.ivPauseAloud.isVisible
            // 宽度直接用用户设置的总宽度，只显示暂停按钮时控件是正圆
            legacyLongWidth = width
            barWidth = if (showPause) height else width
            barHeight = height
            applyBarSize(barWidth, height)
            binding.ivPauseAloud.apply {
                minimumWidth = 0
                minimumHeight = 0
                updateLayoutParams { this.width = height; this.height = height }
                val padding = scaled(12f)
                setPadding(padding, padding, padding, padding)
            }
            // 外框两端对称留白 + 两个等权半区居中，使左右圆角到「图标+文字」的空白视觉一致；
            // 只显示暂停按钮时控件是正圆，暂停按钮本身已占满宽度，左右留白会把图标整体推到圆心右侧
            val inset = if (showPause) 0 else scaled(8f)
            legacy.setPaddingRelative(inset, 0, inset, 0)
            val compact = scale < .65f
            listOf(binding.llBackToSpeech, binding.llReadFromHere).forEach {
                it.minimumHeight = 0
                it.gravity = android.view.Gravity.CENTER
                it.updateLayoutParams { this.height = height }
                val padding = scaled(2f)
                it.setPaddingRelative(padding, 0, padding, 0)
            }
            listOf(binding.ivBackToSpeech, binding.ivReadFromHere).forEach {
                it.isVisible = !compact
                val icon = scaled(if (compact) 14f else 20f)
                it.updateLayoutParams { this.width = icon; this.height = icon }
            }
            binding.vBarDivider.updateLayoutParams {
                this.width = scaled(1f).coerceAtLeast(1)
                this.height = scaled(18f)
            }
            listOf(binding.tvBackToSpeech, binding.tvReadFromHere).forEach { text ->
                text.includeFontPadding = false
                text.updateLayoutParams<LinearLayout.LayoutParams> {
                    this.width = LinearLayout.LayoutParams.WRAP_CONTENT
                    weight = 0f
                    marginStart = if (compact) 0 else scaled(6f)
                    this.height = height
                }
                // 固定按控件尺寸一次计算字号；反复配置 AutoSize 会在切换/重建时累积缩小字号。
                TextViewCompat.setAutoSizeTextTypeWithDefaults(
                    text, TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE,
                )
                text.setTextSize(
                    TypedValue.COMPLEX_UNIT_PX,
                    ((if (compact) 19f else 14f) * scale *
                        context.resources.displayMetrics.density).coerceAtLeast(1f),
                )
            }
        }
    }

    private fun applyBarSize(width: Int, height: Int) {
        bar.updateLayoutParams<FrameLayout.LayoutParams> {
            this.width = width
            this.height = height
        }
        (bar.background as GradientDrawable).cornerRadius = height / 2f
    }

    private val longGroup: List<View>
        get() = listOf(binding.llBackToSpeech, binding.llReadFromHere, binding.vBarDivider)

    /** 长条内部形态就位：compact=true 仅留圆暂停键，false 显从此页/此处听长条。 */
    private fun settleLegacyCompact(compact: Boolean) {
        legacyAnimatingCompact = null
        clearScreenCenterPins()
        binding.ivPauseAloud.translationX = 0f
        longGroup.forEach { it.translationX = 0f }
        binding.ivPauseAloud.visibility = if (compact) View.VISIBLE else View.GONE
        longGroup.forEach { it.visibility = if (compact) View.GONE else View.VISIBLE }
        binding.ivPauseAloud.alpha = 1f
        longGroup.forEach { it.alpha = 1f }
        lastLegacyCompact = compact
    }

    /** 圆暂停键 ↔ 长条形态过渡：只让外框宽度变化，内部元素固定在进入终点或退出起点。 */
    private fun animateLegacyForm(targetCompact: Boolean, fromWidth: Int) {
        // 重复 update()（readAloudFollow/aloud_state 连发）会在动画刚起 3ms 后再次进入，
        // 此时 updateSize 已把 barWidth 改成目标宽度，若继续走会因 widthEq 直接落终态掐掉动画。
        // 目标形态相同的动画正在跑就直接忽略，不 cancel 也不 settle。
        if (legacyAnimator?.isRunning == true && legacyAnimatingCompact == targetCompact) {
            return
        }
        legacyAnimator?.cancel()
        legacyAnimatingCompact = null
        val toWidth = if (targetCompact) barHeight else legacyLongWidth
        if (fromWidth <= 0 || toWidth <= 0 || fromWidth == toWidth) {
            settleLegacyCompact(targetCompact)
            return
        }
        val startLeft = bar.x
        val targetLeft = preferredBarLeft(toWidth, barHeight)
        legacyAnimatingCompact = targetCompact
        val pauseBtn = binding.ivPauseAloud
        // 退出的控件按当前真实布局采样；进入的控件直接按目标形态的最终布局计算。
        val leavingPins = if (targetCompact) {
            longGroup.map { ScreenCenterPin(it, childCenterOnScreenX(it)) }
        } else {
            listOf(ScreenCenterPin(pauseBtn, childCenterOnScreenX(pauseBtn)))
        }
        val enteringPins: List<ScreenCenterPin>
        val incomingLongStarts: List<Float>
        if (targetCompact) {
            enteringPins = listOf(ScreenCenterPin(pauseBtn, compactPauseCenterX(targetLeft)))
            incomingLongStarts = emptyList()
        } else {
            // 测量最终长条布局时必须让暂停键退出占位，和落定后的长条布局一致。
            pauseBtn.visibility = View.GONE
            longGroup.forEach { it.visibility = View.VISIBLE }
            enteringPins = longGroupFinalCenterPins(targetLeft, toWidth)
            incomingLongStarts = longGroupIncomingStarts(startLeft, fromWidth, targetLeft, toWidth)
        }
        pauseBtn.visibility = View.VISIBLE
        longGroup.forEach { it.visibility = View.VISIBLE }
        if (targetCompact) {
            pauseBtn.alpha = 0f
            longGroup.forEach { it.alpha = 1f }
        } else {
            pauseBtn.alpha = 1f
            longGroup.forEach { it.alpha = 0f }
        }
        barFrameAnimating = true
        animatedBarLeft = targetLeft
        animatedCapsuleScreenLeft = null
        // 圆↔长条切换时，长条矩形始终在进入终点或退出起点一侧包住圆形暂停键与文字区。
        val legacyScreenLeft = if (targetCompact) startLeft else targetLeft
        animatedLegacyScreenLeft = legacyScreenLeft
        legacy.translationX = legacyScreenLeft - startLeft
        // 圆暂停键和长条文字会同时交叉淡化，内容层预留暂停键宽度，
        // 保证两个文字区在过渡期间也一直拿到最终长条宽度对应的空间，不依赖关闭裁剪。
        lockLegacyTransitionWidth(legacyLongWidth + barHeight)
        screenCenterPins = leavingPins + enteringPins
        transitionLegacyTarget = targetCompact
        transitionModeTarget = null
        legacyAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val p = it.animatedValue as Float
                val currentWidth = (fromWidth + (toWidth - fromWidth) * p).roundToInt()
                val currentLeft = startLeft + (targetLeft - startLeft) * p
                applyAnimatedBarFrame(currentWidth, currentLeft)
                legacy.translationX = legacyScreenLeft - currentLeft
                applyScreenCenterPins()
                if (targetCompact) {
                    pauseBtn.alpha = p
                    val outAlpha = shrinkOutAlpha(p)
                    longGroup.forEach { it.alpha = outAlpha }
                } else {
                    pauseBtn.alpha = 1f - p
                    longGroup.forEachIndexed { index, view ->
                        view.alpha = expandInAlpha(
                            p,
                            incomingLongStarts.getOrElse(index) { .82f },
                        )
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    finishLegacyForm(targetCompact)
                }
                override fun onAnimationCancel(animation: Animator) {
                    finishLegacyForm(targetCompact)
                }
            })
            start()
        }
    }

    private fun finishLegacyForm(targetCompact: Boolean) {
        barFrameAnimating = false
        animatedBarLeft = null
        animatedCapsuleScreenLeft = null
        animatedLegacyScreenLeft = null
        transitionModeTarget = null
        transitionLegacyTarget = null
        legacy.translationX = 0f
        restoreLegacyMatchParent()
        clearScreenCenterPins()
        settleLegacyCompact(targetCompact)
        position()
    }

    /** 收起成圆时把封面从左边 3dp 缝平移到与圆心重合所需的水平位移（px）。 */
    private fun capsuleCenterShift(): Float {
        if (barHeight <= 0 || capsuleCoverSize <= 0) return 0f
        return barHeight / 2f - (3.dpToPx() + capsuleCoverSize / 2f)
    }

    private fun applyCapsuleExpansion() {
        if (!immersiveMode) return
        val progress = capsuleExpanded
        val target = capsuleCollapsedWidth +
            ((capsuleExpandedWidth - capsuleCollapsedWidth) * progress).roundToInt()
        barWidth = target
        applyBarSize(target, barHeight)
        capsule.updateLayoutParams<FrameLayout.LayoutParams> { this.width = target }
        // 左缝全程恒定：外框从长条收窄成圆时封面贴着 3dp 左缝不动；收成圆后由收尾动画把封面平移到圆心。
        val settleCollapsed = collapsed && progress <= 0f
        capsule.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        val curGap = (capsuleGap * progress).roundToInt()
        val coverStart = 3.dpToPx()
        binding.ivCapsuleCover.updateLayoutParams<LinearLayout.LayoutParams> {
            marginStart = coverStart
        }
        // 叠加层按钮：LP 已固定在展开态，帧内只做透明度/缩放/平移跟随，不改 LP、不触发重测量。
        val coverStartFull = 3.dpToPx()
        val pauseLeftFull = coverStartFull + capsuleCoverSize + capsuleGap
        val stopLeftFull = pauseLeftFull + capsuleButtonSize + capsuleGap
        val curButtonW = (capsuleButtonSize * progress).roundToInt()
        val curPauseLeft = coverStart + capsuleCoverSize + curGap
        val curStopLeft = curPauseLeft + curButtonW + curGap
        val btnScale = progress.coerceAtLeast(0f)
        // 图标透明只改 alpha 曲线：平方后更早变淡，避免收缩前半段仍像全黑；
        // 缩放仍单独使用 progress，不改展开/收缩动画。
        val btnAlpha = progress.coerceIn(0f, 1f).let { it * it }
        binding.ivCapsulePause.visibility = if (settleCollapsed) View.GONE else View.VISIBLE
        binding.ivCapsuleStop.visibility = if (settleCollapsed) View.GONE else View.VISIBLE
        if (settleCollapsed) {
            // 收起终态按钮不占位，复位动画属性，避免残留偏移/缩放
            binding.ivCapsulePause.apply {
                alpha = 0f; isClickable = false; translationX = 0f; scaleX = 0f; scaleY = 0f
            }
            binding.ivCapsuleStop.apply {
                alpha = 0f; isClickable = false; translationX = 0f; scaleX = 0f; scaleY = 0f
            }
        } else {
            binding.ivCapsulePause.apply {
                alpha = btnAlpha
                isClickable = progress > .5f
                translationX = (curPauseLeft - pauseLeftFull).toFloat()
                scaleX = btnScale
                scaleY = btnScale
            }
            binding.ivCapsuleStop.apply {
                alpha = btnAlpha
                isClickable = progress > .5f
                translationX = (curStopLeft - stopLeftFull).toFloat()
                scaleX = btnScale
                scaleY = btnScale
            }
        }
        // capsuleExpanded: 1=展开, 0=收起；collapse 1=收起, 0=展开
        // 质感开启：收起过程封面等比放大到与外圈等大，外圈底色渐透；质感关闭：封面不放大、底色保留
        val collapse = 1f - progress
        val quality = AppConfig.qualityVisual
        val coverScale = if (quality && capsuleCoverSize > 0) {
            1f + (barHeight.toFloat() / capsuleCoverSize - 1f) * collapse
        } else 1f
        binding.ivCapsuleCover.scaleX = coverScale
        binding.ivCapsuleCover.scaleY = coverScale
        // 收尾段跟外框同一个 progress 走：速度比恒定，与收缩同时减速落定，不再单独起动画。
        val centerTail = ((CAPSULE_CENTER_TAIL_START - progress) / CAPSULE_CENTER_TAIL_START)
            .coerceIn(0f, 1f)
        binding.ivCapsuleCover.translationX = capsuleCenterShift() * centerTail
        if (quality) {
            // 底色已是不透明定死色：仅质感开启时按收起进度压 drawable alpha；老分支颜色透明度由 setColor 承担，不重复叠
            val bgAlpha = (progress * capsuleOpacity * 255).roundToInt()
            (bar.background as? GradientDrawable)?.alpha = bgAlpha.coerceIn(0, 255)
        }
    }

    /** 动画端点落终态：收起成圆后按钮 GONE 不占位；展开态按钮 VISIBLE。封面左缝与重力全程不变，不做离散切换。 */
    private fun applyCapsuleSettled() {
        if (!immersiveMode) return
        val vis = if (collapsed) View.GONE else View.VISIBLE
        binding.ivCapsulePause.visibility = vis
        binding.ivCapsuleStop.visibility = vis
    }

    private fun resetAutoCollapse() {
        bar.removeCallbacks(autoCollapse)
        if (BaseReadAloudService.immersiveListenActive) return
        if (immersiveMode && bar.isVisible && !dragging) {
            bar.postDelayed(autoCollapse, 3000L)
        }
    }

    private fun animateCollapse(targetCollapsed: Boolean) {
        if (!immersiveMode) return
        collapsed = targetCollapsed
        val end = if (targetCollapsed) 0f else 1f
        collapseAnimator?.cancel()
        // 先按起点几何落一次：展开方向从收起终态恢复按钮 VISIBLE+靠左，避免首帧前仍停在 GONE
        applyCapsuleExpansion()
        collapseAnimator = ValueAnimator.ofFloat(capsuleExpanded, end).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                if (!immersiveMode) return@addUpdateListener
                capsuleExpanded = it.animatedValue as Float
                applyCapsuleExpansion()
                position()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    applyCapsuleSettled()
                    // 已经收起成圆就停表，避免每几秒空跑一次从圆到圆的收起动画
                    if (targetCollapsed) bar.removeCallbacks(autoCollapse) else resetAutoCollapse()
                }
                override fun onAnimationCancel(animation: Animator) {
                    applyCapsuleSettled()
                }
            })
            start()
        }
    }

    fun onMovement(percentOfPage: Float) {
        if (!BaseReadAloudService.isRun || ReadAloud.followReadAloudPosition || menuVisible || hidden ||
            !prefs.getBoolean(PreferKey.readAloudControlsAutoHide, false) || percentOfPage <= 0f
        ) return
        movement += percentOfPage
        if (movement >= prefs.getInt(PreferKey.readAloudControlsThreshold, 100).coerceIn(10, 500)) {
            hidden = true
            refresh()
        }
    }

    fun reveal(resetPosition: Boolean = false) {
        hidden = false
        movement = 0f
        if (resetPosition) prefs.edit().remove(PreferKey.readAloudControlsX)
            .remove(PreferKey.readAloudControlsY).apply()
        refresh()
    }

    private fun safeBounds(
        controlWidth: Int = bar.width,
        controlHeight: Int = bar.height,
    ): FloatArray {
        val insets = ViewCompat.getRootWindowInsets(parent)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val left = (insets?.left ?: 0).toFloat()
        val top = (insets?.top ?: 0).toFloat()
        return floatArrayOf(
            left, top,
            (parent.width - (insets?.right ?: 0) - controlWidth).toFloat().coerceAtLeast(left),
            (parent.height - (insets?.bottom ?: 0) - controlHeight).toFloat().coerceAtLeast(top),
        )
    }

    private fun preferredBarLeft(width: Int, height: Int): Float {
        val (left, _, right, _) = safeBounds(width, height)
        val dock = prefs.getBoolean(PreferKey.readAloudControlsDock, false)
        // Keep the last manually chosen position when dragging is disabled.
        var x = prefs.getFloat(PreferKey.readAloudControlsX, .5f)
        x = if (x.isFinite()) x.coerceIn(0f, 1f) else .5f
        if (dock) x = if (x < .5f) 0f else 1f
        return left + (right - left) * x
    }

    private fun position() {
        if (positionFrozen || barFrameAnimating) return
        // 展开/收起时会先改目标宽高、后触发重排版；定位必须按目标尺寸算，
        // 否则会拿上一帧的旧宽度把控件（及返回动画落点）摆错再被下一次定位拉回去。
        val targetWidth = if (barWidth > 0) barWidth else bar.width
        val targetHeight = if (barHeight > 0) barHeight else bar.height
        if (targetWidth == 0 || parent.height == 0 || dragging) return
        val (_, top, _, bottom) = safeBounds(targetWidth, targetHeight)
        val y = prefs.getFloat(PreferKey.readAloudControlsY, -1f)
        bar.x = preferredBarLeft(targetWidth, targetHeight)
        bar.y = if (y.isFinite() && y >= 0f) top + (bottom - top) * y.coerceIn(0f, 1f)
        else (bottom - 24.dpToPx()).coerceAtLeast(top)
    }

    /** 动画帧设置外框宽度和屏幕左边缘：补偿根布局居中重排带来的半宽差，避免只有一侧边缘在动。 */
    private fun applyAnimatedBarFrame(width: Int, left: Float) {
        animatedBarLeft = left
        val oldLeft = bar.left.toFloat()
        val oldWidth = bar.width
        applyBarSize(width, barHeight)
        val nextLayoutLeft = oldLeft + (oldWidth - width) / 2f
        bar.translationX = left - nextLayoutLeft
    }

    /** 胶囊容器在外框中水平居中，宽度小于外框时自身 layout.left 会多出半宽差。 */
    private fun capsuleLayoutLeft(currentWidth: Int): Float {
        val lpWidth = capsule.layoutParams?.width ?: capsule.width
        val containerWidth = if (lpWidth > 0) lpWidth else capsule.width
        if (containerWidth <= 0) return capsule.left.toFloat()
        return (currentWidth - containerWidth).coerceAtLeast(0) / 2f
    }

    /** 当前已经布局完成的长条子控件在父窗口坐标系里的水平中心。 */
    private fun childCenterOnScreenX(view: View): Float {
        return bar.x + legacy.x + view.x + view.width / 2f
    }

    /** 进入形态切换前，按退出态的真实布局采样：圆暂停只采暂停键，长条采三个内部元素。 */
    private fun captureLegacyFormPins(compact: Boolean): List<ScreenCenterPin> {
        return if (compact) {
            listOf(ScreenCenterPin(binding.ivPauseAloud, childCenterOnScreenX(binding.ivPauseAloud)))
        } else {
            longGroup.map { ScreenCenterPin(it, childCenterOnScreenX(it)) }
        }
    }

    /** 形态过渡每帧/每次重排后，把需要保持不动的元素重新钉回固定屏幕中心。 */
    private fun applyScreenCenterPins() {
        if (screenCenterPins.isEmpty()) return
        val base = bar.x + legacy.x
        screenCenterPins.forEach { pin ->
            val view = pin.view
            view.translationX = pin.centerX - (base + view.left + view.width / 2f)
        }
    }

    private fun clearScreenCenterPins() {
        screenCenterPins.forEach { it.view.translationX = 0f }
        screenCenterPins = emptyList()
    }

    /** 单留圆暂停键时，它占满整个正圆外框，最终中心在目标左边界加半个直径处。 */
    private fun compactPauseCenterX(targetLeft: Float): Float {
        return targetLeft + barHeight / 2f
    }

    /**
     * 长条最终态（暂停键隐藏、两个等权文字区）下三个内部元素的屏幕中心。
     * 直接按目标宽度跑一次 LinearLayout 的实际测量/布局，兼容字号、RTL、宽度变化后的权重分配。
     */
    private fun longGroupFinalCenterPins(targetLeft: Float, targetWidth: Int): List<ScreenCenterPin> {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(barHeight, View.MeasureSpec.EXACTLY)
        legacy.measure(widthSpec, heightSpec)
        legacy.layout(0, 0, legacy.measuredWidth, legacy.measuredHeight)
        return longGroup.map { view ->
            ScreenCenterPin(view, targetLeft + view.left + view.width / 2f)
        }
    }

    /**
     * 长条展开进入时，按每个内部元素在最终布局里的实际可见范围，计算外框刚好包住它的进度。
     * 这样文字不用统一等到 82% 才淡入，也不会在包住之前先露到外框外。
     */
    private fun longGroupIncomingStarts(
        startLeft: Float,
        fromWidth: Int,
        targetLeft: Float,
        targetWidth: Int,
    ): List<Float> {
        val startRight = startLeft + fromWidth
        val targetRight = targetLeft + targetWidth

        fun revealStart(contentLeft: Float, contentRight: Float): Float {
            val contentScreenLeft = targetLeft + contentLeft
            val contentScreenRight = targetLeft + contentRight
            var progress = 0f
            if (startLeft > contentScreenLeft) {
                val distance = startLeft - targetLeft
                if (distance > 0f) {
                    progress = maxOf(progress, (startLeft - contentScreenLeft) / distance)
                }
            }
            if (startRight < contentScreenRight) {
                val distance = targetRight - startRight
                if (distance > 0f) {
                    progress = maxOf(progress, (contentScreenRight - startRight) / distance)
                }
            }
            return progress.coerceIn(0f, .70f)
        }

        fun cellRevealStart(cell: ViewGroup, vararg children: View): Float? {
            if (cell.visibility != View.VISIBLE) return null
            var left = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            children.forEach { child ->
                if (child.visibility == View.VISIBLE) {
                    val childLeft = (cell.left + child.left).toFloat()
                    val childRight = (cell.left + child.right).toFloat()
                    if (childLeft < left) left = childLeft
                    if (childRight > right) right = childRight
                }
            }
            if (left > right) return null
            // 只要求外框包住内容中间 60%，边缘由过渡期 clipChildren 裁掉，
            // 让字项随外框展开逐步露出，而不是等外框几乎停住才在末尾冒出来。
            val inset = (right - left) * .2f
            return revealStart(left + inset, right - inset)
        }

        val leftStart = maxOf(
            cellRevealStart(
                binding.llBackToSpeech,
                binding.ivBackToSpeech,
                binding.tvBackToSpeech,
            ) ?: .70f,
            .3f,
        )
        val rightStart = maxOf(
            cellRevealStart(
                binding.llReadFromHere,
                binding.ivReadFromHere,
                binding.tvReadFromHere,
            ) ?: .70f,
            .3f,
        )
        val dividerStart = maxOf(
            revealStart(binding.vBarDivider.left.toFloat(), binding.vBarDivider.right.toFloat()),
            leftStart,
            rightStart,
        )
        return listOf(leftStart, rightStart, dividerStart)
    }

    /** 形态过渡期间固定长条内容层布局宽度，避免文字区随外框中间宽度重排、依赖裁剪兜底。 */
    private fun lockLegacyTransitionWidth(width: Int) {
        legacy.updateLayoutParams<FrameLayout.LayoutParams> {
            this.width = width
            this.height = barHeight
        }
    }

    private fun smoothAlpha(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** 收缩时让即将被外框甩在后面的旧内容提前淡出。 */
    private fun shrinkOutAlpha(progress: Float): Float {
        return smoothAlpha(1f - progress / .35f)
    }

    /** 展开时从安全起点开始淡入新内容，避免提前出现在背景外，也避免等到最后才突然出现。 */
    private fun expandInAlpha(progress: Float, start: Float = .82f): Float {
        val range = (1f - start).coerceAtLeast(.01f)
        return smoothAlpha((progress - start) / range)
    }

    /**
     * 胶囊→长条的文字淡入按原始时间进度计算。
     * DecelerateInterpolator 的进度是 1-(1-t)^2，先把几何进度起点换算回原始时间起点，
     * 再在剩余时间内平滑淡入，避免文字集中在外框动画尾部突然出现。
     */
    private fun expandInAlphaByRawTime(rawProgress: Float, startProgress: Float): Float {
        val remaining = (1f - startProgress).coerceIn(0f, 1f)
        val startRaw = 1f - kotlin.math.sqrt(remaining)
        val range = (1f - startRaw).coerceAtLeast(.01f)
        return smoothAlpha((rawProgress - startRaw) / range)
    }

    private fun restoreLegacyMatchParent() {
        legacy.updateLayoutParams<FrameLayout.LayoutParams> {
            this.width = FrameLayout.LayoutParams.MATCH_PARENT
            this.height = barHeight
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun onTouch(view: View, event: MotionEvent): Boolean {
        if (!prefs.getBoolean(PreferKey.readAloudControlsDrag, false)) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) resetAutoCollapse()
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                initialX = bar.x
                initialY = bar.y
                dragging = false
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                val slop = ViewConfiguration.get(context).scaledTouchSlop
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                    dragging = true
                    MotionEvent.obtain(event).run {
                        action = MotionEvent.ACTION_CANCEL
                        view.onTouchEvent(this)
                        recycle()
                    }
                }
                if (dragging) {
                    parent.requestDisallowInterceptTouchEvent(true)
                    val (left, top, right, bottom) = safeBounds()
                    bar.x = (initialX + dx).coerceIn(left, right)
                    bar.y = (initialY + dy).coerceIn(top, bottom)
                }
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    val (left, top, right, bottom) = safeBounds()
                    val x = (bar.x - left) / (right - left).coerceAtLeast(1f)
                    val y = (bar.y - top) / (bottom - top).coerceAtLeast(1f)
                    prefs.edit().putFloat(PreferKey.readAloudControlsX, x)
                        .putFloat(PreferKey.readAloudControlsY, y).apply()
                }
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                position()
                resetAutoCollapse()
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                position()
                resetAutoCollapse()
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) resetAutoCollapse()
        // Keep native click/long-click handling; the cancellation above suppresses both when dragged.
        view.onTouchEvent(event)
        return true
    }

    fun save() = Bundle().apply { putBoolean("hidden", hidden); putFloat("movement", movement) }

    fun restore(state: Bundle?) {
        hidden = state?.getBoolean("hidden") ?: false
        movement = state?.getFloat("movement") ?: 0f
        running = BaseReadAloudService.isRun
        wasFollowing = ReadAloud.followReadAloudPosition
    }

    /** 共享元素转场期间冻结封面旋转，转场结束后再恢复，避免与转场动画同时驱动角度。 */
    fun pauseRotationForTransition() {
        followEnabled = true
        capsuleRotation.setSuspended(true)
    }

    fun resumeRotation() {
        // 恢复旋转时必须先关掉跟随，否则下一帧又把角度写回退出角，看起来就是停住不动
        followEnabled = false
        followingImmersive = false
        capsuleRotation.setSuspended(false)
    }

    /**
     * 共享元素返回：转场一开始就让小封面从当前角度继续转。
     * 进入时是源端（小封面）冻结、目标端（大封面）已经在跑；返回要对称——
     * 源端（大封面）冻结保证飞行画面稳，接收端（小封面）必须已经在跑，
     * 否则落点撤掉 GhostView 后它是静止的，要等落定回调才起转，看起来就是停一下。
     */
    fun resumeRotationForSharedReturn() {
        // 必须先关跟随：跟随每帧 setAngle，会把刚起转的动画 cancel 再重启，等于把它拽在退出角上不动
        followEnabled = false
        followingImmersive = false
        // 解除转场冻结；sync() 内部按「播放中 + 旋转开关」决定起不起转
        capsuleRotation.setSuspended(false)
    }

    fun setCoverRotationAngle(angle: Float) = capsuleRotation.setAngle(angle)

    /**
     * 进入沉浸听书（菜单入口，无共享元素）时挂起浮窗封面旋转：
     * 浮窗在后台完全不可见，转出来的角度也用不到——退出时由 ghost 或共享元素统一接管角度。
     */
    fun suspendRotation() {
        followEnabled = false
        followingImmersive = false
        capsuleRotation.setSuspended(true)
    }

    private var coverReturnToken = 0

    /** 返回前把胶囊一次展开到位：返回过渡一开始所有控件就在位，不补播展开动画。 */
    fun prepareCapsuleForReturn() {
        transitionPending = false
        if (!immersiveMode) return
        collapseAnimator?.cancel()
        collapseAnimator = null
        collapsed = false
        capsuleExpanded = 1f
        applyCapsuleExpansion()
        position()
        bar.removeCallbacks(autoCollapse)
    }

    /** 小封面圆心（相对 parent）：用不旋转的控件位置加封面布局坐标算，角度变化不影响圆心。 */
    private fun coverCenterOnScreen(): FloatArray {
        val cover = binding.ivCapsuleCover
        val parentPos = intArrayOf(0, 0)
        parent.getLocationOnScreen(parentPos)
        val barPos = intArrayOf(0, 0)
        bar.getLocationOnScreen(barPos)
        return floatArrayOf(
            barPos[0] - parentPos[0] + cover.x + cover.width / 2f,
            barPos[1] - parentPos[1] + cover.y + cover.height / 2f,
            cover.width.toFloat(),
            cover.height.toFloat(),
        )
    }

    /**
     * 进入沉浸听书后（阅读页已被完全盖住）把胶囊展开到位：
     * 返回时宽度与封面圆心保持这套值，共享元素采样的目标才等于落定位置。
     */
    fun ensureExpandedForImmersive() {
        if (!immersiveMode) return
        if (!collapsed && capsuleExpanded >= 1f) {
            position()
            return
        }
        val before = coverCenterOnScreen()
        collapseAnimator?.cancel()
        collapseAnimator = null
        collapsed = false
        capsuleExpanded = 1f
        updateSize(true)
        applyCapsuleExpansion()
        // 展开会改宽度，按封面圆心对齐，保证返回时的落点就是进入时的圆心
        val after = coverCenterOnScreen()
        bar.x += before[0] - after[0]
        bar.y += before[1] - after[1]
    }

    /**
     * 过渡已结束（共享元素回调或兜底超时）：解冻、对齐一次并开始收起计时，
     * 然后立刻按当前角度续转，转速与原来一致。
     */
    fun onReturnSettled() {
        positionFrozen = false
        returnCoverWaiting = false
        bar.alpha = 1f
        followingImmersive = false
        // 顺序很关键：先从当前角度把旋转续上，再重排位置；
        // 反过来的话重排那一两帧角度是静止的，看起来就是停一下才开始转
        resumeRotation()
        position()
        if (immersiveMode) scheduleAutoCollapseAfterReturn()
    }

    /**
     * 从沉浸听书返回正文：控件立刻展开到位（不播展开动画），这里只冻结位置。
     * 复旋与收起计时统一由落定（[onReturnSettled]）负责——它由过渡结束回调或兜底触发，
     * 不用固定时长去猜过渡什么时候走完。
     */
    fun onReturnFromImmersive() {
        transitionPending = false
        if (!immersiveMode) {
            resumeRotation()
            return
        }
        prepareCapsuleForReturn()
        // 过渡期间不再重排：位置由过渡开始时的采样决定，中途变化会"多走一点再弹回"
        positionFrozen = true
        bar.removeCallbacks(autoCollapse)
    }

    /** 过渡结束立即开始自动收起计时。 */
    private fun startAutoCollapseCountdown() {
        bar.removeCallbacks(autoCollapse)
        if (!immersiveMode || !bar.isVisible || dragging) return
        if (BaseReadAloudService.immersiveListenActive) return
        bar.postDelayed(autoCollapse, 3000L)
    }

    /** 返回落定后的计时：已确认回到正文前台，不再受沉浸标记影响。 */
    private fun scheduleAutoCollapseAfterReturn() {
        bar.removeCallbacks(autoCollapse)
        if (immersiveMode && bar.isVisible && !dragging) {
            bar.postDelayed(autoCollapse, 3000L)
        }
    }

    /**
     * 从菜单入口进入沉浸页没有进入共享元素；若返回时沉浸胶囊可见，
     * 用临时圆形封面把大封面缩放移动回小封面，补足退出过渡。
     */
    fun animateCoverReturn(bounds: IntArray, angle: Float) {
        if (bounds.size != 4 || bounds[2] <= 0 || bounds[3] <= 0 || !bar.isAttachedToWindow) {
            // 缩回动画起不来就没有 onAnimationEnd：直接按落定处理，
            // 否则位置一直冻结、旋转也一直挂着不转
            onReturnSettled()
            return
        }
        val token = ++coverReturnToken
        // 先撤掉上一轮仍可能存在的返回动画（其落定回调会复位冻结状态），再进入本轮等待
        returnCoverAnimator?.cancel()
        returnCoverWaiting = true
        // 展开布局完成前先隐藏控件，避免返回首帧先在旧位置闪一下
        bar.alpha = 0f
        // Expanding the capsule requests layout. Use the final position after layout.
        bar.doOnPreDraw {
            if (token == coverReturnToken && immersiveMode && bar.isShown) {
                // 无共享元素路径：展开后的布局已就位，按新宽度重新定位一次再冻结采样，
                // 避免根布局居中导致展开后整体偏移半个宽度差
                positionFrozen = false
                position()
                positionFrozen = true
                returnCoverWaiting = false
                startCoverReturn(bounds, angle)
            } else if (token == coverReturnToken) {
                onReturnSettled()
            }
        }
    }

    private fun startCoverReturn(bounds: IntArray, angle: Float) {
        val cover = binding.ivCapsuleCover
        if (!cover.isShown || cover.width <= 0 || cover.height <= 0) {
            onReturnSettled()
            return
        }
        returnCoverAnimator?.cancel()
        val parentPos = intArrayOf(0, 0)
        parent.getLocationOnScreen(parentPos)
        val startSize = minOf(bounds[2], bounds[3]).toFloat()
        val startX = bounds[0] - parentPos[0] + (bounds[2] - startSize) / 2f
        val startY = bounds[1] - parentPos[1] + (bounds[3] - startSize) / 2f
        // 终点按「落点小控件的圆直径」算，再补回描边把图片挤掉的量：
        // 描边不叠加、照旧画在内侧（每边 inset 掉 borderWidth-1），
        // 补上之后 ghost 里的真实图片在落点正好等于小封面的图片直径，之后不再变
        val borderPx = if (AppConfig.qualityVisual) 0 else 2.dpToPx()
        // 质感分支按展开后封面的实际显示直径落点（收起时放大的只是 scale，展开态回到原始封面尺寸，
        // 不再取外框高度，避免替身到外框大小后撤掉又缩回真实封面）；老分支按 LP 直径补描边内缩
        val endSize = if (AppConfig.qualityVisual) {
            minOf(cover.width * cover.scaleX, cover.height * cover.scaleY).coerceAtLeast(1f)
        } else {
            minOf(cover.width, cover.height) + 2f * (borderPx - 1f).coerceAtLeast(0f)
        }
        // 圆心用不旋转的控件位置算：小封面在转，直接取它旋转后的原点会偏一个半径
        val center = coverCenterOnScreen()
        val ghost = CircleImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageDrawable(cover.drawable?.constantState?.newDrawable(resources) ?: cover.drawable)
            layout(0, 0, startSize.roundToInt(), startSize.roundToInt())
            x = startX
            y = startY
            // 大封面的主题色描边：全程 2dp 可见，缩到后半程再平滑淡掉
            borderColor = ThemeStore.accentColor(context)
            borderWidth = borderPx
            contentRotation = angle
        }
        val overlay = parent.overlay
        overlay.add(ghost)
        returnGhostView = ghost
        bar.alpha = 1f
        cover.alpha = 0f
        // 整条控件保持可见：圆封面向下缩回时按钮已经在位，不再最后才淡入
        // 缩回动画期间只锁定小封面角度，不打开跟随：ghost 的角度由退出时一次性带入，
        // 全程固定不再变，不需要每帧去追沉浸页的角度
        capsuleRotation.setSuspended(true)
        // 小封面此刻已不可见：先把它的角度搬成大封面退出时的角度，
        // 之后 ghost 全程保持这个角度、落点也不再改角度，
        // 落点那一帧就不会再出现"角度回去一点又转回来"
        setCoverRotationAngle(angle)
        // 只改 ghost 自己的尺寸与位置（它是 overlay 里的独立 View，不参与正文排版）：
        // 若用 scale 缩放，2dp 描边会一起缩到 0.15dp，等于途中就没了
        val startCenterX = startX + startSize / 2f
        val startCenterY = startY + startSize / 2f
        val endCenterX = center[0]
        val endCenterY = center[1]
        returnCoverAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                val size = startSize + (endSize - startSize) * t
                val side = size.roundToInt().coerceAtLeast(1)
                if (ghost.width != side) ghost.layout(0, 0, side, side)
                ghost.x = startCenterX + (endCenterX - startCenterX) * t - size / 2f
                ghost.y = startCenterY + (endCenterY - startCenterY) * t - size / 2f
                // 只转圆内图像：View 旋转会改包围盒，缩回末段看着就是"跳一下"
                // 角度全程固定在开头设好的 angle，中途与落点都不再改，
                // 两个圆的角度天然相等，就不会有方向倒转的回摆
                // 描边前半程不动，后半程平滑淡到 0，落点那一帧正好没有描边
                ghost.borderAlpha = coverBorderFadeAlpha(t)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    overlay.remove(ghost)
                    if (returnGhostView === ghost) returnGhostView = null
                    cover.alpha = 1f
                    returnCoverAnimator = null
                    // 缩回到位即视为落定：解冻位置、对齐一次并开始收起计时
                    onReturnSettled()
                }
            })
        }
        returnCoverAnimator?.start()
    }

    /** 取消尚未开始或进行中的返回动画，并解除位置冻结与临时隐藏。 */
    private fun cancelCoverReturn() {
        coverReturnToken++
        returnCoverAnimator?.cancel()
        if (returnCoverWaiting) {
            returnCoverWaiting = false
            positionFrozen = false
            bar.alpha = 1f
        }
    }

    fun dispose() {
        cancelCoverReturn()
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        bar.removeOnLayoutChangeListener(layoutListener)
        parent.removeOnLayoutChangeListener(layoutListener)
        bar.removeCallbacks(autoCollapse)
        bar.removeCallbacks(followImmersiveAngle)
        modeAnimator?.cancel()
        collapseAnimator?.cancel()
        legacyAnimator?.cancel()
        returnGhostView = null
        capsuleRotation.dispose()
    }
}

/** 控件宽度与高度的比例：宽度变化时高度等比跟随，避免长条被拉扁。 */
/** 首版长条宽度相对用户设置值的收窄系数，和下面的除数一起决定控件外形。 */
private const val BAR_LEGACY_SHRINK = .74f
/** 首版高度取「用户宽度 ÷ 6」，配合收窄系数即 4.44 : 1 的外形。 */
private const val BAR_LEGACY_DIVISOR = 6f
/** 最小宽度：再窄的话按比例算出的高度放不下胶囊里 20dp 的封面与按钮。 */
private const val MIN_BAR_WIDTH = 120
/** 默认宽度 196dp，不把长条一路撑到 288dp。 */
private const val DEFAULT_BAR_WIDTH = 196
/** 收缩进度进入该阈值后的尾段（Decelerate 下约最后 37ms）同步把封面滑到圆心。 */
private const val CAPSULE_CENTER_TAIL_START = 0.98f

internal fun readAloudControlWidth(prefs: SharedPreferences): Int = prefs.getInt(
    PreferKey.readAloudControlsWidth,
    if (prefs.contains(PreferKey.readAloudControlsSize)) {
        // 老版本只调过尺寸档位：沿用「档位 × 6」换算，保持原有观感
        prefs.getInt(PreferKey.readAloudControlsSize, 48).coerceIn(48, 72) * 6
    } else {
        DEFAULT_BAR_WIDTH
    },
).coerceIn(MIN_BAR_WIDTH, 432)

/** Floating controls hide only while actively dragging or covered by a menu, not when drag-seek is idle. */
internal fun readAloudControlsVisible(
    running: Boolean,
    following: Boolean,
    activeDrag: Boolean,
    menuVisible: Boolean,
    hidden: Boolean,
    pauseEnabled: Boolean,
    positionEnabled: Boolean,
): Boolean = ReadAloudBarVisibility.shouldShow(
    running, following, menuVisible || activeDrag, pauseEnabled, positionEnabled,
) && !hidden

/** Opacity belongs to the surface; labels, icons and the original outline remain legible. */
internal fun applyReadAloudControlStyle(
    root: View,
    icons: List<ImageView>,
    labels: List<TextView>,
    divider: View,
    background: Int,
    foreground: Int,
    opacityPercent: Int,
    strokeWidth: Int,
    eInk: Boolean,
) {
    root.alpha = 1f
    // elevation 不在此清零：交回 applyControlStyle 统一管（质感 8dp、老分支 0），
    // 否则这里会把胶囊阴影 elevation 清成 0，投影画不出来。
    (root.background.mutate() as GradientDrawable).apply {
        setColor(ColorUtils.withAlpha(background, opacityPercent.coerceIn(0, 100) / 100f))
        setStroke(strokeWidth, ColorUtils.withAlpha(foreground, if (eInk) 1f else .25f))
    }
    icons.forEach { it.setColorFilter(foreground) }
    labels.forEach { it.setTextColor(foreground) }
    divider.setBackgroundColor(ColorUtils.withAlpha(foreground, .3f))
}
