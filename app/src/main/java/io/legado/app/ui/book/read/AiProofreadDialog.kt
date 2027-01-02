package io.legado.app.ui.book.read

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.tabs.TabLayout
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.data.appDb
import io.legado.app.databinding.DialogAiProofreadBinding
import io.legado.app.help.ai.AiProofreadConfig
import io.legado.app.help.ai.AiProofreadEngine
import io.legado.app.help.ai.AiProofreadOutcome
import io.legado.app.help.ai.AiProofreadProtocol
import io.legado.app.help.ai.AiProofreadSettings
import io.legado.app.help.ai.AiProofreadTaskManager
import io.legado.app.help.ai.AiProofreadTaskState
import io.legado.app.help.ai.ApplyResultStatus
import io.legado.app.help.ai.BookContextMemoryStore
import io.legado.app.help.ai.BookOriginalBackupStore
import io.legado.app.help.ai.ChapterProofreadRecord
import io.legado.app.help.ai.RestoreResultStatus
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.model.ReadBook
import io.legado.app.ui.config.AiProofreadConfigDialog
import io.legado.app.utils.applyTint
import io.legado.app.utils.setLayout
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.views.onClick

/**
 * 阅读器内 AI 章节校对弹窗：
 * - 校对任务由 [AiProofreadTaskManager] 托管，待机/切后台/界面重建不会中断，后台自动校对的结果也会直接展示
 * - 分为「校对结果」「修改说明」「AI 思考」三个页签，最大化正文阅读与微调区域
 * - 支持按设置自动应用并保存，也支持在弹窗内人工微调后再次保存
 */
class AiProofreadDialog : BaseDialogFragment(R.layout.dialog_ai_proofread),
    Toolbar.OnMenuItemClickListener {

    companion object {
        private const val ARG_BOOK_URL = "bookUrl"
        private const val ARG_CHAPTER_INDEX = "chapterIndex"
        private const val ARG_CHAPTER_TITLE = "chapterTitle"
        private const val ARG_CHAPTER_URL = "chapterUrl"
        private const val TAB_RESULT = 0
        private const val TAB_SUMMARY = 1
        private const val TAB_THINKING = 2

        internal data class OutcomeUiState(
            val lastOutcome: AiProofreadOutcome? = null,
            val appliedOutcomeRef: AiProofreadOutcome? = null,
            val proofreadDraft: String = "",
            val showingOriginal: Boolean = false,
        )

        /**
         * 点击重试时立即清空上一轮校对结果，防止后续流式预览失败时误用旧结果启用保存按钮。
         */
        internal fun resetOutcomeForRetry(): OutcomeUiState = OutcomeUiState()

        internal fun reduceOutcomeOnTaskState(
            current: OutcomeUiState,
            state: AiProofreadTaskState,
        ): OutcomeUiState = when (state.status) {
            AiProofreadTaskState.Status.RUNNING,
            AiProofreadTaskState.Status.FAILED -> OutcomeUiState(showingOriginal = current.showingOriginal)

            AiProofreadTaskState.Status.SUCCEEDED -> {
                val outcome = state.outcome ?: return OutcomeUiState(showingOriginal = current.showingOriginal)
                if (current.appliedOutcomeRef !== outcome) {
                    OutcomeUiState(
                        lastOutcome = outcome,
                        appliedOutcomeRef = outcome,
                        proofreadDraft = outcome.proofreadContent,
                        showingOriginal = false,
                    )
                } else {
                    current.copy(lastOutcome = outcome)
                }
            }
        }

        internal fun isApplyButtonEnabled(loading: Boolean, outcome: AiProofreadOutcome?): Boolean {
            return !loading && outcome != null
        }

        internal fun shouldRenderScopeBanner(
            hasOutcome: Boolean,
            forceShowScope: Boolean,
            displayedSettings: AiProofreadSettings?,
            latestSettings: AiProofreadSettings,
        ): Boolean {
            if (forceShowScope || !hasOutcome) return true
            return displayedSettings != latestSettings
        }

        fun newInstance(): AiProofreadDialog? {
            val book = ReadBook.book ?: return null
            val chapterIndex = ReadBook.durChapterIndex
            val matchedChapter = ReadBook.curTextChapter
                ?.takeIf { it.chapter.bookUrl == book.bookUrl && it.chapter.index == chapterIndex }
            val title = matchedChapter?.title
                ?: book.durChapterTitle
                ?: ""
            val chapterUrl = matchedChapter?.chapter?.url.orEmpty()
            return AiProofreadDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_BOOK_URL, book.bookUrl)
                    putInt(ARG_CHAPTER_INDEX, chapterIndex)
                    putString(ARG_CHAPTER_TITLE, title)
                    putString(ARG_CHAPTER_URL, chapterUrl)
                }
            }
        }
    }

    private val binding by viewBinding(DialogAiProofreadBinding::bind)
    private var lastOutcome: AiProofreadOutcome? = null
    private var appliedOutcomeRef: AiProofreadOutcome? = null
    private var originalContent: String = ""
    private var chapterContentLoaded: Boolean = false
    private var targetChapterUrl: String = ""
    private var taskHeadlineStatus: String? = null
    private var proofreadDraft: String = ""
    private var showingOriginal: Boolean = false
    private var displayedSendSettings: AiProofreadSettings? = null
    private var configChangedDuringRun: Boolean = false
    private var chapterAlreadyProofread: Boolean = false
    private var initialEntityCount: Int = 0
    private var persistedSummaryRecord: ChapterProofreadRecord? = null
    private var lastStreamContent: String = ""
    private var lastStreamThinking: String = ""
    private var followContentBottom: Boolean = true
    private var followThinkingBottom: Boolean = true
    private var programmaticScrollContent: Boolean = false
    private var programmaticScrollThinking: Boolean = false

    private val scrollContentToBottomRunnable = Runnable {
        if (!isAdded || view == null || !followContentBottom) return@Runnable
        scrollToBottomDirect(binding.svContent, isContent = true)
    }
    private val scrollThinkingToBottomRunnable = Runnable {
        if (!isAdded || view == null || !followThinkingBottom) return@Runnable
        scrollToBottomDirect(binding.svThinking, isContent = false)
    }

    private val targetBookUrl: String
        get() = arguments?.getString(ARG_BOOK_URL) ?: ReadBook.book?.bookUrl.orEmpty()

    private val targetChapterIndex: Int
        get() = arguments?.getInt(ARG_CHAPTER_INDEX, ReadBook.durChapterIndex)
            ?: ReadBook.durChapterIndex

    private val targetChapterTitle: String
        get() = arguments?.getString(ARG_CHAPTER_TITLE).orEmpty()

    override fun onStart() {
        super.onStart()
        setLayout(0.95f, 0.9f)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        targetChapterUrl = arguments?.getString(ARG_CHAPTER_URL).orEmpty()
        binding.toolBar.setBackgroundColor(primaryColor)
        binding.toolBar.title = getString(R.string.ai_proofread)
        if (targetChapterTitle.isNotBlank()) {
            binding.toolBar.subtitle = targetChapterTitle
        }
        binding.toolBar.inflateMenu(R.menu.ai_proofread)
        binding.toolBar.menu.applyTint(requireContext())
        binding.toolBar.setOnMenuItemClickListener(this)

        setupTabs()
        setupStreamingScrollListeners()

        binding.tvCancel.onClick {
            AiProofreadTaskManager.cancel(
                targetBookUrl,
                targetChapterIndex,
                targetChapterUrl.takeIf { it.isNotBlank() },
            )
            dismiss()
        }
        binding.tvRestore.onClick {
            restoreOriginalContent()
        }
        binding.tvStart.onClick {
            startProofread()
        }
        binding.tvApply.onClick {
            applyAndSave()
        }

        refreshRestoreButtonVisibility()
        observeConfigChanges()
        observeTaskState()
        loadInitialPreviewAndMaybeStart()
    }

    override fun onResume() {
        super.onResume()
        AiProofreadTaskManager.setDialogVisible(targetBookUrl, targetChapterIndex, true)
        refreshSendScopeBannerIfIdle()
    }

    override fun onPause() {
        AiProofreadTaskManager.setDialogVisible(targetBookUrl, targetChapterIndex, false)
        super.onPause()
    }

    override fun onDestroyView() {
        binding.svContent.removeCallbacks(scrollContentToBottomRunnable)
        binding.svThinking.removeCallbacks(scrollThinkingToBottomRunnable)
        AiProofreadTaskManager.setDialogVisible(targetBookUrl, targetChapterIndex, false)
        super.onDestroyView()
    }

    private fun observeConfigChanges() {
        viewLifecycleOwner.lifecycleScope.launch {
            var first = true
            AiProofreadConfig.configVersion.collectLatest {
                if (first) {
                    first = false
                    return@collectLatest
                }
                val currentTask = AiProofreadTaskManager.currentFor(
                    targetBookUrl,
                    targetChapterIndex,
                    targetChapterUrl.takeIf { it.isNotBlank() },
                )
                if (currentTask?.status == AiProofreadTaskState.Status.RUNNING) {
                    configChangedDuringRun = true
                } else {
                    refreshSendScopeBannerIfIdle(forceShowScope = true)
                }
            }
        }
    }

    private fun setupTabs() {
        binding.tabLayout.setSelectedTabIndicatorColor(accentColor)
        binding.tabLayout.addTab(
            binding.tabLayout.newTab().setText(R.string.ai_proofread_tab_result),
            TAB_RESULT,
            true,
        )
        binding.tabLayout.addTab(
            binding.tabLayout.newTab().setText(R.string.ai_proofread_tab_summary),
            TAB_SUMMARY,
            false,
        )
        binding.tabLayout.addTab(
            binding.tabLayout.newTab().setText(R.string.ai_proofread_tab_thinking),
            TAB_THINKING,
            false,
        )
        binding.tvChangeSummary.text = getString(R.string.ai_proofread_summary_empty)
        binding.tvThinking.text = getString(R.string.ai_proofread_thinking_empty)
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                binding.svContent.isVisible = tab.position == TAB_RESULT
                binding.svSummary.isVisible = tab.position == TAB_SUMMARY
                binding.svThinking.isVisible = tab.position == TAB_THINKING
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_ai_proofread_catalog -> {
                AiProofreadCatalogDialog.newInstance(
                    bookUrl = targetBookUrl,
                    currentChapterIndex = targetChapterIndex,
                    currentChapterUrl = targetChapterUrl,
                ).show(childFragmentManager, "aiProofreadCatalog")
            }
            R.id.menu_ai_toggle_original -> toggleOriginalView(item)
            R.id.menu_ai_restore_original -> restoreOriginalContent()
            R.id.menu_ai_context_memory -> showContextMemoryDialog()
            R.id.menu_ai_retry -> {
                if (AiProofreadTaskManager.currentFor(
                        targetBookUrl,
                        targetChapterIndex,
                        targetChapterUrl.takeIf { it.isNotBlank() },
                    )?.status != AiProofreadTaskState.Status.RUNNING
                ) {
                    startProofread()
                }
            }
            R.id.menu_ai_settings -> showDialogFragment<AiProofreadConfigDialog>()
        }
        return true
    }

    private fun observeTaskState() {
        val targetKey = AiProofreadTaskManager.keyOf(targetBookUrl, targetChapterIndex)
        viewLifecycleOwner.lifecycleScope.launch {
            AiProofreadTaskManager.states.collectLatest { map ->
                val state = map[targetKey] ?: return@collectLatest
                if (!state.matchesChapter(targetBookUrl, targetChapterIndex, targetChapterUrl)) {
                    return@collectLatest
                }
                val prevAppliedRef = appliedOutcomeRef
                val nextUiState = reduceOutcomeOnTaskState(
                    OutcomeUiState(
                        lastOutcome = lastOutcome,
                        appliedOutcomeRef = appliedOutcomeRef,
                        proofreadDraft = proofreadDraft,
                        showingOriginal = showingOriginal,
                    ),
                    state,
                )
                lastOutcome = nextUiState.lastOutcome
                appliedOutcomeRef = nextUiState.appliedOutcomeRef
                proofreadDraft = nextUiState.proofreadDraft
                showingOriginal = nextUiState.showingOriginal

                when (state.status) {
                    AiProofreadTaskState.Status.RUNNING -> {
                        taskHeadlineStatus = null
                        setLoadingState(
                            true,
                            state.statusText.ifBlank { getString(R.string.ai_proofread_connecting) }
                        )
                        if (!showingOriginal && state.streamingContent.isNotEmpty()) {
                            lastStreamContent = updateStreamingText(
                                textView = binding.tvContent,
                                scrollView = binding.svContent,
                                newText = state.streamingContent,
                                previousText = lastStreamContent,
                                followBottom = followContentBottom,
                                scrollRunnable = scrollContentToBottomRunnable,
                            )
                        }
                        if (state.streamingThinking.isNotEmpty()) {
                            lastStreamThinking = updateStreamingText(
                                textView = binding.tvThinking,
                                scrollView = binding.svThinking,
                                newText = state.streamingThinking,
                                previousText = lastStreamThinking,
                                followBottom = followThinkingBottom,
                                scrollRunnable = scrollThinkingToBottomRunnable,
                            )
                        }
                    }

                    AiProofreadTaskState.Status.SUCCEEDED -> {
                        val outcome = state.outcome ?: return@collectLatest
                        originalContent = outcome.originalContent
                        chapterContentLoaded = true
                        if (outcome.chapterUrl.isNotBlank()) {
                            targetChapterUrl = outcome.chapterUrl
                        }
                        lastStreamContent = ""
                        lastStreamThinking = ""
                        if (prevAppliedRef !== outcome) {
                            binding.toolBar.menu.findItem(R.id.menu_ai_toggle_original)?.title =
                                getString(R.string.ai_proofread_view_original)
                            binding.tvContent.text = outcome.proofreadContent
                            binding.tvThinking.text = outcome.thinkingContent.ifBlank {
                                getString(R.string.ai_proofread_thinking_empty)
                            }
                        }
                        binding.tvDiffStats.isVisible = outcome.diffLine.isNotBlank()
                        binding.vSummaryDivider.isVisible = outcome.diffLine.isNotBlank()
                        binding.tvDiffStats.text = outcome.diffLine
                        binding.tvChangeSummary.text = outcome.changeSummary.ifBlank {
                            getString(R.string.ai_proofread_summary_empty)
                        }
                        binding.tvStart.text = getString(R.string.ai_proofread_retry)
                        binding.tvStart.onClick { startProofread() }
                        val statusMessage = if (state.conflictDetected) {
                            getString(R.string.ai_proofread_conflict_status)
                        } else {
                            val statusRes = if (state.autoApplied) {
                                R.string.ai_proofread_auto_applied_status
                            } else {
                                R.string.ai_proofread_done_status
                            }
                            getString(
                                statusRes,
                                outcome.previousChapterCountUsed,
                                outcome.mergedContext.totalEntityCount,
                            )
                        }
                        taskHeadlineStatus = statusMessage
                        setLoadingState(false, composeStatusWithOptionalScope(statusMessage))
                        refreshRestoreButtonVisibility()
                        if (configChangedDuringRun) {
                            configChangedDuringRun = false
                            refreshSendScopeBannerIfIdle(forceShowScope = true)
                        }
                    }

                    AiProofreadTaskState.Status.FAILED -> {
                        binding.tvStart.text = getString(R.string.ai_proofread_retry)
                        binding.tvStart.onClick { startProofread() }
                        renderPersistedSummaryIfNoOutcome()
                        val failMessage = getString(
                            R.string.ai_proofread_failed,
                            state.errorMessage.orEmpty()
                        )
                        taskHeadlineStatus = failMessage
                        setLoadingState(false, composeStatusWithOptionalScope(failMessage))
                        if (configChangedDuringRun) {
                            configChangedDuringRun = false
                            refreshSendScopeBannerIfIdle(forceShowScope = true)
                        }
                    }
                }
            }
        }
    }

    private data class InitialPreview(
        val chapterUrl: String,
        val content: String,
        val entityCount: Int,
        val configured: Boolean,
        val alreadyProofread: Boolean,
        val savedRecord: ChapterProofreadRecord? = null,
    )

    private fun renderPersistedSummaryIfNoOutcome() {
        if (lastOutcome != null) return
        val record = persistedSummaryRecord ?: return
        val hasDiff = record.diffLine.isNotBlank()
        val hasSummary = record.changeSummary.isNotBlank()
        if (!hasDiff && !hasSummary) return
        binding.tvDiffStats.isVisible = hasDiff
        binding.vSummaryDivider.isVisible = hasDiff
        binding.tvDiffStats.text = record.diffLine
        binding.tvChangeSummary.text = record.changeSummary.ifBlank {
            getString(R.string.ai_proofread_summary_empty)
        }
    }

    private fun loadInitialPreviewAndMaybeStart() {
        val existingTask = AiProofreadTaskManager.currentFor(
            targetBookUrl,
            targetChapterIndex,
            targetChapterUrl.takeIf { it.isNotBlank() },
        )
        if (existingTask != null) {
            // 已有后台自动校对结果或正在运行的校对任务，不重复发起请求；
            // 仍异步加载原文长度与章节身份元数据，避免后续变更配置或重试时范围横幅显示 0 字或串章。
            viewLifecycleOwner.lifecycleScope.launch {
                val loaded = withContext(IO) {
                    val book = ReadBook.book?.takeIf { it.bookUrl == targetBookUrl }
                        ?: appDb.bookDao.getBook(targetBookUrl)
                        ?: return@withContext null
                    val chapter = appDb.bookChapterDao.getChapter(targetBookUrl, targetChapterIndex)
                        ?: return@withContext null
                    val content = AiProofreadEngine.loadChapterText(book, chapter).orEmpty()
                    val ctxMemory = BookContextMemoryStore.load(book.bookUrl, book.name)
                    InitialPreview(
                        chapterUrl = chapter.url,
                        content = content,
                        entityCount = ctxMemory.totalEntityCount,
                        configured = AiProofreadConfig.isConfigured,
                        alreadyProofread = ctxMemory.isChapterProofread(targetChapterIndex, chapter.url),
                        savedRecord = ctxMemory.findChapterRecord(targetChapterIndex, chapter.url),
                    )
                } ?: return@launch
                if (loaded.chapterUrl.isNotBlank()) {
                    targetChapterUrl = loaded.chapterUrl
                }
                if (originalContent.isEmpty()) {
                    originalContent = loaded.content
                }
                chapterContentLoaded = true
                chapterAlreadyProofread = loaded.alreadyProofread
                initialEntityCount = loaded.entityCount
                persistedSummaryRecord = loaded.savedRecord
                // 若当前位置章节已与旧任务快照不同（目录前插等），回退展示新章节自身正文与发送范围
                val matchedTask = AiProofreadTaskManager.currentFor(
                    targetBookUrl,
                    targetChapterIndex,
                    targetChapterUrl.takeIf { it.isNotBlank() },
                )
                if (matchedTask == null) {
                    lastOutcome = null
                    appliedOutcomeRef = null
                    taskHeadlineStatus = null
                    binding.tvContent.text = loaded.content
                    setLoadingState(false, "")
                    renderPersistedSummaryIfNoOutcome()
                } else if (matchedTask.status != AiProofreadTaskState.Status.SUCCEEDED) {
                    renderPersistedSummaryIfNoOutcome()
                }
                refreshSendScopeBannerIfIdle(forceShowScope = false)
                refreshRestoreButtonVisibility()
            }
            return
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(IO) {
                val book = ReadBook.book?.takeIf { it.bookUrl == targetBookUrl }
                    ?: appDb.bookDao.getBook(targetBookUrl)
                    ?: return@withContext null
                val chapter = appDb.bookChapterDao.getChapter(targetBookUrl, targetChapterIndex)
                    ?: return@withContext null
                val content = AiProofreadEngine.loadChapterText(book, chapter).orEmpty()
                val ctxMemory = BookContextMemoryStore.load(book.bookUrl, book.name)
                InitialPreview(
                    chapterUrl = chapter.url,
                    content = content,
                    entityCount = ctxMemory.totalEntityCount,
                    configured = AiProofreadConfig.isConfigured,
                    alreadyProofread = ctxMemory.isChapterProofread(targetChapterIndex, chapter.url),
                    savedRecord = ctxMemory.findChapterRecord(targetChapterIndex, chapter.url),
                )
            }
            if (loaded == null) {
                binding.tvStatus.text = getString(R.string.ai_proofread_load_chapter_failed)
                return@launch
            }
            if (loaded.chapterUrl.isNotBlank()) {
                targetChapterUrl = loaded.chapterUrl
            }
            originalContent = loaded.content
            chapterContentLoaded = true
            chapterAlreadyProofread = loaded.alreadyProofread
            initialEntityCount = loaded.entityCount
            persistedSummaryRecord = loaded.savedRecord
            binding.tvContent.text = loaded.content
            renderPersistedSummaryIfNoOutcome()
            refreshSendScopeBannerIfIdle(forceShowScope = false)
            refreshRestoreButtonVisibility()
        }
    }

    private fun buildScopeStatusText(settings: AiProofreadSettings): String {
        val onLabel = getString(R.string.ai_proofread_scope_on)
        val offLabel = getString(R.string.ai_proofread_scope_off)
        return getString(
            R.string.ai_proofread_send_scope_status,
            settings.model,
            AiProofreadProtocol.formatTargetHost(settings.apiUrl),
            originalContent.length,
            settings.effectivePreviousChapterCount,
            if (settings.effectiveAutoExtractContext) onLabel else offLabel,
            if (settings.effectiveIncludeBookMemo) onLabel else offLabel,
        )
    }

    private fun composeStatusWithOptionalScope(headline: String): String {
        if (!chapterContentLoaded) return headline
        val settings = AiProofreadConfig.snapshot()
        if (!settings.isConfigured) return headline
        displayedSendSettings = settings
        return "$headline\n${buildScopeStatusText(settings)}"
    }

    /**
     * 刷新弹窗顶部的目标服务与发送范围提示，并将本次展示的配置快照保存在 [displayedSendSettings]，
     * 确保读者点击发送时看到的目标、模型和上下文范围与实际发出的请求完全一致。
     */
    private fun refreshSendScopeBannerIfIdle(forceShowScope: Boolean = false) {
        val currentTask = AiProofreadTaskManager.currentFor(
            targetBookUrl,
            targetChapterIndex,
            targetChapterUrl.takeIf { it.isNotBlank() },
        )
        if (currentTask?.status == AiProofreadTaskState.Status.RUNNING) return
        val settings = AiProofreadConfig.snapshot()
        if (!settings.isConfigured) {
            displayedSendSettings = settings
            binding.tvStatus.text = getString(R.string.ai_proofread_please_configure)
            binding.tvStart.text = getString(R.string.ai_proofread_config)
            binding.tvStart.onClick {
                showDialogFragment<AiProofreadConfigDialog>()
            }
            return
        }
        if (!chapterContentLoaded && currentTask != null && !forceShowScope) {
            return
        }
        if (!shouldRenderScopeBanner(
                hasOutcome = lastOutcome != null || taskHeadlineStatus != null,
                forceShowScope = forceShowScope,
                displayedSettings = displayedSendSettings,
                latestSettings = settings,
            )
        ) {
            return
        }
        displayedSendSettings = settings
        val scopeText = buildScopeStatusText(settings)
        val headline = taskHeadlineStatus
        when {
            headline != null -> {
                binding.tvStatus.text = "$headline\n$scopeText"
                binding.tvStart.text = getString(R.string.ai_proofread_retry)
                binding.tvStart.onClick { startProofread() }
            }
            chapterAlreadyProofread && !forceShowScope -> {
                binding.tvStatus.text = getString(
                    R.string.ai_proofread_already_done_status,
                    initialEntityCount,
                ) + "\n" + scopeText
                binding.tvStart.text = getString(R.string.ai_proofread_retry)
                binding.tvStart.onClick { startProofread() }
            }
            else -> {
                binding.tvStatus.text = scopeText
                binding.tvStart.text = getString(
                    if (chapterAlreadyProofread || lastOutcome != null) R.string.ai_proofread_retry else R.string.ai_proofread_start
                )
                binding.tvStart.onClick { startProofread() }
            }
        }
    }

    private fun refreshRestoreButtonVisibility() {
        viewLifecycleOwner.lifecycleScope.launch {
            val hasBackup = withContext(IO) {
                val chapter = appDb.bookChapterDao.getChapter(targetBookUrl, targetChapterIndex)
                    ?: return@withContext false
                BookOriginalBackupStore.hasBackup(targetBookUrl, targetChapterIndex, chapter.url)
            }
            binding.tvRestore.isVisible = hasBackup
        }
    }

    private fun startProofread() {
        if (AiProofreadTaskManager.currentFor(
                targetBookUrl,
                targetChapterIndex,
                targetChapterUrl.takeIf { it.isNotBlank() },
            )?.status == AiProofreadTaskState.Status.RUNNING
        ) {
            return
        }
        val latestSettings = AiProofreadConfig.snapshot()
        if (!latestSettings.isConfigured) {
            toastOnUi(R.string.ai_proofread_please_configure)
            showDialogFragment<AiProofreadConfigDialog>()
            return
        }
        // 若运行期间修改过配置或尚未向读者展示当前目标服务与发送范围，先刷新横幅等待读者二次确认后再发起请求
        if (displayedSendSettings == null || displayedSendSettings != latestSettings) {
            configChangedDuringRun = false
            refreshSendScopeBannerIfIdle(forceShowScope = true)
            toastOnUi(R.string.ai_proofread_scope_updated_confirm)
            return
        }
        val settingsToSend = latestSettings
        val reset = resetOutcomeForRetry()
        lastOutcome = reset.lastOutcome
        appliedOutcomeRef = reset.appliedOutcomeRef
        taskHeadlineStatus = null
        proofreadDraft = reset.proofreadDraft
        showingOriginal = reset.showingOriginal
        lastStreamContent = ""
        lastStreamThinking = ""
        followContentBottom = true
        followThinkingBottom = true
        binding.tvApply.isEnabled = false
        binding.tvDiffStats.isVisible = false
        binding.vSummaryDivider.isVisible = false
        binding.tvChangeSummary.text = getString(R.string.ai_proofread_summary_empty)
        binding.tvThinking.text = getString(R.string.ai_proofread_thinking_empty)
        binding.toolBar.menu.findItem(R.id.menu_ai_toggle_original)?.title =
            getString(R.string.ai_proofread_view_original)
        binding.tvStart.text = getString(R.string.ai_proofread_start)
        binding.tvStart.onClick { startProofread() }

        // 不再向引擎透传弹窗打开时的旧 originalContent，始终重新读取最新章节缓存作为发送文本与冲突基线；
        // 同时透传当前弹窗所展示的配置快照，确保界面看到的目标/范围与本次请求完全一致。
        AiProofreadTaskManager.start(
            bookUrl = targetBookUrl,
            chapterIndex = targetChapterIndex,
            sourceContent = null,
            initialStatusText = getString(R.string.ai_proofread_connecting),
            missingChapterError = getString(R.string.ai_proofread_load_chapter_failed),
            settings = settingsToSend,
        )
    }

    private fun setupStreamingScrollListeners() {
        binding.svContent.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (programmaticScrollContent) return@setOnScrollChangeListener
            if (scrollY < oldScrollY && !isNearBottom(binding.svContent)) {
                followContentBottom = false
            } else if (isNearBottom(binding.svContent)) {
                followContentBottom = true
            }
        }
        binding.svThinking.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (programmaticScrollThinking) return@setOnScrollChangeListener
            if (scrollY < oldScrollY && !isNearBottom(binding.svThinking)) {
                followThinkingBottom = false
            } else if (isNearBottom(binding.svThinking)) {
                followThinkingBottom = true
            }
        }
    }

    private fun isNearBottom(scrollView: ScrollView): Boolean {
        val child = scrollView.getChildAt(0) ?: return true
        val maxScroll = (child.bottom + scrollView.paddingBottom - scrollView.height).coerceAtLeast(0)
        return maxScroll - scrollView.scrollY <= 96
    }

    private fun scrollToBottomDirect(scrollView: ScrollView, isContent: Boolean) {
        val child = scrollView.getChildAt(0) ?: return
        val targetY = (child.bottom + scrollView.paddingBottom - scrollView.height).coerceAtLeast(0)
        if (scrollView.scrollY == targetY) return
        if (isContent) programmaticScrollContent = true else programmaticScrollThinking = true
        try {
            scrollView.scrollTo(0, targetY)
        } finally {
            if (isContent) programmaticScrollContent = false else programmaticScrollThinking = false
        }
    }

    private fun updateStreamingText(
        textView: TextView,
        scrollView: ScrollView,
        newText: String,
        previousText: String,
        followBottom: Boolean,
        scrollRunnable: Runnable,
    ): String {
        if (newText == previousText) return previousText
        if (previousText.isNotEmpty() && newText.startsWith(previousText)) {
            textView.append(newText.substring(previousText.length))
        } else {
            textView.text = newText
        }
        if (followBottom) {
            scrollView.removeCallbacks(scrollRunnable)
            scrollView.post(scrollRunnable)
        }
        return newText
    }

    private fun setLoadingState(loading: Boolean, statusText: String) {
        binding.progressBar.isVisible = loading
        binding.tvStatus.text = statusText
        binding.tvStart.isEnabled = !loading
        binding.tvApply.isEnabled = isApplyButtonEnabled(loading, lastOutcome)
        // 流式输出期间关闭文本可选中状态，避免 TextView 获取焦点后在更新文本时触发 bringPointIntoView(0) 把滚动条拉回顶部
        val selectable = !loading
        if (binding.tvContent.isTextSelectable != selectable) {
            if (!selectable) binding.tvContent.clearFocus()
            binding.tvContent.setTextIsSelectable(selectable)
        }
        if (binding.tvThinking.isTextSelectable != selectable) {
            if (!selectable) binding.tvThinking.clearFocus()
            binding.tvThinking.setTextIsSelectable(selectable)
        }
    }

    private fun toggleOriginalView(item: MenuItem) {
        val outcome = lastOutcome ?: return
        if (binding.tabLayout.selectedTabPosition != TAB_RESULT) {
            binding.tabLayout.getTabAt(TAB_RESULT)?.select()
        }
        if (!showingOriginal) {
            proofreadDraft = outcome.proofreadContent
            showingOriginal = true
            binding.tvContent.text = originalContent
            binding.svContent.scrollTo(0, 0)
            item.title = getString(R.string.ai_proofread_view_result)
        } else {
            showingOriginal = false
            binding.tvContent.text = proofreadDraft.ifEmpty { outcome.proofreadContent }
            binding.svContent.scrollTo(0, 0)
            item.title = getString(R.string.ai_proofread_view_original)
        }
    }

    private fun showContextMemoryDialog() {
        viewLifecycleOwner.lifecycleScope.launch {
            val contextText = withContext(IO) {
                val ctx = lastOutcome?.mergedContext
                    ?: BookContextMemoryStore.load(targetBookUrl)
                ctx.toPromptText()
            }
            val display = contextText.ifBlank { getString(R.string.ai_proofread_context_empty) }
            alert(titleResource = R.string.ai_proofread_context_memory) {
                setMessage(display)
                positiveButton(R.string.ok)
                if (contextText.isNotBlank()) {
                    negativeButton(R.string.clear) {
                        viewLifecycleOwner.lifecycleScope.launch(IO) {
                            BookContextMemoryStore.clearEntities(targetBookUrl)
                            withContext(Main) {
                                toastOnUi(R.string.ai_proofread_context_cleared)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun restoreOriginalContent(forceOverwrite: Boolean = false) {
        viewLifecycleOwner.lifecycleScope.launch {
            val status = withContext(IO) {
                val book = ReadBook.book?.takeIf { it.bookUrl == targetBookUrl }
                    ?: appDb.bookDao.getBook(targetBookUrl)
                    ?: return@withContext RestoreResultStatus.NO_BACKUP
                val chapter = appDb.bookChapterDao.getChapter(targetBookUrl, targetChapterIndex)
                    ?: return@withContext RestoreResultStatus.NO_BACKUP
                AiProofreadEngine.restoreOriginalChecked(book, chapter, forceOverwrite = forceOverwrite)
            }
            when (status) {
                RestoreResultStatus.RESTORED -> {
                    AiProofreadTaskManager.clearState(targetBookUrl, targetChapterIndex)
                    if (ReadBook.book?.bookUrl == targetBookUrl &&
                        ReadBook.durChapterIndex == targetChapterIndex
                    ) {
                        ReadBook.loadContent(targetChapterIndex, resetPageOffset = false)
                    }
                    toastOnUi(R.string.ai_proofread_restored_original)
                    dismiss()
                }

                RestoreResultStatus.CONFLICT_MODIFIED_AFTER_PROOFREAD -> {
                    alert(titleResource = R.string.ai_proofread_restore_conflict_title) {
                        setMessage(R.string.ai_proofread_restore_conflict_msg)
                        positiveButton(R.string.ai_proofread_restore_conflict_overwrite) {
                            restoreOriginalContent(forceOverwrite = true)
                        }
                        negativeButton(R.string.ai_proofread_conflict_keep)
                    }
                }

                RestoreResultStatus.NO_BACKUP -> {
                    toastOnUi(R.string.ai_proofread_no_original_backup)
                }
            }
        }
    }

    private fun applyAndSave(forceOverwrite: Boolean = false) {
        val outcome = lastOutcome ?: return
        val finalContent = outcome.proofreadContent
        if (finalContent.isBlank()) {
            toastOnUi(R.string.ai_proofread_empty_result)
            return
        }
        binding.tvApply.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val saved = runCatching {
                withContext(IO) {
                    val book = ReadBook.book?.takeIf { it.bookUrl == targetBookUrl }
                        ?: appDb.bookDao.getBook(targetBookUrl)
                        ?: error(getString(R.string.ai_proofread_load_chapter_failed))
                    val chapter = appDb.bookChapterDao.getChapter(targetBookUrl, targetChapterIndex)
                        ?: return@withContext ApplyResultStatus.CONFLICT_CHAPTER_CHANGED
                    AiProofreadEngine.applyResult(
                        book = book,
                        chapter = chapter,
                        proofreadContent = finalContent,
                        extractedDelta = outcome.extractedDelta,
                        saveContext = AiProofreadConfig.includeContext && AiProofreadConfig.autoExtractContext,
                        expectedChapterUrl = outcome.chapterUrl.takeIf { it.isNotEmpty() },
                        expectedSourceRaw = outcome.sourceRawSnapshot,
                        forceOverwrite = forceOverwrite,
                        changeSummary = outcome.changeSummary,
                        diffLine = outcome.diffLine,
                    )
                }
            }
            saved.onSuccess { status ->
                if (status == ApplyResultStatus.BACKUP_FAILED) {
                    binding.tvApply.isEnabled = true
                    binding.tvStatus.text = getString(R.string.ai_proofread_backup_failed)
                    toastOnUi(R.string.ai_proofread_backup_failed)
                    return@onSuccess
                }
                if (status == ApplyResultStatus.CONFLICT_CHAPTER_CHANGED) {
                    // 章节身份已变化或章节已不存在：禁止强制覆盖，防止用旧章结果覆盖新章
                    binding.tvApply.isEnabled = false
                    binding.tvStatus.text = getString(R.string.ai_proofread_chapter_changed_cannot_apply)
                    toastOnUi(R.string.ai_proofread_chapter_changed_cannot_apply)
                    return@onSuccess
                }
                if (status != ApplyResultStatus.APPLIED) {
                    binding.tvApply.isEnabled = true
                    binding.tvStatus.text = getString(R.string.ai_proofread_conflict_status)
                    alert(titleResource = R.string.ai_proofread_conflict_dialog_title) {
                        setMessage(R.string.ai_proofread_conflict_dialog_msg)
                        positiveButton(R.string.ai_proofread_conflict_overwrite) {
                            applyAndSave(forceOverwrite = true)
                        }
                        negativeButton(R.string.ai_proofread_conflict_keep)
                    }
                    return@onSuccess
                }
                AiProofreadTaskManager.markManuallyApplied(targetBookUrl, targetChapterIndex, finalContent)
                if (ReadBook.book?.bookUrl == targetBookUrl &&
                    ReadBook.durChapterIndex == targetChapterIndex
                ) {
                    ReadBook.loadContent(targetChapterIndex, resetPageOffset = false)
                }
                toastOnUi(R.string.ai_proofread_applied)
                dismiss()
            }.onFailure { err ->
                binding.tvApply.isEnabled = true
                toastOnUi(
                    getString(
                        R.string.ai_proofread_failed,
                        err.localizedMessage ?: err.javaClass.simpleName
                    )
                )
            }
        }
    }
}
