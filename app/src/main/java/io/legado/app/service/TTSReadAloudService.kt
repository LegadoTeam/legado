package io.legado.app.service

import android.app.PendingIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.PreferKey
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.MediaHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.model.AudioPlay
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.audio.ImmersiveListenState
import io.legado.app.utils.GSON
import io.legado.app.utils.LogUtils
import io.legado.app.utils.buildMainHandler
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getPrefString
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicLong

internal fun pendingSpeechPageMoves(visiblePageIndex: Int, targetPageIndex: Int): Int =
    if (visiblePageIndex < 0) 0 else (targetPageIndex - visiblePageIndex).coerceAtLeast(0)

/** The queue can skip a punctuation-only suffix even when the full paragraph is speakable. */
internal fun speechCallbackIndex(id: String, currentIndex: Int, unitCount: Int): Int? =
    id.split(':', limit = 4).getOrNull(2)?.toIntOrNull()?.takeIf { it in currentIndex until unitCount }

/** OPPO / OnePlus / realme ColorOS system speech engines. */
internal fun isColorOsSpeechEngine(engine: String?): Boolean {
    val value = engine.orEmpty().lowercase()
    return listOf("oppo", "coloros", "heytap", "oneplus", "realme")
        .any { value.contains(it) }
}

/**
 * 本地朗读
 */
class TTSReadAloudService : BaseReadAloudService() {

    override val paragraphSpeechLimit: Int get() = TextToSpeech.getMaxSpeechInputLength()

    private var textToSpeech: TextToSpeech? = null
    private var ttsInitFinish = false
    private var ttsEnginePackage: String? = null
    // 引擎重建时保留播放请求，暂停或切换内容时由 playStop 取消。
    private var playbackRequested = false
    private var ttsInitGeneration = 0L
    private val ttsUtteranceListener = TTSUtteranceListener()
    private var speakJob: Coroutine<*>? = null
    private val playbackSessionId = AtomicLong()
    private val callbackHandler by lazy { buildMainHandler() }
    private val TAG = "TTSReadAloudService"

    override fun onCreate() {
        super.onCreate()
        kotlin.runCatching {
            initTts()
        }.onFailure {
            if (AppConfig.paragraphReadMode) pauseReadAloud()
            AppLog.put("${getString(R.string.tts_init_failed)}\n$it", it, true)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        clearTTS()
    }

    @Synchronized
    private fun initTts() {
        ttsInitFinish = false
        val generation = ++ttsInitGeneration
        val listener = TextToSpeech.OnInitListener { status ->
            // Construction and shutdown can finish before their asynchronous init callback.
            callbackHandler.post { onTtsInitialized(generation, status) }
        }
        val engine = GSON.fromJsonObject<SelectItem<String>>(ReadAloud.ttsEngine).getOrNull()?.value
        ttsEnginePackage = engine
        LogUtils.d(TAG, "initTts engine:$engine colorOs:${isColorOsSpeechEngine(engine)}")
        if (AppConfig.recordLog) {
            AppLog.putDebug("$TAG initTts engine:$engine colorOs:${isColorOsSpeechEngine(engine)}")
        }
        textToSpeech = if (engine.isNullOrBlank()) {
            TextToSpeech(this, listener)
        } else {
            TextToSpeech(this, listener, engine)
        }
        upSpeechRate()
    }

    @Synchronized
    fun clearTTS() {
        ttsInitGeneration++
        playbackSessionId.incrementAndGet()
        textToSpeech?.runCatching {
            stop()
            shutdown()
        }
        textToSpeech = null
        ttsInitFinish = false
    }

    @Synchronized
    private fun onTtsInitialized(generation: Long, status: Int) {
        if (generation != ttsInitGeneration) return
        if (status == TextToSpeech.SUCCESS) {
            textToSpeech?.let {
                it.setOnUtteranceProgressListener(ttsUtteranceListener)
                ttsInitFinish = true
                if (playbackRequested) play()
            }
        } else {
            if (AppConfig.paragraphReadMode) pauseReadAloud()
            toastOnUi(R.string.tts_init_failed)
        }
    }

    @Synchronized
    override fun play() {
        val sessionId = playbackSessionId.incrementAndGet()
        if (paragraphMode && paragraphWaitingForChapter) return
        playbackRequested = true
        if (!ttsInitFinish) return
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            ReadBook.readAloud()
            return
        }
        super.play()
        if (paragraphMode) {
            restartParagraphSession()
            playParagraphQueue(sessionId)
            return
        }
        MediaHelp.playSilentSound(this@TTSReadAloudService)
        speakJob?.cancel()
        val startSpeak = nowSpeak
        val startParagraphPos = paragraphStartPos
        val queuedUnits = readAloudUnits
        val speechChapter = textChapter ?: return
        val splitByPage = readAloudByPage
        val punctuation = if (splitByPage) SystemSpeechPunctuation.AUTO else {
            SystemSpeechPunctuation.fromPreference(getPrefString(PreferKey.systemSpeechPunctuation))
        }
        speakJob = execute {
            val pageStarts = if (splitByPage) emptyList() else speechChapter.pages.map { it.chapterPosition }
            LogUtils.d(TAG, "朗读列表大小 ${contentList.size}")
            LogUtils.d(TAG, "朗读页数 ${textChapter?.pageSize}")
            if (textToSpeech == null) throw NoStackTraceException("tts is null")
            var isAddedText = false
            for (i in startSpeak until queuedUnits.size) {
                ensureActive()
                if (!isCurrentPlayback(sessionId)) return@execute
                val unit = queuedUnits[i]
                val paragraphText = unit.text
                val firstOffset = if (i == startSpeak) startParagraphPos else 0
                val text = paragraphText.substring(firstOffset)
                if (text.isBlank() || text.matches(AppPattern.notReadAloudRegex)) continue
                var chunkStart = unit.chapterPosition + firstOffset
                val textEnd = chunkStart + text.length
                // Range-less engines can follow the next punctuation without advancing the paragraph.
                while (chunkStart < textEnd) {
                    ensureActive()
                    val chunkEnd = unit.chapterPosition + unit.systemSpeechChunkEnd(
                        chunkStart - unit.chapterPosition,
                        TextToSpeech.getMaxSpeechInputLength(),
                        pageStarts,
                        punctuation,
                    )
                    val chunk = paragraphText.substring(
                        chunkStart - unit.chapterPosition, chunkEnd - unit.chapterPosition
                    )
                    val result = speakCurrent(
                        sessionId, chunk,
                        if (isAddedText) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH,
                        i, chunkStart, chunkEnd == textEnd
                    ) ?: return@execute
                    if (result == TextToSpeech.ERROR) {
                        if (!isAddedText) {
                            AppLog.put("tts出错 尝试重新初始化")
                            clearTTS()
                            initTts()
                            return@execute
                        }
                        AppLog.put("tts朗读出错:$chunk")
                    }
                    isAddedText = true
                    chunkStart = chunkEnd
                }
            }
            LogUtils.d(TAG, "朗读内容添加完成")
            if (!isAddedText && isCurrentPlayback(sessionId)) {
                // 空队列兜底：不能在被取消的朗读协程里 delay + nextChapter——
                // playStop() 会把本协程一起取消，delay 之后的推进跑不到，服务留在无声卡死。
                // 切到主线程处理器按会话守卫收尾；中间静音章照常往后走，只有单章循环且本章
                // 从头就无可读内容时才终止，避免回本章空转。
                callbackHandler.post {
                    if (!isCurrentPlayback(sessionId)) return@post
                    playStop()
                    if (chapterHasReadableText || !shouldStopOnEmptyChapter()) {
                        nextChapter(auto = true)
                    } else {
                        stopSelf()
                    }
                }
            }
        }.onError {
            AppLog.put("tts朗读出错\n${it.localizedMessage}", it, true)
        }
    }

    /** 本章无可读内容时，是否应当终止：单章循环本章立即停；列表/随机连续静音走完一轮才停。 */
    private fun shouldStopOnEmptyChapter(): Boolean {
        if (!immersiveListenActive) return false
        if (ImmersiveListenState.playMode == AudioPlay.PlayMode.SINGLE_LOOP) return true
        val chapterCount = ReadBook.simulatedChapterSize
        if (chapterCount <= 0) return false
        // 列表循环/随机模式连续静音走完一轮即终止，不重复计算随机目标
        return consecutiveSilentChapters >= chapterCount
    }

    private fun playParagraphQueue(sessionId: Long) {
        MediaHelp.playSilentSound(this)
        speakJob?.cancel()
        val queuedItems = paragraphSpeechItems
        val firstSpeak = nowSpeak
        speakJob = execute {
            var added = false
            for (index in firstSpeak until queuedItems.size) {
                ensureActive()
                if (!isCurrentPlayback(sessionId)) return@execute
                val speech = queuedItems[index]
                val result = speakCurrent(
                    sessionId, speech.text,
                    if (added) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH,
                    index, speech.item.canonicalPositionAt(speech.textStart), true
                ) ?: return@execute
                if (result == TextToSpeech.ERROR) {
                    callbackHandler.post {
                        if (isCurrentPlayback(sessionId)) pauseReadAloud()
                    }
                    return@execute
                }
                added = true
            }
        }.onError {
            if (isCurrentPlayback(sessionId)) {
                AppLog.put("tts朗读出错\n${it.localizedMessage}", it, true)
                callbackHandler.post {
                    if (isCurrentPlayback(sessionId)) pauseReadAloud()
                }
            }
        }
    }

    @Synchronized
    override fun playStop() {
        playbackRequested = false
        playbackSessionId.incrementAndGet()
        speakJob?.cancel()
        textToSpeech?.runCatching {
            stop()
        }
    }

    /**
     * 更新朗读速度
     */
    override fun upSpeechRate(reset: Boolean) {
        if (AppConfig.ttsFlowSys) {
            if (reset) {
                clearTTS()
                initTts()
            }
        } else {
            val speechRate = (AppConfig.ttsSpeechRate + 5) / 10f
            textToSpeech?.setSpeechRate(speechRate)
        }
    }

    /**
     * 暂停朗读
     */
    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        playStop()
    }

    /**
     * 恢复朗读
     */
    override fun resumeReadAloud() {
        super.resumeReadAloud()
        play()
    }

    /**
     * 朗读监听
     */
    private inner class TTSUtteranceListener : UtteranceProgressListener() {

        private val TAG = "TTSUtteranceListener"
        private var startCallbackLogged = false
        private var rangeCallbackLogged = false

        override fun onStart(s: String) {
            dispatchCurrentCallback(s) {
                if (paragraphMode) {
                    utteranceParagraphIndex(s)?.let(::paragraphStarted)
                    return@dispatchCurrentCallback
                }
                val msg = "onStart nowSpeak:$nowSpeak pageIndex:$pageIndex utteranceId:$s"
                LogUtils.d(TAG, msg)
                if (AppConfig.recordLog && !startCallbackLogged) {
                    startCallbackLogged = true
                    AppLog.putDebug("$TAG $msg")
                }
                if (textChapter != null) {
                    val position = utterancePosition(s)
                    // Resume from the current chunk without changing previous/next paragraph semantics.
                    val unit = readAloudUnits.getOrNull(nowSpeak) ?: return@dispatchCurrentCallback
                    val offset = position - unit.chapterPosition
                    if (offset in unit.text.indices) {
                        paragraphStartPos = offset
                        readAloudNumber = position
                    }
                    moveToSpeechPage(position)
                    upTtsProgress(position)
                }
            }
        }

        override fun onDone(s: String) {
            dispatchCurrentCallback(s) {
                if (paragraphMode) {
                    utteranceParagraphIndex(s)?.let(::paragraphFinished)
                    return@dispatchCurrentCallback
                }
                LogUtils.d(TAG, "onDone utteranceId:$s")
                if (utteranceIsLastPart(s)) nextParagraph()
            }
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            super.onRangeStart(utteranceId, start, end, frame)
            dispatchCurrentCallback(utteranceId) {
                if (paragraphMode) {
                    val index = utteranceParagraphIndex(utteranceId) ?: return@dispatchCurrentCallback
                    val speech = paragraphSpeechItems[index]
                    val clamped = start.coerceIn(0, speech.text.length)
                    upTtsProgress(speech.item.canonicalPositionAt(speech.textStart + clamped))
                    return@dispatchCurrentCallback
                }
                val msg =
                    "onRangeStart nowSpeak:$nowSpeak pageIndex:$pageIndex utteranceId:$utteranceId start:$start end:$end frame:$frame " +
                        "chunkLength:${utteranceChunkLength(utteranceId)} colorOs:${isColorOsSpeechEngine(ttsEnginePackage)}"
                LogUtils.d(TAG, msg)
                if (AppConfig.recordLog && !rangeCallbackLogged) {
                    rangeCallbackLogged = true
                    AppLog.putDebug("$TAG $msg")
                }
                val clampedStart = start.coerceIn(0, utteranceChunkLength(utteranceId))
                val position = utterancePosition(utteranceId) + clampedStart
                moveToSpeechPage(position)
                upTtsProgress(position)
            }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            dispatchCurrentCallback(utteranceId) {
                if (paragraphMode) {
                    pauseReadAloud()
                    return@dispatchCurrentCallback
                }
                LogUtils.d(
                    TAG,
                    "onError nowSpeak:$nowSpeak pageIndex:$pageIndex utteranceId:$utteranceId errorCode:$errorCode"
                )
                if (utteranceIsLastPart(utteranceId)) nextParagraph()
            }
        }

        private fun nextParagraph() {
            //跳过全标点段落
            do {
                paragraphStartPos = 0
                nowSpeak++
                if (nowSpeak >= contentList.size) {
                    nextChapter(auto = true)
                    return
                }
                readAloudNumber = readAloudUnits[nowSpeak].chapterPosition
            } while (contentList[nowSpeak].matches(AppPattern.notReadAloudRegex))
        }

        @Deprecated("Deprecated in Java")
        override fun onError(s: String) {
            dispatchCurrentCallback(s) {
                if (paragraphMode) {
                    pauseReadAloud()
                    return@dispatchCurrentCallback
                }
                LogUtils.d(TAG, "onError nowSpeak:$nowSpeak pageIndex:$pageIndex s:$s")
                if (utteranceIsLastPart(s)) nextParagraph()
            }
        }
    }

    private fun utterancePosition(id: String?): Int =
        id?.substringBeforeLast(':')?.substringAfterLast(':')?.toIntOrNull() ?: readAloudNumber

    /** Some OEM engines deliver range offsets outside the utterance; clamp with its length. */
    private fun utteranceChunkLength(id: String?): Int =
        id?.split(':', limit = 5)?.getOrNull(3)?.toIntOrNull() ?: 0

    private fun utteranceIsLastPart(id: String?): Boolean =
        id?.substringAfterLast(':') == "true"

    private fun utteranceParagraphIndex(id: String?): Int? =
        id?.split(':', limit = 5)?.getOrNull(2)?.toIntOrNull()?.takeIf {
            !pause && isParagraphPlaybackCurrent() && it in paragraphSpeechItems.indices
        }

    private fun utteranceId(
        sessionId: Long,
        index: Int,
        position: Int,
        last: Boolean,
        chunkLength: Int,
    ): String {
        return "${AppConst.APP_TAG}:$sessionId:$index:$chunkLength:$position:$last"
    }

    private fun speakCurrent(
        sessionId: Long,
        text: String,
        queueMode: Int,
        index: Int,
        position: Int,
        last: Boolean
    ): Int? {
        synchronized(this) {
            if (!isCurrentPlayback(sessionId)) return null
            val tts = textToSpeech ?: return TextToSpeech.ERROR
            return tts.runCatching {
                speak(
                    text, queueMode, null,
                    utteranceId(sessionId, index, position, last, text.length)
                )
            }.getOrElse {
                AppLog.put("tts出错\n${it.localizedMessage}", it, true)
                TextToSpeech.ERROR
            }
        }
    }

    private fun isCurrentPlayback(sessionId: Long): Boolean {
        return sessionId == playbackSessionId.get()
    }

    private fun dispatchCurrentCallback(utteranceId: String?, block: () -> Unit) {
        val prefix = "${AppConst.APP_TAG}:"
        val id = utteranceId?.takeIf { it.startsWith(prefix) } ?: return
        val sessionId = id.substringAfter(prefix).substringBefore(':').toLongOrNull() ?: return
        if (sessionId != playbackSessionId.get()) return
        callbackHandler.post {
            synchronized(this) {
                if (sessionId != playbackSessionId.get()) return@post
                if (!paragraphMode) {
                    val index = speechCallbackIndex(id, nowSpeak, readAloudUnits.size) ?: return@post
                    if (index != nowSpeak) {
                        paragraphStartPos = 0
                        nowSpeak = index
                    }
                }
                block()
            }
        }
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<TTSReadAloudService>(actionStr)
    }

}
