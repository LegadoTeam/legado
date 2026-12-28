package io.legado.app.ui.book.audio

import io.legado.app.model.AudioPlay
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.putPrefInt
import splitties.init.appCtx

/**
 * 沉浸听书自己的循环模式，独立于音频听书（AudioPlay.playMode），
 * 退出沉浸听书后不影响小说正文或音频听书原有的朗读/播放设置。
 */
object ImmersiveListenState {
    private const val PLAY_MODE_KEY = "immersiveListenPlayMode"

    var playMode: AudioPlay.PlayMode
        get() = AudioPlay.PlayMode.entries.getOrNull(
            appCtx.getPrefInt(PLAY_MODE_KEY, AudioPlay.PlayMode.LIST_END_STOP.ordinal)
        ) ?: AudioPlay.PlayMode.LIST_END_STOP
        set(value) {
            appCtx.putPrefInt(PLAY_MODE_KEY, value.ordinal)
        }

    fun nextPlayMode(): AudioPlay.PlayMode {
        val next = playMode.next()
        playMode = next
        return next
    }
}
