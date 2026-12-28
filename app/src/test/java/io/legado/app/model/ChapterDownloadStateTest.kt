package io.legado.app.model

import io.legado.app.help.book.ContentSaveKey
import io.legado.app.help.book.ContentSaveToken
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ChapterDownloadStateTest {
    @Test
    fun onlyTheCurrentReadingWaiterCanReleaseItsLayoutBeforeCompletion() {
        val state = ChapterDownloadState()
        state.enqueue(0..0)
        val ticket = checkNotNull(state.claimManual(0))
        val first = ContentSaveToken(ContentSaveKey("book", 0), "folder", 1L)
        val replacement = first.copy()
        state.claimRead(0, first)
        state.claimRead(0, replacement)
        state.claimRead(0) // Independent speech does not own a reader layout.
        state.cancelLayoutWait(ticket, first)
        assertSame(replacement, ticket.waitingLayoutToken)
        state.cancelLayoutWait(ticket, replacement)
        assertNull(ticket.waitingLayoutToken)
        state.claimRead(0, replacement)
        assertTrue(state.finish(ticket, Result.success("chapter")))
        state.cancelLayoutWait(ticket, replacement)
        assertEquals(first, ticket.waitingLayoutToken)
        assertNotEquals(first.copy(version = 2L), ticket.waitingLayoutToken)
    }

    @Test
    fun `terminal shelf failure cannot consume an explicit request that joined in flight`() {
        val state = ChapterDownloadState()
        state.enqueue(1..2, shelfPreload = true)
        val batch = state.claimBatch(listOf(1, 2), manual = true)
        assertEquals(2, batch.size)
        state.enqueue(1..1)
        val error = Result.failure<String>(IllegalStateException("blocked"))
        batch.forEach { state.finish(it, error, retryManual = false) }
        assertEquals(listOf(1), state.waitingIndexes())
        val explicit = state.claimManual(1)!!
        assertFalse(explicit.suppressNavigation)
        state.finish(explicit, error, retryManual = false)
        assertTrue(state.isIdle)
    }

    @Test
    fun `mixed cache batches split at claim and explicit downloads take priority in either order`() {
        val state = ChapterDownloadState()
        state.enqueue(2..2)
        state.enqueue(1..4, shelfPreload = true)
        state.enqueue(3..3)
        val background = state.claimBatch(listOf(1, 2, 3, 4), manual = true)
        assertEquals(listOf(1, 4), background.map { it.index })
        assertTrue(background.all { it.suppressNavigation })
        val explicit = state.claimBatch(state.waitingIndexes(), manual = true)
        assertEquals(listOf(2, 3), explicit.map { it.index })
        assertTrue(explicit.none { it.suppressNavigation })
    }

    @Test
    fun `borrowed work restores its origin and a late explicit request applies on retry`() {
        val state = ChapterDownloadState()
        state.enqueue(1..3, shelfPreload = true)
        val borrowed = state.claimBatch(listOf(1, 2), manual = false)
        assertEquals(2, borrowed.size)
        assertTrue(borrowed.none { it.suppressNavigation })
        borrowed.forEach { state.finish(it) }
        val owner = state.claimManual(1)!!
        assertTrue(owner.suppressNavigation)
        state.enqueue(1..1)
        state.finish(owner, fallback = true)
        assertFalse(state.claimManual(1)!!.suppressNavigation)
        val reader = state.claimRead(2).first
        assertFalse(reader.suppressNavigation)
        state.invalidate(listOf(2))
        assertTrue(state.claimManual(2)!!.suppressNavigation)
        state.stopManual()
        state.enqueue(3..3)
        assertFalse(state.claimManual(3)!!.suppressNavigation)
    }

    @Test
    fun `shelf resource intent survives borrowing failure and replacement but stays in range`() {
        val state = ChapterDownloadState()
        state.enqueue(2..4, refreshResources = true)
        assertFalse(state.requestsResourceRefresh(1))
        assertFalse(state.requestsResourceRefresh(5))
        val old = state.claimRead(2).first
        state.invalidate(listOf(2))
        assertFalse(state.isCurrent(old))
        assertTrue(state.requestsResourceRefresh(2))
        val owner = state.claimRead(2).first
        assertFalse(state.finish(old, Result.success("obsolete")))
        state.finish(owner, Result.failure(IllegalStateException("offline")))
        assertTrue(state.requestsResourceRefresh(2))
        val retry = state.claimManual(2)!!
        state.finish(retry, Result.success("text only"), manualComplete = { false })
        assertTrue(state.requestsResourceRefresh(2))
        state.finish(state.claimManual(2)!!, Result.success("complete resources"))
        assertFalse(state.requestsResourceRefresh(2))
        assertTrue(state.requestsResourceRefresh(3))
        state.stopManual()
        assertFalse(state.requestsResourceRefresh(3))
    }

    @Test
    fun `refresh replaces only target owners and preserves explicit caching`() = runBlocking {
        val state = ChapterDownloadState()
        state.enqueue(listOf(1, 2, 4))
        val old = state.claimRead(1).first
        val outside = state.claimRead(2).first
        val readerOnly = state.claimRead(3).first
        state.invalidate(listOf(1, 3))
        assertNull(old.result.await())
        assertNull(readerOnly.result.await())
        assertEquals(listOf(4, 1), state.waitingIndexes())
        assertSame(outside, state.claimRead(2).first)
        val fresh = state.claimRead(1).first
        assertNotSame(old, fresh)
        assertFalse(state.finish(old, Result.success("obsolete")))
        assertFalse(fresh.result.isCompleted)
        state.stopManual()
        state.invalidate(listOf(1))
        assertFalse(state.hasManualWork)
        assertTrue(state.finish(outside))
        assertTrue(state.isIdle)
    }

    @Test
    fun `cancelled prefetch restores only borrowed manual requests`() {
        val state = ChapterDownloadState()
        state.enqueue(listOf(1, 2))
        val batch = state.claimBatch(listOf(1, 2, 3), manual = false)
        assertEquals(0, state.waitCount)
        batch.forEach { state.finish(it) }
        assertEquals(listOf(1, 2), state.waitingIndexes())
        assertEquals(0, state.runningCount)
    }

    @Test
    fun `declining a one chapter batch restores its manual request`() {
        val state = ChapterDownloadState()
        state.enqueue(listOf(1))
        val other = state.claimRead(2).first
        val batch = state.claimBatch(listOf(1, 2), manual = false)
        assertEquals(1, batch.size)
        batch.forEach { state.finish(it) }
        assertEquals(listOf(1), state.waitingIndexes())
        assertSame(other, state.claimRead(2).first)
    }

    @Test
    fun `a manual request added during reading survives reader cancellation`() {
        val state = ChapterDownloadState()
        val read = state.claimRead(1).first
        state.enqueue(listOf(1))
        assertTrue(state.hasManualWork)
        state.finish(read)
        assertEquals(listOf(1), state.waitingIndexes())
    }

    @Test
    fun `reader text success retains manual work until images are cached`() {
        val state = ChapterDownloadState()
        val read = state.claimRead(1).first
        state.enqueue(listOf(1))
        state.finish(read, Result.success("text with images"), manualComplete = { false })
        assertEquals(listOf(1), state.waitingIndexes())
        state.finish(state.claimManual(1)!!, Result.success("text with images"))
        assertTrue(state.isIdle)
    }

    @Test
    fun `completion checks shelf intent atomically and resumes readers outside the lock`() = runBlocking {
        val state = ChapterDownloadState()
        val ticket = state.claimRead(1).first
        val waiter = async(Dispatchers.Unconfined) {
            val result = ticket.result.await()
            assertFalse("Reader continuation must not run under the download lock", Thread.holdsLock(state))
            result!!.getOrThrow()
        }
        state.enqueue(listOf(1), refreshResources = true)
        state.finish(ticket, Result.success("old resources"), manualComplete = {
            assertTrue("Shelf intent must be checked under the enqueue lock", Thread.holdsLock(state))
            !state.requestsResourceRefresh(1)
        })
        assertEquals("old resources", waiter.await())
        assertEquals(listOf(1), state.waitingIndexes())
        assertTrue(state.requestsResourceRefresh(1))
    }

    @Test
    fun `stopping clears borrowed intent but permits a later new request`() {
        val state = ChapterDownloadState()
        state.enqueue(listOf(1, 2))
        val batch = state.claimBatch(listOf(1, 2), manual = false)
        state.stopManual()
        state.enqueue(listOf(2))
        batch.forEach { state.finish(it) }
        assertEquals(listOf(2), state.waitingIndexes())
    }

    @Test
    fun `late cleanup never releases a replacement owner`() {
        val state = ChapterDownloadState()
        val old = state.claimRead(1).first
        assertTrue(state.finish(old))
        val current = state.claimRead(1).first
        assertFalse(state.finish(old, fallback = true))
        assertSame(current, state.claimRead(1).first)
        assertFalse(current.result.isCompleted)
        assertTrue(state.canBatch(1))
    }

    @Test
    fun `partial batch success is not returned or marked for fallback`() = runBlocking {
        val state = ChapterDownloadState()
        state.enqueue(listOf(1, 2))
        val batch = state.claimBatch(listOf(1, 2), manual = true)
        state.finish(batch[0], Result.success("first"))
        state.finish(batch[1], fallback = true)
        batch.forEach { state.finish(it, fallback = true) }
        assertEquals(listOf(2), state.waitingIndexes())
        assertEquals("first", batch[0].result.await()!!.getOrThrow())
        assertTrue(state.canBatch(1))
        assertFalse(state.canBatch(2))
        assertTrue(state.claimBatch(listOf(2), manual = false).isEmpty())
        assertNotNull(state.claimManual(2))
    }

    @Test
    fun `pure reader cancellation and failure never create explicit downloads`() {
        val state = ChapterDownloadState()
        state.finish(state.claimRead(1).first)
        state.finish(state.claimRead(2).first, Result.failure(IllegalStateException("offline")))
        assertTrue(state.isIdle)
        assertFalse(state.hasManualWork)
    }

    @Test
    fun `terminal manual failure does not retry`() {
        val state = ChapterDownloadState()
        state.enqueue(listOf(1))
        state.finish(state.claimManual(1)!!, Result.failure(IllegalStateException("offline")), retryManual = false)
        assertTrue(state.isIdle)
    }

    @Test
    fun `overlapping reads share one owner and cancelling a waiter preserves its result`() = runBlocking {
        withTimeout(5000) {
            val state = ChapterDownloadState()
            val claims = (1..24).map { async(Dispatchers.Default) { state.claimRead(1) } }.awaitAll()
            assertEquals(1, claims.count { it.second })
            val owner = claims.first().first
            assertTrue(claims.all { it.first === owner })
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { owner.result.await() }
            val reader = async(start = CoroutineStart.UNDISPATCHED) { owner.result.await() }
            cancelled.cancelAndJoin()
            assertFalse(owner.result.isCancelled)
            state.finish(owner, Result.success("shared"))
            assertEquals("shared", reader.await()!!.getOrThrow())
            assertTrue(state.isIdle)
        }
    }

    @Test
    fun `batch cannot claim a running read or the same index twice`() {
        val state = ChapterDownloadState()
        val reader = state.claimRead(2).first
        val batch = state.claimBatch(listOf(1, 1, 2, 3), manual = false)
        assertEquals(listOf(1, 3), batch.map { it.index })
        batch.forEach { state.finish(it) }
        assertSame(reader, state.claimRead(2).first)
    }
}
