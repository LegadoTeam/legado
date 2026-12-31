package io.legado.app.data.dao

import androidx.sqlite.db.SimpleSQLiteQuery
import io.legado.app.data.entities.BookSource
import java.io.ByteArrayOutputStream

// 在 SQLite 中按字节判断，避免旧设备整行装不进 CursorWindow 时将其误当成缺失。
internal const val SOURCE_FITS_WINDOW = """
    coalesce(length(cast(bookUrlPattern as blob)), 0) + coalesce(length(cast(jsLib as blob)), 0)
    + coalesce(length(cast(concurrentRate as blob)), 0) + coalesce(length(cast(header as blob)), 0)
    + coalesce(length(cast(loginUrl as blob)), 0) + coalesce(length(cast(loginUi as blob)), 0)
    + coalesce(length(cast(loginCheckJs as blob)), 0) + coalesce(length(cast(coverDecodeJs as blob)), 0)
    + coalesce(length(cast(bookSourceComment as blob)), 0) + coalesce(length(cast(variableComment as blob)), 0)
    + coalesce(length(cast(exploreUrl as blob)), 0) + coalesce(length(cast(exploreScreen as blob)), 0)
    + coalesce(length(cast(searchUrl as blob)), 0) + coalesce(length(cast(ruleExplore as blob)), 0)
    + coalesce(length(cast(ruleSearch as blob)), 0) + coalesce(length(cast(ruleBookInfo as blob)), 0)
    + coalesce(length(cast(ruleToc as blob)), 0) + coalesce(length(cast(ruleContent as blob)), 0)
    + coalesce(length(cast(ruleReview as blob)), 0) + coalesce(length(cast(mainJs as blob)), 0)
    <= 1048576
"""

private const val CHUNK_BYTES = 512 * 1024

internal fun BookSourceDao.readSourceScript(key: String): String? = readTextColumn(key, "mainJs")

// 列名只来自本文件中的固定列表。按字节拼好再解码，避免截断中文或 emoji。
private fun BookSourceDao.readTextColumn(key: String, column: String): String? {
    // SQLite 的 substr 对空 BLOB 可能返回 NULL，保留空字符串与缺失值的区别。
    val sql = """
        select case when $column is not null then
            coalesce(substr(cast($column as blob), ?, ?), X'') end
        from book_sources where bookSourceUrl = ?
    """
    fun chunk(offset: Int) = sourceChunk(
        SimpleSQLiteQuery(sql, arrayOf<Any>(offset + 1, CHUNK_BYTES, key))
    )
    val first = chunk(0) ?: return null
    if (first.size < CHUNK_BYTES) return first.decodeToString()
    val bytes = ByteArrayOutputStream(CHUNK_BYTES * 2)
    bytes.write(first)
    do {
        val next = checkNotNull(chunk(bytes.size()))
        bytes.write(next)
    } while (next.size == CHUNK_BYTES)
    return bytes.toString("UTF-8")
}

internal fun BookSourceDao.restoreSourceText(source: BookSource): BookSource {
    fun text(column: String) = readTextColumn(source.bookSourceUrl, column)
    val converters = BookSource.Converters()
    return source.apply {
        bookUrlPattern = text("bookUrlPattern")
        jsLib = text("jsLib")
        concurrentRate = text("concurrentRate")
        header = text("header")
        loginUrl = text("loginUrl")
        loginUi = text("loginUi")
        loginCheckJs = text("loginCheckJs")
        coverDecodeJs = text("coverDecodeJs")
        bookSourceComment = text("bookSourceComment")
        variableComment = text("variableComment")
        exploreUrl = text("exploreUrl")
        exploreScreen = text("exploreScreen")
        searchUrl = text("searchUrl")
        ruleExplore = converters.stringToExploreRule(text("ruleExplore"))
        ruleSearch = converters.stringToSearchRule(text("ruleSearch"))
        ruleBookInfo = converters.stringToBookInfoRule(text("ruleBookInfo"))
        ruleToc = converters.stringToTocRule(text("ruleToc"))
        ruleContent = converters.stringToContentRule(text("ruleContent"))
        ruleReview = converters.stringToReviewRule(text("ruleReview"))
        mainJs = text("mainJs")
    }
}
