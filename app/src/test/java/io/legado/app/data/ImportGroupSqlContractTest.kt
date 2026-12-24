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
            .substringBefore("private fun normalizeImportGroupOrder")
        assertTrue(function.contains("INSERT OR IGNORE INTO book_groups"))
        assertTrue(function.contains("`order`"))
        assertFalse(function.contains("put(\"order\""))
        val onOpen = source.substringAfter("override fun onOpen")
            .substringBefore("fun insertDefaultImportGroups")
        assertTrue(onOpen.contains("runCatching"))
        assertTrue(onOpen.contains("insertDefaultImportGroups(db)"))
    }

    @Test
    fun `import groups always stay right behind all group`() {
        val source = projectFile("src/main/java/io/legado/app/data/AppDatabase.kt").readText()
        val normalize = source.substringAfter("private fun normalizeImportGroupOrder")
        // 顺序本来就对时直接返回，老库升级或拖动分组后只迁移一次
        assertTrue(normalize.contains("importingIndex == allIndex + 1 && failedIndex == allIndex + 2"))
        assertTrue(normalize.contains("result.add(targetIndex + 1, BookGroup.IdImporting)"))
        assertTrue(normalize.contains("result.add(targetIndex + 2, BookGroup.IdImportFailed)"))
        assertTrue(normalize.contains("UPDATE book_groups SET `order` = ? WHERE groupId = ?"))
        assertTrue(normalize.contains("db.beginTransaction()"))
        assertTrue(normalize.contains("db.setTransactionSuccessful()"))
        // 迁移只改排序，不增删分组、不改分组名
        assertFalse(normalize.contains("DELETE"))
        assertFalse(normalize.contains("groupName"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
