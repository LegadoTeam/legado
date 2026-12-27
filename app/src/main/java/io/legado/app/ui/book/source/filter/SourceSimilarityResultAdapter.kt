package io.legado.app.ui.book.source.filter

import android.content.Context
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import io.legado.app.R
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.databinding.ItemSimilarityFilterResultBinding
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.utils.gone
import io.legado.app.utils.visible

class SourceSimilarityResultAdapter(
    context: Context,
    private val callback: Callback,
) : RecyclerAdapter<SimilarityFilterItemResult, ItemSimilarityFilterResultBinding>(context) {

    private var selectedUrls: Set<String> = emptySet()
    private var bookshelfCounts: Map<String, Int> = emptyMap()

    fun submitData(
        items: List<SimilarityFilterItemResult>,
        selected: Set<String>,
        bookshelf: Map<String, Int>,
    ) {
        selectedUrls = selected
        bookshelfCounts = bookshelf
        setItems(items)
    }

    fun updateSelectionAndBadges(selected: Set<String>, bookshelf: Map<String, Int>) {
        if (selectedUrls == selected && bookshelfCounts == bookshelf) return
        selectedUrls = selected
        bookshelfCounts = bookshelf
        notifyDataSetChanged()
    }

    override fun getViewBinding(parent: ViewGroup): ItemSimilarityFilterResultBinding {
        return ItemSimilarityFilterResultBinding.inflate(inflater, parent, false)
    }

    override fun convert(
        holder: ItemViewHolder,
        binding: ItemSimilarityFilterResultBinding,
        item: SimilarityFilterItemResult,
        payloads: MutableList<Any>,
    ) {
        binding.apply {
            val url = item.source.bookSourceUrl
            cbSelect.setOnCheckedChangeListener(null)
            cbSelect.isChecked = url in selectedUrls
            llItemContent.alpha = if (item.source.enabled) 1f else 0.55f
            tvSourceName.text = item.source.bookSourceName.ifBlank { url }

            val baseLabel = item.status.label(context)
            val (statusLabel, colorRes) = when (item.status) {
                SimilarityFilterStatus.PASSED ->
                    "$baseLabel ${(item.similarity * 100f).toInt()}%" to R.color.success
                SimilarityFilterStatus.LOW_SIMILARITY ->
                    "$baseLabel ${(item.similarity * 100f).toInt()}%" to R.color.error
                SimilarityFilterStatus.BOOK_NOT_FOUND,
                SimilarityFilterStatus.CHAPTER_NOT_FOUND,
                SimilarityFilterStatus.LENGTH_MISMATCH ->
                    baseLabel to R.color.error
                SimilarityFilterStatus.NETWORK_OR_ERROR,
                SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH ->
                    baseLabel to R.color.secondaryText
            }
            tvStatusTag.text = statusLabel
            tvStatusTag.setTextColor(ContextCompat.getColor(context, colorRes))

            val shelfCount = bookshelfCounts[url] ?: 0
            val isClusterBest = item.status == SimilarityFilterStatus.PASSED &&
                !item.isDuplicate &&
                item.confirmedSameSiteClusterSize > 1
            val hasWarningBadge = shelfCount > 0 ||
                item.source.hasLoginUrl ||
                item.duplicateHint.isNotBlank()
            val badges = buildList {
                if (shelfCount > 0) {
                    add(context.getString(R.string.similarity_filter_bookshelf_badge, shelfCount))
                }
                if (item.source.hasLoginUrl) {
                    add(context.getString(R.string.similarity_filter_login_badge))
                }
                val isAdvisoryDupHint = item.isDuplicate && item.duplicateMatchReason.isAdvisoryReview
                if (isNeedsManualReview(item) && !item.source.hasLoginUrl && !isAdvisoryDupHint) {
                    add(context.getString(R.string.similarity_filter_group_review))
                }
                if (isClusterBest) {
                    add(
                        context.getString(
                            R.string.similarity_filter_cluster_best_badge,
                            item.confirmedSameSiteClusterSize,
                        )
                    )
                }
                if (item.duplicateHint.isNotBlank()) {
                    add(item.duplicateHint)
                }
                if (item.fromCache) {
                    add(context.getString(R.string.similarity_filter_cached_badge))
                }
                if (!item.source.enabled) {
                    add(context.getString(R.string.disabled))
                }
            }
            val badgeColorRes = when {
                hasWarningBadge -> R.color.error
                isClusterBest -> R.color.success
                else -> R.color.secondaryText
            }
            tvBadges.setTextColor(ContextCompat.getColor(context, badgeColorRes))
            if (badges.isNotEmpty()) {
                tvBadges.text = badges.joinToString(" · ")
                tvBadges.visible()
            } else {
                tvBadges.gone()
            }

            tvDetail.text = item.detail.ifBlank { item.source.bookSourceUrl }
            val metaParts = buildList {
                if (item.matchedBookName.isNotBlank()) {
                    val bookTag = if (item.matchedAuthor.isNotBlank()) {
                        "《${item.matchedBookName}》/${item.matchedAuthor}"
                    } else {
                        "《${item.matchedBookName}》"
                    }
                    add(bookTag)
                }
                if (item.matchedChapterTitle.isNotBlank()) add(item.matchedChapterTitle)
                if (item.respondTime > 0L) add("${item.respondTime}ms")
                if (item.hostKey.isNotBlank()) add(item.hostKey)
            }
            tvMeta.text = metaParts.joinToString(" · ")

            cbSelect.setOnCheckedChangeListener { _, isChecked ->
                callback.onToggleSelection(url, isChecked)
            }
        }
    }

    override fun registerListener(holder: ItemViewHolder, binding: ItemSimilarityFilterResultBinding) {
        binding.root.setOnClickListener {
            val item = getItem(holder.bindingAdapterPosition) ?: return@setOnClickListener
            callback.onItemClick(item)
        }
    }

    interface Callback {
        fun onToggleSelection(url: String, checked: Boolean)
        fun onItemClick(item: SimilarityFilterItemResult)
    }
}
