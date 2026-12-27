package io.legado.app.ui.book.source.filter

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.databinding.ActivitySourceSimilarityFilterBinding
import io.legado.app.databinding.DialogSimilarityContentCompareBinding
import io.legado.app.help.IntentData
import io.legado.app.help.source.RevisionCheckedBatchResult
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.Selector
import io.legado.app.model.similarity.BenchmarkValidationError
import io.legado.app.model.similarity.ContentNormalizer
import io.legado.app.model.similarity.SimilarityFilterBenchmark
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterSessionState
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.SourceSimilarityFilterConfig
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import io.legado.app.model.similarity.TextSimilarity
import io.legado.app.model.similarity.validateBenchmarkInputs
import io.legado.app.ui.book.source.blacklist.BookSourceBlacklistActivity
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.EncodingDetect
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.dpToPx
import io.legado.app.utils.getClipText
import io.legado.app.utils.getCompatColor
import io.legado.app.utils.gone
import io.legado.app.utils.hideSoftInput
import io.legado.app.utils.inputStream
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * 书源相似度过滤专属页面（支持基准配置、前台服务进度监控、分组预览、正文对比及确认禁用/删除/拉黑）。
 */
class SourceSimilarityFilterActivity :
    VMBaseActivity<ActivitySourceSimilarityFilterBinding, SourceSimilarityFilterViewModel>(),
    SourceSimilarityResultAdapter.Callback {

    override val binding by viewBinding(ActivitySourceSimilarityFilterBinding::inflate)
    override val viewModel by viewModels<SourceSimilarityFilterViewModel>()
    private val adapter by lazy { SourceSimilarityResultAdapter(this, this) }

    private var scopeOptions: List<SimilarityFilterScope> = emptyList()
    private var lastSessionState: SimilarityFilterSessionState = SimilarityFilterSessionState()
    private var statsJob: Job? = null
    private var lastShowingResults: Boolean? = null

    private val runningBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            isEnabled = false
            toastOnUi(R.string.similarity_filter_running_in_background)
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private val importTxtFile = registerForActivityResult(HandleFileContract()) { result ->
        result.uri?.let { importContentFromUri(it) }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        onBackPressedDispatcher.addCallback(this, runningBackCallback)
        binding.titleBar.post {
            binding.titleBar.setNavigationOnClickListener {
                onBackPressedDispatcher.onBackPressed()
            }
        }

        val hadNewSelection = viewModel.consumePreselectedSources(
            intent.getStringExtra(EXTRA_SELECTED_SOURCES_KEY),
            forceReplace = false,
        )
        if (savedInstanceState == null && !SourceSimilarityFilterManager.isRunning) {
            if (hadNewSelection || intent.getBooleanExtra(EXTRA_PREFILL_FROM_DRAFT, false)) {
                viewModel.showConfigForce = true
            }
        }

        binding.svConfig.clipToPadding = false
        binding.svConfig.applyNavigationBarPadding(withInitialPadding = true)
        binding.llActionBar.applyNavigationBarPadding(withInitialPadding = true)
        setupDangerActionButtons()
        setupConfigForm(loadDraftAsync = savedInstanceState == null)
        setupResultViews()
        observeFlows()
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.source_similarity_filter, menu)
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.menu_book_source_blacklist) {
            startActivity<BookSourceBlacklistActivity>()
            return true
        }
        return super.onCompatOptionsItemSelected(item)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val replacedSelection = viewModel.consumePreselectedSources(
            intent.getStringExtra(EXTRA_SELECTED_SOURCES_KEY),
            forceReplace = true,
        )
        val prefillFromDraft = intent.getBooleanExtra(EXTRA_PREFILL_FROM_DRAFT, false)
        if (replacedSelection) {
            bindScopeSpinner()
            updateNonTextSelectionBanner()
        }
        if (prefillFromDraft) {
            loadDraftIntoFormAsync()
        }
        if ((replacedSelection || prefillFromDraft) && !SourceSimilarityFilterManager.isRunning) {
            viewModel.showConfigForce = true
            renderUiState(lastSessionState)
        }
    }

    private fun setupDangerActionButtons() {
        val radiusPx = 4.dpToPx()
        val errorColor = getCompatColor(R.color.error)
        val disabledColor = getCompatColor(R.color.disabled)
        val pressedOverlay = getCompatColor(R.color.transparent30)

        binding.btnDeleteOnly.background = Selector.shapeBuild()
            .setCornerRadius(radiusPx)
            .setStrokeWidth(1.dpToPx())
            .setDefaultStrokeColor(errorColor)
            .setDisabledStrokeColor(disabledColor)
            .setPressedBgColor(pressedOverlay)
            .create()
        binding.btnDeleteOnly.setTextColor(
            Selector.colorBuild()
                .setDefaultColor(errorColor)
                .setDisabledColor(disabledColor)
                .create()
        )

        binding.btnDeleteBlacklist.background = Selector.shapeBuild()
            .setCornerRadius(radiusPx)
            .setDefaultBgColor(errorColor)
            .setPressedBgColor(ColorUtils.darkenColor(errorColor))
            .create()
        binding.btnDeleteBlacklist.setTextColor(Color.WHITE)
    }

    private fun setupConfigForm(loadDraftAsync: Boolean) {
        if (loadDraftAsync) {
            loadDraftIntoFormAsync()
        } else {
            scheduleContentStatsUpdate()
        }

        val statsWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                scheduleContentStatsUpdate()
            }
        }
        binding.etContent.addTextChangedListener(statsWatcher)
        binding.etChapterTitle.addTextChangedListener(statsWatcher)

        binding.tvImportTxt.setOnClickListener {
            importTxtFile.launch {
                mode = HandleFileContract.FILE
                allowExtensions = arrayOf("txt")
            }
        }
        binding.tvPasteContent.setOnClickListener {
            val clip = getClipText()
            if (clip.isNullOrBlank()) {
                toastOnUi("剪贴板为空")
                return@setOnClickListener
            }
            if (clip.length > SourceSimilarityFilterConfig.MAX_CONTENT_CHARS) {
                binding.etContent.setText(clip.substring(0, SourceSimilarityFilterConfig.MAX_CONTENT_CHARS))
                toastOnUi("剪贴板内容过长，已截取前 ${SourceSimilarityFilterConfig.MAX_CONTENT_CHARS / 10000} 万字")
            } else {
                binding.etContent.setText(clip)
                toastOnUi("已粘贴 ${clip.length} 字符")
            }
        }
        binding.tvClearContent.setOnClickListener {
            if (!binding.etContent.text.isNullOrEmpty()) {
                binding.etContent.setText("")
            }
        }

        bindScopeSpinner()
        updateNonTextSelectionBanner()
        updateAdvancedSectionVisibility()

        binding.tvToggleAdvanced.setOnClickListener {
            viewModel.advancedExpanded = !viewModel.advancedExpanded
            updateAdvancedSectionVisibility()
        }

        binding.btnStartFilter.setOnClickListener {
            startFilterFromForm()
        }

        binding.btnBackToResults.setOnClickListener {
            clearFocusAndHideKeyboard()
            viewModel.showConfigForce = false
            renderUiState(lastSessionState)
        }
    }

    private fun updateAdvancedSectionVisibility() {
        val expanded = viewModel.advancedExpanded
        binding.llAdvanced.visibility = if (expanded) View.VISIBLE else View.GONE
        val arrow = if (expanded) "▾ " else "▸ "
        binding.tvToggleAdvanced.text = arrow + getString(R.string.similarity_filter_advanced)
    }

    private fun importContentFromUri(uri: Uri) {
        lifecycleScope.launch {
            try {
                val (text, truncated) = withContext(IO) {
                    val rawBytes = readBoundedBytes(uri, MAX_IMPORT_BYTES)
                    if (rawBytes.isEmpty()) return@withContext "" to false
                    val truncatedByBytes = rawBytes.size > MAX_IMPORT_BYTES
                    val effectiveBytes = if (truncatedByBytes) {
                        rawBytes.copyOf(MAX_IMPORT_BYTES)
                    } else {
                        rawBytes
                    }
                    val probeLen = minOf(effectiveBytes.size, ENCODING_PROBE_BYTES)
                    val probeBytes = if (probeLen == effectiveBytes.size) {
                        effectiveBytes
                    } else {
                        effectiveBytes.copyOf(probeLen)
                    }
                    val detectedEnc = EncodingDetect.getEncode(probeBytes)
                    val charset = runCatching { Charset.forName(detectedEnc) }
                        .getOrDefault(Charsets.UTF_8)
                    var decoded = String(effectiveBytes, charset).removePrefix("\uFEFF")
                    if (truncatedByBytes && decoded.endsWith('\uFFFD')) {
                        decoded = decoded.dropLast(1)
                    }
                    val truncatedByChars = decoded.length > SourceSimilarityFilterConfig.MAX_CONTENT_CHARS
                    if (truncatedByChars) {
                        decoded = decoded.substring(0, SourceSimilarityFilterConfig.MAX_CONTENT_CHARS)
                    }
                    decoded to (truncatedByBytes || truncatedByChars)
                }
                if (text.isBlank()) {
                    toastOnUi("文件内容为空")
                    return@launch
                }
                binding.etContent.setText(text)
                if (truncated) {
                    toastOnUi("文件较大，已导入前 ${text.length} 字符")
                } else {
                    toastOnUi("已导入 ${text.length} 字符")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toastOnUi("读取文件失败: ${e.localizedMessage}")
            }
        }
    }

    private fun readBoundedBytes(uri: Uri, maxBytes: Int): ByteArray {
        val limit = maxBytes + 1
        return uri.inputStream(this).getOrThrow().use { input ->
            val out = ByteArrayOutputStream(minOf(limit, 32 * 1024))
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (total < limit) {
                val toRead = minOf(buffer.size, limit - total)
                val read = input.read(buffer, 0, toRead)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
            out.toByteArray()
        }
    }

    private fun loadDraftIntoFormAsync() {
        lifecycleScope.launch {
            val draft = withContext(IO) { SourceSimilarityFilterConfig.loadDraft() }
            binding.etBookName.setText(draft.bookName)
            binding.etAuthor.setText(draft.author)
            binding.etChapterTitle.setText(draft.chapterTitle)
            binding.etContent.setText(draft.rawContent)
            binding.cbIncremental.isChecked = draft.incrementalOnly
            binding.etMinSimilarity.setText(draft.minSimilarity.toString())
            binding.etMinLengthRatio.setText(draft.minLengthRatio.toString())
            binding.etMaxLengthRatio.setText(draft.maxLengthRatio.toString())
            binding.etTimeoutSec.setText(draft.timeoutSeconds.toString())
            binding.etConcurrency.setText(draft.concurrency.toString())
            binding.etPerHostLimit.setText(draft.perHostLimit.toString())
            scheduleContentStatsUpdate()
        }
    }

    private fun bindScopeSpinner(preserveSelection: Boolean = false) {
        val previousScope = if (preserveSelection) {
            scopeOptions.getOrNull(binding.spScope.selectedItemPosition)
        } else {
            null
        }
        val preselected = viewModel.preselectedTextSources
        scopeOptions = buildList {
            if (preselected != null) add(SimilarityFilterScope.SELECTED_TEXT)
            add(SimilarityFilterScope.ALL_TEXT)
            add(SimilarityFilterScope.ENABLED_TEXT)
            add(SimilarityFilterScope.DISABLED_TEXT)
        }
        val scopeLabels = scopeOptions.map { scope ->
            when (scope) {
                SimilarityFilterScope.SELECTED_TEXT ->
                    getString(R.string.similarity_filter_scope_selected, preselected?.size ?: 0)
                SimilarityFilterScope.ALL_TEXT ->
                    getString(R.string.similarity_filter_scope_all)
                SimilarityFilterScope.ENABLED_TEXT ->
                    getString(R.string.similarity_filter_scope_enabled)
                SimilarityFilterScope.DISABLED_TEXT ->
                    getString(R.string.similarity_filter_scope_disabled)
            }
        }
        binding.spScope.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            scopeLabels,
        )
        if (previousScope != null) {
            val restoredIndex = scopeOptions.indexOf(previousScope)
            if (restoredIndex >= 0) {
                binding.spScope.setSelection(restoredIndex, false)
            }
        }
    }

    private fun updateNonTextSelectionBanner() {
        if (viewModel.skippedNonTextFromSelection > 0) {
            binding.tvSkippedNonTextBanner.text = getString(
                R.string.similarity_filter_skipped_non_text,
                viewModel.skippedNonTextFromSelection,
            )
            binding.tvSkippedNonTextBanner.visible()
        } else {
            binding.tvSkippedNonTextBanner.gone()
        }
    }

    private fun setupResultViews() {
        binding.rvResults.addItemDecoration(VerticalDivider(this))
        binding.rvResults.adapter = adapter

        if (viewModel.resultSearchQuery.isNotEmpty()) {
            binding.etResultSearch.setText(viewModel.resultSearchQuery)
            binding.tvClearResultSearch.visible()
        }
        binding.etResultSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim().orEmpty()
                binding.tvClearResultSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                if (viewModel.resultSearchQuery != query) {
                    viewModel.resultSearchQuery = query
                    refreshResultList()
                }
            }
        })
        binding.etResultSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                v.hideSoftInput()
                v.clearFocus()
                true
            } else {
                false
            }
        }
        binding.tvClearResultSearch.setOnClickListener {
            binding.etResultSearch.setText("")
            binding.etResultSearch.clearFocus()
            binding.etResultSearch.hideSoftInput()
        }

        val filterChips: List<Pair<View, SimilarityResultFilter>> = listOf(
            binding.chipAll to SimilarityResultFilter.ALL,
            binding.chipRecommendKeep to SimilarityResultFilter.RECOMMEND_KEEP,
            binding.chipRecommendDisable to SimilarityResultFilter.RECOMMEND_DISABLE,
            binding.chipRecommendDelete to SimilarityResultFilter.RECOMMEND_DELETE,
            binding.chipPassed to SimilarityResultFilter.PASSED,
            binding.chipBookNotFound to SimilarityResultFilter.BOOK_NOT_FOUND,
            binding.chipChapterNotFound to SimilarityResultFilter.CHAPTER_NOT_FOUND,
            binding.chipLengthMismatch to SimilarityResultFilter.LENGTH_MISMATCH,
            binding.chipLowSimilarity to SimilarityResultFilter.LOW_SIMILARITY,
            binding.chipNetworkError to SimilarityResultFilter.NETWORK_OR_ERROR,
            binding.chipUnsupported to SimilarityResultFilter.UNSUPPORTED_NO_SEARCH,
        )

        fun updateFilterChipSelection() {
            filterChips.forEach { (view, filter) ->
                view.isSelected = filter == viewModel.activeFilter
            }
        }
        updateFilterChipSelection()

        filterChips.forEach { (view, filter) ->
            view.setOnClickListener {
                if (viewModel.activeFilter != filter) {
                    viewModel.activeFilter = filter
                    updateFilterChipSelection()
                    refreshResultList()
                }
            }
        }

        binding.btnStopOrReconfig.setOnClickListener {
            if (lastSessionState.running) {
                SourceSimilarityFilterManager.stop(this)
            } else {
                clearFocusAndHideKeyboard()
                viewModel.showConfigForce = true
                bindScopeSpinner(preserveSelection = true)
                renderUiState(lastSessionState)
            }
        }

        binding.tvSelectDupSources.setOnClickListener {
            val result = viewModel.selectDuplicatePassedSources(lastSessionState.results)
            val skipNotes = buildList {
                if (result.skippedProtected > 0) add("${result.skippedProtected} 个书架在用/需登录源")
                if (result.skippedKeepAvailable > 0) add("${result.skippedKeepAvailable} 个每组最后可用源")
                if (result.skippedCrossSiteAdvisory > 0) add("${result.skippedCrossSiteAdvisory} 个跨站/共用搜索域待复核源")
            }
            val skipSuffix = if (skipNotes.isNotEmpty()) "（已跳过 ${skipNotes.joinToString("、")}）" else ""
            val msg = when {
                result.added > 0 ->
                    "已勾选 ${result.added} 个同站重复源$skipSuffix"
                result.totalEligible > 0 ->
                    "所有可自动勾选的同站重复源均已勾选$skipSuffix"
                skipNotes.isNotEmpty() ->
                    "未自动勾选重复源$skipSuffix，可按需手动选择"
                else ->
                    "暂无可勾选的重复源"
            }
            toastOnUi(msg)
        }

        binding.tvSelectTabAll.setOnClickListener {
            viewModel.toggleSelectAllVisible(visibleItemsForCurrentTab())
        }

        binding.tvClearSelection.setOnClickListener {
            viewModel.clearActionSelection()
        }

        binding.btnDisableSelected.setOnClickListener {
            confirmDisableSelected()
        }

        binding.btnDeleteOnly.setOnClickListener {
            confirmDeleteOnly()
        }

        binding.btnDeleteBlacklist.setOnClickListener {
            confirmDeleteAndBlacklist()
        }
    }

    private fun clearFocusAndHideKeyboard() {
        currentFocus?.hideSoftInput()
        binding.etResultSearch.clearFocus()
        binding.root.requestFocus()
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            appDb.bookDao.flowBookshelfSourceOrigins()
                .map { origins -> origins.groupingBy { it }.eachCount() }
                .distinctUntilChanged()
                .flowOn(IO)
                .flowWithLifecycle(lifecycle)
                .collect { counts ->
                    viewModel.updateBookshelfCounts(
                        counts = counts,
                        sessionId = lastSessionState.sessionId,
                        currentResults = lastSessionState.results,
                        finished = lastSessionState.finished,
                    )
                    adapter.updateSelectionAndBadges(viewModel.selectedActionUrls.value, counts)
                }
        }

        lifecycleScope.launch {
            viewModel.selectedActionUrls
                .flowWithLifecycle(lifecycle)
                .collect { selected ->
                    adapter.updateSelectionAndBadges(selected, viewModel.bookshelfCounts.value)
                    updateActionButtons(selected)
                }
        }

        lifecycleScope.launch {
            viewModel.actionInProgress
                .flowWithLifecycle(lifecycle)
                .collect {
                    updateActionButtons(viewModel.selectedActionUrls.value)
                }
        }

        lifecycleScope.launch {
            SourceSimilarityFilterManager.state
                .flowWithLifecycle(lifecycle)
                .collect { state ->
                    lastSessionState = state
                    if (state.sessionId > 0L) {
                        viewModel.syncDefaultSelections(
                            sessionId = state.sessionId,
                            results = state.results,
                            finished = state.finished,
                        )
                    }
                    renderUiState(state)
                }
        }
    }

    private fun scheduleContentStatsUpdate() {
        val raw = binding.etContent.text?.toString().orEmpty()
        val chapterTitle = binding.etChapterTitle.text?.toString().orEmpty()
        statsJob?.cancel()
        statsJob = lifecycleScope.launch {
            delay(250L)
            val cleanLen = withContext(Dispatchers.Default) {
                ContentNormalizer.normalize(raw, chapterTitle).cleanLength
            }
            binding.tvContentStats.text = "原文 ${raw.length} 字符 · 有效 $cleanLen 字"
        }
    }

    private fun startFilterFromForm() {
        val bookName = binding.etBookName.text?.toString()?.trim().orEmpty()
        val author = binding.etAuthor.text?.toString()?.trim().orEmpty()
        val chapterTitle = binding.etChapterTitle.text?.toString()?.trim().orEmpty()
        val rawContent = binding.etContent.text?.toString().orEmpty()

        if (bookName.isEmpty()) {
            toastOnUi("请输入书名")
            return
        }
        if (chapterTitle.isEmpty()) {
            toastOnUi("请输入章节名")
            return
        }

        val minSim = binding.etMinSimilarity.text?.toString()?.toFloatOrNull()
            ?.coerceIn(0.10f, 0.99f) ?: TextSimilarity.DEFAULT_MIN_SIMILARITY
        val minRatio = binding.etMinLengthRatio.text?.toString()?.toFloatOrNull()
            ?.coerceIn(0.05f, 1.0f) ?: TextSimilarity.DEFAULT_MIN_LENGTH_RATIO
        val maxRatio = binding.etMaxLengthRatio.text?.toString()?.toFloatOrNull()
            ?.coerceIn(minRatio + 0.1f, 10.0f) ?: TextSimilarity.DEFAULT_MAX_LENGTH_RATIO
        val timeoutSec = binding.etTimeoutSec.text?.toString()?.toIntOrNull()
            ?.coerceIn(5, 180) ?: SourceSimilarityFilterConfig.DEFAULT_TIMEOUT_SECONDS
        val concurrency = binding.etConcurrency.text?.toString()?.toIntOrNull()
            ?.coerceIn(1, 32) ?: SourceSimilarityFilterConfig.defaultConcurrency()
        val perHostLimit = binding.etPerHostLimit.text?.toString()?.toIntOrNull()
            ?.coerceIn(1, 8) ?: SourceSimilarityFilterConfig.DEFAULT_PER_HOST_LIMIT

        val selectedScope = scopeOptions.getOrElse(binding.spScope.selectedItemPosition) {
            SimilarityFilterScope.ALL_TEXT
        }
        clearFocusAndHideKeyboard()
        binding.btnStartFilter.isEnabled = false
        binding.btnStartFilter.alpha = 0.45f
        lifecycleScope.launch {
            val validationError = withContext(Dispatchers.Default) {
                validateBenchmarkInputs(
                    bookName = bookName,
                    chapterTitle = chapterTitle,
                    rawContent = rawContent,
                )
            }
            if (validationError != null) {
                binding.btnStartFilter.isEnabled = true
                binding.btnStartFilter.alpha = 1f
                val message = when (validationError) {
                    BenchmarkValidationError.EMPTY_BOOK_NAME -> "请输入书名"
                    BenchmarkValidationError.INVALID_BOOK_NAME -> "书名缺少有效文字，无法匹配搜索结果"
                    BenchmarkValidationError.EMPTY_CHAPTER_TITLE -> "请输入章节名"
                    BenchmarkValidationError.INVALID_CHAPTER_TITLE -> "章节名缺少有效文字或章号，无法定位目录"
                    BenchmarkValidationError.CONTENT_TOO_SHORT -> "基准正文有效字数过少（至少 20 字）"
                }
                toastOnUi(message)
                return@launch
            }
            val benchmark = SimilarityFilterBenchmark(
                bookName = bookName,
                author = author,
                chapterTitle = chapterTitle,
                rawContent = rawContent,
                minLengthRatio = minRatio,
                maxLengthRatio = maxRatio,
                minSimilarity = minSim,
                timeoutSeconds = timeoutSec,
                concurrency = concurrency,
                perHostLimit = perHostLimit,
                incrementalOnly = binding.cbIncremental.isChecked,
            )
            viewModel.resolveTargetsAndStart(
                scope = selectedScope,
                onPrepared = { targets, skippedNonText ->
                    if (targets.isEmpty()) {
                        toastOnUi("当前范围内没有可过滤的文本书源")
                        return@resolveTargetsAndStart
                    }
                    try {
                        val started = SourceSimilarityFilterManager.start(
                            context = this@SourceSimilarityFilterActivity,
                            benchmark = benchmark,
                            targets = targets,
                            skippedNonTextCount = skippedNonText,
                        )
                        if (started) {
                            viewModel.resultSearchQuery = ""
                            if (!binding.etResultSearch.text.isNullOrEmpty()) {
                                binding.etResultSearch.setText("")
                            }
                            viewModel.showConfigForce = false
                        } else {
                            toastOnUi(getString(R.string.similarity_filter_already_running))
                        }
                    } catch (e: Exception) {
                        toastOnUi("启动过滤服务失败: ${e.localizedMessage}")
                    }
                },
                onError = {
                    toastOnUi("加载书源列表失败: ${it.localizedMessage}")
                },
                onFinally = {
                    binding.btnStartFilter.isEnabled = true
                    binding.btnStartFilter.alpha = 1f
                },
            )
        }
    }

    private fun renderUiState(state: SimilarityFilterSessionState) {
        runningBackCallback.isEnabled = state.running
        val showResults = state.running || (state.finished && !viewModel.showConfigForce)
        if (lastShowingResults != showResults) {
            lastShowingResults = showResults
            clearFocusAndHideKeyboard()
        }

        if (showResults) {
            binding.svConfig.gone()
            binding.llResultsContainer.visible()
        } else {
            binding.svConfig.visible()
            binding.llResultsContainer.gone()
            if (state.finished && state.results.isNotEmpty()) {
                binding.btnBackToResults.text = getString(
                    R.string.similarity_filter_back_to_results,
                    state.results.size,
                )
                binding.btnBackToResults.visible()
            } else {
                binding.btnBackToResults.gone()
            }
            if (viewModel.skippedNonTextFromSelection > 0) {
                updateNonTextSelectionBanner()
            } else {
                binding.tvSkippedNonTextBanner.gone()
            }
            return
        }

        if (state.skippedNonTextCount > 0) {
            binding.tvSkippedNonTextBanner.text = getString(
                R.string.similarity_filter_skipped_non_text,
                state.skippedNonTextCount,
            )
            binding.tvSkippedNonTextBanner.visible()
        } else {
            binding.tvSkippedNonTextBanner.gone()
        }

        binding.progressBar.max = state.totalCount.coerceAtLeast(1)
        binding.progressBar.progress = state.completedCount.coerceAtMost(binding.progressBar.max)

        if (state.running) {
            binding.tvProgressTitle.text = "正在过滤 (${state.completedCount}/${state.totalCount}) ${state.currentSourceName}"
            binding.btnStopOrReconfig.setText(R.string.similarity_filter_stop)
        } else if (state.cancelled) {
            binding.tvProgressTitle.text = "已停止（${state.completedCount}/${state.totalCount}）· 重新配置勾选「增量过滤」可续跑"
            binding.btnStopOrReconfig.setText(R.string.similarity_filter_reconfigure)
        } else {
            binding.tvProgressTitle.text = "过滤完成（${state.completedCount}/${state.totalCount}）"
            binding.btnStopOrReconfig.setText(R.string.similarity_filter_reconfigure)
        }

        val countsByStatus = state.results.groupingBy { it.status }.eachCount()
        val passed = countsByStatus[SimilarityFilterStatus.PASSED] ?: 0
        val noBook = countsByStatus[SimilarityFilterStatus.BOOK_NOT_FOUND] ?: 0
        val noChapter = countsByStatus[SimilarityFilterStatus.CHAPTER_NOT_FOUND] ?: 0
        val badLen = countsByStatus[SimilarityFilterStatus.LENGTH_MISMATCH] ?: 0
        val lowSim = countsByStatus[SimilarityFilterStatus.LOW_SIMILARITY] ?: 0
        val err = countsByStatus[SimilarityFilterStatus.NETWORK_OR_ERROR] ?: 0
        val noSearch = countsByStatus[SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH] ?: 0
        val keepCount = state.results.count { SimilarityResultFilter.RECOMMEND_KEEP.matches(it) }
        val dupCount = state.results.count { SimilarityResultFilter.RECOMMEND_DISABLE.matches(it) }
        val mismatchCount = state.results.count { SimilarityResultFilter.RECOMMEND_DELETE.matches(it) }

        binding.tvSummaryCounts.text = if (state.finished) {
            buildString {
                append("保留 $keepCount · 重复去重 $dupCount · 不符 $mismatchCount（通过 $passed · 异常 $err")
                if (noSearch > 0) {
                    append(" · 无搜索 $noSearch")
                }
                append("）")
            }
        } else {
            buildString {
                append("通过 $passed · 无书 $noBook · 缺章 $noChapter · 字数不符 $badLen · 相似度低 $lowSim · 异常 $err")
                if (noSearch > 0) {
                    append(" · 无搜索 $noSearch")
                }
            }
        }

        binding.chipAll.text = "全部(${state.results.size})"
        binding.chipRecommendKeep.text = "${getString(R.string.similarity_filter_group_keep)}($keepCount)"
        binding.chipRecommendDisable.text = "${getString(R.string.similarity_filter_group_disable)}($dupCount)"
        binding.chipRecommendDelete.text = "${getString(R.string.similarity_filter_group_delete)}($mismatchCount)"
        binding.chipPassed.text = "${SimilarityFilterStatus.PASSED.label(this)}($passed)"
        binding.chipBookNotFound.text = "${SimilarityFilterStatus.BOOK_NOT_FOUND.label(this)}($noBook)"
        binding.chipChapterNotFound.text = "${SimilarityFilterStatus.CHAPTER_NOT_FOUND.label(this)}($noChapter)"
        binding.chipLengthMismatch.text = "${SimilarityFilterStatus.LENGTH_MISMATCH.label(this)}($badLen)"
        binding.chipLowSimilarity.text = "${SimilarityFilterStatus.LOW_SIMILARITY.label(this)}($lowSim)"
        binding.chipNetworkError.text = "${SimilarityFilterStatus.NETWORK_OR_ERROR.label(this)}($err)"
        binding.chipUnsupported.text = "${SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH.label(this)}($noSearch)"

        refreshResultList()
    }

    private fun visibleItemsForCurrentTab(): List<SimilarityFilterItemResult> {
        val filter = viewModel.activeFilter
        val query = viewModel.resultSearchQuery.lowercase()
        return lastSessionState.results.filter { item ->
            if (!filter.matches(item)) return@filter false
            if (query.isEmpty()) return@filter true
            item.source.bookSourceName.lowercase().contains(query) ||
                item.source.bookSourceUrl.lowercase().contains(query) ||
                item.hostKey.lowercase().contains(query) ||
                item.matchedChapterTitle.lowercase().contains(query) ||
                item.duplicateHint.lowercase().contains(query)
        }
    }

    private fun filteredVisibleItems(): List<SimilarityFilterItemResult> {
        val visible = visibleItemsForCurrentTab()
        return when (viewModel.activeFilter) {
            SimilarityResultFilter.PASSED,
            SimilarityResultFilter.RECOMMEND_KEEP,
            SimilarityResultFilter.RECOMMEND_DISABLE -> {
                visible.sortedWith(
                    compareBy<SimilarityFilterItemResult> {
                        if (it.duplicateClusterId > 0) it.duplicateClusterId else Int.MAX_VALUE
                    }
                        .thenBy { it.isDuplicate }
                        .thenByDescending { it.source.enabled }
                        .thenByDescending { it.similarity }
                        .thenBy { it.respondTime }
                )
            }
            else -> visible
        }
    }

    private fun refreshResultList() {
        val visible = filteredVisibleItems()
        val hasDuplicates = lastSessionState.results.any {
            it.status == SimilarityFilterStatus.PASSED && it.isDuplicate
        }
        val showDupTools = !lastSessionState.running &&
            hasDuplicates &&
            (viewModel.activeFilter == SimilarityResultFilter.ALL ||
                viewModel.activeFilter == SimilarityResultFilter.PASSED ||
                viewModel.activeFilter == SimilarityResultFilter.RECOMMEND_DISABLE)
        binding.llPassedTools.visibility = if (showDupTools) View.VISIBLE else View.GONE
        if (visible.isEmpty()) {
            binding.tvEmptyResults.visible()
        } else {
            binding.tvEmptyResults.gone()
        }
        adapter.submitData(
            items = visible,
            selected = viewModel.selectedActionUrls.value,
            bookshelf = viewModel.bookshelfCounts.value,
        )
        updateActionButtons(viewModel.selectedActionUrls.value, visible)
    }

    private fun updateActionButtons(
        selected: Set<String>,
        visibleItems: List<SimilarityFilterItemResult> = visibleItemsForCurrentTab(),
    ) {
        val selectedCount = selected.size
        val isRunning = lastSessionState.running
        val isBusy = viewModel.actionInProgress.value
        val enabled = selectedCount > 0 && !isRunning && !isBusy

        val isFiltered = viewModel.activeFilter != SimilarityResultFilter.ALL ||
            viewModel.resultSearchQuery.isNotEmpty()
        binding.tvSelectedCount.text = if (isFiltered) {
            val visibleSelectedCount = visibleItems.count { it.source.bookSourceUrl in selected }
            getString(
                R.string.similarity_filter_selected_count_filtered,
                visibleSelectedCount,
                selectedCount,
            )
        } else {
            getString(R.string.similarity_filter_selected_count, selectedCount)
        }
        binding.tvClearSelection.visibility =
            if (selectedCount > 0 && !isRunning && !isBusy) View.VISIBLE else View.GONE

        val hasVisible = visibleItems.isNotEmpty()
        val allVisibleSelected = hasVisible &&
            visibleItems.all { it.source.bookSourceUrl in selected }
        binding.tvSelectTabAll.isEnabled = hasVisible && !isBusy
        binding.tvSelectTabAll.alpha = if (hasVisible && !isBusy) 1f else 0.45f
        binding.tvSelectTabAll.setText(
            if (allVisibleSelected) R.string.un_select_all else R.string.select_all
        )

        if (isRunning) {
            binding.tvRunningActionHint.visible()
            binding.llActionButtons.gone()
        } else {
            binding.tvRunningActionHint.gone()
            binding.llActionButtons.visible()
        }

        binding.btnDisableSelected.isEnabled = enabled
        binding.btnDeleteOnly.isEnabled = enabled
        binding.btnDeleteBlacklist.isEnabled = enabled
        binding.btnDeleteBlacklist.alpha = if (enabled) 1f else 0.45f
    }

    private fun buildSelectionBreakdown(targets: List<ConfirmedBatchActionTarget>): String {
        val counts = targets.groupingBy { it.status }.eachCount()
        val parts = SimilarityFilterStatus.entries.mapNotNull { status ->
            val count = counts[status] ?: 0
            if (count > 0) "${status.label(this)} $count" else null
        }
        return if (parts.isEmpty()) "" else "\n包含：${parts.joinToString(" · ")}"
    }

    private fun buildDeleteRiskWarnings(
        snapshot: ConfirmedBatchActionSnapshot,
        allResults: List<SimilarityFilterItemResult>,
        includeLoginAndPassed: Boolean = true,
    ): String {
        val targets = snapshot.targets
        val shelfCounts = viewModel.bookshelfCounts.value
        val inShelfCount = targets.count { (shelfCounts[it.bookSourceUrl] ?: 0) > 0 }
        val depletedClusterCount = countDepletedEnabledClusters(allResults, snapshot.targetUrls)
        val loginCount = if (includeLoginAndPassed) targets.count { it.hasLoginUrl } else 0
        val passedKeepCount = if (includeLoginAndPassed) {
            targets.count { it.status == SimilarityFilterStatus.PASSED && !it.isDuplicate }
        } else {
            0
        }
        val passedDupCount = if (includeLoginAndPassed) {
            targets.count { it.status == SimilarityFilterStatus.PASSED && it.isDuplicate }
        } else {
            0
        }
        val warnings = buildList {
            if (inShelfCount > 0) {
                add("⚠️ 注意：包含 $inShelfCount 个书架书籍正在使用的书源！")
            }
            if (depletedClusterCount > 0) {
                add("⚠️ 注意：有 $depletedClusterCount 个通过聚类在本次操作后将没有剩余启用书源！")
            }
            if (loginCount > 0) {
                add("⚠️ 注意：包含 $loginCount 个需要登录的书源。")
            }
            if (passedKeepCount > 0) {
                add("⚠️ 注意：包含 $passedKeepCount 个已通过校验的聚类保留最佳源！")
            }
            if (passedDupCount > 0) {
                add("⚠️ 注意：包含 $passedDupCount 个已通过校验的重复源（建议仅禁用而非删除）。")
            }
        }
        return if (warnings.isEmpty()) "" else "\n\n" + warnings.joinToString("\n")
    }

    private fun handleBatchScopeChanged(
        expectedSessionId: Long,
        reopenConfirm: () -> Unit,
    ) {
        toastOnUi("待操作书源范围已变化，请核对勾选后重新确认")
        if (!lastSessionState.running &&
            lastSessionState.sessionId == expectedSessionId &&
            viewModel.selectedActionUrls.value.isNotEmpty()
        ) {
            reopenConfirm()
        }
    }

    private fun confirmDisableSelected() {
        if (lastSessionState.running || viewModel.actionInProgress.value) return
        val sessionSnapshotState = lastSessionState
        val snapshot = viewModel.captureBatchActionSnapshot(sessionSnapshotState) ?: return

        val message = buildString {
            append("将禁用已勾选的 ${snapshot.targets.size} 个书源（不会删除，也不会加入黑名单）。")
            append(buildSelectionBreakdown(snapshot.targets))
            append(
                buildDeleteRiskWarnings(
                    snapshot = snapshot,
                    allResults = sessionSnapshotState.results,
                    includeLoginAndPassed = false,
                )
            )
        }

        alert(title = "确认仅禁用书源", message = message) {
            positiveButton("确认仅禁用") {
                viewModel.disableSelected(
                    snapshot = snapshot,
                    onScopeChanged = {
                        handleBatchScopeChanged(snapshot.sessionId, ::confirmDisableSelected)
                    },
                    onDone = { result ->
                        toastOnUi(formatBatchActionToast("禁用", result))
                    },
                    onError = { toastOnUi("禁用书源失败: ${it.localizedMessage}") },
                )
            }
            noButton()
        }
    }

    private fun confirmDeleteOnly() {
        if (lastSessionState.running || viewModel.actionInProgress.value) return
        val sessionSnapshotState = lastSessionState
        val snapshot = viewModel.captureBatchActionSnapshot(sessionSnapshotState) ?: return

        val message = buildString {
            append("确定删除已勾选的 ${snapshot.targets.size} 个书源吗？")
            append(buildSelectionBreakdown(snapshot.targets))
            append("\n\n仅从本地书源列表删除，不会加入黑名单，后续导入时仍可正常恢复。")
            append(
                buildDeleteRiskWarnings(
                    snapshot = snapshot,
                    allResults = sessionSnapshotState.results,
                )
            )
        }

        alert(title = "确认仅删除书源", message = message) {
            positiveButton("确认仅删除") {
                viewModel.deleteSelectedOnly(
                    snapshot = snapshot,
                    onScopeChanged = {
                        handleBatchScopeChanged(snapshot.sessionId, ::confirmDeleteOnly)
                    },
                    onDone = { result ->
                        toastOnUi(formatBatchActionToast("删除", result))
                    },
                    onError = { toastOnUi("删除书源失败: ${it.localizedMessage}") },
                )
            }
            noButton()
        }
    }

    private fun confirmDeleteAndBlacklist() {
        if (lastSessionState.running || viewModel.actionInProgress.value) return
        val sessionSnapshotState = lastSessionState
        val snapshot = viewModel.captureBatchActionSnapshot(sessionSnapshotState) ?: return

        val message = buildString {
            append("确定删除已勾选的 ${snapshot.targets.size} 个书源并加入黑名单吗？")
            append(buildSelectionBreakdown(snapshot.targets))
            append("\n\n加入黑名单后，后续一键导入或订阅更新时将自动跳过这些书源（你仍可在导入弹窗中手动勾选恢复，或在黑名单管理页移除）。")
            append(
                buildDeleteRiskWarnings(
                    snapshot = snapshot,
                    allResults = sessionSnapshotState.results,
                )
            )
        }

        alert(title = "确认删除并加入黑名单", message = message) {
            positiveButton("确认删除并加黑") {
                viewModel.deleteAndBlacklistSelected(
                    snapshot = snapshot,
                    onScopeChanged = {
                        handleBatchScopeChanged(snapshot.sessionId, ::confirmDeleteAndBlacklist)
                    },
                    onDone = { result ->
                        toastOnUi(formatBatchActionToast("删除并拉黑", result))
                    },
                    onError = { toastOnUi("删除并拉黑失败: ${it.localizedMessage}") },
                )
            }
            noButton()
        }
    }

    private fun formatBatchActionToast(
        actionLabel: String,
        result: RevisionCheckedBatchResult,
    ): String {
        val conflictNote = if (result.skippedBlacklistConflictCount > 0) {
            "，其中 ${result.skippedBlacklistConflictCount} 个因存在同键保留源已跳过加黑"
        } else {
            ""
        }
        return when {
            result.skippedCount == 0 ->
                "已$actionLabel ${result.succeededCount} 个书源$conflictNote"
            result.succeededCount == 0 ->
                "未$actionLabel 书源，已跳过 ${result.skippedCount} 个已变更、无有效版本或不存在的书源，请重新过滤"
            else ->
                "已$actionLabel ${result.succeededCount} 个书源$conflictNote，已跳过 ${result.skippedCount} 个已变更、无有效版本或不存在的书源，请重新过滤"
        }
    }

    override fun onToggleSelection(url: String, checked: Boolean) {
        viewModel.toggleActionSelection(url, checked)
    }

    override fun onItemClick(item: SimilarityFilterItemResult) {
        val dialogBinding = DialogSimilarityContentCompareBinding.inflate(layoutInflater)
        val statusLabel = item.status.label(this)
        dialogBinding.tvCompareHeader.text =
            "${item.source.bookSourceName} · ${item.matchedChapterTitle.ifBlank { statusLabel }}"
        dialogBinding.tvCompareMetrics.text = when (item.status) {
            SimilarityFilterStatus.PASSED,
            SimilarityFilterStatus.LOW_SIMILARITY -> buildString {
                append("综合相似度 ${(item.similarity * 100f).toInt()}%")
                append("（双向重合 ${(item.jaccard * 100f).toInt()}% / 包含率 ${(item.containment * 100f).toInt()}%）\n")
                append("字数 ${item.candidateCleanLength}/${item.benchmarkCleanLength}")
                append(String.format(" (%.2fx)", item.lengthRatio))
                append(" · 耗时 ${item.respondTime}ms")
                if (item.status == SimilarityFilterStatus.PASSED && item.duplicateClusterSize > 1) {
                    append("\n聚类 #${item.duplicateClusterId} · ")
                    if (item.isDuplicate) {
                        append(item.duplicateHint)
                    } else {
                        append(getString(R.string.similarity_filter_cluster_best_badge, item.duplicateClusterSize))
                    }
                }
            }
            SimilarityFilterStatus.LENGTH_MISMATCH -> buildString {
                append("$statusLabel · 字数 ${item.candidateCleanLength}/${item.benchmarkCleanLength}")
                append(String.format(" (%.2fx)", item.lengthRatio))
                append(" · 耗时 ${item.respondTime}ms")
            }
            else -> buildString {
                append(statusLabel)
                if (item.candidateCleanLength > 0) {
                    append(" · 字数 ${item.candidateCleanLength}/${item.benchmarkCleanLength}")
                    append(String.format(" (%.2fx)", item.lengthRatio))
                    if (item.similarity > 0f) {
                        append(" · 相似度 ${(item.similarity * 100f).toInt()}%")
                    }
                }
                if (item.respondTime > 0L) {
                    append(" · 耗时 ${item.respondTime}ms")
                }
                if (item.detail.isNotBlank()) {
                    append("\n${item.detail}")
                }
            }
        }
        val candidateText = item.contentPreview.ifBlank { "（无抓取正文：${item.detail.ifBlank { statusLabel }}）" }
        val benchmarkText = lastSessionState.benchmark?.normalizedContent?.bodyWithoutTitle
            ?.take(2000)
            ?.ifBlank { lastSessionState.benchmark?.rawContent?.take(2000) }
            .orEmpty()

        fun updateTabHighlight(showCandidate: Boolean) {
            dialogBinding.tvCompareBody.text = if (showCandidate) {
                candidateText
            } else {
                benchmarkText.ifBlank { "（无基准正文）" }
            }
            dialogBinding.svCompareBody.scrollTo(0, 0)
            dialogBinding.btnShowCandidate.isSelected = showCandidate
            dialogBinding.btnShowBenchmark.isSelected = !showCandidate
        }

        updateTabHighlight(showCandidate = true)
        dialogBinding.btnShowCandidate.setOnClickListener { updateTabHighlight(true) }
        dialogBinding.btnShowBenchmark.setOnClickListener { updateTabHighlight(false) }

        val sourceUrl = item.source.bookSourceUrl
        val openedSessionId = lastSessionState.sessionId
        val isSelected = sourceUrl in viewModel.selectedActionUrls.value
        alert(titleResource = R.string.similarity_filter_compare_title) {
            customView { dialogBinding.root }
            neutralButton(if (isSelected) "取消勾选" else "勾选此源") {
                if (lastSessionState.sessionId == openedSessionId &&
                    lastSessionState.results.any { it.source.bookSourceUrl == sourceUrl }
                ) {
                    viewModel.toggleActionSelection(sourceUrl, !isSelected)
                }
            }
            okButton()
        }
    }

    companion object {
        private const val EXTRA_SELECTED_SOURCES_KEY = "selectedSourcesKey"
        private const val EXTRA_PREFILL_FROM_DRAFT = "prefillFromDraft"
        private const val MAX_IMPORT_BYTES = 256 * 1024
        private const val ENCODING_PROBE_BYTES = 16 * 1024

        fun start(context: Context, selectedSources: List<BookSourcePart>? = null) {
            val key = selectedSources?.let { IntentData.put(it) }
            context.startActivity<SourceSimilarityFilterActivity> {
                if (key != null) {
                    putExtra(EXTRA_SELECTED_SOURCES_KEY, key)
                }
            }
        }

        /** 调用方应已在 IO 线程调用 SourceSimilarityFilterConfig.savePrefillDraft(...) 后再调用此方法。 */
        fun startFromSavedDraft(context: Context) {
            context.startActivity<SourceSimilarityFilterActivity> {
                putExtra(EXTRA_PREFILL_FROM_DRAFT, true)
            }
        }
    }
}
