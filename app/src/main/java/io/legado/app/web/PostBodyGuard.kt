package io.legado.app.web

/**
 * POST 请求体边界，抽成纯逻辑便于单元测试。
 */
internal object PostBodyGuard {

    private const val JSON_LIMIT_BYTES = 32L * 1024 * 1024
    private const val LOCAL_BOOK_LIMIT_BYTES = 512L * 1024 * 1024

    fun limitBytes(uri: String): Long = when (uri) {
        "/addLocalBook" -> LOCAL_BOOK_LIMIT_BYTES
        else -> JSON_LIMIT_BYTES
    }

    /**
     * @param bodySize 无 Content-Length 时，缓冲区里已经读到的 body 字节数
     * @return 错误文案；null 表示可以继续解析/处理
     */
    fun check(
        uri: String,
        contentLength: String?,
        chunked: Boolean,
        bodySize: () -> Long,
    ): String? {
        val length = contentLength?.toLongOrNull()
        if (contentLength != null && length == null) {
            return "Content-Length 无效"
        }
        val limit = limitBytes(uri)
        return when {
            chunked -> "请求不支持 Transfer-Encoding"
            length != null && length < 0L -> "Content-Length 无效"
            length != null && length > limit -> "请求体超过 ${limit / (1024 * 1024)}MB"
            length == null -> {
                val hasBody = runCatching { bodySize() > 0L }.getOrDefault(true)
                if (hasBody) "请求必须提供 Content-Length" else null
            }
            else -> null
        }
    }
}
