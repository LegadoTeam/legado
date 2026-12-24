package io.legado.app.ui.main.bookshelf

import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.databinding.DialogRecyclerViewBinding
import io.legado.app.databinding.ItemImportBookListBinding
import io.legado.app.lib.theme.primaryColor
import io.legado.app.utils.setLayout
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible

/**
 * 书单导入前的勾选与预览窗口。确认后立即关闭，后台继续加载书籍。
 */
class ImportBookListDialog() : BaseDialogFragment(R.layout.dialog_recycler_view) {

    constructor(items: List<BookListItem>, groupId: Long, finishOnDismiss: Boolean = false) : this() {
        initialItems = items
        arguments = Bundle().apply {
            putBoolean("finishOnDismiss", finishOnDismiss)
            putLong("groupId", groupId)
        }
    }

    private val binding by viewBinding(DialogRecyclerViewBinding::bind)
    // A book list with descriptions can exceed the system's saved-state transaction limit.
    // Keep both the rows and the selection together across configuration changes.
    private var initialItems: List<BookListItem>? = null
    private val preview by viewModels<Preview>()

    class Preview : ViewModel() {
        var items: List<BookListItem> = emptyList()
        val selected = mutableSetOf<Int>()
    }

    private val groupId: Long
        get() = arguments?.getLong("groupId", 0) ?: 0

    override fun onStart() {
        super.onStart()
        setLayout(0.9f, 0.9f)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.toolBar.setBackgroundColor(primaryColor)
        binding.toolBar.setTitle(R.string.book_list_import_preview)
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        initialItems?.let {
            preview.items = it
            preview.selected.addAll(it.indices)
            initialItems = null
        }
        val items = preview.items
        if (items.isEmpty()) {
            // Process death lost the draft. Never reconstruct a partial selection as "all".
            toastOnUi(R.string.book_list_preview_expired)
            dismissAllowingStateLoss()
            return
        }
        val selected = preview.selected
        val adapter = BookListAdapter(requireContext(), selected)
        adapter.setOnItemClickListener { holder, _ ->
            val position = holder.layoutPosition - adapter.getHeaderCount()
            if (position in items.indices) {
                if (position in selected) selected.remove(position) else selected.add(position)
                adapter.notifyItemChanged(holder.layoutPosition)
                upFooter(selected)
            }
        }
        binding.recyclerView.adapter = adapter
        adapter.setItems(items)

        binding.tvFooterLeft.setOnClickListener {
            if (selected.size == items.size) selected.clear() else selected.addAll(items.indices)
            adapter.notifyDataSetChanged()
            upFooter(selected)
        }
        binding.tvCancel.setOnClickListener { dismiss() }
        binding.tvOk.setOnClickListener {
            val chosen = items.filterIndexed { index, _ -> index in selected }
            if (chosen.isEmpty()) {
                toastOnUi(R.string.no_book_selected)
                return@setOnClickListener
            }
            binding.tvOk.isEnabled = false
            BookListImportCoordinator.enqueueImport(chosen, groupId)
            dismiss()
        }
        upFooter(selected)
    }

    private fun upFooter(selected: Set<Int>) {
        val items = preview.items
        binding.tvFooterLeft.visible()
        binding.tvCancel.visible()
        binding.tvOk.visible()
        binding.tvFooterLeft.text = if (selected.size == items.size) {
            getString(R.string.select_cancel_count, selected.size, items.size)
        } else {
            getString(R.string.select_all_count, selected.size, items.size)
        }
    }

    private class BookListAdapter(
        context: Context,
        private val selected: MutableSet<Int>,
    ) : RecyclerAdapter<BookListItem, ItemImportBookListBinding>(context) {

        override fun getViewBinding(parent: ViewGroup): ItemImportBookListBinding {
            return ItemImportBookListBinding.inflate(inflater, parent, false)
        }

        override fun convert(
            holder: ItemViewHolder,
            binding: ItemImportBookListBinding,
            item: BookListItem,
            payloads: MutableList<Any>
        ) {
            val position = holder.layoutPosition - getHeaderCount()
            binding.cbBook.isChecked = position in selected
            binding.cbBook.text = item.displayName
            binding.tvIntro.text = item.intro
            binding.tvIntro.visibility = if (item.intro.isNullOrBlank()) View.GONE else View.VISIBLE
        }

        override fun registerListener(
            holder: ItemViewHolder,
            binding: ItemImportBookListBinding,
        ) {
            binding.cbBook.isClickable = false
            binding.cbBook.isFocusable = false
        }
    }
}
