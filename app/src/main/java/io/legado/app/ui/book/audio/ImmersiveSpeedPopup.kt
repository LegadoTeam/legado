package io.legado.app.ui.book.audio

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import android.widget.SeekBar
import androidx.core.view.isVisible
import io.legado.app.databinding.PopupSeekBarBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadAloud
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.widget.seekbar.SeekBarChangeListener
import io.legado.app.utils.applyMd3PopupStyle
import kotlin.math.roundToInt

/**
 * 沉浸听书的倍速滑动条，交互与音频听书一致，但调整的是正文朗读语速。
 * 弹窗内带「跟随系统」开关，与朗读菜单共用 AppConfig.ttsFlowSys；音频听书弹窗不显示该开关。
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
        // 跟随系统开关仅沉浸听书弹窗显示；音频弹窗（SliderPopup）保持隐藏
        binding.llFollowSys.isVisible = true
        binding.cbFollowSys.isChecked = AppConfig.ttsFlowSys
        binding.cbFollowSys.setOnUserCheckedChangeListener { checked ->
            AppConfig.ttsFlowSys = checked
            applyFollowSysState()
            // 切换后重新应用语速，朗读中暂停恢复（对齐朗读菜单 upTtsSpeechRate）
            ReadAloud.upTtsSpeechRate(context)
            if (BaseReadAloudService.isPlay()) {
                ReadAloud.pause(context)
                ReadAloud.resume(context)
            }
            onSpeedChanged(currentSpeed())
        }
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
        applyFollowSysState()
        super.showAsDropDown(anchor, xoff, yoff, gravity)
    }

    /** 跟随系统开启：滑条置灰禁用，显示 1.0X；关闭：启用滑条，按保存语速显示。 */
    private fun applyFollowSysState() {
        val followSys = AppConfig.ttsFlowSys
        binding.seekBar.isEnabled = !followSys
        val speed = currentSpeed()
        binding.seekBar.progress = (speed * 100f).roundToInt().coerceIn(50, 300)
        upSpeedText(speed)
    }

    private fun currentSpeed(): Float =
        if (AppConfig.ttsFlowSys) 1.0f else (AppConfig.ttsSpeechRate + 5) / 10f

    @SuppressLint("SetTextI18n")
    private fun upSpeedText(speed: Float) {
        binding.tvSeekValue.text = "%.1fX".format(speed)
    }
}
