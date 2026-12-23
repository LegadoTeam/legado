package io.legado.app.service

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.media.AudioFocusRequestCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.MediaHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.exoplayer.ExoPlayerHelper
import io.legado.app.help.glide.ImageLoader
import io.legado.app.model.AudioPlay
import io.legado.app.model.ReadAloud
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.analyzeRule.AnalyzeUrl.Companion.getMediaItem
import io.legado.app.receiver.MediaButtonReceiver
import io.legado.app.ui.book.audio.AudioPlayActivity
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.broadcastPendingIntent
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.postEvent
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splitties.init.appCtx
import splitties.systemservices.audioManager
import splitties.systemservices.notificationManager
import splitties.systemservices.powerManager
import splitties.systemservices.wifiManager
import java.io.File

/**
 * 音频播放服务
 */
class AudioPlayService : BaseService(),
    AudioManager.OnAudioFocusChangeListener,
    SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        private const val ACTION_UPDATE_NOTIFICATION = "updateNotification"

        @JvmStatic
        var isRun = false
            private set

        @JvmStatic
        var pause = true
            private set

        @JvmStatic
        @Volatile
        var isPlaying = false
            private set

        @JvmStatic
        var timeMinute: Int = 0

        @JvmStatic
        var chapterToStop: Int = 0
            private set

        internal fun setPendingChapterStop(count: Int) {
            chapterToStop = normalizeChapterStopCount(count)
        }

        @JvmStatic
        var playSpeed: Float = 1f

        var url: String = ""
            private set

        private const val MEDIA_SESSION_ACTIONS = (PlaybackStateCompat.ACTION_PLAY
                or PlaybackStateCompat.ACTION_PAUSE
                or PlaybackStateCompat.ACTION_PLAY_PAUSE
                or PlaybackStateCompat.ACTION_SEEK_TO
                or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                or PlaybackStateCompat.ACTION_SKIP_TO_NEXT)

        private const val APP_ACTION_STOP = "Stop"
        private const val APP_ACTION_TIMER = "Timer"

        internal fun updateNotification(context: Context) {
            if (isRun) {
                context.startService(
                    Intent(context, AudioPlayService::class.java)
                        .setAction(ACTION_UPDATE_NOTIFICATION)
                )
            }
        }
    }

    private val useWakeLock = AppConfig.audioPlayUseWakeLock
    private val wakeLock by lazy {
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "legado:AudioPlayService")
            .apply {
                this.setReferenceCounted(false)
            }
    }
    private val wifiLock by lazy {
        @Suppress("DEPRECATION")
        wifiManager?.createWifiLock(WIFI_MODE_FULL_HIGH_PERF, "legado:AudioPlayService")?.apply {
            setReferenceCounted(false)
        }
    }
    private val mFocusRequest: AudioFocusRequestCompat by lazy {
        MediaHelp.buildAudioFocusRequestCompat(this)
    }
    private val exoPlayer: ExoPlayer by lazy {
        ExoPlayerHelper.createHttpExoPlayer(this)
    }
    private val mediaSessionCompat by lazy {
        MediaSessionCompat(this, "readAloud")
    }
    private var broadcastReceiver: BroadcastReceiver? = null
    private var needResumeOnAudioFocusGain = false
    private var position = AudioPlay.book?.durChapterPos ?: 0
    private val chapterStopTimer = ChapterStopTimer(chapterToStop)
    private var dsJob: Job? = null
    private var upNotificationJob: Coroutine<*>? = null
    private var upPlayProgressJob: Job? = null
    private var introSkipEvaluated = false
    private var chapterCompletionHandled = false
    private var playbackGeneration = AudioPlay.currentPlaybackGeneration()
    private var playerListener: Player.Listener? = null
    private var cover: Bitmap =
        BitmapFactory.decodeResource(appCtx.resources, R.drawable.icon_read_book)

    override fun onCreate() {
        super.onCreate()
        isRun = true
        chapterToStop = chapterStopTimer.remaining
        if (chapterToStop > 0) {
            timeMinute = 0
        }
        defaultSharedPreferences.registerOnSharedPreferenceChangeListener(this)
        AudioPlay.registerService(this)
        initMediaSession()
        initBroadcastReceiver()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        doDs()
        execute {
            val book = AudioPlay.book
            ImageLoader
                .loadBitmap(
                    this@AudioPlayService,
                    book?.getDisplayCover(),
                    book?.getCoverSourceOrigin(),
                )
                .submit()
                .get()
        }.onSuccess {
            if (it.width > 16 && it.height > 16) {
                cover = it
                upMediaMetadata()
                upAudioPlayNotification()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.action?.let { action ->
            when (action) {
                IntentAction.play, IntentAction.playNew -> {
                    val generation = AudioPlay.currentPlaybackGeneration()
                    var requestPosition = 0
                    var requestUrl = ""
                    val current = AudioPlay.runIfPlaybackCurrent(generation) {
                        requestPosition = when (action) {
                            IntentAction.playNew -> 0
                            else -> AudioPlay.book?.durChapterPos ?: 0
                        }
                        requestUrl = AudioPlay.durMediaUrl
                    }
                    if (!current) return@let
                    // 听书与正文朗读互斥：听书开始时暂停朗读并记住进度，不自动恢复
                    if (BaseReadAloudService.isPlay()) ReadAloud.pause(this)
                    exoPlayer.stop()
                    upPlayProgressJob?.cancel()
                    pause = false
                    position = requestPosition
                    url = requestUrl
                    if (playSpeed != 1f) {
                        upSpeed(playSpeed)
                    }
                    upMediaSessionPlaybackState(PlaybackStateCompat.STATE_BUFFERING)
                    play(generation = generation)
                }

                IntentAction.stopPlay -> {
                    isPlaying = false
                    AudioPlay.upReadTime()
                    exoPlayer.stop()
                    upPlayProgressJob?.cancel()
                    AudioPlay.status = Status.STOP
                    upMediaSessionPlaybackState(PlaybackStateCompat.STATE_STOPPED)
                    postEvent(EventBus.AUDIO_STATE, Status.STOP)
                    pause = true
                    upAudioPlayNotification()
                }

                IntentAction.pause -> pause()
                IntentAction.resume -> resume()
                IntentAction.prev -> AudioPlay.prev()
                IntentAction.next -> AudioPlay.next()
                IntentAction.setSpeed -> upSpeed(intent.getFloatExtra("speed", 1f))
                IntentAction.addTimer -> addTimer()
                IntentAction.setTimer -> setTimer(intent.getIntExtra("minute", 0))
                IntentAction.setChapterStop -> setChapterStop(intent.getIntExtra("count", 0))
                IntentAction.adjustProgress -> {
                    adjustProgress(intent.getIntExtra("position", position))
                }

                ACTION_UPDATE_NOTIFICATION -> {
                    upMediaMetadata()
                    upAudioPlayNotification()
                }

                IntentAction.stop -> stopSelf()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        super.onDestroy()
        isPlaying = false
        AudioPlay.upReadTime()
        defaultSharedPreferences.unregisterOnSharedPreferenceChangeListener(this)
        if (useWakeLock) {
            wakeLock.release()
            wifiLock?.release()
        }
        isRun = false
        timeMinute = 0
        chapterStopTimer.clear()
        chapterToStop = 0
        postEvent(EventBus.AUDIO_DS, 0)
        postEvent(EventBus.AUDIO_CHAPTER_STOP, 0)
        abandonFocus()
        playerListener?.let(exoPlayer::removeListener)
        playerListener = null
        exoPlayer.release()
        mediaSessionCompat.release()
        unregisterReceiver(broadcastReceiver)
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_STOPPED)
        AudioPlay.status = Status.STOP
        postEvent(EventBus.AUDIO_STATE, Status.STOP)
        AudioPlay.unregisterService()
        upNotificationJob?.invokeOnCompletion {
            notificationManager.cancel(NotificationId.AudioPlayService)
        }
    }

    /**
     * 播放音频
     */
    @OptIn(UnstableApi::class)
    @SuppressLint("WakelockTimeout")
    private fun play(
        preservePosition: Boolean = false,
        generation: Long = AudioPlay.currentPlaybackGeneration(),
    ) {
        if (BaseReadAloudService.isPlay()) ReadAloud.pause(this)
        val requestUrl = url
        val requestPosition = position
        execute(context = Main) {
            val handled = AudioPlay.runIfPlaybackCurrent(generation) {
                installPlayerListener(generation)
                resetAudioSkipState(generation)
                AudioPlay.status = Status.STOP
                postEvent(EventBus.AUDIO_STATE, Status.STOP)
                upPlayProgressJob?.cancel()
                val startPosition = if (requestUrl.isJsonArray() && !preservePosition) {
                    0
                } else {
                    requestPosition
                }
                if (requestUrl.isJsonArray()) {
                    val mediaSource = ExoPlayerHelper.getMediaSource(
                        this@AudioPlayService,
                        requestUrl
                    ) ?: throw NoStackTraceException("url格式错误")
                    exoPlayer.setMediaSource(mediaSource)
                } else {
                    val analyzeUrl = AnalyzeUrl(
                        requestUrl,
                        source = AudioPlay.bookSource,
                        ruleData = AudioPlay.book,
                        chapter = AudioPlay.durChapter,
                        coroutineContext = coroutineContext
                    )
                    exoPlayer.setMediaItem(localMediaItem(requestUrl) ?: analyzeUrl.getMediaItem())
                }
                position = startPosition
                if (!requestFocus()) return@runIfPlaybackCurrent
                if (useWakeLock) {
                    wakeLock.acquire()
                    wifiLock?.acquire()
                }
                upAudioPlayNotification()
                exoPlayer.playWhenReady = false
                exoPlayer.seekTo(startPosition.toLong())
                exoPlayer.prepare()
            }
            if (!handled) return@execute
        }.onError {
            AudioPlay.runIfPlaybackCurrent(generation) {
                AppLog.put("播放出错\n${it.localizedMessage}", it)
                toastOnUi("$requestUrl ${it.localizedMessage}")
                stopSelf()
            }
        }
    }

    /**
     * Build local media items without URL analysis or request headers.
     */
    private fun localMediaItem(url: String): MediaItem? {
        return when {
            url.startsWith("content://", true) -> MediaItem.fromUri(url.toUri())
            url.startsWith("file:", true) -> {
                val uri = url.toUri()
                val path = uri.path
                if (!path.isNullOrBlank() && File(path).exists()) {
                    MediaItem.fromUri(File(path).toUri())
                } else {
                    MediaItem.fromUri(uri)
                }
            }

            File(url).exists() -> MediaItem.fromUri(File(url).toUri())
            else -> null
        }
    }

    /**
     * 暂停播放
     */
    private fun pause(abandonFocus: Boolean = true) {
        if (useWakeLock) {
            wakeLock.release()
            wifiLock?.release()
        }
        try {
            pause = true
            if (abandonFocus) {
                abandonFocus()
            }
            upPlayProgressJob?.cancel()
            position = exoPlayer.currentPosition.toInt()
            AudioPlay.playPositionChanged(position)
            if (exoPlayer.isPlaying) exoPlayer.pause()
            upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PAUSED)
            AudioPlay.status = Status.PAUSE
            postEvent(EventBus.AUDIO_STATE, Status.PAUSE)
            upAudioPlayNotification()
        } catch (e: Exception) {
            e.printOnDebug()
        }
    }

    /**
     * 恢复播放
     */
    @SuppressLint("WakelockTimeout")
    private fun resume() {
        try {
            val generation = AudioPlay.currentPlaybackGeneration()
            var currentUrl = ""
            var currentPosition = position
            val current = AudioPlay.runIfPlaybackCurrent(generation) {
                currentUrl = AudioPlay.durMediaUrl
                currentPosition = AudioPlay.book?.durChapterPos ?: position
            }
            if (!current) return
            if (BaseReadAloudService.isPlay()) ReadAloud.pause(this)
            pause = false
            if (currentUrl.isEmpty()) {
                AudioPlay.loadOrUpPlayUrl()
                return
            }
            if (exoPlayer.playbackState == Player.STATE_IDLE || url != currentUrl) {
                exoPlayer.stop()
                url = currentUrl
                position = currentPosition
                play(preservePosition = true, generation = generation)
                return
            }
            var startProgress = false
            val resumed = AudioPlay.runIfPlaybackCurrent(generation) {
                if (useWakeLock) {
                    wakeLock.acquire()
                    wifiLock?.acquire()
                }
                if (!introSkipEvaluated) return@runIfPlaybackCurrent
                if (!exoPlayer.isPlaying) {
                    exoPlayer.play()
                }
                AudioPlay.status = Status.PLAY
                postEvent(EventBus.AUDIO_STATE, Status.PLAY)
                upAudioPlayNotification()
                startProgress = true
            }
            if (resumed && startProgress) upPlayProgress()
        } catch (e: Exception) {
            e.printOnDebug()
            stopSelf()
        }
    }

    /**
     * 调节进度
     */
    private fun adjustProgress(position: Int) {
        this.position = position
        exoPlayer.seekTo(position.toLong())
    }

    /**
     * 调节速度
     */
    @SuppressLint(value = ["ObsoleteSdkInt"])
    private fun upSpeed(speed: Float) {
        kotlin.runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                playSpeed = speed
                exoPlayer.setPlaybackSpeed(playSpeed)
                postEvent(EventBus.AUDIO_SPEED, playSpeed)
            }
        }
    }

    /**
     * 播放状态监控
     */
    private fun installPlayerListener(generation: Long) {
        playerListener?.let(exoPlayer::removeListener)
        playerListener = object : Player.Listener {
            private fun isCurrent(): Boolean {
                return this === playerListener && isCurrentPlayback(generation)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (isCurrent()) handlePlaybackStateChanged(playbackState, generation)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isCurrent()) handleIsPlayingChanged(isPlaying, generation)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (isCurrent()) handlePlayerError(error, generation)
            }
        }.also(exoPlayer::addListener)
    }

    private fun handlePlaybackStateChanged(playbackState: Int, generation: Long) {
        when (playbackState) {
            Player.STATE_IDLE -> {
                // 空闲
            }

            Player.STATE_BUFFERING -> {
                // 缓冲中
            }

            Player.STATE_READY -> {
                // 准备好
                var startProgress = false
                val handled = AudioPlay.runIfPlaybackCurrent(generation) {
                    applyIntroSkipIfNeeded()
                    if (!pause) {
                        exoPlayer.play()
                        startProgress = true
                    }
                    AudioPlay.upLoading(false)
                    if (exoPlayer.playWhenReady) {
                        AudioPlay.status = Status.PLAY
                        postEvent(EventBus.AUDIO_STATE, Status.PLAY)
                    } else {
                        AudioPlay.status = Status.PAUSE
                        postEvent(EventBus.AUDIO_STATE, Status.PAUSE)
                    }
                    postEvent(EventBus.AUDIO_SIZE, exoPlayer.duration.toInt())
                    upMediaMetadata()
                    AudioPlay.saveDurChapter(exoPlayer.duration)
                    upAudioPlayNotification()
                }
                if (!handled) return
                if (startProgress) upPlayProgress()
                return
            }

            Player.STATE_ENDED -> {
                completeCurrentChapter(generation)
            }
        }
        AudioPlay.runIfPlaybackCurrent(generation) {
            upAudioPlayNotification()
        }
    }

    private fun handleIsPlayingChanged(isPlaying: Boolean, generation: Long) {
        AudioPlay.runIfPlaybackCurrent(generation) {
            AudioPlayService.isPlaying = isPlaying
            if (isPlaying) {
                AudioPlay.markReadTimeStart()
            } else {
                AudioPlay.upReadTime()
            }
        }
    }

    override fun onSharedPreferenceChanged(
        sharedPreferences: SharedPreferences?,
        key: String?,
    ) {
        if (key != PreferKey.enableReadRecord) return
        if (AppConfig.enableReadRecord && exoPlayer.isPlaying) {
            AudioPlay.markReadTimeStart()
        } else {
            AudioPlay.upReadTime()
        }
    }

    private fun upMediaMetadata() {
        val metadata = MediaMetadataCompat.Builder()
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ART, cover)
            .putText(MediaMetadataCompat.METADATA_KEY_TITLE, AudioPlay.durChapter?.title ?: "null")
            .putText(MediaMetadataCompat.METADATA_KEY_ARTIST, AudioPlay.book?.name ?: "null")
            .putText(MediaMetadataCompat.METADATA_KEY_ALBUM, AudioPlay.book?.author ?: "null")
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, exoPlayer.duration)
            .build()
        mediaSessionCompat.setMetadata(metadata)
    }

    private fun resetAudioSkipState(generation: Long) {
        introSkipEvaluated = false
        chapterCompletionHandled = false
        playbackGeneration = generation
    }

    private fun isCurrentPlayback(generation: Long = playbackGeneration): Boolean {
        return generation == AudioPlay.currentPlaybackGeneration()
    }

    private fun currentAudioSkipWindow(durationMs: Long): AudioSkipWindow? {
        val book = AudioPlay.book ?: return null
        return resolveAudioSkipWindow(
            durationMs = durationMs,
            introSeconds = book.getOpenCredits(),
            outroSeconds = book.getCloseCredits(),
        )
    }

    private fun applyIntroSkipIfNeeded() {
        if (introSkipEvaluated || !isCurrentPlayback()) return
        introSkipEvaluated = true
        val duration = exoPlayer.duration
        if (duration <= 0L) return
        if (position > 0) return
        if (!exoPlayer.isCurrentMediaItemSeekable) return
        val introEndMs = currentAudioSkipWindow(duration)?.introEndMs ?: return
        if (introEndMs <= 0L) return
        exoPlayer.seekTo(introEndMs)
    }

    private fun tryAutoSkipOutro(currentPosition: Long, generation: Long): Boolean {
        if (pause || chapterCompletionHandled || !isCurrentPlayback(generation)) return false
        val book = AudioPlay.book ?: return false
        if (book.getCloseCredits() <= 0) return false
        val window = currentAudioSkipWindow(exoPlayer.duration) ?: return false
        if (currentPosition < window.outroStartMs) return false
        exoPlayer.pause()
        pause = true
        completeCurrentChapter(generation)
        return true
    }

    private fun completeCurrentChapter(generation: Long = playbackGeneration) {
        if (chapterCompletionHandled) return
        AudioPlay.runIfPlaybackCurrent(generation) {
            if (chapterCompletionHandled) return@runIfPlaybackCurrent
            chapterCompletionHandled = true
            upPlayProgressJob?.cancel()
            val duration = exoPlayer.duration
                .coerceAtLeast(0L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            AudioPlay.playPositionChanged(duration)
            val stopResult = chapterStopTimer.onChapterCompleted()
            if (stopResult == null) {
                AudioPlay.next()
                return@runIfPlaybackCurrent
            }
            chapterToStop = stopResult.remaining
            postEvent(EventBus.AUDIO_CHAPTER_STOP, chapterToStop)
            if (stopResult.shouldStop) {
                AudioPlay.stop()
            } else {
                AudioPlay.next()
            }
        }
    }

    /**
     * 播放错误事件
     */
    private fun handlePlayerError(error: PlaybackException, generation: Long) {
        AudioPlay.runIfPlaybackCurrent(generation) {
            AudioPlay.upReadTime()
            val resumePosition = exoPlayer.currentPosition
                .coerceAtLeast(0L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            if (AudioPlay.retryAfterCachedPlaybackError(resumePosition)) {
                exoPlayer.stop()
                upPlayProgressJob?.cancel()
                AudioPlay.upLoading(true)
                AppLog.put("Broken audio cache detected, retrying from source", error)
                toastOnUi(R.string.audio_cache_corrupted_retry)
            } else {
                AudioPlay.status = Status.STOP
                postEvent(EventBus.AUDIO_STATE, Status.STOP)
                AudioPlay.upLoading(false)
                val errorMsg = "音频播放出错\n${error.errorCodeName} ${error.errorCode}"
                AppLog.put(errorMsg, error)
                toastOnUi(errorMsg)
            }
        }
    }

    private fun setTimer(minute: Int) {
        timeMinute = minute.coerceIn(0, 180)
        chapterStopTimer.clear()
        chapterToStop = 0
        postEvent(EventBus.AUDIO_CHAPTER_STOP, 0)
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
        postEvent(EventBus.AUDIO_DS, 0)
        postEvent(EventBus.AUDIO_CHAPTER_STOP, chapterToStop)
        upAudioPlayNotification()
    }

    /**
     * 定时
     */
    private fun doDs() {
        postEvent(EventBus.AUDIO_DS, timeMinute)
        upAudioPlayNotification()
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
                        AudioPlay.stop()
                        postEvent(EventBus.AUDIO_DS, timeMinute)
                        break
                    }
                }
                postEvent(EventBus.AUDIO_DS, timeMinute)
                upAudioPlayNotification()
            }
        }
    }

    /**
     * 每隔0.5秒发送播放进度
     */
    private fun upPlayProgress() {
        upPlayProgressJob?.cancel()
        val generation = playbackGeneration
        upPlayProgressJob = lifecycleScope.launch {
            while (isActive) {
                if (pause) break
                var chapterCompleted = false
                val handled = AudioPlay.runIfPlaybackCurrent(generation) {
                    if (pause) return@runIfPlaybackCurrent
                    val durP = exoPlayer.currentPosition
                    //更新buffer位置
                    AudioPlay.playPositionChanged(durP.toInt())
                    postEvent(EventBus.AUDIO_BUFFER_PROGRESS, exoPlayer.bufferedPosition.toInt())
                    postEvent(EventBus.AUDIO_PROGRESS, AudioPlay.durChapterPos)
                    postEvent(EventBus.AUDIO_SIZE, exoPlayer.duration.toInt())
                    upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
                    //更新歌词
                    AudioPlay.callback?.upLyricP(durP.toInt())
                    chapterCompleted = tryAutoSkipOutro(durP, generation)
                }
                if (!handled || pause || chapterCompleted) break
                delay(500)
            }
        }
    }

    /**
     * 更新媒体状态
     */
    private fun upMediaSessionPlaybackState(state: Int) {
        mediaSessionCompat.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(MEDIA_SESSION_ACTIONS)
                .setState(state, exoPlayer.currentPosition, 1f)
                .setBufferedPosition(exoPlayer.bufferedPosition)
                .addCustomAction(
                    APP_ACTION_STOP,
                    getString(R.string.stop),
                    R.drawable.ic_stop_black_24dp
                )
                .addCustomAction(
                    APP_ACTION_TIMER,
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
            override fun onSeekTo(pos: Long) {
                position = pos.toInt()
                AudioPlay.playPositionChanged(position)
                exoPlayer.seekTo(pos)
            }

            override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                return MediaButtonReceiver.handleIntent(this@AudioPlayService, mediaButtonEvent)
            }

            override fun onPlay() = resume()

            override fun onPause() = pause()

            override fun onCustomAction(action: String?, extras: Bundle?) {
                action ?: return

                when (action) {
                    APP_ACTION_STOP -> stopSelf()
                    APP_ACTION_TIMER -> addTimer()
                }
            }

            override fun onSkipToPrevious() {
                super.onSkipToPrevious()
                AudioPlay.prev()
            }

            override fun onSkipToNext() {
                super.onSkipToNext()
                AudioPlay.next()
            }

        })
        mediaSessionCompat.setMediaButtonReceiver(
            broadcastPendingIntent<MediaButtonReceiver>(Intent.ACTION_MEDIA_BUTTON)
        )
        mediaSessionCompat.isActive = true
    }

    /**
     * 断开耳机监听
     */
    private fun initBroadcastReceiver() {
        broadcastReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY == intent.action) {
                    pause()
                }
            }
        }
        val intentFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        registerReceiver(broadcastReceiver, intentFilter)
    }

    /**
     * 音频焦点变化
     */
    override fun onAudioFocusChange(focusChange: Int) {
        if (AppConfig.ignoreAudioFocus) {
            AppLog.put("忽略音频焦点处理(有声)")
            return
        }
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (needResumeOnAudioFocusGain) {
                    AppLog.put("音频焦点获得,继续播放")
                    resume()
                } else {
                    AppLog.put("音频焦点获得")
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                AppLog.put("音频焦点丢失,暂停播放")
                pause()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                AppLog.put("音频焦点暂时丢失并会很快再次获得,暂停播放")
                if (!pause) {
                    needResumeOnAudioFocusGain = true
                    pause(false)
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // 短暂丢失焦点，这种情况是被其他应用申请了短暂的焦点希望其他声音能压低音量（或者关闭声音）凸显这个声音（比如短信提示音），
                AppLog.put("音频焦点短暂丢失,不做处理")
            }
        }
    }

    private fun createNotification(): NotificationCompat.Builder {
        var nTitle: String = when {
            pause -> getString(R.string.audio_pause)
            chapterToStop > 0 -> getString(R.string.playing_timer_chapter, chapterToStop)
            timeMinute > 0 -> getString(
                R.string.playing_timer,
                timeMinute
            )

            else -> getString(R.string.audio_play_t)
        }
        nTitle += ": ${AudioPlay.book?.name}"
        var nSubtitle = AudioPlay.durChapter?.title
        if (nSubtitle.isNullOrEmpty()) {
            nSubtitle = getString(R.string.audio_play_s)
        }
        val builder = NotificationCompat
            .Builder(this@AudioPlayService, AppConst.channelIdReadAloud)
            .setSmallIcon(R.drawable.ic_volume_up)
            .setSubText(getString(R.string.audio))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(nTitle)
            .setContentText(nSubtitle)
            .setContentIntent(
                activityPendingIntent<AudioPlayActivity>("activity") {
                    AudioPlay.book?.let {
                        putExtra("bookUrl", it.bookUrl)
                    }
                }
            )
        builder.setLargeIcon(cover)
        builder.addAction(
            R.drawable.ic_skip_previous,
            getString(R.string.previous),
            servicePendingIntent<AudioPlayService>(IntentAction.prev)
        )
        if (pause) {
            builder.addAction(
                R.drawable.ic_play_24dp,
                getString(R.string.resume),
                servicePendingIntent<AudioPlayService>(IntentAction.resume)
            )
        } else {
            builder.addAction(
                R.drawable.ic_pause_24dp,
                getString(R.string.pause),
                servicePendingIntent<AudioPlayService>(IntentAction.pause)
            )
        }
        builder.addAction(
            R.drawable.ic_skip_next,
            getString(R.string.next),
            servicePendingIntent<AudioPlayService>(IntentAction.next)
        )
        builder.addAction(
            R.drawable.ic_stop_black_24dp,
            getString(R.string.stop),
            servicePendingIntent<AudioPlayService>(IntentAction.stop)
        )
        builder.addAction(
            R.drawable.ic_time_add_24dp,
            getString(R.string.set_timer),
            servicePendingIntent<AudioPlayService>(IntentAction.addTimer)
        )
        builder.setStyle(
            androidx.media.app.NotificationCompat.MediaStyle()
                .setShowActionsInCompactView(0, 1, 2)
                .setMediaSession(mediaSessionCompat.sessionToken)
        )
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        return builder
    }

    private fun upAudioPlayNotification() {
        upNotificationJob = execute {
            try {
                val notification = createNotification()
                notificationManager.notify(NotificationId.AudioPlayService, notification.build())
            } catch (e: Exception) {
                AppLog.put("创建音频播放通知出错,${e.localizedMessage}", e, true)
            }
        }
    }

    /**
     * 更新通知
     */
    override fun startForegroundNotification() {
        execute {
            try {
                val notification = createNotification()
                startForeground(NotificationId.AudioPlayService, notification.build())
            } catch (e: Exception) {
                AppLog.put("创建音频播放通知出错,${e.localizedMessage}", e, true)
                //创建通知出错不结束服务就会崩溃,服务必须绑定通知
                stopSelf()
            }
        }
    }

    /**
     * 请求音频焦点
     * @return 音频焦点
     */
    private fun requestFocus(): Boolean {
        if (AppConfig.ignoreAudioFocus) {
            return true
        }
        return MediaHelp.requestFocus(mFocusRequest)
    }

    /**
     * 放弃音频焦点
     */
    private fun abandonFocus() {
        @Suppress("DEPRECATION")
        audioManager.abandonAudioFocus(this)
    }

}
