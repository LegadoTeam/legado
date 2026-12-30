package io.legado.app.ui.book.read

import android.os.Bundle
import android.view.MenuItem
import android.view.View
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
import io.legado.app.help.ai.AiProofreadTaskManager
import io.legado.app.help.ai.AiProofreadTaskState
import io.legado.app.help.ai.ApplyResultStatus
import io.legado.app.help.ai.BookContextMemoryStore
import io.legado.app.help.ai.BookOriginalBackupStore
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

        fun newInstance(): AiProofreadDialog? {
            val book = ReadBook.book ?: return null
            val chapterIndex = ReadBook.durChapterIndex
            val title = ReadBook.curTextChapter
                ?.takeIf { it.chapter.bookUrl == book.bookUrl && it.chapter.index == chapterIndex }
                ?.title
                ?: book.durChapterTitle
                ?: ""
            return AiProofreadDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_BOOK_URL, book.bookUrl)
                    putInt(ARG_CHAPTER_INDEX, chapterIndex)
                    putString(ARG_CHAPTER_TITLE, title)
                }
            }
        }
    }

    private val binding by viewBinding(DialogAiProofreadBinding::bind)
    private var lastOutcome: AiProofreadOutcome? = null
    private var appliedOutcomeRef: AiProofreadOutcome? = null
    private var originalContent: String = ""
    private var proofreadDraft: String = ""
    private var showingOriginal: Boolean = false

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
        binding.toolBar.setBackgroundColor(primaryColor)
        binding.toolBar.title = getString(R.string.ai_proofread)
        if (targetChapterTitle.isNotBlank()) {
            binding.toolBar.subtitle = targetChapterTitle
        }
        binding.toolBar.inflateMenu(R.menu.ai_proofread)
        binding.toolBar.menu.applyTint(requireContext())
        binding.toolBar.setOnMenuItemClickListener(this)

        setupTabs()

        binding.tvCancel.onClick {
            AiProofreadTaskManager.cancel(targetBookUrl, targetChapterIndex)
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
        observeTaskState()
        loadInitialPreviewAndMaybeStart()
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
                binding.etContent.isVisible = tab.position == TAB_RESULT
                binding.svSummary.isVisible = tab.position == TAB_SUMMARY
                binding.svThinking.isVisible = tab.position == TAB_THINKING
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_ai_toggle_original -> toggleOriginalView(item)
            R.id.menu_ai_restore_original -> restoreOriginalContent()
            R.id.menu_ai_context_memory -> showContextMemoryDialog()
            R.id.menu_ai_retry -> startProofread()
            R.id.menu_ai_settings -> showDialogFragment<AiProofreadConfigDialog>()
        }
        return true
    }

    private fun observeTaskState() {
        val targetKey = AiProofreadTaskManager.keyOf(targetBookUrl, targetChapterIndex)
        viewLifecycleOwner.lifecycleScope.launch {
            AiProofreadTaskManager.states.collectLatest { map ->
                val state = map[targetKey] ?: return@collectLatest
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
                        setLoadingState(
                            true,
                            state.statusText.ifBlank { getString(R.string.ai_proofread_connecting) }
                        )
                        if (!showingOriginal && state.streamingContent.isNotEmpty()) {
                            binding.etContent.setText(state.streamingContent)
                        }
                        if (state.streamingThinking.isNotEmpty()) {
                            binding.tvThinking.text = state.streamingThinking
                        }
                    }

                    AiProofreadTaskState.Status.SUCCEEDED -> {
                        val outcome = state.outcome ?: return@collectLatest
                        originalContent = outcome.originalContent
                        if (prevAppliedRef !== outcome) {
                            binding.toolBar.menu.findItem(R.id.menu_ai_toggle_original)?.title =
                                getString(R.string.ai_proofread_view_original)
                            binding.etContent.isEnabled = true
                            binding.etContent.setText(outcome.proofreadContent)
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
                        setLoadingState(false, statusMessage)
                        refreshRestoreButtonVisibility()
                    }

                    AiProofreadTaskState.Status.FAILED -> {
                        binding.tvStart.text = getString(R.string.ai_proofread_retry)
                        binding.tvStart.onClick { startProofread() }
                        setLoadingState(
                            false,
                            getString(
                                R.string.ai_proofread_failed,
                                state.errorMessage.orEmpty()
                            )
                        )
                    }
                }
            }
        }
    }

    private data class InitialPreview(
        val content: String,
        val entityCount: Int,
        val configured: Boolean,
        val alreadyProofread: Boolean,
    )

    private fun loadInitialPreviewAndMaybeStart() {
        val existingTask = AiProofreadTaskManager.currentFor(targetBookUrl, targetChapterIndex)
        if (existingTask != null) {
            // 已有后台自动校对结果或正在运行的校对任务，直接展示，不重复发起请求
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
                    content = content,
                    entityCount = ctxMemory.totalEntityCount,
                    configured = AiProofreadConfig.isConfigured,
                    alreadyProofread = ctxMemory.isChapterProofread(targetChapterIndex),
                )
            }
            if (loaded == null) {
                binding.tvStatus.text = getString(R.string.ai_proofread_load_chapter_failed)
                return@launch
            }
            originalContent = loaded.content
            binding.etContent.setText(loaded.content)
            if (!loaded.configured) {
                binding.tvStatus.text = getString(R.string.ai_proofread_please_configure)
                binding.tvStart.text = getString(R.string.ai_proofread_config)
                binding.tvStart.onClick {
                    showDialogFragment<AiProofreadConfigDialog>()
                }
            } else if (loaded.alreadyProofread) {
                binding.tvStatus.text = getString(
                    R.string.ai_proofread_already_done_status,
                    loaded.entityCount,
                )
                binding.tvStart.text = getString(R.string.ai_proofread_retry)
                binding.tvStart.onClick { startProofread() }
            } else {
                val settings = AiProofreadConfig.snapshot()
                val onLabel = getString(R.string.ai_proofread_scope_on)
                val offLabel = getString(R.string.ai_proofread_scope_off)
                binding.tvStatus.text = getString(
                    R.string.ai_proofread_send_scope_status,
                    settings.model,
                    AiProofreadProtocol.formatTargetHost(settings.apiUrl),
                    loaded.content.length,
                    settings.effectivePreviousChapterCount,
                    if (settings.effectiveAutoExtractContext) onLabel else offLabel,
                    if (settings.effectiveIncludeBookMemo) onLabel else offLabel,
                )
                binding.tvStart.text = getString(R.string.ai_proofread_start)
                binding.tvStart.onClick { startProofread() }
            }
            refreshRestoreButtonVisibility()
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
        if (!AiProofreadConfig.isConfigured) {
            toastOnUi(R.string.ai_proofread_please_configure)
            showDialogFragment<AiProofreadConfigDialog>()
            return
        }
        val reset = resetOutcomeForRetry()
        lastOutcome = reset.lastOutcome
        appliedOutcomeRef = reset.appliedOutcomeRef
        proofreadDraft = reset.proofreadDraft
        showingOriginal = reset.showingOriginal
        binding.tvApply.isEnabled = false
        binding.tvDiffStats.isVisible = false
        binding.vSummaryDivider.isVisible = false
        binding.tvChangeSummary.text = getString(R.string.ai_proofread_summary_empty)
        binding.tvThinking.text = getString(R.string.ai_proofread_thinking_empty)
        binding.toolBar.menu.findItem(R.id.menu_ai_toggle_original)?.title =
            getString(R.string.ai_proofread_view_original)
        binding.tvStart.text = getString(R.string.ai_proofread_start)
        binding.tvStart.onClick { startProofread() }

        // 不再向引擎透传弹窗打开时的旧 originalContent，始终重新读取最新章节缓存作为发送文本与冲突基线
        AiProofreadTaskManager.start(
            bookUrl = targetBookUrl,
            chapterIndex = targetChapterIndex,
            sourceContent = null,
            initialStatusText = getString(R.string.ai_proofread_connecting),
            missingChapterError = getString(R.string.ai_proofread_load_chapter_failed),
        )
    }

    private fun setLoadingState(loading: Boolean, statusText: String) {
        binding.progressBar.isVisible = loading
        binding.tvStatus.text = statusText
        binding.tvStart.isEnabled = !loading
        binding.tvApply.isEnabled = isApplyButtonEnabled(loading, lastOutcome)
        binding.etContent.isEnabled = !loading && !showingOriginal
    }

    private fun toggleOriginalView(item: MenuItem) {
        if (lastOutcome == null) return
        if (binding.tabLayout.selectedTabPosition != TAB_RESULT) {
            binding.tabLayout.getTabAt(TAB_RESULT)?.select()
        }
        if (!showingOriginal) {
            proofreadDraft = binding.etContent.text?.toString().orEmpty()
            showingOriginal = true
            binding.etContent.setText(originalContent)
            binding.etContent.isEnabled = false
            item.title = getString(R.string.ai_proofread_view_result)
        } else {
            showingOriginal = false
            binding.etContent.setText(proofreadDraft)
            binding.etContent.isEnabled = true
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
                            BookContextMemoryStore.clear(targetBookUrl)
                            withContext(Main) {
                                toastOnUi(R.string.ai_proofread_context_cleared)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun restoreOriginalContent() {
        viewLifecycleOwner.lifecycleScope.launch {
            val restored = withContext(IO) {
                val book = ReadBook.book?.takeIf { it.bookUrl == targetBookUrl }
                    ?: appDb.bookDao.getBook(targetBookUrl)
                    ?: return@withContext false
                val chapter = appDb.bookChapterDao.getChapter(targetBookUrl, targetChapterIndex)
                    ?: return@withContext false
                AiProofreadEngine.restoreOriginal(book, chapter)
            }
            if (restored) {
                AiProofreadTaskManager.clearState(targetBookUrl, targetChapterIndex)
                if (ReadBook.book?.bookUrl == targetBookUrl &&
                    ReadBook.durChapterIndex == targetChapterIndex
                ) {
                    ReadBook.loadContent(targetChapterIndex, resetPageOffset = false)
                }
                toastOnUi(R.string.ai_proofread_restored_original)
                dismiss()
            } else {
                toastOnUi(R.string.ai_proofread_no_original_backup)
            }
        }
    }

    private fun applyAndSave(forceOverwrite: Boolean = false) {
        val outcome = lastOutcome ?: return
        val finalContent = if (showingOriginal) {
            proofreadDraft
        } else {
            binding.etContent.text?.toString().orEmpty()
        }.trim()
        if (finalContent.isEmpty()) {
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
                        ?: error(getString(R.string.ai_proofread_load_chapter_failed))
                    AiProofreadEngine.applyResult(
                        book = book,
                        chapter = chapter,
                        proofreadContent = finalContent,
                        extractedDelta = outcome.extractedDelta,
                        saveContext = AiProofreadConfig.includeContext && AiProofreadConfig.autoExtractContext,
                        expectedChapterUrl = outcome.chapterUrl.takeIf { it.isNotEmpty() },
                        expectedSourceRaw = outcome.sourceRawSnapshot,
                        forceOverwrite = forceOverwrite,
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
