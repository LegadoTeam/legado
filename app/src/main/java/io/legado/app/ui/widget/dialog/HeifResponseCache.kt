package io.legado.app.ui.widget.dialog

import androidx.collection.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** Owned by a single WebView client. Only immutable PNG data is shared, never response streams. */
internal class HeifResponseCache(private val maxBytes: Int = 8 * 1024 * 1024) {
    private val images = object : LruCache<String, ByteArray>(maxBytes) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    private val pending = mutableMapOf<String, CompletableDeferred<ByteArray?>>()

    suspend fun getOrConvert(
        origin: String?,
        url: String,
        convert: suspend () -> ByteArray?
    ): ByteArray? {
        val key = "${origin.orEmpty()}\u0000$url"
        val result: CompletableDeferred<ByteArray?>
        val owner: Boolean
        synchronized(pending) {
            images[key]?.let { return it }
            val current = pending[key]
            owner = current == null
            result = current ?: CompletableDeferred<ByteArray?>().also { pending[key] = it }
        }
        if (!owner) return result.await()

        var bytes: ByteArray? = null
        try {
            bytes = convert()
            if (bytes != null && bytes.size <= maxBytes) images.put(key, bytes)
            return bytes
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The WebView may still handle the original URL. Allow a later retry.
            return null
        } finally {
            synchronized(pending) { pending.remove(key) }
            result.complete(bytes)
        }
    }
}
