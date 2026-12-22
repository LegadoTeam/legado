package io.legado.app.help

import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.getPrefString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splitties.init.appCtx
import java.util.concurrent.atomic.AtomicLong

/** durChapterTime also tracks opening a book. Only navigation can make a position dirty. */
internal class EnhancedProgressSync {
    private val revision = AtomicLong()
    private val transfers = Mutex()

    fun moved(book: Book?, chapter: Int, position: Int, time: Long = System.currentTimeMillis()) {
        revision.incrementAndGet()
        if (book == null || chapter < 0 || position < 0) return
        val key = progressKey(book) ?: return
        LocalConfig.edit().putString(key, "$chapter:$position:$time").apply()
    }

    // A backward turn can precede layout. Retain the navigation time, never upload the sentinel.
    fun resolveChapterEnd(book: Book, chapter: Int, position: Int): Boolean {
        val key = progressKey(book) ?: return false
        val time = pendingTime(key, chapter, Int.MAX_VALUE) ?: return false
        if (position < 0 || position == Int.MAX_VALUE) return false
        revision.incrementAndGet()
        LocalConfig.edit().putString(key, "$chapter:$position:$time").apply()
        return true
    }

    fun accepted(book: Book?) {
        revision.incrementAndGet()
        book?.let(::progressKey)?.let { LocalConfig.edit().remove(it).apply() }
    }

    fun sync(
        book: Book,
        chapter: Int,
        position: Int,
        newProgress: ((BookProgress) -> Unit)?,
        uploaded: (() -> Unit)?,
        unchanged: (() -> Unit)?,
        isCurrent: () -> Boolean
    ) {
        if (chapter < 0 || position < 0 || position == Int.MAX_VALUE) return
        val key = progressKey(book) ?: return
        val request = revision.incrementAndGet()
        fun current() = request == revision.get() && isCurrent() && key == progressKey(book)
        // Take the title after the preceding saveRead on the single writer. Never block it on I/O.
        globalExecutor.execute {
            if (!current()) return@execute
            val pending = pendingTime(key, chapter, position)
            val local = BookProgress(book).copy(durChapterIndex = chapter, durChapterPos = position,
                durChapterTime = pending ?: book.durChapterTime)
            Coroutine.async {
                transfers.withLock {
                    if (!current()) return@withLock null
                    AppWebDav.syncEnhancedProgress(local, pending, ::current)
                }
            }.onError {
                AppLog.put("同步阅读进度失败\n${it.localizedMessage}", it)
            }.onSuccess { result ->
                if (result == null || !current()) return@onSuccess
                if (result is ProgressResult.Cloud) {
                    newProgress?.invoke(result.progress)
                } else {
                    if (pending != null) LocalConfig.edit().remove(key).apply()
                    if (result == ProgressResult.Uploaded) uploaded?.invoke() else unchanged?.invoke()
                }
            }
        }
    }

    companion object {
        // Local-only: restoring a backup to another device must not authorize a write.
        private fun progressKey(book: Book): String? {
            if (!AppConfig.syncBookProgress || !AppConfig.syncBookProgressPlus) return null
            val user = appCtx.getPrefString(PreferKey.webDavAccount)
            if (user.isNullOrEmpty() || appCtx.getPrefString(PreferKey.webDavPassword).isNullOrEmpty()) return null
            val identity = listOf(appCtx.getPrefString(PreferKey.webDavUrl), AppConfig.webDavDir,
                user, book.bookUrl, book.name, book.author).joinToString("\u0000")
            return "webDavProgress." + MD5Utils.md5Encode(identity)
        }

        private fun pendingTime(key: String, chapter: Int, position: Int): Long? {
            val prefix = "$chapter:$position:"
            return LocalConfig.getString(key, null)?.takeIf { it.startsWith(prefix) }
                ?.removePrefix(prefix)?.toLongOrNull()
        }

        fun hasPendingChange(book: Book): Boolean {
            val key = progressKey(book) ?: return false
            return LocalConfig.contains(key)
        }
    }
}

internal sealed interface ProgressResult {
    data class Cloud(val progress: BookProgress) : ProgressResult
    data object Uploaded : ProgressResult
    data object Unchanged : ProgressResult
}

internal fun progressDecision(
    local: BookProgress, cloud: BookProgress?, pendingTime: Long?, now: Long, modifiedAt: Long? = null
): ProgressResult {
    if (cloud == null) return ProgressResult.Uploaded
    if (local.durChapterIndex == cloud.durChapterIndex && local.durChapterPos == cloud.durChapterPos) {
        return ProgressResult.Unchanged
    }
    // An older chapter can be a newer read. Unknown, tied or future clocks need confirmation.
    return if (pendingTime != null && pendingTime <= now && cloud.durChapterTime > 0 &&
        pendingTime > cloud.durChapterTime && (modifiedAt == null || pendingTime > modifiedAt)
    ) ProgressResult.Uploaded else ProgressResult.Cloud(cloud)
}
