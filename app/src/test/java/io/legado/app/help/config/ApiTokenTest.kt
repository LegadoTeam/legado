package io.legado.app.help.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

class ApiTokenTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `generate produces 32 lowercase hex chars`() {
        val token = ApiToken.generate(Random(42))

        assertEquals(32, token.length)
        assertTrue(token.all { it in "0123456789abcdef" })
    }

    @Test
    fun `generate is deterministic per seed and rotates with a different seed`() {
        assertEquals(ApiToken.generate(Random(1)), ApiToken.generate(Random(1)))
        assertNotEquals(ApiToken.generate(Random(1)), ApiToken.generate(Random(2)))
    }

    @Test
    fun `manual token wins over auto token`() {
        assertEquals("manual", ApiToken.effectiveToken("manual", "auto"))
        assertEquals("auto", ApiToken.effectiveToken(null, "auto"))
        assertEquals("auto", ApiToken.effectiveToken("   ", "auto"))
        assertEquals(null, ApiToken.effectiveToken(null, null))
    }

    @Test
    fun `rotation is skipped when manual token exists`() {
        assertFalse(ApiToken.shouldRotate("manual"))
        assertTrue(ApiToken.shouldRotate(null))
        assertTrue(ApiToken.shouldRotate("  "))
    }

    @Test
    fun `mirror writes token when enabled`() {
        val file = tmp.newFile("api_token.txt")

        ApiToken.mirror(file, "abc123", enabled = true)

        assertTrue(file.exists())
        assertEquals("abc123", file.readText())
    }

    @Test
    fun `mirror deletes file when disabled or token blank`() {
        val disabled = tmp.newFile("disabled.txt").apply { writeText("old") }
        ApiToken.mirror(disabled, "abc123", enabled = false)
        assertFalse(disabled.exists())

        val blank = tmp.newFile("blank.txt").apply { writeText("old") }
        ApiToken.mirror(blank, null, enabled = true)
        assertFalse(blank.exists())
    }
}
