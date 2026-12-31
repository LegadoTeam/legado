package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import io.legado.app.R
import io.legado.app.databinding.DialogQualityTimerSheetBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.service.MAX_CHAPTER_STOP_COUNT
import kotlin.math.roundToInt

/**
 * 质感视效新 UI 的定时弹窗（听书 / 沉浸听书共用），对照 MD3 朗读页 ReadAloudTimerSheet：
 * 圆角底部面板 + 分钟/章节分段页签 + 快捷预设下拉卡片 + 可展开滑块卡片（带步进按钮），
 * 背景与控件颜色全部取自当前封面的 Material3 动态色板。
 */
class QualityTimerSheet(
    context: Context,
    palette: QualityColors,
    initialMinute: Int,
    initialChapter: Int,
    private val useEpisodes: Boolean,
    private val onApplyMinute: (Int) -> Unit,
    private val onApplyChapter: (Int) -> Unit,
) : QualitySheetDialog(context, palette) {

    private enum class Mode { Minute, Chapter }

    private val binding = DialogQualityTimerSheetBinding.inflate(LayoutInflater.from(context))
    private val maxChapters = MAX_CHAPTER_STOP_COUNT
    private val minutePresets = intArrayOf(0, 10, 15, 20, 25, 30, 45, 60, 90, 120, 180)
    private val chapterPresets = intArrayOf(0, 1, 2, 3, 5, 8, 10, 15, 20)
    private var mode: Mode = when {
        initialChapter > 0 -> Mode.Chapter
        initialMinute > 0 -> Mode.Minute
        AppConfig.sleepTimerPreferChapter -> Mode.Chapter
        else -> Mode.Minute
    }
    private var minuteValue = initialMinute.coerceIn(0, MAX_MINUTES)
    private var chapterValue = initialChapter.coerceIn(0, maxChapters)
    private var sliderExpanded = false
    private var presetPopup: PopupWindow? = null

    init {
        setSheetContent(context.getString(R.string.set_timer), binding.root)
        bindColors()
        bindViews()
        refreshUi()
    }

    private fun bindColors() {
        val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        binding.presetCard.background = cardBackground(12f, palette.surfaceContainerHigh, ripple = true)
        binding.presetTitle.text = context.getString(R.string.timer_preset_duration)
        binding.presetTitle.setTextColor(palette.onSurface)
        binding.presetTitle.typeface = medium
        binding.presetChip.background = roundedDrawable(8f, palette.surfaceContainer)
        binding.presetChip.setTextColor(palette.onSurface)
        binding.presetChip.typeface = medium
        binding.presetArrow.setColorFilter(palette.onSurfaceVariant)

        binding.sliderCard.background = roundedDrawable(12f, palette.surfaceContainerLow)
        binding.sliderHeader.background = RippleDrawable(
            ColorStateList.valueOf(applyAlpha(palette.onSurface, 0.10f)),
            null,
            roundedDrawable(12f, Color.WHITE),
        )
        binding.sliderTitle.setTextColor(palette.onSurface)
        binding.sliderTitle.typeface = medium
        binding.sliderDesc.setTextColor(palette.onSurfaceVariant)

        binding.stepValue.background = roundedDrawable(8f, palette.surfaceContainerHigh)
        binding.stepValue.setTextColor(palette.onSurface)
        binding.stepValue.typeface = medium
        binding.stepMinus.background = stepButtonBackground()
        binding.stepPlus.background = stepButtonBackground()
        binding.stepMinus.setColorFilter(palette.onSurface)
        binding.stepPlus.setColorFilter(palette.onSurface)
        binding.stepMinus.contentDescription = context.getString(R.string.a11y_decrease)
        binding.stepPlus.contentDescription = context.getString(R.string.a11y_increase)

        binding.timerSlider.apply {
            activeColor = palette.primary
            thumbColor = palette.primary
            inactiveColor = palette.surfaceContainerHighest
            activeTickColor = palette.onPrimary
            inactiveTickColor = palette.onSurfaceVariant
            valueLabelProvider = { value -> formatValue(value.roundToInt()) }
        }
    }

    private fun bindViews() {
        binding.tabMinute.setOnClickListener { selectMode(Mode.Minute) }
        binding.tabChapter.setOnClickListener { selectMode(Mode.Chapter) }
        binding.presetCard.setOnClickListener { showPresetMenu() }
        binding.sliderHeader.setOnClickListener { toggleSlider() }
        binding.stepMinus.setOnClickListener { stepBy(-1) }
        binding.stepPlus.setOnClickListener { stepBy(1) }
        binding.timerSlider.apply {
            onValueChange = { value ->
                val intValue = value.roundToInt()
                if (mode == Mode.Minute) minuteValue = intValue else chapterValue = intValue
                refreshLabels()
            }
            onValueChangeFinished = { value -> commitValue(value.roundToInt()) }
        }
    }

    private fun refreshUi() {
        refreshTabs()
        refreshSliderCard()
        refreshLabels()
        binding.timerSlider.visibility = if (sliderExpanded) View.VISIBLE else View.GONE
    }

    private fun refreshTabs() {
        binding.tabMinute.text = context.getString(R.string.sleep_timer_by_time)
        binding.tabChapter.text = context.getString(
            if (useEpisodes) R.string.sleep_timer_by_episode else R.string.sleep_timer_by_chapter
        )
        listOf(
            binding.tabMinute to (mode == Mode.Minute),
            binding.tabChapter to (mode == Mode.Chapter),
        ).forEach { (tab, selected) ->
            tab.background = cardBackground(
                12f,
                if (selected) palette.secondaryContainer else palette.surfaceContainerLow,
                ripple = true,
            )
            tab.setTextColor(
                if (selected) palette.onSecondaryContainer else palette.onSurfaceVariant
            )
            tab.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tab.isSelected = selected
        }
    }

    private fun refreshSliderCard() {
        val minuteMode = mode == Mode.Minute
        binding.sliderTitle.text = context.getString(
            when {
                minuteMode -> R.string.set_timer
                useEpisodes -> R.string.sleep_timer_by_episode
                else -> R.string.sleep_timer_by_chapter
            }
        )
        binding.sliderDesc.text = if (minuteMode) {
            context.getString(R.string.timer_m, MAX_MINUTES)
        } else {
            context.getString(R.string.read_aloud_timer_chapter_summary)
        }
        binding.timerSlider.apply {
            valueFrom = 0f
            valueTo = if (minuteMode) MAX_MINUTES.toFloat() else maxChapters.toFloat()
            stepSize = 1f
            value = currentValue().toFloat()
        }
    }

    private fun refreshLabels() {
        val value = currentValue()
        val max = currentMax()
        val display = formatValue(value)
        binding.presetChip.text = display
        binding.stepValue.text = display
        val minusEnabled = value > 0
        val plusEnabled = value < max
        binding.stepMinus.isEnabled = minusEnabled
        binding.stepMinus.alpha = if (minusEnabled) 1f else 0.38f
        binding.stepPlus.isEnabled = plusEnabled
        binding.stepPlus.alpha = if (plusEnabled) 1f else 0.38f
    }

    private fun selectMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        sliderExpanded = false
        refreshUi()
    }

    private fun toggleSlider() {
        sliderExpanded = !sliderExpanded
        val transition = AutoTransition()
        transition.duration = 180L
        TransitionManager.beginDelayedTransition(binding.sliderCard, transition)
        binding.timerSlider.visibility = if (sliderExpanded) View.VISIBLE else View.GONE
    }

    private fun stepBy(delta: Int) {
        val current = currentValue()
        val next = (current + delta).coerceIn(0, currentMax())
        if (next == current) return
        commitValue(next)
    }

    private fun commitValue(value: Int) {
        if (mode == Mode.Minute) {
            val next = value.coerceIn(0, MAX_MINUTES)
            minuteValue = next
            chapterValue = 0
            if (next > 0) AppConfig.sleepTimerPreferChapter = false
            onApplyMinute(next)
        } else {
            val next = value.coerceIn(0, maxChapters)
            chapterValue = next
            minuteValue = 0
            if (next > 0) AppConfig.sleepTimerPreferChapter = true
            onApplyChapter(next)
        }
        refreshUi()
    }

    private fun currentValue(): Int = if (mode == Mode.Minute) minuteValue else chapterValue

    private fun currentMax(): Int = if (mode == Mode.Minute) MAX_MINUTES else maxChapters

    private fun formatValue(value: Int): String = when {
        value <= 0 -> context.getString(R.string.close)
        mode == Mode.Minute -> context.getString(R.string.timer_m, value)
        useEpisodes -> context.getString(R.string.sleep_timer_episode_short, value)
        else -> context.getString(R.string.sleep_timer_chapters, value)
    }

    private fun showPresetMenu() {
        dismissPresetMenu()
        val presets = if (mode == Mode.Minute) minutePresets else chapterPresets
        val selected = currentValue()
        val rowHeight = dp(48f)
        val verticalPadding = dp(8f)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, verticalPadding, 0, verticalPadding)
        }
        presets.forEach { value ->
            val isSelected = value == selected
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16f), 0, dp(12f), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight)
                background = RippleDrawable(
                    ColorStateList.valueOf(applyAlpha(palette.onSurface, 0.10f)),
                    null,
                    ColorDrawable(Color.WHITE),
                )
                isClickable = true
            }
            val label = TextView(context).apply {
                text = formatValue(value)
                textSize = 14f
                setTextColor(if (isSelected) palette.primary else palette.onSurface)
                typeface = if (isSelected) {
                    Typeface.create("sans-serif-medium", Typeface.NORMAL)
                } else {
                    Typeface.DEFAULT
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val check = ImageView(context).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(palette.primary)
                alpha = if (isSelected) 1f else 0f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(dp(18f), dp(18f))
            }
            row.addView(label)
            row.addView(check)
            row.setOnClickListener {
                dismissPresetMenu()
                if (value != currentValue()) commitValue(value)
            }
            list.addView(row)
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = false
            background = roundedDrawable(16f, palette.surfaceContainerHigh)
            clipToOutline = true
            elevation = dp(8f).toFloat()
        }
        scroll.addView(
            list,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val contentHeight = presets.size * rowHeight + verticalPadding * 2
        val popupWidth = binding.presetCard.width.coerceAtLeast(dp(220f))
        val popup = PopupWindow(
            scroll,
            popupWidth,
            minOf(contentHeight, dp(320f)),
            true,
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8f).toFloat()
            setOnDismissListener { presetPopup = null }
        }
        presetPopup = popup
        popup.showAsDropDown(binding.presetCard, 0, dp(4f))
    }

    private fun dismissPresetMenu() {
        presetPopup?.dismiss()
        presetPopup = null
    }

    override fun dismiss() {
        dismissPresetMenu()
        super.dismiss()
    }

    private fun roundedDrawable(radiusDp: Float, fill: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = radiusDp * density
        }

    private fun cardBackground(radiusDp: Float, fill: Int, ripple: Boolean): Drawable {
        val content = roundedDrawable(radiusDp, fill)
        if (!ripple) return content
        return RippleDrawable(
            ColorStateList.valueOf(applyAlpha(palette.onSurface, 0.10f)),
            content,
            roundedDrawable(radiusDp, Color.WHITE),
        )
    }

    private fun stepButtonBackground(): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(applyAlpha(palette.onSurface, 0.10f)),
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(1f), palette.outlineVariant)
        },
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        },
    )

    private companion object {
        const val MAX_MINUTES = 180
    }
}
