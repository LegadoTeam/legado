package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder

class RestoreRequestTest {

    @Test
    fun `parses raw json body`() {
        val payload = RestoreRequest.parse(
            """{"url":"http://nas/backup.zip","restart":true}"""
        )

        assertNotNull(payload)
        assertEquals("http://nas/backup.zip", payload!!.url)
        assertEquals(true, payload.restart)
    }

    @Test
    fun `parses form encoded postData`() {
        val json = """{"url":"http://a/b.zip"}"""
        val encoded = "postData=" + URLEncoder.encode(json, "UTF-8")

        val payload = RestoreRequest.parse(encoded)

        assertEquals("http://a/b.zip", payload?.url)
        assertNull(payload?.restart)
    }

    @Test
    fun `rejects empty or malformed bodies`() {
        assertNull(RestoreRequest.parse(null))
        assertNull(RestoreRequest.parse("   "))
        assertNull(RestoreRequest.parse("not json"))
        assertNull(RestoreRequest.parse("""{"url":""}"""))
        assertNull(RestoreRequest.parse("""{"restart":true}"""))
    }

    @Test
    fun `parses restore mode`() {
        val lan = RestoreRequest.parse("""{"url":"http://a/b.zip","mode":"lan"}""")
        val full = RestoreRequest.parse("""{"url":"http://a/b.zip","mode":"full"}""")
        val none = RestoreRequest.parse("""{"url":"http://a/b.zip"}""")

        assertEquals("lan", lan?.mode)
        assertEquals("full", full?.mode)
        assertNull(none?.mode)
    }

    @Test
    fun `restart flag accepts only explicit true values`() {
        assertTrue(RestoreRequest.isTrueFlag("1"))
        assertTrue(RestoreRequest.isTrueFlag("true"))
        assertTrue(RestoreRequest.isTrueFlag("TRUE"))
        assertFalse(RestoreRequest.isTrueFlag("0"))
        assertFalse(RestoreRequest.isTrueFlag("yes"))
        assertFalse(RestoreRequest.isTrueFlag(null))
    }
}
