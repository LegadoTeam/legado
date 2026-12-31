package io.legado.app.help.ai

import com.google.gson.JsonArray
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val includeContext: Boolean = false,
    val autoExtractContext: Boolean = false,
    val disableThinking: Boolean = true,
    val autoBackground: Boolean = false,
    val autoApply: Boolean = false,
    val includeBookMemo: Boolean = false,
    val customPrompt: String,
    val maxChunkChars: Int = AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS,
    val experimentalPatchMode: Boolean = AiProofreadConfig.DEFAULT_EXPERIMENTAL_PATCH_MODE,
) {
    val isConfigured: Boolean
        get() = apiUrl.isNotBlank() && model.isNotBlank()

    /**
     * 关闭“附带上下文”总开关时，统一阻断前文、校对档案和书籍备忘录，避免仅关掉档案提取却仍发送其他上下文。
     */
    val effectiveAutoExtractContext: Boolean
        get() = includeContext && autoExtractContext

    val effectiveIncludeBookMemo: Boolean
        get() = includeContext && includeBookMemo

    val effectivePreviousChapterCount: Int
        get() = if (includeContext) previousChapterCount.coerceIn(0, 5) else 0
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
    const val DEFAULT_MAX_CHUNK_CHARS = 4000
    const val MIN_CHUNK_CHARS = 800
    const val MAX_CHUNK_CHARS = 20000
    const val DEFAULT_TIMEOUT_SECONDS = 90
    const val DEFAULT_TEMPERATURE = 0.2f
    const val DEFAULT_INCLUDE_CONTEXT = false
    const val DEFAULT_AUTO_EXTRACT_CONTEXT = false
    const val DEFAULT_AUTO_BACKGROUND = false
    const val DEFAULT_AUTO_APPLY = false
    const val DEFAULT_INCLUDE_BOOK_MEMO = false
    const val DEFAULT_EXPERIMENTAL_PATCH_MODE = false
    private const val LEGACY_CONSENT_VERSION = 2
    const val CURRENT_CONSENT_VERSION = 3

    @Volatile
    private var consentMigrationChecked = false

    /**
     * 首次配置或从旧设置升级时，重置未经当前版本授权的敏感开关：
     * - 从 < 2 升级：统一重置后台校对、自动写回和附带上下文为关闭；
     * - 从 2 升级到 3：后台范围已从「当前章 + 下一章」扩大到「当前章及后续所有已缓存章节」，
     *   不能沿用旧两章授权，仅重置后台自动校对为关闭，保留其余已单独确认的开关。
     */
    @Synchronized
    fun ensureSafeDefaultsMigrated() {
        if (consentMigrationChecked) return
        val savedVersion = appCtx.getPrefInt(PreferKey.aiProofreadConsentVersion, 0)
        if (savedVersion < LEGACY_CONSENT_VERSION) {
            appCtx.putPrefBoolean(PreferKey.aiProofreadAutoBackground, DEFAULT_AUTO_BACKGROUND)
            appCtx.putPrefBoolean(PreferKey.aiProofreadAutoApply, DEFAULT_AUTO_APPLY)
            appCtx.putPrefBoolean(PreferKey.aiProofreadIncludeContext, DEFAULT_INCLUDE_CONTEXT)
            appCtx.putPrefBoolean(PreferKey.aiProofreadAutoExtractContext, DEFAULT_AUTO_EXTRACT_CONTEXT)
            appCtx.putPrefBoolean(PreferKey.aiProofreadIncludeBookMemo, DEFAULT_INCLUDE_BOOK_MEMO)
            appCtx.putPrefInt(PreferKey.aiProofreadPrevChapters, DEFAULT_PREVIOUS_CHAPTER_COUNT)
            appCtx.putPrefInt(PreferKey.aiProofreadConsentVersion, CURRENT_CONSENT_VERSION)
        } else if (savedVersion < CURRENT_CONSENT_VERSION) {
            appCtx.putPrefBoolean(PreferKey.aiProofreadAutoBackground, DEFAULT_AUTO_BACKGROUND)
            appCtx.putPrefInt(PreferKey.aiProofreadConsentVersion, CURRENT_CONSENT_VERSION)
        }
        consentMigrationChecked = true
    }

    internal fun migrateLegacySettings(
        settings: AiProofreadSettings,
        savedConsentVersion: Int,
    ): AiProofreadSettings {
        if (savedConsentVersion >= CURRENT_CONSENT_VERSION) return settings
        if (savedConsentVersion < LEGACY_CONSENT_VERSION) {
            return settings.copy(
                autoBackground = DEFAULT_AUTO_BACKGROUND,
                autoApply = DEFAULT_AUTO_APPLY,
                includeContext = DEFAULT_INCLUDE_CONTEXT,
                autoExtractContext = DEFAULT_AUTO_EXTRACT_CONTEXT,
                includeBookMemo = DEFAULT_INCLUDE_BOOK_MEMO,
                previousChapterCount = DEFAULT_PREVIOUS_CHAPTER_COUNT,
            )
        }
        return settings.copy(autoBackground = DEFAULT_AUTO_BACKGROUND)
    }

    fun getProviders(): List<AiProofreadProvider> {
        ensureSafeDefaultsMigrated()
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

    var includeContext: Boolean
        get() {
            ensureSafeDefaultsMigrated()
            return appCtx.getPrefBoolean(PreferKey.aiProofreadIncludeContext, DEFAULT_INCLUDE_CONTEXT)
        }
        set(value) {
            ensureSafeDefaultsMigrated()
            appCtx.putPrefBoolean(PreferKey.aiProofreadIncludeContext, value)
        }

    var previousChapterCount: Int
        get() {
            ensureSafeDefaultsMigrated()
            return appCtx.getPrefInt(
                PreferKey.aiProofreadPrevChapters,
                DEFAULT_PREVIOUS_CHAPTER_COUNT
            ).coerceIn(0, 5)
        }
        set(value) {
            ensureSafeDefaultsMigrated()
            appCtx.putPrefInt(
                PreferKey.aiProofreadPrevChapters,
                value.coerceIn(0, 5)
            )
        }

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
        get() {
            ensureSafeDefaultsMigrated()
            return appCtx.getPrefBoolean(PreferKey.aiProofreadAutoExtractContext, DEFAULT_AUTO_EXTRACT_CONTEXT)
        }
        set(value) {
            ensureSafeDefaultsMigrated()
            appCtx.putPrefBoolean(PreferKey.aiProofreadAutoExtractContext, value)
        }

    var autoBackground: Boolean
        get() {
            ensureSafeDefaultsMigrated()
            return appCtx.getPrefBoolean(PreferKey.aiProofreadAutoBackground, DEFAULT_AUTO_BACKGROUND)
        }
        set(value) {
            ensureSafeDefaultsMigrated()
            appCtx.putPrefBoolean(PreferKey.aiProofreadAutoBackground, value)
        }

    var autoApply: Boolean
        get() {
            ensureSafeDefaultsMigrated()
            return appCtx.getPrefBoolean(PreferKey.aiProofreadAutoApply, DEFAULT_AUTO_APPLY)
        }
        set(value) {
            ensureSafeDefaultsMigrated()
            appCtx.putPrefBoolean(PreferKey.aiProofreadAutoApply, value)
        }

    var includeBookMemo: Boolean
        get() {
            ensureSafeDefaultsMigrated()
            return appCtx.getPrefBoolean(PreferKey.aiProofreadIncludeBookMemo, DEFAULT_INCLUDE_BOOK_MEMO)
        }
        set(value) {
            ensureSafeDefaultsMigrated()
            appCtx.putPrefBoolean(PreferKey.aiProofreadIncludeBookMemo, value)
        }

    var customPrompt: String
        get() = appCtx.getPrefString(PreferKey.aiProofreadCustomPrompt)?.trim().orEmpty()
        set(value) = appCtx.putPrefString(PreferKey.aiProofreadCustomPrompt, value.trim())

    /**
     * 单次发送字数上限：0 表示不预拆分，默认整章发送；>0 时按设定字数分段。
     */
    var maxChunkChars: Int
        get() {
            val raw = appCtx.getPrefInt(PreferKey.aiProofreadMaxChunkChars, DEFAULT_MAX_CHUNK_CHARS)
            return if (raw <= 0) 0 else raw.coerceIn(MIN_CHUNK_CHARS, MAX_CHUNK_CHARS)
        }
        set(value) {
            val normalized = if (value <= 0) 0 else value.coerceIn(MIN_CHUNK_CHARS, MAX_CHUNK_CHARS)
            appCtx.putPrefInt(PreferKey.aiProofreadMaxChunkChars, normalized)
        }

    var experimentalPatchMode: Boolean
        get() {
            ensureSafeDefaultsMigrated()
            return appCtx.getPrefBoolean(
                PreferKey.aiProofreadExperimentalPatchMode,
                DEFAULT_EXPERIMENTAL_PATCH_MODE,
            )
        }
        set(value) {
            ensureSafeDefaultsMigrated()
            appCtx.putPrefBoolean(PreferKey.aiProofreadExperimentalPatchMode, value)
        }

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
                if (includeContext) previousChapterCount else 0
            )
        }

    fun snapshot(): AiProofreadSettings {
        ensureSafeDefaultsMigrated()
        val provider = activeProvider
        return AiProofreadSettings(
            apiUrl = provider.apiUrl.trim().ifEmpty { DEFAULT_API_URL },
            apiKey = provider.apiKey.trim(),
            model = provider.model.trim().ifEmpty { DEFAULT_MODEL },
            previousChapterCount = previousChapterCount,
            maxContextChars = maxContextChars,
            timeoutSeconds = provider.timeoutSeconds.coerceIn(15, 300),
            temperature = DEFAULT_TEMPERATURE,
            includeContext = includeContext,
            autoExtractContext = autoExtractContext,
            disableThinking = provider.disableThinking,
            autoBackground = autoBackground,
            autoApply = autoApply,
            includeBookMemo = includeBookMemo,
            customPrompt = customPrompt,
            maxChunkChars = maxChunkChars,
            experimentalPatchMode = experimentalPatchMode,
        )
    }

    private val _configVersion = MutableStateFlow(0L)
    val configVersion: StateFlow<Long> = _configVersion.asStateFlow()

    /**
     * 触发 PreferKey.aiProofread 变更通知，便于设置页面与校对弹窗实时刷新发送目标与范围。
     */
    fun notifyChanged() {
        appCtx.putPrefString(PreferKey.aiProofread, summary)
        _configVersion.value += 1L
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
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val normalized = AiProofreadProtocol.normalizeChatCompletionsUrl(trimmed)
        val rawHost = runCatching { java.net.URI(normalized).host }.getOrNull()
            ?.trim()
            ?.removePrefix("[")
            ?.removeSuffix("]")
            ?.lowercase()
            .orEmpty()
        if (rawHost.isEmpty()) return false
        if (rawHost == "localhost" || rawHost == "::1" || rawHost == "0:0:0:0:0:0:0:1") {
            return true
        }
        val parts = rawHost.split('.')
        if (parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val a = octets[0]
            val b = octets[1]
            return a == 127 ||
                a == 10 ||
                (a == 192 && b == 168) ||
                (a == 172 && b in 16..31)
        }
        return false
    }
}
