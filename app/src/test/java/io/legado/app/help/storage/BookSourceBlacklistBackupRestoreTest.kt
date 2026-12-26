package io.legado.app.help.storage

import io.legado.app.data.entities.BookSourceBlacklist
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BookSourceBlacklistBackupRestoreTest {

    @Test
    fun `empty blacklist round trip produces empty reconciled list and clears stale entries`() {
        val dir = Files.createTempDirectory("blacklist-empty-roundtrip").toFile()
        try {
            val file = File(dir, "bookSourceBlacklist.json")
            file.writeText(GSON.toJson(emptyList<BookSourceBlacklist>()))

            val parsed = GSON.fromJsonArray<BookSourceBlacklist>(file.readText()).getOrThrow()
            assertTrue(parsed.isEmpty())

            val reconciled = reconcileBookSourceBlacklistForRestore(
                backupEntries = parsed,
                activeSourceNormalizedUrls = setOf("https://source-a.example"),
            )
            assertTrue(reconciled.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reconcile filters active sources deduplicates normalized urls and tolerates null elements`() {
        val rawJson = """
            [
              {"normalizedUrl":"https://source-a.example","bookSourceUrl":"https://source-a.example/","bookSourceName":"A","reason":"LOW_SIMILARITY","detail":"","createdAt":100},
              {"normalizedUrl":"https://source-b.example","bookSourceUrl":"HTTPS://SOURCE-B.EXAMPLE/","bookSourceName":"B old","reason":"BOOK_NOT_FOUND","detail":"","createdAt":100},
              {"normalizedUrl":"https://source-b.example","bookSourceUrl":"https://source-b.example","bookSourceName":"B new","reason":"LOW_SIMILARITY","detail":"newer","createdAt":200},
              {"normalizedUrl":"","bookSourceUrl":"   ","bookSourceName":"Empty","reason":"","detail":"","createdAt":50}
            ]
        """.trimIndent()
        val parsed = GSON.fromJsonArray<BookSourceBlacklist>(rawJson).getOrThrow()

        val reconciled = reconcileBookSourceBlacklistForRestore(
            backupEntries = listOf(null) + parsed,
            activeSourceNormalizedUrls = setOf("https://source-a.example"),
        )
        assertEquals(1, reconciled.size)
        val kept = reconciled.single()
        assertEquals("https://source-b.example", kept.normalizedUrl)
        assertEquals("B new", kept.bookSourceName)
        assertEquals(200L, kept.createdAt)
    }

    @Test
    fun `backup writes empty blacklist json and restore reconciles in transaction`() {
        val backup = projectFile("src/main/java/io/legado/app/help/storage/Backup.kt").readText()
        val restore = projectFile("src/main/java/io/legado/app/help/storage/Restore.kt").readText()
        val importOld = projectFile("src/main/java/io/legado/app/help/storage/ImportOldData.kt").readText()

        assertTrue(backup.contains("writeListToJson(bookSourceBlacklist, \"bookSourceBlacklist.json\", backupPath, writeEmpty = true)"))
        assertTrue(restore.contains("db.bookSourceBlacklistDao.replaceAll(reconciled)"))
        assertTrue(restore.contains("db.bookSourceBlacklistDao.deleteByNormalizedUrls(activeNormalizedUrls)"))
        assertTrue(importOld.contains("appDb.bookSourceBlacklistDao.deleteByNormalizedUrls(normalizedUrls)"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
