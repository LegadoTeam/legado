package io.legado.app.help.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.await
import io.legado.app.help.http.okHttpClient
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI Chat Completions 兼容对话消息（用于断流续写等无状态多轮请求）。
 */
data class AiChatMessage(
    val role: String,
    val content: String,
)

/**
 * 单次 Chat Completions 接口返回的原始内容、思考过程及流完整性标记。
 */
data class AiChatCompletionResult(
    val content: String,
    val reasoningContent: String = "",
    val finishReason: String? = null,
    val streamEndedCleanly: Boolean = true,
    val interruptedError: String? = null,
)

internal data class SseDeltaChunk(
    val content: String = "",
    val thinking: String = "",
    val finishReason: String? = null,
)

/**
 * 关闭思考模式的请求兼容层级：
 * 不同推理后端（vLLM / llama.cpp / SGLang / Ollama / DashScope / 智谱 / OpenAI）支持的字段各不相同，
 * 遇到严格校验返回 HTTP 400 时按层级降级，避免一次性回退掉所有关闭思考参数。
 */
internal enum class ThinkingDisableMode {
    NONE,
    FULL,
    CHAT_TEMPLATE_ONLY,
    REASONING_EFFORT_ONLY,
    PROMPT_ONLY,
}

/**
 * OpenAI Chat Completions 兼容接口客户端。
 * 默认使用 SSE 流式（`stream: true`）接收响应，避免长章节推理触发反代/中转网关 504 超时，
 * 同时兼容部分忽略 stream 参数而直接返回完整 JSON 的后端。
 */
object AiProofreadClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private const val STREAM_CALLBACK_INTERVAL_MS = 180L

    suspend fun chatCompletion(
        settings: AiProofreadSettings,
        systemPrompt: String,
        userPrompt: String,
        extraMessages: List<AiChatMessage> = emptyList(),
        stream: Boolean = true,
        onStreamDelta: ((contentSoFar: String, thinkingSoFar: String) -> Unit)? = null,
    ): AiChatCompletionResult {
        val endpoint = AiProofreadProtocol.normalizeChatCompletionsUrl(settings.apiUrl)
        val timeoutSec = settings.timeoutSeconds.coerceIn(15, 300).toLong()
        // 流式模式下单次 readTimeout 针对相邻数据包间隔，总 callTimeout 放宽避免长章中途被掐断
        val totalCallTimeout = if (stream) maxOf(timeoutSec * 4L, 360L) else timeoutSec + 10L
        val client = okHttpClient.newBuilder()
            .connectTimeout(minOf(timeoutSec, 30L), TimeUnit.SECONDS)
            .writeTimeout(minOf(timeoutSec, 30L), TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .callTimeout(totalCallTimeout, TimeUnit.SECONDS)
            .build()

        val modes = if (settings.disableThinking) {
            listOf(
                ThinkingDisableMode.FULL,
                ThinkingDisableMode.CHAT_TEMPLATE_ONLY,
                ThinkingDisableMode.REASONING_EFFORT_ONLY,
                ThinkingDisableMode.PROMPT_ONLY,
            )
        } else {
            listOf(ThinkingDisableMode.NONE)
        }

        var lastErrorCode = 0
        var lastErrorBody = ""
        for ((idx, mode) in modes.withIndex()) {
            val payload = buildPayload(
                settings = settings,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                extraMessages = extraMessages,
                thinkingMode = mode,
                stream = stream,
            )
            val outcome = executeChatRequest(
                client = client,
                endpoint = endpoint,
                apiKey = settings.apiKey,
                payload = payload,
                stream = stream,
                onStreamDelta = onStreamDelta,
            )
            if (outcome.result != null) {
                return outcome.result
            }
            lastErrorCode = outcome.code
            lastErrorBody = outcome.errorBody
            val canFallback = idx < modes.lastIndex &&
                outcome.code == 400 &&
                isUnsupportedThinkingError(outcome.errorBody)
            if (!canFallback) {
                break
            }
        }

        val detail = extractApiError(lastErrorBody) ?: "HTTP $lastErrorCode"
        throw NoStackTraceException("AI 接口请求失败（$lastErrorCode）：$detail")
    }

    private data class ChatRequestOutcome(
        val code: Int,
        val result: AiChatCompletionResult? = null,
        val errorBody: String = "",
    )

    private suspend fun executeChatRequest(
        client: okhttp3.OkHttpClient,
        endpoint: String,
        apiKey: String,
        payload: JsonObject,
        stream: Boolean,
        onStreamDelta: ((contentSoFar: String, thinkingSoFar: String) -> Unit)?,
    ): ChatRequestOutcome {
        val requestBuilder = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Content-Type", "application/json")
            .header("Accept", if (stream) "text/event-stream, application/json" else "application/json")

        if (apiKey.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer $apiKey")
        }

        client.newCall(requestBuilder.build()).await().use { response ->
            if (!response.isSuccessful) {
                return ChatRequestOutcome(
                    code = response.code,
                    errorBody = response.body.string(),
                )
            }

            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
            if (!stream || contentType.contains("application/json")) {
                val bodyText = response.body.string()
                val parsed = extractAssistantResult(bodyText)
                onStreamDelta?.invoke(parsed.content, parsed.reasoningContent)
                return ChatRequestOutcome(code = response.code, result = parsed)
            }

            val streamed = readSseStream(response.body.charStream().buffered(), onStreamDelta)
            return ChatRequestOutcome(code = response.code, result = streamed)
        }
    }

    internal suspend fun readSseStream(
        reader: BufferedReader,
        onStreamDelta: ((contentSoFar: String, thinkingSoFar: String) -> Unit)?,
    ): AiChatCompletionResult {
        val contentBuf = StringBuilder()
        val thinkingBuf = StringBuilder()
        val rawFallbackBuf = StringBuilder()
        var sawSseData = false
        var sawDone = false
        var lastFinishReason: String? = null
        var lastNotifyAt = 0L
        var interruptedError: String? = null

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = reader.readLine() ?: break
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue

                if (!sawSseData && !trimmed.startsWith("data:") && !trimmed.startsWith("event:") && !trimmed.startsWith(":")) {
                    rawFallbackBuf.append(line).append('\n')
                    continue
                }

                if (!trimmed.startsWith("data:")) continue
                sawSseData = true
                val data = trimmed.removePrefix("data:").trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") {
                    sawDone = true
                    break
                }

                val chunk = parseSseChunk(data)
                if (!chunk.finishReason.isNullOrBlank()) {
                    lastFinishReason = chunk.finishReason
                }
                if (chunk.content.isNotEmpty() || chunk.thinking.isNotEmpty()) {
                    contentBuf.append(chunk.content)
                    thinkingBuf.append(chunk.thinking)
                    if (onStreamDelta != null) {
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyAt >= STREAM_CALLBACK_INTERVAL_MS) {
                            lastNotifyAt = now
                            onStreamDelta.invoke(contentBuf.toString(), thinkingBuf.toString())
                        }
                    }
                }
            }
        } catch (ioError: IOException) {
            // 流式接收中途断连（如 Software caused connection abort）时，若已收到部分正文则保留供上层续写
            if (contentBuf.isEmpty()) {
                throw ioError
            }
            interruptedError = ioError.localizedMessage ?: ioError.javaClass.simpleName
        }

        // 部分兼容接口忽略 stream=true 并返回非 SSE 的纯 JSON 响应体
        if (!sawSseData && rawFallbackBuf.isNotEmpty()) {
            val parsed = extractAssistantResult(rawFallbackBuf.toString())
            onStreamDelta?.invoke(parsed.content, parsed.reasoningContent)
            return parsed
        }

        val finalContent = contentBuf.toString()
        val finalThinking = thinkingBuf.toString().trim()
        onStreamDelta?.invoke(finalContent, finalThinking)
        if (finalContent.isBlank()) {
            throw NoStackTraceException("AI 流式响应未返回正文内容")
        }
        // 必须未触发 IO 中断、且收到 [DONE] 或正常的非 length finish_reason，否则视为中途断流/EOF
        val endedCleanly = interruptedError == null &&
            (sawDone || !lastFinishReason.isNullOrBlank()) &&
            !lastFinishReason.equals("length", ignoreCase = true)
        return AiChatCompletionResult(
            content = finalContent,
            reasoningContent = finalThinking,
            finishReason = lastFinishReason,
            streamEndedCleanly = endedCleanly,
            interruptedError = interruptedError,
        )
    }

    /**
     * 解析单条 SSE `data:` JSON 片段中的增量正文、思考内容与 finish_reason。
     */
    internal fun parseSseChunk(dataJson: String): SseDeltaChunk {
        val root = runCatching { JsonParser.parseString(dataJson).asJsonObject }.getOrNull()
            ?: return SseDeltaChunk()

        val errorMsg = extractApiError(dataJson)
        if (root.has("error") && !errorMsg.isNullOrBlank()) {
            throw NoStackTraceException("AI 流式返回错误：$errorMsg")
        }

        val choices = root.getAsJsonArray("choices") ?: return SseDeltaChunk()
        if (choices.size() == 0) return SseDeltaChunk()
        val first = choices[0].asJsonObject
        val delta = first.getAsJsonObject("delta") ?: first.getAsJsonObject("message")
        val finishReason = first.get("finish_reason")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val content = extractTextElement(delta?.get("content") ?: first.get("text"))
        val thinking = extractTextElement(
            delta?.get("reasoning_content")
                ?: delta?.get("reasoning")
                ?: delta?.get("thinking")
                ?: first.get("reasoning_content")
        )
        return SseDeltaChunk(content = content, thinking = thinking, finishReason = finishReason)
    }

    /**
     * 解析单条 SSE `data:` JSON 片段中的增量正文与思考内容。
     */
    internal fun parseSseDelta(dataJson: String): Pair<String, String> {
        val chunk = parseSseChunk(dataJson)
        return chunk.content to chunk.thinking
    }

    /**
     * 构建 OpenAI Chat Completions 兼容请求体。
     * 关闭思考时按 [thinkingMode] 注入多端兼容参数，并在用户消息末尾附加 `/no_think` 软指令（兼容 Qwen3 / Ollama / llama.cpp）。
     */
    internal fun buildPayload(
        settings: AiProofreadSettings,
        systemPrompt: String,
        userPrompt: String,
        extraMessages: List<AiChatMessage> = emptyList(),
        thinkingMode: ThinkingDisableMode = if (settings.disableThinking) {
            ThinkingDisableMode.FULL
        } else {
            ThinkingDisableMode.NONE
        },
        stream: Boolean = true,
    ): JsonObject = JsonObject().apply {
        addProperty("model", settings.model)
        addProperty("temperature", settings.temperature)
        addProperty("stream", stream)
        when (thinkingMode) {
            ThinkingDisableMode.NONE, ThinkingDisableMode.PROMPT_ONLY -> Unit
            ThinkingDisableMode.FULL -> {
                addProperty("enable_thinking", false)
                addProperty("think", false)
                addProperty("reasoning_effort", "none")
                add("chat_template_kwargs", JsonObject().apply {
                    addProperty("enable_thinking", false)
                })
                add("thinking", JsonObject().apply {
                    addProperty("type", "disabled")
                })
            }

            ThinkingDisableMode.CHAT_TEMPLATE_ONLY -> {
                add("chat_template_kwargs", JsonObject().apply {
                    addProperty("enable_thinking", false)
                })
            }

            ThinkingDisableMode.REASONING_EFFORT_ONLY -> {
                addProperty("reasoning_effort", "none")
            }
        }
        val allMessages = ArrayList<AiChatMessage>(2 + extraMessages.size).apply {
            add(AiChatMessage("system", systemPrompt))
            add(AiChatMessage("user", userPrompt))
            addAll(extraMessages)
        }
        if (thinkingMode != ThinkingDisableMode.NONE) {
            val lastUserIdx = allMessages.indexOfLast { it.role == "user" }
            if (lastUserIdx >= 0) {
                val msg = allMessages[lastUserIdx]
                if (!msg.content.trimEnd().endsWith("/no_think")) {
                    allMessages[lastUserIdx] = msg.copy(content = "${msg.content}\n/no_think")
                }
            }
        }
        add("messages", JsonArray().apply {
            allMessages.forEach { msg ->
                add(JsonObject().apply {
                    addProperty("role", msg.role)
                    addProperty("content", msg.content)
                })
            }
        })
    }

    internal fun isUnsupportedThinkingError(bodyText: String): Boolean {
        val lower = bodyText.lowercase()
        val mentionsField = lower.contains("enable_thinking") ||
            lower.contains("thinking") ||
            lower.contains("chat_template_kwargs") ||
            lower.contains("reasoning_effort") ||
            lower.contains("\"think\"") ||
            lower.contains("'think'") ||
            lower.contains("think")
        val mentionsInvalid = lower.contains("unknown") ||
            lower.contains("unrecognized") ||
            lower.contains("extra") ||
            lower.contains("unexpected") ||
            lower.contains("not allowed") ||
            lower.contains("not permitted") ||
            lower.contains("invalid") ||
            lower.contains("unsupported")
        return mentionsField && mentionsInvalid
    }

    /**
     * 测试 AI 接口连通性与模型可用性（短回复，直接非流式即可）。
     */
    suspend fun testConnection(settings: AiProofreadSettings): String {
        val reply = chatCompletion(
            settings = settings.copy(timeoutSeconds = minOf(settings.timeoutSeconds, 30)),
            systemPrompt = "你是一个连通性测试助手。",
            userPrompt = "请仅回复：OK",
            stream = false,
        )
        return reply.content.trim().take(60)
    }

    /**
     * 自动从 OpenAI 兼容接口（`/v1/models`）拉取可用模型列表。
     */
    suspend fun fetchModels(
        apiUrl: String,
        apiKey: String,
        timeoutSeconds: Int = 20,
    ): List<String> {
        val endpoint = AiProofreadProtocol.normalizeModelsUrl(apiUrl)
        val timeoutSec = timeoutSeconds.coerceIn(10, 60).toLong()
        val client = okHttpClient.newBuilder()
            .connectTimeout(minOf(timeoutSec, 15L), TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .callTimeout(timeoutSec + 5L, TimeUnit.SECONDS)
            .build()

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .get()
            .header("Accept", "application/json")
        if (apiKey.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer $apiKey")
        }

        client.newCall(requestBuilder.build()).await().use { response ->
            val bodyText = response.body.string()
            if (!response.isSuccessful) {
                val detail = extractApiError(bodyText) ?: "HTTP ${response.code}"
                throw NoStackTraceException("获取模型列表失败（${response.code}）：$detail")
            }
            return extractModelIds(bodyText)
        }
    }

    internal fun extractModelIds(bodyText: String): List<String> {
        val root = runCatching { JsonParser.parseString(bodyText) }
            .getOrElse { throw NoStackTraceException("模型列表返回不是有效的 JSON") }
        val array = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject -> {
                val obj = root.asJsonObject
                obj.getAsJsonArray("data")
                    ?: obj.getAsJsonArray("models")
                    ?: JsonArray()
            }
            else -> JsonArray()
        }
        return array.mapNotNull { elem ->
            when {
                elem.isJsonPrimitive -> elem.asString.trim().takeIf { it.isNotEmpty() }
                elem.isJsonObject -> {
                    val item = elem.asJsonObject
                    (item.get("id") ?: item.get("name") ?: item.get("model"))
                        ?.takeIf { it.isJsonPrimitive }
                        ?.asString
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
                else -> null
            }
        }.distinct().sorted()
    }

    internal fun extractAssistantResult(bodyText: String): AiChatCompletionResult {
        val root = runCatching { JsonParser.parseString(bodyText).asJsonObject }
            .getOrElse { throw NoStackTraceException("AI 返回内容不是有效的 JSON") }
        val choices = root.getAsJsonArray("choices")
            ?: throw NoStackTraceException("AI 返回缺少 choices 字段")
        if (choices.size() == 0) {
            throw NoStackTraceException("AI 返回结果为空")
        }
        val first = choices[0].asJsonObject
        val message = first.getAsJsonObject("message")
        val finishReason = first.get("finish_reason")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val content = extractTextElement(message?.get("content") ?: first.get("text"))
        val reasoning = extractTextElement(
            message?.get("reasoning_content")
                ?: message?.get("reasoning")
                ?: message?.get("thinking")
                ?: first.get("reasoning_content")
        )
        if (content.isBlank()) {
            throw NoStackTraceException("AI 未返回正文内容")
        }
        return AiChatCompletionResult(
            content = content,
            reasoningContent = reasoning.trim(),
            finishReason = finishReason,
            streamEndedCleanly = !finishReason.equals("length", ignoreCase = true),
        )
    }

    private fun extractTextElement(elem: JsonElement?): String {
        return when {
            elem == null || elem.isJsonNull -> ""
            elem.isJsonPrimitive -> elem.asString
            elem.isJsonArray -> elem.asJsonArray.mapNotNull { part ->
                when {
                    part.isJsonPrimitive -> part.asString
                    part.isJsonObject -> part.asJsonObject.get("text")?.asString
                        ?: part.asJsonObject.get("thinking")?.asString
                    else -> null
                }
            }.joinToString("\n")
            else -> ""
        }
    }

    internal fun extractApiError(bodyText: String): String? {
        return runCatching {
            val root = JsonParser.parseString(bodyText).asJsonObject
            val error = root.get("error")
            when {
                error == null -> root.get("message")?.asString
                error.isJsonObject -> error.asJsonObject.get("message")?.asString
                error.isJsonPrimitive -> error.asString
                else -> null
            }
        }.getOrNull()?.take(200)
    }
}
