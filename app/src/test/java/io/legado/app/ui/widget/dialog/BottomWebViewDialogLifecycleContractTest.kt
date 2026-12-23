package io.legado.app.ui.widget.dialog

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BottomWebViewDialogLifecycleContractTest {

    private val source by lazy {
        projectFile(
            "src/main/java/io/legado/app/ui/widget/dialog/BottomWebViewDialog.kt"
        ).readText().replace("\r\n", "\n")
    }

    @Test
    fun `duplicate check and synchronous show share the UI dispatch`() {
        val show = section("override fun show(manager:", "override fun onDismiss")
        val ui = show.indexOf("runOnUI {")
        val state = show.indexOf("manager.isDestroyed || manager.isStateSaved || isAdded")
        val duplicates = show.indexOf("manager.fragments.any")
        val display = show.indexOf("super.showNow(manager, tag)")

        assertTrue(ui >= 0)
        assertTrue(state > ui)
        assertTrue(duplicates > state)
        assertTrue(display > duplicates)
        assertTrue(show.contains("!it.dismissed && !it.isRemoving"))
        assertTrue(show.contains("it.browserRequest == request"))
        assertFalse(show.contains("remove(this)"))
        assertFalse(show.contains("super.show(manager, tag)"))

        val dismiss = section("override fun onDismiss", "private fun setConfig")
        assertTrue(dismiss.indexOf("dismissed = true") < dismiss.indexOf("super.onDismiss(dialog)"))
        assertTrue(section("override fun onStart", "override fun show").contains("dismissed = false"))
    }

    @Test
    fun `pooled webview follows the view lifecycle`() {
        val fields = section("private var pooledWebView", "private var source")
        val onViewCreated = section("override fun onViewCreated", "private fun initWebView")
        val onDestroyView = section("override fun onDestroyView", "override fun onConfigurationChanged")

        assertTrue(fields.contains("private var pooledWebView: PooledWebView? = null"))
        assertTrue(fields.contains("get() = checkNotNull(pooledWebView).realWebView"))
        assertFalse(source.contains("override fun onAttach("))

        val acquire = onViewCreated.indexOf("pooledWebView = WebViewPool.acquire(requireContext())")
        val resetHistory = onViewCreated.indexOf("needClearHistory = true", acquire)
        val attach = onViewCreated.indexOf("binding.webViewContainer.addView(currentWebView)")
        assertTrue(acquire >= 0)
        assertTrue(resetHistory > acquire)
        assertTrue(attach > resetHistory)

        val release = onDestroyView.indexOf("pooledWebView?.let(WebViewPool::release)")
        val clear = onDestroyView.indexOf("pooledWebView = null")
        assertTrue(release >= 0)
        assertTrue(clear > release)
    }

    @Test
    fun `webview initialization is cancelled with the view`() {
        val onViewCreated = section("override fun onViewCreated", "private fun initWebView")
        val upConfig = section("override fun upConfig", "@Suppress(\"unused\")")

        assertTrue(onViewCreated.contains("viewLifecycleOwner.lifecycleScope.launch(IO)"))
        assertTrue(onViewCreated.contains("withContext(Dispatchers.Main)"))
        assertTrue(onViewCreated.contains("catch (e: CancellationException)"))
        assertTrue(onViewCreated.contains("if (error is CancellationException) throw error"))
        assertFalse(onViewCreated.contains("runOnUiThread"))
        assertFalse(onViewCreated.contains("currentWebView.post"))

        val failure = onViewCreated.substringAfter("}.onFailure { error ->")
        val cancellationGuard = failure.indexOf("if (error is CancellationException) throw error")
        val errorPage = failure.indexOf("withContext(Dispatchers.Main)")
        assertTrue(cancellationGuard >= 0)
        assertTrue(errorPage > cancellationGuard)

        assertTrue(upConfig.contains("val owner = viewLifecycleOwnerLiveData.value ?: return"))
        val launch = upConfig.indexOf("owner.lifecycleScope.launch(Dispatchers.Main)")
        val tryBlock = upConfig.indexOf("try {")
        val parseConfig = upConfig.indexOf("GSON.fromJsonObject<Config>(config).getOrThrow()")
        val applyConfig = upConfig.indexOf("setConfig(config)")
        val cancellationCatch = upConfig.indexOf("catch (e: CancellationException)")
        val rethrowCancellation = upConfig.indexOf("throw e", cancellationCatch)
        val exceptionCatch = upConfig.indexOf("catch (e: Exception)")
        val logError = upConfig.indexOf("AppLog.put(\"config err\", e)")
        assertTrue(launch >= 0)
        assertTrue(tryBlock > launch)
        assertTrue(parseConfig > tryBlock)
        assertTrue(applyConfig > parseConfig)
        assertTrue(cancellationCatch > applyConfig)
        assertTrue(rethrowCancellation > cancellationCatch)
        assertTrue(exceptionCatch > rethrowCancellation)
        assertTrue(logError > exceptionCatch)
    }

    @Test
    fun `source is loaded before the initial request`() {
        val onViewCreated = section("override fun onViewCreated", "private fun initWebView")

        val loadSource = onViewCreated.indexOf("appDb.bookSourceDao.getBookSource(sourceKey)")
        val analyzeUrl = onViewCreated.indexOf("AnalyzeUrl(url, source = source")
        val request = onViewCreated.indexOf("analyzeUrl.getStrResponseAwait()")
        assertTrue(loadSource >= 0)
        assertTrue(analyzeUrl > loadSource)
        assertTrue(request > analyzeUrl)
    }

    @Test
    fun `bottom sheet references follow the current dialog`() {
        val fields = section("private val binding", "private val displayMetrics")

        assertTrue(fields.contains("private val bottomSheet: View?"))
        assertTrue(
            fields.contains(
                "get() = dialog?.findViewById(com.google.android.material.R.id.design_bottom_sheet)"
            )
        )
        assertTrue(fields.contains("private val behavior: BottomSheetBehavior<View>?"))
        assertTrue(fields.contains("BottomSheetBehavior.from(sheet)"))
        assertFalse(fields.contains("private val bottomSheet by lazy"))
        assertFalse(fields.contains("private val behavior by lazy"))
    }

    @Test
    fun `browser dialog uses the edge to edge bottom sheet theme`() {
        val theme = section("override fun getTheme", "@Suppress(\"DEPRECATION\")")
        val styles = projectFile("src/main/res/values/styles.xml").readText()

        assertTrue(theme.contains("R.style.ThemeOverlay_Legado_BottomWebViewDialog"))
        assertTrue(styles.contains("name=\"ThemeOverlay.Legado.BottomWebViewDialog\""))
        assertTrue(styles.contains("<item name=\"android:windowIsFloating\">false</item>"))
        assertTrue(
            styles.contains(
                "parent=\"Theme.Design.BottomSheetDialog\""
            )
        )
        assertTrue(styles.contains("<item name=\"enableEdgeToEdge\">true</item>"))
        assertTrue(styles.contains("<item name=\"paddingBottomSystemWindowInsets\">true</item>"))
        assertTrue(styles.contains("<item name=\"paddingLeftSystemWindowInsets\">true</item>"))
        assertTrue(styles.contains("<item name=\"paddingRightSystemWindowInsets\">true</item>"))
        assertTrue(styles.contains("<item name=\"paddingTopSystemWindowInsets\">true</item>"))
    }

    @Test
    fun `browser back callback previews sheet dismissal and preserves fullscreen and history order`() {
        val create = section("override fun onCreateDialog", "override fun onStart")
        assertTrue(create.indexOf("super.onAttachedToWindow()") <
            create.indexOf("onBackPressedDispatcher.addCallback("))
        assertTrue(create.contains("previewingSheetDismiss = shouldDismissSheetOnBack()"))
        assertTrue(create.contains("behavior?.startBackProgress(backEvent)"))
        assertTrue(create.contains("behavior?.updateBackProgress(backEvent)"))
        assertTrue(create.contains("behavior?.cancelBackProgress()"))
        val commit = create.substringAfter("override fun handleOnBackPressed()")
        assertTrue(commit.contains("shouldDismissSheetOnBack()"))
        assertTrue(commit.contains("sheetBehavior?.cancelBackProgress()"))
        assertTrue(create.contains("sheetBehavior.handleBackInvoked()"))
        assertTrue(create.contains("navigateBack()"))
        assertTrue(create.contains("backCallback?.remove()"))
        assertTrue(create.contains("super.onDetachedFromWindow()"))
        assertFalse(source.contains("setOnKeyListener"))

        val navigation = section("private fun backNavigationSteps", "private fun initWebView")
        assertTrue(navigation.contains("behavior?.isHideable == true"))
        assertTrue(navigation.contains("binding.customWebView.size > 0"))
        assertTrue(navigation.contains("customWebViewCallback?.onCustomViewHidden()"))
        assertTrue(navigation.contains("currentWebView.goBackOrForward(-steps)"))
        assertTrue(navigation.contains("dismiss()"))

        val setConfig = section("private fun setConfig", "private fun reapplyConfiguredHeight")
        assertTrue(setConfig.contains("dialog.setCanceledOnTouchOutside(touchOutside)"))
        assertFalse(setConfig.contains("isCancelable = touchOutside"))
    }

    @Test
    fun `sheet state follows size layout request`() {
        val setConfig = section("private fun setConfig", "private fun reapplyConfiguredHeight")
        val widthChange = setConfig.indexOf("params.width = width")
        val heightChange = setConfig.indexOf("params.height = height")
        val requestLayout = setConfig.indexOf("sheet.layoutParams = params")
        val applyState = setConfig.indexOf("behaviorSpec.state?.let { behavior?.state = it }")

        assertTrue(widthChange >= 0)
        assertTrue(heightChange >= 0)
        assertTrue(requestLayout > heightChange)
        assertTrue(applyState > requestLayout)
    }

    private fun section(startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        val end = source.indexOf(endMarker, start)
        require(start >= 0 && end > start)
        return source.substring(start, end)
    }

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
