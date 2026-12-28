package io.legado.app.model

import io.legado.app.help.book.ContentSaveToken
import kotlinx.coroutines.CompletableDeferred

/** One owner per chapter; a manual cache request survives a reader borrowing its work. */
internal class ChapterDownloadState {
    class Ticket internal constructor(
        val index: Int,
        internal var manualRequested: Boolean,
        val suppressNavigation: Boolean,
    ) {
        // null means that the owner stopped or a batch missed this chapter: callers may retry.
        val result = CompletableDeferred<Result<String>?>()
        // The reader awaiting this revision owns its layout and navigation callback.
        @Volatile internal var waitingLayoutToken: ContentSaveToken? = null
    }

    private val waiting = linkedSetOf<Int>()
    private val running = linkedMapOf<Int, Ticket>()
    private val batchFallback = hashSetOf<Int>()
    private val resourceRefresh = hashSetOf<Int>()
    // Keep the queue origin while a reader owns the chapter, including across retries.
    private val shelfOnly = hashSetOf<Int>()

    val waitCount get() = synchronized(this) { waiting.size }
    val runningCount get() = synchronized(this) { running.size }
    val isIdle get() = synchronized(this) { waiting.isEmpty() && running.isEmpty() }
    val hasManualWork get() = synchronized(this) {
        waiting.isNotEmpty() || running.values.any { it.manualRequested }
    }

    @Synchronized
    fun enqueue(indexes: Iterable<Int>, refreshResources: Boolean = false, shelfPreload: Boolean = false) {
        indexes.forEach { index ->
            if (refreshResources) resourceRefresh.add(index)
            val ticket = running[index]
            // A user request takes priority regardless of enqueue order.
            if (!shelfPreload) shelfOnly.remove(index)
            else if (index !in waiting && ticket?.manualRequested != true) shelfOnly.add(index)
            if (ticket == null) waiting.add(index) else ticket.manualRequested = true
        }
    }

    @Synchronized
    fun stopManual() {
        waiting.clear()
        batchFallback.clear()
        resourceRefresh.clear()
        shelfOnly.clear()
        running.values.forEach { it.manualRequested = false }
    }

    @Synchronized
    fun waitingIndexes(): List<Int> = waiting.toList()

    /** Refresh only these chapters; preserve explicit caching and release readers to retry. */
    fun invalidate(indexes: Iterable<Int>) {
        val obsolete = synchronized(this) {
            indexes.mapNotNull { index ->
                batchFallback.remove(index)
                running.remove(index)?.also { if (it.manualRequested) waiting.add(index) }
            }
        }
        obsolete.forEach { it.result.complete(null) }
    }

    @Synchronized
    fun discardWaiting(index: Int) {
        waiting.remove(index)
        shelfOnly.remove(index)
        resourceRefresh.remove(index)
    }

    @Synchronized
    fun requestsResourceRefresh(index: Int): Boolean = index in resourceRefresh

    @Synchronized
    fun isCurrent(ticket: Ticket): Boolean = running[ticket.index] === ticket

    @Synchronized
    fun canBatch(index: Int): Boolean = index !in batchFallback

    @Synchronized
    fun claimManual(index: Int): Ticket? {
        if (index !in waiting || index in running) return null
        return begin(index, index in shelfOnly)
    }

    /** Atomic join-or-create, shared by ordinary reading and read-aloud. */
    @Synchronized
    fun claimRead(index: Int, layoutToken: ContentSaveToken? = null): Pair<Ticket, Boolean> {
        running[index]?.let {
            if (layoutToken != null) it.waitingLayoutToken = layoutToken
            return it to false
        }
        return begin(index) to true
    }

    @Synchronized
    fun cancelLayoutWait(ticket: Ticket, token: ContentSaveToken) {
        if (running[ticket.index] === ticket && ticket.waitingLayoutToken === token) {
            ticket.waitingLayoutToken = null
        }
    }

    @Synchronized
    fun claimBatch(indexes: List<Int>, manual: Boolean): List<Ticket> {
        val tickets = mutableListOf<Ticket>()
        for (index in indexes) {
            if (index in running || index in batchFallback || (manual && index !in waiting)) continue
            // A batch runs one script with a single navigation policy.
            val suppress = manual && index in shelfOnly
            if (tickets.isNotEmpty() && tickets.first().suppressNavigation != suppress) continue
            tickets.add(begin(index, suppress))
        }
        return tickets
    }

    private fun begin(index: Int, suppressNavigation: Boolean = false): Ticket =
        Ticket(index, waiting.remove(index), suppressNavigation).also { running[index] = it }

    /** A late callback cannot release a newer owner or restore a stopped manual request. */
    fun finish(
        ticket: Ticket,
        result: Result<String>? = null,
        retryManual: Boolean = true,
        fallback: Boolean = false,
        manualComplete: () -> Boolean = { true },
        onFinished: () -> Unit = {},
    ): Boolean {
        synchronized(this) {
            if (running[ticket.index] !== ticket) return false
            onFinished()
            running.remove(ticket.index)
            if (result?.isSuccess == true) {
                batchFallback.remove(ticket.index)
                // Evaluate under the enqueue lock: a new shelf refresh cannot be lost between
                // checking its intent and finishing an ordinary text/image request.
                if (ticket.manualRequested && !manualComplete()) waiting.add(ticket.index)
                else resourceRefresh.remove(ticket.index)
            } else {
                // An explicit request that arrived during the last shelf attempt still
                // needs its first attempt with interactive navigation allowed.
                val promoted = ticket.suppressNavigation && ticket.index !in shelfOnly
                if (ticket.manualRequested && (retryManual || promoted)) waiting.add(ticket.index)
                else resourceRefresh.remove(ticket.index)
                if (fallback) batchFallback.add(ticket.index)
            }
            if (ticket.index !in waiting) shelfOnly.remove(ticket.index)
        }
        ticket.result.complete(result)
        return true
    }
}
