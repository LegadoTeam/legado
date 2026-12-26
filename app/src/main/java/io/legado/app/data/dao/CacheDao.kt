package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.Cache

@Dao
interface CacheDao {

    @Query("select * from caches where `key` = :key")
    fun get(key: String): Cache?

    @Query("select value from caches where `key` = :key and (deadline = 0 or deadline > :now)")
    fun get(key: String, now: Long): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg cache: Cache)

    @Query("delete from caches where `key` = :key")
    fun delete(key: String)

    @Query(
        """select * from caches
        where (substr(`key`, 1, 2) = 'v_'
        or substr(`key`, 1, 9) = 'userInfo_'
        or substr(`key`, 1, 12) = 'loginHeader_'
        or substr(`key`, 1, 15) = 'sourceVariable_'
        or substr(`key`, 1, 8) = 'infoMap_')
        and (deadline = 0 or deadline > :now)"""
    )
    fun getRuntimeSourceCaches(now: Long): List<Cache>

    // v_<source>_<name> uses literal separators. If another separator is present in
    // the remaining name, prefer a longer registered source over the shorter prefix.
    @Query(
        """delete from caches where (
            substr(`key`, 1, length(:key) + 3) = 'v_' || :key || '_'
            and (instr(substr(`key`, length(:key) + 4), '_') = 0 or (
                not exists (select 1 from book_sources
                    where length(bookSourceUrl) > length(:key)
                    and substr(caches.`key`, 1, length(bookSourceUrl) + 3) = 'v_' || bookSourceUrl || '_')
                and not exists (select 1 from rssSources
                    where length(sourceUrl) > length(:key)
                    and substr(caches.`key`, 1, length(sourceUrl) + 3) = 'v_' || sourceUrl || '_')
            ))
        )
        or `key` = 'userInfo_' || :key
        or `key` = 'loginHeader_' || :key
        or `key` = 'sourceVariable_' || :key
        or `key` = 'infoMap_' || :key"""
    )
    fun deleteSourceVariables(key: String)

    @Query("delete from caches where deadline > 0 and deadline < :now")
    fun clearDeadline(now: Long)

}
