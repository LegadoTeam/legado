package io.legado.app.help

import com.google.gson.JsonObject
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.utils.GSONStrict
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.getPrefString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splitties.init.appCtx
import java.util.concurrent.atomic.AtomicLong

/** durChapterTime also tracks opening a book. Only navigation can make a position dirty. */
internal class EnhancedProgressSync {
    private val revision = AtomicLong()
    private val navigation = AtomicLong()
    private val transfers = Mutex()

    fun moved(book: Book?, chapter: Int, position: Int, time: Long = System.currentTimeMillis()) {
        navigation.incrementAndGet()
        revision.incrementAndGet()
        if (book == null || chapter < 0 || position < 0) return
        val key = progressKey(book) ?: return
        LocalConfig.edit().putString(key, "$chapter:$position:$time").apply()
    }

    // A PDF outline or highlight can only be mapped to a character offset after layout.
    fun deferredMove(book: Book, time: Long = System.currentTimeMillis()): ((Int, Int) -> Unit)? {
        val key = progressKey(book) ?: return null
        revision.incrementAndGet()
        val request = navigation.incrementAndGet()
        return { chapter, position ->
            if (navigation.get() == request && key == progressKey(book)) {
                moved(book, chapter, position, time)
            }
        }
    }

    // A backward turn can precede layout. Retain the navigation time, never upload the sentinel.
    fun resolveChapterEnd(book: Book, chapter: Int, position: Int): Boolean =
        resolvePosition(book, chapter, Int.MAX_VALUE, position)

    // Layout can snap a bookmark to the paragraph start. Only remap an existing user move.
    fun resolvePosition(book: Book, chapter: Int, previous: Int, position: Int): Boolean {
        if (previous == position || position < 0 || position == Int.MAX_VALUE) return false
        val key = progressKey(book) ?: return false
        val time = pendingTime(key, chapter, previous) ?: return false
        moved(book, chapter, position, time)
        return true
    }

    fun accepted(book: Book?) {
        navigation.incrementAndGet()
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
        val shared = EnhancedProgressSync()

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

        internal fun hasPendingChange(book: Book, chapter: Int, position: Int): Boolean =
            progressKey(book)?.let { pendingTime(it, chapter, position) } != null
    }
}

internal fun parseEnhancedProgress(bytes: ByteArray, name: String, author: String): BookProgress {
    val json = requireNotNull(GSONStrict.fromJson(bytes.decodeToString(throwOnInvalidSequence = true),
        JsonObject::class.java))
    // The normal book adapters coerce strings and fractional numbers. A mistaken zero
    // here could turn an invalid remote file into permission to overwrite it.
    fun text(field: String): String? = json.get(field)?.takeUnless { it.isJsonNull }?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "无效的云端进度 $field" }
        it.asString
    }
    fun number(field: String): Long {
        val value = json.get(field)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
            "无效的云端进度 $field"
        }
        return requireNotNull(value.asString.toLongOrNull()?.takeIf { it >= 0 }) { "无效的云端进度 $field" }
    }
    fun coordinate(field: String) = number(field).also {
        require(it < Int.MAX_VALUE) { "无效的云端进度 $field" }
    }.toInt()
    require(text("name") == name && text("author") == author) { "云端进度与当前书籍不符" }
    return BookProgress(name, author, coordinate("durChapterIndex"), coordinate("durChapterPos"),
        if (json.has("durChapterTime")) number("durChapterTime") else 0L, text("durChapterTitle"))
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
