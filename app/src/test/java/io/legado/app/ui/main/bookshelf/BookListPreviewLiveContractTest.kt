package io.legado.app.ui.main.bookshelf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BookListPreviewLiveContractTest {

    @Test
    fun `book list preview live data never emits null`() {
        val root = projectFile("src/main/java/io/legado/app")
        val sources = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.readText() }
            .filter { "bookListPreviewLive" in it }
            .toList()
        assertTrue(sources.size >= 5)
        sources.forEach { source ->
            assertFalse(source.contains("bookListPreviewLive.value = null"))
            assertTrue(
                source.contains("bookListPreviewLive = MutableLiveData(BookListPreview(emptyList(), 0))") ||
                    source.contains("ImportBookListDialog(preview.items, preview.groupId)") ||
                    source.contains("bookListPreviewLive = MutableLiveData<List<io.legado.app.ui.main.bookshelf.BookListItem>>(emptyList())") ||
                    source.contains("bookListPreviewLive.value = emptyList()")
            )
        }
    }

    @Test
    fun `book list preview dialog shows confirm and cancel buttons`() {
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/ImportBookListDialog.kt"
        ).readText()
        assertTrue(dialog.contains("binding.tvOk.visible()"))
        assertTrue(dialog.contains("binding.tvCancel.visible()"))
        assertFalse(dialog.contains("binding.tvOk.text"))
        assertTrue(dialog.contains("R.string.select_all_count"))
        assertTrue(dialog.contains("R.string.select_cancel_count"))
    }

    @Test
    fun `save log keeps backup directory as default save target`() {
        val about = projectFile(
            "src/main/java/io/legado/app/ui/about/AboutFragment.kt"
        ).readText()
        // 已设备份目录时，保存日志仍默认写入备份目录
        assertTrue(about.contains("AppConfig.backupPath"))
        assertTrue(about.contains("saveLogTo(backupPath)"))
        // 未配置时使用备份设置页显示的默认目录，不能把成品存进备份临时目录
        assertTrue(about.contains("R.string.default_path"))
        assertTrue(about.contains("saveLogTo(appCtx.externalFiles.absolutePath)"))
        assertFalse(about.contains("saveLogTo(Backup.backupPath)"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::exists)
}
