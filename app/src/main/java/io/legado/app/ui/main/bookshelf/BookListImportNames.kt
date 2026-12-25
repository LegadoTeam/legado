package io.legado.app.ui.main.bookshelf

/**
 * 书单导入的两个系统分组默认名称及重名后缀处理。
 * 只有首次创建系统分组时才会按已有分组名追加数字后缀，之后跟随用户的重命名。
 */
object BookListImportNames {
    const val IMPORTING = "导入中"
    const val IMPORT_FAILED = "导入失败"

    /**
     * 当已有同名自定义分组时，在系统分组名后追加从 2 开始的数字后缀，避开所有已用名称。
     */
    fun resolve(existingNames: Set<String>, base: String): String {
        if (base !in existingNames) return base
        var suffix = 2
        while ("$base$suffix" in existingNames) {
            suffix++
        }
        return "$base$suffix"
    }
}
