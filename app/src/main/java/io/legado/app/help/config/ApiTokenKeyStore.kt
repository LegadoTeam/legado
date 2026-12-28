package io.legado.app.help.config

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * 手动令牌的加密密钥，保存在 Android Keystore，不随偏好文件落盘。
 *
 * 硬件支持时由 TEE/StrongBox 保护。卸载应用或清除数据后密钥失效，
 * 此时 [AppConfig] 读不出手动令牌，会回退到自动令牌。
 */
internal object ApiTokenKeyStore {

    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "legado_web_api_token"
    private const val KEY_SIZE = 256

    @Volatile
    private var cached: SecretKey? = null

    fun key(): SecretKey = cached ?: synchronized(this) {
        cached ?: loadOrCreate().also { cached = it }
    }

    private fun loadOrCreate(): SecretKey {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (!keyStore.containsAlias(ALIAS)) {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE)
                .build()
            generator.init(spec)
            generator.generateKey()
        }
        val entry = keyStore.getEntry(ALIAS, null) as KeyStore.SecretKeyEntry
        return entry.secretKey
    }
}
