package io.legado.app.ui.book.read

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.TextViewCompat
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.databinding.ViewReadAloudFloatBarBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.theme.bottomBackground
import io.legado.app.lib.theme.getPrimaryTextColor
import io.legado.app.model.ReadAloud
import io.legado.app.service.BaseReadAloudService
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.dpToPx
import kotlin.math.abs
import kotlin.math.roundToInt

/** Reader-only controls; positions are fractions of the safe viewport, so rotation stays reachable. */
class ReadAloudControls(
    private val binding: ViewReadAloudFloatBarBinding,
    private val refresh: () -> Unit,
) : SharedPreferences.OnSharedPreferenceChangeListener {
    private val bar = binding.root
    private val context = bar.context
    private val prefs = context.defaultSharedPreferences
    private val parent get() = bar.parent as ViewGroup
    private var menuVisible = false
    private var hidden = false
    private var movement = 0f
    private var wasFollowing = true
    private var running = false
    private var actionTint: Int? = null
    private val pauseFeedback = binding.ivPauseAloud.background
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var initialX = 0f
    private var initialY = 0f
    private val layoutListener = View.OnLayoutChangeListener { view, left, _, right, _, oldLeft, _, oldRight, _ ->
        if (view === parent && right - left != oldRight - oldLeft && bar.isVisible) {
            updateSize(binding.ivPauseAloud.isVisible)
        }
        if (!dragging) position()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(this)
        bar.addOnLayoutChangeListener(layoutListener)
        parent.addOnLayoutChangeListener(layoutListener)
        listOf(bar, binding.ivPauseAloud, binding.llBackToSpeech, binding.llReadFromHere)
            .forEach { it.setOnTouchListener(::onTouch) }
        binding.ivPauseAloud.setOnLongClickListener {
            ReadAloud.stop(context)
            true
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key?.startsWith("readAloudControls") == true) {
            if (key != PreferKey.readAloudControlsX && key != PreferKey.readAloudControlsY) reveal()
            else position()
        }
    }

    fun update(menuVisible: Boolean) {
        this.menuVisible = menuVisible
        val following = ReadAloud.followReadAloudPosition
        val isRun = BaseReadAloudService.isRun
        if (isRun != running || following && !wasFollowing) {
            hidden = false
            movement = 0f
        }
        running = isRun
        wasFollowing = following
        val showPause = following && prefs.getBoolean(PreferKey.readAloudControlsPause, true)
        val shouldShow = ReadAloudBarVisibility.shouldShow(
            isRun, following, menuVisible, showPause,
            prefs.getBoolean(PreferKey.readAloudControlsPosition, true),
        ) && !hidden
        bar.isVisible = shouldShow
        if (!shouldShow) return
        binding.ivPauseAloud.isVisible = showPause
        binding.llBackToSpeech.isVisible = !showPause
        binding.llReadFromHere.isVisible = !showPause
        binding.vBarDivider.isVisible = !showPause
        binding.ivPauseAloud.setImageResource(
            if (BaseReadAloudService.pause) R.drawable.ic_play_24dp else R.drawable.ic_pause_24dp,
        )
        binding.ivPauseAloud.contentDescription = context.getString(
            if (BaseReadAloudService.pause) R.string.resume else R.string.pause,
        )
        val background = context.bottomBackground
        // The light theme's default text color is translucent. Only fade the control surface.
        val foreground = ColorUtils.withAlpha(context.getPrimaryTextColor(ColorUtils.isColorLight(background)), 1f)
        val opacity = prefs.getInt(PreferKey.readAloudControlsOpacity, 90).coerceIn(0, 100) / 100f
        (bar.background.mutate() as GradientDrawable).apply {
            setColor(ColorUtils.withAlpha(background, opacity))
            setStroke(1.dpToPx(), ColorUtils.withAlpha(foreground, if (AppConfig.isEInkMode) 1f else .25f))
        }
        binding.ivPauseAloud.setColorFilter(foreground)
        binding.ivBackToSpeech.setColorFilter(foreground)
        binding.ivReadFromHere.setColorFilter(foreground)
        // At low opacity the reader text can show directly through labels and icons.
        val contrast = if (ColorUtils.isColorLight(foreground)) Color.BLACK else Color.WHITE
        val tint = if (opacity < .65f) ColorUtils.withAlpha(contrast, .85f * (1f - opacity / .65f)) else null
        for (label in listOf(binding.tvBackToSpeech, binding.tvReadFromHere)) {
            label.setTextColor(foreground)
            if (actionTint == tint) continue
            if (tint != null) {
                // Protect only the glyph area, leaving the user's bar opacity intact.
                label.text = SpannableString(label.text.toString()).apply {
                    setSpan(BackgroundColorSpan(tint), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                label.setShadowLayer(1.5f.dpToPx(), 0f, 0f, contrast)
            } else {
                label.text = label.text.toString()
                label.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
        }
        if (actionTint != tint) {
            fun iconBacking() = tint?.let { color ->
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                }
            }
            binding.ivBackToSpeech.background = iconBacking()
            binding.ivReadFromHere.background = iconBacking()
            binding.ivPauseAloud.background = iconBacking()?.let { circle ->
                val feedback = pauseFeedback?.constantState?.newDrawable(context.resources)
                if (feedback == null) circle else LayerDrawable(arrayOf(circle, feedback))
            } ?: pauseFeedback
            actionTint = tint
        }
        binding.vBarDivider.setBackgroundColor(ColorUtils.withAlpha(foreground, .3f))
        updateSize(showPause)
        position()
    }

    private fun updateSize(showPause: Boolean) {
        val width = minOf(readAloudControlWidth(prefs).dpToPx(),
            (parent.width - 32.dpToPx()).coerceAtLeast(85.dpToPx()))
        val scale = width / 288f.dpToPx()
        val height = (width / 6f).roundToInt().coerceAtLeast(1)
        fun scaled(dp: Float) = (dp.dpToPx() * scale).roundToInt()
        bar.updateLayoutParams<FrameLayout.LayoutParams> {
            this.width = if (showPause) height else width
            this.height = height
        }
        (bar.background as GradientDrawable).cornerRadius = height / 2f
        binding.ivPauseAloud.apply {
            minimumWidth = 0
            minimumHeight = 0
            updateLayoutParams { this.width = height; this.height = height }
            val padding = scaled(12f)
            setPadding(padding, padding, padding, padding)
        }
        val compact = scale < .65f
        listOf(binding.llBackToSpeech, binding.llReadFromHere).forEach {
            it.minimumHeight = 0
            it.gravity = android.view.Gravity.CENTER
            it.updateLayoutParams { this.height = height }
            val padding = scaled(if (compact) 2f else 4f)
            it.setPaddingRelative(padding, 0, padding, 0)
        }
        listOf(binding.ivBackToSpeech, binding.ivReadFromHere).forEach {
            it.isVisible = !compact
            it.updateLayoutParams { this.width = scaled(20f); this.height = scaled(20f) }
        }
        binding.vBarDivider.updateLayoutParams {
            this.width = scaled(1f).coerceAtLeast(1)
            this.height = scaled(20f)
        }
        listOf(binding.tvBackToSpeech, binding.tvReadFromHere).forEach { text ->
            text.includeFontPadding = false
            text.updateLayoutParams<LinearLayout.LayoutParams> {
                this.width = LinearLayout.LayoutParams.WRAP_CONTENT
                weight = 0f
                marginStart = if (compact) 0 else scaled(6f)
                this.height = height
            }
            // Fit complete labels inside the scaled background, including larger system fonts.
            val textPixels = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                (if (compact) 22f else 14f) * scale, context.resources.displayMetrics).roundToInt().coerceAtLeast(2)
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(text, 1, textPixels, 1, TypedValue.COMPLEX_UNIT_PX)
        }
    }

    fun onMovement(percentOfPage: Float) {
        if (!BaseReadAloudService.isRun || ReadAloud.followReadAloudPosition || menuVisible || hidden ||
            !prefs.getBoolean(PreferKey.readAloudControlsAutoHide, false) || percentOfPage <= 0f
        ) return
        movement += percentOfPage
        if (movement >= prefs.getInt(PreferKey.readAloudControlsThreshold, 100).coerceIn(10, 500)) {
            hidden = true
            refresh()
        }
    }

    fun reveal(resetPosition: Boolean = false) {
        hidden = false
        movement = 0f
        if (resetPosition) prefs.edit().remove(PreferKey.readAloudControlsX)
            .remove(PreferKey.readAloudControlsY).apply()
        refresh()
    }

    private fun safeBounds(): FloatArray {
        val insets = ViewCompat.getRootWindowInsets(parent)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val left = (insets?.left ?: 0).toFloat()
        val top = (insets?.top ?: 0).toFloat()
        return floatArrayOf(left, top,
            (parent.width - (insets?.right ?: 0) - bar.width).toFloat().coerceAtLeast(left),
            (parent.height - (insets?.bottom ?: 0) - bar.height).toFloat().coerceAtLeast(top))
    }

    private fun position() {
        if (bar.width == 0 || parent.height == 0 || dragging) return
        val (left, top, right, bottom) = safeBounds()
        val dock = prefs.getBoolean(PreferKey.readAloudControlsDock, false)
        // Keep the last manually chosen position when dragging is disabled.
        var x = prefs.getFloat(PreferKey.readAloudControlsX, .5f)
        x = if (x.isFinite()) x.coerceIn(0f, 1f) else .5f
        if (dock) x = if (x < .5f) 0f else 1f
        val y = prefs.getFloat(PreferKey.readAloudControlsY, -1f)
        bar.x = left + (right - left) * x
        bar.y = if (y.isFinite() && y >= 0f) top + (bottom - top) * y.coerceIn(0f, 1f)
            else (bottom - 24.dpToPx()).coerceAtLeast(top)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun onTouch(view: View, event: MotionEvent): Boolean {
        if (!prefs.getBoolean(PreferKey.readAloudControlsDrag, false)) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                initialX = bar.x
                initialY = bar.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                val slop = ViewConfiguration.get(context).scaledTouchSlop
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                    dragging = true
                    MotionEvent.obtain(event).run {
                        action = MotionEvent.ACTION_CANCEL
                        view.onTouchEvent(this)
                        recycle()
                    }
                }
                if (dragging) {
                    parent.requestDisallowInterceptTouchEvent(true)
                    val (left, top, right, bottom) = safeBounds()
                    bar.x = (initialX + dx).coerceIn(left, right)
                    bar.y = (initialY + dy).coerceIn(top, bottom)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    val (left, top, right, bottom) = safeBounds()
                    val x = (bar.x - left) / (right - left).coerceAtLeast(1f)
                    val y = (bar.y - top) / (bottom - top).coerceAtLeast(1f)
                    prefs.edit().putFloat(PreferKey.readAloudControlsX, x)
                        .putFloat(PreferKey.readAloudControlsY, y).apply()
                }
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                position()
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                position()
            }
        }
        // Keep native click/long-click handling; the cancellation above suppresses both when dragged.
        view.onTouchEvent(event)
        return true
    }

    fun save() = Bundle().apply { putBoolean("hidden", hidden); putFloat("movement", movement) }
    fun restore(state: Bundle?) {
        hidden = state?.getBoolean("hidden") ?: false
        movement = state?.getFloat("movement") ?: 0f
        running = BaseReadAloudService.isRun
        wasFollowing = ReadAloud.followReadAloudPosition
    }
    fun dispose() {
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        bar.removeOnLayoutChangeListener(layoutListener)
        parent.removeOnLayoutChangeListener(layoutListener)
    }
}

internal fun readAloudControlWidth(prefs: SharedPreferences): Int =
    prefs.getInt(PreferKey.readAloudControlsWidth,
        prefs.getInt(PreferKey.readAloudControlsSize, 48).coerceIn(48, 72) * 6).coerceIn(85, 432)
