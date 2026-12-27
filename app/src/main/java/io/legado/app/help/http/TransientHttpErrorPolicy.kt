package io.legado.app.help.http

import kotlinx.coroutines.currentCoroutineContext
import java.io.IOException
import kotlin.coroutines.CoroutineContext

/**
 * 协程上下文标记：在书源相似度过滤等严格校验任务中，遇到 401/403/407/451 访问受限
 * 或 408/429/5xx 临时 HTTP 错误时抛出 [TransientHttpStatusException]，
 * 避免将其错误页当成「搜不到书/空目录/空正文」误判并缓存为确定的无结果。
 */
internal object FailOnTransientHttpError : CoroutineContext.Element,
    CoroutineContext.Key<FailOnTransientHttpError> {
    override val key: CoroutineContext.Key<*> get() = this
}

class TransientHttpStatusException(
    val code: Int,
    val url: String,
    val statusMessage: String = "",
) : IOException(
    if (statusMessage.isNotBlank()) "HTTP $code $statusMessage" else "HTTP $code"
)

internal fun isTransientHttpErrorCode(code: Int): Boolean {
    return code == 401 ||
        code == 403 ||
        code == 407 ||
        code == 408 ||
        code == 429 ||
        code == 451 ||
        code in 500..599
}

internal suspend fun checkTransientHttpError(response: StrResponse) {
    if (currentCoroutineContext()[FailOnTransientHttpError] == null) return
    val code = response.code()
    if (isTransientHttpErrorCode(code)) {
        throw TransientHttpStatusException(code, response.url, response.message())
    }
}
