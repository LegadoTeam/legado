package io.legado.app.ui.widget.dialog

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class HeifResponseCacheTest {
    private val cache = HeifResponseCache(maxBytes = 4)
    private val png = byteArrayOf(1, 2, 3)
    private val url = "https://example.invalid/a.heic?v=1"

    @Test
    fun simultaneousRequestsShareOneConversionWithoutBlockingOtherKeys() = runBlocking {
        withTimeout(5000) {
            val gate = CompletableDeferred<Unit>()
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                cache.getOrConvert("a", url) { gate.await(); png }
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                cache.getOrConvert("a", url) { error("duplicate conversion") }
            }
            val other = byteArrayOf(4)
            assertSame(other, cache.getOrConvert("b", url) { other })
            assertSame(other, cache.getOrConvert("a", url + "2") { other })
            gate.complete(Unit)
            assertSame(png, first.await())
            assertSame(png, second.await())
            assertSame(png, cache.getOrConvert("a", url) { error("missed cache hit") })
        }
    }

    @Test
    fun cancelledOwnerReleasesWaitersAndFailuresAreRetried() = runBlocking {
        withTimeout(5000) {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                cache.getOrConvert(null, url) { CompletableDeferred<ByteArray>().await() }
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                cache.getOrConvert(null, url) { png }
            }
            first.cancelAndJoin()
            assertNull(second.await())
            assertNull(cache.getOrConvert(null, url) { throw IOException() })
            assertNull(cache.getOrConvert(null, url) { null })
            assertSame(png, cache.getOrConvert(null, url) { png })
        }
    }

    @Test
    fun oversizedImageDoesNotEvictSmallerImagesAndCacheIsByteBounded() = runBlocking {
        val large = ByteArray(5)
        val fresh = byteArrayOf(7, 8, 9)
        assertSame(png, cache.getOrConvert("a", url) { png })
        assertSame(large, cache.getOrConvert("b", url) { large })
        assertSame(png, cache.getOrConvert("a", url) { null })
        assertSame(fresh, cache.getOrConvert("b", url) { fresh })
        assertNull(cache.getOrConvert("a", url) { null })
    }
}
