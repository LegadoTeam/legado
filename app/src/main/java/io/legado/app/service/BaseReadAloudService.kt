@file:Suppress("DEPRECATION")

package io.legado.app.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import androidx.annotation.CallSuper
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.MediaHelp
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.glide.ImageLoader
import io.legado.app.lib.permission.Permissions
import io.legado.app.lib.permission.PermissionsCompat
import io.legado.app.model.AudioPlay
import io.legado.app.model.CacheBook
import io.legado.app.model.ChapterLoadResult
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.model.ParagraphTtsStart
import io.legado.app.model.ParagraphTtsStopped
import io.legado.app.receiver.MediaButtonReceiver
import io.legado.app.ui.book.audio.ImmersiveListenState
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.ui.book.read.paragraph.ParagraphAloudHighlight
import io.legado.app.ui.book.read.paragraph.ParagraphPosition
import io.legado.app.utils.LogUtils
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.broadcastPendingIntent
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.observeEvent
import io.legado.app.utils.observeSharedPreferences
import io.legado.app.utils.postEvent
import io.legado.app.utils.toastOnUi
import java.text.BreakIterator
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import splitties.systemservices.audioManager
import splitties.systemservices.notificationManager
import splitties.systemservices.powerManager
import splitties.systemservices.telephonyManager
import splitties.systemservices.wifiManager

internal fun shouldRewindReadAloudToSentenceStart(
    rewindToSentenceStart: Boolean,
    toLast: Boolean
): Boolean = rewindToSentenceStart && !toLast

internal fun shouldPlayParagraphCommand(
    requestedPlay: Boolean,
    preservePlaybackState: Boolean,
    paused: Boolean,
): Boolean = requestedPlay && (!preservePlaybackState || !paused)

internal fun shouldLoadDetachedParagraphChapter(
    waiting: Boolean,
    following: Boolean,
    alreadyLoading: Boolean,
): Boolean = waiting && !following && !alreadyLoading

internal fun findReadAloudSentenceStart(text: String, visibleOffset: Int): Int {
    if (text.isEmpty()) return 0
    val limit = visibleOffset.coerceIn(0, text.length)
    val sentenceIterator = BreakIterator.getSentenceInstance().apply { setText(text) }
    val searchOffset = if (limit < text.length) limit + 1 else limit
    return sentenceIterator.preceding(searchOffset).coerceAtLeast(0)
}

/**
 * 朗读服务
 */
abstract class BaseReadAloudService : BaseService(),
    AudioManager.OnAudioFocusChangeListener {

    data class ParagraphProgress(
        val bookUrl: String,
        val chapterIndex: Int,
        val chapterPosition: Int,
        val anchor: Book.ParagraphAnchor
    )

    companion object {
        @Volatile private var currentService: BaseReadAloudService? = null

        fun currentParagraphProgress(): ParagraphProgress? = currentService?.let { service ->
            if (isRun && service.paragraphMode) service.lastStartedParagraphProgress else null
        }

        /** Resolve visible speech from the active service, never from the browsing position. */
        internal fun currentParagraphHighlight(): ParagraphAloudHighlight? {
            val service = currentService ?: return null
            if (!isPlay() || !service.isParagraphPlaybackCurrent()) return null
            val chapter = service.textChapter?.chapter ?: return null
            val progress = service.lastStartedParagraphProgress ?: return null
            val item = service.paragraphSpeechItems.getOrNull(service.nowSpeak)?.item ?: return null
            if (progress.bookUrl != chapter.bookUrl || progress.chapterIndex != chapter.index ||
                progress.anchor.chapterUrl != chapter.url || progress.anchor.itemId != item.id ||
                readAloudChapterIndex != chapter.index || readAloudChapterStart < 0
            ) return null
            return ParagraphAloudHighlight(chapter.bookUrl, chapter.url, item.id, readAloudChapterStart)
        }

        internal fun continuePendingChapter(index: Int) {
            val service = currentService ?: return
            val previous = service.textChapter?.chapter ?: return
            if (!isPlay() || !shouldSyncSpeechNavigation() || previous.index == index ||
                previous.bookUrl != ReadBook.book?.bookUrl || index != ReadBook.durChapterIndex
            ) return
            if (service.paragraphMode) {
                if (service.waitingParagraphChapterIndex != index || service.paragraphDetachedLoadStarted) return
                service.paragraphDetachedLoadStarted = true
            }
            service.loadSpeechChapterOnly(index)
        }

        fun cancelParagraphChapterPlayback() {
            val service = currentService ?: return
            service.lifecycleScope.launch(Main.immediate) {
                if (currentService === service && service.paragraphMode) {
                    service.invalidateParagraphPlayback()
                }
            }
        }

        @JvmStatic
        var isRun = false
            private set

        @JvmStatic
        var pause = true
            private set

        @JvmStatic
        var timeMinute: Int = 0
            private set

        @JvmStatic
        var chapterToStop: Int = 0
            private set

        fun isPlay(): Boolean {
            return isRun && !pause
        }

        private const val TAG = "BaseReadAloudService"
        private val speechFollowState = SpeechFollowState()

        /** 当前朗读所在章节索引(朗读游标),脱离跟随后与显示章节可能不同; -1 表示无 */
        @JvmStatic
        @Volatile
        var readAloudChapterIndex: Int = -1
            private set

        /** 当前朗读位置在章内的字符偏移(朗读游标); -1 表示无。由 upTtsProgress 持续更新, 进程内存活。 */
        @JvmStatic
        @Volatile
        var readAloudChapterStart: Int = -1
            private set

        @JvmStatic
        val followReadAloudPosition: Boolean
            get() = speechFollowState.followReadAloudPosition

        val isPositionChangePending get() = speechFollowState.pendingPosition != null

        val isFollowingOrPendingFollow get() = speechFollowState.isFollowingOrPendingFollow

        fun beginPositionChange(willFollow: Boolean = false): Long =
            speechFollowState.beginPositionChange(willFollow)

        fun finishPositionChange(token: Long) = speechFollowState.finishPositionChange(token)

        /** 沉浸听书界面是否处于前台；仅在其激活时启用沉浸听书的附加行为，避免影响普通朗读 */
        @JvmStatic
        @Volatile
        var immersiveListenActive = false

        /** 状态栏播放控件点击后应打开的界面，保证“从哪进从哪出” */
        @JvmStatic
        @Volatile
        var readAloudUiActivity: Class<*>? = null

        @JvmStatic
        fun onReadAloudUiChanged(activity: Class<*>) {
            readAloudUiActivity = activity
            currentService?.refreshNotification()
        }

        @JvmStatic
        fun detachReadAloudFollow() {
            speechFollowState.detachForManualNavigation()
            postEvent(EventBus.READ_ALOUD_FOLLOW, speechFollowState.followReadAloudPosition)
        }

        @JvmStatic
        fun restoreReadAloudFollow() {
            speechFollowState.restoreForNewSpeechSession()
            postEvent(EventBus.READ_ALOUD_FOLLOW, speechFollowState.followReadAloudPosition)
        }

        @JvmStatic
        fun shouldSyncSpeechNavigation(): Boolean {
            return speechFollowState.shouldSyncSpeechNavigation()
        }

        @JvmStatic
        internal fun updateReadAloudChapterIndex(index: Int) {
            readAloudChapterIndex = index
        }

        @JvmStatic
        fun shouldApplySpeechProgressToVisibleReader(isSpeechPlaying: Boolean): Boolean {
            return speechFollowState.shouldApplySpeechProgressToVisibleReader(isSpeechPlaying)
        }

        @JvmStatic
        fun nextChapterDecision(
            hasNextSpeechChapter: Boolean,
            visibleSyncMoved: Boolean
        ): SpeechFollowState.NextChapterDecision {
            return speechFollowState.nextChapterDecision(
                hasNextSpeechChapter = hasNextSpeechChapter,
                visibleSyncMoved = visibleSyncMoved
            )
        }
    }

    private val useWakeLock = appCtx.getPrefBoolean(PreferKey.readAloudWakeLock, false)
    private val wakeLock by lazy {
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "legado:ReadAloudService")
            .apply {
                this.setReferenceCounted(false)
            }
    }
    private val wifiLock by lazy {
        @Suppress("DEPRECATION")
        wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "legado:AudioPlayService")
            ?.apply {
                setReferenceCounted(false)
            }
    }
    private val mFocusRequest: AudioFocusRequestCompat by lazy {
        MediaHelp.buildAudioFocusRequestCompat(this)
    }
    private val mediaSessionCompat by lazy {
        MediaSessionCompat(this, "readAloud")
    }
    private val phoneStateListener by lazy {
        ReadAloudPhoneStateListener()
    }
    internal var contentList = emptyList<String>()
    internal var readAloudUnits = emptyList<ReadAloudSpeechUnit>()
        private set
    /** 本章是否存在可朗读正文；从头就没有正文的章节不再单章循环空转。 */
    internal var chapterHasReadableText = false
    /** 连续无可读内容的章节数；遇到正常可读章节复位。 */
    internal var consecutiveSilentChapters = 0
    internal var nowSpeak: Int = 0
    internal var readAloudNumber: Int = 0
    internal var textChapter: TextChapter? = null
    internal var pageIndex = 0
    private var needResumeOnAudioFocusGain = false
    private var needResumeOnCallStateIdle = false
    private var registeredPhoneStateListener = false
    private val chapterStopTimer = ChapterStopTimer()
    private var dsJob: Job? = null
    private var readAloudJob: Coroutine<*>? = null
    private val readAloudGeneration = AtomicLong()
    private var upNotificationJob: Coroutine<*>? = null
    private var cover: Bitmap =
        BitmapFactory.decodeResource(appCtx.resources, R.drawable.icon_read_book)
    var pageChanged = false
    private var toLast = false
    var paragraphStartPos = 0
    var readAloudByPage = false
        private set

    internal var paragraphMode = false
        private set
    @Volatile internal var paragraphSession = 0L
        private set
    internal var paragraphSpeechItems = emptyList<ParagraphSpeechItem>()
        private set
    internal var paragraphWaitingForChapter = false
        private set
    private var paragraphBookUrl = ""
    private var waitingParagraphChapterIndex: Int? = null
    private var paragraphDetachedLoadStarted = false
    private var announcedParagraphId: String? = null
    @Volatile private var lastStartedParagraphProgress: ParagraphProgress? = null
    protected open val paragraphSpeechLimit: Int get() = Int.MAX_VALUE

    private fun invalidateParagraphPlayback() {
        readAloudGeneration.incrementAndGet()
        readAloudJob?.cancel()
        paragraphSession++
        paragraphWaitingForChapter = true
        playStop()
    }

    internal fun restartParagraphSession() {
        paragraphSession++
        announcedParagraphId = null
    }

    internal fun paragraphUtteranceId(index: Int): String = "paragraph:$paragraphSession:$index"

    internal fun isParagraphPlaybackCurrent(): Boolean = currentService === this && isRun &&
        paragraphMode && !paragraphWaitingForChapter &&
        ReadBook.book?.bookUrl == paragraphBookUrl

    internal fun paragraphIndex(id: String?): Int? {
        val parts = id?.split(':') ?: return null
        if (parts.size != 3 || parts[0] != "paragraph" || !paragraphMode || pause
            || paragraphWaitingForChapter || parts[1].toLongOrNull() != paragraphSession
            || ReadBook.book?.bookUrl != paragraphBookUrl
        ) return null
        return parts[2].toIntOrNull()?.takeIf { it in paragraphSpeechItems.indices }
    }

    internal fun paragraphStarted(index: Int) {
        if (!isParagraphPlaybackCurrent()) return
        val speech = paragraphSpeechItems.getOrNull(index) ?: return
        val chapter = textChapter ?: return
        nowSpeak = index
        readAloudNumber = speech.item.canonicalPositionAt(speech.textStart)
        pageIndex = chapter.getPageIndexByCharIndex(readAloudNumber)
        updateReadAloudChapterIndex(chapter.chapter.index)
        upTtsProgress(readAloudNumber)
        val anchor = Book.ParagraphAnchor(chapter.chapter.url, speech.item.id, speech.item.chapterPosition)
        lastStartedParagraphProgress = ParagraphProgress(
            paragraphBookUrl, chapter.chapter.index, speech.item.chapterPosition, anchor
        )
        if (ReadBook.paragraphReaderVisibleSession == 0L) {
            ReadBook.saveParagraphSpeechProgress(
                paragraphBookUrl, chapter.chapter.index, speech.item.chapterPosition, anchor
            )
        }
        if (announcedParagraphId == speech.item.id) return
        announcedParagraphId = speech.item.id
        if (followReadAloudPosition && ReadBook.durChapterIndex == chapter.chapter.index) {
            val previous = ReadBook.durChapterPos
            ReadBook.durChapterPos = speech.item.chapterPosition
            if (previous != ReadBook.durChapterPos && ReadBook.paragraphReaderVisibleSession != 0L) {
                ReadBook.markProgressChanged()
            }
            ReadBook.book?.config?.paragraphAnchor = anchor
            ReadBook.saveRead(true)
        }
        postEvent(EventBus.PARAGRAPH_TTS_START, ParagraphTtsStart(
            paragraphBookUrl, chapter.chapter.index, speech.item.id, speech.item.chapterPosition
        ))
    }

    internal fun paragraphFinished(index: Int) {
        if (index != nowSpeak) return
        paragraphStartPos = 0
        if (index == paragraphSpeechItems.lastIndex) nextChapter(auto = true)
        else {
            nowSpeak = index + 1
            val next = paragraphSpeechItems[nowSpeak]
            readAloudNumber = next.item.canonicalPositionAt(next.textStart)
        }
    }

    private fun prepareParagraphChapter(chapter: TextChapter, position: Int, itemId: String?) {
        waitingParagraphChapterIndex = null
        paragraphDetachedLoadStarted = false
        paragraphMode = true
        paragraphWaitingForChapter = false
        paragraphBookUrl = chapter.chapter.bookUrl
        textChapter = chapter
        readAloudByPage = false
        announcedParagraphId = null
        val items = chapter.paragraphItems
        val startIndex = items.indexOfFirst { it.id == itemId }.takeIf { it >= 0 }
            ?: ParagraphPosition.findItemIndex(items, position).coerceAtLeast(0)
        val displayIndices = items.mapIndexed { index, item -> item.id to index }.toMap()
        paragraphSpeechItems = ParagraphSpeechQueue.build(items, paragraphSpeechLimit)
        contentList = paragraphSpeechItems.map { it.text }
        nowSpeak = paragraphSpeechItems.indexOfFirst { (displayIndices[it.item.id] ?: -1) >= startIndex }
            .takeIf { it >= 0 } ?: paragraphSpeechItems.size
        paragraphStartPos = 0
        readAloudNumber = paragraphSpeechItems.getOrNull(nowSpeak)?.let {
            it.item.canonicalPositionAt(it.textStart)
        } ?: position
        pageIndex = chapter.getPageIndexByCharIndex(readAloudNumber)
        updateReadAloudChapterIndex(chapter.chapter.index)
        readAloudChapterStart = readAloudNumber
    }

    // Only a playback target can stop speech. A failed lookahead must leave the current queue alone.
    private fun stopIfLoadFailed(chapter: TextChapter): Boolean {
        if (!chapter.contentLoadFailed) return false
        if (currentService === this && ReadBook.book?.bookUrl == chapter.chapter.bookUrl) {
            AppLog.put("正文加载失败，已停止朗读，请刷新章节后重试", toast = true)
            stopSelf()
        }
        return true
    }

    private fun newParagraphReadAloud(play: Boolean, position: Int, itemId: String?) {
        val chapter = ReadBook.curTextChapter ?: return
        if (!chapter.isCompleted && !chapter.contentLoadFailed) return
        invalidateParagraphPlayback()
        if (stopIfLoadFailed(chapter)) return
        lastStartedParagraphProgress = null
        restoreReadAloudFollow()
        prepareParagraphChapter(chapter, position, itemId)
        if (play) {
            resumeReadAloudInternal()
            if (nowSpeak >= contentList.size) nextChapter(auto = true) else play()
        } else {
            pageChanged = true
            pauseReadAloud()
        }
    }

    private fun seekParagraphItem(next: Boolean) {
        val index = ParagraphSpeechQueue.adjacentItemStart(paragraphSpeechItems, nowSpeak, next)
        if (index == null) {
            changeParagraphChapter(next)
            return
        }
        restartParagraphSession()
        playStop()
        nowSpeak = index
        paragraphStartPos = 0
        play()
    }

    private data class PreparedReadAloud(
        val textChapter: TextChapter,
        val pageIndex: Int,
        val readAloudNumber: Int,
        val readAloudByPage: Boolean,
        val units: List<ReadAloudSpeechUnit>,
        val nowSpeak: Int,
        val readAloudChapterStart: Int,
        val paragraphStartPos: Int,
        val consumedToLast: Boolean
    )

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY == intent.action) {
                pauseReadAloud()
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        currentService = this
        isRun = true
        pause = false
        chapterStopTimer.clear()
        chapterToStop = 0
        restoreReadAloudFollow()
        observeLiveBus()
        initMediaSession()
        initBroadcastReceiver()
        initPhoneStateListener()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        setTimer(AppConfig.ttsTimer)
        if (AppConfig.ttsTimer > 0) {
            toastOnUi("朗读定时 ${AppConfig.ttsTimer} 分钟")
        }
        execute {
            val book = ReadBook.book
            ImageLoader
                .loadBitmap(
                    this@BaseReadAloudService,
                    book?.getDisplayCover(),
                    book?.getCoverSourceOrigin(),
                )
                .submit()
                .get()
        }.onSuccess {
            if (it.width > 16 && it.height > 16) {
                cover = it
                upReadAloudNotification()
            }
        }
    }

    fun observeLiveBus() {
        observeEvent<Boolean>(EventBus.READ_ALOUD_FOLLOW) { following ->
            val target = waitingParagraphChapterIndex
            if (paragraphMode && ReadBook.book?.bookUrl == paragraphBookUrl &&
                target != null && shouldLoadDetachedParagraphChapter(
                    paragraphWaitingForChapter, following, paragraphDetachedLoadStarted
                )
            ) {
                paragraphDetachedLoadStarted = true
                loadSpeechChapterOnly(target)
            }
        }
        observeEvent<Bundle>(EventBus.READ_ALOUD_PLAY) {
            val play = it.getBoolean("play")
            val pageIndex = it.getInt("pageIndex")
            val startPos = it.getInt("startPos")
            val rewindToSentenceStart = it.getBoolean("rewindToSentenceStart")
            newReadAloud(play, pageIndex, startPos, rewindToSentenceStart)
        }
        observeSharedPreferences { _, key ->
            when (key) {
                PreferKey.ignoreAudioFocus,
                PreferKey.pauseReadAloudWhilePhoneCalls -> {
                    initPhoneStateListener()
                }
            }
        }
    }

    override fun onDestroy() {
        readAloudGeneration.incrementAndGet()
        readAloudJob?.cancel()
        paragraphSession++
        val wasCurrentService = currentService === this
        if (wasCurrentService) currentService = null
        if (paragraphMode && wasCurrentService) {
            lastStartedParagraphProgress?.let { progress ->
                ReadBook.saveParagraphSpeechProgress(
                    progress.bookUrl, progress.chapterIndex, progress.chapterPosition, progress.anchor
                )
            }
        }
        super.onDestroy()
        if (useWakeLock) {
            if (wakeLock.isHeld) wakeLock.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        abandonFocus()
        unregisterReceiver(broadcastReceiver)
        mediaSessionCompat.release()
        unregisterPhoneStateListener(phoneStateListener)
        // Switching engines can create the replacement before the old service is destroyed.
        if (!wasCurrentService) return
        speechFollowState.cancelPositionChanges()
        restoreReadAloudFollow()
        updateReadAloudChapterIndex(-1)
        readAloudChapterStart = -1
        isRun = false
        pause = true
        timeMinute = 0
        chapterStopTimer.clear()
        chapterToStop = 0
        postEvent(EventBus.READ_ALOUD_DS, 0)
        postEvent(EventBus.READ_ALOUD_CHAPTER_STOP, 0)
        postEvent(EventBus.ALOUD_STATE, Status.STOP)
        if (paragraphMode) postEvent(EventBus.PARAGRAPH_TTS_STOP, ParagraphTtsStopped(
            paragraphBookUrl, textChapter?.chapter?.index ?: -1, ReadBook.paragraphReaderVisibleSession
        ))
        notificationManager.cancel(NotificationId.ReadAloudService)
        ReadBook.syncAloudProgress()
        upNotificationJob?.invokeOnCompletion {
            if (currentService == null) notificationManager.cancel(NotificationId.ReadAloudService)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        when (intent.action) {
            ReadAloud.ACTION_PARAGRAPH_PLAY -> {
                if (intent.getStringExtra("paragraphBookUrl") != ReadBook.book?.bookUrl ||
                    intent.getStringExtra("paragraphChapterUrl") != ReadBook.curTextChapter?.chapter?.url
                ) return START_NOT_STICKY
                val requestedPlay = intent.getBooleanExtra("play", true)
                val keepState = intent.getBooleanExtra("preservePlaybackState", false) && paragraphMode
                if (keepState && !followReadAloudPosition) return START_NOT_STICKY
                newParagraphReadAloud(
                    shouldPlayParagraphCommand(requestedPlay, keepState, pause),
                    intent.getIntExtra("position", ReadBook.durChapterPos),
                    intent.getStringExtra("itemId")
                )
            }
            ReadAloud.ACTION_PARAGRAPH_CHAPTER -> changeParagraphChapter(
                intent.getBooleanExtra("next", true)
            )
            IntentAction.play -> newReadAloud(
                intent.getBooleanExtra("play", true),
                intent.getIntExtra("pageIndex", ReadBook.durPageIndex),
                intent.getIntExtra("startPos", 0),
                intent.getBooleanExtra("rewindToSentenceStart", false),
                intent.getLongExtra("positionToken", 0L),
                intent.getBooleanExtra("restoreFollow", intent.getBooleanExtra("play", true))
            )

            IntentAction.pause -> pauseReadAloud()
            IntentAction.resume -> resumeReadAloud()
            IntentAction.upTtsSpeechRate -> upSpeechRate(true)
            IntentAction.prevParagraph -> prevP()
            IntentAction.nextParagraph -> nextP()
            IntentAction.prev -> prevChapter()
            IntentAction.next -> nextChapter()
            IntentAction.addTimer -> addTimer()
            IntentAction.setTimer -> setTimer(intent.getIntExtra("minute", 0))
            IntentAction.setChapterStop -> setChapterStop(intent.getIntExtra("count", 0))
            IntentAction.stop -> stopSelf()
        }
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    private fun newReadAloud(
        play: Boolean,
        pageIndex: Int,
        startPos: Int,
        rewindToSentenceStart: Boolean,
        positionToken: Long = 0L,
        restoreFollow: Boolean = play
    ) {
        if (positionToken != 0L && speechFollowState.pendingPosition != positionToken) return
        if (AppConfig.paragraphReadMode) {
            if (positionToken != 0L) finishPositionChange(positionToken)
            newParagraphReadAloud(
                play,
                resolveParagraphPlaybackPosition(
                    pageStartPosition = ReadBook.curTextChapter?.getReadLength(pageIndex),
                    pageIndex = pageIndex,
                    startPos = startPos,
                    currentPageIndex = ReadBook.durPageIndex,
                    currentPosition = ReadBook.durChapterPos,
                ),
                null,
            )
            return
        }
        paragraphSession++
        paragraphMode = false
        waitingParagraphChapterIndex = null
        paragraphDetachedLoadStarted = false
        paragraphWaitingForChapter = false
        lastStartedParagraphProgress = null
        val transition = if (positionToken != 0L) positionToken else beginPositionChange(play || restoreFollow)
        val generation = readAloudGeneration.incrementAndGet()
        val toLast = this@BaseReadAloudService.toLast
        readAloudJob?.cancel()
        playStop()
        val textChapter = ReadBook.curTextChapter ?: run {
            finishPositionChange(transition)
            postEvent(EventBus.READ_ALOUD_FOLLOW, followReadAloudPosition)
            return
        }
        if (stopIfLoadFailed(textChapter) || !textChapter.isCompleted) {
            finishPositionChange(transition)
            postEvent(EventBus.READ_ALOUD_FOLLOW, followReadAloudPosition)
            return
        }
        readAloudJob = execute(executeContext = IO) {
            val readAloudByPage = shouldReadByPage()
            val units = buildReadAloudSpeechUnits(textChapter, readAloudByPage)
            if (units.isEmpty()) {
                withContext(Main.immediate) {
                    if (generation == readAloudGeneration.get() &&
                        speechFollowState.pendingPosition == transition) {
                        this@BaseReadAloudService.textChapter = textChapter
                        this@BaseReadAloudService.readAloudByPage = readAloudByPage
                        this@BaseReadAloudService.setSpeechContent(emptyList())
                        this@BaseReadAloudService.nowSpeak = 0
                        finishPositionChange(transition)
                        postEvent(EventBus.READ_ALOUD_FOLLOW, followReadAloudPosition)
                    }
                }
                return@execute
            }
            var readAloudNumber = textChapter.getReadLength(pageIndex) + startPos
            if (shouldRewindReadAloudToSentenceStart(rewindToSentenceStart, toLast)) {
                val paragraphIndex = textChapter.getParagraphNum(readAloudNumber + 1, false) - 1
                textChapter.paragraphs.getOrNull(paragraphIndex)?.let { paragraph ->
                    val sentenceStart = findReadAloudSentenceStart(
                        paragraph.text, readAloudNumber - paragraph.chapterPosition
                    )
                    readAloudNumber = paragraph.chapterPosition + sentenceStart
                }
            }
            if (toLast) readAloudNumber = textChapter.getLastParagraphPosition()
            val nowSpeak = units.speechUnitIndexAt(readAloudNumber)
            val unit = units[nowSpeak]
            val pos = (readAloudNumber - unit.chapterPosition).coerceIn(0, unit.text.length)
            readAloudNumber = unit.chapterPosition + pos
            val prepared = PreparedReadAloud(
                textChapter = textChapter,
                pageIndex = textChapter.getPageIndexByCharIndex(readAloudNumber),
                readAloudNumber = readAloudNumber,
                readAloudByPage = readAloudByPage,
                units = units,
                nowSpeak = nowSpeak,
                readAloudChapterStart = readAloudNumber,
                paragraphStartPos = pos,
                consumedToLast = toLast
            )
            ensureActive()
            withContext(Main.immediate) {
                if (generation != readAloudGeneration.get() ||
                    speechFollowState.pendingPosition != transition) return@withContext
                this@BaseReadAloudService.pageIndex = prepared.pageIndex
                this@BaseReadAloudService.textChapter = prepared.textChapter
                this@BaseReadAloudService.readAloudNumber = prepared.readAloudNumber
                this@BaseReadAloudService.readAloudByPage = prepared.readAloudByPage
                this@BaseReadAloudService.setSpeechContent(prepared.units)
                this@BaseReadAloudService.nowSpeak = prepared.nowSpeak
                updateReadAloudChapterIndex(prepared.textChapter.chapter.index)
                BaseReadAloudService.readAloudChapterStart = prepared.readAloudChapterStart
                this@BaseReadAloudService.paragraphStartPos = prepared.paragraphStartPos
                if (prepared.consumedToLast) this@BaseReadAloudService.toLast = false
                val detached = speechFollowState.detachedDuringPending
                finishPositionChange(transition)
                // 暂停翻页只准备游标。命令送达前，用户可能已手动滚动并取消跟随。
                if ((play || restoreFollow) && !detached) restoreReadAloudFollow()
                if (play) play() else preparePausedPlayback()
            }
        }.onError(Main) {
            if (it !is CancellationException && generation == readAloudGeneration.get()) {
                AppLog.put("启动朗读出错\n${it.localizedMessage}", it, true)
            }
        }
        readAloudJob?.invokeOnCompletion {
            if (finishPositionChange(transition)) {
                postEvent(EventBus.READ_ALOUD_FOLLOW, followReadAloudPosition)
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    open fun play() {
        // 听书与正文朗读互斥：朗读开始时暂停音频听书并记住其进度，不自动恢复
        if (AudioPlayService.isRun && AudioPlay.status == Status.PLAY) {
            AudioPlay.pause(this)
        }
        if (useWakeLock) {
            wakeLock.acquire()
            wifiLock?.acquire()
        }
        isRun = true
        pause = false
        needResumeOnAudioFocusGain = false
        needResumeOnCallStateIdle = false
        upReadAloudNotification()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        postEvent(EventBus.ALOUD_STATE, Status.PLAY)
    }

    /**
     * 只准备游标不发声：服务仍需报告暂停状态。
     * 否则重建后的服务会停在 isRun=true、pause=false，首次点击播放反而触发暂停。
     */
    private fun preparePausedPlayback() {
        pageChanged = true
        pause = true
        upReadAloudNotification()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PAUSED)
        postEvent(EventBus.ALOUD_STATE, Status.PAUSE)
    }

    abstract fun playStop()

    @CallSuper
    open fun pauseReadAloud(abandonFocus: Boolean = true) {
        if (useWakeLock) {
            wakeLock.release()
            wifiLock?.release()
        }
        pause = true
        if (abandonFocus) {
            abandonFocus()
        }
        upReadAloudNotification()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PAUSED)
        postEvent(EventBus.ALOUD_STATE, Status.PAUSE)
        ReadBook.syncAloudProgress()
        doDs()
    }

    @SuppressLint("WakelockTimeout")
    @CallSuper
    open fun resumeReadAloud() {
        resumeReadAloudInternal()
    }

    private fun resumeReadAloudInternal() {
        pause = false
        needResumeOnAudioFocusGain = false
        needResumeOnCallStateIdle = false
        upReadAloudNotification()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        postEvent(EventBus.ALOUD_STATE, Status.PLAY)
    }

    abstract fun upSpeechRate(reset: Boolean = false)

    private fun shouldReadByPage() =
        !immersiveListenActive && getPrefBoolean(PreferKey.readAloudByPage)

    internal fun moveToSpeechPage(position: Int) {
        val speech = textChapter ?: return
        val speechPage = speech.getPageIndexByCharIndex(position)
        if (speechPage >= 0) pageIndex = speechPage
        val visible = ReadBook.curTextChapter ?: return
        if (!ReadAloud.followReadAloudPosition || speech.chapter.bookUrl != visible.chapter.bookUrl ||
            speech.chapter.url != visible.chapter.url || speech.chapter.index != visible.chapter.index ||
            speech.chapter.index != ReadBook.durChapterIndex
        ) return
        // Returning to the speech position can already have moved the reader several pages.
        val targetPageIndex = if (speech === visible) speechPage else visible.getPageIndexByCharIndex(position)
        val moves = pendingSpeechPageMoves(ReadBook.durPageIndex, targetPageIndex)
        for (move in 1..moves) {
            if (!ReadBook.moveToNextPage(syncReadAloudFollow = true)) break
            if (AppConfig.recordLog) {
                AppLog.putDebug("$TAG moveToSpeechPage $position -> page ${ReadBook.durPageIndex}")
            }
        }
    }

    fun upTtsProgress(progress: Int) {
        if (isPositionChangePending) return
        readAloudChapterStart = progress
        // 沉浸听书前台时阅读界面处于暂停状态，此处同步朗读游标到小说阅读进度
        if (immersiveListenActive && followReadAloudPosition && isProgressTargetCurrent()) {
            ReadBook.durChapterPos = progress
        }
        postEvent(EventBus.TTS_PROGRESS, progress)
    }

    /**
     * 朗读进度是否仍属于阅读界面当前这本书的这一章。
     * 换源后章节序号可能不变，必须连书和章节一起核对，否则旧回调会写进新书。
     */
    private fun isProgressTargetCurrent(): Boolean {
        val speechChapter = textChapter?.chapter ?: return false
        if (speechChapter.index != ReadBook.durChapterIndex || speechChapter.bookUrl != ReadBook.book?.bookUrl) {
            return false
        }
        val readerChapter = ReadBook.curTextChapter?.chapter
        return canSyncSpeechProgressToReader(
            speechBookUrl = speechChapter.bookUrl,
            speechChapterUrl = speechChapter.url,
            speechChapterIndex = speechChapter.index,
            readerBookUrl = readerChapter?.bookUrl ?: ReadBook.book?.bookUrl,
            readerChapterUrl = readerChapter?.url,
            readerChapterIndex = readerChapter?.index ?: ReadBook.durChapterIndex,
        )
    }

    /** Keep spoken text and its chapter anchors aligned for every read-aloud engine. */
    internal fun setSpeechContent(units: List<ReadAloudSpeechUnit>) {
        readAloudUnits = units
        contentList = units.map { it.text }
        chapterHasReadableText = contentList.any {
            it.isNotBlank() && !it.matches(AppPattern.notReadAloudRegex)
        }
        consecutiveSilentChapters = if (chapterHasReadableText) 0 else consecutiveSilentChapters + 1
    }

    private fun prevP() {
        if (paragraphMode) {
            seekParagraphItem(false)
            return
        }
        if (nowSpeak > 0) {
            playStop()
            do {
                nowSpeak--
                paragraphStartPos = 0
            } while (nowSpeak > 0 && contentList[nowSpeak].matches(AppPattern.notReadAloudRegex))
            readAloudNumber = readAloudUnits.getOrNull(nowSpeak)?.chapterPosition
                ?: readAloudNumber
            textChapter?.let {
                if (readAloudNumber < it.getReadLength(pageIndex)) {
                    pageIndex--
                    ReadBook.moveToPrevPage(syncReadAloudFollow = true)
                }
            }
            upTtsProgress(readAloudNumber)
            play()
        } else {
            toLast = true
            ReadBook.moveToPrevChapter(true, syncReadAloudFollow = true)
        }
    }

    private fun nextP() {
        if (paragraphMode) {
            seekParagraphItem(true)
            return
        }
        if (nowSpeak < contentList.size - 1) {
            playStop()
            paragraphStartPos = 0
            do {
                nowSpeak++
            } while (nowSpeak < contentList.lastIndex &&
                contentList[nowSpeak].matches(AppPattern.notReadAloudRegex)
            )
            readAloudNumber = readAloudUnits.getOrNull(nowSpeak)?.chapterPosition
                ?: readAloudNumber
            textChapter?.let {
                if (pageIndex + 1 < it.pageSize
                    && readAloudNumber >= it.getReadLength(pageIndex + 1)
                ) {
                    pageIndex++
                    ReadBook.moveToNextPage(syncReadAloudFollow = true)
                }
            }
            upTtsProgress(readAloudNumber)
            play()
        } else {
            nextChapter()
        }
    }

    private fun setTimer(minute: Int) {
        timeMinute = minute.coerceIn(0, 180)
        chapterStopTimer.clear()
        chapterToStop = 0
        postEvent(EventBus.READ_ALOUD_CHAPTER_STOP, 0)
        doDs()
    }

    private fun addTimer() {
        val next = nextSleepTimerIncrement(
            timeMinute, chapterToStop, AppConfig.sleepTimerPreferChapter
        )
        if (next.chapter > 0) setChapterStop(next.chapter) else setTimer(next.minute)
    }

    private fun setChapterStop(count: Int) {
        chapterToStop = chapterStopTimer.set(count)
        timeMinute = 0
        dsJob?.cancel()
        postEvent(EventBus.READ_ALOUD_DS, 0)
        postEvent(EventBus.READ_ALOUD_CHAPTER_STOP, chapterToStop)
        upReadAloudNotification()
    }

    /**
     * 定时
     */
    @Synchronized
    private fun doDs() {
        postEvent(EventBus.READ_ALOUD_DS, timeMinute)
        upReadAloudNotification()
        dsJob?.cancel()
        if (timeMinute <= 0) return
        dsJob = lifecycleScope.launch {
            while (isActive) {
                delay(60000)
                if (!pause) {
                    if (timeMinute >= 0) {
                        timeMinute--
                    }
                    if (timeMinute == 0) {
                        ReadAloud.stop(this@BaseReadAloudService)
                        postEvent(EventBus.READ_ALOUD_DS, timeMinute)
                        break
                    }
                }
                postEvent(EventBus.READ_ALOUD_DS, timeMinute)
                upReadAloudNotification()
            }
        }
    }

    /**
     * 请求音频焦点
     * @return 音频焦点
     */
    fun requestFocus(): Boolean {
        if (AppConfig.ignoreAudioFocus) {
            return true
        }
        val requestFocus = MediaHelp.requestFocus(mFocusRequest)
        if (!requestFocus) {
            pauseReadAloud(false)
            toastOnUi("未获取到音频焦点")
        }
        return requestFocus
    }

    /**
     * 放弃音频焦点
     */
    private fun abandonFocus() {
        AudioManagerCompat.abandonAudioFocusRequest(audioManager, mFocusRequest)
    }

    /**
     * 更新媒体状态
     */
    private fun upMediaSessionPlaybackState(state: Int) {
        mediaSessionCompat.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(MediaHelp.MEDIA_SESSION_ACTIONS)
                .setState(state, nowSpeak.toLong(), 1f)
                // 为系统媒体控件添加定时按钮
                .addCustomAction(
                    "ACTION_ADD_TIMER",
                    getString(R.string.set_timer),
                    R.drawable.ic_time_add_24dp
                )
                .build()
        )
    }

    /**
     * 初始化MediaSession, 注册多媒体按钮
     */
    @SuppressLint("UnspecifiedImmutableFlag")
    private fun initMediaSession() {
        mediaSessionCompat.setFlags(
            MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
        )
        mediaSessionCompat.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                resumeReadAloud()
            }

            override fun onPause() {
                pauseReadAloud()
            }

            override fun onSkipToNext() {
                if (getPrefBoolean("mediaButtonPerNext", false)) {
                    nextChapter()
                } else {
                    nextP()
                }
            }

            override fun onSkipToPrevious() {
                if (getPrefBoolean("mediaButtonPerNext", false)) {
                    prevChapter()
                } else {
                    prevP()
                }
            }

            override fun onStop() {
                stopSelf()
            }

            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == "ACTION_ADD_TIMER") addTimer()
            }

            override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                return MediaButtonReceiver.handleIntent(
                    this@BaseReadAloudService, mediaButtonEvent
                )
            }
        })
        mediaSessionCompat.setMediaButtonReceiver(
            broadcastPendingIntent<MediaButtonReceiver>(Intent.ACTION_MEDIA_BUTTON)
        )
        mediaSessionCompat.isActive = true
    }

    private fun upMediaMetadata() {
        var nTitle: String = when {
            pause -> getString(R.string.read_aloud_pause)
            chapterToStop > 0 -> getString(R.string.read_aloud_timer_chapter, chapterToStop)
            timeMinute > 0 -> getString(
                R.string.read_aloud_timer,
                timeMinute
            )

            else -> getString(R.string.read_aloud_t)
        }
        nTitle += ": ${ReadBook.book?.name}"
        val metadata = MediaMetadataCompat.Builder()
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ART, cover)
            .putText(MediaMetadataCompat.METADATA_KEY_TITLE, ReadBook.curTextChapter?.title ?: "null")
            .putText(MediaMetadataCompat.METADATA_KEY_ARTIST, nTitle)
            .putText(MediaMetadataCompat.METADATA_KEY_ALBUM, ReadBook.book?.author ?: "null")
//            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, nowSpeak.toLong())
            .build()
        mediaSessionCompat.setMetadata(metadata)
    }

    /**
     * 注册多媒体按钮监听
     */
    private fun initBroadcastReceiver() {
        val intentFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        registerReceiver(broadcastReceiver, intentFilter)
    }

    /**
     * 音频焦点变化
     */
    override fun onAudioFocusChange(focusChange: Int) {
        if (AppConfig.ignoreAudioFocus) {
            AppLog.put("忽略音频焦点处理(TTS)")
            return
        }
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (needResumeOnAudioFocusGain) {
                    AppLog.put("音频焦点获得,继续朗读")
                    resumeReadAloud()
                } else {
                    AppLog.put("音频焦点获得")
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                AppLog.put("音频焦点丢失,暂停朗读")
                pauseReadAloud()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                AppLog.put("音频焦点暂时丢失并会很快再次获得,暂停朗读")
                if (!pause) {
                    needResumeOnAudioFocusGain = true
                    pauseReadAloud(false)
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // 短暂丢失焦点，这种情况是被其他应用申请了短暂的焦点希望其他声音能压低音量（或者关闭声音）凸显这个声音（比如短信提示音），
                AppLog.put("音频焦点短暂丢失,不做处理")
            }
        }
    }

    fun refreshNotification() {
        if (isRun) upReadAloudNotification()
    }

    private fun upReadAloudNotification() {
        upNotificationJob = execute {
            try {
                upMediaMetadata()
                val notification = createNotification()
                notificationManager.notify(NotificationId.ReadAloudService, notification.build())
            } catch (e: Exception) {
                AppLog.put("创建朗读通知出错,${e.localizedMessage}", e, true)
            }
        }
    }

    private fun createNotification(): NotificationCompat.Builder {
        var nTitle: String = when {
            pause -> getString(R.string.read_aloud_pause)
            chapterToStop > 0 -> getString(R.string.read_aloud_timer_chapter, chapterToStop)
            timeMinute > 0 -> getString(
                R.string.read_aloud_timer,
                timeMinute
            )

            else -> getString(R.string.read_aloud_t)
        }
        nTitle += ": ${ReadBook.book?.name}"
        var nSubtitle = ReadBook.curTextChapter?.title
        if (nSubtitle.isNullOrBlank())
            nSubtitle = getString(R.string.read_aloud_s)
        val builder = NotificationCompat
            .Builder(this, AppConst.channelIdReadAloud)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setSmallIcon(R.drawable.ic_volume_up)
            .setSubText(getString(R.string.read_aloud))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(nTitle)
            .setContentText(nSubtitle)
            .setContentIntent(
                activityPendingIntent(
                    Intent(this, readAloudUiActivity ?: ReadBookActivity::class.java),
                    "activity",
                )
            )
            .setVibrate(null)
            .setSound(null)
            .setLights(0, 0, 0)
        builder.setLargeIcon(cover)
        // 按钮定义：上一章、播放、停止、下一章、定时
        builder.addAction(
            R.drawable.ic_skip_previous,
            getString(R.string.previous_chapter),
            aloudServicePendingIntent(IntentAction.prev)
        )
        if (pause) {
            builder.addAction(
                R.drawable.ic_play_24dp,
                getString(R.string.resume),
                aloudServicePendingIntent(IntentAction.resume)
            )
        } else {
            builder.addAction(
                R.drawable.ic_pause_24dp,
                getString(R.string.pause),
                aloudServicePendingIntent(IntentAction.pause)
            )
        }
        builder.addAction(
            R.drawable.ic_skip_next,
            getString(R.string.next_chapter),
            aloudServicePendingIntent(IntentAction.next)
        )
        builder.addAction(
            R.drawable.ic_stop_black_24dp,
            getString(R.string.stop),
            aloudServicePendingIntent(IntentAction.stop)
        )
        builder.addAction(
            R.drawable.ic_time_add_24dp,
            getString(R.string.set_timer),
            aloudServicePendingIntent(IntentAction.addTimer)
        )
        builder.setStyle(androidx.media.app.NotificationCompat.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
            .setMediaSession(mediaSessionCompat.sessionToken)
        )
        return builder
    }

    /**
     * 更新通知
     */
    override fun startForegroundNotification() {
        execute {
            try {
                upMediaMetadata()
                val notification = createNotification()
                startForeground(NotificationId.ReadAloudService, notification.build())
            } catch (e: Exception) {
                AppLog.put("创建朗读通知出错,${e.localizedMessage}", e, true)
                //创建通知出错不结束服务就会崩溃,服务必须绑定通知
                stopSelf()
            }
        }
    }

    abstract fun aloudServicePendingIntent(actionStr: String): PendingIntent?

    open fun prevChapter() {
        if (paragraphMode) {
            changeParagraphChapter(false)
            return
        }
        toLast = false
        resumeReadAloudInternal()
        if (shouldSyncSpeechNavigation()) {
            ReadBook.moveToPrevChapter(true, toLast = false, syncReadAloudFollow = true)
        } else {
            loadSpeechChapterOnly(speechChapterIndex() - 1)
        }
    }

    open fun nextChapter(auto: Boolean = false) {
        ReadBook.upReadTime()
        if (auto) {
            chapterStopTimer.onChapterCompleted()?.let { stopResult ->
                chapterToStop = stopResult.remaining
                postEvent(EventBus.READ_ALOUD_CHAPTER_STOP, chapterToStop)
                if (stopResult.shouldStop) {
                    stopSelf()
                    return
                }
                upReadAloudNotification()
            }
        }
        // 沉浸听书使用自己的循环设置；普通朗读和音频听书完全不受影响
        if (immersiveListenActive && auto) {
            val chapterCount = ReadBook.simulatedChapterSize
            val currentIndex = speechChapterIndex()
            // 非末章同样按播放模式决定目标章节，随机模式不再退化成顺序播放
            val target = resolveImmersiveAutoAdvanceChapter(
                playMode = ImmersiveListenState.playMode,
                currentIndex = currentIndex,
                chapterCount = chapterCount,
            )
            if (chapterCount > 0 && target != null) {
                if (target == currentIndex) {
                    resumeReadAloudInternal()
                    loadSpeechChapterOnly(target)
                } else {
                    ReadBook.openChapter(target, 0, navigation = true)
                    ReadAloud.restoreReadAloudFollow()
                    loadSpeechChapterOnly(target)
                }
                return
            }
        }
        if (paragraphMode) {
            changeParagraphChapter(true)
            return
        }
        AppLog.putDebug("${ReadBook.curTextChapter?.chapter?.title} 朗读结束跳转下一章并朗读")
        resumeReadAloudInternal()
        val hasNextChapter = speechChapterIndex() < ReadBook.simulatedChapterSize - 1
        val visibleSyncMoved = ReadBook.moveToNextChapter(true, syncReadAloudFollow = true)
        when (nextChapterDecision(
            hasNextSpeechChapter = hasNextChapter,
            visibleSyncMoved = visibleSyncMoved
        )) {
            SpeechFollowState.NextChapterDecision.ContinueWithVisibleSync -> Unit
            SpeechFollowState.NextChapterDecision.ContinueSpeechOnly -> {
                loadSpeechChapterOnly(speechChapterIndex() + 1)
            }
            SpeechFollowState.NextChapterDecision.Stop -> stopSelf()
        }
    }

    internal fun speechChapterIndex(): Int {
        return textChapter?.chapter?.index ?: ReadBook.durChapterIndex
    }

    private fun changeParagraphChapter(next: Boolean) {
        val chapterIndex = speechChapterIndex() + if (next) 1 else -1
        if (chapterIndex !in 0 until minOf(ReadBook.chapterSize, ReadBook.simulatedChapterSize)) {
            if (next) stopSelf()
            return
        }
        val visibleCanFollow = followReadAloudPosition && ReadBook.durChapterIndex == speechChapterIndex()
        invalidateParagraphPlayback()
        waitingParagraphChapterIndex = chapterIndex
        paragraphDetachedLoadStarted = false
        lastStartedParagraphProgress = null
        // PLAY observers must see that the previous chapter's speech has already ended.
        resumeReadAloudInternal()
        if (visibleCanFollow) {
            val moved = if (next) ReadBook.moveToNextChapter(true, syncReadAloudFollow = true)
                else ReadBook.moveToPrevChapter(true, toLast = false, syncReadAloudFollow = true)
            if (moved) return
        }
        paragraphDetachedLoadStarted = true
        loadSpeechChapterOnly(chapterIndex)
    }

    /** Load a speech chapter without moving the independently browsed reading viewport. */
    internal suspend fun loadParagraphSpeechChapter(book: Book, chapterIndex: Int): TextChapter? =
        withContext(IO) {
            if (ReadBook.book?.bookUrl != book.bookUrl) return@withContext null
            val cached = withContext(Main.immediate) {
                listOfNotNull(ReadBook.prevTextChapter, ReadBook.curTextChapter, ReadBook.nextTextChapter)
                    .firstOrNull { it.isCompleted && it.chapter.bookUrl == book.bookUrl
                        && it.chapter.index == chapterIndex }
            }
            if (cached != null) return@withContext cached
            val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, chapterIndex)
                ?: return@withContext null
            val contentToken = BookHelp.contentSaveToken(book, chapter)
            val source = ReadBook.bookSource?.takeIf { ReadBook.book?.bookUrl == book.bookUrl }
            val content = BookHelp.getContent(book, chapter)?.let { ChapterLoadResult(it) }
                ?: source?.let { CacheBook.getOrCreate(it, book).downloadResultAwait(chapter) }
                ?: return@withContext null
            currentCoroutineContext().ensureActive()
            if (ReadBook.book?.bookUrl != book.bookUrl) return@withContext null
            val (title, contents) = ReadBook.processChapterContent(book, chapter, content.text)
            coroutineScope {
                val loaded = ChapterProvider.getTextChapterAsync(
                    this, book, chapter, title, contents, ReadBook.simulatedChapterSize,
                    saveChapterData = false, contentLoadFailed = content.failed,
                )
                try {
                    for (page in loaded.layoutChannel) currentCoroutineContext().ensureActive()
                    loaded
                } catch (error: Throwable) {
                    loaded.cancelLayout()
                    throw error
                }
            }.takeIf { ReadBook.book?.bookUrl == book.bookUrl && it.isCompleted &&
                BookHelp.isContentSaveCurrent(contentToken) }
        }

    private fun loadSpeechChapterOnly(chapterIndex: Int) {
        if (chapterIndex !in 0..<ReadBook.simulatedChapterSize) return
        val generation = readAloudGeneration.incrementAndGet()
        readAloudJob?.cancel()
        if (paragraphMode) {
            paragraphSession++
            paragraphWaitingForChapter = true
        }
        playStop()
        val paragraphPlayback = paragraphMode
        val book = ReadBook.book ?: return
        readAloudJob = execute(executeContext = IO) {
            val nextTextChapter = loadParagraphSpeechChapter(book, chapterIndex) ?: return@execute null
            ensureActive()
            nextTextChapter
        }.onSuccess(Main) { nextTextChapter ->
            if (generation != readAloudGeneration.get() || ReadBook.book?.bookUrl != book.bookUrl) return@onSuccess
            if (nextTextChapter == null) {
                stopSelf()
                return@onSuccess
            }
            if (stopIfLoadFailed(nextTextChapter)) return@onSuccess
            if (paragraphPlayback) {
                prepareParagraphChapter(nextTextChapter, 0, null)
                if (pause) pageChanged = true
                else if (contentList.isEmpty()) nextChapter(auto = true) else play()
                return@onSuccess
            }
            textChapter = nextTextChapter
            updateReadAloudChapterIndex(chapterIndex)
            readAloudByPage = shouldReadByPage()
            setSpeechContent(buildReadAloudSpeechUnits(nextTextChapter, readAloudByPage))
            readAloudNumber = readAloudUnits.firstOrNull()?.chapterPosition ?: 0
            readAloudChapterStart = readAloudNumber
            pageIndex = nextTextChapter.getPageIndexByCharIndex(readAloudNumber)
            nowSpeak = 0
            paragraphStartPos = 0
            if (contentList.isNotEmpty()) {
                upTtsProgress(readAloudNumber)
                play()
            } else {
                stopSelf()
            }
        }.onError(Main) {
            if (generation != readAloudGeneration.get() || it is CancellationException) return@onError
            AppLog.put("加载朗读下一章出错\n${it.localizedMessage}", it, true)
            stopSelf()
        }
    }

    private fun initPhoneStateListener() {
        val needRegister = AppConfig.ignoreAudioFocus && AppConfig.pauseReadAloudWhilePhoneCalls
        if (needRegister && registeredPhoneStateListener) {
            return
        }
        if (needRegister) {
            registerPhoneStateListener(phoneStateListener)
        } else {
            unregisterPhoneStateListener(phoneStateListener)
        }
    }

    private fun unregisterPhoneStateListener(l: PhoneStateListener) {
        if (registeredPhoneStateListener) {
            withReadPhoneStatePermission {
                telephonyManager.listen(l, PhoneStateListener.LISTEN_NONE)
                registeredPhoneStateListener = false
            }
        }
    }

    private fun registerPhoneStateListener(l: PhoneStateListener) {
        withReadPhoneStatePermission {
            telephonyManager.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
            registeredPhoneStateListener = true
        }
    }

    private fun withReadPhoneStatePermission(block: () -> Unit) {
        try {
            block.invoke()
        } catch (_: SecurityException) {
            PermissionsCompat.Builder()
                .addPermissions(Permissions.READ_PHONE_STATE)
                .rationale(R.string.read_aloud_read_phone_state_permission_rationale)
                .onGranted {
                    try {
                        block.invoke()
                    } catch (_: SecurityException) {
                        LogUtils.d(TAG, "Grant read phone state permission fail.")
                    }
                }
                .request()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    inner class ReadAloudPhoneStateListener : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            super.onCallStateChanged(state, phoneNumber)
            when (state) {
                TelephonyManager.CALL_STATE_IDLE -> {
                    if (needResumeOnCallStateIdle) {
                        AppLog.put("来电结束,继续朗读")
                        resumeReadAloud()
                    } else {
                        AppLog.put("来电结束")
                    }
                }

                TelephonyManager.CALL_STATE_RINGING -> {
                    if (!pause) {
                        AppLog.put("来电响铃,暂停朗读")
                        needResumeOnCallStateIdle = true
                        pauseReadAloud()
                    } else {
                        AppLog.put("来电响铃")
                    }
                }

                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    AppLog.put("来电接听,不做处理")
                }
            }
        }
    }

}
