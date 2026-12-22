package io.legado.app.web

import androidx.annotation.Keep
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import java.net.URLDecoder

/**
 * `/restoreBackupFromUrl` 的请求体解析。
 *
 * 同时接受两种写法：
 * - 原始 JSON：`{"url":"http://.../backup.zip","restart":true}`
 * - 表单编码：`postData=%7B%22url%22...%7D`
 */
internal object RestoreRequest {

    @Keep
    data class Payload(
        val url: String?,
        val restart: Boolean? = null,
        val mode: String? = null,
    )

    fun parse(postData: String?): Payload? {
        val raw = postData?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val json = when {
            raw.startsWith("{") -> raw
            raw.startsWith("postData=") -> runCatching {
                URLDecoder.decode(raw.removePrefix("postData="), "UTF-8")
            }.getOrDefault("")
            else -> raw
        }
        return GSON.fromJsonObject<Payload>(json)
            .getOrNull()
            ?.takeIf { !it.url.isNullOrBlank() }
    }

    fun isTrueFlag(value: String?): Boolean =
        value == "1" || value.equals("true", ignoreCase = true)
}
