package io.legado.app.help.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.KeyGenerator

class ApiTokenCipherTest {

    private fun key() = KeyGenerator.getInstance("AES")
        .apply { init(256) }
        .generateKey()

    @Test
    fun `encrypt and decrypt round trip`() {
        val key = key()
        val plain = "0123456789abcdef0123456789abcdef"

        val encrypted = ApiTokenCipher.encrypt(plain, key)

        assertNotEquals(plain, encrypted)
        assertEquals(plain, ApiTokenCipher.decrypt(encrypted, key))
    }

    @Test
    fun `same plaintext encrypts to different payloads`() {
        val key = key()

        assertNotEquals(
            ApiTokenCipher.encrypt("token", key),
            ApiTokenCipher.encrypt("token", key),
        )
    }

    @Test
    fun `tampered payload is rejected`() {
        val key = key()
        val encrypted = ApiTokenCipher.encrypt("token", key)
        val chars = encrypted.toCharArray()
        val index = chars.size / 2
        chars[index] = if (chars[index] == 'A') 'B' else 'A'
        val tampered = String(chars)

        assertThrows(Exception::class.java) {
            ApiTokenCipher.decrypt(tampered, key)
        }
    }

    @Test
    fun `wrong key is rejected`() {
        val encrypted = ApiTokenCipher.encrypt("token", key())

        assertThrows(Exception::class.java) {
            ApiTokenCipher.decrypt(encrypted, key())
        }
    }
}
