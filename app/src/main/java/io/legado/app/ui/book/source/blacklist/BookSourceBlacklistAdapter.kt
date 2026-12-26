package io.legado.app.ui.book.source.blacklist

import android.content.Context
import android.view.ViewGroup
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.data.entities.BookSourceBlacklist
import io.legado.app.databinding.ItemBookSourceBlacklistBinding
import io.legado.app.ui.book.source.filter.resolveSimilarityStatusLabel
import io.legado.app.utils.gone
import io.legado.app.utils.visible
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BookSourceBlacklistAdapter(
    context: Context,
    private val callback: Callback,
) : RecyclerAdapter<BookSourceBlacklist, ItemBookSourceBlacklistBinding>(context) {

    private val selectedKeys = linkedSetOf<String>()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    val selectedCount: Int
        get() = selectedKeys.size

    fun getSelectedKeys(): List<String> = selectedKeys.toList()

    fun getSelectedVisibleKeys(): List<String> =
        getItems().mapNotNull { item -> item.normalizedUrl.takeIf { it in selectedKeys } }

    fun restoreSelectedKeys(keys: Collection<String>) {
        selectedKeys.clear()
        selectedKeys.addAll(keys)
    }

    fun isAllVisibleSelected(): Boolean {
        val visible = getItems()
        return visible.isNotEmpty() && visible.all { it.normalizedUrl in selectedKeys }
    }

    fun selectAllVisible(select: Boolean) {
        val visible = getItems()
        if (select) {
            visible.forEach { selectedKeys.add(it.normalizedUrl) }
        } else {
            visible.forEach { selectedKeys.remove(it.normalizedUrl) }
        }
        notifyDataSetChanged()
        callback.onSelectionChanged()
    }

    fun pruneSelection(validKeys: Set<String>) {
        if (selectedKeys.retainAll(validKeys)) {
            callback.onSelectionChanged()
        }
    }

    override fun getViewBinding(parent: ViewGroup): ItemBookSourceBlacklistBinding {
        return ItemBookSourceBlacklistBinding.inflate(inflater, parent, false)
    }

    override fun convert(
        holder: ItemViewHolder,
        binding: ItemBookSourceBlacklistBinding,
        item: BookSourceBlacklist,
        payloads: MutableList<Any>,
    ) {
        binding.apply {
            cbSelect.setOnCheckedChangeListener(null)
            cbSelect.isChecked = item.normalizedUrl in selectedKeys
            tvName.text = item.bookSourceName.ifBlank { item.bookSourceUrl }
            tvUrl.text = item.bookSourceUrl.ifBlank { item.normalizedUrl }
            val timeStr = if (item.createdAt > 0L) timeFormat.format(Date(item.createdAt)) else ""
            val reasonText = buildString {
                val desc = item.detail.ifBlank { resolveSimilarityStatusLabel(context, item.reason) }
                if (desc.isNotBlank()) append(desc)
                if (timeStr.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(timeStr)
                }
            }
            if (reasonText.isNotEmpty()) {
                tvReason.text = reasonText
                tvReason.visible()
            } else {
                tvReason.gone()
            }
            cbSelect.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    selectedKeys.add(item.normalizedUrl)
                } else {
                    selectedKeys.remove(item.normalizedUrl)
                }
                callback.onSelectionChanged()
            }
        }
    }

    override fun registerListener(holder: ItemViewHolder, binding: ItemBookSourceBlacklistBinding) {
        binding.root.setOnClickListener {
            binding.cbSelect.isChecked = !binding.cbSelect.isChecked
        }
        binding.tvRemove.setOnClickListener {
            val item = getItem(holder.bindingAdapterPosition) ?: return@setOnClickListener
            callback.onRemoveSingle(item)
        }
    }

    interface Callback {
        fun onSelectionChanged()
        fun onRemoveSingle(item: BookSourceBlacklist)
    }
}
