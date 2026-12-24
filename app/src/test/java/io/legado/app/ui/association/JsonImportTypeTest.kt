package io.legado.app.ui.association

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class JsonImportTypeTest {

    @Test
    fun detectAllRuleTypesFromSingleObject() {
        assertEquals("bookshelf", jsonImportType(mapOf("name" to "书名", "author" to "作者")))
        assertEquals(
            "highlightRule",
            jsonImportType(mapOf("uuid" to "u", "pattern" to "p", "style" to "{}"))
        )
        assertEquals(
            "highlightRule",
            jsonImportType(mapOf("type" to "highlightRule", "rules" to emptyList<Any>()))
        )
        assertEquals("dictRule", jsonImportType(mapOf("name" to "词典", "showRule" to "r")))
        assertEquals("txtRule", jsonImportType(mapOf("name" to "目录", "rule" to "r")))
        assertEquals("replaceRule", jsonImportType(mapOf("name" to "替换", "pattern" to "p")))
        assertEquals("autoTask", jsonImportType(mapOf("cron" to "* * * * *", "script" to "")))
        assertEquals("bookSource", jsonImportType(mapOf("bookSourceUrl" to "u")))
        assertEquals("rssSource", jsonImportType(mapOf("sourceUrl" to "u")))
        assertEquals("theme", jsonImportType(mapOf("themeName" to "t")))
        assertEquals("httpTts", jsonImportType(mapOf("name" to "tts", "url" to "u")))
        assertNull(jsonImportType(emptyMap<String, Any?>()))
    }

    @Test
    fun readFirstJsonObjectSupportsArrayAndObject() {
        val array = """[{"name":"书名","author":"作者"}]"""
        val single = """{"cron":"* * * * *","script":"return 1"}"""
        assertEquals(
            "bookshelf",
            readFirstJsonObject(ByteArrayInputStream(array.toByteArray()))?.let(::jsonImportType)
        )
        assertEquals(
            "autoTask",
            readFirstJsonObject(ByteArrayInputStream(single.toByteArray()))?.let(::jsonImportType)
        )
        assertNull(readFirstJsonObject(ByteArrayInputStream("not json".toByteArray())))
    }
}
