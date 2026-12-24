package io.legado.app.ui.main.bookshelf

import org.junit.Assert.assertEquals
import org.junit.Test

class BookListItemParserTest {

    @Test
    fun parseValidBookListDedupAndKeepIntro() {
        val json = """
            [
              {"name":"书名一","author":"作者一","intro":"简介一"},
              {"name":"书名二"},
              {"name":"书名一","author":"作者一","intro":"重复"},
              {"name":"书名三","author":null}
            ]
        """.trimIndent()
        val items = parseBookList(json)
        assertEquals(
            listOf(
                BookListItem("书名一", "作者一", "简介一"),
                BookListItem("书名二", "", null),
                BookListItem("书名三", "", null),
            ),
            items
        )
        assertEquals("书名一 · 作者一", items.first().displayName)
        assertEquals("书名二", items[1].displayName)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectBlankName() {
        parseBookList("""[{"name":"  ","author":"作者"}]""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectNonArray() {
        parseBookList("""{"name":"书名","author":"作者"}""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectNonStringAuthor() {
        parseBookList("""[{"name":"书名","author":123}]""")
    }

    @Test(expected = io.legado.app.exception.NoStackTraceException::class)
    fun rejectEmptyList() {
        parseBookList("[]")
    }

    @Test
    fun resolveImportGroupNamesAvoidsExistingCustomGroups() {
        assertEquals("导入中", BookListImportNames.resolve(emptySet(), "导入中"))
        assertEquals("导入中2", BookListImportNames.resolve(setOf("导入中"), "导入中"))
        assertEquals(
            "导入中3",
            BookListImportNames.resolve(setOf("导入中", "导入中2"), "导入中")
        )
        assertEquals("导入失败2", BookListImportNames.resolve(setOf("导入失败"), "导入失败"))
    }
}
