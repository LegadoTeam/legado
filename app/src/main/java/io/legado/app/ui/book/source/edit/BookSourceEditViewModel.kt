package io.legado.app.ui.book.source.edit

import android.app.Application
import android.content.Intent
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppCacheManager
import io.legado.app.help.ConcurrentRateLimiter.Companion.concurrentRecordMap
import io.legado.app.help.RuleComplete
import io.legado.app.help.config.SourceConfig
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.newCallStrResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.source.clearExploreKindsCache
import io.legado.app.help.source.clearSharedGlobalStateBySourceKey
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.help.storage.ImportOldData
import io.legado.app.model.SharedJsScope
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getClipText
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.jsonPath
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.runCatchingCancellable
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers
import splitties.init.appCtx
import java.util.concurrent.Callable


class BookSourceEditViewModel(application: Application) : BaseViewModel(application) {
    var autoComplete = false
    internal class Edit(val source: BookSource, val snapshot: BookSourcePart)

    internal var editing: Edit? = null
        private set
    val bookSource get() = editing?.source

    fun initData(intent: Intent, onFinally: () -> Unit) {
        val url = intent.getStringExtra("sourceUrl")
        if (url == null || editing != null) return onFinally()
        execute {
            // 正文和修订号要来自同一版本，并在主线程一起交给编辑页。
            appDb.runInTransaction(Callable {
                appDb.bookSourceDao.getBookSource(url)?.let {
                    Edit(it, checkNotNull(appDb.bookSourceDao.getBookSourcePart(url)))
                }
            })
        }.onSuccess {
            if (editing == null) editing = it
        }.onFinally {
            onFinally()
        }
    }

    internal fun save(
        original: Edit?,
        source: BookSource,
        confirmedTarget: BookSourcePart?,
        success: (BookSource) -> Unit,
    ) {
        val previous = original?.source
        execute {
            if (source.bookSourceUrl.isBlank() || source.bookSourceName.isBlank()) {
                throw NoStackTraceException(context.getString(R.string.non_null_name_url))
            }
            val changed = !source.equal(previous ?: BookSource())
            if (changed) source.lastUpdateTime = System.currentTimeMillis()

            val saved = appDb.saveEditedBookSource(original?.snapshot, source, confirmedTarget)
            concurrentRecordMap.remove(source.bookSourceUrl)

            // 配置、脚本和发现缓存无法随数据库回滚，提交成功后再清理。
            if (previous != null) {
                clearMovedBookSourceState(previous.bookSourceUrl, saved.bookSourceUrl)
                if (changed && previous.exploreUrl != source.exploreUrl) {
                    runCatchingCancellable { previous.clearExploreKindsCache() }
                        .onFailure { it.printOnDebug() }
                }
                if (changed && previous.jsLib != source.jsLib) {
                    runCatchingCancellable { SharedJsScope.remove(previous.jsLib) }
                        .onFailure { it.printOnDebug() }
                }
            }
            Edit(source, saved)
        }.onSuccess {
            editing = it
            success(it.source)
        }.onError {
            context.toastOnUi(it.localizedMessage)
            it.printOnDebug()
        }
    }

    fun pasteSource(onSuccess: (source: BookSource) -> Unit) {
        execute(context = Dispatchers.Main) {
            val text = context.getClipText()
            if (text.isNullOrBlank()) {
                throw NoStackTraceException("剪贴板为空")
            } else {
                importSource(text, onSuccess)
            }
        }.onError {
            context.toastOnUi(it.localizedMessage ?: "Error")
            it.printOnDebug()
        }
    }

    fun importSource(text: String, finally: (source: BookSource) -> Unit) {
        execute {
            importSource(text)
        }.onSuccess {
            finally.invoke(it)
        }.onError {
            context.toastOnUi(it.localizedMessage ?: "Error")
            it.printOnDebug()
        }
    }

    suspend fun importSource(text: String): BookSource {
        return when {
            text.isAbsUrl() -> {
                val text1 = okHttpClient.newCallStrResponse { url(text) }.body
                importSource(text1!!)
            }

            text.isJsonArray() -> {
                if (text.contains("ruleSearchUrl") || text.contains("ruleFindUrl")) {
                    val items: List<Map<String, Any>> = jsonPath.parse(text).read("$")
                    val jsonItem = jsonPath.parse(items[0])
                    ImportOldData.fromOldBookSource(jsonItem)
                } else {
                    GSON.fromJsonArray<BookSource>(text).getOrThrow()[0]
                }
            }

            text.isJsonObject() -> {
                if (text.contains("ruleSearchUrl") || text.contains("ruleFindUrl")) {
                    val jsonItem = jsonPath.parse(text)
                    ImportOldData.fromOldBookSource(jsonItem)
                } else {
                    GSON.fromJsonObject<BookSource>(text).getOrThrow()
                }
            }

            else -> throw NoStackTraceException("格式不对")
        }
    }

    fun clearCookie(url: String) {
        execute {
            CookieStore.removeCookie(url)
        }
    }

    fun ruleComplete(rule: String?, preRule: String? = null, type: Int = 1): String? {
        if (autoComplete) {
            return RuleComplete.autoComplete(rule, preRule, type)
        }
        return rule
    }

}

internal fun clearMovedBookSourceState(oldUrl: String, newUrl: String) {
    // 同址保存（包括登录、调试前的保存）保留用户的换源评分。
    if (oldUrl == newUrl) return
    clearSharedGlobalStateBySourceKey(BookSource::class.java, oldUrl)
    AppCacheManager.clearSourceVariables()
    runCatchingCancellable { SourceConfig.removeSource(oldUrl) }
        .onFailure { it.printOnDebug() }
}

// BookSourcePart.equals 只比较地址。校验状态和响应耗时会在后台更新，不代表用户改了书源。
internal fun isSameOccupied(current: BookSourcePart?, expected: BookSourcePart?): Boolean {
    if (current == null || expected == null) return current == null && expected == null
    return current.bookSourceUrl == expected.bookSourceUrl &&
        current.sourceRevision == expected.sourceRevision &&
        current.lastUpdateTime == expected.lastUpdateTime &&
        current.bookSourceName == expected.bookSourceName &&
        current.bookSourceGroup == expected.bookSourceGroup &&
        current.customOrder == expected.customOrder &&
        current.enabled == expected.enabled &&
        current.enabledExplore == expected.enabledExplore &&
        current.weight == expected.weight
}

internal fun AppDatabase.saveEditedBookSource(
    original: BookSourcePart?,
    source: BookSource,
    confirmedTarget: BookSourcePart?,
): BookSourcePart = runInTransaction(Callable {
    val previousUrl = original?.bookSourceUrl
    val current = previousUrl?.let { bookSourceDao.getBookSourcePart(it) }
    val targetUrl = source.bookSourceUrl
    if (!isSameOccupied(current, original) ||
        (previousUrl != targetUrl && !isSameOccupied(bookSourceDao.getBookSourcePart(targetUrl), confirmedTarget))
    ) {
        throw NoStackTraceException(appCtx.getString(R.string.source_changed_during_edit))
    }
    if (previousUrl != null && previousUrl != targetUrl) {
        bookSourceDao.delete(previousUrl)
        cacheDao.deleteSourceVariables(previousUrl)
    }
    if (current != null) source.respondTime = current.respondTime
    bookSourceDao.insert(source)
    BookSourceUrlNormalizer.normalize(source.bookSourceUrl).takeIf { it.isNotEmpty() }?.let {
        bookSourceBlacklistDao.delete(it)
    }
    checkNotNull(bookSourceDao.getBookSourcePart(targetUrl))
})
