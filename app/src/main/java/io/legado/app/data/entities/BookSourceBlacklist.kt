package io.legado.app.data.entities

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.PrimaryKey

@Keep
@Entity(tableName = "book_source_blacklist")
data class BookSourceBlacklist(
    @PrimaryKey val normalizedUrl: String = "",
    val bookSourceUrl: String = "",
    val bookSourceName: String = "",
    val reason: String = "",
    val detail: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)
