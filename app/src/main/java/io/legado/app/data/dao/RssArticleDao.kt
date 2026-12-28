package io.legado.app.data.dao

import androidx.room.*
import io.legado.app.data.entities.RssArticle
import kotlinx.coroutines.flow.Flow

// 订阅源的普通分类按换行分隔，保留独立的分类键供搜索文章重读。
internal const val RSS_SEARCH_CACHE_SORT = "\nlegado:rss-search"

// 正文规则会填充描述和额外变量，重复点击原列表项时保留这些结果。
internal fun RssArticle.matchesSearchResult(item: RssArticle): Boolean =
    origin == item.origin && link == item.link && sort == RSS_SEARCH_CACHE_SORT &&
        title == item.title && pubDate == item.pubDate && image == item.image &&
        content == item.content && type == item.type &&
        (item.description.isNullOrBlank() || description == item.description) &&
        variableMap.entries.containsAll(item.variableMap.entries)

@Dao
interface RssArticleDao {

    @Query("select * from rssArticles where origin = :origin and link = :link and sort = :sort")
    fun get(origin: String, link: String, sort: String): RssArticle?

    @Query(
        "select * from rssArticles where origin = :origin and link = :link " +
            "order by sort = '$RSS_SEARCH_CACHE_SORT' limit 1"
    )
    fun getByLink(origin: String, link: String): RssArticle?

    @Query(
        """select t1.link, t1.sort, t1.origin, t1.`order`, t1.title, t1.content, 
            t1.description, t1.image, t1.`group`, t1.pubDate, t1.variable, t1.type, t1.durPos, ifNull(t2.read, 0) as read
        from rssArticles as t1 left join rssReadRecords as t2
        on t1.link = t2.record  where t1.origin = :origin and t1.sort = :sort
        order by `order` desc"""
    )
    fun flowByOriginSort(origin: String, sort: String): Flow<List<RssArticle>>

    @Query(
        """select link, sort, origin, `order`, title, content, description, image,
            `group`, pubDate, variable, type, durPos, 0 as read
        from rssArticles where origin = :origin and sort = :sort
        order by `order` desc"""
    )
    fun flowByOriginSortWithoutHistory(origin: String, sort: String): Flow<List<RssArticle>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg rssArticle: RssArticle)

    @Transaction
    fun cacheSearchArticle(item: RssArticle): RssArticle {
        val cached = get(item.origin, item.link, RSS_SEARCH_CACHE_SORT)
        if (cached != null && cached.matchesSearchResult(item)) return cached
        val article = item.copy(sort = RSS_SEARCH_CACHE_SORT)
        insert(article)
        return article
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun append(vararg rssArticle: RssArticle)

    @Query("delete from rssArticles where origin = :origin and sort = :sort and `order` < :order")
    fun clearOld(origin: String, sort: String, order: Long)

    @Update
    fun update(vararg rssArticle: RssArticle)

    @Query("update rssArticles set origin = :origin where origin = :oldOrigin")
    fun updateOrigin(origin: String, oldOrigin: String)

    @Query("delete from rssArticles where origin = :origin")
    fun delete(origin: String)

}
