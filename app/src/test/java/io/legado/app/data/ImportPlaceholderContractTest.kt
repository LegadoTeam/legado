package io.legado.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 书单导入占位书相关约定：
 * 手动添加的书顶掉占位书后只停掉占位书自己的后台任务；占位书只参与
 * 「导入中」「导入失败」及所属自定义分组的封面预览；未分组统计要带按位与条件。
 */
class ImportPlaceholderContractTest {

    @Test
    fun `adding to shelf cancels the placeholder job it replaced`() {
        // 「加入书架」的两个入口：Book.save() 与 Book.savePreservingCustomCoverUrl()
        val book = projectFile("src/main/java/io/legado/app/data/entities/Book.kt").readText()
        val save = book.substringAfter("fun save()").substringBefore("fun delete()")
        val queryIndex = save.indexOf("getReplacedImportingBookUrl(name, author, bookUrl)")
        val insertIndex = save.indexOf("appDb.bookDao.insert(this)")
        val cancelIndex = save.indexOf("BookListImportCoordinator.cancelImport(listOf(replacedImporting))")
        assertTrue(queryIndex >= 0)
        assertTrue(insertIndex > queryIndex)
        assertTrue(cancelIndex > insertIndex)

        val extensions = projectFile(
            "src/main/java/io/legado/app/help/book/BookExtensions.kt"
        ).readText()
        val savePreserving = extensions.substringAfter("fun Book.savePreservingCustomCoverUrl()")
            .substringBefore("fun Book.primaryStr()")
        assertTrue(savePreserving.contains("getReplacedImportingBookUrl(name, author, bookUrl)"))
        assertTrue(
            savePreserving.contains(
                "BookListImportCoordinator.cancelImport(listOf(replacedImporting))"
            )
        )

        // 批量写入（恢复备份、导入旧数据）不参与替换取消
        val dao = projectFile("src/main/java/io/legado/app/data/dao/BookDao.kt").readText()
        val daoInsert = dao.substringAfter("fun insert(vararg book: Book)")
            .substringBefore("fun insertIgnore")
        assertFalse(daoInsert.contains("BookListImportCoordinator"))

        // 只取消被顶掉那本书自己的任务，不动其它任务
        val coordinator = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/BookListImportCoordinator.kt"
        ).readText()
        val cancel = coordinator.substringAfter("fun cancelImport(bookUrls: Collection<String>)")
            .substringBefore("suspend fun cancelAllImports")
        assertTrue(cancel.contains("activeJobs[url]?.cancel()"))
        assertFalse(cancel.contains("importGeneration.incrementAndGet()"))
    }

    @Test
    fun `commit does not overwrite the book added by hand`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/BookListImportCoordinator.kt"
        ).readText()
        val commit = source.substringAfter("private fun commitResult")
            .substringBefore("private suspend fun notifyIfFinished")
        // 落库前二次确认占位书还在，被顶掉则放弃并保持原状态
        assertTrue(commit.contains("val stillPlaceholder = appDb.bookDao.getBook(current.bookUrl)"))
        assertTrue(commit.contains("if (stillPlaceholder == null || !stillPlaceholder.isImporting)"))
        assertTrue(commit.contains("abandoned = true"))
        assertTrue(commit.contains("if (abandoned) return"))
    }

    @Test
    fun `bookshelf preview includes placeholders only for import groups`() {
        val dao = projectFile("src/main/java/io/legado/app/data/dao/BookDao.kt").readText()
        val queryIndex = dao.indexOf("fun flowBookshelfBooks()")
        val query = dao.substring(dao.lastIndexOf("@Query(", queryIndex), queryIndex)
        assertTrue(query.contains("type & \${BookType.notShelf} = 0"))
        assertFalse(query.contains("BookType.importing"))
        assertFalse(query.contains("BookType.importFailed"))

        val item = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/style2/BookshelfGroupItem.kt"
        ).readText()
        assertTrue(item.contains("val isImportPending = type and BookType.importing > 0"))
        assertTrue(item.contains("BookGroup.IdAll -> !isImportPending"))
        assertTrue(item.contains("BookGroup.IdNetNone -> !isImportPending"))
    }

    @Test
    fun `no group size query filters by group bitmask`() {
        val dao = projectFile("src/main/java/io/legado/app/data/dao/BookDao.kt").readText()
        val index = dao.indexOf("val noGroupSize")
        val query = dao.substring(dao.lastIndexOf("@get:Query(", index), index)
        assertTrue(query.contains("(SELECT sum(groupId) FROM book_groups) & `group` = 0"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
