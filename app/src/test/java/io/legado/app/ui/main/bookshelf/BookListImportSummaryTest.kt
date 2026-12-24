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

    @Test
    fun `backup and book list export skip placeholder books`() {
        val backup = projectFile("src/main/java/io/legado/app/help/storage/Backup.kt").readText()
        assertTrue(backup.contains("appDb.bookDao.all.filterNot { it.isImportPending }"))
        val item = projectFile("src/main/java/io/legado/app/ui/main/bookshelf/BookListItem.kt").readText()
        assertTrue(item.contains("books.filterNot { it.isImportPending }"))
    }

    @Test
    fun `import skips books already on shelf instead of replacing them`() {
        val coordinator = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/BookListImportCoordinator.kt"
        ).readText()
        assertTrue(coordinator.contains("appDb.bookDao.getBook(item.name, item.author) != null"))
    }

    @Test
    fun `backup and restore treat import groups like the all group`() {
        val backup = projectFile("src/main/java/io/legado/app/help/storage/Backup.kt").readText()
        // 分组整行连同 order 一起写入，和「全部」一样
        assertTrue(backup.contains("writeListToJson(appDb.bookGroupDao.all, \"bookGroup.json\", backupPath)"))
        val restore = projectFile("src/main/java/io/legado/app/help/storage/Restore.kt").readText()
        assertTrue(restore.contains("appDb.bookGroupDao.insert(*groups.toTypedArray())"))
        assertTrue(restore.contains("AppDatabase.insertDefaultImportGroups("))
        // 恢复时不再过滤这两个分组
        assertFalse(restore.contains("BookGroup.IdImporting"))
    }

    @Test
    fun `import groups cannot be deleted`() {
        val viewModel = projectFile("src/main/java/io/legado/app/ui/book/group/GroupViewModel.kt").readText()
        assertTrue(viewModel.contains("系统分组不可删除"))
        val editDialog = projectFile("src/main/java/io/legado/app/ui/book/group/GroupEditDialog.kt").readText()
        assertTrue(editDialog.contains("binding.btnDelete.visible(it.groupId > 0"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::exists)
}
