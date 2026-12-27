package io.legado.app.ui.rss.source.edit

import android.app.Application
import android.content.Intent
import android.database.sqlite.SQLiteConstraintException
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.RssSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppCacheManager
import io.legado.app.help.ConcurrentRateLimiter.Companion.concurrentRecordMap
import io.legado.app.help.RuleComplete
import io.legado.app.help.http.CookieStore
import io.legado.app.help.source.clearSharedGlobalState
import io.legado.app.help.source.removeSortCache
import io.legado.app.model.SharedJsScope
import io.legado.app.ui.association.parseSingleRssSourceJson
import io.legado.app.utils.GSON
import io.legado.app.utils.getClipText
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.runCatchingCancellable
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers
import splitties.init.appCtx


class RssSourceEditViewModel(application: Application) : BaseViewModel(application) {
    var autoComplete = false
    var rssSource: RssSource? = null
        private set

    fun initData(intent: Intent, onFinally: () -> Unit) {
        val url = intent.getStringExtra("sourceUrl")
        if (url == null || rssSource != null) return onFinally()
        execute {
            appDb.rssSourceDao.getByKey(url)
        }.onSuccess {
            if (rssSource == null) rssSource = it
        }.onFinally {
            onFinally()
        }
    }

    internal fun save(
        previous: RssSource?,
        source: RssSource,
        confirmedTarget: RssSource?,
        success: (RssSource) -> Unit,
    ) {
        execute {
            if (source.sourceUrl.isBlank() || source.sourceName.isBlank()) {
                throw NoStackTraceException(context.getString(R.string.non_null_name_url))
            }
            if (previous == null || !source.equal(previous) || previous.jsLib != source.jsLib) {
                source.lastUpdateTime = System.currentTimeMillis()
            }
            try {
                appDb.saveEditedRssSource(previous, source, confirmedTarget)
            } catch (e: SQLiteConstraintException) {
                if (previous == null || previous.sourceUrl == source.sourceUrl) throw e
                throw NoStackTraceException(context.getString(R.string.rss_source_move_conflict))
            }
            concurrentRecordMap.remove(source.sourceUrl)

            // 迁移可能因重复收藏或文章失败。只在提交成功后清理旧源的运行状态。
            if (previous != null) {
                if (previous.sourceUrl != source.sourceUrl) {
                    previous.clearSharedGlobalState()
                    AppCacheManager.clearSourceVariables()
                }
                if (previous.sortUrl != source.sortUrl) {
                    runCatchingCancellable { previous.removeSortCache() }
                        .onFailure { it.printOnDebug() }
                }
                if (previous.jsLib != source.jsLib) {
                    runCatchingCancellable { SharedJsScope.remove(previous.jsLib) }
                        .onFailure { it.printOnDebug() }
                }
            }
            source
        }.onSuccess {
            rssSource = it
            success(it)
        }.onError {
            context.toastOnUi(it.localizedMessage)
            it.printOnDebug()
        }
    }

    fun pasteSource(onSuccess: (source: RssSource) -> Unit) {
        execute(context = Dispatchers.Main) {
            context.getClipText()?.let(::parseSingleRssSourceJson)
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }.onSuccess {
            if (it != null) {
                onSuccess(it)
            } else {
                context.toastOnUi("格式不对")
            }
        }
    }

    fun importSource(text: String, finally: (source: RssSource) -> Unit) {
        execute {
            finally.invoke(parseSingleRssSourceJson(text))
        }.onError {
            context.toastOnUi(it.stackTraceStr)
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

// 订阅源没有独立修订号，equals 又只比较地址，确认与落库都核对完整记录。
internal fun isSameOccupied(current: RssSource?, expected: RssSource?): Boolean {
    if (current == null || expected == null) return current == null && expected == null
    return current.sourceUrl == expected.sourceUrl && GSON.toJson(current) == GSON.toJson(expected)
}

internal fun AppDatabase.saveEditedRssSource(
    original: RssSource?,
    source: RssSource,
    confirmedTarget: RssSource?,
) {
    runInTransaction {
        val previousUrl = original?.sourceUrl
        val targetUrl = source.sourceUrl
        if ((previousUrl != null && !isSameOccupied(rssSourceDao.getByKey(previousUrl), original)) ||
            (previousUrl != targetUrl && !isSameOccupied(rssSourceDao.getByKey(targetUrl), confirmedTarget))
        ) {
            throw NoStackTraceException(appCtx.getString(R.string.source_changed_during_edit))
        }
        if (previousUrl != null && previousUrl != targetUrl) {
            rssSourceDao.delete(previousUrl)
            rssStarDao.updateOrigin(source.sourceUrl, previousUrl)
            rssArticleDao.updateOrigin(source.sourceUrl, previousUrl)
            cacheDao.deleteSourceVariables(previousUrl)
        }
        rssSourceDao.insert(source)
    }
}
