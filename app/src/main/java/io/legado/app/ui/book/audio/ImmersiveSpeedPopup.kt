package io.legado.app.ui.book.audio

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import android.widget.SeekBar
import io.legado.app.databinding.PopupSeekBarBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadAloud
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.widget.seekbar.SeekBarChangeListener
import io.legado.app.utils.applyMd3PopupStyle
import kotlin.math.roundToInt

/**
 * 沉浸听书的倍速滑动条，交互与音频听书一致，但调整的是正文朗读语速。
 * 不改动 SliderPopup / AudioPlay / AudioPlayService。
 */
class ImmersiveSpeedPopup(
    private val context: Context,
    private val onSpeedChanged: (Float) -> Unit,
) : PopupWindow(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) {

    private val binding = PopupSeekBarBinding.inflate(LayoutInflater.from(context))

    init {
        contentView = binding.root
        applyMd3PopupStyle()
        isTouchable = true
        isOutsideTouchable = false
        isFocusable = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            binding.seekBar.min = 50
        }
        binding.seekBar.max = 300
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val speed = (progress / 10f).roundToInt() / 10f
                upSpeedText(speed)
                if (fromUser) {
                    AppConfig.ttsSpeechRate = (speed * 10f - 5f).roundToInt().coerceIn(0, 45)
                    onSpeedChanged(speed)
                    ReadAloud.upTtsSpeechRate(context)
                    if (BaseReadAloudService.isPlay()) {
                        ReadAloud.pause(context)
                        ReadAloud.resume(context)
                    }
                }
            }
        })
    }

    override fun showAsDropDown(anchor: View?, xoff: Int, yoff: Int, gravity: Int) {
        val speed = (AppConfig.ttsSpeechRate + 5) / 10f
        binding.seekBar.progress = (speed * 100f).roundToInt().coerceIn(50, 300)
        upSpeedText(speed)
        super.showAsDropDown(anchor, xoff, yoff, gravity)
    }

    @SuppressLint("SetTextI18n")
    private fun upSpeedText(speed: Float) {
        binding.tvSeekValue.text = "%.1fX".format(speed)
    }
}
