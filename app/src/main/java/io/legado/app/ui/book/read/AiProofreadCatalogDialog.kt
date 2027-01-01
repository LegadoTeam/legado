package io.legado.app.ui.book.read

import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.data.appDb
import io.legado.app.databinding.DialogRecyclerViewBinding
import io.legado.app.databinding.ItemAiProofreadCatalogBinding
import io.legado.app.help.ai.AiProofreadTaskManager
import io.legado.app.help.ai.BookContextMemoryStore
import io.legado.app.help.ai.BookProofreadContext
import io.legado.app.help.ai.ProofreadCatalogEntry
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.primaryColor
import io.legado.app.utils.setLayout
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 本书已校对目录弹窗：展示本书已校对章节（左侧为章节与已校对状态，右侧徽标区分已应用/未应用），
 * 点击可查看保存的修改说明，并支持跳转到对应章节。
 */
class AiProofreadCatalogDialog : BaseDialogFragment(R.layout.dialog_recycler_view) {

    companion object {
        private const val ARG_BOOK_URL = "bookUrl"
        private const val ARG_CURRENT_CHAPTER_INDEX = "currentChapterIndex"
        private const val ARG_CURRENT_CHAPTER_URL = "currentChapterUrl"

        fun newInstance(
            bookUrl: String,
            currentChapterIndex: Int,
            currentChapterUrl: String,
        ): AiProofreadCatalogDialog = AiProofreadCatalogDialog().apply {
            arguments = Bundle().apply {
                putString(ARG_BOOK_URL, bookUrl)
                putInt(ARG_CURRENT_CHAPTER_INDEX, currentChapterIndex)
                putString(ARG_CURRENT_CHAPTER_URL, currentChapterUrl)
            }
        }
    }

    private val binding by viewBinding(DialogRecyclerViewBinding::bind)
    private val adapter by lazy { CatalogAdapter(requireContext()) }

    private val targetBookUrl: String
        get() = arguments?.getString(ARG_BOOK_URL).orEmpty()

    private val currentChapterIndex: Int
        get() = arguments?.getInt(ARG_CURRENT_CHAPTER_INDEX, -1) ?: -1

    private val currentChapterUrl: String
        get() = arguments?.getString(ARG_CURRENT_CHAPTER_URL).orEmpty()

    override fun onStart() {
        super.onStart()
        setLayout(0.92f, 0.78f)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.run {
            toolBar.setBackgroundColor(primaryColor)
            toolBar.setTitle(R.string.ai_proofread_catalog)
            recyclerView.layoutManager = LinearLayoutManager(requireContext())
            recyclerView.addItemDecoration(
                DividerItemDecoration(requireContext(), DividerItemDecoration.VERTICAL)
            )
            recyclerView.adapter = adapter
            tvOk.isVisible = true
            tvOk.setOnClickListener { dismiss() }
        }
        loadCatalogEntries()
    }

    private fun loadCatalogEntries() {
        val bookUrl = targetBookUrl
        if (bookUrl.isBlank()) {
            showEmpty()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val entries = withContext(IO) {
                val context = BookContextMemoryStore.load(bookUrl)
                val tocChapters = appDb.bookChapterDao.getChapterList(bookUrl)
                val liveStates = AiProofreadTaskManager.states.value.values.toList()
                BookProofreadContext.buildProofreadCatalogEntries(
                    context = context,
                    tocChapters = tocChapters,
                    liveStates = liveStates,
                )
            }
            withContext(Main) {
                val appliedCount = entries.count { it.applied }
                val unappliedCount = entries.size - appliedCount
                binding.toolBar.subtitle = getString(
                    R.string.ai_proofread_catalog_subtitle,
                    entries.size,
                    appliedCount,
                    unappliedCount,
                )
                if (entries.isEmpty()) {
                    showEmpty()
                } else {
                    binding.llEmpty.isVisible = false
                    binding.tvMsg.isVisible = false
                    binding.recyclerView.isVisible = true
                    adapter.setItems(entries)
                }
            }
        }
    }

    private fun showEmpty() {
        binding.recyclerView.isVisible = false
        binding.llEmpty.isVisible = true
        binding.tvMsg.isVisible = true
        binding.tvMsg.gravity = Gravity.CENTER
        binding.tvMsg.text = getString(R.string.ai_proofread_catalog_empty)
    }

    private fun isCurrentChapter(item: ProofreadCatalogEntry): Boolean {
        return if (currentChapterUrl.isNotBlank() && item.chapterUrl.isNotBlank()) {
            item.chapterUrl == currentChapterUrl
        } else {
            item.chapterIndex >= 0 && item.chapterIndex == currentChapterIndex
        }
    }

    private fun showEntryDetailDialog(item: ProofreadCatalogEntry) {
        val title = item.chapterTitle.ifBlank {
            getString(R.string.ai_proofread_chapter_fallback, (item.chapterIndex + 1).coerceAtLeast(1))
        }
        val stateLabel = if (item.applied) {
            getString(R.string.ai_proofread_status_applied)
        } else {
            getString(R.string.ai_proofread_status_unapplied)
        }
        val header = buildString {
            append(getString(R.string.ai_proofread_catalog_detail_state, stateLabel))
            if (item.diffLine.isNotBlank()) {
                append("\n")
                append(item.diffLine)
            }
        }
        val summaryText = item.changeSummary.ifBlank { getString(R.string.ai_proofread_summary_empty) }
        val message = "$header\n\n$summaryText"
        val canJump = item.inCurrentToc &&
            item.chapterIndex >= 0 &&
            !isCurrentChapter(item) &&
            activity is ReadBookActivity

        alert(title = title) {
            setMessage(message)
            if (canJump) {
                positiveButton(R.string.ai_proofread_catalog_jump) {
                    (activity as? ReadBookActivity)?.skipToChapter(item.chapterIndex)
                    dismiss()
                    (parentFragment as? AiProofreadDialog)?.dismiss()
                }
                negativeButton(R.string.ok)
            } else {
                positiveButton(R.string.ok)
            }
        }
    }

    private inner class CatalogAdapter(context: Context) :
        RecyclerAdapter<ProofreadCatalogEntry, ItemAiProofreadCatalogBinding>(context) {

        override fun getViewBinding(parent: ViewGroup): ItemAiProofreadCatalogBinding {
            return ItemAiProofreadCatalogBinding.inflate(inflater, parent, false)
        }

        override fun registerListener(
            holder: ItemViewHolder,
            binding: ItemAiProofreadCatalogBinding,
        ) {
            binding.root.setOnClickListener {
                getItem(holder.layoutPosition)?.let { showEntryDetailDialog(it) }
            }
        }

        override fun convert(
            holder: ItemViewHolder,
            binding: ItemAiProofreadCatalogBinding,
            item: ProofreadCatalogEntry,
            payloads: MutableList<Any>,
        ) {
            val chapterNumber = (item.chapterIndex + 1).coerceAtLeast(1)
            binding.tvChapterTitle.text = item.chapterTitle.ifBlank {
                getString(R.string.ai_proofread_chapter_fallback, chapterNumber)
            }
            binding.tvChapterStatus.text = when {
                !item.inCurrentToc -> getString(R.string.ai_proofread_status_proofread_detached)
                isCurrentChapter(item) -> getString(R.string.ai_proofread_status_proofread_current, chapterNumber)
                else -> getString(R.string.ai_proofread_status_proofread, chapterNumber)
            }
            if (item.applied) {
                binding.tvApplyStatus.text = getString(R.string.ai_proofread_status_applied)
                binding.tvApplyStatus.setTextColor(ContextCompat.getColor(context, R.color.success))
            } else {
                binding.tvApplyStatus.text = getString(R.string.ai_proofread_status_unapplied)
                binding.tvApplyStatus.setTextColor(ContextCompat.getColor(context, R.color.highlight))
            }
        }
    }
}
