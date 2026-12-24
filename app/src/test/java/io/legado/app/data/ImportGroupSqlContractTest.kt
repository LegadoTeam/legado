package io.legado.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ImportGroupSqlContractTest {

    @Test
    fun `default import groups insert quotes reserved order column`() {
        val source = projectFile("src/main/java/io/legado/app/data/AppDatabase.kt").readText()
        val function = source.substringAfter("private fun insertDefaultImportGroups")
        assertTrue(function.contains("INSERT OR IGNORE INTO book_groups"))
        assertTrue(function.contains("`order`"))
        assertFalse(function.contains("put(\"order\""))
        val onOpen = source.substringAfter("override fun onOpen")
            .substringBefore("private fun insertDefaultImportGroups")
        assertTrue(onOpen.contains("runCatching"))
        assertTrue(onOpen.contains("insertDefaultImportGroups(db)"))
    }

    @Test
    fun `import groups always stay right behind all group`() {
        val source = projectFile("src/main/java/io/legado/app/data/AppDatabase.kt").readText()
        val function = source.substringAfter("private fun insertDefaultImportGroups")
            .substringBefore("private fun queryGroupOrder")
        // 「导入中」「导入失败」始终紧跟「全部」，老库升级与用户手动拖动后都会自动拉回
        assertTrue(function.contains("importingOrder != allOrder + 1"))
        assertTrue(function.contains("failedOrder != allOrder + 2"))
        assertTrue(function.contains("UPDATE book_groups SET `order` = `order` + 2"))
        assertTrue(function.contains("allOrder + 1"))
        assertTrue(function.contains("allOrder + 2"))
        assertTrue(source.contains("private fun queryGroupOrder"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
