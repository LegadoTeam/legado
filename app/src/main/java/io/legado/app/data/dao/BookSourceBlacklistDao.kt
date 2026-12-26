package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.legado.app.data.entities.BOOK_SOURCE_QUERY_CHUNK_SIZE
import io.legado.app.data.entities.BookSourceBlacklist
import kotlinx.coroutines.flow.Flow

@Dao
interface BookSourceBlacklistDao {

    @Query("SELECT * FROM book_source_blacklist ORDER BY createdAt DESC")
    fun flowAll(): Flow<List<BookSourceBlacklist>>

    @Query("SELECT * FROM book_source_blacklist ORDER BY createdAt DESC")
    fun getAll(): List<BookSourceBlacklist>

    @Query("SELECT * FROM book_source_blacklist WHERE normalizedUrl = :normalizedUrl LIMIT 1")
    fun getByNormalizedUrl(normalizedUrl: String): BookSourceBlacklist?

    @Query("SELECT * FROM book_source_blacklist WHERE normalizedUrl IN (:keys)")
    fun getByNormalizedUrlsChunk(keys: List<String>): List<BookSourceBlacklist>

    fun getByNormalizedUrls(keys: Collection<String>): List<BookSourceBlacklist> {
        val distinctKeys = keys.asSequence().filter { it.isNotEmpty() }.distinct().toList()
        if (distinctKeys.isEmpty()) return emptyList()
        return distinctKeys.chunked(BOOK_SOURCE_QUERY_CHUNK_SIZE).flatMap { chunk ->
            getByNormalizedUrlsChunk(chunk)
        }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg items: BookSourceBlacklist)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(items: List<BookSourceBlacklist>)

    @Query("DELETE FROM book_source_blacklist WHERE normalizedUrl = :normalizedUrl")
    fun delete(normalizedUrl: String)

    @Query("DELETE FROM book_source_blacklist WHERE normalizedUrl IN (:keys)")
    fun deleteByNormalizedUrlsChunk(keys: List<String>)

    @Transaction
    fun deleteByNormalizedUrls(keys: Collection<String>) {
        val distinctKeys = keys.asSequence().filter { it.isNotEmpty() }.distinct().toList()
        if (distinctKeys.isEmpty()) return
        distinctKeys.chunked(BOOK_SOURCE_QUERY_CHUNK_SIZE).forEach { chunk ->
            deleteByNormalizedUrlsChunk(chunk)
        }
    }

    @Query("DELETE FROM book_source_blacklist")
    fun deleteAll()

    @Transaction
    fun replaceAll(items: List<BookSourceBlacklist>) {
        deleteAll()
        if (items.isNotEmpty()) {
            insert(items)
        }
    }

    @Query("SELECT COUNT(*) FROM book_source_blacklist")
    fun count(): Int
}
