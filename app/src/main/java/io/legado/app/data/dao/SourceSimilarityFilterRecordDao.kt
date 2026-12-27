package io.legado.app.data.dao

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.legado.app.data.entities.BOOK_SOURCE_QUERY_CHUNK_SIZE
import io.legado.app.data.entities.SourceSimilarityFilterRecord

@Dao
interface SourceSimilarityFilterRecordDao {

    @Query("SELECT * FROM source_similarity_filter_records ORDER BY checkedAt DESC")
    fun getAll(): List<SourceSimilarityFilterRecord>

    @Query("SELECT * FROM source_similarity_filter_records WHERE benchmarkHash = :benchmarkHash")
    fun getByBenchmarkHash(benchmarkHash: String): List<SourceSimilarityFilterRecord>

    @Query("SELECT * FROM source_similarity_filter_records WHERE bookSourceUrl = :url LIMIT 1")
    fun getByUrl(url: String): SourceSimilarityFilterRecord?

    @Query("SELECT * FROM source_similarity_filter_records WHERE bookSourceUrl IN (:urls)")
    fun getByUrlsChunk(urls: List<String>): List<SourceSimilarityFilterRecord>

    fun getByUrls(urls: Collection<String>): List<SourceSimilarityFilterRecord> {
        val distinct = urls.asSequence().filter { it.isNotEmpty() }.distinct().toList()
        if (distinct.isEmpty()) return emptyList()
        return distinct.chunked(BOOK_SOURCE_QUERY_CHUNK_SIZE).flatMap { chunk ->
            getByUrlsChunk(chunk)
        }
    }

    @Query("SELECT EXISTS(SELECT 1 FROM book_sources WHERE bookSourceUrl = :url)")
    fun sourceExists(url: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(record: SourceSimilarityFilterRecord)

    @Transaction
    fun upsertIfSourceExists(record: SourceSimilarityFilterRecord): Boolean {
        if (!sourceExists(record.bookSourceUrl)) return false
        return try {
            insert(record)
            true
        } catch (_: SQLiteConstraintException) {
            false
        }
    }

    @Query("DELETE FROM source_similarity_filter_records")
    fun deleteAll()
}
