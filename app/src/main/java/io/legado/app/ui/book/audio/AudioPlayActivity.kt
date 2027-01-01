package io.legado.app.ui.book.audio

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.SeekBar
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.constant.Status
import io.legado.app.constant.Theme
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.replaceBookAfterSourceChange
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.databinding.DialogDownloadChoiceBinding
import io.legado.app.help.audio.AudioCacheManager
import io.legado.app.help.audio.AudioCachePolicy
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.removeType
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.model.AudioPlay
import io.legado.app.model.AudioCacheKey
import io.legado.app.model.AudioCacheStateChanged
import io.legado.app.model.BookCover
import io.legado.app.service.AudioCacheService
import io.legado.app.service.AudioPlayService
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.audio.quality.QualitySpeedSheet
import io.legado.app.ui.book.audio.quality.QualityTimerSheet
import io.legado.app.ui.book.audio.quality.QualityUi
import io.legado.app.ui.book.changesource.ChangeBookSourceDialog
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.book.toc.TocActivityResult
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.login.SourceLoginActivity
import io.legado.app.ui.widget.seekbar.SeekBarChangeListener
import io.legado.app.utils.StartActivityContract
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.dpToPx
import io.legado.app.utils.invisible
import io.legado.app.utils.observeEvent
import io.legado.app.utils.observeEventSticky
import io.legado.app.utils.postEvent
import io.legado.app.utils.sendToClip
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.startActivity
import io.legado.app.utils.startActivityForBook
import io.legado.app.utils.toDurationTime
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.views.onLongClick
import java.util.Locale
import io.legado.app.ui.book.audio.config.AudioSkipCredits
import io.legado.app.ui.widget.dialog.SleepTimerDialog
import com.dirror.lyricviewx.LyricEntry
import com.dirror.lyricviewx.OnPlayClickListener
import com.dirror.lyricviewx.LyricUtil
import io.legado.app.help.CoverRotationController
import io.legado.app.lib.theme.ThemeStore.Companion.accentColor
import io.legado.app.ui.book.audio.SliderPopup.Companion.SPEED
import io.legado.app.model.SourceCallBack
import io.legado.app.utils.gone

/**
 * 音频播放
 */
@SuppressLint("ObsoleteSdkInt")
class AudioPlayActivity :
    VMBaseActivity<ActivityAudioPlayBinding, AudioPlayViewModel>(toolBarTheme = Theme.Dark),
    ChangeBookSourceDialog.CallBack,
    AudioPlay.CallBack,
    SleepTimerDialog.CallBack {

    override val binding by viewBinding(ActivityAudioPlayBinding::inflate)
    override val viewModel by viewModels<AudioPlayViewModel>()
    private val speedControlPopup by lazy { SliderPopup(this, SPEED) }
    private var adjustProgress = false
    /** 点完整歌词跳段时资源尚未加载：保留原播放按钮外观，直到加载结束。 */
    private var subtitleJumpLoading = false
    private var playMode = AudioPlay.PlayMode.LIST_END_STOP
    private val subtitlePager: AudioSubtitlePager by lazy {
        AudioSubtitlePager(binding.playerPager) { index ->
            val time = lyricTimes.getOrNull(index) ?: return@AudioSubtitlePager
            jumpToSubtitleTime(time)
        }
    }
    private val lyricViewX get() = subtitlePager.coverBinding.lyricViewX
    private var lyricTimes: List<Long> = emptyList()
    private var lyricOn = false
    private var oldLyric: String? = null
    /** 歌词加载代际：丢弃过期异步解析结果，避免换章/多路径回调竞争导致字幕空白。 */
    private var lyricLoadGeneration = 0
    private var coverRotationController: CoverRotationController? = null
    private var menuCustomBtn: MenuItem? = null
    private var pendingAudioCacheAction: (() -> Unit)? = null
    private val qualityUi by lazy { QualityUi(this, binding, subtitlePager) }

    private val tocActivityResult = registerForActivityResult(TocActivityResult()) {
        it?.let {
            if (it[0] != AudioPlay.book?.durChapterIndex
                || it[1] == 0
            ) {
                cancelSubtitleJumpLoading()
                AudioPlay.skipTo(it[0] as Int)
            }
        }
    }
    private val sourceEditResult =
        registerForActivityResult(StartActivityContract(BookSourceEditActivity::class.java)) {
            if (it.resultCode == RESULT_OK) {
                viewModel.upSource()
            }
        }
    private val audioCacheDirSelect = registerForActivityResult(HandleFileContract()) { result ->
        val treeUri = result.uri?.toString()
        if (treeUri == null) {
            pendingAudioCacheAction = null
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val available = withContext(IO) {
                runCatching { AudioCacheManager.isCacheDirAvailable(treeUri) }
                    .getOrDefault(false)
            }
            if (available) {
                if (AppConfig.audioCacheTreeUri != treeUri) {
                    AudioCacheService.stop(this@AudioPlayActivity)
                }
                AppConfig.audioCacheTreeUri = treeUri
                toastOnUi(R.string.audio_cache_folder_selected)
                pendingAudioCacheAction?.invoke()
            } else {
                toastOnUi(R.string.audio_cache_folder_invalid)
            }
            pendingAudioCacheAction = null
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        onBackPressedDispatcher.addCallback(this) { finish() }
        binding.titleBar.setBackgroundResource(R.color.transparent)
        subtitlePager.onPageChanged = { showingList ->
            if (!showingList) {
                // 立即清掉 LyricViewX 残留时间线，再对齐当前播放字幕
                val entries = lyricViewX.getLyricEntryList()
                if (entries.isNotEmpty()) lyricViewX.loadLyric(entries)
                lyricViewX.post { forceLyricToCurrent() }
            }
        }
        AudioPlay.register(this)
        viewModel.titleData.observe(this) { name ->
            binding.titleBar.title = name
            val lyric = normalizeLyric(AudioPlay.durChapter?.getVariable("lyric"))
                ?: normalizeLyric(AudioPlay.durLyric)
            upLyric(lyric)
        }
        viewModel.coverData.observe(this) {
            upCover(it)
        }
        viewModel.customBtnListData.observe(this) { menuCustomBtn?.isVisible = it }
        viewModel.initData(
            intent = intent,
            success = ::initListener,
            error = ::finishAfterInitError,
        )
        initView()
    }

    private fun finishAfterInitError() {
        super.finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val requestedBookUrl = intent.getStringExtra("bookUrl")
        if (shouldReuseCurrentAudioPlay(requestedBookUrl, AudioPlay.book?.bookUrl)) return
        viewModel.initData(
            intent = intent,
            success = ::initListener,
            error = ::finishAfterInitError,
        )
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.audio_play, menu)
        menuCustomBtn = menu.findItem(R.id.menu_custom_btn)?.also {
            it.isVisible = viewModel.customBtnListData.value == true
        }
        // 菜单装配完成后补一次着色，避免首帧操作图标/更多未跟随新皮肤着色
        binding.titleBar.post { qualityUi.refreshTopBarColor() }
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onResume() {
        super.onResume()
        coverRotationController?.sync()
        qualityUi.onNightChanged()
        qualityUi.applyQualityMode(false)
        qualityUi.syncOrientation()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 已在 Manifest 拦 uiMode，日夜切换不重建页面；手动按新日夜重绘新皮肤与顶栏着色，保留封面/转场状态
        qualityUi.onNightChanged()
    }

    override fun onMenuOpened(featureId: Int, menu: Menu): Boolean {
        menu.findItem(R.id.menu_login)?.isVisible = AudioPlay.bookSource?.hasLogin() == true
        menu.findItem(R.id.menu_wake_lock)?.isChecked = AppConfig.audioPlayUseWakeLock
        menu.findItem(R.id.menu_cover_rotation)?.isChecked = AppConfig.coverRotation
        menu.findItem(R.id.menu_quality_visual)?.isChecked = AppConfig.qualityVisual
        qualityUi.refreshTopBarColor()
        return super.onMenuOpened(featureId, menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_custom_btn -> {
                AudioPlay.bookSource?.let {source ->
                    AudioPlay.book?.let { book ->
                        SourceCallBack.callBackBtn(
                            this,
                            SourceCallBack.CLICK_CUSTOM_BUTTON,
                            source,
                            book,
                            AudioPlay.durChapter,
                            BookType.audio
                        )
                    }
                }
            }
            R.id.menu_change_source -> AudioPlay.book?.let {
                showDialogFragment(ChangeBookSourceDialog(it.name, it.author))
            }

            R.id.menu_login -> AudioPlay.bookSource?.let {
                startActivity<SourceLoginActivity> {
                    putExtra("bookType", BookType.audio)
                }
            }

            R.id.menu_wake_lock -> AppConfig.audioPlayUseWakeLock = !AppConfig.audioPlayUseWakeLock
            R.id.menu_cover_rotation -> {
                AppConfig.coverRotation = !item.isChecked
                coverRotationController?.sync()
            }
            R.id.menu_copy_audio_url -> {
                AudioPlay.book?.let {
                    val url = AudioPlay.durPlayUrl.ifBlank {
                        AudioPlay.durChapter?.resourceUrl.orEmpty()
                    }
                    SourceCallBack.callBackBtn(
                        this,
                        SourceCallBack.CLICK_COPY_PLAY_URL,
                        AudioPlay.bookSource,
                        it,
                        AudioPlay.durChapter,
                        BookType.audio,
                        url
                    ) {
                        sendToClip(url)
                    }
                }
            }
            R.id.menu_audio_cache_folder -> selectAudioCacheFolder()
            R.id.menu_audio_cache_range -> showAudioCacheRange()
            R.id.menu_clear_current_audio_cache -> clearCurrentAudioCache()
            R.id.menu_edit_source -> AudioPlay.bookSource?.let {
                sourceEditResult.launch {
                    putExtra("sourceUrl", it.bookSourceUrl)
                }
            }

            /* 跳过片头片尾设定按钮 */
            R.id.menu_skip_credits -> AudioPlay.book?.let {
                showDialogFragment(AudioSkipCredits.newInstance(it))
            }

            R.id.menu_quality_visual -> {
                // 过渡未完成期间拦截连续点击，避免钉死/挂链时序被打断
                if (qualityUi.isTransitioning()) return true
                AppConfig.qualityVisual = !item.isChecked
                item.isChecked = AppConfig.qualityVisual
                qualityUi.applyQualityMode(true)
                if (!qualityUi.isQuality()) {
                    updateSpeed(AudioPlay.book?.getPlaySpeed() ?: 1.0f)
                    upTimerText()
                    upChapterInfo()
                }
                binding.titleBar.post { qualityUi.refreshTopBarColor() }
            }
            R.id.menu_log -> showDialogFragment<AppLogDialog>()
        }
        return super.onCompatOptionsItemSelected(item)
    }

    private fun selectAudioCacheFolder(onSelected: (() -> Unit)? = null) {
        pendingAudioCacheAction = onSelected
        audioCacheDirSelect.launch {
            title = getString(R.string.audio_cache_select_folder)
            mode = HandleFileContract.DIR_SYS
        }
    }

    private fun ensureAudioCacheFolder(action: () -> Unit) {
        val treeUri = AppConfig.audioCacheTreeUri
        lifecycleScope.launch {
            val available = withContext(IO) {
                runCatching { AudioCacheManager.isCacheDirAvailable(treeUri) }
                    .getOrDefault(false)
            }
            if (available) {
                action()
            } else {
                toastOnUi(
                    if (treeUri.isNullOrBlank()) R.string.audio_cache_folder_not_set
                    else R.string.audio_cache_folder_invalid
                )
                selectAudioCacheFolder(action)
            }
        }
    }

    private fun showAudioCacheRange() {
        val book = AudioPlay.book ?: return
        val chapterCount = AudioPlay.simulatedChapterSize.takeIf { it > 0 }
            ?: book.simulatedTotalChapterNum()
        if (chapterCount <= 0) return
        alert(titleResource = R.string.audio_cache_range) {
            val dialogBinding = DialogDownloadChoiceBinding.inflate(layoutInflater).apply {
                editStart.setText((AudioPlay.durChapterIndex + 1).toString())
                editEnd.setText(chapterCount.toString())
            }
            customView { dialogBinding.root }
            okButton {
                val start = dialogBinding.editStart.text?.toString()?.trim()?.toIntOrNull()
                val end = dialogBinding.editEnd.text?.toString()?.trim()?.toIntOrNull()
                val range = AudioCachePolicy.normalizeRange(
                    start = start?.minus(1) ?: -1,
                    endInclusive = end?.minus(1) ?: -1,
                    chapterCount = chapterCount,
                )
                if (range == null) {
                    toastOnUi(R.string.error_scope_input)
                    return@okButton
                }
                ensureAudioCacheFolder {
                    AudioCacheService.start(
                        this@AudioPlayActivity,
                        book.bookUrl,
                        range.first,
                        range.last,
                    )
                    toastOnUi(R.string.audio_cache_start_range)
                }
            }
            cancelButton()
        }
    }

    private fun clearCurrentAudioCache() {
        val book = AudioPlay.book ?: return
        val chapter = AudioPlay.durChapter ?: return
        ensureAudioCacheFolder {
            val treeUri = AppConfig.audioCacheTreeUri
            lifecycleScope.launch {
                val removed = withContext(IO) {
                    runCatching {
                        AudioCacheManager.removeCachedChapter(
                            treeUri,
                            book.bookUrl,
                            chapter,
                        )
                    }.getOrDefault(false)
                }
                if (removed) {
                    postEvent(
                        EventBus.AUDIO_CACHE_CHANGED,
                        AudioCacheStateChanged(
                            bookUrl = book.bookUrl,
                            key = AudioCacheKey.from(chapter),
                            cached = false,
                            treeUri = treeUri,
                        )
                    )
                    toastOnUi(R.string.audio_cache_current_chapter_cleared)
                } else {
                    toastOnUi(R.string.audio_cache_current_chapter_not_found)
                }
            }
        }
    }

    private fun initView() {
        observeEventSticky<AudioPlay.PlayMode>(EventBus.PLAY_MODE_CHANGED) {
            playMode = it
            updatePlayModeIcon()
        }
        binding.playerProgress.setOnSeekBarChangeListener(object : SeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                binding.tvDurTime.text = progress.toDurationTime()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                adjustProgress = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                adjustProgress = false
                AudioPlay.adjustProgress(seekBar.progress)
            }
        })
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            binding.tvSpeed.invisible()
        } else {
            updateSpeed(AudioPlayService.playSpeed)
            binding.tvSpeed.setOnClickListener {
                if (qualityUi.isQuality()) {
                    showSpeedSheet()
                } else {
                    speedControlPopup.showAsDropDown(it, 0, (-100).dpToPx(), Gravity.TOP)
                }
            }
        }

        binding.ivTimer.setOnClickListener { showTimerSheet() }
        binding.tvTimer.setOnClickListener { showTimerSheet() }
        binding.tvTimer.setOnLongClickListener {
            // 长按定时气泡直接关闭定时，单击仍走上面的定时设置弹窗
            AudioPlay.setTimer(0)
            true
        }
        binding.llPlayMenu.applyNavigationBarPadding()
        binding.qualityBottom.applyNavigationBarPadding()
        binding.fitPlaybackControls { qualityUi.isQuality() }
        qualityUi.onPlayClick = { playButton() }
        qualityUi.onLongClickPlay = {
            cancelSubtitleJumpLoading()
            AudioPlay.stop()
        }
        qualityUi.onSeekStart = { adjustProgress = true }
        qualityUi.onSeekChanged = { p -> binding.tvDurTime.text = p.toDurationTime() }
        qualityUi.onSeekStop = { p ->
            adjustProgress = false
            AudioPlay.adjustProgress(p)
        }
        qualityUi.progressProvider = { AudioPlay.durChapterPos to AudioPlay.durAudioSize }
        qualityUi.onProgressRestored = {
            // 切换皮肤对齐两条进度后回填左侧时间/右侧总时长，避免停在初始 0:00
            if (AudioPlay.durAudioSize > 0) {
                binding.tvAllTime.text = AudioPlay.durAudioSize.toDurationTime()
                if (!adjustProgress) binding.tvDurTime.text = AudioPlay.durChapterPos.toDurationTime()
            }
        }
        qualityUi.onTimerRefresh = { upTimerText() }
        qualityUi.playModeResId = AudioPlay.playMode.iconRes
        qualityUi.init()
        coverRotationController = CoverRotationController(
            subtitlePager.coverBinding.ivCover,
            isPlaying = { AudioPlay.status == Status.PLAY },
        ).also { it.sync() }
    }

    private fun updateSpeed(speed: Float) {
        if (!qualityUi.isQuality()) binding.tvSpeed.text = String.format(Locale.ROOT, "%.1fX", speed)
        binding.tvSpeed.contentDescription = getString(R.string.speed_control, speed)
    }

    /** 新 UI 用封面取色的 MD3 底部弹窗，经典界面保持原弹窗不变。 */
    private fun showTimerSheet() {
        if (qualityUi.isQuality()) {
            QualityTimerSheet(
                context = this,
                palette = qualityUi.currentPalette(),
                initialMinute = AudioPlayService.timeMinute,
                initialChapter = AudioPlayService.chapterToStop,
                useEpisodes = true,
                onApplyMinute = ::onSleepTimerMinute,
                onApplyChapter = ::onSleepTimerChapter,
            ).show()
        } else {
            showDialogFragment(
                SleepTimerDialog.newInstance(
                    AudioPlayService.timeMinute,
                    AudioPlayService.chapterToStop,
                    useEpisodes = true,
                )
            )
        }
    }

    private fun showSpeedSheet() {
        QualitySpeedSheet(
            context = this,
            palette = qualityUi.currentPalette(),
            initialSpeed = AudioPlayService.playSpeed,
            onSpeedChanged = { AudioPlay.setSpeed(it) },
        ).show()
    }

    private fun initListener() {
        binding.ivPlayMode.setOnClickListener {
            AudioPlay.changePlayMode()
        }
        binding.fabPlayStop.setOnClickListener {
            playButton()
        }
        binding.fabPlayStop.onLongClick {
            cancelSubtitleJumpLoading()
            AudioPlay.stop()
        }
        binding.ivSkipNext.setOnClickListener {
            cancelSubtitleJumpLoading()
            AudioPlay.next()
        }
        binding.ivSkipPrevious.setOnClickListener {
            cancelSubtitleJumpLoading()
            AudioPlay.prev()
        }
        binding.ivChapter.setOnClickListener {
            AudioPlay.book?.let {
                tocActivityResult.launch(it.bookUrl)
            }
        }
    }

    private fun updatePlayModeIcon() {
        binding.ivPlayMode.setImageResource(playMode.iconRes)
        if (qualityUi.isQuality()) qualityUi.refreshPlayModeIcon(playMode.iconRes)
    }

    private fun upCover(path: String?) {
        if (path.isNullOrBlank() || AppConfig.useDefaultCover) {
            // A reused player must also cancel the previous book's pending background request.
            val requests = Glide.with(this)
            requests.clear(binding.ivBg)
            requests.clear(subtitlePager.coverBinding.ivCover)
            binding.ivBg.setImageDrawable(null)
            subtitlePager.coverBinding.ivCover.setImageDrawable(BookCover.defaultDrawable)
            qualityUi.setCover(null, null)
            return
        }
        val sourceOrigin = AudioPlay.book?.getCoverSourceOrigin()
        BookCover.load(this, path, sourceOrigin = sourceOrigin) {
            BookCover.loadBlur(this, path, sourceOrigin = sourceOrigin)
                .into(binding.ivBg)
        }.into(subtitlePager.coverBinding.ivCover)
        qualityUi.setCover(path, sourceOrigin)
    }

    /** 判断一行/整段歌词是否为缺失占位：空白、或引号括号标点包裹的英文占位词（null/nil/none/undefined，忽略大小写）。 */
    private fun isBlankLyricText(raw: String?): Boolean {
        val t = raw.orEmpty().trim().trim(
            '"', '\'', '“', '”', '‘', '’', '「', '」', ' ', '　',
            '[', ']', '(', ')', '.', ',', '，', '。', '-', '—', ':', '：',
        )
        if (t.isEmpty()) return true
        return t.lowercase() in setOf("null", "nil", "none", "undefined")
    }

    /**
     * 过滤书源给出的非法歌词：字面 null/nil/none/undefined（含标点包裹）、弹幕 XML/HTML、
     * 以及不含 LRC 时间轴的纯元信息，统一按「无字幕」处理，避免显示 "null" 或空列表。
     */
    private fun normalizeLyric(raw: String?): String? {
        if (raw == null || isBlankLyricText(raw)) return null
        val text = raw.trim()
        if (text.lowercase(Locale.ROOT) in invalidLyricLiterals) return null
        if (text.startsWith("<")) return null
        if (!lrcTimeRegex.containsMatchIn(text)) return null
        return text
    }

    override fun upLyric(rawLyric: String?) {
        // 入口先清洗：源把“无字幕”写成空串或字面量 "null" 时，一律按无歌词处理，
        // 不把 "null" 传给第三方歌词库，也不进字幕列表。
        val lyric = normalizeLyric(rawLyric)
        // 重复上报同一份歌词不推进代际，避免把正在解析中的那次结果误丢掉
        if (oldLyric == lyric) {
            // 无字幕状态恢复前台时会再次上报 null：即使跳过重复解析，也要继续保证旧时间线已清空且隐藏
            if (lyric == null) {
                clearLyricViewTimeline()
            }
            return
        }
        val generation = ++lyricLoadGeneration
        oldLyric = lyric
        lyricViewX.gone()
        // 换章先清掉上一章的时间轴，并让旧字幕行暂时不可点、清掉选中索引：
        // 新歌词只有元信息时解析结果为空，不能让旧字幕继续用旧时间跳转；
        // 也不能立刻清空列表，否则相邻两章都有字幕时会先闪一下封面页
        lyricTimes = emptyList()
        subtitlePager.beginChapterSwitch()
        if (lyric.isNullOrBlank()) {
            clearLyricViewTimeline()
            subtitlePager.setSubtitles(emptyList())
            subtitlePager.endChapterSwitch()
            return
        }
        lifecycleScope.launch {
            // Sources may return only LRC metadata when no subtitles are available.
            val parsed = withContext(Default) {
                LyricUtil.parseLrc(arrayOf(lyric, null))
            }
            // 结果已过期：新的换章流程会自己收尾
            if (generation != lyricLoadGeneration) return@launch
            if (oldLyric != lyric) return@launch
            // 过滤空行与缺失占位（null/nil/none/undefined）：解析出的无效条目不能同时进列表与 LyricViewX
            val allEntries = parsed.orEmpty()
            val lyricEntries = allEntries.filter { !isBlankLyricText(it.text) }
            // 本章没有时间轴：这时才退回封面页
            if (lyricEntries.isNullOrEmpty()) {
                clearLyricViewTimeline()
                subtitlePager.setSubtitles(emptyList())
                subtitlePager.endChapterSwitch()
                return@launch
            }
            lyricTimes = lyricEntries.map(LyricEntry::time)
            subtitlePager.setSubtitles(lyricEntries.map(LyricEntry::text))
            subtitlePager.endChapterSwitch()
            if (!lyricOn) {
                lyricOn = true
                lyricViewX.apply {
                    setLabel("")
                    setNormalTextSize(50F)
                    setCurrentTextSize(60F)
                    setTimelineTextColor(accentColor)
                    setDraggable(true, object : OnPlayClickListener {
                        override fun onPlayClick(time: Long): Boolean {
                            jumpToSubtitleTime(time)
                            return true
                        }
                    })
                }
            }
            // Keep lyrics out of the draw pass until ConstraintLayout has assigned their width.
            if (!qualityUi.isQuality()) lyricViewX.invisible()
            fun loadLyricWhenWide(view: View) {
                if (generation != lyricLoadGeneration) return
                if (oldLyric != lyric) return
                // LyricViewX subtracts 16dp padding on both sides before building StaticLayout.
                if (view.width <= 32.dpToPx()) {
                    view.doOnNextLayout(::loadLyricWhenWide)
                } else {
                    lyricViewX.loadLyric(lyricEntries)
                    if (!qualityUi.isQuality()) lyricViewX.visible()
                    upLyricP(AudioPlay.durChapterPos)
                }
            }
            lyricViewX.doOnLayout(::loadLyricWhenWide)
        }
    }
    /** 无字幕或解析为空时同步清空 LyricViewX 的旧时间线，避免恢复/切皮肤时旧字幕回显。 */
    private fun clearLyricViewTimeline() {
        lyricTimes = emptyList()
        lyricViewX.loadLyric(emptyList())
        lyricViewX.gone()
    }

    override fun upLyricP(position: Int) {
        lyricViewX.updateTime(position.toLong(), false)
        subtitlePager.setActiveIndex(
            activeLyricIndex(position.toLong()),
            smoothOnAutoChange = AudioPlay.status == Status.PLAY && !adjustProgress,
        )
    }

    /** 先错位再归位，绕过 LyricViewX「行号未变则跳过」的刷新判断。 */
    private fun forceLyricToCurrent() {
        if (lyricTimes.isEmpty()) return
        val index = activeLyricIndex(AudioPlay.durChapterPos.toLong())
            .coerceIn(0, lyricTimes.lastIndex)
        val nudge = if (index > 0) index - 1 else (index + 1).coerceAtMost(lyricTimes.lastIndex)
        lyricViewX.updateTime(lyricTimes[nudge], true)
        lyricViewX.updateTime(lyricTimes[index], true)
    }

    private fun activeLyricIndex(positionMs: Long): Int {
        var low = 0
        var high = lyricTimes.lastIndex
        var result = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lyricTimes[mid] <= positionMs) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    private fun jumpToSubtitleTime(time: Long) {
        AudioPlay.adjustProgress(time.toInt())
        if (AudioPlay.durMediaUrl.isNotEmpty()) {
            when (AudioPlay.status) {
                Status.PLAY -> Unit
                Status.PAUSE -> AudioPlay.resume(this)
                else -> AudioPlay.loadOrUpPlayUrl()
            }
            return
        }
        if (AudioPlay.status == Status.PLAY) {
            subtitleJumpLoading = true
            showPlaybackLoading(true)
        }
        AudioPlay.loadOrUpPlayUrl()
    }

    private fun cancelSubtitleJumpLoading() {
        if (!subtitleJumpLoading) return
        subtitleJumpLoading = false
        showPlaybackLoading(false)
    }

    private fun showPlaybackLoading(showLoading: Boolean) {
        if (qualityUi.isQuality()) {
            // 新 UI：加载圈画在自建播放键内，不再驱动老 fab 槽里的 spinner，避免隐藏父内仍占帧
            qualityUi.setLoading(showLoading)
        } else {
            binding.progressLoading.visible(showLoading)
            qualityUi.setLoading(showLoading)
        }
    }

    private fun applyPlaybackState(status: Int) {
        if (status == Status.PLAY) {
            binding.fabPlayStop.setImageResource(R.drawable.ic_pause_24dp)
        } else {
            binding.fabPlayStop.setImageResource(R.drawable.ic_play_24dp)
        }
        qualityUi.setPlaying(status == Status.PLAY, true)
        if (status == Status.PLAY) {
            binding.progressLoading.gone()
            qualityUi.setLoading(false)
        }
        coverRotationController?.sync()
    }

    private fun playButton(noLyr: Boolean = true) {
        cancelSubtitleJumpLoading()
        val status = AudioPlay.status
        when (status) {
            Status.PLAY if noLyr -> {
                AudioPlay.pause(this)
            }
            Status.PAUSE -> {
                AudioPlay.resume(this)
            }
            else -> {
                AudioPlay.loadOrUpPlayUrl()
            }
        }
    }

    override val oldBook: Book?
        get() = AudioPlay.book

    override fun changeTo(
        source: BookSource,
        book: Book,
        toc: List<BookChapter>,
        onSuccess: () -> Unit,
    ) {
        if (book.isAudio) {
            viewModel.changeTo(source, book, toc, onSuccess)
        } else {
            cancelSubtitleJumpLoading()
            AudioPlay.stop()
            lifecycleScope.launch {
                withContext(IO) {
                    AudioPlay.book?.migrateTo(book, toc)
                    book.removeType(BookType.updateError)
                    replaceBookAfterSourceChange(AudioPlay.book, book, toc)
                }
                onSuccess()
                startActivityForBook(book)
                finish()
            }
        }
    }

    override fun finish() {
        val book = AudioPlay.book ?: return super.finish()
        if (AudioPlay.inBookshelf) {
            callBackBookEnd()
            return super.finish()
        }
        if (!AppConfig.showAddToShelfAlert) {
            callBackBookEnd()
            viewModel.removeFromBookshelf { super.finish() }
        } else {
            alert(title = getString(R.string.add_to_bookshelf)) {
                setMessage(getString(R.string.check_add_bookshelf, book.name))
                okButton {
                    AudioPlay.book?.removeType(BookType.notShelf)
                    AudioPlay.book?.save()
                    SourceCallBack.callBackBook(SourceCallBack.ADD_BOOK_SHELF, AudioPlay.bookSource, AudioPlay.book)
                    AudioPlay.inBookshelf = true
                    setResult(RESULT_OK)
                }
                noButton {
                    callBackBookEnd()
                    viewModel.removeFromBookshelf { super.finish() }
                }
            }
        }
    }

    private fun callBackBookEnd() {
        SourceCallBack.callBackBook(SourceCallBack.END_READ, AudioPlay.bookSource, AudioPlay.book, AudioPlay.durChapter)
    }

    override fun onDestroy() {
        super.onDestroy()
        coverRotationController?.dispose()
        qualityUi.release()
        if (AudioPlay.status != Status.PLAY) {
            AudioPlay.stop()
        }
        AudioPlay.unregister(this)
    }

    @SuppressLint("SetTextI18n")
    override fun observeLiveBus() {
        observeEvent<Boolean>(EventBus.MEDIA_BUTTON) {
            if (it) {
                playButton()
            }
        }
        observeEventSticky<Int>(EventBus.AUDIO_STATE) {
            AudioPlay.status = it
            if (subtitleJumpLoading && it == Status.STOP && AudioPlayService.isRun) {
                // 字幕跳段加载链路内部重新 prepare 发出的过渡 STOP：保持原播放按钮外观与加载圈
                coverRotationController?.sync()
                return@observeEventSticky
            }
            if (subtitleJumpLoading && it != Status.PLAY) {
                subtitleJumpLoading = false
                showPlaybackLoading(false)
            }
            if (it == Status.PLAY) {
                subtitleJumpLoading = false
            }
            applyPlaybackState(it)
        }
        observeEventSticky<String>(EventBus.AUDIO_SUB_TITLE) {
            binding.tvSubTitle.text = it
            val chapterSize = AudioPlay.simulatedChapterSize
            val chapterTitle = it.orEmpty()
            // 章节名原样展示，不再叠加「第 N 章」前缀；序号由 tvChapterIndex 单独承担
            qualityUi.setChapter(chapterTitle)
            if (chapterSize > 0) {
                binding.tvChapterIndex.text = getString(
                    R.string.audio_chapter_progress,
                    AudioPlay.durChapterIndex + 1,
                    chapterSize,
                )
                if (!qualityUi.isQuality()) binding.tvChapterIndex.visible()
            } else {
                binding.tvChapterIndex.gone()
            }
            binding.ivSkipPrevious.isEnabled = AudioPlay.durChapterIndex > 0
            binding.ivSkipNext.isEnabled =
                AudioPlay.durChapterIndex < AudioPlay.simulatedChapterSize - 1
        }
        observeEventSticky<Int>(EventBus.AUDIO_SIZE) {
            binding.playerProgress.max = it
            binding.tvAllTime.text = it.toDurationTime()
            qualityUi.syncFromOld()
        }
        observeEventSticky<Int>(EventBus.AUDIO_PROGRESS) {
            if (!adjustProgress) {
                binding.playerProgress.progress = it
                binding.tvDurTime.text = it.toDurationTime()
            }
            qualityUi.syncFromOld()
        }
        observeEventSticky<Int>(EventBus.AUDIO_BUFFER_PROGRESS) {
            binding.playerProgress.secondaryProgress = it
        }
        observeEventSticky<Float>(EventBus.AUDIO_SPEED, observer = ::updateSpeed)
        observeEventSticky<Int>(EventBus.AUDIO_DS) { upTimerText() }
        observeEventSticky<Int>(EventBus.AUDIO_CHAPTER_STOP) { upTimerText() }
    }

    private fun upTimerText() {
        if (qualityUi.isTimerHiddenByList) return
        val chapter = AudioPlayService.chapterToStop
        val minute = AudioPlayService.timeMinute
        when {
            chapter > 0 -> {
                binding.tvTimer.text = getString(R.string.audio_stop_chapters, chapter)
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

    override fun onSleepTimerMinute(minute: Int) {
        AudioPlay.setTimer(minute)
    }

    override fun onSleepTimerChapter(count: Int) {
        AudioPlay.setChapterStop(count)
    }

    /** 按当前章节信息回填章名与序号行；切回老 UI 后主动调用，不依赖章节事件重发。 */
    private fun upChapterInfo() {
        val chapterTitle = AudioPlay.book?.durChapterTitle.orEmpty()
        binding.tvSubTitle.text = chapterTitle
        val chapterSize = AudioPlay.simulatedChapterSize
        qualityUi.setChapter(chapterTitle)
        if (chapterSize > 0) {
            binding.tvChapterIndex.text = getString(
                R.string.audio_chapter_progress,
                AudioPlay.durChapterIndex + 1,
                chapterSize,
            )
            if (!qualityUi.isQuality()) binding.tvChapterIndex.visible()
        } else {
            binding.tvChapterIndex.gone()
        }
        binding.ivSkipPrevious.isEnabled = AudioPlay.durChapterIndex > 0
        binding.ivSkipNext.isEnabled = AudioPlay.durChapterIndex < chapterSize - 1
    }

    override fun upLoading(loading: Boolean) {
        runOnUiThread {
            if (subtitleJumpLoading && !loading &&
                (AudioPlay.durMediaUrl.isEmpty() || AudioPlay.status != Status.PLAY)
            ) {
                // 未拿到资源或播放出错：退出播放中加载态，回到真实 STOP 的播放三角
                if (AudioPlay.durMediaUrl.isEmpty()) AudioPlay.status = Status.STOP
                subtitleJumpLoading = false
                showPlaybackLoading(false)
                applyPlaybackState(AudioPlay.status)
                return@runOnUiThread
            }
            // 播放态即非加载态：缓存/预加载命中时上游可能不再发 upLoading(false)
            val showLoading = subtitleJumpLoading || (loading && AudioPlay.status != Status.PLAY)
            showPlaybackLoading(showLoading)
        }
    }
}

private val lrcTimeRegex = Regex("\\[\\d{1,2}:\\d{2}(?:[.:]\\d{1,3})?\\]")
private val invalidLyricLiterals = setOf("null", "nil", "none", "undefined")

internal fun ActivityAudioPlayBinding.fitPlaybackControls(isQuality: () -> Boolean) {
    val icons = listOf(ivTimer, ivSkipPrevious, ivSkipNext, ivPlayMode, ivChapter)
    val iconWidth = ivTimer.layoutParams.width
    val playSlot = fabPlayStop.parent as View
    llPlayMenu.addOnLayoutChangeListener { menu, _, _, _, _, _, _, _, _ ->
        // 新 UI 下老按钮已移入质量底部区，禁止此监听覆盖新 UI 图标尺寸
        if (isQuality()) return@addOnLayoutChangeListener
        // Keep the speed label and play button intact when the weighted gaps reach zero.
        val available = menu.width - menu.paddingLeft - menu.paddingRight -
                playSlot.width - tvSpeed.width
        val targetWidth = (available / icons.size).coerceIn(1, iconWidth)
        icons.forEach { icon ->
            if (icon.layoutParams.width != targetWidth) {
                icon.updateLayoutParams { width = targetWidth }
            }
        }
    }
}
