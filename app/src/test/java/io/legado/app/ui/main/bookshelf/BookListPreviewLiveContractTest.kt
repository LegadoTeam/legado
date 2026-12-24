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
                source.contains("bookListPreviewLive = MutableLiveData<List<BookListItem>>(emptyList())") ||
                    source.contains("bookListPreviewLive = MutableLiveData<List<io.legado.app.ui.main.bookshelf.BookListItem>>(emptyList())") ||
                    source.contains("bookListPreviewLive.value = emptyList()")
            )
        }
    }

    @Test
    fun `book list preview dialog shows confirm button`() {
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/main/bookshelf/ImportBookListDialog.kt"
        ).readText()
        assertTrue(dialog.contains("binding.tvOk.visible()"))
        assertTrue(dialog.contains("binding.tvCancel.visible()"))
    }

    @Test
    fun `save log default path matches backup default path`() {
        val about = projectFile(
            "src/main/java/io/legado/app/ui/about/AboutFragment.kt"
        ).readText()
        assertTrue(about.contains("saveLogTo(appCtx.externalFiles.absolutePath)"))
        assertFalse(about.contains("请去其他设置里打开"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::exists)
}
