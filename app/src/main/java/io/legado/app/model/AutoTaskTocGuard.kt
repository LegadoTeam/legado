package io.legado.app.model

import io.legado.app.data.entities.Book
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Debug runs and scheduled runs can refresh the same book concurrently. */
internal class AutoTaskTocGuard {
    private class Entry {
        val mutex = Mutex()
        var users = 0
    }

    private val entries = mutableMapOf<String, Entry>()

    internal val activeBooks: Int
        get() = synchronized(entries) { entries.size }

    suspend fun <T> withBook(resolve: () -> Book?, update: suspend (Book) -> T): T {
        currentCoroutineContext().ensureActive()
        var key = resolve()?.bookUrl ?: error("refreshToc book was not found")
        while (true) {
            // Count waiters as well as the holder, including a cancelled waiter until it exits.
            val entry = synchronized(entries) {
                entries.getOrPut(key) { Entry() }.also { it.users++ }
            }
            val movedTo = try {
                entry.mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    val book = resolve() ?: error("refreshToc book was not found")
                    currentCoroutineContext().ensureActive()
                    if (book.bookUrl == key) return update(book)
                    book.bookUrl
                }
            } finally {
                synchronized(entries) {
                    entry.users--
                    if (entry.users == 0) entries.remove(key)
                }
            }
            // Reacquire using the new source URL without holding two book locks at once.
            key = movedTo
        }
    }
}
