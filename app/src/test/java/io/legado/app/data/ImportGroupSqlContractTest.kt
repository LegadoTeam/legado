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

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
