package io.legado.app.model

import io.legado.app.data.entities.Book
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoTaskTocGuardTest {
    private val guard = AutoTaskTocGuard()

    @Test
    fun sameBookWaitsForFreshStateWhileOtherBooksProceed() = runBlocking {
        withTimeout(5_000) {
            val release = CompletableDeferred<Unit>()
            // These two distinct URLs have the same JVM string hash.
            var book = Book(bookUrl = "Aa", totalChapterNum = 1)
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({ book }) {
                    release.await()
                    book = it.copy(totalChapterNum = 2)
                }
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({ book }) { it.totalChapterNum }
            }
            assertFalse(second.isCompleted)
            guard.withBook({ Book(bookUrl = "BB") }) {
                assertEquals(2, guard.activeBooks)
            }
            release.complete(Unit)
            first.join()
            assertEquals(2, second.await())
            assertEquals(0, guard.activeBooks)
        }
    }

    @Test
    fun cancelledWaiterAndHolderReleaseTheirReferencesAndKeepQueueExclusive() = runBlocking {
        withTimeout(5_000) {
            val book = Book(bookUrl = "same")
            val holder = launch(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({ book }) { awaitCancellation() }
            }
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({ book }) { error("cancelled waiter executed") }
            }
            waiter.cancelAndJoin()
            val next = async(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({ book }) { true }
            }
            assertFalse(next.isCompleted)
            holder.cancelAndJoin()
            assertTrue(next.await())
            assertEquals(0, guard.activeBooks)
        }
    }

    @Test
    fun movedBookRejoinsTheNewUrlQueueAndRereadsUpdatePermission() = runBlocking {
        withTimeout(5_000) {
            var current = Book(bookUrl = "old")
            val moved = Book(bookUrl = "new")
            val releaseOld = CompletableDeferred<Unit>()
            val releaseNew = CompletableDeferred<Unit>()
            val oldOwner = launch(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({ current }) { releaseOld.await() }
            }
            val newOwner = launch(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({ moved }) { releaseNew.await() }
            }
            val movedLookup = CompletableDeferred<Unit>()
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                guard.withBook({
                    if (current.bookUrl == "new") movedLookup.complete(Unit)
                    current
                }) { it }
            }
            current = moved
            releaseOld.complete(Unit)
            oldOwner.join()
            movedLookup.await()
            assertFalse(queued.isCompleted)
            current = moved.copy(canUpdate = false)
            releaseNew.complete(Unit)
            newOwner.join()
            assertFalse(queued.await().canUpdate)
            assertEquals(0, guard.activeBooks)
        }
    }

    @Test
    fun failureAndDeletionDoNotRetainLocks() = runBlocking {
        val book = Book(bookUrl = "removed")
        var lookups = 0
        val removed = runCatching {
            guard.withBook({ if (++lookups == 1) book else null }) { true }
        }
        assertTrue(removed.exceptionOrNull() is IllegalStateException)
        assertEquals(0, guard.activeBooks)
        val failed = runCatching {
            guard.withBook({ book }) { error("refresh failed") }
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertEquals(0, guard.activeBooks)
    }
}
