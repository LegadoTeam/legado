package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import io.legado.app.R
import io.legado.app.databinding.DialogQualitySheetBinding

/**
 * 质感视效新 UI 的底部弹窗外壳：28dp 顶部圆角、封面取色 surfaceContainer 背景、
 * 拖拽手柄与居中标题，交互与视觉对齐 MD3 ModalBottomSheet。
 */
abstract class QualitySheetDialog(
    context: Context,
    protected val palette: QualityColors,
) : BottomSheetDialog(context, R.style.ThemeOverlay_Legado_QualitySheet) {

    protected val density: Float = context.resources.displayMetrics.density
    private val baseBinding = DialogQualitySheetBinding.inflate(LayoutInflater.from(context))

    protected fun dp(value: Float): Int = (value * density + 0.5f).toInt()

    protected fun setSheetContent(title: CharSequence, content: View) {
        baseBinding.sheetTitle.text = title
        baseBinding.sheetTitle.setTextColor(palette.onSurface)
        baseBinding.sheetTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        baseBinding.sheetHandle.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(applyAlpha(palette.onSurfaceVariant, 0.4f))
            cornerRadius = 2f * density
        }
        baseBinding.sheetContent.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val root = baseBinding.root
        // 导航栏沉浸：底部内边距补上系统导航栏高度，背景随弹窗延伸到导航栏后方。
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            view.setPadding(
                0,
                0,
                0,
                insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom,
            )
            insets
        }
        setContentView(root)
        applySheetSurface()
        window?.setDimAmount(0.32f)
        behavior.skipCollapsed = true
        behavior.isHideable = true
        behavior.isDraggable = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    override fun onStart() {
        super.onStart()
        applySystemBarIcons()
    }

    /**
     * BottomSheetBehavior 首次布局时会把自带的 MaterialShapeDrawable 设为底部容器背景，
     * 这里在首帧布局完成后再替换成当前封面取色的 28dp 顶部圆角背景，确保不被覆盖。
     */
    private fun applySheetSurface() {
        val bottomSheet = findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?: return
        val shape = ShapeAppearanceModel.builder()
            .setTopLeftCornerSize(28f * density)
            .setTopRightCornerSize(28f * density)
            .setBottomLeftCornerSize(0f)
            .setBottomRightCornerSize(0f)
            .build()
        val background = MaterialShapeDrawable(shape).apply {
            setFillColor(ColorStateList.valueOf(palette.surfaceContainer))
            setElevation(0f)
        }
        bottomSheet.background = background
        bottomSheet.viewTreeObserver.addOnGlobalLayoutListener(
            object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    bottomSheet.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    if (bottomSheet.background !== background) {
                        bottomSheet.background = background
                    }
                }
            },
        )
    }

    private fun applySystemBarIcons() {
        val window = window ?: return
        val lightSurface = ColorUtils.calculateLuminance(palette.surfaceContainer) > 0.5
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightSurface
        controller.isAppearanceLightNavigationBars = lightSurface
    }
}
