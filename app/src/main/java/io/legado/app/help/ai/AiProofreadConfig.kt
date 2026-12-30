package io.legado.app.help.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.putPrefString
import splitties.init.appCtx
import java.util.UUID

/**
 * 单个 AI 供应商配置（支持配置多套接口/密钥/模型并随时切换）。
 */
data class AiProofreadProvider(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val apiUrl: String = AiProofreadConfig.DEFAULT_API_URL,
    val apiKey: String = "",
    val model: String = AiProofreadConfig.DEFAULT_MODEL,
    val timeoutSeconds: Int = AiProofreadConfig.DEFAULT_TIMEOUT_SECONDS,
    val disableThinking: Boolean = true,
) {
    val displayName: String
        get() = name.trim().ifBlank {
            model.trim().ifBlank { "未命名供应商" }
        }

    val isConfigured: Boolean
        get() = apiUrl.isNotBlank() && model.isNotBlank() &&
            (apiKey.isNotBlank() || AiProofreadConfig.isLocalEndpoint(apiUrl))

    fun toJsonObject(): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("name", name)
        addProperty("apiUrl", apiUrl)
        addProperty("apiKey", apiKey)
        addProperty("model", model)
        addProperty("timeoutSeconds", timeoutSeconds)
        addProperty("disableThinking", disableThinking)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): AiProofreadProvider {
            val id = readString(obj, "id").ifBlank { UUID.randomUUID().toString() }
            val name = readString(obj, "name")
            val apiUrl = readString(obj, "apiUrl").ifBlank { AiProofreadConfig.DEFAULT_API_URL }
            val apiKey = readString(obj, "apiKey")
            val model = readString(obj, "model").ifBlank { AiProofreadConfig.DEFAULT_MODEL }
            val timeout = runCatching { obj.get("timeoutSeconds")?.asInt }
                .getOrNull()
                ?.coerceIn(15, 300)
                ?: AiProofreadConfig.DEFAULT_TIMEOUT_SECONDS
            val disableThinking = runCatching { obj.get("disableThinking")?.asBoolean }
                .getOrNull()
                ?: true
            return AiProofreadProvider(
                id = id,
                name = name,
                apiUrl = apiUrl,
                apiKey = apiKey,
                model = model,
                timeoutSeconds = timeout,
                disableThinking = disableThinking,
            )
        }

        private fun readString(obj: JsonObject, key: String): String {
            val elem = obj.get(key) ?: return ""
            return if (elem.isJsonPrimitive) elem.asString.trim() else ""
        }
    }
}

/**
 * AI 校对运行时配置快照，便于在后台协程与单元测试中安全传递。
 */
data class AiProofreadSettings(
    val apiUrl: String,
    val apiKey: String,
    val model: String,
    val previousChapterCount: Int,
    val maxContextChars: Int,
    val timeoutSeconds: Int,
    val temperature: Float,
    val autoExtractContext: Boolean = false,
    val disableThinking: Boolean = true,
    val autoBackground: Boolean = false,
    val autoApply: Boolean = false,
    val includeBookMemo: Boolean = false,
    val customPrompt: String,
) {
    val isConfigured: Boolean
        get() = apiUrl.isNotBlank() && model.isNotBlank()
}

/**
 * AI 校对全局配置，持久化于应用默认 SharedPreferences。
 * 支持多供应商配置与一键切换，兼容所有 OpenAI Chat Completions 接口规范。
 */
object AiProofreadConfig {
    const val DEFAULT_API_URL = "https://api.openai.com/v1/chat/completions"
    const val DEFAULT_MODEL = "gpt-4o-mini"
    const val DEFAULT_PREVIOUS_CHAPTER_COUNT = 0
    const val DEFAULT_MAX_CONTEXT_CHARS = 4000
    const val DEFAULT_TIMEOUT_SECONDS = 90
    const val DEFAULT_TEMPERATURE = 0.2f
    const val DEFAULT_AUTO_EXTRACT_CONTEXT = false
    const val DEFAULT_AUTO_BACKGROUND = false
    const val DEFAULT_AUTO_APPLY = false
    const val DEFAULT_INCLUDE_BOOK_MEMO = false

    fun getProviders(): List<AiProofreadProvider> {
        val raw = appCtx.getPrefString(PreferKey.aiProofreadProviders)?.trim().orEmpty()
        val parsed = if (raw.isNotEmpty()) parseProvidersJson(raw) else emptyList()
        if (parsed.isNotEmpty()) return parsed

        // 兼容旧版单供应商配置：首次升级自动迁移为默认供应商
        val legacyUrl = appCtx.getPrefString(PreferKey.aiProofreadApiUrl)?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: DEFAULT_API_URL
        val legacyKey = appCtx.getPrefString(PreferKey.aiProofreadApiKey)?.trim().orEmpty()
        val legacyModel = appCtx.getPrefString(PreferKey.aiProofreadModel)?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: DEFAULT_MODEL
        val legacyTimeout = appCtx.getPrefInt(
            PreferKey.aiProofreadTimeout,
            DEFAULT_TIMEOUT_SECONDS
        ).coerceIn(15, 300)
        val legacyDisableThinking = appCtx.getPrefBoolean(PreferKey.aiProofreadDisableThinking, true)
        val defaultName = if (isLocalEndpoint(legacyUrl)) "本地模型" else "默认供应商"
        return listOf(
            AiProofreadProvider(
                id = "default",
                name = defaultName,
                apiUrl = legacyUrl,
                apiKey = legacyKey,
                model = legacyModel,
                timeoutSeconds = legacyTimeout,
                disableThinking = legacyDisableThinking,
            )
        )
    }

    fun saveProviders(providers: List<AiProofreadProvider>, activeId: String) {
        val safeList = providers.ifEmpty {
            listOf(AiProofreadProvider(id = "default", name = "默认供应商"))
        }
        val effectiveActive = safeList.firstOrNull { it.id == activeId } ?: safeList.first()
        appCtx.putPrefString(PreferKey.aiProofreadProviders, serializeProvidersJson(safeList))
        appCtx.putPrefString(PreferKey.aiProofreadActiveProviderId, effectiveActive.id)
        // 同步写入旧键位，保证兼容备份与其它读取路径
        appCtx.putPrefString(PreferKey.aiProofreadApiUrl, effectiveActive.apiUrl.trim())
        appCtx.putPrefString(PreferKey.aiProofreadApiKey, effectiveActive.apiKey.trim())
        appCtx.putPrefString(PreferKey.aiProofreadModel, effectiveActive.model.trim())
        appCtx.putPrefInt(PreferKey.aiProofreadTimeout, effectiveActive.timeoutSeconds.coerceIn(15, 300))
        appCtx.putPrefBoolean(PreferKey.aiProofreadDisableThinking, effectiveActive.disableThinking)
    }

    var activeProviderId: String
        get() = appCtx.getPrefString(PreferKey.aiProofreadActiveProviderId)?.trim().orEmpty()
        set(value) = appCtx.putPrefString(PreferKey.aiProofreadActiveProviderId, value.trim())

    val activeProvider: AiProofreadProvider
        get() {
            val list = getProviders()
            val targetId = activeProviderId
            return list.firstOrNull { it.id == targetId } ?: list.first()
        }

    val apiUrl: String
        get() = activeProvider.apiUrl.trim().ifEmpty { DEFAULT_API_URL }

    val apiKey: String
        get() = activeProvider.apiKey.trim()

    val model: String
        get() = activeProvider.model.trim().ifEmpty { DEFAULT_MODEL }

    val timeoutSeconds: Int
        get() = activeProvider.timeoutSeconds.coerceIn(15, 300)

    val disableThinking: Boolean
        get() = activeProvider.disableThinking

    var previousChapterCount: Int
        get() = appCtx.getPrefInt(
            PreferKey.aiProofreadPrevChapters,
            DEFAULT_PREVIOUS_CHAPTER_COUNT
        ).coerceIn(0, 5)
        set(value) = appCtx.putPrefInt(
            PreferKey.aiProofreadPrevChapters,
            value.coerceIn(0, 5)
        )

    var maxContextChars: Int
        get() = appCtx.getPrefInt(
            PreferKey.aiProofreadMaxContextChars,
            DEFAULT_MAX_CONTEXT_CHARS
        ).coerceIn(500, 20000)
        set(value) = appCtx.putPrefInt(
            PreferKey.aiProofreadMaxContextChars,
            value.coerceIn(500, 20000)
        )

    var autoExtractContext: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.aiProofreadAutoExtractContext, DEFAULT_AUTO_EXTRACT_CONTEXT)
        set(value) = appCtx.putPrefBoolean(PreferKey.aiProofreadAutoExtractContext, value)

    var autoBackground: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.aiProofreadAutoBackground, DEFAULT_AUTO_BACKGROUND)
        set(value) = appCtx.putPrefBoolean(PreferKey.aiProofreadAutoBackground, value)

    var autoApply: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.aiProofreadAutoApply, DEFAULT_AUTO_APPLY)
        set(value) = appCtx.putPrefBoolean(PreferKey.aiProofreadAutoApply, value)

    var includeBookMemo: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.aiProofreadIncludeBookMemo, DEFAULT_INCLUDE_BOOK_MEMO)
        set(value) = appCtx.putPrefBoolean(PreferKey.aiProofreadIncludeBookMemo, value)

    var customPrompt: String
        get() = appCtx.getPrefString(PreferKey.aiProofreadCustomPrompt)?.trim().orEmpty()
        set(value) = appCtx.putPrefString(PreferKey.aiProofreadCustomPrompt, value.trim())

    val isConfigured: Boolean
        get() = activeProvider.isConfigured

    val summary: String
        get() {
            val provider = activeProvider
            if (!provider.isConfigured) {
                return appCtx.getString(R.string.ai_proofread_unconfigured)
            }
            return appCtx.getString(
                R.string.ai_proofread_config_summary,
                "${provider.displayName} (${provider.model})",
                previousChapterCount
            )
        }

    fun snapshot(): AiProofreadSettings {
        val provider = activeProvider
        return AiProofreadSettings(
            apiUrl = provider.apiUrl.trim().ifEmpty { DEFAULT_API_URL },
            apiKey = provider.apiKey.trim(),
            model = provider.model.trim().ifEmpty { DEFAULT_MODEL },
            previousChapterCount = previousChapterCount,
            maxContextChars = maxContextChars,
            timeoutSeconds = provider.timeoutSeconds.coerceIn(15, 300),
            temperature = DEFAULT_TEMPERATURE,
            autoExtractContext = autoExtractContext,
            disableThinking = provider.disableThinking,
            autoBackground = autoBackground,
            autoApply = autoApply,
            includeBookMemo = includeBookMemo,
            customPrompt = customPrompt,
        )
    }

    /**
     * 触发 PreferKey.aiProofread 变更通知，便于设置页面实时刷新摘要。
     */
    fun notifyChanged() {
        appCtx.putPrefString(PreferKey.aiProofread, summary)
    }

    internal fun serializeProvidersJson(providers: List<AiProofreadProvider>): String {
        val array = JsonArray()
        providers.forEach { array.add(it.toJsonObject()) }
        return array.toString()
    }

    internal fun parseProvidersJson(raw: String): List<AiProofreadProvider> {
        return runCatching {
            val elem = JsonParser.parseString(raw)
            if (!elem.isJsonArray) return emptyList()
            elem.asJsonArray.mapNotNull { item ->
                if (item.isJsonObject) AiProofreadProvider.fromJsonObject(item.asJsonObject) else null
            }
        }.getOrDefault(emptyList())
    }

    internal fun isLocalEndpoint(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("://localhost") ||
            lower.contains("://127.0.0.1") ||
            lower.contains("://10.") ||
            lower.contains("://192.168.")
    }
}
