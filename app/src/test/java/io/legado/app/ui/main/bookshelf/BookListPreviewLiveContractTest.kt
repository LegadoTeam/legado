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

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::exists)
}
