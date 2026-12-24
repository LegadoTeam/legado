package io.legado.app.ui.main.bookshelf

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BookListImportCoordinatorContractTest {

    @Test
    fun `placeholder insert skips existing books before hitting unique index`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/BookListImportCoordinator.kt"
        ).readText()
        val enqueue = source.substringAfter("fun enqueueImport")
            .substringBefore("fun retryFailedBooks")
        val skipIndex = enqueue.indexOf("appDb.bookDao.getBook(item.name, item.author) != null")
        val insertIndex = enqueue.indexOf("appDb.bookDao.insert(*it.toTypedArray())")
        assertTrue(skipIndex >= 0)
        assertTrue(insertIndex > skipIndex)

        val resolve = source.substringAfter("private suspend fun resolveBook")
            .substringBefore("private suspend fun searchBook")
        assertTrue(resolve.contains("existing.bookUrl != placeholder.bookUrl"))
        assertTrue(resolve.contains("!existing.isImportPending"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::exists)
}
