package io.legado.app.ui.config

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.tabs.TabLayout
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.databinding.DialogAiProofreadConfigBinding
import io.legado.app.help.ai.AiProofreadClient
import io.legado.app.help.ai.AiProofreadConfig
import io.legado.app.help.ai.AiProofreadProtocol
import io.legado.app.help.ai.AiProofreadProvider
import io.legado.app.help.ai.AiProofreadSettings
import io.legado.app.help.ai.AiProofreadTaskManager
import io.legado.app.lib.dialogs.selector
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.utils.dpToPx
import io.legado.app.utils.setLayout
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.views.onClick

/**
 * AI 校对配置弹窗：
 * - 拆分为「供应商」与「校对设置」两个页签，避免单页堆叠拥挤
 * - 支持多供应商切换/新增/删除、自动拉取与关键词搜索选择模型
 */
class AiProofreadConfigDialog : BaseDialogFragment(R.layout.dialog_ai_proofread_config) {

    companion object {
        private const val TAB_PROVIDER = 0
        private const val TAB_BEHAVIOR = 1

        private fun isNonChatModel(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return lower.contains("embed") ||
                lower.contains("rerank") ||
                lower.contains("whisper") ||
                lower.contains("tts") ||
                lower.contains("moderation")
        }
    }

    private val binding by viewBinding(DialogAiProofreadConfigBinding::bind)
    private val providers = ArrayList<AiProofreadProvider>()
    private val modelsCache = HashMap<String, List<String>>()
    private var selectedIndex = 0
    private var fetchModelsJob: Job? = null
    private var suppressSwitchConfirm = false
    private var isBindingForm = false
    private var initialTargetHost: String = ""

    override fun onStart() {
        super.onStart()
        setLayout(0.94f, 0.86f)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.toolBar.setBackgroundColor(primaryColor)
        setupTabs()

        initialTargetHost = if (AiProofreadConfig.isConfigured) {
            AiProofreadProtocol.formatTargetHost(AiProofreadConfig.apiUrl)
        } else {
            ""
        }
        providers.clear()
        providers.addAll(AiProofreadConfig.getProviders())
        val activeId = AiProofreadConfig.activeProvider.id
        selectedIndex = providers.indexOfFirst { it.id == activeId }.coerceAtLeast(0)

        binding.run {
            suppressSwitchConfirm = true
            etPrevChapters.setText(AiProofreadConfig.previousChapterCount.toString())
            etMaxContextChars.setText(AiProofreadConfig.maxContextChars.toString())
            etMaxChunkChars.setText(AiProofreadConfig.maxChunkChars.toString())
            swAutoBackground.isChecked = AiProofreadConfig.autoBackground
            swAutoApply.isChecked = AiProofreadConfig.autoApply
            swIncludeContext.isChecked = AiProofreadConfig.includeContext
            swAutoExtractContext.isChecked = AiProofreadConfig.autoExtractContext
            swIncludeBookMemo.isChecked = AiProofreadConfig.includeBookMemo
            swExperimentalPatchMode.isChecked = AiProofreadConfig.experimentalPatchMode
            etCustomPrompt.setText(AiProofreadConfig.customPrompt)
            suppressSwitchConfirm = false

            updateContextOptionsState()
            setupConsentSwitches()
            setupLivePreviews()
            bindCurrentProvider()
            updateAutomationStatusPreview()
            updateContextScopePreview()
            updateChunkStrategyPreview()

            tvProviderSelector.onClick {
                saveCurrentFormToProvider()
                val items = providers.mapIndexed { idx, p ->
                    val prefix = if (idx == selectedIndex) "✓ " else ""
                    "$prefix${p.displayName} (${p.model})"
                }
                requireContext().selector(
                    title = getString(R.string.ai_proofread_provider_select),
                    items = items,
                ) { _, index ->
                    if (index in providers.indices) {
                        selectedIndex = index
                        bindCurrentProvider()
                    }
                }
            }

            tvAddProvider.onClick {
                saveCurrentFormToProvider()
                val newProvider = AiProofreadProvider(
                    name = getString(R.string.ai_proofread_provider_default_new, providers.size + 1),
                    apiUrl = "",
                    apiKey = "",
                    model = "",
                    timeoutSeconds = AiProofreadConfig.DEFAULT_TIMEOUT_SECONDS,
                    disableThinking = true,
                )
                providers.add(newProvider)
                selectedIndex = providers.lastIndex
                bindCurrentProvider()
            }

            tvDeleteProvider.onClick {
                if (providers.size <= 1) {
                    toastOnUi(R.string.ai_proofread_provider_keep_one)
                    return@onClick
                }
                providers.removeAt(selectedIndex)
                selectedIndex = selectedIndex.coerceIn(0, providers.lastIndex)
                bindCurrentProvider()
            }

            tvFetchModels.onClick {
                val apiUrl = etApiUrl.text?.toString()?.trim().orEmpty()
                val apiKey = etApiKey.text?.toString()?.trim().orEmpty()
                if (apiUrl.isBlank()) {
                    toastOnUi(R.string.ai_proofread_api_url_empty)
                    return@onClick
                }
                val cacheKey = modelCacheKey(apiUrl, apiKey)
                val cached = modelsCache[cacheKey]
                if (!cached.isNullOrEmpty()) {
                    showModelSelector(cached, apiUrl, apiKey)
                } else {
                    fetchModelsFor(apiUrl, apiKey, silent = false, openSelector = true)
                }
            }

            tvTest.onClick {
                val settings = collectCurrentSettings(validate = true) ?: return@onClick
                tvTest.isEnabled = false
                toastOnUi(R.string.ai_proofread_testing)
                viewLifecycleOwner.lifecycleScope.launch {
                    val result = runCatching {
                        withContext(IO) { AiProofreadClient.testConnection(settings) }
                    }
                    withContext(Main) {
                        tvTest.isEnabled = true
                        result.onSuccess { reply ->
                            toastOnUi(getString(R.string.ai_proofread_test_success, reply))
                        }.onFailure { err ->
                            toastOnUi(
                                getString(
                                    R.string.ai_proofread_test_failed,
                                    err.localizedMessage ?: err.javaClass.simpleName
                                )
                            )
                        }
                    }
                }
            }

            tvCancel.onClick {
                dismiss()
            }

            tvOk.onClick {
                val settings = collectCurrentSettings(validate = true) ?: return@onClick
                val newHost = AiProofreadProtocol.formatTargetHost(settings.apiUrl)
                if (initialTargetHost.isNotBlank() &&
                    initialTargetHost != newHost &&
                    (settings.autoBackground || settings.includeContext)
                ) {
                    val activeFlags = buildList {
                        if (settings.autoBackground) add(getString(R.string.ai_proofread_auto_background_title))
                        if (settings.includeContext) add(getString(R.string.ai_proofread_include_context_title))
                    }.joinToString(" / ")
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.ai_proofread_confirm_host_change_title)
                        .setMessage(
                            getString(
                                R.string.ai_proofread_confirm_host_change_msg,
                                initialTargetHost,
                                settings.model,
                                newHost,
                                activeFlags,
                            )
                        )
                        .setPositiveButton(R.string.ok) { _, _ ->
                            persistSettingsAndDismiss(settings)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                    return@onClick
                }
                persistSettingsAndDismiss(settings)
            }
        }
    }

    private fun persistSettingsAndDismiss(settings: AiProofreadSettings) {
        val wasAutoBackground = AiProofreadConfig.autoBackground
        saveCurrentFormToProvider()
        val activeProvider = providers[selectedIndex]
        AiProofreadConfig.saveProviders(providers, activeProvider.id)
        AiProofreadConfig.previousChapterCount = settings.previousChapterCount
        AiProofreadConfig.maxContextChars = settings.maxContextChars
        AiProofreadConfig.maxChunkChars = settings.maxChunkChars
        AiProofreadConfig.autoBackground = settings.autoBackground
        AiProofreadConfig.autoApply = settings.autoApply
        AiProofreadConfig.includeContext = settings.includeContext
        AiProofreadConfig.autoExtractContext = settings.autoExtractContext
        AiProofreadConfig.includeBookMemo = settings.includeBookMemo
        AiProofreadConfig.experimentalPatchMode = settings.experimentalPatchMode
        AiProofreadConfig.customPrompt = settings.customPrompt
        if (settings.autoBackground && !wasAutoBackground) {
            AiProofreadTaskManager.onBackgroundAutoEnabled()
        }
        AiProofreadConfig.notifyChanged()
        toastOnUi(R.string.ai_proofread_config_saved)
        dismiss()
    }

    private fun setupLivePreviews() = binding.run {
        val providerWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isBindingForm) updateProviderStatusPreview()
            }
        }
        etApiUrl.addTextChangedListener(providerWatcher)
        etApiKey.addTextChangedListener(providerWatcher)
        etModel.addTextChangedListener(providerWatcher)

        val contextWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isBindingForm) updateContextScopePreview()
            }
        }
        etPrevChapters.addTextChangedListener(contextWatcher)

        val chunkWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isBindingForm) updateChunkStrategyPreview()
            }
        }
        etMaxChunkChars.addTextChangedListener(chunkWatcher)
    }

    private fun updateProviderStatusPreview() = binding.run {
        val url = etApiUrl.text?.toString()?.trim().orEmpty()
        val key = etApiKey.text?.toString()?.trim().orEmpty()
        val model = etModel.text?.toString()?.trim().orEmpty()
        val isLocal = AiProofreadConfig.isLocalEndpoint(url)
        val ready = url.isNotBlank() && model.isNotBlank() && (key.isNotBlank() || isLocal)
        tvProviderStatus.text = getString(
            if (ready) R.string.ai_proofread_provider_status_ready else R.string.ai_proofread_provider_status_incomplete
        )
        tvProviderStatus.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (ready) R.color.success else R.color.secondaryText,
            )
        )
        tvEndpointHint.text = when {
            url.isBlank() -> getString(R.string.ai_proofread_endpoint_hint_empty)
            isLocal -> getString(R.string.ai_proofread_endpoint_hint_local)
            else -> getString(R.string.ai_proofread_endpoint_hint_remote)
        }
        updateFetchModelsButtonText(url, key)
    }

    private fun updateAutomationStatusPreview() = binding.run {
        val bg = swAutoBackground.isChecked
        val apply = swAutoApply.isChecked
        val statusRes = when {
            bg && apply -> R.string.ai_proofread_automation_bg_apply
            bg -> R.string.ai_proofread_automation_bg_only
            apply -> R.string.ai_proofread_automation_manual_apply
            else -> R.string.ai_proofread_automation_manual
        }
        tvAutomationStatus.text = getString(statusRes)
        tvAutomationStatus.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (bg || apply) R.color.success else R.color.secondaryText,
            )
        )
    }

    private fun updateContextScopePreview() = binding.run {
        tvContextScopePreview.text = describeSendingScope(
            includeContext = swIncludeContext.isChecked,
            autoExtract = swAutoExtractContext.isChecked,
            includeMemo = swIncludeBookMemo.isChecked,
        )
    }

    private fun updateChunkStrategyPreview() = binding.run {
        tvChunkStrategyHint.text = describeChunkStrategy()
    }

    private fun updateContextOptionsState() = binding.run {
        val enabled = swIncludeContext.isChecked
        llContextOptions.alpha = if (enabled) 1f else 0.45f
        swAutoExtractContext.isEnabled = enabled
        swIncludeBookMemo.isEnabled = enabled
        etPrevChapters.isEnabled = enabled
        etMaxContextChars.isEnabled = enabled
        updateContextScopePreview()
    }

    private fun setupConsentSwitches() = binding.run {
        swAutoBackground.setOnCheckedChangeListener { _, isChecked ->
            updateAutomationStatusPreview()
            if (suppressSwitchConfirm || !isChecked) return@setOnCheckedChangeListener
            val (model, host) = currentTargetModelAndHost()
            val message = getString(
                R.string.ai_proofread_confirm_bg_msg,
                model,
                host,
                describeSendingScope(
                    includeContext = swIncludeContext.isChecked,
                    autoExtract = swAutoExtractContext.isChecked,
                    includeMemo = swIncludeBookMemo.isChecked,
                ),
                describeChunkStrategy(),
            )
            showSwitchConfirmDialog(
                featureTitle = getString(R.string.ai_proofread_auto_background_title),
                message = message,
                onRevert = {
                    suppressSwitchConfirm = true
                    swAutoBackground.isChecked = false
                    suppressSwitchConfirm = false
                    updateAutomationStatusPreview()
                },
                onConfirm = {
                    suppressSwitchConfirm = true
                    swAutoBackground.isChecked = true
                    suppressSwitchConfirm = false
                    updateAutomationStatusPreview()
                },
            )
        }

        swAutoApply.setOnCheckedChangeListener { _, isChecked ->
            updateAutomationStatusPreview()
            if (suppressSwitchConfirm || !isChecked) return@setOnCheckedChangeListener
            showSwitchConfirmDialog(
                featureTitle = getString(R.string.ai_proofread_auto_apply_title),
                message = getString(R.string.ai_proofread_confirm_auto_apply_msg),
                onRevert = {
                    suppressSwitchConfirm = true
                    swAutoApply.isChecked = false
                    suppressSwitchConfirm = false
                    updateAutomationStatusPreview()
                },
                onConfirm = {
                    suppressSwitchConfirm = true
                    swAutoApply.isChecked = true
                    suppressSwitchConfirm = false
                    updateAutomationStatusPreview()
                },
            )
        }

        swAutoExtractContext.setOnCheckedChangeListener { _, _ ->
            updateContextScopePreview()
        }

        swIncludeContext.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchConfirm) {
                updateContextOptionsState()
                return@setOnCheckedChangeListener
            }
            if (!isChecked) {
                updateContextOptionsState()
                return@setOnCheckedChangeListener
            }
            val (model, host) = currentTargetModelAndHost()
            val message = getString(
                R.string.ai_proofread_confirm_context_msg,
                model,
                host,
                describeSendingScope(
                    includeContext = true,
                    autoExtract = swAutoExtractContext.isChecked,
                    includeMemo = swIncludeBookMemo.isChecked,
                ),
            )
            showSwitchConfirmDialog(
                featureTitle = getString(R.string.ai_proofread_include_context_title),
                message = message,
                onRevert = {
                    suppressSwitchConfirm = true
                    swIncludeContext.isChecked = false
                    suppressSwitchConfirm = false
                    updateContextOptionsState()
                },
                onConfirm = {
                    suppressSwitchConfirm = true
                    swIncludeContext.isChecked = true
                    suppressSwitchConfirm = false
                    updateContextOptionsState()
                },
            )
        }

        swIncludeBookMemo.setOnCheckedChangeListener { _, isChecked ->
            updateContextScopePreview()
            if (suppressSwitchConfirm || !isChecked) return@setOnCheckedChangeListener
            val (model, host) = currentTargetModelAndHost()
            showSwitchConfirmDialog(
                featureTitle = getString(R.string.ai_proofread_include_memo_title),
                message = getString(R.string.ai_proofread_confirm_memo_msg, model, host),
                onRevert = {
                    suppressSwitchConfirm = true
                    swIncludeBookMemo.isChecked = false
                    suppressSwitchConfirm = false
                    updateContextScopePreview()
                },
                onConfirm = {
                    suppressSwitchConfirm = true
                    swIncludeBookMemo.isChecked = true
                    suppressSwitchConfirm = false
                    updateContextScopePreview()
                },
            )
        }

        swExperimentalPatchMode.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchConfirm || !isChecked) return@setOnCheckedChangeListener
            val (model, host) = currentTargetModelAndHost()
            showSwitchConfirmDialog(
                featureTitle = getString(R.string.ai_proofread_experimental_patch_title),
                message = getString(R.string.ai_proofread_confirm_patch_msg, model, host),
                onRevert = {
                    suppressSwitchConfirm = true
                    swExperimentalPatchMode.isChecked = false
                    suppressSwitchConfirm = false
                },
                onConfirm = {
                    suppressSwitchConfirm = true
                    swExperimentalPatchMode.isChecked = true
                    suppressSwitchConfirm = false
                },
            )
        }
    }

    private fun currentTargetModelAndHost(): Pair<String, String> {
        val apiUrl = binding.etApiUrl.text?.toString()?.trim().orEmpty().ifBlank { AiProofreadConfig.apiUrl }
        val model = binding.etModel.text?.toString()?.trim().orEmpty().ifBlank { AiProofreadConfig.model }
        return model to AiProofreadProtocol.formatTargetHost(apiUrl)
    }

    private fun describeChunkStrategy(): String {
        val raw = binding.etMaxChunkChars.text?.toString()?.trim()?.toIntOrNull()
            ?: AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS
        return if (raw <= 0) {
            getString(R.string.ai_proofread_chunk_strategy_whole)
        } else {
            val normalized = raw.coerceIn(AiProofreadConfig.MIN_CHUNK_CHARS, AiProofreadConfig.MAX_CHUNK_CHARS)
            getString(R.string.ai_proofread_chunk_strategy_split, normalized)
        }
    }

    private fun describeSendingScope(
        includeContext: Boolean,
        autoExtract: Boolean,
        includeMemo: Boolean,
    ): String {
        if (!includeContext) {
            return "仅当前章正文（不附带前文、校对档案和书籍备忘录）"
        }
        val prevCount = binding.etPrevChapters.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 5) ?: 0
        val parts = ArrayList<String>()
        parts.add("当前章正文")
        if (prevCount > 0) parts.add("前 $prevCount 章原文")
        if (autoExtract) parts.add("本书校对档案")
        if (includeMemo) parts.add("本书备忘录")
        return parts.joinToString("、")
    }

    private fun showSwitchConfirmDialog(
        featureTitle: String,
        message: String,
        onRevert: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        onRevert()
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.ai_proofread_confirm_enable_title, featureTitle))
            .setMessage(message)
            .setPositiveButton(R.string.ai_proofread_confirm_enable_ok) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .create()
            .show()
    }

    private fun setupTabs() {
        binding.tabLayout.setSelectedTabIndicatorColor(accentColor)
        binding.tabLayout.addTab(
            binding.tabLayout.newTab().setText(R.string.ai_proofread_tab_provider),
            TAB_PROVIDER,
            true,
        )
        binding.tabLayout.addTab(
            binding.tabLayout.newTab().setText(R.string.ai_proofread_tab_behavior),
            TAB_BEHAVIOR,
            false,
        )
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                binding.svTabProvider.isVisible = tab.position == TAB_PROVIDER
                binding.svTabBehavior.isVisible = tab.position == TAB_BEHAVIOR
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    private fun modelCacheKey(apiUrl: String, apiKey: String): String {
        return "${apiUrl.trim()}|${apiKey.trim().hashCode()}"
    }

    private fun bindCurrentProvider() = binding.run {
        val current = providers[selectedIndex]
        isBindingForm = true
        try {
            tvProviderSelector.text = "${current.displayName} (${selectedIndex + 1}/${providers.size}) ▼"
            tvDeleteProvider.isEnabled = providers.size > 1
            tvDeleteProvider.alpha = if (providers.size > 1) 1f else 0.4f
            etProviderName.setText(current.name)
            etApiUrl.setText(current.apiUrl)
            etApiKey.setText(current.apiKey)
            etModel.setText(current.model)
            etTimeout.setText(current.timeoutSeconds.toString())
            swDisableThinking.isChecked = current.disableThinking
        } finally {
            isBindingForm = false
        }

        updateProviderStatusPreview()
        val canAutoFetch = current.apiUrl.isNotBlank() &&
            (current.apiKey.isNotBlank() || AiProofreadConfig.isLocalEndpoint(current.apiUrl))
        if (canAutoFetch && modelsCache[modelCacheKey(current.apiUrl, current.apiKey)].isNullOrEmpty()) {
            fetchModelsFor(current.apiUrl, current.apiKey, silent = true, openSelector = false)
        }
    }

    private fun updateFetchModelsButtonText(apiUrl: String, apiKey: String) {
        val cached = modelsCache[modelCacheKey(apiUrl, apiKey)]
        binding.tvFetchModels.text = if (!cached.isNullOrEmpty()) {
            getString(R.string.ai_proofread_select_model_count, cached.size)
        } else {
            getString(R.string.ai_proofread_fetch_models)
        }
    }

    private fun fetchModelsFor(
        apiUrl: String,
        apiKey: String,
        silent: Boolean,
        openSelector: Boolean,
    ) {
        fetchModelsJob?.cancel()
        if (!silent) {
            binding.tvFetchModels.isEnabled = false
            toastOnUi(R.string.ai_proofread_fetching_models)
        }
        val cacheKey = modelCacheKey(apiUrl, apiKey)
        fetchModelsJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                withContext(IO) { AiProofreadClient.fetchModels(apiUrl, apiKey) }
            }
            withContext(Main) {
                binding.tvFetchModels.isEnabled = true
                result.onSuccess { rawModels ->
                    // 将对话模型排在前面，embedding/reranker 等非对话模型排在末尾
                    val models = rawModels.sortedWith(
                        compareBy<String>({ isNonChatModel(it) }, { it.lowercase() })
                    )
                    if (models.isNotEmpty()) {
                        modelsCache[cacheKey] = models
                    }
                    val curUrl = binding.etApiUrl.text?.toString()?.trim().orEmpty()
                    val curKey = binding.etApiKey.text?.toString()?.trim().orEmpty()
                    if (modelCacheKey(curUrl, curKey) == cacheKey) {
                        updateFetchModelsButtonText(curUrl, curKey)
                        if (binding.etModel.text?.toString()?.trim().isNullOrEmpty() && models.isNotEmpty()) {
                            binding.etModel.setText(models.first())
                        }
                    }
                    if (openSelector) {
                        if (models.isEmpty()) {
                            toastOnUi(R.string.ai_proofread_fetch_models_empty)
                        } else {
                            showModelSelector(models, apiUrl, apiKey)
                        }
                    }
                }.onFailure { err ->
                    if (!silent) {
                        toastOnUi(
                            getString(
                                R.string.ai_proofread_fetch_models_failed,
                                err.localizedMessage ?: err.javaClass.simpleName
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * 带实时关键词搜索的模型选择弹窗，避免几十个模型时翻找困难。
     */
    private fun showModelSelector(models: List<String>, apiUrl: String, apiKey: String) {
        val ctx = requireContext()
        val currentModel = binding.etModel.text?.toString()?.trim().orEmpty()
        val filtered = ArrayList<String>(models)

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val padH = 16.dpToPx()
            val padTop = 8.dpToPx()
            setPadding(padH, padTop, padH, 0)
        }

        val searchInput = EditText(ctx).apply {
            hint = getString(R.string.ai_proofread_search_model_hint)
            isSingleLine = true
            textSize = 14f
        }
        container.addView(
            searchInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        )

        val listView = ListView(ctx).apply {
            dividerHeight = 1
        }
        val adapter = ArrayAdapter(
            ctx,
            android.R.layout.simple_list_item_1,
            filtered.map { id -> if (id == currentModel) "✓ $id" else id }.toMutableList()
        )
        listView.adapter = adapter
        container.addView(
            listView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                360.dpToPx(),
            )
        )

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("${getString(R.string.ai_proofread_select_model)} (${models.size})")
            .setView(container)
            .setNeutralButton(R.string.ai_proofread_refresh_models) { _, _ ->
                modelsCache.remove(modelCacheKey(apiUrl, apiKey))
                fetchModelsFor(apiUrl, apiKey, silent = false, openSelector = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            if (position in filtered.indices) {
                binding.etModel.setText(filtered[position])
                dialog.dismiss()
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val kw = s?.toString()?.trim()?.lowercase().orEmpty()
                filtered.clear()
                if (kw.isEmpty()) {
                    filtered.addAll(models)
                } else {
                    for (m in models) {
                        if (m.lowercase().contains(kw)) filtered.add(m)
                    }
                }
                adapter.clear()
                adapter.addAll(filtered.map { id -> if (id == currentModel) "✓ $id" else id })
                adapter.notifyDataSetChanged()
            }
        })

        dialog.show()
    }

    private fun saveCurrentFormToProvider() = binding.run {
        if (selectedIndex !in providers.indices) return@run
        val existing = providers[selectedIndex]
        val name = etProviderName.text?.toString()?.trim().orEmpty()
        val apiUrl = etApiUrl.text?.toString()?.trim().orEmpty()
        val apiKey = etApiKey.text?.toString()?.trim().orEmpty()
        val model = etModel.text?.toString()?.trim().orEmpty()
        val timeout = etTimeout.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(15, 300)
            ?: AiProofreadConfig.DEFAULT_TIMEOUT_SECONDS
        val disableThinking = swDisableThinking.isChecked
        providers[selectedIndex] = existing.copy(
            name = name,
            apiUrl = apiUrl,
            apiKey = apiKey,
            model = model,
            timeoutSeconds = timeout,
            disableThinking = disableThinking,
        )
    }

    private fun collectCurrentSettings(validate: Boolean): AiProofreadSettings? = binding.run {
        val apiUrl = etApiUrl.text?.toString()?.trim().orEmpty()
        val apiKey = etApiKey.text?.toString()?.trim().orEmpty()
        val model = etModel.text?.toString()?.trim().orEmpty()
        val prevChapters = etPrevChapters.text?.toString()?.trim()?.toIntOrNull()
            ?: AiProofreadConfig.DEFAULT_PREVIOUS_CHAPTER_COUNT
        val maxChars = etMaxContextChars.text?.toString()?.trim()?.toIntOrNull()
            ?: AiProofreadConfig.DEFAULT_MAX_CONTEXT_CHARS
        val rawMaxChunkChars = etMaxChunkChars.text?.toString()?.trim()?.toIntOrNull()
            ?: AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS
        val normalizedMaxChunkChars = if (rawMaxChunkChars <= 0) {
            0
        } else {
            rawMaxChunkChars.coerceIn(AiProofreadConfig.MIN_CHUNK_CHARS, AiProofreadConfig.MAX_CHUNK_CHARS)
        }
        val timeout = etTimeout.text?.toString()?.trim()?.toIntOrNull()
            ?: AiProofreadConfig.DEFAULT_TIMEOUT_SECONDS
        val autoBackground = swAutoBackground.isChecked
        val autoApply = swAutoApply.isChecked
        val includeContext = swIncludeContext.isChecked
        val autoExtract = swAutoExtractContext.isChecked
        val includeBookMemo = swIncludeBookMemo.isChecked
        val experimentalPatchMode = swExperimentalPatchMode.isChecked
        val disableThinking = swDisableThinking.isChecked
        val customPrompt = etCustomPrompt.text?.toString()?.trim().orEmpty()

        if (validate) {
            if (apiUrl.isBlank()) {
                binding.tabLayout.getTabAt(TAB_PROVIDER)?.select()
                toastOnUi(R.string.ai_proofread_api_url_empty)
                return null
            }
            if (model.isBlank()) {
                binding.tabLayout.getTabAt(TAB_PROVIDER)?.select()
                toastOnUi(R.string.ai_proofread_model_empty)
                return null
            }
        }

        AiProofreadSettings(
            apiUrl = apiUrl,
            apiKey = apiKey,
            model = model,
            previousChapterCount = prevChapters.coerceIn(0, 5),
            maxContextChars = maxChars.coerceIn(500, 20000),
            timeoutSeconds = timeout.coerceIn(15, 300),
            temperature = AiProofreadConfig.DEFAULT_TEMPERATURE,
            includeContext = includeContext,
            autoExtractContext = autoExtract,
            disableThinking = disableThinking,
            autoBackground = autoBackground,
            autoApply = autoApply,
            includeBookMemo = includeBookMemo,
            customPrompt = customPrompt,
            maxChunkChars = normalizedMaxChunkChars,
            experimentalPatchMode = experimentalPatchMode,
        )
    }
}
