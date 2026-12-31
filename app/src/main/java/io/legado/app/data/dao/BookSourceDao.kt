package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteQuery
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BOOK_SOURCE_QUERY_CHUNK_SIZE
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceCheckState
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.utils.cnCompare
import io.legado.app.utils.splitNotBlank
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

private const val BOOK_SOURCE_NO_GROUP_FILTER = """
trim(coalesce(bookSourceGroup, ''), $GROUP_TRIM_CHARACTERS) in ('', '未分组')
"""

@Dao
interface BookSourceDao {

    @Query("select * from book_sources_part order by customOrder asc")
    fun flowAll(): Flow<List<BookSourcePart>>

    @Query(
        """select bp.*
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl 
        where b.bookSourceName like '%' || :searchKey || '%'
        or b.bookSourceGroup like '%' || :searchKey || '%'
        or b.bookSourceUrl like '%' || :searchKey || '%'
        or b.bookSourceComment like '%' || :searchKey || '%' 
        order by b.customOrder asc"""
    )
    fun flowSearch(searchKey: String): Flow<List<BookSourcePart>>

    @Query(
        """select bp.*
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl
        where b.bookSourceName like '%' || :searchKey || '%'
        or b.bookSourceGroup like '%' || :searchKey || '%'
        or b.bookSourceUrl like '%' || :searchKey || '%'
        or b.bookSourceComment like '%' || :searchKey || '%'
        or bp.checkDetail like '%' || :searchKey || '%'
        order by b.customOrder asc"""
    )
    fun flowSearchWithCheckDetail(searchKey: String): Flow<List<BookSourcePart>>

    @Query(
        """select bookSourceUrl from book_sources
        where bookSourceName like '%' || :searchKey || '%'
        or bookSourceGroup like '%' || :searchKey || '%'
        or bookSourceUrl like '%' || :searchKey || '%'
        or bookSourceComment like '%' || :searchKey || '%' 
        order by customOrder asc"""
    )
    fun searchKeys(searchKey: String): List<String>

    @Transaction
    fun search(searchKey: String): List<BookSource> = getBookSources(searchKeys(searchKey))

    @Query(
        """select bp.*
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl 
        where b.enabled = 1 
        and (b.bookSourceName like '%' || :searchKey || '%' 
        or b.bookSourceGroup like '%' || :searchKey || '%' 
        or b.bookSourceUrl like '%' || :searchKey || '%'  
        or b.bookSourceComment like '%' || :searchKey || '%')
        order by b.customOrder asc"""
    )
    fun flowSearchEnabled(searchKey: String): Flow<List<BookSourcePart>>

    @Query(
        """select t2.* from book_sources_part as t2
        where """ + NON_EMPTY_SOURCE_GROUP_CONDITION + """
        """ + SOURCE_GROUP_MEMBERSHIP_FILTER + """
        order by t2.customOrder asc"""
    )
    fun flowGroupSearch(sourceGroup: String): Flow<List<BookSourcePart>>

    @Query(
        """select t2.bookSourceUrl from book_sources as t2
        where """ + NON_EMPTY_SOURCE_GROUP_CONDITION + """
        """ + SOURCE_GROUP_MEMBERSHIP_FILTER + """
        order by t2.customOrder asc"""
    )
    fun groupSearchKeys(sourceGroup: String): List<String>

    @Transaction
    fun groupSearch(sourceGroup: String): List<BookSource> = getBookSources(groupSearchKeys(sourceGroup))

    @Query("select * from book_sources_part where enabled = 1 order by customOrder asc")
    fun flowEnabled(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where enabled = 0 order by customOrder asc")
    fun flowDisabled(): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where enabledExplore = 1 and hasExploreUrl = 1 order by customOrder asc"""
    )
    fun flowExplore(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where hasLoginUrl = 1 order by customOrder asc")
    fun flowLogin(): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where """ + BOOK_SOURCE_NO_GROUP_FILTER + """
        order by customOrder asc"""
    )
    fun flowNoGroup(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where enabledExplore = 1 order by customOrder asc")
    fun flowEnabledExplore(): Flow<List<BookSourcePart>>

    @Query("select * from book_sources_part where enabledExplore = 0 order by customOrder asc")
    fun flowDisabledExplore(): Flow<List<BookSourcePart>>

    @Query(
        """select * from book_sources_part 
        where enabledExplore = 1 
        and hasExploreUrl = 1 
        and (bookSourceGroup like '%' || :key || '%' 
            or bookSourceName like '%' || :key || '%') 
        order by customOrder asc"""
    )
    fun flowExplore(key: String): Flow<List<BookSourcePart>>

    @Query(
        """select t2.* from book_sources_part as t2
        where t2.enabledExplore = 1
        and t2.hasExploreUrl = 1
        and """ + NON_EMPTY_SOURCE_GROUP_CONDITION + """
        """ + SOURCE_GROUP_MEMBERSHIP_FILTER + """
        order by t2.customOrder asc"""
    )
    fun flowGroupExplore(sourceGroup: String): Flow<List<BookSourcePart>>

    @Query("select distinct bookSourceGroup from book_sources where trim(bookSourceGroup) <> ''")
    fun flowGroupsUnProcessed(): Flow<List<String>>

    @Query(
        """select distinct bookSourceGroup from book_sources 
        where enabled = 1 and trim(bookSourceGroup) <> ''"""
    )
    fun flowEnabledGroupsUnProcessed(): Flow<List<String>>

    @Query(
        """select distinct bookSourceGroup from book_sources 
        where enabledExplore = 1 
        and trim(exploreUrl) <> '' 
        and trim(bookSourceGroup) <> ''
        order by customOrder"""
    )
    fun flowExploreGroupsUnProcessed(): Flow<List<String>>

    @Query(
        """select bookSourceUrl from book_sources
        where bookSourceGroup like '%' || :group || '%' order by customOrder asc"""
    )
    fun getByGroupKeys(group: String): List<String>

    @Transaction
    fun getByGroup(group: String): List<BookSource> = getBookSources(getByGroupKeys(group))

    @Query(
        """select bookSourceUrl from book_sources
        where enabled = 1 
        and (bookSourceGroup = :group
            or bookSourceGroup like :group || ',%' 
            or bookSourceGroup like  '%,' || :group
            or bookSourceGroup like  '%,' || :group || ',%')
        order by customOrder asc"""
    )
    fun getEnabledByGroupKeys(group: String): List<String>

    @Transaction
    fun getEnabledByGroup(group: String): List<BookSource> = getBookSources(getEnabledByGroupKeys(group))

    @Query(
        """select t2.* from book_sources_part as t2
        where t2.enabled = 1
        """ + SOURCE_GROUP_MEMBERSHIP_FILTER + """
        order by t2.customOrder asc"""
    )
    fun getEnabledPartByGroup(sourceGroup: String): List<BookSourcePart>

    @Query(
        """select bookSourceUrl from book_sources
        where bookUrlPattern != 'NONE' and bookSourceType = :type order by customOrder asc"""
    )
    fun getEnabledByTypeKeys(type: Int): List<String>

    @Transaction
    fun getEnabledByType(type: Int): List<BookSource> = getBookSources(getEnabledByTypeKeys(type))

    fun getBookSourceAddBook(baseUrl: String): BookSource? =
        getBookSource(baseUrl)?.takeIf { it.enabled }

    @get:Query(
        """select bp.* 
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl
        where b.enabled = 1 
        and trim(b.bookUrlPattern) <> '' 
        and trim(b.bookUrlPattern) <> 'NONE' 
        order by b.customOrder"""
    )
    val hasBookUrlPattern: List<BookSourcePart>

    @get:Query("select bookSourceUrl from book_sources where bookSourceGroup is null or bookSourceGroup = ''")
    val noGroupKeys: List<String>

    @Transaction
    fun readNoGroup(): List<BookSource> = getBookSources(noGroupKeys)

    val noGroup: List<BookSource>
        get() = readNoGroup()

    @get:Query("select bookSourceUrl from book_sources order by customOrder asc")
    val allKeys: List<String>

    @Transaction
    fun readAllSources(): List<BookSource> {
        val keys = allKeys
        return getBookSources(keys).also { check(it.size == keys.size) { "书源读取不完整" } }
    }

    val all: List<BookSource>
        get() = readAllSources()

    @get:Query("select * from book_sources_part order by customOrder asc")
    val allPart: List<BookSourcePart>

    @get:Query("select bookSourceUrl from book_sources where enabled = 1 order by customOrder")
    val allEnabledKeys: List<String>

    @Transaction
    fun readAllEnabled(): List<BookSource> = getBookSources(allEnabledKeys)

    val allEnabled: List<BookSource>
        get() = readAllEnabled()

    @get:Query("select * from book_sources_part where enabled = 1 order by customOrder asc")
    val allEnabledPart: List<BookSourcePart>

    @get:Query("select bookSourceUrl from book_sources where enabled = 0 order by customOrder")
    val allDisabledKeys: List<String>

    @Transaction
    fun readAllDisabled(): List<BookSource> = getBookSources(allDisabledKeys)

    val allDisabled: List<BookSource>
        get() = readAllDisabled()

    @get:Query(
        """select bookSourceUrl from book_sources
        where """ + BOOK_SOURCE_NO_GROUP_FILTER
    )
    val allNoGroupKeys: List<String>

    @Transaction
    fun readAllNoGroup(): List<BookSource> = getBookSources(allNoGroupKeys)

    val allNoGroup: List<BookSource>
        get() = readAllNoGroup()

    @get:Query("select bookSourceUrl from book_sources where enabledExplore = 1 order by customOrder")
    val allEnabledExploreKeys: List<String>

    @Transaction
    fun readAllEnabledExplore(): List<BookSource> = getBookSources(allEnabledExploreKeys)

    val allEnabledExplore: List<BookSource>
        get() = readAllEnabledExplore()

    @get:Query("select bookSourceUrl from book_sources where enabledExplore = 0 order by customOrder")
    val allDisabledExploreKeys: List<String>

    @Transaction
    fun readAllDisabledExplore(): List<BookSource> = getBookSources(allDisabledExploreKeys)

    val allDisabledExplore: List<BookSource>
        get() = readAllDisabledExplore()

    @get:Query("select bookSourceUrl from book_sources where loginUrl is not null and loginUrl != ''")
    val allLoginKeys: List<String>

    @Transaction
    fun readAllLogin(): List<BookSource> = getBookSources(allLoginKeys)

    val allLogin: List<BookSource>
        get() = readAllLogin()

    @get:Query(
        """select bp.*
        from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl 
        where b.enabled = 1 and b.bookSourceType = 0 order by b.customOrder"""
    )
    val allTextEnabledPart: List<BookSourcePart>

    @get:Query(
        """select distinct bookSourceGroup from book_sources 
        where trim(bookSourceGroup) <> ''"""
    )
    val allGroupsUnProcessed: List<String>

    @get:Query(
        """select distinct bookSourceGroup from book_sources 
        where enabled = 1 and trim(bookSourceGroup) <> ''"""
    )
    val allEnabledGroupsUnProcessed: List<String>

    @Query("select * from book_sources where bookSourceUrl = :key and " + SOURCE_FITS_WINDOW)
    fun getSourceRow(key: String): BookSource?

    fun getBookSource(key: String): BookSource? =
        getSourceRow(key) ?: if (has(key)) readLargeSource(key) else null

    @Query("select * from book_sources where bookSourceUrl in (:keys) and " + SOURCE_FITS_WINDOW)
    fun getSourceRows(keys: List<String>): List<BookSource>

    // 保留筛选、备份的原始顺序。普通书源仍批量读取，只对超出窗口的行分块。
    @Transaction
    fun getBookSources(keys: List<String>): List<BookSource> =
        keys.distinct().chunked(BOOK_SOURCE_QUERY_CHUNK_SIZE).flatMap { batch ->
            val rows = getSourceRows(batch).associateBy { it.bookSourceUrl }
            batch.mapNotNull { key -> rows[key] ?: readLargeSource(key) }
        }

    @Transaction
    fun readLargeSource(key: String): BookSource? =
        getSourceMetadata(key)?.let { restoreSourceText(it) }

    @Query("""select bookSourceUrl, bookSourceName, bookSourceGroup, bookSourceType,
        customOrder, enabled, enabledExplore, enabledCookieJar, lastUpdateTime, respondTime,
        weight, eventListener, customButton, null as bookUrlPattern, null as jsLib,
        null as concurrentRate, null as header, null as loginUrl, null as loginUi,
        null as loginCheckJs, null as coverDecodeJs, null as bookSourceComment,
        null as variableComment, null as exploreUrl, null as exploreScreen, null as searchUrl,
        null as ruleExplore, null as ruleSearch, null as ruleBookInfo, null as ruleToc,
        null as ruleContent, null as ruleReview, null as mainJs
        from book_sources where bookSourceUrl = :key""")
    fun getSourceMetadata(key: String): BookSource?

    @RawQuery
    fun sourceChunk(query: SupportSQLiteQuery): ByteArray?

    @Query("select * from book_sources_part where bookSourceUrl = :key")
    fun getBookSourcePart(key: String): BookSourcePart?

    @Query("select count(*) from book_sources")
    fun allCount(): Int

    @Query("SELECT EXISTS(select 1 from book_sources where bookSourceUrl = :key)")
    fun has(key: String): Boolean

    @Transaction
    fun getMainJs(key: String): String? = readSourceScript(key)

    fun hasJsSource(key: String): Boolean {
        return !getMainJs(key).isNullOrBlank()
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertSources(vararg bookSource: BookSource)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveCheckStates(vararg states: BookSourceCheckState)

    @Query("select * from book_source_check_states")
    fun allCheckStates(): List<BookSourceCheckState>

    @Query("select * from book_source_check_states where bookSourceUrl = :url")
    fun getCheckState(url: String): BookSourceCheckState?

    @Transaction
    fun insert(vararg bookSource: BookSource) {
        insertSources(*bookSource)
        saveCheckStates(*bookSource.map { BookSourceCheckState(it.bookSourceUrl) }.toTypedArray())
    }

    @Update
    fun updateSources(vararg bookSource: BookSource)

    @Transaction
    fun update(vararg bookSource: BookSource) {
        for (source in bookSource) {
            val current = getBookSource(source.bookSourceUrl) ?: continue
            updateSources(source)
            if (current.checkContent() != source.checkContent()) {
                saveCheckStates(BookSourceCheckState(source.bookSourceUrl))
            }
        }
    }

    /** Commit the entire queue before starting any network request. */
    @Transaction
    fun beginCheck(sources: List<BookSourcePart>): List<BookSourcePart> = sources.map { selected ->
        val current = getBookSourcePart(selected.bookSourceUrl)
        if (current == null || current.lastUpdateTime != selected.lastUpdateTime ||
            current.checkRevision != selected.checkRevision) {
            selected.copy()
        } else {
            val state = BookSourceCheckState(selected.bookSourceUrl, sourceRevision = current.sourceRevision)
            saveCheckStates(state)
            selected.copy(checkStatus = state.status, checkRevision = state.revision,
                checkedAt = 0, checkDetail = "")
        }
    }

    @Query("""update book_source_check_states set status = :status, detail = :detail,
        checkedAt = :checkedAt where bookSourceUrl = :url and revision = :revision and status = 'NEEDS_CHECK'""")
    fun finishCheck(url: String, revision: String, status: String, detail: String, checkedAt: Long): Int

    @Query("update book_sources set respondTime = :respondTime where bookSourceUrl = :url")
    fun updateRespondTime(url: String, respondTime: Long)

    @Transaction
    fun completeCheck(selected: BookSourcePart, status: String, detail: String, respondTime: Long): Boolean {
        val updated = finishCheck(selected.bookSourceUrl, selected.checkRevision, status,
            detail, System.currentTimeMillis())
        if (updated == 0) return false
        updateRespondTime(selected.bookSourceUrl, respondTime)
        return true
    }

    fun completeCheck(selected: BookSourcePart, passed: Boolean, detail: String, respondTime: Long): Boolean =
        completeCheck(selected,
            if (passed) BookSourceCheckState.PASSED else BookSourceCheckState.FAILED,
            detail, respondTime)

    @Delete
    fun delete(vararg bookSource: BookSource)

    @Query("delete from book_sources where bookSourceUrl = :key")
    fun delete(key: String)

    @Transaction
    fun delete(bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            delete(bs.bookSourceUrl)
        }
    }

    @get:Query("select min(customOrder) from book_sources")
    val minOrder: Int

    @get:Query("select max(customOrder) from book_sources")
    val maxOrder: Int

    @get:Query(
        """select exists (select 1 
        from book_sources group by customOrder having count(customOrder) > 1)"""
    )
    val hasDuplicateOrder: Boolean

    @Query("update book_sources set enabled = :enable where bookSourceUrl = :bookSourceUrl")
    fun enable(bookSourceUrl: String, enable: Boolean)

    @Transaction
    fun enable(enable: Boolean, bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            enable(bs.bookSourceUrl, enable)
        }
    }

    @Query("update book_sources set enabledExplore = :enable where bookSourceUrl = :bookSourceUrl")
    fun enableExplore(bookSourceUrl: String, enable: Boolean)

    @Transaction
    fun enableExplore(enable: Boolean, bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            enableExplore(bs.bookSourceUrl, enable)
        }
    }

    @Query(
        """update book_sources 
        set customOrder = :customOrder where bookSourceUrl = :bookSourceUrl"""
    )
    fun upOrder(bookSourceUrl: String, customOrder: Int)

    @Transaction
    fun upOrder(bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            upOrder(bs.bookSourceUrl, bs.customOrder)
        }
    }

    fun upOrder(bookSource: BookSourcePart) {
        upOrder(bookSource.bookSourceUrl, bookSource.customOrder)
    }

    @Transaction
    fun upGroup(bookSourceUrl: String, bookSourceGroup: String) {
        val current = getBookSource(bookSourceUrl) ?: return
        if (current.bookSourceGroup != bookSourceGroup) update(current.copy(bookSourceGroup = bookSourceGroup))
    }

    @Transaction
    fun upGroup(bookSources: List<BookSourcePart>) {
        for (bs in bookSources) {
            bs.bookSourceGroup?.let { upGroup(bs.bookSourceUrl, it) }
        }
    }

    private fun dealGroups(list: List<String>): List<String> {
        val groups = linkedSetOf<String>()
        list.forEach {
            it.splitNotBlank(AppPattern.splitGroupRegex).forEach { group ->
                groups.add(group)
            }
        }
        return groups.sortedWith { o1, o2 ->
            o1.cnCompare(o2)
        }
    }

    fun allGroups(): List<String> = dealGroups(allGroupsUnProcessed)

    fun allEnabledGroups(): List<String> = dealGroups(allEnabledGroupsUnProcessed)

    fun flowGroups(): Flow<List<String>> {
        return flowGroupsUnProcessed().map { list ->
            dealGroups(list)
        }.flowOn(IO)
    }

    fun flowExploreGroups(): Flow<List<String>> {
        return flowExploreGroupsUnProcessed().map { list ->
            dealGroups(list)
        }.flowOn(IO)
    }

    fun flowEnabledGroups(): Flow<List<String>> {
        return flowEnabledGroupsUnProcessed().map { list ->
            dealGroups(list)
        }.flowOn(IO)
    }
}
