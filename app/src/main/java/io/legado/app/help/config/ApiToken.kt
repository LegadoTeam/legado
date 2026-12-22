package io.legado.app.help.config

import java.io.File
import java.security.SecureRandom
import java.util.Random

/**
 * 访问令牌的生成与外部目录镜像。
 *
 * 抽成纯逻辑便于单元测试；Android 相关的偏好读写仍在 [AppConfig]。
 */
internal object ApiToken {

    private const val CHARS = "0123456789abcdef"
    const val DEFAULT_LENGTH = 32

    fun generate(
        random: Random = SecureRandom(),
        length: Int = DEFAULT_LENGTH,
    ): String = buildString(length) {
        repeat(length) {
            append(CHARS[random.nextInt(CHARS.length)])
        }
    }

    /**
     * 手动令牌优先；没有手动令牌时才用自动令牌。
     */
    fun effectiveToken(manual: String?, auto: String?): String? =
        manual?.takeIf { it.isNotBlank() } ?: auto

    /**
     * 只有未手动设置令牌时，服务启动才轮换。
     */
    fun shouldRotate(manual: String?): Boolean = manual.isNullOrBlank()

    /**
     * 写入或删除镜像文件。
     * @param enabled 是否允许镜像；false 时删除文件
     */
    fun mirror(file: File, token: String?, enabled: Boolean) {
        if (!enabled || token.isNullOrBlank()) {
            file.delete()
            return
        }
        file.parentFile?.mkdirs()
        file.writeText(token)
    }
}
