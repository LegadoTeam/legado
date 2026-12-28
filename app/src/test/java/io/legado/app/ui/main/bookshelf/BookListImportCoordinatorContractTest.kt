package io.legado.app.ui.main.bookshelf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BookListImportCoordinatorContractTest {

    @Test
    fun `coordinator registers only the placeholders actually inserted`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/BookListImportCoordinator.kt"
        ).readText()
        val enqueue = source.substringAfter("fun enqueueImport")
            .substringBefore("fun retryFailedBooks")
        assertTrue(enqueue.contains("insertBookListPlaceholders(placeholders).also { inserted ->"))
        assertTrue(enqueue.contains("launchImport(inserted)"))
        assertFalse(enqueue.contains("bookDao.insert("))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::exists)
}
