package io.legado.app.model.similarity

import java.util.Locale

/**
 * 书源 URL 归一化与限流 Host 提取工具（无 Android 依赖，兼容非 HTTP 标识与 #fragment）。
 */
object BookSourceUrlNormalizer {

    private val httpSchemeRegex = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val embeddedHttpUrlRegex = Regex("https?://[^\\s,'\"}\\]\\)>]+", RegexOption.IGNORE_CASE)

    /**
     * 生成用于黑名单精准匹配的归一化书源 Key：
     * - 去除首尾空白；
     * - 仅对 http:// 或 https:// 地址规范 scheme 与 authority 为小写，并去除 `#` 之前路径末尾连续 `/`；
     * - 保留 `#fragment` 与 query；
     * - 非 HTTP 标识符（如中文/emoji 名称）仅 trim，绝不抛异常。
     */
    fun normalize(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""

        val hashIndex = trimmed.indexOf('#')
        val base = if (hashIndex >= 0) trimmed.substring(0, hashIndex) else trimmed
        val fragment = if (hashIndex >= 0) trimmed.substring(hashIndex) else ""

        if (!httpSchemeRegex.containsMatchIn(base)) {
            return trimmed
        }

        val schemeEnd = base.indexOf("://")
        val scheme = base.substring(0, schemeEnd).lowercase(Locale.ROOT)
        val afterScheme = base.substring(schemeEnd + 3)

        val slashIdx = afterScheme.indexOf('/')
        val queryIdx = afterScheme.indexOf('?')
        val authorityEnd = when {
            slashIdx >= 0 && queryIdx >= 0 -> minOf(slashIdx, queryIdx)
            slashIdx >= 0 -> slashIdx
            queryIdx >= 0 -> queryIdx
            else -> afterScheme.length
        }

        val authority = afterScheme.substring(0, authorityEnd).lowercase(Locale.ROOT)
        if (authority.isEmpty()) {
            return trimmed
        }
        val remainder = afterScheme.substring(authorityEnd)
        val normalizedRemainder = if (remainder.isEmpty()) {
            ""
        } else {
            val qIdx = remainder.indexOf('?')
            val path = if (qIdx >= 0) remainder.substring(0, qIdx) else remainder
            val query = if (qIdx >= 0) remainder.substring(qIdx) else ""
            val trimmedPath = path.trimEnd('/')
            trimmedPath + query
        }

        return "$scheme://$authority$normalizedRemainder$fragment"
    }

    /**
     * 提取按 Host 限流使用的 Key：
     * 优先从 searchUrl 提取 HTTP host -> 回退 bookSourceUrl 的 HTTP host -> 回退归一化后的 bookSourceUrl。
     */
    fun extractRateLimitHostKey(searchUrl: String?, bookSourceUrl: String): String {
        extractHttpHost(searchUrl)?.let { return it }
        extractHttpHost(bookSourceUrl)?.let { return it }
        return normalize(bookSourceUrl).ifEmpty { "unknown" }
    }

    fun extractHttpHost(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val match = embeddedHttpUrlRegex.find(raw.trim()) ?: return null
        val url = match.value
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return null
        val afterScheme = url.substring(schemeEnd + 3)
        val endIdx = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, endIdx).trim()
        if (authority.isEmpty()) return null
        // 去掉 userInfo@
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return null
        val host = if (hostPort.startsWith('[')) {
            hostPort.substringBefore(']') + "]"
        } else {
            hostPort.substringBefore(':')
        }
        return host.lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
    }
}
