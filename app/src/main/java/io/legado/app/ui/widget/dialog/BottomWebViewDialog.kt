package io.legado.app.ui.widget.dialog

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.DialogInterface
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.annotation.Keep
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.BaseSource
import io.legado.app.databinding.DialogWebViewBinding
import io.legado.app.help.WebCacheManager
import io.legado.app.help.config.AppConfig
import io.legado.app.help.glide.ImageLoader
import io.legado.app.help.webView.PooledWebView
import io.legado.app.help.webView.WebJsExtensions
import io.legado.app.help.webView.WebJsExtensions.Companion.JS_INJECTION
import io.legado.app.help.webView.WebJsExtensions.Companion.basicJs
import io.legado.app.help.webView.WebJsExtensions.Companion.nameBasic
import io.legado.app.help.webView.WebJsExtensions.Companion.nameCache
import io.legado.app.help.webView.WebJsExtensions.Companion.nameJava
import io.legado.app.help.webView.WebJsExtensions.Companion.nameSource
import io.legado.app.help.webView.WebViewPool
import io.legado.app.help.webView.shouldInjectPreloadJs
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.ui.association.OnLineImportActivity
import io.legado.app.utils.invisible
import io.legado.app.utils.keepScreenOn
import io.legado.app.utils.longSnackbar
import io.legado.app.utils.openUrl
import io.legado.app.utils.runOnUI
import io.legado.app.utils.setLayout
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import kotlinx.coroutines.launch
import androidx.core.view.size
import io.legado.app.constant.AppConst.imagePathKey
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.help.webView.WebJsExtensions.Companion.JS_URL
import io.legado.app.help.webView.WebJsExtensions.Companion.nameUrl
import io.legado.app.help.webView.WebViewPool.BLANK_HTML
import io.legado.app.help.webView.WebViewPool.DATA_HTML
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.lib.dialogs.selector
import io.legado.app.model.Download
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.utils.ACache
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.get
import io.legado.app.utils.writeBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.URLDecoder
import java.util.ArrayDeque
import java.util.Date
import java.util.concurrent.TimeUnit
import androidx.core.graphics.createBitmap
import splitties.init.appCtx

internal data class BottomSheetHeightConfig(
    val dialogHeight: Int?,
    val heightPercentage: Float?,
    val expandedHeight: Int?,
    val expandedHeightPercentage: Float?,
)

internal fun mergeBottomSheetHeightConfig(
    previous: BottomSheetHeightConfig?,
    dialogHeight: Int?,
    heightPercentage: Float?,
    expandedHeight: Int?,
    expandedHeightPercentage: Float?,
): BottomSheetHeightConfig {
    val collapsedUpdated = dialogHeight != null || heightPercentage != null
    val expandedUpdated = expandedHeight != null || expandedHeightPercentage != null
    return BottomSheetHeightConfig(
        dialogHeight = if (collapsedUpdated) dialogHeight else previous?.dialogHeight,
        heightPercentage = if (collapsedUpdated) {
            heightPercentage
        } else {
            previous?.heightPercentage
        },
        expandedHeight = if (expandedUpdated) expandedHeight else previous?.expandedHeight,
        expandedHeightPercentage = if (expandedUpdated) {
            expandedHeightPercentage
        } else {
            previous?.expandedHeightPercentage
        },
    )
}

internal data class BottomSheetHeightSpec(
    val layoutHeight: Int?,
    val fixedHeight: Int?,
    val collapsedHeight: Int? = fixedHeight,
    val expandedHeight: Int? = null,
) {
    val constrainedHeight: Int?
        get() = expandedHeight ?: fixedHeight
}

private fun resolvePositiveHeight(
    screenHeight: Int,
    pixelHeight: Int?,
    percentage: Float?,
): Int? {
    val percentageHeight = percentage
        ?.takeIf { screenHeight > 0 && it > 0f && it <= 1f }
        ?.let { (screenHeight * it).toInt().coerceAtLeast(1) }
    return percentageHeight ?: pixelHeight?.takeIf { it > 0 }
}

internal fun resolveBottomSheetHeightSpec(
    screenHeight: Int,
    dialogHeight: Int?,
    heightPercentage: Float?,
    first: Boolean,
    expandedHeight: Int? = null,
    expandedHeightPercentage: Float? = null,
): BottomSheetHeightSpec {
    val percentageHeight = resolvePositiveHeight(screenHeight, null, heightPercentage)
    val validDialogHeight = dialogHeight?.takeIf {
        it > 0 || it == ViewGroup.LayoutParams.MATCH_PARENT ||
                it == ViewGroup.LayoutParams.WRAP_CONTENT
    }
    val configuredHeight = percentageHeight ?: validDialogHeight
    val collapsedHeight = percentageHeight ?: validDialogHeight?.takeIf { it > 0 }
    val resolvedExpandedHeight = resolvePositiveHeight(
        screenHeight,
        expandedHeight,
        expandedHeightPercentage,
    )?.takeIf { collapsedHeight != null && it > collapsedHeight }
    if (collapsedHeight != null && resolvedExpandedHeight != null) {
        return BottomSheetHeightSpec(
            layoutHeight = resolvedExpandedHeight,
            fixedHeight = null,
            collapsedHeight = collapsedHeight,
            expandedHeight = resolvedExpandedHeight,
        )
    }
    return BottomSheetHeightSpec(
        layoutHeight = configuredHeight
            ?: if (first) ViewGroup.LayoutParams.MATCH_PARENT else null,
        fixedHeight = collapsedHeight,
    )
}

internal data class BottomSheetBehaviorSpec(
    val state: Int?,
    val peekHeight: Int?,
    val skipCollapsed: Boolean?,
    val fitToContents: Boolean?,
    val draggableOnNestedScroll: Boolean?,
    val maxHeight: Int?,
)

internal fun resolveBottomSheetBehaviorSpec(
    fixedHeight: Int?,
    resetHeightModeDefaults: Boolean,
    state: Int?,
    peekHeight: Int?,
    skipCollapsed: Boolean?,
    fitToContents: Boolean?,
    draggableOnNestedScroll: Boolean?,
    maxHeight: Int?,
    collapsedHeight: Int? = fixedHeight,
    expandedHeight: Int? = null,
): BottomSheetBehaviorSpec {
    return when {
        collapsedHeight != null && expandedHeight != null -> BottomSheetBehaviorSpec(
            state = state ?: BottomSheetBehavior.STATE_COLLAPSED,
            peekHeight = peekHeight ?: collapsedHeight,
            skipCollapsed = skipCollapsed ?: false,
            fitToContents = fitToContents ?: true,
            draggableOnNestedScroll = draggableOnNestedScroll ?: true,
            maxHeight = maxHeight ?: expandedHeight,
        )

        fixedHeight != null -> BottomSheetBehaviorSpec(
            state = state ?: BottomSheetBehavior.STATE_EXPANDED,
            peekHeight = peekHeight ?: fixedHeight,
            skipCollapsed = skipCollapsed ?: true,
            fitToContents = fitToContents ?: true,
            draggableOnNestedScroll = draggableOnNestedScroll ?: false,
            maxHeight = maxHeight ?: fixedHeight,
        )

        resetHeightModeDefaults -> BottomSheetBehaviorSpec(
            state = state,
            peekHeight = peekHeight ?: BottomSheetBehavior.PEEK_HEIGHT_AUTO,
            skipCollapsed = skipCollapsed ?: false,
            fitToContents = fitToContents ?: true,
            draggableOnNestedScroll = draggableOnNestedScroll ?: true,
            maxHeight = maxHeight ?: -1,
        )

        else -> BottomSheetBehaviorSpec(
            state = state,
            peekHeight = peekHeight,
            skipCollapsed = skipCollapsed,
            fitToContents = fitToContents,
            draggableOnNestedScroll = draggableOnNestedScroll,
            maxHeight = maxHeight,
        )
    }
}

internal data class BrowserDialogRequest(
    val sourceKey: String?,
    val bookType: Int,
    val url: String?,
    val html: String?,
    val preloadJs: String?,
    val config: String?,
)

class BottomWebViewDialog() : BottomSheetDialogFragment(R.layout.dialog_web_view), WebJsExtensions.Callback {

    internal class HeifLoadTiming : RequestListener<Bitmap> {
        val interceptedAtNanos = SystemClock.elapsedRealtimeNanos()
        var bitmapRequestedAtNanos: Long? = null
        var bitmapReadyAtNanos: Long? = null
        var pngStartedAtNanos: Long? = null
        var pngEncodedAtNanos: Long? = null
        var responseReadyAtNanos = 0L
        var pngBytes: Int? = null
        @Volatile var glideDataSource: DataSource? = null
            private set

        override fun onLoadFailed(
            e: GlideException?, model: Any?, target: Target<Bitmap?>, isFirstResource: Boolean,
        ) = false

        override fun onResourceReady(
            resource: Bitmap, model: Any, target: Target<Bitmap?>?,
            dataSource: DataSource, isFirstResource: Boolean,
        ): Boolean {
            glideDataSource = dataSource
            return false
        }
    }

    // Capture this observer when the client is created. Ordinary dialogs install no observer.
    internal var heifLoadObserver: ((HeifLoadTiming) -> Unit)? = null

    private data class SheetSizeSnapshot(
        val layoutHeight: Int,
        val state: Int?,
        val peekHeight: Int?,
        val maxHeight: Int?,
    )

    constructor(
        sourceKey: String,
        bookType: Int,
        url: String,
        html: String? = null,
        preloadJs: String? = null,
        config: String? = null
    ) : this() {
        arguments = Bundle().apply {
            putString("sourceKey", sourceKey)
            putInt("bookType", bookType)
            putString("url", url)
            putString("html", html)
            putString("preloadJs", preloadJs)
            putString("config", config)
        }
    }

    private val binding by viewBinding(DialogWebViewBinding::bind)
    private val bottomSheet: View?
        get() = dialog?.findViewById(com.google.android.material.R.id.design_bottom_sheet)
    private val behavior: BottomSheetBehavior<View>?
        get() = bottomSheet?.let { sheet -> BottomSheetBehavior.from(sheet) }
    private val displayMetrics by lazy { resources.displayMetrics }
    private val selectImageDir = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            ACache.get().put(imagePathKey, uri.toString())
            saveImage(it.value, uri)
        }
    }
    private var pooledWebView: PooledWebView? = null
    private val currentWebView: WebView
        get() = checkNotNull(pooledWebView).realWebView
    private var source: BaseSource? = null
    private var preloadJs: String? = null
    private var isFullScreen = false
    private var customWebViewCallback: WebChromeClient.CustomViewCallback? = null
    private var originOrientation: Int? = null
    private var needClearHistory = true
    private var constrainedSheetHeight: Int? = null
    private var configuredExpandedOffset: Int? = null
    private var configuredHalfExpandedRatio: Float? = null
    private var lastAppliedExpandedOffset: Int? = null
    private val sheetLayoutListener = View.OnLayoutChangeListener { sheet, _, _, _, _, _, _, _, _ ->
        updateExpandedOffset(sheet)
    }
    private var configuredHeight: BottomSheetHeightConfig? = null
    private var peekHeightTracksHeightMode = false
    private var maxHeightTracksHeightMode = false
    private var sheetSizeBeforeFullScreen: SheetSizeSnapshot? = null
    private val pendingFullScreenConfigs = ArrayDeque<Config>()
    private var dismissed = false
    internal var customButtonKey: String?
        get() = arguments?.getString("customButtonKey")
        set(value) { requireArguments().putString("customButtonKey", value) }

    internal fun handlesCustomButton(key: String): Boolean =
        !dismissed && !isRemoving && customButtonKey == key

    private val browserRequest: BrowserDialogRequest?
        get() = arguments?.let {
            BrowserDialogRequest(
                it.getString("sourceKey"),
                it.getInt("bookType", 0),
                it.getString("url"),
                it.getString("html"),
                it.getString("preloadJs"),
                it.getString("config"),
            )
        }

    override fun getTheme(): Int = R.style.ThemeOverlay_Legado_BottomWebViewDialog

    @Suppress("DEPRECATION")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = object : BottomSheetDialog(requireContext(), theme) {
            private var backCallback: OnBackPressedCallback? = null

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                // Material registers its predictive-back orchestrator during attachment. Register
                // after it so system gestures and keys use the browser's fullscreen/history logic,
                // while forwarding the sheet preview animation to BottomSheetBehavior when this
                // sheet is the back target.
                val callback = object : OnBackPressedCallback(true) {
                    private var previewingSheetDismiss = false

                    override fun handleOnBackStarted(backEvent: BackEventCompat) {
                        previewingSheetDismiss = shouldDismissSheetOnBack()
                        if (previewingSheetDismiss) {
                            behavior?.startBackProgress(backEvent)
                        }
                    }

                    override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                        if (previewingSheetDismiss) {
                            behavior?.updateBackProgress(backEvent)
                        }
                    }

                    override fun handleOnBackCancelled() {
                        if (previewingSheetDismiss) {
                            behavior?.cancelBackProgress()
                        }
                        previewingSheetDismiss = false
                    }

                    override fun handleOnBackPressed() {
                        if (previewingSheetDismiss) {
                            previewingSheetDismiss = false
                            val sheetBehavior = behavior
                            // A page can enter fullscreen, navigate or change the sheet config
                            // while the gesture is in progress. Commit only the current target.
                            if (sheetBehavior != null && shouldDismissSheetOnBack()) {
                                sheetBehavior.handleBackInvoked()
                                return
                            }
                            sheetBehavior?.cancelBackProgress()
                        }
                        if (pooledWebView != null) navigateBack()
                    }
                }
                onBackPressedDispatcher.addCallback(callback)
                backCallback = callback
            }

            override fun onDetachedFromWindow() {
                backCallback?.remove()
                backCallback = null
                super.onDetachedFromWindow()
            }
        }
        dialog.window?.let { window ->
            window.decorView.systemUiVisibility = activity?.window?.decorView?.systemUiVisibility ?: 0
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        }
        return dialog
    }

    override fun onStart() {
        dismissed = false
        super.onStart()
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        bottomSheet?.addOnLayoutChangeListener(sheetLayoutListener)
    }

    override fun show(manager: FragmentManager, tag: String?) {
        runOnUI {
            kotlin.runCatching {
                if (manager.isDestroyed || manager.isStateSaved || isAdded) return@runCatching
                val request = browserRequest
                if (request != null && manager.fragments.any {
                    it is BottomWebViewDialog && !it.dismissed && !it.isRemoving &&
                            (it.browserRequest == request ||
                                customButtonKey?.let(it::handlesCustomButton) == true)
                }) return@runCatching
                // Register synchronously so another queued script cannot add the same request.
                dismissed = false
                super.showNow(manager, tag)
            }.onFailure {
                AppLog.put("显示对话框失败 tag:$tag", it)
            }
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        // DialogFragment removes the fragment asynchronously after dismissing its window.
        dismissed = true
        super.onDismiss(dialog)
    }

    private fun setConfig(config: Config, first: Boolean = false) {
        if (!isAdded || context == null) {
            return
        }
        val hasHeightUpdate = config.dialogHeight != null || config.heightPercentage != null ||
                config.expandedHeight != null || config.expandedHeightPercentage != null
        val heightConfig = if (hasHeightUpdate) {
            mergeBottomSheetHeightConfig(
                previous = configuredHeight,
                dialogHeight = config.dialogHeight,
                heightPercentage = config.heightPercentage,
                expandedHeight = config.expandedHeight,
                expandedHeightPercentage = config.expandedHeightPercentage,
            )
        } else {
            BottomSheetHeightConfig(null, null, null, null)
        }
        val heightSpec = resolveBottomSheetHeightSpec(
            displayMetrics.heightPixels,
            heightConfig.dialogHeight,
            heightConfig.heightPercentage,
            first,
            heightConfig.expandedHeight,
            heightConfig.expandedHeightPercentage,
        )
        val resetHeightModeDefaults = constrainedSheetHeight != null &&
                heightSpec.layoutHeight != null && heightSpec.constrainedHeight == null
        if (heightSpec.layoutHeight != null) {
            constrainedSheetHeight = heightSpec.constrainedHeight
            configuredHeight = heightSpec.constrainedHeight?.let {
                heightConfig
            }
            peekHeightTracksHeightMode = heightSpec.constrainedHeight != null &&
                    config.peekHeight == null
            maxHeightTracksHeightMode = heightSpec.constrainedHeight != null &&
                    config.maxHeight == null
        } else if (constrainedSheetHeight != null) {
            if (config.peekHeight != null) {
                peekHeightTracksHeightMode = false
            }
            if (config.maxHeight != null) {
                maxHeightTracksHeightMode = false
            }
        }
        val behaviorSpec = resolveBottomSheetBehaviorSpec(
            fixedHeight = heightSpec.fixedHeight,
            resetHeightModeDefaults = resetHeightModeDefaults,
            state = config.state,
            peekHeight = config.peekHeight,
            skipCollapsed = config.skipCollapsed,
            fitToContents = config.setFitToContents,
            draggableOnNestedScroll = config.isDraggableOnNestedScroll,
            maxHeight = config.maxHeight,
            collapsedHeight = heightSpec.collapsedHeight,
            expandedHeight = heightSpec.expandedHeight,
        )
        behavior?.let { behavior ->
            behaviorSpec.peekHeight?.let { behavior.peekHeight = it }
            config.isHideable?.let { behavior.isHideable = it }
            behaviorSpec.skipCollapsed?.let { behavior.skipCollapsed = it }
            config.setHalfExpandedRatio?.let {
                behavior.setHalfExpandedRatio(it)
                configuredHalfExpandedRatio = it
            }
            config.setExpandedOffset?.let {
                behavior.setExpandedOffset(it)
                configuredExpandedOffset = it
            }
            behaviorSpec.fitToContents?.let { behavior.setFitToContents(it) }
            config.isDraggable?.let { behavior.isDraggable = it }
            behaviorSpec.draggableOnNestedScroll?.let {
                behavior.isDraggableOnNestedScroll = it
            }
            config.significantVelocityThreshold?.let { behavior.significantVelocityThreshold = it }
            config.hideFriction?.let { behavior.hideFriction = it }
            config.maxWidth?.let { behavior.maxWidth = it }
            behaviorSpec.maxHeight?.let { behavior.maxHeight = it }
            config.isGestureInsetBottomIgnored?.let { behavior.isGestureInsetBottomIgnored = it }
            config.setUpdateImportantForAccessibilityOnSiblings?.let {
                behavior.setUpdateImportantForAccessibilityOnSiblings(it)
            }
        }

        config.expandedCornersRadius?.let {
            val radius = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, it, displayMetrics
            )
            bottomSheet?.let { sheet ->
                if (radius > 0) {
                    sheet.backgroundTintList = null
                    val shapeDrawable =
                        android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = 0f
                            cornerRadii = floatArrayOf(
                                radius, radius,
                                radius, radius,
                                0f, 0f,
                                0f, 0f
                            )
                        }
                    sheet.background = shapeDrawable
                    sheet.clipToOutline = true
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                        currentWebView.outlineProvider =
                            object : android.view.ViewOutlineProvider() {
                                override fun getOutline(
                                    view: View,
                                    outline: android.graphics.Outline
                                ) {
                                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                                }
                            }
                        currentWebView.clipToOutline = true
                        binding.customWebView.outlineProvider =
                            object : android.view.ViewOutlineProvider() {
                                override fun getOutline(
                                    view: View,
                                    outline: android.graphics.Outline
                                ) {
                                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                                }
                            }
                        binding.customWebView.clipToOutline = true
                    }
                } else { //取消圆角
                    sheet.backgroundTintList = null
                    sheet.background = null
                    sheet.clipToOutline = false
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                        currentWebView.outlineProvider = null
                        currentWebView.clipToOutline = false
                        binding.customWebView.outlineProvider = null
                        binding.customWebView.clipToOutline = false
                    }
                }
            }
        }

        dialog?.let { dialog ->
            config.backgroundDimAmount?.let { amount ->
                dialog.window?.setDimAmount(amount)
            }
            config.shouldDimBackground?.let { shouldDim ->
                if (!shouldDim) {
                    dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                }
            }
            config.dismissOnTouchOutside?.let { touchOutside ->
                dialog.setCanceledOnTouchOutside(touchOutside)
            }
            config.hardwareAccelerated?.let { hwAccel ->
                if (hwAccel) {
                    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
                }
            }
        }

        currentWebView.let { webView ->
            config.webViewInitialScale?.let { scale ->
                webView.settings.apply {
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    textZoom = scale
                }
            }
            config.webViewCacheMode?.let { cacheMode ->
                webView.settings.cacheMode = cacheMode
            }
            config.isNestedScrollingEnabled?.let { enabled ->
                // WebView does not implement nested scrolling; advertising it makes Material's
                // bottom sheet reserve the gesture for a scrolling child that cannot consume it.
                webView.isNestedScrollingEnabled = false
            }
        }

        bottomSheet?.let { sheet ->
            val params = sheet.layoutParams
            var hasChanged = false
            config.widthPercentage?.let { percentage ->
                if (percentage in 0.0..1.0) {
                    val width = (displayMetrics.widthPixels * percentage).toInt()
                    params.width = width
                    hasChanged = true
                }
            }

            val dialogHeight = heightSpec.layoutHeight
            dialogHeight?.let { height ->
                params.height = height
                hasChanged = true
            }
            if (hasChanged) {
                sheet.layoutParams = params
            }
        }

        config.responsiveBreakpoint?.let { breakpoint ->
            val screenWidth = displayMetrics.widthPixels
            if (screenWidth < breakpoint) {
                // 移动端布局（小屏幕）设置
                if (constrainedSheetHeight == null) {
                    behavior?.peekHeight = config.peekHeight ?: 300
                }
                config.widthPercentage?.let { percentage ->
                    if (percentage > 0.8f) {
                        // 小屏幕上最大宽度限制
                        val maxWidth = (screenWidth * 0.9).toInt()
                        behavior?.maxWidth = maxWidth
                    }
                }
            } else {
                // 平板/大屏幕布局设置
                if (constrainedSheetHeight == null) {
                    behavior?.peekHeight = config.peekHeight ?: 400
                }
                config.widthPercentage?.let { percentage ->
                    if (percentage < 0.6f) {
                        // 大屏幕上居中显示
                        bottomSheet?.layoutParams?.width =
                            (screenWidth * percentage).toInt()
                        (bottomSheet?.layoutParams as? FrameLayout.LayoutParams)?.gravity =
                            Gravity.CENTER_HORIZONTAL
                    }
                }
            }
        }

        bottomSheet?.let { sheet ->
            updateExpandedOffset(sheet)
            if (first || hasHeightUpdate || config.setFitToContents != null ||
                config.setExpandedOffset != null || config.maxHeight != null) {
                sheet.requestLayout()
            }
        }
        behaviorSpec.state?.let { behavior?.state = it }

        val scrollNoDraggable = config.scrollNoDraggable ?: if (first) true else null
        scrollNoDraggable?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (it) {
                    currentWebView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                        behavior?.isDraggable = scrollY == 0
                    }
                } else {
                    currentWebView.setOnScrollChangeListener(null)
                }
            }
        }

        val longClickSaveImg = config.longClickSaveImg ?: if (first) true else null
        longClickSaveImg?.let {
            if (it) {
                setLongClickSaveImg()
            } else {
                currentWebView.setOnLongClickListener(null)
            }
        }
    }

    private fun updateExpandedOffset(sheet: View) {
        val behavior = BottomSheetBehavior.from(sheet)
        val parent = sheet.parent as? View ?: return
        val automaticOffset = !isFullScreen && configuredExpandedOffset == null &&
                constrainedSheetHeight != null && !behavior.isFitToContents
        val offset = when {
            isFullScreen -> 0
            configuredExpandedOffset != null -> checkNotNull(configuredExpandedOffset)
            automaticOffset -> (parent.height - sheet.height).coerceAtLeast(0)
            else -> 0
        }
        // During layout Material applies this offset after the sheet has been measured.
        if (lastAppliedExpandedOffset != offset) {
            lastAppliedExpandedOffset = offset
            behavior.setExpandedOffset(offset)
            if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
                sheet.post { sheet.requestLayout() }
            }
        }
        val requestedRatio = configuredHalfExpandedRatio ?: behavior.halfExpandedRatio.also {
            configuredHalfExpandedRatio = it
        }
        val ratio = if (automaticOffset && parent.height > 0) {
            // Half expansion must not exceed the measured fully expanded height.
            minOf(requestedRatio, (sheet.height - 1).coerceAtLeast(0).toFloat() / parent.height)
                .coerceAtLeast(Float.MIN_VALUE)
        } else {
            requestedRatio
        }
        behavior.setHalfExpandedRatio(ratio)
    }

    private fun reapplyConfiguredHeight() {
        val config = configuredHeight ?: return
        val heightSpec = resolveBottomSheetHeightSpec(
            displayMetrics.heightPixels,
            dialogHeight = config.dialogHeight,
            heightPercentage = config.heightPercentage,
            first = false,
            expandedHeight = config.expandedHeight,
            expandedHeightPercentage = config.expandedHeightPercentage,
        )
        val height = heightSpec.constrainedHeight ?: return
        constrainedSheetHeight = height
        bottomSheet?.let { sheet ->
            val params = sheet.layoutParams
            params.height = heightSpec.layoutHeight ?: height
            sheet.layoutParams = params
        }
        behavior?.let { behavior ->
            if (peekHeightTracksHeightMode) {
                behavior.peekHeight = heightSpec.collapsedHeight ?: height
            }
            if (maxHeightTracksHeightMode) {
                behavior.maxHeight = height
            }
        }
    }

    private fun expandSheetForFullScreen() {
        if (constrainedSheetHeight != null && sheetSizeBeforeFullScreen == null) {
            bottomSheet?.let { sheet ->
                sheetSizeBeforeFullScreen = SheetSizeSnapshot(
                    layoutHeight = sheet.layoutParams.height,
                    state = behavior?.state,
                    peekHeight = behavior?.peekHeight,
                    maxHeight = behavior?.maxHeight,
                )
                val params = sheet.layoutParams
                params.height = ViewGroup.LayoutParams.MATCH_PARENT
                sheet.layoutParams = params
                behavior?.maxHeight = -1
            }
        }
        bottomSheet?.let { sheet ->
            updateExpandedOffset(sheet)
            sheet.requestLayout()
        }
        behavior?.state = BottomSheetBehavior.STATE_EXPANDED
    }

    private fun restoreSheetAfterFullScreen() {
        val snapshot = sheetSizeBeforeFullScreen
        if (snapshot != null) {
            bottomSheet?.let { sheet ->
                val params = sheet.layoutParams
                params.height = snapshot.layoutHeight
                sheet.layoutParams = params
            }
            behavior?.let { behavior ->
                snapshot.maxHeight?.let { behavior.maxHeight = it }
                snapshot.peekHeight?.let { behavior.peekHeight = it }
            }
        }
        sheetSizeBeforeFullScreen = null
        reapplyConfiguredHeight()
        bottomSheet?.let { sheet ->
            updateExpandedOffset(sheet)
            sheet.requestLayout()
        }
        snapshot?.state?.let { behavior?.state = it }
        while (pendingFullScreenConfigs.isNotEmpty()) {
            setConfig(pendingFullScreenConfigs.removeFirst())
        }
    }

    private fun setLongClickSaveImg() {
        currentWebView.setOnLongClickListener {
            val hitTestResult = currentWebView.hitTestResult
            if (hitTestResult.type == WebView.HitTestResult.IMAGE_TYPE ||
                hitTestResult.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                hitTestResult.extra?.let { webPic ->
                    requireContext().selector(
                        arrayListOf(
                            SelectItem(getString(R.string.action_save), "save"),
                            SelectItem(getString(R.string.select_folder), "selectFolder")
                        )
                    ) { _, charSequence, _ ->
                        when (charSequence.value) {
                            "save" -> saveImage(webPic)
                            "selectFolder" -> selectSaveFolder(null)
                        }
                    }
                    return@setOnLongClickListener true
                }
            }
            return@setOnLongClickListener false
        }
        currentWebView.setDownloadListener { url, _, contentDisposition, _, _ ->
            var fileName = URLUtil.guessFileName(url, contentDisposition, null)
            fileName = URLDecoder.decode(fileName, "UTF-8")
            currentWebView.longSnackbar(fileName, getString(R.string.action_download)) {
                Download.start(requireContext(), url, fileName)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pooledWebView = WebViewPool.acquire(requireContext())
        needClearHistory = true
        view.setBackgroundColor(0)
        binding.webViewContainer.addView(currentWebView)
        val args = arguments
        if (args == null) {
            dismiss()
            return
        }
        val sourceKey = args.getString("sourceKey") ?: return
        val url = args.getString("url") ?: return
        viewLifecycleOwner.lifecycleScope.launch(IO) {
            kotlin.runCatching {
                args.getString("config")?.let { json ->
                    try {
                        GSON.fromJsonObject<Config>(json).getOrThrow().let { config ->
                            withContext(Dispatchers.Main) {
                                setConfig(config, true)
                            }
                        }
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.put("config err", e)
                        null
                    }
                } ?: run {
                    withContext(Dispatchers.Main) {
                        bottomSheet?.let { sheet ->
                            val layoutParams = sheet.layoutParams
                            layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
                            sheet.layoutParams = layoutParams
                        }
                        setLongClickSaveImg()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            currentWebView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                                behavior?.isDraggable = scrollY == 0
                            }
                        }
                    }
                }
                appDb.bookSourceDao.getBookSource(sourceKey).let {
                    if (it == null) {
                        withContext(Dispatchers.Main) {
                            activity?.toastOnUi("no find bookSource")
                            dismiss()
                        }
                        return@launch
                    }
                    source = it
                }
                val analyzeUrl =
                    AnalyzeUrl(url, source = source, coroutineContext = coroutineContext)
                val html = args.getString("html") ?: analyzeUrl.getStrResponseAwait().body
                if (html.isNullOrEmpty()) {
                    throw NoStackTraceException("html is NullOrEmpty")
                }
                preloadJs = args.getString("preloadJs")
                val spliceHtml = if (preloadJs.isNullOrEmpty()) {
                    html
                } else {
                    val headIndex = html.indexOf("<head", ignoreCase = true)
                    if (headIndex >= 0) {
                        val closingHeadIndex = html.indexOf('>', startIndex = headIndex)
                        if (closingHeadIndex >= 0) {
                            val insertPos = closingHeadIndex + 1
                            StringBuilder(html).insert(insertPos, JS_URL).toString()
                        } else {
                            JS_URL + html
                        }
                    } else {
                        JS_URL + html
                    }
                }
                val bookType = args.getInt("bookType", 0)
                withContext(Dispatchers.Main) {
                    currentWebView.onResume() //缓存库拿的需要激活
                    initWebView(analyzeUrl.url, spliceHtml, analyzeUrl.headerMap, bookType)
                    currentWebView.clearHistory()
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                withContext(Dispatchers.Main) {
                    currentWebView.onResume()
                    currentWebView.loadDataWithBaseURL(
                        url,
                        error.stackTraceToString(),
                        "text/html",
                        "utf-8",
                        url
                    )
                    currentWebView.clearHistory()
                }
            }
        }
    }

    /**
     * Number of WebView history steps to consume on back, or null when the sheet itself
     * should close (no fullscreen view and no usable web history).
     */
    private fun backNavigationSteps(): Int? {
        if (!currentWebView.canGoBack()) return null
        val list = currentWebView.copyBackForwardList()
        val size = list.size
        if (size == 1) return null
        val currentIndex = list.currentIndex
        val currentItem = list.currentItem
        val currentUrl = currentItem?.originalUrl ?: BLANK_HTML
        val currentTitle = currentItem?.title
        var steps = 1
        for (i in currentIndex - 1 downTo 0) {
            val item = list.getItemAtIndex(i)
            val itemUrl = item.originalUrl
            if (itemUrl == BLANK_HTML) return null
            if (itemUrl != currentUrl || currentTitle != item.title) break
            if (currentUrl == DATA_HTML) break
            steps++
        }
        return steps.takeIf { it < size }
    }

    // Material only collapses a non-hideable sheet. Back must still close its browser.
    private fun shouldDismissSheetOnBack(): Boolean =
        pooledWebView != null && behavior?.isHideable == true &&
            binding.customWebView.size == 0 && backNavigationSteps() == null

    private fun navigateBack() {
        if (binding.customWebView.size > 0) { //网页全屏
            customWebViewCallback?.onCustomViewHidden()
            return
        }
        val steps = backNavigationSteps()
        if (steps != null) {
            currentWebView.goBackOrForward(-steps)
            return
        }
        dismiss()
    }

    private fun initWebView(
        url: String,
        html: String,
        headerMap: HashMap<String, String>,
        bookType: Int
    ) {
        currentWebView.webChromeClient = CustomWebChromeClient()
        currentWebView.addJavascriptInterface(JSInterface(this), nameBasic)
        currentWebView.webViewClient = CustomWebViewClient()
        currentWebView.settings.userAgentString = headerMap.get(AppConst.UA_NAME, true)
        source?.let { source ->
            (activity as? AppCompatActivity)?.let { currentActivity ->
                val webJsExtensions =
                    WebJsExtensions(source, currentActivity, currentWebView, bookType, callback = this)
                currentWebView.addJavascriptInterface(webJsExtensions, nameJava)
            }
            currentWebView.addJavascriptInterface(source, nameSource)
            currentWebView.addJavascriptInterface(WebCacheManager, nameCache)
        }
        currentWebView.loadDataWithBaseURL(url, html, "text/html", "utf-8", url)
    }

    private fun saveImage(webPic: String) {
        val path = ACache.get().getAsString(imagePathKey)
        if (path.isNullOrEmpty()) {
            selectSaveFolder(webPic)
        } else {
            saveImage(webPic, path.toUri())
        }
    }

    private fun selectSaveFolder(webPic: String?) {
        val default = arrayListOf<SelectItem<Int>>()
        val path = ACache.get().getAsString(imagePathKey)
        if (!path.isNullOrEmpty()) {
            default.add(SelectItem(path, -1))
        }
        selectImageDir.launch {
            otherActions = default
            value = webPic
        }
    }

    private fun saveImage(webPic: String?, uri: Uri) {
        webPic ?: return
        Coroutine.async(lifecycleScope) {
            val fileName = "${AppConst.fileNameFormat.format(Date(System.currentTimeMillis()))}.jpg"
            val byteArray = webData2bitmap(webPic) ?: throw NoStackTraceException("NULL")
            uri.writeBytes(requireContext(), fileName, byteArray)
        }.onError {
            ACache.get().remove(imagePathKey)
            context?.toastOnUi("保存图片失败:${it.localizedMessage}")
        }.onSuccess {
            context?.toastOnUi("保存成功")
        }
    }

    private suspend fun webData2bitmap(data: String): ByteArray? {
        return if (URLUtil.isValidUrl(data)) {
            okHttpClient.newCallResponseBody {
                url(data)
            }.bytes()
        } else {
            Base64.decode(data.split(",").toTypedArray()[1], Base64.DEFAULT)
        }
    }

    override fun onDestroyView() {
        bottomSheet?.removeOnLayoutChangeListener(sheetLayoutListener)
        customWebViewCallback?.onCustomViewHidden()
        pooledWebView?.let(WebViewPool::release)
        pooledWebView = null
        originOrientation?.let {
            activity?.requestedOrientation = it
        }
        super.onDestroyView()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isFullScreen) {
            reapplyConfiguredHeight()
        }
    }

    override fun upConfig(config: String) {
        val owner = viewLifecycleOwnerLiveData.value ?: return
        owner.lifecycleScope.launch(Dispatchers.Main) {
            try {
                GSON.fromJsonObject<Config>(config).getOrThrow().let { config ->
                    if (isFullScreen) {
                        pendingFullScreenConfigs.addLast(config)
                    } else {
                        setConfig(config)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("config err", e)
            }
        }
    }

    @Suppress("unused")
    private class JSInterface(dialog: BottomWebViewDialog) {
        private val dialogRef: WeakReference<BottomWebViewDialog> = WeakReference(dialog)

        @JavascriptInterface
        fun lockOrientation(orientation: String) {
            val fra = dialogRef.get() ?: return
            val ctx = fra.requireActivity()
            if (fra.isFullScreen && fra.dialog?.isShowing == true) {
                fra.lifecycleScope.launch(Dispatchers.Main) {
                    ctx.requestedOrientation = when (orientation) {
                        "portrait", "portrait-primary" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        "portrait-secondary" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
                        "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE //横屏且受重力控制正反
                        "landscape-primary" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE //正向横屏
                        "landscape-secondary" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE //反向横屏
                        "any", "unspecified" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
                        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                }
            }
        }

        @JavascriptInterface
        fun onCloseRequested() {
            val fra = dialogRef.get() ?: return
            if (fra.dialog?.isShowing == true) {
                fra.lifecycleScope.launch(Dispatchers.Main) {
                    fra.dismiss()
                }
            }
        }
    }

    @Keep
    data class Config(
        // 底部弹窗状态相关配置
        var state: Int? = null, // 设置弹窗的初始状态： 3 STATE_EXPANDED(展开) 、 4 STATE_COLLAPSED(折叠) 、 5 STATE_HIDDEN(隐藏) 、 6 STATE_HALF_EXPANDED(半展开)
        var peekHeight: Int? = null, // 设置折叠状态下的高度（像素）
        var isHideable: Boolean? = null, // 设置弹窗是否可以通过向下拖拽隐藏
        var skipCollapsed: Boolean? = null, // 设置是否跳过折叠状态，下滑对话框时直接关闭
        var setHalfExpandedRatio: Float? = null, // 设置半展开状态的比例（0.0-1.0），相对于父容器的高度
        var setExpandedOffset: Int? = null, // 设置完全展开状态时顶部距离父容器顶部的偏移量（像素）
        var setFitToContents: Boolean? = null, // 设置展开时的高度计算方式true（默认值）自适应内容、false 固定比例

        // 交互行为相关配置
        var isDraggable: Boolean? = null, // 设置弹窗是否可以通过拖拽交互
        var isDraggableOnNestedScroll: Boolean? = null, //是否允许webview滚动控制折叠展开  默认值为true允许
        var significantVelocityThreshold: Int? = null, // 设置判定为快速滑动的速度阈值（像素/秒）
        var hideFriction: Float? = null, // 设置隐藏时的摩擦系数，影响拖拽回弹效果（0.0-1.0）

        // 视觉和布局相关配置
        var maxWidth: Int? = null, // 设置弹窗的最大宽度（像素）
        var maxHeight: Int? = null, // 设置弹窗的最大高度（像素）
        var isGestureInsetBottomIgnored: Boolean? = null, // 是否忽略系统手势区域（如下方的导航条）
        var expandedCornersRadius: Float? = null, // 展开状态的圆角半径

        // 无障碍功能相关配置
        var setUpdateImportantForAccessibilityOnSiblings: Boolean? = null, // 设置是否在弹窗展开时更新兄弟视图的无障碍重要性

        // 背景相关配置
        var backgroundDimAmount: Float? = null, // 背景遮罩透明度（0.0-1.0）
        var shouldDimBackground: Boolean? = null, // 是否显示背景遮罩

        // WebView特定配置
        var webViewInitialScale: Int? = null, // WebView初始缩放比例 默认100
        var webViewCacheMode: Int? = null, // WebView缓存模式： -1 LOAD_DEFAULT 、 1 LOAD_NO_CACHE 、 2 LOAD_CACHE_ONLY 、 3 LOAD_CACHE_ELSE_NETWORK

        // 生命周期配置
        var dismissOnTouchOutside: Boolean? = null, // 点击外部是否关闭弹窗

        // 性能优化配置
        var hardwareAccelerated: Boolean? = null, // 是否启用硬件加速
        var isNestedScrollingEnabled: Boolean? = null, // 是否启用嵌套滚动

        // 响应式设计相关配置
        var widthPercentage: Float? = null, // 弹窗宽度占屏幕宽度的百分比（0.0-1.0）
        var heightPercentage: Float? = null, // 弹窗高度占屏幕高度的百分比（0.0-1.0）
        var responsiveBreakpoint: Int? = null, // 响应式断点（像素），小于此宽度时使用移动端布局
        var dialogHeight: Int? = null, //弹窗高度（像素），默认为-1（父容器最大高度）、-2（最大内容高度）
        var expandedHeight: Int? = null, // 可展开模式的最大高度（像素），必须大于折叠高度
        var expandedHeightPercentage: Float? = null, // 可展开模式的最大高度占屏幕高度比例（0.0-1.0）

        //阅读功能自定义配置
        var longClickSaveImg : Boolean? = null, //是否启用长按图片保存功能，默认启用
        var scrollNoDraggable : Boolean? = null, //网页有滚动时禁止对话框拖拽，默认启用
    )

    inner class CustomWebChromeClient : WebChromeClient() {
        override fun getDefaultVideoPoster(): Bitmap {
            return super.getDefaultVideoPoster() ?: createBitmap(100, 100)
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            originOrientation = activity?.requestedOrientation //先记录原始方向，避免被js控制的影响
            isFullScreen = true
            binding.webViewContainer.invisible()
            binding.customWebView.addView(view)
            customWebViewCallback = callback
            dialog?.keepScreenOn(true)
            expandSheetForFullScreen()
        }

        override fun onHideCustomView() {
            isFullScreen = false
            restoreSheetAfterFullScreen()
            originOrientation?.let {
                activity?.requestedOrientation = it
                originOrientation = null
            }
            binding.webViewContainer.visible()
            binding.customWebView.removeAllViews()
            customWebViewCallback = null
            dialog?.keepScreenOn(false)
        }

        /* 覆盖window.close() */
        override fun onCloseWindow(window: WebView?) {
            dismiss()
        }

        /* 监听网页日志 */
        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            if (!AppConfig.recordLog) return false
            val source = source ?: return false
            val messageLevel = consoleMessage.messageLevel().name
            val message = consoleMessage.message()
            AppLog.put(
                "${source.getTag()}${messageLevel}: $message",
                NoStackTraceException("\n${message}\n- Line ${consoleMessage.lineNumber()} of ${consoleMessage.sourceId()}")
            )
            return true
        }
    }

    inner class CustomWebViewClient : WebViewClient() {
        private val heifResponseCache = HeifResponseCache()
        private val observeHeifLoad = heifLoadObserver

        override fun shouldOverrideUrlLoading(
            view: WebView?, request: WebResourceRequest?
        ): Boolean {
            request?.let {
                return shouldOverrideUrlLoading(it.url)
            }
            return true
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION", "KotlinRedundantDiagnosticSuppress")
        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
            url?.let {
                return shouldOverrideUrlLoading(it.toUri())
            }
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            if (needClearHistory) {
                needClearHistory = false
                currentWebView.clearHistory() //清除历史
            }
            super.onPageStarted(view, url, favicon)
            currentWebView.evaluateJavascript(basicJs, null)
        }

        private fun shouldOverrideUrlLoading(url: Uri): Boolean {
            return when (url.scheme) {
                "http", "https" -> false
                "legado", "yuedu" -> {
                    startActivity<OnLineImportActivity> {
                        data = url
                    }
                    true
                }

                else -> {
                    binding.root.longSnackbar(R.string.jump_to_another_app, R.string.confirm) {
                        activity?.openUrl(url)
                    }
                    true
                }
            }
        }

        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(
            view: WebView?, handler: SslErrorHandler?, error: SslError?
        ) {
            handler?.proceed()
        }

        private var jsInjected = false
        override fun shouldInterceptRequest(
            view: WebView, request: WebResourceRequest
        ): WebResourceResponse? {
            val url = request.url.toString()
            if (!request.isForMainFrame && request.method.equals("GET", ignoreCase = true) &&
                request.url.path?.let { path ->
                    path.endsWith(".heic", ignoreCase = true) ||
                        path.endsWith(".heif", ignoreCase = true)
                } == true
            ) {
                val sourceOrigin = source?.getKey()
                val timing = observeHeifLoad?.let { HeifLoadTiming() }
                val bytes = runBlocking {
                    heifResponseCache.getOrConvert(sourceOrigin, url) {
                        withContext(IO) { convertHeif(url, sourceOrigin, timing) }
                    }
                }
                if (timing != null) {
                    timing.responseReadyAtNanos = SystemClock.elapsedRealtimeNanos()
                    timing.pngBytes = bytes?.size
                    observeHeifLoad?.invoke(timing)
                }
                if (bytes != null) {
                    return WebResourceResponse("image/png", null, ByteArrayInputStream(bytes))
                }
            }
            if (request.isForMainFrame) {
                if (!preloadJs.isNullOrEmpty()) {
                    jsInjected = false
                    if (url.startsWith("data:text/html;") || request.method == "POST") {
                        return super.shouldInterceptRequest(view, request)
                    }
                    return runBlocking(IO) {
                        getModifiedContentWithJs(url, request) ?: super.shouldInterceptRequest(view, request)
                    }
                }
            } else if (!jsInjected && url == nameUrl) {
                jsInjected = true
                val preloadJs = preloadJs ?: ""
                return WebResourceResponse(
                    "text/javascript",
                    "utf-8",
                    ByteArrayInputStream("(() => {$JS_INJECTION\n$preloadJs\n})();".toByteArray())
                )
            }
            return super.shouldInterceptRequest(view, request)
        }

        private fun convertHeif(url: String, sourceOrigin: String?, timing: HeifLoadTiming?): ByteArray? {
            timing?.bitmapRequestedAtNanos = SystemClock.elapsedRealtimeNanos()
            val request = ImageLoader.loadBitmap(appCtx, url, sourceOrigin)
                .disallowHardwareConfig()
                // Bound both axes without enlarging small illustrations before PNG encoding.
                .downsample(DownsampleStrategy.CENTER_INSIDE)
            val observedRequest = if (timing != null) request.addListener(timing) else request
            val target = observedRequest.submit(2048, 2048)
            try {
                val bitmap = target.get(10, TimeUnit.SECONDS)
                timing?.bitmapReadyAtNanos = SystemClock.elapsedRealtimeNanos()
                val output = ByteArrayOutputStream()
                timing?.pngStartedAtNanos = SystemClock.elapsedRealtimeNanos()
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) return null
                timing?.pngEncodedAtNanos = SystemClock.elapsedRealtimeNanos()
                return output.toByteArray()
            } finally {
                Glide.with(appCtx).clear(target)
            }
        }

        private val webCookieManager by lazy { android.webkit.CookieManager.getInstance() }
        private suspend fun getModifiedContentWithJs(url: String, request: WebResourceRequest): WebResourceResponse? {
            try {
                val cookie = webCookieManager.getCookie(url)
                val res = okHttpClient.newCallResponse {
                    url(url)
                    method(request.method, null)
                    if (!cookie.isNullOrEmpty()) {
                        addHeader("Cookie", cookie)
                    }
                    request.requestHeaders?.forEach { (key, value) ->
                        addHeader(key, value)
                    }
                }
                res.headers("Set-Cookie").forEach { setCookie ->
                    webCookieManager.setCookie(url, setCookie)
                }
                val body = res.body
                val contentType = body.contentType()
                if (!shouldInjectPreloadJs(contentType, res.header("Content-Disposition"))) {
                    res.close()
                    return null
                }
                val mimeType = contentType?.toString()?.substringBefore(";") ?: "text/html"
                val charset = contentType?.charset() ?: Charsets.UTF_8
                val charsetSre = charset.name()
                val bodyText = body.text().let { originalText ->
                    val headIndex = originalText.indexOf("<head", ignoreCase = true)
                    if (headIndex >= 0) {
                        val closingHeadIndex = originalText.indexOf('>', startIndex = headIndex)
                        if (closingHeadIndex >= 0) {
                            val insertPos = closingHeadIndex + 1
                            StringBuilder(originalText).insert(insertPos, JS_URL).toString()
                        } else {
                            originalText
                        }
                    } else {
                        originalText
                    }
                }
                return WebResourceResponse(
                    mimeType,
                    charsetSre,
                    ByteArrayInputStream(bodyText.toByteArray(charset))
                )
            } catch (_: Exception) {
                return null
            }
        }
    }

}
