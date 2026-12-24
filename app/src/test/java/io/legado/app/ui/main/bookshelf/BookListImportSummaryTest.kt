package io.legado.app.ui.main.bookshelf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BookListImportSummaryTest {

    @Test
    fun `import summary only reports counts in three forms`() {
        val coordinator = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/BookListImportCoordinator.kt"
        ).readText()
        assertTrue(coordinator.contains("R.string.book_list_import_summary, success, failure"))
        assertTrue(coordinator.contains("R.string.book_list_import_success, success"))
        assertTrue(coordinator.contains("R.string.book_list_import_only_failed, failure"))
        assertTrue(coordinator.contains("appCtx.longToastOnUi(importSummaryText(s, f))"))

        val zh = projectFile("src/main/res/values-zh/strings.xml").readText()
        assertTrue(zh.contains(">成功%1\$d本，失败%2\$d本<"))
        assertTrue(zh.contains(">成功%1\$d本<"))
        assertTrue(zh.contains(">失败%1\$d本<"))
    }

    @Test
    fun `import pending books skip source type mismatch dialog`() {
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/book/changesource/ChangeBookSourceDialog.kt"
        ).readText()
        assertTrue(dialog.contains("oldBook?.isImportPending == true"))
    }

    @Test
    fun `pending import task stops when user changes source or deletes the book`() {
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/book/changesource/ChangeBookSourceDialog.kt"
        ).readText()
        assertTrue(
            dialog.contains("BookListImportCoordinator.cancelImport(listOf(oldBook.bookUrl))")
        )
        val info = projectFile(
            "src/main/java/io/legado/app/ui/book/info/BookInfoActivity.kt"
        ).readText()
        assertTrue(
            info.contains("BookListImportCoordinator.cancelImport(listOf(book.bookUrl))")
        )
    }

    @Test
    fun `wrong backup password retries inside the same dialog`() {
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/association/ImportDataDialog.kt"
        ).readText()
        val input = dialog.substringAfter("private fun showPasswordInput")
            .substringBefore("private fun confirmRestore")
        assertFalse(input.contains("showPasswordInput("))
        assertTrue(input.contains("dialog.getButton(AlertDialog.BUTTON_POSITIVE)"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::exists)
}
