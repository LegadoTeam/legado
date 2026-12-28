package io.legado.app.help.config

import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 手动访问令牌的加解密。
 *
 * 只做 AES/GCM 往返，密钥由调用方提供（设备端见 [ApiTokenKeyStore]），
 * 便于在 JVM 单测里用临时密钥验证。
 * 密文格式：base64(iv + ciphertext + tag)。
 */
internal object ApiTokenCipher {

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IV_BYTES = 12

    fun encrypt(plain: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val payload = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return payload.toByteString().base64()
    }

    fun decrypt(encoded: String, key: SecretKey): String {
        val payload = encoded.decodeBase64() ?: error("密文不是合法的 base64")
        require(payload.size > IV_BYTES) { "密文长度不足" }
        val iv = payload.substring(0, IV_BYTES).toByteArray()
        val ciphertext = payload.substring(IV_BYTES).toByteArray()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }
}
