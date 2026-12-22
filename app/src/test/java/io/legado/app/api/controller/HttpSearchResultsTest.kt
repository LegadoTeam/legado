package io.legado.app.api.controller

import io.legado.app.data.entities.SearchBook
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HttpSearchResultsTest {

    private val firstBook = SearchBook(bookUrl = "first")
    private val secondBook = SearchBook(bookUrl = "second")

    @Test
    fun timeoutDuringReplacementReturnsPreviousCompleteBatch() = runBlocking {
        val results = HttpSearchResults("book", limit = 1)
        results.publish(listOf(firstBook))
        val copying = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val next = object : AbstractList<SearchBook>() {
            override val size = 2
            override fun get(index: Int): SearchBook {
                copying.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                return if (index == 0) secondBook else firstBook
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val publishing = executor.submit { results.publish(next) }
            check(copying.await(5, TimeUnit.SECONDS))
            val partial = results.await(25).data
            resume.countDown()
            publishing.get(5, TimeUnit.SECONDS)
            results.finish()

            assertEquals(
                mapOf(
                    "key" to "book",
                    "total" to 1,
                    "returned" to 1,
                    "timedOut" to true,
                    "books" to listOf(firstBook),
                ),
                partial,
            )
            assertEquals(
                mapOf(
                    "key" to "book",
                    "total" to 2,
                    "returned" to 1,
                    "timedOut" to false,
                    "books" to listOf(secondBook),
                ),
                results.await(1_000).data,
            )
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancellationOnlyReportsAnErrorWithoutPartialResults() = runBlocking {
        val reason = IllegalStateException("搜索失败")
        val empty = HttpSearchResults("book", limit = 2)
        empty.finish(reason)
        val failure = empty.await(1_000)
        assertFalse(failure.isSuccess)
        assertEquals(reason.message, failure.errorMsg)

        val partial = HttpSearchResults("book", limit = 2)
        val books = mutableListOf(firstBook, secondBook)
        partial.publish(books)
        books.clear()
        partial.finish(reason)
        val data = partial.await(1_000).data as Map<*, *>
        assertEquals(listOf(firstBook, secondBook), data["books"])
        assertEquals(false, data["timedOut"])
    }
}
