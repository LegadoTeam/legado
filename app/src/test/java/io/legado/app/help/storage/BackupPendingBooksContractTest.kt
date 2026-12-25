package io.legado.app.help.storage

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BackupPendingBooksContractTest {

    @Test
    fun `backup and restore exclude pending import books and cancel running imports`() {
        val backup = projectFile("src/main/java/io/legado/app/help/storage/Backup.kt").readText()
        assertTrue(backup.contains("appDb.bookDao.all.filterNot { it.isImportPending }"))
        assertTrue(backup.contains("appDb.bookMemoDao.all().filter { it.bookUrl in shelfBookUrls }"))

        val restore = projectFile("src/main/java/io/legado/app/help/storage/Restore.kt").readText()
        assertTrue(restore.contains("BookListImportCoordinator.withImportStartsPaused"))
        assertTrue(restore.contains("if (restoredBooks.isNotEmpty()) BookListImportCoordinator.cancelAllImports()"))
        assertTrue(restore.contains("BookListImportCoordinator.clearRestoredImportPlaceholders()"))
        assertTrue(restore.contains("books.filterNot { it.isImportPending }"))

        val coordinator = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/BookListImportCoordinator.kt"
        ).readText()
        assertTrue(coordinator.contains("suspend fun cancelAllImports()"))
        assertTrue(coordinator.contains("importGeneration"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
