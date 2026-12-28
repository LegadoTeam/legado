package io.legado.app.api.controller

import io.legado.app.data.entities.BookSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceImportTest {

    @Test
    fun `replace mode is case insensitive and trimmed`() {
        assertTrue(BookSourceImport.isReplace("replace"))
        assertTrue(BookSourceImport.isReplace("REPLACE"))
        assertTrue(BookSourceImport.isReplace(" Replace "))
        assertFalse(BookSourceImport.isReplace("merge"))
        assertFalse(BookSourceImport.isReplace(null))
    }

    @Test
    fun `blank entries are filtered out`() {
        val valid = BookSource(bookSourceUrl = "https://a.example", bookSourceName = "A")
        val blankName = BookSource(bookSourceUrl = "https://b.example", bookSourceName = " ")
        val blankUrl = BookSource(bookSourceUrl = "", bookSourceName = "C")

        assertEquals(
            listOf(valid),
            BookSourceImport.validSources(listOf(valid, blankName, blankUrl)),
        )
    }

    @Test
    fun `null and empty input yields empty list`() {
        assertTrue(BookSourceImport.validSources(null).isEmpty())
        assertTrue(BookSourceImport.validSources(emptyList()).isEmpty())
    }
}
