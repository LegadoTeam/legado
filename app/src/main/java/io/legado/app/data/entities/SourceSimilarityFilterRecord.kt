package io.legado.app.data.entities

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** Device-local similarity filter result; separate from bookSource import/export JSON. */
@Keep
@Entity(
    tableName = "source_similarity_filter_records",
    indices = [
        Index(value = ["checkedAt"]),
        Index(value = ["status"]),
    ],
    foreignKeys = [ForeignKey(
        entity = BookSource::class,
        parentColumns = ["bookSourceUrl"],
        childColumns = ["bookSourceUrl"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class SourceSimilarityFilterRecord(
    @PrimaryKey val bookSourceUrl: String,
    val benchmarkHash: String = "",
    val sourceRevision: String = "",
    val sourceUpdateTime: Long = 0L,
    val status: String = "",
    val similarity: Float = 0f,
    val jaccard: Float = 0f,
    val containment: Float = 0f,
    val lengthRatio: Float = 0f,
    val candidateCleanLength: Int = 0,
    val respondTime: Long = 0L,
    val matchedBookName: String = "",
    val matchedAuthor: String = "",
    val matchedChapterTitle: String = "",
    val contentPreview: String = "",
    val contentFingerprint: Long? = null,
    val detail: String = "",
    val checkedAt: Long = 0L,
    val hasMultipleCandidates: Boolean = false,
    val evaluatedMinLengthRatio: Float = 0f,
    val evaluatedMaxLengthRatio: Float = 0f,
    val evaluatedMinSimilarity: Float = 0f,
)
