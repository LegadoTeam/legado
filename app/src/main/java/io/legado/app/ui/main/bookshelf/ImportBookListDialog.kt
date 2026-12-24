package io.legado.app.ui.main.bookshelf

import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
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

    constructor(items: List<BookListItem>, groupId: Long) : this() {
        arguments = Bundle().apply {
            putParcelableArrayList("items", ArrayList(items))
            putLong("groupId", groupId)
        }
    }

    private val binding by viewBinding(DialogRecyclerViewBinding::bind)
    /** 系统分享/长按打开等临时入口在选完书后关闭宿主 Activity */
    var onDismissAction: (() -> Unit)? = null

    @Suppress("DEPRECATION")
    private val items: List<BookListItem>
        get() = arguments?.getParcelableArrayList<BookListItem>("items").orEmpty()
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
        val selected = items.indices.toMutableSet()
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
            BookListImportCoordinator.enqueueImport(chosen, groupId) {
                if (isAdded) dismiss()
            }
        }
        upFooter(selected)
    }

    private fun upFooter(selected: Set<Int>) {
        binding.tvFooterLeft.visible()
        binding.tvCancel.visible()
        binding.tvOk.visible()
        binding.tvFooterLeft.text = if (selected.size == items.size) {
            getString(R.string.book_list_import_deselect_all)
        } else {
            getString(R.string.book_list_import_select_all)
        }
        binding.tvOk.text = getString(
            R.string.book_list_import_selected_count,
            selected.size,
            items.size
        )
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (activity?.isChangingConfigurations != true) onDismissAction?.invoke()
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
