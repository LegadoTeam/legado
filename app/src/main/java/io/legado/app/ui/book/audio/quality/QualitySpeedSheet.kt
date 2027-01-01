package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.LayoutInflater
import android.view.View
import io.legado.app.R
import io.legado.app.databinding.DialogQualitySpeedSheetBinding
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 质感视效新 UI 的倍速弹窗（听书 / 沉浸听书共用），对照 MD3 朗读页 ReadAloudSpeedSheet：
 * 圆角底部面板 + 可选「跟随系统」开关卡片 + 带数值标签与减速/加速说明的滑块卡片，
 * 背景与控件颜色全部取自当前封面的 Material3 动态色板。
 */
class QualitySpeedSheet(
    context: Context,
    palette: QualityColors,
    initialSpeed: Float,
    followSys: Boolean = false,
    private val showFollowSys: Boolean = false,
    private val onFollowSysChanged: ((Boolean) -> Unit)? = null,
    private val onSpeedChanged: (Float) -> Unit,
) : QualitySheetDialog(context, palette) {

    private val binding = DialogQualitySpeedSheetBinding.inflate(LayoutInflater.from(context))
    private var speed = snapSpeed(initialSpeed)
    private var followSys = followSys

    init {
        setSheetContent(context.getString(R.string.read_aloud_speed), binding.root)
        bindColors()
        bindViews()
        refreshUi(animateSwitch = false)
    }

    private fun bindColors() {
        val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        binding.followCard.background = cardBackground(12f, palette.surfaceContainerLow)
        binding.followTitle.text = context.getString(R.string.flow_sys)
        binding.followTitle.setTextColor(palette.onSurface)
        binding.followTitle.typeface = medium
        binding.followSwitch.apply {
            trackOnColor = palette.primary
            trackOffColor = palette.surfaceContainerHighest
            thumbOnColor = palette.onPrimary
            thumbOffColor = palette.outline
            outlineColor = palette.outline
            checkColor = palette.onPrimaryContainer
        }

        binding.speedCard.background = roundedDrawable(24f, palette.surfaceContainerHigh)
        binding.speedTitle.text = context.getString(R.string.read_aloud_adjust_speed)
        binding.speedTitle.setTextColor(palette.onSurface)
        binding.speedTitle.typeface = medium
        binding.speedValue.background = roundedDrawable(8f, palette.surfaceContainer)
        binding.speedValue.setTextColor(palette.onSurface)
        binding.speedValue.typeface = medium
        binding.speedSlider.apply {
            valueFrom = MIN_SPEED
            valueTo = MAX_SPEED
            stepSize = STEP
            activeColor = palette.primary
            thumbColor = palette.primary
            inactiveColor = palette.surfaceContainerHighest
            activeTickColor = palette.onPrimary
            inactiveTickColor = palette.onSurfaceVariant
            valueLabelProvider = { value -> formatSpeed(value) }
        }
        binding.speedMinLabel.text = context.getString(R.string.fast_rewind)
        binding.speedMaxLabel.text = context.getString(R.string.fast_forward)
        binding.speedMinLabel.setTextColor(palette.onSurfaceVariant)
        binding.speedMaxLabel.setTextColor(palette.onSurfaceVariant)
    }

    private fun bindViews() {
        binding.followCard.visibility = if (showFollowSys) View.VISIBLE else View.GONE
        binding.followCard.setOnClickListener { setFollowSys(!followSys, fromUser = true) }
        binding.followSwitch.onCheckedChange = { checked -> setFollowSys(checked, fromUser = true) }
        binding.speedSlider.apply {
            onValueChange = { value -> binding.speedValue.text = formatSpeed(value) }
            onValueChangeFinished = { value ->
                val snapped = snapSpeed(value)
                speed = snapped
                binding.speedValue.text = formatSpeed(snapped)
                onSpeedChanged(snapped)
            }
        }
    }

    private fun refreshUi(animateSwitch: Boolean) {
        binding.followSwitch.setChecked(followSys, animateSwitch)
        val enabled = !(showFollowSys && followSys)
        val displaySpeed = if (enabled) speed else 1.0f
        binding.speedSlider.isEnabled = enabled
        binding.speedSlider.value = displaySpeed
        binding.speedValue.text = formatSpeed(displaySpeed)
    }

    private fun setFollowSys(checked: Boolean, fromUser: Boolean) {
        if (followSys == checked) return
        followSys = checked
        refreshUi(animateSwitch = true)
        if (fromUser) onFollowSysChanged?.invoke(checked)
    }

    private fun snapSpeed(value: Float): Float =
        ((value * 10f).roundToInt() / 10f).coerceIn(MIN_SPEED, MAX_SPEED)

    private fun formatSpeed(value: Float): String =
        String.format(Locale.ROOT, "%.1fX", snapSpeed(value))

    private fun roundedDrawable(radiusDp: Float, fill: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = radiusDp * density
        }

    private fun cardBackground(radiusDp: Float, fill: Int): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(applyAlpha(palette.onSurface, 0.10f)),
        roundedDrawable(radiusDp, fill),
        roundedDrawable(radiusDp, Color.WHITE),
    )

    private companion object {
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 3.0f
        const val STEP = 0.1f
    }
}
