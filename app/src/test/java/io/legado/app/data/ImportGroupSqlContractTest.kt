package io.legado.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ImportGroupSqlContractTest {

    @Test
    fun `default import groups insert quotes reserved order column`() {
        val source = projectFile("src/main/java/io/legado/app/data/AppDatabase.kt").readText()
        val function = source.substringAfter("fun insertDefaultImportGroups")
            .substringBefore("internal fun placeImportGroupsBehindAll")
        assertTrue(function.contains("INSERT OR IGNORE INTO book_groups"))
        assertTrue(function.contains("`order`"))
        assertFalse(function.contains("put(\"order\""))
        val onOpen = source.substringAfter("override fun onOpen")
            .substringBefore("fun insertDefaultImportGroups")
        assertTrue(onOpen.contains("runCatching"))
        assertTrue(onOpen.contains("insertDefaultImportGroups(db)"))
    }

    @Test
    fun `import groups stay behind all by default and can be dragged afterwards`() {
        val source = projectFile("src/main/java/io/legado/app/data/AppDatabase.kt").readText()
        val insert = source.substringAfter("fun insertDefaultImportGroups")
            .substringBefore("internal fun placeImportGroupsBehindAll")
        // 只迁移一次，之后与「全部」一样可自由拖动
        assertTrue(insert.contains("if (!AppConfig.importGroupOrderPlaced)"))
        assertTrue(insert.contains("AppConfig.importGroupOrderPlaced = true"))
        val place = source.substringAfter("internal fun placeImportGroupsBehindAll")
        // 位置本来就对时直接返回，不写库
        assertTrue(place.contains("importingIndex == allIndex + 1 && failedIndex == allIndex + 2"))
        assertTrue(place.contains("result.add(targetIndex + 1, BookGroup.IdImporting)"))
        assertTrue(place.contains("result.add(targetIndex + 2, BookGroup.IdImportFailed)"))
        assertTrue(place.contains("UPDATE book_groups SET `order` = ? WHERE groupId = ?"))
        assertTrue(place.contains("db.beginTransaction()"))
        // 迁移只改排序，不增删分组、不改分组名
        assertFalse(place.contains("DELETE"))
        assertFalse(place.contains("groupName"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
