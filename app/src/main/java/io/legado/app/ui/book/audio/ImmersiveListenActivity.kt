package io.legado.app.ui.book.audio

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.SeekBar
import androidx.activity.addCallback
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.dirror.lyricviewx.LyricUtil
import com.dirror.lyricviewx.OnPlayClickListener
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
import io.legado.app.help.book.removeType
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.theme.ThemeStore.Companion.accentColor
import io.legado.app.model.BookCover
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.model.SourceCallBack
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.changesource.ChangeBookSourceDialog
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.page.entities.TextParagraph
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
    private var adjustProgress = false
    private var lyricOn = false
    private var menuCustomBtn: MenuItem? = null
    private var subtitleKey: String? = null
    private var currentParagraphs: List<TextParagraph> = emptyList()
    private var currentSpeechParagraph = -1

    private val tocActivityResult = registerForActivityResult(TocActivityResult()) {
        it?.let { result ->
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

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        onBackPressedDispatcher.addCallback(this) { finish() }
        binding.titleBar.setBackgroundResource(R.color.transparent)
        if (ReadBook.book == null) {
            super.finish()
            return
        }
        BaseReadAloudService.immersiveListenActive = true
        initView()
        initListener()
        upBookInfo()
        if (!BaseReadAloudService.isRun) {
            ReadAloud.play(this, play = true)
        }
    }

    override fun onResume() {
        super.onResume()
        BaseReadAloudService.onReadAloudUiChanged(ImmersiveListenActivity::class.java)
        upChapterInfo()
        upPlayState()
        upTimerText()
        refreshSubtitleAndProgress()
    }

    override fun onPause() {
        super.onPause()
        ReadBook.saveRead()
    }

    override fun onDestroy() {
        super.onDestroy()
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
        binding.playerProgress.setOnSeekBarChangeListener(object : SeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) binding.tvDurTime.text = "$progress%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                adjustProgress = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                adjustProgress = false
                seekToParagraph(seekBar.progress)
            }
        })
        // 语速与 TTS 设置仍由正文朗读菜单管理，这里只做只读展示
        val speed = if (AppConfig.ttsFlowSys) 1.0f else (AppConfig.ttsSpeechRate + 5) / 10f
        binding.tvSpeed.text = String.format(Locale.ROOT, "%.1fX", speed)
        binding.ivTimer.setOnClickListener {
            showDialogFragment(
                SleepTimerDialog.newInstance(
                    BaseReadAloudService.timeMinute,
                    BaseReadAloudService.chapterToStop,
                    useEpisodes = true,
                )
            )
        }
        binding.llPlayMenu.applyNavigationBarPadding()
        binding.fitPlaybackControls()
    }

    private fun initListener() {
        binding.ivPlayMode.setOnClickListener {
            binding.ivPlayMode.setImageResource(ImmersiveListenState.nextPlayMode().iconRes)
        }
        binding.fabPlayStop.setOnClickListener { playButton() }
        binding.fabPlayStop.onLongClick {
            ReadAloud.stop(this)
            finish()
        }
        binding.ivSkipNext.setOnClickListener { ReadAloud.nextChapter(this) }
        binding.ivSkipPrevious.setOnClickListener { ReadAloud.prevChapter(this) }
        binding.ivChapter.setOnClickListener {
            ReadBook.book?.let { tocActivityResult.launch(it.bookUrl) }
        }
    }

    private fun playButton() {
        when {
            BaseReadAloudService.isPlay() -> ReadAloud.pause(this)
            BaseReadAloudService.isRun -> ReadAloud.resume(this)
            else -> ReadAloud.play(this, play = true)
        }
    }

    private fun upPlayState() {
        binding.fabPlayStop.setImageResource(
            if (BaseReadAloudService.isPlay()) R.drawable.ic_pause_24dp
            else R.drawable.ic_play_24dp
        )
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
        binding.tvSubTitle.text = ReadBook.curTextChapter?.chapter?.title ?: book.durChapterTitle
        if (chapterSize > 0) {
            binding.tvChapterIndex.text = getString(
                R.string.immersive_chapter_progress,
                ReadBook.durChapterIndex + 1,
                chapterSize,
            )
            binding.tvChapterIndex.visible()
        } else {
            binding.tvChapterIndex.gone()
        }
        binding.ivSkipPrevious.isEnabled = ReadBook.durChapterIndex > 0
        binding.ivSkipNext.isEnabled = ReadBook.durChapterIndex < chapterSize - 1
        binding.ivPlayMode.setImageResource(ImmersiveListenState.playMode.iconRes)
        refreshSubtitleAndProgress()
    }

    private fun upCover(path: String?, sourceOrigin: String?) {
        if (path.isNullOrBlank() || AppConfig.useDefaultCover) {
            val requests = Glide.with(this)
            requests.clear(binding.ivBg)
            requests.clear(binding.ivCover)
            binding.ivBg.setImageDrawable(null)
            binding.ivCover.setImageDrawable(BookCover.defaultDrawable)
            return
        }
        BookCover.load(this, path, sourceOrigin = sourceOrigin) {
            BookCover.loadBlur(this, path, sourceOrigin = sourceOrigin)
                .into(binding.ivBg)
        }.into(binding.ivCover)
    }

    private fun upTimerText() {
        val chapter = BaseReadAloudService.chapterToStop
        val minute = BaseReadAloudService.timeMinute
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
    }

    /**
     * 从正文自然段构造字幕，只保留小说文本文字，去掉评论、图片气泡与首行缩进。
     */
    private fun cleanParagraphText(paragraph: TextParagraph): String {
        return paragraph.textLines.asSequence()
            .filter { !it.isImage && !it.isHtml && !it.isTableRow && !it.isReviewTitle }
            .joinToString("") { it.text }
            .trimStart('　', ' ')
            .trimEnd()
    }

    private fun refreshSubtitleAndProgress() {
        val textChapter = ReadBook.curTextChapter
        val paragraphs = textChapter?.getParagraphs(false).orEmpty()
        val cleaned = paragraphs.map(::cleanParagraphText)
        val key = listOfNotNull(
            ReadBook.book?.bookUrl,
            textChapter?.chapter?.url,
            paragraphs.size,
            cleaned.firstOrNull()?.take(12),
            cleaned.lastOrNull()?.take(12),
        ).joinToString("|")
        currentParagraphs = paragraphs
        currentSpeechParagraph = if (paragraphs.isEmpty()) {
            -1
        } else {
            val pos = BaseReadAloudService.readAloudChapterStart
            paragraphs.indexOfFirst { pos in it.chapterIndices }
                .takeIf { it >= 0 }
                ?: paragraphs.indexOfLast { it.chapterPosition <= pos }.coerceAtLeast(0)
        }
        val percent = if (paragraphs.isNotEmpty()) {
            (currentSpeechParagraph + 1) * 100 / paragraphs.size
        } else {
            0
        }
        if (!adjustProgress) binding.playerProgress.progress = percent
        binding.tvDurTime.text = "$percent%"
        binding.tvAllTime.text = "100%"
        if (key != subtitleKey) {
            subtitleKey = key
            loadSubtitles(cleaned, key)
        } else if (lyricOn && currentSpeechParagraph >= 0) {
            binding.lyricViewX.updateTime(currentSpeechParagraph * 1000L, false)
        }
    }

    private fun loadSubtitles(paragraphs: List<String>, key: String) {
        if (paragraphs.isEmpty()) {
            binding.lyricViewX.gone()
            return
        }
        val lrc = buildString {
            paragraphs.forEachIndexed { index, text ->
                append(
                    String.format(
                        Locale.ROOT,
                        "[%02d:%02d.00]%s\n",
                        index / 60,
                        index % 60,
                        text,
                    )
                )
            }
        }
        lifecycleScope.launch {
            val entries = withContext(Default) { LyricUtil.parseLrc(arrayOf(lrc, null)) }
            if (subtitleKey != key || entries.isNullOrEmpty()) return@launch
            if (!lyricOn) {
                lyricOn = true
                binding.lyricViewX.apply {
                    setLabel("")
                    setNormalTextSize(38F)
                    setCurrentTextSize(46F)
                    setTimelineTextColor(accentColor)
                    setDraggable(true, object : OnPlayClickListener {
                        override fun onPlayClick(time: Long): Boolean {
                            val index = (time / 1000L).toInt().coerceIn(0, currentParagraphs.lastIndex)
                            seekToParagraphIndex(index)
                            return true
                        }
                    })
                }
            }
            binding.lyricViewX.invisible()
            fun loadWhenWide(view: View) {
                if (subtitleKey != key) return
                if (view.width <= 32.dpToPx()) {
                    view.doOnNextLayout(::loadWhenWide)
                } else {
                    binding.lyricViewX.loadLyric(entries)
                    binding.lyricViewX.visible()
                    if (currentSpeechParagraph >= 0) {
                        binding.lyricViewX.updateTime(currentSpeechParagraph * 1000L, false)
                    }
                }
            }
            binding.lyricViewX.doOnLayout(::loadWhenWide)
        }
    }

    private fun seekToParagraph(percent: Int) {
        if (currentParagraphs.isEmpty()) return
        val index = (percent / 100f * currentParagraphs.size).toInt()
            .coerceIn(0, currentParagraphs.lastIndex)
        seekToParagraphIndex(index)
    }

    private fun seekToParagraphIndex(index: Int) {
        val paragraph = currentParagraphs.getOrNull(index) ?: return
        val textChapter = ReadBook.curTextChapter ?: return
        val position = paragraph.chapterPosition
        val pageIndex = textChapter.getPageIndexByCharIndex(position)
        val startPos = (position - textChapter.getReadLength(pageIndex)).coerceAtLeast(0)
        ReadAloud.play(this, play = true, pageIndex = pageIndex, startPos = startPos)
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
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onMenuOpened(featureId: Int, menu: Menu): Boolean {
        menu.findItem(R.id.menu_login)?.isVisible = ReadBook.bookSource?.hasLogin() == true
        menu.findItem(R.id.menu_wake_lock)?.isChecked =
            getPrefBoolean(PreferKey.readAloudWakeLock, false)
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
                if (BaseReadAloudService.isRun) {
                    ReadAloud.play(this@ImmersiveListenActivity, play = true)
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

    override fun observeLiveBus() {
        observeEvent<Boolean>(EventBus.MEDIA_BUTTON) {
            if (it) playButton()
        }
        observeEventSticky<Int>(EventBus.ALOUD_STATE) {
            upPlayState()
            upChapterInfo()
        }
        observeEventSticky<Int>(EventBus.TTS_PROGRESS) {
            upChapterInfo()
        }
        observeEventSticky<Int>(EventBus.READ_ALOUD_DS) { upTimerText() }
        observeEventSticky<Int>(EventBus.READ_ALOUD_CHAPTER_STOP) { upTimerText() }
        observeEvent<Boolean>(EventBus.READ_ALOUD_FOLLOW) { upChapterInfo() }
        observeEvent<String>(EventBus.SOURCE_CHANGED) { upBookInfo() }
    }
}
