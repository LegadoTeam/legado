package io.legado.app.ui.book.audio

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.addCallback
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import android.transition.ChangeBounds
import android.transition.TransitionSet
import com.bumptech.glide.Glide
import com.dirror.lyricviewx.LyricUtil
import com.dirror.lyricviewx.OnPlayClickListener
import com.dirror.lyricviewx.R as LyricR
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.constant.Theme
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.replaceBookAfterSourceChange
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.help.CoverRotationController
import io.legado.app.help.coverBorderFadeAlpha
import io.legado.app.help.coverBoundsOnScreenWithoutRotation
import io.legado.app.help.book.removeType
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.theme.ThemeStore.Companion.accentColor
import io.legado.app.model.AudioPlay
import io.legado.app.model.BookCover
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.model.SourceCallBack
import io.legado.app.service.AudioPlayService
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.SourceChangeResume
import io.legado.app.service.resolveSourceChangeResume
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.audio.quality.QualitySpeedSheet
import io.legado.app.ui.book.audio.quality.QualityTimerSheet
import io.legado.app.ui.book.audio.quality.QualityUi
import io.legado.app.ui.book.changesource.ChangeBookSourceDialog
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.entities.TextParagraph
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.login.SourceLoginActivity
import io.legado.app.ui.book.toc.TocActivityResult
import io.legado.app.ui.widget.dialog.SleepTimerDialog
import io.legado.app.ui.widget.seekbar.SeekBarChangeListener
import io.legado.app.utils.StartActivityContract
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.dpToPx
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.gone
import io.legado.app.utils.invisible
import io.legado.app.utils.observeEvent
import io.legado.app.utils.observeEventSticky
import io.legado.app.utils.postEvent
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.sendToClip
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.views.onLongClick
import java.util.Locale
import java.lang.reflect.Field
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 正文朗读的沉浸听书界面。
 * 复用音频听书界面的布局与交互，但背后始终由正文朗读服务（ReadAloud / BaseReadAloudService）
 * 和阅读数据（ReadBook）驱动，不改动音频听书 Activity、布局与菜单。
 */
@SuppressLint("ObsoleteSdkInt")
class ImmersiveListenActivity :
    BaseActivity<ActivityAudioPlayBinding>(toolBarTheme = Theme.Dark),
    ChangeBookSourceDialog.CallBack,
    SleepTimerDialog.CallBack {

    override val binding by viewBinding(ActivityAudioPlayBinding::inflate)
    private val speedControlPopup by lazy { ImmersiveSpeedPopup(this) { upSpeedDisplay() } }
    private val subtitlePager: AudioSubtitlePager by lazy {
        AudioSubtitlePager(binding.playerPager) { displayIndex ->
            val raw = displayToRaw.getOrNull(displayIndex) ?: return@AudioSubtitlePager
            seekToParagraphIndex(raw)
        }
    }
    private val lyricViewX get() = subtitlePager.coverBinding.lyricViewX
    private var coverRotationController: CoverRotationController? = null
    private var coverBorderFadeAnimator: ValueAnimator? = null
    private var coverBorderStartWidth = 0
    private var adjustProgress = false
    private var lyricOn = false
    private var menuCustomBtn: MenuItem? = null
    private val qualityUi by lazy { QualityUi(this, binding, subtitlePager) }
    private var subtitleKey: String? = null
    private var currentParagraphs: List<TextParagraph> = emptyList()
    private var displayToRaw: List<Int> = emptyList()
    private var rawToDisplay: IntArray = IntArray(0)
    private var currentSpeechParagraph = -1
    private var lastValidParagraph = -1
    /** 冷启动切章待起播记录：书籍身份 + 章节下标；null 表示无待播，只保留最近一次目标。 */
    private var pendingStartBookUrl: String? = null
    private var pendingStartChapter = -1
    /** 待播目标是否已发出起播指令；同一目标的正文就绪回调兜底重入时不再重复发令。 */
    private var pendingStartLaunched = false
    /** 圆形歌词与完整列表共用的定位锚点（原始段下标），停止/结束时回退到上次有效段。 */
    private var anchorParagraph = -1
    private var lyricPositioned = false
    private var lyricSnapPending = false
    private var pendingSeekParagraph = -1
    /** 进度条/百分比独立的跳转冻结：与歌词 snap 状态解耦，到达目标段即解除，短超时兜底。 */
    private var barSeekPending = false
    private var barPendingParagraph = -1
    private var dragPercentView: TextView? = null
    private var dragStartProgress = -1
    private var dragStartY = 0f
    private var lastDragY = 0f
    private var dragLineIndex = -1
    private var dragStartLine = 0
    private var dragBoundary = 0
    private var floatFieldSnapshot: Map<String, Float> = emptyMap()
    private var scrollOffsetField: Field? = null
    private val hideDragPercent = Runnable {
        lyricViewX.removeCallbacks(updateDragPercent)
        dragPercentView?.gone()
    }
    private val updateDragPercent = object : Runnable {
        override fun run() {
            // 手势起点、边界、位移都在显示行号空间计算，最后一步才映射回原始段算百分比
            val lastDisplay = displayToRaw.lastIndex.coerceAtLeast(0)
            if (currentParagraphs.isNotEmpty()) {
                val center = lyricCenterLine()
                val dy = dragStartY - lastDragY
                val trustCenter = center >= 0 && when (dragBoundary) {
                    -1 -> dy >= 0 || center <= 1
                    1 -> dy <= 0 || center >= lastDisplay - 1
                    else -> true
                }
                if (trustCenter) {
                    val entry = lyricViewX.getLyricEntryList().getOrNull(center)
                    val display = entry?.let { (it.time / 1000L).toInt() } ?: center
                    dragLineIndex = display.coerceIn(0, lastDisplay)
                    dragBoundary = when (dragLineIndex) {
                        0 -> -1
                        lastDisplay -> 1
                        else -> 0
                    }
                } else {
                    // 手势估算只以横线自身起始位置为基准，不关联实时朗读进度
                    val lineHeight = 50f + 24f.dpToPx()
                    val linesMoved = ((dragStartY - lastDragY) / lineHeight)
                        .roundToInt()
                        .coerceIn(-lastDisplay, lastDisplay)
                    val target = dragStartLine + linesMoved
                    dragLineIndex = target.coerceIn(0, lastDisplay)
                    dragBoundary = when {
                        target <= 0 -> -1
                        target >= lastDisplay -> 1
                        else -> 0
                    }
                }
                dragPercentView?.text = "${paragraphPercent(rawDisplayIndex(dragLineIndex))}%"
            }
            if (dragPercentView?.isVisible == true) {
                lyricViewX.removeCallbacks(this)
                lyricViewX.postOnAnimation(this)
            }
        }
    }

    private val tocActivityResult = registerForActivityResult(TocActivityResult()) {
        it?.let { result ->
            // 目录选章取代原待播目标，旧冷启动起播作废。
            clearPendingStart()
            val index = result[0] as Int
            val pos = result[1] as Int
            ReadBook.openChapter(index, pos, navigation = true, success = {
                ReadAloud.restoreReadAloudFollow()
                ReadAloud.play(this, play = true, pageIndex = 0, startPos = pos)
                upChapterInfo()
            })
        }
    }

    private val sourceEditResult =
        registerForActivityResult(StartActivityContract(BookSourceEditActivity::class.java)) {
            if (it.resultCode == RESULT_OK) {
                ReadBook.loadContent(resetPageOffset = false)
                upBookInfo()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 只过渡位置与尺寸；返回转场也显式设为 ChangeBounds，
        // 避免默认 move 转场附带 ChangeTransform 与封面旋转叠加造成回退乱跳。
        val coverTransition = {
            TransitionSet().apply {
                addTransition(ChangeBounds())
                duration = 320L
            }
        }
        window.sharedElementEnterTransition = coverTransition()
        window.sharedElementReturnTransition = coverTransition()
        super.onCreate(savedInstanceState)
        val hasShared = intent.hasExtra(EXTRA_COVER_ROTATION)
        if (hasShared) {
            postponeEnterTransition()
        }
    }

    private var finishingWithTransition = false
    /** 返回转场卡住时的短超时兜底：时长跟随系统动画倍数，正常转场结束即移除。 */
    private val exitTransitionFallback = Runnable {
        if (!isDestroyed) {
            finish()
        }
    }

    /**
     * 退出过渡期间让大封面的描边跟着缩小一起淡掉，时长、插值都与过渡一致（320ms）。
     * 同时把描边宽度收到 0：描边是画在内侧、会把图片挤小 1dp/边，
     * 收到 0 之后图片铺满整个圆，落点正好等于小封面的图片直径，不会再鼓一下。
     */
    private fun startCoverBorderFade() {
        val cover = subtitlePager.coverBinding.ivCover
        val startWidth = cover.borderWidth
        coverBorderStartWidth = startWidth
        coverBorderFadeAnimator?.cancel()
        coverBorderFadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedFraction
                cover.borderAlpha = coverBorderFadeAlpha(t)
                cover.borderWidth = (startWidth * (1f - t)).roundToInt()
            }
            start()
        }
    }

    override fun finish() {
        if (finishingWithTransition) {
            super.finish()
            return
        }
        finishingWithTransition = true
        val hasSharedElement = intent.hasExtra(EXTRA_COVER_ROTATION)
        // 停在完整字幕页时封面在屏外，丢弃返回动画；停在封面页时保留原生共享元素返回动画。
        val onSubtitleList = subtitlePager.isShowingSubtitleList
        // 从完整字幕页退出时没有可见封面参与共享元素，直接结束避免从屏幕外飞入；
        // 从胶囊封面进入且停在封面页时，保留原生共享元素返回动画。
        val usedCoverTransition = hasSharedElement && !onSubtitleList
        // 先取封面屏幕矩形，再做归位：归位会把封面搬回老 UI 几何，
        // 提前采样才能保留当前真实落点，避免返回动画起点偏到原位。
        val coverBounds = coverBoundsOnScreen()
        // 仅共享元素返回时做最小归位；无共享元素时保持新 UI 原样退出，与老 UI 动画一致
        if (usedCoverTransition) qualityUi.prepareForSharedReturn()
        // 退出时冻结旋转：共享元素采样期间角度固定，过渡才不会跟着转
        coverRotationController?.setSuspended(true)
        val returnAngle = coverRotationController?.currentAngle ?: 0f
        lastReturnAngle = returnAngle
        fun doFinish(angle: Float) {
            if (isFinishing || isDestroyed) return
            val data = Intent()
                .putExtra(EXTRA_COVER_ROTATION, angle)
                .putExtra(EXTRA_USED_COVER_TRANSITION, usedCoverTransition)
                .putExtra(EXTRA_COVER_BOUNDS, coverBounds)
            setResult(RESULT_OK, data)
            if (usedCoverTransition) {
                supportFinishAfterTransition()
                val scale = android.provider.Settings.Global.getFloat(
                    contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                ).coerceIn(0f, 10f)
                // 动画缩放为 0（系统关闭动画）时系统立即结束，无需兜底；
                // 否则略晚于 320ms 基准转场（×1.5），真卡住时提前结束，避免白屏等满系统 1 秒超时。
                if (scale > 0f) {
                    binding.root.removeCallbacks(exitTransitionFallback)
                    binding.root.postDelayed(
                        exitTransitionFallback,
                        (320L * scale * 1.5f).toLong().coerceAtLeast(120L),
                    )
                }
            } else super.finish()
        }
        // 共享元素过渡用的就是这颗大封面本身：让它的描边在过渡后半程平滑淡到 0，
        // 落点时正好没有描边，而小封面本来就没有描边，接上就不突兀
        if (usedCoverTransition) startCoverBorderFade()
        // 原角度回传，缩到小封面后由阅读页从该角度无缝续转
        doFinish(returnAngle)
    }

    /**
     * 大封面的屏幕位置：
     * 停在封面页时直接取实际位置；停在完整字幕页时封面页在屏外左侧，
     * 直接按容器与封面尺寸算出封面页居中时的位置，避免缩回动画偏左划弧。
     */
    private fun coverBoundsOnScreen(): IntArray {
        val view = subtitlePager.coverBinding.ivCover
        val pager = binding.playerPager
        val pagerPos = intArrayOf(0, 0)
        pager.getLocationOnScreen(pagerPos)
        if (!subtitlePager.isShowingSubtitleList) {
            return view.coverBoundsOnScreenWithoutRotation()
        }
        val size = minOf(view.width, view.height).takeIf { it > 0 } ?: 260.dpToPx()
        val landscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val left = if (landscape) {
            pagerPos[0] + (pager.width / 2 - size) / 2
        } else {
            pagerPos[0] + (pager.width - size) / 2
        }
        val top = if (landscape) {
            pagerPos[1] + (pager.height - size) / 2
        } else {
            pagerPos[1]
        }
        return intArrayOf(left, top, size, size)
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        onBackPressedDispatcher.addCallback(this) { finish() }
        binding.titleBar.setBackgroundResource(R.color.transparent)
        if (ReadBook.book == null) {
            if (intent.hasExtra(EXTRA_COVER_ROTATION)) startPostponedEnterTransition()
            super.finish()
            return
        }
        subtitlePager.onPageChanged = { showingList ->
            if (!showingList) {
                // 切回封面页：结束拖拽态并清掉横线/百分比，再归位到当前锚点；
                // 不再重载歌词——重载会把库重置回首行，章末停住后应停在末行而不是顶部
                hideDragPercentImmediately()
                lyricViewX.post { forceLyricToCurrent() }
            }
        }
        if (intent.hasExtra(EXTRA_COVER_ROTATION)) {
            subtitlePager.coverBinding.ivCover.doOnLayout {
                startPostponedEnterTransition()
            }
        }
        BaseReadAloudService.immersiveListenActive = true
        if (AudioPlayService.isRun && AudioPlay.status == Status.PLAY) {
            AudioPlay.pause(this)
        }
        initView()
        initListener()
        upBookInfo()
        if (!BaseReadAloudService.isRun) {
            ReadAloud.play(this, play = true)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 已在 Manifest 拦 uiMode，日夜切换不重建页面；手动按新日夜重绘新皮肤与顶栏着色，保留封面/转场状态
        qualityUi.onNightChanged()
    }

    override fun onResume() {
        super.onResume()
        coverRotationController?.sync()
        qualityUi.onNightChanged()
        qualityUi.applyQualityMode(false)
        qualityUi.syncOrientation()
        BaseReadAloudService.onReadAloudUiChanged(ImmersiveListenActivity::class.java)
        upChapterInfo()
        upPlayState()
        upSpeedDisplay()
        upTimerText()
        refreshSubtitleAndProgress()
    }

    override fun onPause() {
        super.onPause()
        ReadBook.saveRead()
    }

    override fun onStop() {
        super.onStop()
    }

    override fun onDestroy() {
        binding.root.removeCallbacks(exitTransitionFallback)
        super.onDestroy()
        clearPendingStart()
        // 过渡被中断时把描边恢复成不透明，下次进入不会看到半透明
        coverBorderFadeAnimator?.let {
            it.cancel()
            subtitlePager.coverBinding.ivCover.apply {
                borderAlpha = 1f
                if (coverBorderStartWidth > 0) borderWidth = coverBorderStartWidth
            }
        }
        coverBorderFadeAnimator = null
        coverRotationController?.dispose()
        qualityUi.release()
        BaseReadAloudService.immersiveListenActive = false
        if (BaseReadAloudService.readAloudUiActivity == ImmersiveListenActivity::class.java) {
            BaseReadAloudService.onReadAloudUiChanged(ReadBookActivity::class.java)
        }
        ReadBook.saveRead()
        postEvent(EventBus.TTS_PROGRESS, BaseReadAloudService.readAloudChapterStart)
    }

    private fun initView() {
        binding.playerProgress.max = 100
        binding.tvDurTime.text = "0%"
        binding.tvAllTime.text = "100%"
        qualityUi.syncFromOld()
        binding.playerProgress.setOnSeekBarChangeListener(object : SeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) binding.tvDurTime.text = "$progress%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                adjustProgress = true
                dragStartProgress = seekBar.progress
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                adjustProgress = false
                // 段落数超过 100 时多个段落回显同一百分比，没移动滑块就松手要保留原段
                if (seekBar.progress == dragStartProgress) {
                    // 回显锚点与刷新进度共用 anchorParagraph；停止态当前段为 -1，不能参与百分比计算
                    val anchor = anchorParagraph.takeIf { it in currentParagraphs.indices }
                    val percent = if (anchor != null) paragraphPercent(anchor) else 0
                    if (seekBar.progress != percent) seekBar.progress = percent
                    val percentText = "$percent%"
                    if (binding.tvDurTime.text.toString() != percentText) binding.tvDurTime.text = percentText
                    return
                }
                seekToParagraph(seekBar.progress)
            }
        })
        upSpeedDisplay()
        binding.tvSpeed.setOnClickListener { showSpeedMenu() }
        binding.ivTimer.setOnClickListener { showTimerSheet() }
        binding.tvTimer.setOnClickListener { showTimerSheet() }
        binding.tvTimer.setOnLongClickListener {
            // 长按定时气泡直接关闭定时，单击仍走上面的定时设置弹窗
            ReadAloud.setTimer(this, 0)
            true
        }
        initDragPercentOverlay()
        binding.llPlayMenu.applyNavigationBarPadding()
        binding.qualityBottom.applyNavigationBarPadding()
        binding.fitPlaybackControls { qualityUi.isQuality() }
        qualityUi.onPlayClick = { playButton() }
        qualityUi.onLongClickPlay = {
            clearPendingStart()
            ReadAloud.stop(this)
            finish()
        }
        qualityUi.onSeekStart = {
            adjustProgress = true
            dragStartProgress = binding.qualityProgress.progress
        }
        qualityUi.onSeekChanged = { p -> binding.tvDurTime.text = "$p%" }
        qualityUi.onSeekStop = { p ->
            adjustProgress = false
            if (p == dragStartProgress) {
                val anchor = anchorParagraph.takeIf { it in currentParagraphs.indices }
                val percent = if (anchor != null) paragraphPercent(anchor) else 0
                val percentText = "$percent%"
                if (binding.tvDurTime.text.toString() != percentText) binding.tvDurTime.text = percentText
                binding.playerProgress.progress = percent
                binding.qualityProgress.progress = percent
            } else {
                seekToParagraph(p)
            }
        }
        qualityUi.progressProvider = {
            val anchor = anchorParagraph.takeIf { it in currentParagraphs.indices }
            // 锚点无效（字幕未加载/停止态）时返回 0 上限，对齐逻辑据此跳过，不把进度清 0
            (if (anchor != null) paragraphPercent(anchor) else 0) to if (anchor != null) 100 else 0
        }
        qualityUi.onProgressRestored = {
            // 切换皮肤对齐两条进度后，按当前锚点回填左侧百分比文本，避免停在初始 0%
            val anchor = anchorParagraph.takeIf { it in currentParagraphs.indices }
            val percent = if (anchor != null) paragraphPercent(anchor) else 0
            val percentText = "$percent%"
            if (binding.tvDurTime.text.toString() != percentText) binding.tvDurTime.text = percentText
        }
        qualityUi.onTimerRefresh = { upTimerText() }
        qualityUi.playModeResId = ImmersiveListenState.playMode.iconRes
        qualityUi.init()
        coverRotationController = CoverRotationController(
            subtitlePager.coverBinding.ivCover,
            isPlaying = { BaseReadAloudService.isPlay() },
            initialAngle = intent.getFloatExtra(EXTRA_COVER_ROTATION, 0f),
            publishAngle = true,
        ).also { it.sync() }
    }

    private fun upSpeedDisplay() {
        val speed = if (AppConfig.ttsFlowSys) 1.0f else (AppConfig.ttsSpeechRate + 5) / 10f
        if (!qualityUi.isQuality()) binding.tvSpeed.text = String.format(Locale.ROOT, "%.1fX", speed)
        binding.tvSpeed.contentDescription = getString(R.string.speed_control, speed)
    }

    private fun showSpeedMenu(anchor: View = binding.tvSpeed) {
        if (qualityUi.isQuality()) {
            QualitySpeedSheet(
                context = this,
                palette = qualityUi.currentPalette(),
                initialSpeed = (AppConfig.ttsSpeechRate + 5) / 10f,
                followSys = AppConfig.ttsFlowSys,
                showFollowSys = true,
                onFollowSysChanged = ::applyFollowSys,
                onSpeedChanged = ::applyImmersiveSpeed,
            ).show()
        } else {
            speedControlPopup.showAsDropDown(anchor, 0, (-100).dpToPx(), Gravity.TOP)
        }
    }

    /** 新 UI 用封面取色的 MD3 底部弹窗，经典界面保持原弹窗不变。 */
    private fun showTimerSheet() {
        if (qualityUi.isQuality()) {
            QualityTimerSheet(
                context = this,
                palette = qualityUi.currentPalette(),
                initialMinute = BaseReadAloudService.timeMinute,
                initialChapter = BaseReadAloudService.chapterToStop,
                useEpisodes = false,
                onApplyMinute = ::onSleepTimerMinute,
                onApplyChapter = ::onSleepTimerChapter,
            ).show()
        } else {
            showDialogFragment(
                SleepTimerDialog.newInstance(
                    BaseReadAloudService.timeMinute,
                    BaseReadAloudService.chapterToStop,
                )
            )
        }
    }

    private fun applyFollowSys(checked: Boolean) {
        AppConfig.ttsFlowSys = checked
        ReadAloud.upTtsSpeechRate(this)
        if (BaseReadAloudService.isPlay()) {
            ReadAloud.pause(this)
            ReadAloud.resume(this)
        }
        upSpeedDisplay()
    }

    private fun applyImmersiveSpeed(speed: Float) {
        AppConfig.ttsSpeechRate = (speed * 10f - 5f).roundToInt().coerceIn(0, 45)
        upSpeedDisplay()
        ReadAloud.upTtsSpeechRate(this)
        if (BaseReadAloudService.isPlay()) {
            ReadAloud.pause(this)
            ReadAloud.resume(this)
        }
    }

    private fun initDragPercentOverlay() {
        lyricViewX.setTimeTextColor(Color.TRANSPARENT)
        val overlay = subtitlePager.coverBinding.tvDragPercent.apply {
            setTextColor(ContextCompat.getColor(this@ImmersiveListenActivity, LyricR.color.lrc_time_text_color))
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(LyricR.dimen.lrc_time_text_size),
            )
            gravity = Gravity.CENTER
            updateLayoutParams<androidx.constraintlayout.widget.ConstraintLayout.LayoutParams> {
                width = resources.getDimensionPixelSize(LyricR.dimen.lrc_time_width)
            }
            visibility = View.GONE
        }
        dragPercentView = overlay
        lyricViewX.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lyricViewX.removeCallbacks(hideDragPercent)
                    lyricViewX.removeCallbacks(updateDragPercent)
                    dragStartY = event.y
                    lastDragY = event.y
                    val center = lyricCenterLine()
                    val lastDisplay = displayToRaw.lastIndex.coerceAtLeast(0)
                    if (center >= 0) {
                        val entry = lyricViewX.getLyricEntryList().getOrNull(center)
                        val display = entry?.let { (it.time / 1000L).toInt() } ?: center
                        dragLineIndex = display.coerceIn(0, lastDisplay)
                        dragBoundary = when (dragLineIndex) {
                            0 -> -1
                            lastDisplay -> 1
                            else -> 0
                        }
                    } else if (dragLineIndex < 0) {
                        dragLineIndex = 0
                        dragBoundary = -1
                    }
                    dragStartLine = dragLineIndex
                    scrollOffsetField = null
                    floatFieldSnapshot = floatFields().mapNotNull { field ->
                        runCatching {
                            field.isAccessible = true
                            field.name to (field.get(lyricViewX) as Float)
                        }.getOrNull()
                    }.toMap()
                }

                MotionEvent.ACTION_MOVE -> {
                    lastDragY = event.y
                    qualityUi.onSubtitleUserScroll()
                    if (currentParagraphs.isNotEmpty()) {
                        overlay.visible()
                        updateDragPercent.run()
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lyricViewX.removeCallbacks(hideDragPercent)
                    lyricViewX.postDelayed(hideDragPercent, 3000L)
                }
            }
            false
        }
    }

    private fun floatFields(): List<Field> =
        lyricViewX.javaClass.declaredFields
            .filter { it.type == Float::class.javaPrimitiveType }

    /**
     * R8 会混淆 LyricViewX 的私有字段名；按“落在字幕行 offset 范围内且最接近某个行 offset”
     * 定位真正的滚动偏移字段，并每帧校验，避免越界后被其它 float 字段带偏。
     */
    private fun findScrollOffset(offsets: List<Float>): Float? {
        val minOffset = offsets.min()
        val maxOffset = offsets.max()
        scrollOffsetField?.let { field ->
            val cached = runCatching {
                field.isAccessible = true
                field.get(lyricViewX) as Float
            }.getOrNull()
            if (cached != null && cached in (minOffset - 2f)..(maxOffset + 2f)) return cached
            scrollOffsetField = null
        }
        var bestField: Field? = null
        var bestDistance = Float.MAX_VALUE
        var bestDelta = 0f
        var fallbackField: Field? = null
        var fallbackDelta = 1f
        floatFields().forEach { field ->
            val current = runCatching {
                field.isAccessible = true
                field.get(lyricViewX) as Float
            }.getOrNull() ?: return@forEach
            if (current !in (minOffset - 2f)..(maxOffset + 2f)) return@forEach
            val delta = abs(current - (floatFieldSnapshot[field.name] ?: current))
            if (delta > fallbackDelta) {
                fallbackDelta = delta
                fallbackField = field
            }
            if (delta <= 0f) return@forEach
            val distance = offsets.minOf { abs(current - it) }
            if (distance < 8f && (distance < bestDistance - 0.1f ||
                        (abs(distance - bestDistance) <= 0.1f && delta > bestDelta))
            ) {
                bestDistance = distance
                bestDelta = delta
                bestField = field
            }
        }
        val chosen = bestField ?: fallbackField
        scrollOffsetField = chosen
        return chosen?.let { field ->
            runCatching {
                field.isAccessible = true
                field.get(lyricViewX) as Float
            }.getOrNull()
        }
    }

    /**
     * 与听书时间线一致：横线所在中心行；顶部/底部边界硬钳制为首行/末行。
     */
    private fun lyricCenterLine(): Int {
        val entries = lyricViewX.getLyricEntryList()
        if (entries.isEmpty()) return -1
        val offsets = entries.mapNotNull { it.offset.takeIf { offset -> offset != Float.MIN_VALUE } }
        if (offsets.isEmpty()) return -1
        val scrollOffset = findScrollOffset(offsets) ?: return -1
        val maxOffset = offsets.max()
        val minOffset = offsets.min()
        if (scrollOffset >= maxOffset - 1f) return 0
        if (scrollOffset <= minOffset + 1f) return entries.lastIndex
        var center = 0
        var minDistance = Float.MAX_VALUE
        entries.forEachIndexed { index, entry ->
            if (entry.offset == Float.MIN_VALUE) return@forEachIndexed
            val distance = abs(scrollOffset - entry.offset)
            if (distance < minDistance) {
                minDistance = distance
                center = index
            }
        }
        return center
    }

    private fun initListener() {
        binding.ivPlayMode.setOnClickListener {
            val res = ImmersiveListenState.nextPlayMode().iconRes
            binding.ivPlayMode.setImageResource(res)
            if (qualityUi.isQuality()) qualityUi.refreshPlayModeIcon(res)
        }
        binding.fabPlayStop.setOnClickListener { playButton() }
        binding.fabPlayStop.onLongClick {
            clearPendingStart()
            ReadAloud.stop(this)
            finish()
        }
        binding.ivSkipNext.setOnClickListener {
            hideDragPercentImmediately()
            val target = ReadBook.durChapterIndex + 1
            // 越界点击不替换待播：先清待办会作废上一次有效切章，无效点击直接返回。
            if (target >= ReadBook.simulatedChapterSize) return@setOnClickListener
            if (BaseReadAloudService.isRun) {
                clearPendingStart()
                ReadAloud.nextChapter(this)
            } else {
                clearPendingStart()
                playChapterFromStart(target)
            }
        }
        binding.ivSkipPrevious.setOnClickListener {
            hideDragPercentImmediately()
            val target = ReadBook.durChapterIndex - 1
            if (target < 0) return@setOnClickListener
            if (BaseReadAloudService.isRun) {
                clearPendingStart()
                ReadAloud.prevChapter(this)
            } else {
                clearPendingStart()
                playChapterFromStart(target)
            }
        }
        binding.ivChapter.setOnClickListener {
            ReadBook.book?.let { tocActivityResult.launch(it.bookUrl) }
        }
    }

    private fun playButton() {
        when {
            BaseReadAloudService.isPlay() -> {
                clearPendingStart()
                ReadAloud.pause(this)
            }
            BaseReadAloudService.isRun -> ReadAloud.resume(this)
            else -> {
                // 手动起播取代冷启动待播：不再由正文就绪回调补发起播指令。
                clearPendingStart()
                ReadAloud.play(this, play = true)
            }
        }
    }

    /**
     * 朗读服务已停止销毁时，直接打开目标章并冷启动起播。
     * 此时 [BaseReadAloudService.isRun] 为 false，模型层 prev/next 守卫不会发意图，
     * 走章节目录跳转同款流程：开章 → 恢复跟随 → 起播。
     * 只记录最近一次待播目标，正文就绪后校验仍有效才起播一次。
     */
    private fun playChapterFromStart(targetIndex: Int) {
        pendingStartBookUrl = ReadBook.book?.bookUrl
        pendingStartChapter = targetIndex
        pendingStartLaunched = false
        ReadBook.openChapter(targetIndex, 0, navigation = true, success = {
            startPendingSpeechIfStillValid(targetIndex)
        })
    }

    /**
     * 作废冷启动待播：换目标、暂停/停止、退出、换源或跳章后，旧请求就绪不再起播。
     * 待播只负责把章节加载出来，是否起播、起成什么状态以用户最新操作为准。
     */
    private fun clearPendingStart() {
        pendingStartBookUrl = null
        pendingStartChapter = -1
        pendingStartLaunched = false
    }

    /**
     * 冷启动切章的起播收口：仅当页面未销毁、待播目标未被新切章/暂停/停止/退出取代、
     * 书籍身份与当前章仍是目标章时才起播一次。
     * 目标章正在后台预取、本次请求回调被去重丢弃时，由 [EventBus.TEXT_CHAPTER_READY] 兜底回调。
     */
    private fun startPendingSpeechIfStillValid(targetIndex: Int) {
        if (isFinishing || isDestroyed) return
        if (pendingStartChapter != targetIndex) return
        if (pendingStartBookUrl != ReadBook.book?.bookUrl) return
        if (ReadBook.book == null || ReadBook.durChapterIndex != targetIndex) return
        // 同一目标的成功回调与正文就绪兜底回调可能先后到达，已发过令就不再重复起播。
        if (pendingStartLaunched) return
        pendingStartLaunched = true
        // 仅清空待办身份，已发令标记保留到下次换目标/作废，避免兜底回调重复发令。
        pendingStartBookUrl = null
        pendingStartChapter = -1
        ReadAloud.restoreReadAloudFollow()
        ReadAloud.play(this, play = true, pageIndex = 0, startPos = 0)
        upChapterInfo()
    }

    private fun upPlayState() {
        binding.fabPlayStop.setImageResource(
            if (BaseReadAloudService.isPlay()) R.drawable.ic_pause_24dp
            else R.drawable.ic_play_24dp
        )
        qualityUi.setPlaying(BaseReadAloudService.isPlay(), true)
    }

    private fun upBookInfo() {
        val book = ReadBook.book ?: return
        binding.titleBar.title = book.name
        upCover(book.getDisplayCover(), book.getCoverSourceOrigin())
        menuCustomBtn?.isVisible = ReadBook.bookSource?.customButton == true
        upChapterInfo()
    }

    private fun upChapterInfo() {
        val book = ReadBook.book ?: return
        val chapterSize = ReadBook.simulatedChapterSize
        val chapterTitle = ReadBook.curTextChapter?.chapter?.title
            ?: book.durChapterTitle
        binding.tvSubTitle.text = chapterTitle
        if (chapterSize > 0) {
            binding.tvChapterIndex.text = getString(
                R.string.immersive_chapter_progress,
                ReadBook.durChapterIndex + 1,
                chapterSize,
            )
            if (!qualityUi.isQuality()) binding.tvChapterIndex.visible()
        } else {
            binding.tvChapterIndex.gone()
        }
        binding.ivSkipPrevious.isEnabled = ReadBook.durChapterIndex > 0
        binding.ivSkipNext.isEnabled = ReadBook.durChapterIndex < chapterSize - 1
        binding.ivPlayMode.setImageResource(ImmersiveListenState.playMode.iconRes)
        if (qualityUi.isQuality()) qualityUi.refreshPlayModeIcon(ImmersiveListenState.playMode.iconRes)
        // 章节名原样展示，不再叠加「第 N 章」前缀；序号由 tvChapterIndex 单独承担
        qualityUi.setChapter(chapterTitle)
        refreshSubtitleAndProgress()
    }

    private fun upCover(path: String?, sourceOrigin: String?) {
        if (path.isNullOrBlank() || AppConfig.useDefaultCover) {
            val requests = Glide.with(this)
            val cover = subtitlePager.coverBinding.ivCover
            requests.clear(binding.ivBg)
            requests.clear(cover)
            binding.ivBg.setImageDrawable(null)
            cover.setImageDrawable(BookCover.defaultDrawable)
            qualityUi.setCover(null, null)
            // 没有封面：用详情页那张封面的快照当图片，和普通封面一样铺满圆
            val book = ReadBook.book
            if (book != null) {
                cover.post {
                    val size = cover.width.takeIf { it > 0 } ?: return@post
                    BookCover.buildDetailSnapshot(this, book, size) { bmp ->
                        cover.setImageBitmap(bmp)
                    }?.let { cover.setImageBitmap(it) }
                }
            }
            return
        }
        BookCover.load(this, path, sourceOrigin = sourceOrigin) {
            BookCover.loadBlur(this, path, sourceOrigin = sourceOrigin)
                .into(binding.ivBg)
        }.into(subtitlePager.coverBinding.ivCover)
        qualityUi.setCover(path, sourceOrigin)
    }

    private fun upTimerText() {
        // 完整字幕页期间也照常刷新气泡：封面页已滑出屏幕，后台静默落位即可，
        // 避免定时到点被压制到滑回封面页才处理、届时圆和字幕再补一次上移动画
        val chapter = BaseReadAloudService.chapterToStop
        val minute = BaseReadAloudService.timeMinute
        when {
            chapter > 0 -> {
                binding.tvTimer.text = getString(R.string.immersive_stop_chapters, chapter)
                binding.tvTimer.visible()
            }

            minute > 0 -> {
                binding.tvTimer.text = getString(R.string.timer_m, minute)
                binding.tvTimer.visible()
            }

            else -> binding.tvTimer.gone()
        }
        qualityUi.onTimerAppearanceChanged()
    }

    /**
     * 从正文自然段构造字幕，只保留小说文本文字，去掉评论、图片气泡与首行缩进。
     * 纯图片/HTML/表格/段评占位段从字幕中剔除；章首段与标题段强制保留作为入口行。
     */
    private fun cleanParagraphText(paragraph: TextParagraph): String {
        return paragraph.textLines.asSequence()
            .filter { !it.isImage && !it.isHtml && !it.isTableRow && !it.isReviewTitle }
            .joinToString("") { it.text }
            // 段评气泡与图片占位符在排版正文中会留下特殊字符，字幕只保留小说文字
            .replace(ChapterProvider.reviewStr, "")
            .replace(ChapterProvider.srcReplaceStr, "")
            .trimStart('　', ' ')
            .trimEnd()
    }

    private fun buildSubtitleRows(paragraphs: List<TextParagraph>): List<SubtitleRow> {
        val rows = ArrayList<SubtitleRow>(paragraphs.size)
        paragraphs.forEachIndexed { index, paragraph ->
            val cleaned = cleanParagraphText(paragraph)
            val isTitle = paragraph.textLines.any { it.isTitle }
            val purePlaceholder = cleaned.isBlank() && paragraph.textLines.all {
                it.isImage || it.isHtml || it.isTableRow || it.isReviewTitle
            }
            val keep = !purePlaceholder || index == 0 || isTitle
            // 入口行只给标题和空白占位行；普通正文首段不标入口，保留波纹与当前朗读高亮
            if (keep) rows.add(SubtitleRow(index, cleaned, isEntry = isTitle || cleaned.isBlank()))
        }
        return rows
    }

    private data class SubtitleRow(
        val paragraphIndex: Int,
        val text: String,
        val isEntry: Boolean,
    )

    private fun refreshSubtitleAndProgress() {
        val textChapter = ReadBook.curTextChapter
        val paragraphs = textChapter?.getParagraphs(false).orEmpty()
        val rows = buildSubtitleRows(paragraphs)
        displayToRaw = rows.map { it.paragraphIndex }
        rawToDisplay = IntArray(paragraphs.size) { -1 }
        rows.forEachIndexed { display, row -> rawToDisplay[row.paragraphIndex] = display }
        val cleaned = rows.map { it.text }
        val key = listOfNotNull(
            ReadBook.book?.bookUrl,
            textChapter?.chapter?.url,
            paragraphs.size,
            cleaned.firstOrNull()?.take(12),
            cleaned.lastOrNull()?.take(12),
        ).joinToString("|")
        if (key != subtitleKey) {
            lastValidParagraph = -1
            barSeekPending = false
            barPendingParagraph = -1
            lyricViewX.removeCallbacks(clearBarSeek)
        }
        currentParagraphs = paragraphs
        currentSpeechParagraph = if (paragraphs.isEmpty()) {
            -1
        } else {
            val pos = BaseReadAloudService.readAloudChapterStart
            if (pos < 0) {
                // 位置失效（停止/结束）：沿用同章上次有效段，不能回顶到第 0 段
                -1
            } else {
                paragraphs.indexOfFirst { pos in it.chapterIndices }
                    .takeIf { it >= 0 }
                    ?: paragraphs.indexOfLast { it.chapterPosition <= pos }.coerceAtLeast(0)
            }
        }
        // 点击字幕/松手跳转后、尚未播到目标段期间，忽略中间段落回写，避免进度条与百分比来回闪动
        val snapping = lyricSnapPending && pendingSeekParagraph >= 0 &&
            currentSpeechParagraph != pendingSeekParagraph
        if (currentSpeechParagraph >= 0 && !snapping) lastValidParagraph = currentSpeechParagraph

        val running = BaseReadAloudService.isRun
        val anchorRaw = when {
            snapping && pendingSeekParagraph in paragraphs.indices -> pendingSeekParagraph
            currentSpeechParagraph >= 0 -> currentSpeechParagraph
            lastValidParagraph in paragraphs.indices -> lastValidParagraph
            paragraphs.isNotEmpty() -> 0
            else -> -1
        }
        // 进度条/百分比独立冻结：播到目标段（或其后首个可读段）即解除；未到期间不被中间段回写
        if (barSeekPending) {
            val arrived = barPendingParagraph in paragraphs.indices &&
                currentSpeechParagraph >= 0 && currentSpeechParagraph >= barPendingParagraph
            if (arrived) {
                barSeekPending = false
                barPendingParagraph = -1
                lyricViewX.removeCallbacks(clearBarSeek)
            }
        }
        val barAnchor = when {
            barSeekPending && barPendingParagraph in paragraphs.indices -> barPendingParagraph
            anchorRaw >= 0 -> anchorRaw
            else -> -1
        }
        anchorParagraph = barAnchor
        val anchorDisplay = when {
            anchorParagraph < 0 -> -1
            rawToDisplay[anchorParagraph] >= 0 -> rawToDisplay[anchorParagraph]
            else -> displayToRaw.indexOfLast { it <= anchorParagraph }.takeIf { it >= 0 } ?: -1
        }

        // 跳转期间忽略中间朗读进度，避免高亮在列表中乱跳；到达目标段后再平滑定位
        if (!lyricSnapPending || currentSpeechParagraph == pendingSeekParagraph) {
            subtitlePager.setActiveIndex(
                anchorDisplay,
                scrollToActive = lyricSnapPending,
                showHighlight = running,
                smoothOnAutoChange = running && !lyricSnapPending,
            )
        }
        val percent = paragraphPercent(barAnchor)
        // 拖动中不写回滑块与百分比，松手后再回显；数值相同不重绘
        if (!adjustProgress) {
            if (binding.playerProgress.progress != percent) binding.playerProgress.progress = percent
            val percentText = "$percent%"
            if (binding.tvDurTime.text.toString() != percentText) binding.tvDurTime.text = percentText
        }
        binding.tvAllTime.text = "100%"
        qualityUi.syncFromOld()
        if (key != subtitleKey) {
            subtitleKey = key
            lyricPositioned = false
            dragLineIndex = -1
            dragBoundary = 0
            hideDragPercentImmediately()
            loadSubtitles(rows, key)
        } else if (lyricOn && anchorDisplay >= 0) {
            if (lyricSnapPending) {
                // 拖动字幕点击播放后，忽略跳转过程中的中间进度，冻结在目标锚点，避免来回乱滚
                if (currentSpeechParagraph == pendingSeekParagraph) {
                    lyricSnapPending = false
                    lyricViewX.updateTime(anchorDisplay * 1000L, true)
                }
            } else {
                lyricViewX.updateTime(anchorDisplay * 1000L, false)
            }
        }
    }

    private fun paragraphPercent(index: Int): Int {
        if (currentParagraphs.isEmpty()) return 0
        return paragraphProgressPercent(index, currentParagraphs.size)
    }

    /** 圆形页条目按显示行号编码；浮层百分比/跳转需要原始段下标，经映射换回。 */
    private fun rawDisplayIndex(display: Int): Int = displayToRaw.getOrNull(display) ?: display

    private fun positionLyric() {
        if (!lyricOn || lyricPositioned || lyricSnapPending) return
        val current = anchorParagraph.takeIf { it in currentParagraphs.indices } ?: return
        val anchorDisplay = rawToDisplay.getOrNull(current)?.takeIf { it >= 0 } ?: return
        lyricPositioned = true
        // 先跳到目标段前几段，再短距离滚动到目标段，保留滚动动画但大幅缩短滚动时间
        val startLine = (anchorDisplay - 4).coerceAtLeast(0)
        lyricViewX.updateTime(startLine * 1000L, true)
        lyricViewX.updateTime(anchorDisplay * 1000L, false)
    }

    private fun hideDragPercentImmediately() {
        lyricViewX.removeCallbacks(hideDragPercent)
        lyricViewX.removeCallbacks(updateDragPercent)
        dragPercentView?.gone()
        scrollOffsetField = null
        floatFieldSnapshot = emptyMap()
        // 结束 LyricViewX 内部拖拽态，清掉残留的时间横线
        val now = SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0).apply {
            lyricViewX.dispatchTouchEvent(this)
            recycle()
        }
    }

    /** 强制把圆形页字幕对齐到定位锚点；先错位再归位以绕过 LyricViewX 的同位置跳过。 */
    private fun forceLyricToCurrent() {
        if (!lyricOn || currentParagraphs.isEmpty()) return
        val current = anchorParagraph.takeIf { it in currentParagraphs.indices } ?: return
        var currentDisplay = rawToDisplay.getOrNull(current)?.takeIf { it >= 0 } ?: -1
        if (currentDisplay < 0) {
            currentDisplay = displayToRaw.indexOfLast { it <= current }.takeIf { it >= 0 } ?: return
        }
        val lastDisplay = displayToRaw.lastIndex.coerceAtLeast(0)
        val nudge = if (currentDisplay > 0) currentDisplay - 1 else (currentDisplay + 1).coerceAtMost(lastDisplay)
        lyricViewX.updateTime(nudge * 1000L, true)
        lyricViewX.updateTime(currentDisplay * 1000L, true)
    }

    private fun loadSubtitles(rows: List<SubtitleRow>, key: String) {
        if (rows.isEmpty()) {
            hideDragPercentImmediately()
            lyricViewX.gone()
            subtitlePager.setSubtitles(emptyList())
            return
        }
        subtitlePager.setSubtitles(
            rows.map { it.text.ifEmpty { " " } },
            rows.map { it.isEntry },
        )
        val lrc = buildString {
            rows.forEachIndexed { display, row ->
                // LyricUtil.parseLrc 会跳过时间戳后为空的行，用零宽空格占位保证条目与自然段一一对应
                val displayText = row.text.ifEmpty { "\u200B" }
                append(
                    String.format(
                        Locale.ROOT,
                        "[%02d:%02d.00]%s\n",
                        display / 60,
                        display % 60,
                        displayText,
                    )
                )
            }
        }
        lifecycleScope.launch {
            val entries = withContext(Default) { LyricUtil.parseLrc(arrayOf(lrc, null)) }
            if (subtitleKey != key || entries.isNullOrEmpty()) return@launch
            if (!lyricOn) {
                lyricOn = true
                lyricViewX.apply {
                    setLabel("")
                    setNormalTextSize(50F)
                    setCurrentTextSize(60F)
                    setTimelineTextColor(accentColor)
                    setDraggable(true, object : OnPlayClickListener {
                        override fun onPlayClick(time: Long): Boolean {
                            if (displayToRaw.isEmpty()) return true
                            val display = (time / 1000L).toInt().coerceIn(0, displayToRaw.lastIndex)
                            val raw = displayToRaw.getOrNull(display) ?: return true
                            seekToParagraphIndex(raw)
                            return true
                        }
                    })
                }
            }
            if (!qualityUi.isQuality()) lyricViewX.invisible()
            fun loadWhenWide(view: View) {
                if (subtitleKey != key) return
                if (view.width <= 32.dpToPx()) {
                    view.doOnNextLayout(::loadWhenWide)
                } else {
                    lyricViewX.loadLyric(entries)
                    if (!qualityUi.isQuality()) lyricViewX.visible()
                    positionLyric()
                }
            }
            lyricViewX.doOnLayout(::loadWhenWide)
        }
    }

    private fun seekToParagraph(percent: Int) {
        if (currentParagraphs.isEmpty()) return
        // 与回显百分比共用同一套换算，避免拖到 50% 却选中回显 75% 的那一段
        seekToParagraphIndex(paragraphIndexAtPercent(percent, currentParagraphs.size))
    }

    private fun seekToParagraphIndex(index: Int) {
        val paragraph = currentParagraphs.getOrNull(index) ?: return
        val textChapter = ReadBook.curTextChapter ?: return
        // 段落跳转是新的定位意图，取代原冷启动待播目标。
        clearPendingStart()
        // 跳转目标段立即记为有效段：即使刷新回调前停止，也锚定目标段，不回退到跳转前位置
        lastValidParagraph = index
        lyricViewX.removeCallbacks(hideDragPercent)
        lyricViewX.removeCallbacks(updateDragPercent)
        dragPercentView?.gone()
        lyricSnapPending = true
        pendingSeekParagraph = index
        lyricViewX.removeCallbacks(clearLyricSnap)
        lyricViewX.postDelayed(clearLyricSnap, 2000L)
        barSeekPending = true
        barPendingParagraph = index
        lyricViewX.removeCallbacks(clearBarSeek)
        lyricViewX.postDelayed(clearBarSeek, barSeekFallbackMs)
        val position = paragraph.chapterPosition
        if (AppConfig.paragraphReadMode) {
            // 段落朗读只认章内字符位置，页码与页内偏移会被忽略，这里直接按段落位置起播
            ReadAloud.playParagraph(this, position)
            return
        }
        val pageIndex = textChapter.getPageIndexByCharIndex(position)
        val startPos = (position - textChapter.getReadLength(pageIndex)).coerceAtLeast(0)
        ReadAloud.play(this, play = true, pageIndex = pageIndex, startPos = startPos)
    }

    private val clearLyricSnap = Runnable {
        lyricSnapPending = false
        pendingSeekParagraph = -1
    }

    /** 进度条/百分比跳转冻结的兜底时长：主路径到达目标段即解除，这里只防目标段一直不上报。 */
    private val barSeekFallbackMs = 500L

    private val clearBarSeek = Runnable {
        barSeekPending = false
        barPendingParagraph = -1
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.audio_play, menu)
        // 沉浸听书不使用音频缓存与跳过片头片尾；音频听书菜单本身保持不变
        menu.findItem(R.id.menu_audio_cache_folder)?.isVisible = false
        menu.findItem(R.id.menu_audio_cache_range)?.isVisible = false
        menu.findItem(R.id.menu_clear_current_audio_cache)?.isVisible = false
        menu.findItem(R.id.menu_skip_credits)?.isVisible = false
        menu.findItem(R.id.menu_copy_audio_url)?.setTitle(R.string.copy_book_url)
        menuCustomBtn = menu.findItem(R.id.menu_custom_btn)?.also {
            it.isVisible = ReadBook.bookSource?.customButton == true
        }
        // 菜单装配完成后补一次着色，避免首帧操作图标/更多未跟随新皮肤着色
        binding.titleBar.post { qualityUi.refreshTopBarColor() }
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onMenuOpened(featureId: Int, menu: Menu): Boolean {
        menu.findItem(R.id.menu_login)?.isVisible = ReadBook.bookSource?.hasLogin() == true
        menu.findItem(R.id.menu_wake_lock)?.isChecked =
            getPrefBoolean(PreferKey.readAloudWakeLock, false)
        menu.findItem(R.id.menu_cover_rotation)?.isChecked = AppConfig.coverRotation
        menu.findItem(R.id.menu_quality_visual)?.isChecked = AppConfig.qualityVisual
        qualityUi.refreshTopBarColor()
        return super.onMenuOpened(featureId, menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        val book = ReadBook.book
        when (item.itemId) {
            R.id.menu_custom_btn -> {
                val source = ReadBook.bookSource ?: return true
                if (book != null) {
                    SourceCallBack.callBackBtn(
                        this,
                        SourceCallBack.CLICK_CUSTOM_BUTTON,
                        source,
                        book,
                        ReadBook.curTextChapter?.chapter,
                        BookType.text,
                    )
                }
            }

            R.id.menu_change_source -> book?.let {
                showDialogFragment(ChangeBookSourceDialog(it.name, it.author))
            }

            R.id.menu_login -> startActivity<SourceLoginActivity> {
                putExtra("bookType", BookType.text)
            }

            R.id.menu_wake_lock -> {
                val key = PreferKey.readAloudWakeLock
                putPrefBoolean(key, !getPrefBoolean(key, false))
            }

            R.id.menu_cover_rotation -> {
                AppConfig.coverRotation = !item.isChecked
                coverRotationController?.sync()
            }

            R.id.menu_copy_audio_url -> if (book != null) {
                val url = book.bookUrl
                SourceCallBack.callBackBtn(
                    this,
                    SourceCallBack.CLICK_COPY_PLAY_URL,
                    ReadBook.bookSource,
                    book,
                    ReadBook.curTextChapter?.chapter,
                    BookType.text,
                    url,
                ) {
                    sendToClip(url)
                }
            }

            R.id.menu_edit_source -> ReadBook.bookSource?.let {
                sourceEditResult.launch {
                    putExtra("sourceUrl", it.bookSourceUrl)
                }
            }

            R.id.menu_quality_visual -> {
                // 过渡未完成期间拦截连续点击，避免入场/退场时序被打断
                if (qualityUi.isTransitioning()) return true
                AppConfig.qualityVisual = !item.isChecked
                item.isChecked = AppConfig.qualityVisual
                qualityUi.applyQualityMode(true)
                if (!qualityUi.isQuality()) {
                    upSpeedDisplay()
                    upTimerText()
                    upChapterInfo()
                }
                binding.titleBar.post { qualityUi.refreshTopBarColor() }
            }
            R.id.menu_log -> showDialogFragment<AppLogDialog>()
        }
        return super.onCompatOptionsItemSelected(item)
    }

    override val oldBook: Book? get() = ReadBook.book

    override fun changeTo(
        source: BookSource,
        book: Book,
        toc: List<BookChapter>,
        onSuccess: () -> Unit,
    ) {
        // 换源会重建整本书的章节，旧队列里的发声任务已不属于任何有效章节。
        // 先记下当前是播放还是暂停，并让旧任务作废，避免换源后旧书继续朗读。
        clearPendingStart()
        val resume = resolveSourceChangeResume(
            isRun = BaseReadAloudService.isRun,
            isPlaying = BaseReadAloudService.isPlay(),
        )
        if (resume != SourceChangeResume.None) ReadAloud.stop(this)
        lifecycleScope.launch {
            withContext(IO) {
                ReadBook.upReadTime()
                ReadBook.book?.migrateTo(book, toc)
                book.removeType(BookType.updateError)
                replaceBookAfterSourceChange(ReadBook.book, book, toc)
                ReadBook.resetData(book)
            }
            ReadBook.loadContent(resetPageOffset = true) {
                onSuccess()
                upBookInfo()
                // 暂停时保持暂停：只重建新书游标，不自动续播
                if (resume != SourceChangeResume.None) {
                    ReadAloud.play(this@ImmersiveListenActivity, play = resume == SourceChangeResume.Play)
                }
            }
            postEvent(EventBus.SOURCE_CHANGED, book.bookUrl)
        }
    }

    override fun onSleepTimerMinute(minute: Int) {
        ReadAloud.setTimer(this, minute)
    }

    override fun onSleepTimerChapter(count: Int) {
        ReadAloud.setChapterStop(this, count)
    }

    companion object {
        const val EXTRA_COVER_ROTATION = CoverRotationController.EXTRA_COVER_ROTATION
        const val EXTRA_USED_COVER_TRANSITION = "usedCoverTransition"
        const val EXTRA_COVER_BOUNDS = "coverBoundsOnScreen"

        /** 退出时的封面角度：阅读页在过渡开始前就要对齐，不能等 result 回调。 */
        @JvmStatic
        var lastReturnAngle = Float.NaN
    }

    override fun observeLiveBus() {
        observeEvent<Boolean>(EventBus.MEDIA_BUTTON) {
            if (it) playButton()
        }
        observeEventSticky<Int>(EventBus.ALOUD_STATE) { state ->
            // 明确暂停/停止后，旧的冷启动待播作废：正文就绪也不再强行起播。
            // 之后再点开始或切章属于新任务，会重新记录。
            if (state == Status.PAUSE || state == Status.STOP) clearPendingStart()
            upPlayState()
            upChapterInfo()
            coverRotationController?.sync()
        }
        observeEventSticky<Int>(EventBus.TTS_PROGRESS) {
            upChapterInfo()
        }
        observeEventSticky<Int>(EventBus.READ_ALOUD_DS) { upTimerText() }
        observeEventSticky<Int>(EventBus.READ_ALOUD_CHAPTER_STOP) { upTimerText() }
        observeEvent<Boolean>(EventBus.READ_ALOUD_FOLLOW) { upChapterInfo() }
        observeEvent<TextChapter>(EventBus.TEXT_CHAPTER_READY) { chapter ->
            startPendingSpeechIfStillValid(chapter.chapter.index)
        }
        observeEvent<String>(EventBus.SOURCE_CHANGED) { upBookInfo() }
    }
}
