package io.legado.app.api.controller


import android.text.TextUtils
import io.legado.app.api.ReturnData
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.AppConfig
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.jsSource.JsSourceUpsert
import io.legado.app.model.jsSource.JsSourceUpsert.PayloadIssue
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import okio.ByteString.Companion.encodeUtf8
import java.security.MessageDigest

object BookSourceController {

    private const val JS_SOURCE_SAVE_TIMEOUT_MILLIS = 30_000L
    private const val JS_SOURCE_TOKEN_HEADER = "x-legado-token"
    private const val JS_SOURCE_WEBSOCKET_PROTOCOL_HEADER = "sec-websocket-protocol"
    private const val JS_SOURCE_WEBSOCKET_PROTOCOL = "legado"
    private const val JS_SOURCE_WEBSOCKET_PROTOCOL_PREFIX = "legado.token."

    val sources: ReturnData
        get() {
            val bookSources = appDb.bookSourceDao.all
            val returnData = ReturnData()
            return if (bookSources.isEmpty()) {
                returnData.setErrorMsg("设备源列表为空")
            } else returnData.setData(bookSources)
        }

    fun saveSource(postData: String?): ReturnData {
        val returnData = ReturnData()
        postData ?: return returnData.setErrorMsg("数据不能为空")
        val bookSource = GSON.fromJsonObject<BookSource>(postData).getOrNull()
        if (bookSource != null) {
            if (TextUtils.isEmpty(bookSource.bookSourceName) || TextUtils.isEmpty(bookSource.bookSourceUrl)) {
                returnData.setErrorMsg("源名称和URL不能为空")
            } else {
                appDb.bookSourceDao.insert(bookSource)
                returnData.setData("")
            }
        } else {
            returnData.setErrorMsg("转换源失败")
        }
        return returnData
    }

    fun saveSources(postData: String?, replace: Boolean = false): ReturnData {
        postData ?: return ReturnData().setErrorMsg("数据为空")
        val bookSources = GSON.fromJsonArray<BookSource>(postData).getOrNull()
        if (bookSources.isNullOrEmpty()) {
            return ReturnData().setErrorMsg("转换源失败")
        }
        val okSources = BookSourceImport.validSources(bookSources)
        if (okSources.isEmpty()) {
            return ReturnData().setErrorMsg("没有可导入的书源（名称和 URL 不能为空）")
        }
        if (replace) {
            SourceHelp.replaceBookSources(okSources)
        } else {
            okSources.forEach { appDb.bookSourceDao.insert(it) }
        }
        return ReturnData().setData(okSources)
    }

    suspend fun saveJsSource(
        postData: String?,
        openedSourceUrl: String? = null,
    ): ReturnData {
        val returnData = ReturnData()
        when (JsSourceUpsert.validatePayload(postData)) {
            PayloadIssue.EMPTY -> return returnData.setErrorMsg("数据不能为空")
            PayloadIssue.TOO_LARGE -> return returnData.setErrorMsg("JS源脚本不能超过 1 MiB")
            null -> Unit
        }
        return try {
            val source = JsSourceUpsert.save(
                requireNotNull(postData),
                openedSourceUrl = openedSourceUrl,
                timeoutMillis = JS_SOURCE_SAVE_TIMEOUT_MILLIS,
            )
            returnData.setData(source)
        } catch (error: TimeoutCancellationException) {
            returnData.setErrorMsg("JS源保存超时")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            returnData.setErrorMsg(error.localizedMessage ?: "JS源保存失败")
        }
    }

    fun validateJsSourceRequest(headers: Map<String, String>): ReturnData? =
        validateJsSourceRequest(
            headers,
            AppConfig.jsSourceApiToken,
            AppConfig.jsSourceApiTokenRequired,
        )

    internal fun validateJsSourceRequest(
        headers: Map<String, String>,
        configuredToken: String?,
        tokenRequired: Boolean = true,
    ): ReturnData? {
        val returnData = ReturnData()
        if (!hasValidJsSourceApiToken(headers, configuredToken, tokenRequired)) {
            return returnData.setErrorMsg("Web 书源访问令牌未配置或不正确")
        }
        if (headers.header("transfer-encoding") != null) {
            return returnData.setErrorMsg("JS源请求不支持 Transfer-Encoding")
        }
        val contentType = headers.header("content-type")
            ?.substringBefore(';')
            ?.trim()
        if (!contentType.equals("text/plain", ignoreCase = true)) {
            return returnData.setErrorMsg("JS源请求 Content-Type 必须为 text/plain")
        }
        val contentLength = headers.header("content-length")?.trim()?.toLongOrNull()
            ?: return returnData.setErrorMsg("JS源请求必须提供 Content-Length")
        if (contentLength < 0 || contentLength > JsSourceUpsert.MAX_SOURCE_BYTES) {
            return returnData.setErrorMsg("JS源脚本不能超过 1 MiB")
        }
        return null
    }

    fun hasValidJsSourceApiToken(headers: Map<String, String>): Boolean =
        hasValidJsSourceApiToken(
            headers,
            AppConfig.jsSourceApiToken,
            AppConfig.jsSourceApiTokenRequired,
        )

    internal fun hasValidJsSourceApiToken(
        headers: Map<String, String>,
        configuredToken: String?,
        tokenRequired: Boolean = true,
    ): Boolean {
        if (!tokenRequired) return true
        return matchesJsSourceApiToken(configuredToken, headers.header(JS_SOURCE_TOKEN_HEADER))
    }

    fun hasValidJsSourceWebSocketProtocol(headers: Map<String, String>): Boolean =
        hasValidJsSourceWebSocketProtocol(
            headers,
            AppConfig.jsSourceApiToken,
            AppConfig.jsSourceApiTokenRequired,
        )

    internal fun hasValidJsSourceWebSocketProtocol(
        headers: Map<String, String>,
        configuredToken: String?,
        tokenRequired: Boolean = true,
    ): Boolean {
        val protocols = headers.header(JS_SOURCE_WEBSOCKET_PROTOCOL_HEADER)
            ?.split(',')
            ?.map(String::trim)
            ?: return false
        if (!tokenRequired) return protocols.firstOrNull() == JS_SOURCE_WEBSOCKET_PROTOCOL
        val expected = jsSourceWebSocketProtocol(configuredToken) ?: return false
        if (protocols.size != 2 || protocols.first() != JS_SOURCE_WEBSOCKET_PROTOCOL) {
            return false
        }
        val actual = protocols.last()
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8),
        )
    }

    internal fun jsSourceWebSocketProtocol(token: String?): String? {
        val normalizedToken = token?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val encodedToken = normalizedToken.encodeUtf8().base64Url().trimEnd('=')
        return JS_SOURCE_WEBSOCKET_PROTOCOL_PREFIX + encodedToken
    }

    internal fun matchesJsSourceApiToken(expected: String?, actual: String?): Boolean {
        if (expected.isNullOrBlank() || actual == null) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8),
        )
    }

    val isJsSourceApiTokenRequired: ReturnData
        get() = ReturnData().setData(AppConfig.jsSourceApiTokenRequired)

    private fun Map<String, String>.header(name: String): String? {
        return entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    fun getSource(parameters: Map<String, List<String>>): ReturnData {
        val url = parameters["url"]?.firstOrNull()
        val returnData = ReturnData()
        if (url.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url不能为空，请指定源地址")
        }
        val bookSource = appDb.bookSourceDao.getBookSource(url)
            ?: return returnData.setErrorMsg("未找到源，请检查书源地址")
        return returnData.setData(bookSource)
    }

    fun deleteSources(postData: String?): ReturnData {
        kotlin.runCatching {
            GSON.fromJsonArray<BookSource>(postData).getOrThrow().let {
                SourceHelp.deleteBookSources(it)
            }
        }.onFailure {
            return ReturnData().setErrorMsg(it.localizedMessage ?: "数据格式错误")
        }
        return ReturnData().setData("已执行"/*okSources*/)
    }
}
