package io.legado.app.api.controller

import io.legado.app.data.entities.BookSource

/**
 * 批量导入书源的请求语义，抽成纯逻辑便于单元测试。
 */
internal object BookSourceImport {

    /** `mode=replace` 不区分大小写，其余（含空值）都按 merge 处理 */
    fun isReplace(mode: String?): Boolean =
        mode?.trim()?.equals("replace", ignoreCase = true) == true

    /** 名称或 URL 为空的条目不会写入数据库 */
    fun validSources(sources: List<BookSource>?): List<BookSource> =
        sources.orEmpty().filter {
            it.bookSourceName.isNotBlank() && it.bookSourceUrl.isNotBlank()
        }
}
