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
import io.legado.app.utils.getClipText
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.runCatchingCancellable
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers


class RssSourceEditViewModel(application: Application) : BaseViewModel(application) {
    var autoComplete = false
    var rssSource: RssSource? = null

    fun initData(intent: Intent, onFinally: () -> Unit) {
        execute {
            val key = intent.getStringExtra("sourceUrl")
            if (key != null) {
                appDb.rssSourceDao.getByKey(key)?.let {
                    rssSource = it
                }
            }
        }.onFinally {
            onFinally()
        }
    }

    fun save(source: RssSource, success: ((RssSource) -> Unit)) {
        execute {
            if (source.sourceUrl.isBlank() || source.sourceName.isBlank()) {
                throw NoStackTraceException(context.getString(R.string.non_null_name_url))
            }
            val previous = rssSource
            if (previous == null || !source.equal(previous) || previous.jsLib != source.jsLib) {
                source.lastUpdateTime = System.currentTimeMillis()
            }
            try {
                appDb.saveEditedRssSource(previous?.sourceUrl, source)
            } catch (e: SQLiteConstraintException) {
                if (previous == null || previous.sourceUrl == source.sourceUrl) throw e
                throw NoStackTraceException(context.getString(R.string.rss_source_move_conflict))
            }
            rssSource = source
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

internal fun AppDatabase.saveEditedRssSource(previousUrl: String?, source: RssSource) {
    runInTransaction {
        if (previousUrl != null && previousUrl != source.sourceUrl) {
            rssSourceDao.delete(previousUrl)
            rssStarDao.updateOrigin(source.sourceUrl, previousUrl)
            rssArticleDao.updateOrigin(source.sourceUrl, previousUrl)
            cacheDao.deleteSourceVariables(previousUrl)
        }
        rssSourceDao.insert(source)
    }
}
