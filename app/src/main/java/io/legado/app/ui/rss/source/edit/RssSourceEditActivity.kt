package io.legado.app.ui.rss.source.edit

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.data.appDb
import io.legado.app.data.entities.RssSource
import io.legado.app.databinding.ActivityRssSourceEditBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.lib.theme.transparentNavBar
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.code.CodeEditActivity
import io.legado.app.ui.code.CodeTextTransfer
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.login.SourceLoginActivity
import io.legado.app.ui.qrcode.QrCodeResult
import io.legado.app.ui.rss.source.debug.RssSourceDebugActivity
import io.legado.app.ui.widget.bindFieldNavigation
import io.legado.app.ui.widget.code.CodeView
import io.legado.app.ui.widget.code.EditSafety
import io.legado.app.ui.widget.code.resolveSelectionHandleClearance
import io.legado.app.ui.widget.dialog.UrlOptionDialog
import io.legado.app.ui.widget.dialog.VariableDialog
import io.legado.app.ui.widget.keyboard.KeyboardToolPop
import io.legado.app.ui.widget.setFieldLabels
import io.legado.app.ui.widget.text.EditEntity
import io.legado.app.utils.GSON
import io.legado.app.utils.imeHeight
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.isTrue
import io.legado.app.utils.launch
import io.legado.app.utils.navigationBarHeight
import io.legado.app.utils.sendToClip
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.setOnApplyWindowInsetsListenerCompat
import io.legado.app.utils.share
import io.legado.app.utils.shareWithQr
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.showHelp
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.views.bottomPadding
import kotlin.text.isNotEmpty

class RssSourceEditActivity :
    VMBaseActivity<ActivityRssSourceEditBinding, RssSourceEditViewModel>(),
    KeyboardToolPop.CallBack,
    VariableDialog.Callback {

    override val binding by viewBinding(ActivityRssSourceEditBinding::inflate)
    override val viewModel by viewModels<RssSourceEditViewModel>()
    private val softKeyboardTool by lazy {
        KeyboardToolPop(this, lifecycleScope, binding.root, this)
    }
    private val adapter by lazy { RssSourceEditAdapter(::openUnsafeTextEditor) }
    private val sourceEntities: ArrayList<EditEntity> = ArrayList()
    private val listEntities: ArrayList<EditEntity> = ArrayList()
    private val webViewEntities: ArrayList<EditEntity> = ArrayList()
    private val startEntities: ArrayList<EditEntity> = ArrayList()
    private var pendingEditKey: String? = null
    private var pendingEditTabPosition = 0
    private var pendingResultAvailable = false
    private var pendingResultText: String? = null
    private var pendingResultCursor = -1
    private var pendingEditTextPath: String? = null
    private val selectDoc = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            if (uri.isContentScheme()) {
                sendText(uri.toString())
            } else {
                sendText(uri.path.toString())
            }
        }
    }
    private val qrCodeResult = registerForActivityResult(QrCodeResult()) {
        it?.let {
            viewModel.importSource(it) { source: RssSource ->
                upSourceView(source)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        pendingEditKey = savedInstanceState?.getString(STATE_PENDING_EDIT_KEY)
        pendingEditTabPosition = savedInstanceState?.getInt(STATE_PENDING_EDIT_TAB) ?: 0
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_EDIT_KEY, pendingEditKey)
        outState.putInt(STATE_PENDING_EDIT_TAB, pendingEditTabPosition)
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        onBackPressedDispatcher.addCallback(this) { finish() }
        softKeyboardTool.attachToWindow(window)
        initView()
        viewModel.initData(intent) {
            upSourceView(viewModel.rssSource)
        }
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (!LocalConfig.ruleHelpVersionIsLast) {
            showHelp("rssRuleHelp")
        }
    }

    override fun finish() {
        val source = getRssSource()
        if (!source.equal(viewModel.rssSource ?: RssSource())) {
            alert(R.string.exit) {
                setMessage(R.string.exit_no_save)
                positiveButton(R.string.yes)
                negativeButton(R.string.no) {
                    super.finish()
                }
            }
        } else {
            super.finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        softKeyboardTool.dismiss()
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.source_edit, menu)
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onMenuOpened(featureId: Int, menu: Menu): Boolean {
        menu.findItem(R.id.menu_login)?.isVisible = !viewModel.rssSource?.loginUrl.isNullOrBlank()
        menu.findItem(R.id.menu_auto_complete)?.isChecked = viewModel.autoComplete
        return super.onMenuOpened(featureId, menu)
    }

    private val textEditLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pendingEditTextPath?.let { CodeTextTransfer.delete(this, it) }
        pendingEditTextPath = null
        if (result.resultCode == RESULT_OK) {
            pendingResultAvailable = true
            pendingResultText = result.data?.getStringExtra("text")
                ?: result.data?.getStringExtra("textFile")?.let { path ->
                    CodeTextTransfer.read(this, path).also { CodeTextTransfer.delete(this, path) }
                }
            pendingResultCursor = result.data?.getIntExtra("cursorPosition", -1) ?: -1
            applyPendingEditResult()
        } else {
            clearPendingEditResult()
        }
    }

    private fun onFullEditClicked() {
        val view = window.decorView.findFocus()
        if (view is EditText) {
            val key = view.getTag(R.id.tag) as? String
            val editEntity = key?.let {
                findEditEntity(binding.tabLayout.selectedTabPosition, it)
            }
            if (editEntity != null) {
                openTextEditor(editEntity, view.selectionStart)
                return
            }
        }
        toastOnUi(R.string.please_focus_cursor_on_textbox)
    }

    private fun openUnsafeTextEditor(editEntity: EditEntity) {
        openTextEditor(editEntity, 0)
    }

    private fun openTextEditor(editEntity: EditEntity, cursorPosition: Int) {
        pendingEditTabPosition = binding.tabLayout.selectedTabPosition
        pendingEditKey = editEntity.key
        val text = editEntity.value.orEmpty()
        val textPath = text.takeIf { it.length > EditSafety.MAX_INLINE_TEXT_LENGTH }
            ?.let { CodeTextTransfer.write(this, it) }
        pendingEditTextPath = textPath
        val intent = Intent(this, CodeEditActivity::class.java).apply {
            putExtra("useTextFile", true)
            if (textPath != null) putExtra("textFile", textPath) else putExtra("text", text)
            putExtra("title", editEntity.hint)
            putExtra("cursorPosition", cursorPosition)
        }
        runCatching { textEditLauncher.launch(intent) }
            .onFailure {
                CodeTextTransfer.delete(this, textPath)
                pendingEditTextPath = null
                throw it
            }
    }

    private fun findEditEntity(tabPosition: Int, key: String): EditEntity? {
        val entities = when (tabPosition) {
            1 -> startEntities
            2 -> listEntities
            3 -> webViewEntities
            else -> sourceEntities
        }
        return entities.find { it.key == key }
    }

    private fun refreshEditedEntity(editEntity: EditEntity, cursorPosition: Int) {
        val index = adapter.editEntities.indexOf(editEntity)
        if (index < 0) return

        adapter.notifyItemChanged(index)
        if (
            cursorPosition < 0 ||
            EditSafety.isCombiningHeavy(editEntity.value.orEmpty()) ||
            EditSafety.isTooLongForInline(editEntity.value.orEmpty())
        ) return

        binding.recyclerView.post {
            val holder = binding.recyclerView.findViewHolderForAdapterPosition(index)
                as? RssSourceEditAdapter.EditTextViewHolder
            holder?.binding?.editText?.run {
                requestFocus()
                setSelection(cursorPosition.coerceIn(0, text.length))
            }
        }
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_fullscreen_edit -> onFullEditClicked()

            R.id.menu_save -> saveSource {
                setResult(RESULT_OK)
                finish()
            }

            R.id.menu_debug_source -> saveSource { source ->
                startActivity<RssSourceDebugActivity> {
                    putExtra("key", source.sourceUrl)
                }
            }

            R.id.menu_login -> saveSource {
                startActivity<SourceLoginActivity> {
                    putExtra("type", "rssSource")
                    putExtra("key", it.sourceUrl)
                }
            }

            R.id.menu_set_source_variable -> setSourceVariable()
            R.id.menu_clear_cookie -> viewModel.clearCookie(getRssSource().sourceUrl)
            R.id.menu_auto_complete -> viewModel.autoComplete = !viewModel.autoComplete
            R.id.menu_copy_source -> sendToClip(GSON.toJson(getRssSource()))
            R.id.menu_qr_code_camera -> qrCodeResult.launch()
            R.id.menu_paste_source -> viewModel.pasteSource { upSourceView(it) }
            R.id.menu_share_str -> share(GSON.toJson(getRssSource()))
            R.id.menu_share_qr -> shareWithQr(
                GSON.toJson(getRssSource()),
                getString(R.string.share_rss_source),
                ErrorCorrectionLevel.L
            )

            R.id.menu_log -> showDialogFragment<AppLogDialog>()
            R.id.menu_help -> showHelp("rssRuleHelp")
        }
        return super.onCompatOptionsItemSelected(item)
    }

    private fun initView() {
        initOptionPanel()
        binding.tabLayout.addTab(binding.tabLayout.newTab().apply {
            setText(R.string.source_tab_base)
        })
        binding.tabLayout.addTab(binding.tabLayout.newTab().apply {
            setText(R.string.source_tab_start)
        })
        binding.tabLayout.addTab(binding.tabLayout.newTab().apply {
            setText(R.string.source_tab_list)
        })
        binding.tabLayout.addTab(binding.tabLayout.newTab().apply {
            text = "WEB_VIEW"
        })
        binding.recyclerView.setEdgeEffectColor(primaryColor)
        val createSpanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = when (adapter.getItemViewType(position)) {
                EditEntity.ViewType.checkBox -> 1 //CheckBox 占1个span
                else -> 2 //占2个span（整行）
            }
        }
        val gridLayoutManager = object : GridLayoutManager(this, 2) {
            init {
                spanSizeLookup = createSpanSizeLookup
            }

            override fun onRequestChildFocus(
                parent: RecyclerView,
                state: RecyclerView.State,
                child: View,
                focused: View?
            ) = focused is CodeView
        }
        binding.recyclerView.layoutManager = gridLayoutManager
        binding.recyclerView.adapter = adapter
        binding.fieldNav.bindFieldNavigation(binding.recyclerView)
        binding.recyclerView.viewTreeObserver.addOnGlobalFocusChangeListener { oldFocus, newFocus ->
            (oldFocus as? CodeView)?.keepSelectionVisible = false
            (newFocus as? CodeView)?.keepSelectionVisible = true
        }
        binding.recyclerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            (binding.recyclerView.findFocus() as? CodeView)?.requestSelectionVisible()
        }
        val transparentBar = transparentNavBar && !AppConfig.isEInkMode
        listOf(binding.tabLayout, binding.fieldNav).forEach { tabs ->
            tabs.setBackgroundColor(if (transparentBar) Color.TRANSPARENT else backgroundColor)
            if (transparentBar) tabs.elevation = 0f
            tabs.setSelectedTabIndicatorColor(accentColor)
        }
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabReselected(tab: TabLayout.Tab?) {

            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {

            }

            override fun onTabSelected(tab: TabLayout.Tab?) {
                setEditEntities(tab?.position)
            }
        })
        val selectionHandleClearance = resolveSelectionHandleClearance(this)
        binding.recyclerView.setOnApplyWindowInsetsListenerCompat { view, windowInsets ->
            val navigationBarHeight = windowInsets.navigationBarHeight
            val imeHeight = windowInsets.imeHeight
            view.bottomPadding = if (imeHeight == 0) navigationBarHeight
            else selectionHandleClearance
            softKeyboardTool.initialPadding = imeHeight
            windowInsets
        }
    }

    private fun initOptionPanel() {
        binding.optionsHeader.setOnClickListener {
            updateOptionPanel(binding.optionsContent.visibility != View.VISIBLE)
        }
        listOf(
            binding.cbIsEnable,
            binding.cbSingleUrl,
            binding.cbIsEnableCookie,
            binding.cbIsEnablePreload
        ).forEach { checkBox ->
            checkBox.setOnCheckedChangeListener { _, _ -> updateOptionPanel() }
        }
        updateOptionPanel(false)
    }

    private fun updateOptionPanel(expanded: Boolean = binding.optionsContent.visibility == View.VISIBLE) {
        binding.optionsContent.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.ivOptionsExpand.setImageResource(
            if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more
        )
        val action = getString(
            if (expanded) R.string.book_intro_collapse else R.string.book_intro_expand
        )
        binding.tvOptionsSummary.text = listOf(
            getString(R.string.is_enable) to binding.cbIsEnable.isChecked,
            getString(R.string.single_url) to binding.cbSingleUrl.isChecked,
            getString(R.string.auto_save_cookie) to binding.cbIsEnableCookie.isChecked,
            getString(R.string.enable_preload) to binding.cbIsEnablePreload.isChecked
        ).joinToString(" | ") { (label, checked) ->
            "$label: ${getString(if (checked) R.string.yes else R.string.no)}"
        }
        binding.optionsHeader.contentDescription =
            "${getString(R.string.setting)}, ${binding.tvOptionsSummary.text}, $action"
    }

    private fun setEditEntities(tabPosition: Int?) {
        val entities = when (tabPosition) {
            1 -> startEntities
            2 -> listEntities
            3 -> webViewEntities
            else -> sourceEntities
        }
        adapter.editEntities = entities
        binding.fieldNav.setFieldLabels(entities.map { it.hint })
        binding.recyclerView.scrollToPosition(0)
        window.decorView.rootView.clearFocus()
    }

    private fun upSourceView(rssSource: RssSource?) {
        val rs = rssSource ?: RssSource()
        rs.let {
            binding.cbIsEnable.isChecked = rs.enabled
            binding.cbSingleUrl.isChecked = rs.singleUrl
            binding.cbIsEnableCookie.isChecked = rs.enabledCookieJar == true
            binding.cbIsEnablePreload.isChecked = rs.preload
            updateOptionPanel()
            if (rs.type !in 0..<binding.spType.count) {
                rs.type = 0
            }
            binding.spType.setSelection(rs.type)
            if (rs.articleStyle !in 0..<binding.lyType.count) {
                rs.articleStyle = 0
            }
            binding.lyType.setSelection(rs.articleStyle)
        }
        sourceEntities.clear()
        sourceEntities.apply {
            add(EditEntity("sourceName", rs.sourceName, R.string.source_name))
            add(EditEntity("sourceUrl", rs.sourceUrl, R.string.source_url))
            add(EditEntity("sourceIcon", rs.sourceIcon, R.string.source_icon))
            add(EditEntity("sourceGroup", rs.sourceGroup, R.string.source_group))
            add(EditEntity("sourceComment", rs.sourceComment, R.string.comment))
            add(EditEntity("searchUrl", rs.searchUrl, R.string.r_search_url))
            add(EditEntity("sortUrl", rs.sortUrl, R.string.sort_url))
            add(EditEntity("loginUrl", rs.loginUrl, R.string.login_url))
            add(EditEntity("loginUi", rs.loginUi, R.string.login_ui))
            add(EditEntity("loginCheckJs", rs.loginCheckJs, R.string.login_check_js))
            add(EditEntity("coverDecodeJs", rs.coverDecodeJs, R.string.cover_decode_js))
            add(EditEntity("header", rs.header, R.string.source_http_header))
            add(EditEntity("variableComment", rs.variableComment, R.string.variable_comment))
            add(EditEntity("concurrentRate", rs.concurrentRate, R.string.concurrent_rate))
            add(EditEntity("jsLib", rs.jsLib, "jsLib"))
        }
        startEntities.clear()
        startEntities.apply {
            add(EditEntity("startHtml", rs.startHtml, R.string.r_startHtml))
            add(EditEntity("startStyle", rs.startStyle, R.string.r_startStyle))
            add(EditEntity("startJs", rs.startJs, R.string.r_startJs))
            add(EditEntity("preloadJs", rs.preloadJs, R.string.r_preloadJs))
        }
        listEntities.clear()
        listEntities.apply {
            add(EditEntity("ruleArticles", rs.ruleArticles, R.string.r_articles))
            add(EditEntity("ruleNextPage", rs.ruleNextPage, R.string.r_next))
            add(EditEntity("ruleTitle", rs.ruleTitle, R.string.r_title))
            add(EditEntity("rulePubDate", rs.rulePubDate, R.string.r_date))
            add(EditEntity("ruleDescription", rs.ruleDescription, R.string.r_description))
            add(EditEntity("ruleImage", rs.ruleImage, R.string.r_image))
            add(EditEntity("ruleLink", rs.ruleLink, R.string.r_link))
        }
        webViewEntities.clear()
        webViewEntities.apply {
            add(
                EditEntity(
                    "enableJs",
                    rs.enableJs.toString(),
                    R.string.enable_js,
                    EditEntity.ViewType.checkBox
                )
            )
            add(
                EditEntity(
                    "loadWithBaseUrl",
                    rs.loadWithBaseUrl.toString(),
                    R.string.load_with_base_url,
                    EditEntity.ViewType.checkBox
                )
            )
            add(
                 EditEntity(
                     "showWebLog",
                     rs.showWebLog.toString(),
                     R.string.load_with_web_log,
                     EditEntity.ViewType.checkBox
                 )
             )
            add(
                EditEntity(
                    "cacheFirst",
                    rs.cacheFirst.toString(),
                    R.string.cache_first,
                    EditEntity.ViewType.checkBox
                )
            )
            add(EditEntity("ruleContent", rs.ruleContent, R.string.r_content))
            add(EditEntity("nextContentUrl", rs.nextContentUrl, R.string.rule_next_content))
            add(EditEntity("style", rs.style, R.string.r_style))
            add(EditEntity("injectJs", rs.injectJs, R.string.r_inject_js))
            add(EditEntity("contentWhitelist", rs.contentWhitelist, R.string.c_whitelist))
            add(EditEntity("contentBlacklist", rs.contentBlacklist, R.string.c_blacklist))
            add(
                EditEntity(
                    "shouldOverrideUrlLoading",
                    rs.shouldOverrideUrlLoading,
                    "url跳转拦截(js, 返回true拦截,js变量url,可以通过js打开url,比如调用阅读搜索,添加书架等,简化规则写法,不用webView js注入)"
                )
            )
        }
        binding.tabLayout.selectTab(binding.tabLayout.getTabAt(0))
        setEditEntities(0)
        applyPendingEditResult()
    }

    private fun applyPendingEditResult() {
        if (!pendingResultAvailable) return
        val editEntity = pendingEditKey?.let {
            findEditEntity(pendingEditTabPosition, it)
        } ?: return
        pendingResultText?.let { editEntity.value = it }
        refreshEditedEntity(editEntity, pendingResultCursor)
        clearPendingEditResult()
    }

    private fun clearPendingEditResult() {
        pendingEditKey = null
        pendingResultAvailable = false
        pendingResultText = null
        pendingResultCursor = -1
    }

    private fun getRssSource(): RssSource {
        val source = viewModel.rssSource?.copy() ?: RssSource()
        source.enabled = binding.cbIsEnable.isChecked
        source.singleUrl = binding.cbSingleUrl.isChecked
        source.enabledCookieJar = binding.cbIsEnableCookie.isChecked
        source.preload = binding.cbIsEnablePreload.isChecked
        source.type = binding.spType.selectedItemPosition
        source.articleStyle = binding.lyType.selectedItemPosition
        sourceEntities.forEach {
            it.value = it.value?.takeIf { s -> s.isNotBlank() }
            when (it.key) {
                "sourceName" -> source.sourceName = it.value ?: ""
                "sourceUrl" -> source.sourceUrl = it.value ?: ""
                "sourceIcon" -> source.sourceIcon = it.value ?: ""
                "sourceGroup" -> source.sourceGroup = it.value
                "sourceComment" -> source.sourceComment = it.value
                "loginUrl" -> source.loginUrl = it.value
                "loginUi" -> source.loginUi = it.value
                "loginCheckJs" -> source.loginCheckJs = it.value
                "coverDecodeJs" -> source.coverDecodeJs = it.value
                "header" -> source.header = it.value
                "variableComment" -> source.variableComment = it.value
                "concurrentRate" -> source.concurrentRate = it.value
                "searchUrl" -> source.searchUrl = it.value
                "sortUrl" -> source.sortUrl = it.value
                "jsLib" -> source.jsLib = it.value
            }
        }
        startEntities.forEach {
            it.value = it.value?.takeIf { s -> s.isNotBlank() }
            when (it.key) {
                "startHtml" -> source.startHtml = it.value
                "startStyle" -> source.startStyle = it.value
                "startJs" -> source.startJs = it.value
                "preloadJs" -> source.preloadJs = it.value
            }
        }
        listEntities.forEach {
            it.value = it.value?.takeIf { s -> s.isNotBlank() }
            when (it.key) {
                "ruleArticles" -> source.ruleArticles = it.value
                "ruleNextPage" -> source.ruleNextPage =
                    viewModel.ruleComplete(it.value, source.ruleArticles, 2)

                "ruleTitle" -> source.ruleTitle =
                    viewModel.ruleComplete(it.value, source.ruleArticles)

                "rulePubDate" -> source.rulePubDate =
                    viewModel.ruleComplete(it.value, source.ruleArticles)

                "ruleDescription" -> source.ruleDescription =
                    viewModel.ruleComplete(it.value, source.ruleArticles)

                "ruleImage" -> source.ruleImage =
                    viewModel.ruleComplete(it.value, source.ruleArticles, 3)

                "ruleLink" -> source.ruleLink =
                    viewModel.ruleComplete(it.value, source.ruleArticles)
            }
        }
        webViewEntities.forEach {
            it.value = it.value?.takeIf { s -> s.isNotBlank() }
            when (it.key) {
                "enableJs" -> source.enableJs = it.value.isTrue()
                "loadWithBaseUrl" -> source.loadWithBaseUrl = it.value.isTrue()
                "showWebLog" -> source.showWebLog = it.value.isTrue()
                "cacheFirst" -> source.cacheFirst = it.value.isTrue()
                "ruleContent" -> source.ruleContent =
                    viewModel.ruleComplete(it.value, source.ruleArticles)

                "nextContentUrl" -> source.nextContentUrl =
                    viewModel.ruleComplete(it.value, type = 2)

                "style" -> source.style = it.value
                "injectJs" -> source.injectJs = it.value
                "contentWhitelist" -> source.contentWhitelist = it.value
                "contentBlacklist" -> source.contentBlacklist = it.value
                "shouldOverrideUrlLoading" -> source.shouldOverrideUrlLoading = it.value
            }
        }
        return source
    }

    private fun saveSource(onSuccess: (RssSource) -> Unit) {
        val source = getRssSource()
        lifecycleScope.launch {
            val editedUrl = viewModel.rssSource?.sourceUrl
            if (source.sourceUrl == editedUrl) {
                // URL 没改，不存在覆盖别人的问题
                doSaveSource(source, onSuccess)
                return@launch
            }
            val holder = queryUrlHolder(source.sourceUrl)
            if (holder.isFailure) {
                // 查不成就不知道会不会覆盖别人，不能当成"没冲突"直接存
                showUrlCheckFailed()
                return@launch
            }
            val occupied = holder.getOrNull()
            if (occupied == null) {
                doSaveSource(source, onSuccess)
            } else {
                confirmOverwrite(source, occupied, onSuccess)
            }
        }
    }

    private suspend fun queryUrlHolder(url: String): Result<RssSource?> = withContext(Dispatchers.IO) {
        runCatching { appDb.rssSourceDao.getByKey(url) }
    }

    private fun showUrlCheckFailed() {
        alert(
            title = getString(R.string.overwrite_rss_source_title),
            message = getString(R.string.overwrite_rss_source_check_failed)
        ) {
            positiveButton(R.string.ok)
        }
    }

    private fun confirmOverwrite(
        source: RssSource,
        occupied: RssSource,
        onSuccess: (RssSource) -> Unit
    ) {
        // URL 与其他订阅源重复时，保存会用当前源覆盖对方，先把覆盖关系说清楚
        alert(
            title = getString(R.string.overwrite_rss_source_title),
            message = getString(
                R.string.overwrite_book_source_message,
                source.sourceName,
                occupied.sourceName.ifBlank { occupied.sourceUrl }
            )
        ) {
            positiveButton(R.string.overwrite_book_source_confirm) {
                this@RssSourceEditActivity.lifecycleScope.launch {
                    // 弹窗停留期间占位者可能被换掉或删掉，落库前再核一次，别覆盖没提示过的源
                    val holder = queryUrlHolder(source.sourceUrl)
                    if (holder.isFailure) {
                        showUrlCheckFailed()
                        return@launch
                    }
                    val current = holder.getOrNull()
                    when {
                        current == null -> doSaveSource(source, onSuccess)
                        isSameOccupied(current, occupied) -> doSaveSource(source, onSuccess)
                        else -> confirmOverwrite(source, current, onSuccess)
                    }
                }
            }
            negativeButton(R.string.cancel)
        }
    }

    private fun isSameOccupied(current: RssSource, confirmed: RssSource): Boolean =
        current.sourceUrl == confirmed.sourceUrl &&
            fingerprint(current) == fingerprint(confirmed)

    // 订阅源没有校验状态表，用整条记录的序列化结果认人，内容变了就重新提示
    private fun fingerprint(source: RssSource): String = GSON.toJson(source)

    private fun doSaveSource(source: RssSource, onSuccess: (RssSource) -> Unit) {
        viewModel.save(source) { saved -> onSuccess(saved) }
    }

    private fun setSourceVariable() {
        saveSource { source ->
            lifecycleScope.launch {
                val comment =
                    source.getDisplayVariableComment("源变量可在js中通过source.getVariable()获取")
                val variable = withContext(Dispatchers.IO) { source.getVariable() }
                showDialogFragment(
                    VariableDialog(
                        getString(R.string.set_source_variable),
                        source.getKey(),
                        variable,
                        comment
                    )
                )
            }
        }
    }

    override fun setVariable(key: String, variable: String?) {
        viewModel.rssSource?.setVariable(variable)
    }

    override fun helpActions(): List<SelectItem<String>> {
        return arrayListOf(
            SelectItem("插入URL参数", "urlOption"),
            SelectItem("订阅源教程", "ruleHelp"),
            SelectItem("js教程", "jsHelp"),
            SelectItem("正则教程", "regexHelp"),
            SelectItem("选择文件", "selectFile"),
        )
    }

    override fun onHelpActionSelect(action: String) {
        when (action) {
            "urlOption" -> UrlOptionDialog(this) {
                sendText(it)
            }.show()

            "ruleHelp" -> showHelp("rssRuleHelp")
            "jsHelp" -> showHelp("jsHelp")
            "regexHelp" -> showHelp("regexHelp")
            "selectFile" -> selectDoc.launch {
                mode = HandleFileContract.FILE
            }
        }
    }

    override fun sendText(text: String) {
        val view = window.decorView.findFocus()
        if (view is EditText) {
            var start = view.selectionStart
            var end = view.selectionEnd
            if (start > end) {
                val temp = start
                start = end
                end = temp
            }
            if (text.isNotEmpty()) {
                val edit = view.editableText//获取EditText的文字
                if (start < 0 || start >= edit.length) {
                    edit.append(text)
                } else {
                    edit.replace(start, end, text)//光标所在位置插入文字
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    override fun onUndoClicked() {
        val editText = window.decorView.findFocus()
        if (editText is EditText) {
            editText.onTextContextMenuItem(android.R.id.undo)
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    override fun onRedoClicked() {
        val editText = window.decorView.findFocus()
        if (editText is EditText) {
            editText.onTextContextMenuItem(android.R.id.redo)
        }
    }

    private companion object {
        const val STATE_PENDING_EDIT_KEY = "pendingEditKey"
        const val STATE_PENDING_EDIT_TAB = "pendingEditTab"
    }

}
