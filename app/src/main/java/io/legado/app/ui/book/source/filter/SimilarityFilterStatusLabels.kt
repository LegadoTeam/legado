package io.legado.app.ui.book.source.filter

import android.content.Context
import androidx.annotation.StringRes
import io.legado.app.R
import io.legado.app.model.similarity.SimilarityFilterStatus

@StringRes
fun SimilarityFilterStatus.labelRes(): Int = when (this) {
    SimilarityFilterStatus.PASSED -> R.string.similarity_status_passed
    SimilarityFilterStatus.BOOK_NOT_FOUND -> R.string.similarity_status_book_not_found
    SimilarityFilterStatus.CHAPTER_NOT_FOUND -> R.string.similarity_status_chapter_not_found
    SimilarityFilterStatus.LENGTH_MISMATCH -> R.string.similarity_status_length_mismatch
    SimilarityFilterStatus.LOW_SIMILARITY -> R.string.similarity_status_low_similarity
    SimilarityFilterStatus.NETWORK_OR_ERROR -> R.string.similarity_status_network_error
    SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH -> R.string.similarity_status_unsupported
}

fun SimilarityFilterStatus.label(context: Context): String = context.getString(labelRes())

fun resolveSimilarityStatusLabel(context: Context, reasonOrDetail: String): String {
    val trimmed = reasonOrDetail.trim()
    if (trimmed.isEmpty()) return ""
    val matched = SimilarityFilterStatus.entries.firstOrNull { it.name == trimmed }
    return matched?.label(context) ?: trimmed
}
