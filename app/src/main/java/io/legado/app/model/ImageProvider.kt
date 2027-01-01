package io.legado.app.model

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Size
import androidx.collection.LruCache
import io.legado.app.R
import io.legado.app.constant.AppLog.putDebug
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.isMobi
import io.legado.app.help.book.isPdf
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.normalizeSvgScale
import io.legado.app.model.localBook.EpubFile
import io.legado.app.model.localBook.MobiFile
import io.legado.app.model.localBook.PdfFile
import io.legado.app.utils.BitmapUtils
import io.legado.app.utils.FileUtils
import io.legado.app.utils.SvgUtils
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

internal fun scaleSvgDimensions(
    width: Int,
    height: Int,
    svgScalePercent: Int,
): Pair<Int, Int> {
    val scale = normalizeSvgScale(svgScalePercent) / 100f
    return Pair(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
    )
}

internal fun svgBitmapCacheKey(filePath: String, width: Int, height: Int?): String {
    val safeWidth = width.coerceAtLeast(1)
    val safeHeight = height?.takeIf { it > 0 } ?: 0
    return "$filePath@${safeWidth}x$safeHeight"
}

internal fun matchingBitmapCacheKeys(keys: Set<String>, filePath: String): List<String> {
    val prefix = "$filePath@"
    return keys.filter { it == filePath || it.startsWith(prefix) }
}

object ImageProvider {

    private val errorBitmap: Bitmap by lazy {
        BitmapFactory.decodeResource(appCtx.resources, R.drawable.image_loading_error)
    }

    /**
     * 缓存bitmap LruCache实现
     * filePath bitmap
     */
    private const val M = 1024 * 1024
    val cacheSize: Int
        get() {
            if (AppConfig.bitmapCacheSize !in 1..1024) {
                AppConfig.bitmapCacheSize = 50
            }
            return AppConfig.bitmapCacheSize * M
        }

    private data class SvgSizeCacheEntry(
        val exists: Boolean,
        val length: Long,
        val lastModified: Long,
        val size: Pair<Int, Int>?,
    ) {
        fun matches(file: File): Boolean =
            exists == file.exists() &&
                length == file.length() &&
                lastModified == file.lastModified()
    }

    private val rawSvgSizeCache = LruCache<String, SvgSizeCacheEntry>(128)

    val bitmapLruCache = BitmapLruCache()

    class BitmapLruCache : LruCache<String, Bitmap>(cacheSize) {

        private var removeCount = 0

        val count get() = putCount() + createCount() - evictionCount() - removeCount

        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.byteCount
        }

        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: Bitmap,
            newValue: Bitmap?
        ) {
            if (!evicted) {
                synchronized(this) {
                    removeCount++
                }
            }
            //错误图片不能释放,占位用,防止一直重复获取图片
            if (oldValue != errorBitmap) {
                oldValue.recycle()
                //putDebug("ImageProvider: trigger bitmap recycle. URI: $filePath")
                //putDebug("ImageProvider : cacheUsage ${size()}bytes / ${maxSize()}bytes")
            }
        }

    }

    fun put(key: String, bitmap: Bitmap) {
        ensureLruCacheSize(bitmap)
        bitmapLruCache.put(key, bitmap)
    }

    fun get(key: String): Bitmap? {
        return bitmapLruCache[key]
    }

    fun remove(key: String): Bitmap? {
        var exact: Bitmap? = null
        matchingBitmapCacheKeys(bitmapLruCache.snapshot().keys, key).forEach { matched ->
            val removed = bitmapLruCache.remove(matched)
            if (matched == key) {
                exact = removed
            }
        }
        synchronized(rawSvgSizeCache) {
            rawSvgSizeCache.remove(key)
        }
        return exact
    }

    @Synchronized
    fun clearImage(book: Book, src: String) {
        val path = BookHelp.getImage(book, src).absolutePath
        BookHelp.delImage(book, src)
        remove(path)
        BitmapUtils.removeImageSizeCache(path)
    }

    @Synchronized
    internal fun replaceResources(book: Book, images: Collection<String>, replace: () -> Unit) {
        replace()
        images.forEach { src ->
            val path = BookHelp.getImage(book, src).absolutePath
            remove(path)
            BitmapUtils.removeImageSizeCache(path)
        }
    }

    private fun getNotRecycled(key: String): Bitmap? {
        val bitmap = bitmapLruCache[key] ?: return null
        if (bitmap.isRecycled) {
            bitmapLruCache.remove(key)
            return null
        }
        return bitmap
    }

    private fun ensureLruCacheSize(bitmap: Bitmap) {
        val lruMaxSize = bitmapLruCache.maxSize()
        val lruSize = bitmapLruCache.size()
        val byteCount = bitmap.byteCount
        val size = if (byteCount > lruMaxSize) {
            min(256 * M, (byteCount * 1.3).toInt())
        } else if (lruSize + byteCount > lruMaxSize && bitmapLruCache.count < 5) {
            min(256 * M, (lruSize + byteCount * 1.3).toInt())
        } else {
            lruMaxSize
        }
        if (size > lruMaxSize) {
            bitmapLruCache.resize(size)
        }
    }

    /**
     *缓存网络图片和epub图片
     */
    suspend fun cacheImage(
        book: Book,
        src: String,
        bookSource: BookSource?
    ): File {
        return withContext(IO) {
            val vFile = BookHelp.getImage(book, src)
            if (!BookHelp.isImageExist(book, src)) {
                val inputStream = when {
                    book.isEpub -> EpubFile.getImage(book, src)
                    book.isPdf -> PdfFile.getImage(book, src)
                    book.isMobi -> MobiFile.getImage(book, src)
                    else -> {
                        BookHelp.saveImage(bookSource, book, src)
                        null
                    }
                }
                inputStream?.use { input ->
                    val newFile = FileUtils.createFileIfNotExist(vFile.absolutePath)
                    FileOutputStream(newFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
            return@withContext vFile
        }
    }

    /**
     *获取图片宽度高度信息
     */
    private fun getRawSvgSize(file: File): Pair<Int, Int>? {
        val path = file.absolutePath
        synchronized(rawSvgSizeCache) {
            rawSvgSizeCache[path]?.takeIf { it.matches(file) }?.let { return it.size }
        }
        val size = SvgUtils.getSize(path)
            ?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { it.width to it.height }
        synchronized(rawSvgSizeCache) {
            rawSvgSizeCache.put(
                path,
                SvgSizeCacheEntry(file.exists(), file.length(), file.lastModified(), size),
            )
        }
        return size
    }

    suspend fun getImageSize(
        book: Book,
        src: String,
        bookSource: BookSource?
    ): Size {
        val file = cacheImage(book, src, bookSource)
        BitmapUtils.getBookImageSize(file.absolutePath, src)?.let { return it }
        val rawSvgSize = getRawSvgSize(file)
        if (rawSvgSize != null) {
            val (scaledWidth, scaledHeight) = scaleSvgDimensions(
                rawSvgSize.first,
                rawSvgSize.second,
                ReadBookConfig.svgScale,
            )
            return Size(scaledWidth, scaledHeight)
        }
        putDebug("ImageProvider: $src Unsupported image type")
        //file.delete() 重复下载
        return Size(errorBitmap.width, errorBitmap.height)
    }

    /**
     *获取bitmap 使用LruCache缓存
     */
    // ponytail: serialize local bitmap decode with invalidation; use per-path locks if contention matters.
    @Synchronized
    fun getImage(
        book: Book,
        src: String,
        width: Int,
        height: Int? = null
    ): Bitmap {
        //src为空白时 可能被净化替换掉了 或者规则失效
        if (book.getUseReplaceRule() && src.isBlank()) {
            book.setUseReplaceRule(false)
            appCtx.toastOnUi(R.string.error_image_url_empty)
        }
        val vFile = BookHelp.getImage(book, src)
        if (!vFile.exists()) return errorBitmap
        val path = vFile.absolutePath
        //epub文件提供图片链接是相对链接，同时阅读多个epub文件，缓存命中错误
        //普通位图仍以缓存文件路径为key；SVG按请求尺寸区分key，避免缩放后命中旧小图缓存
        val isRaster = BitmapUtils.getBookImageSize(path, src) != null
        val exactCacheBitmap = getNotRecycled(path)
        if (isRaster) {
            if (exactCacheBitmap != null) return exactCacheBitmap
            return kotlin.runCatching {
                val bitmap = BitmapUtils.decodeBookBitmap(path, src, width, height)
                    ?: throw NoStackTraceException(appCtx.getString(R.string.error_decode_bitmap))
                put(path, bitmap)
                bitmap
            }.onFailure {
                //错误图片占位,防止重复获取
                put(path, errorBitmap)
            }.getOrDefault(errorBitmap)
        }
        if (exactCacheBitmap != null && exactCacheBitmap === errorBitmap) {
            return exactCacheBitmap
        }
        val safeWidth = width.coerceAtLeast(1)
        val safeHeight = height?.takeIf { it > 0 }
        val svgKey = svgBitmapCacheKey(path, safeWidth, safeHeight)
        getNotRecycled(svgKey)?.let { return it }
        return kotlin.runCatching {
            val bitmap = BitmapUtils.decodeBookBitmap(path, src, safeWidth, safeHeight)
                ?: SvgUtils.createBitmap(path, safeWidth, safeHeight)
                ?: throw NoStackTraceException(appCtx.getString(R.string.error_decode_bitmap))
            put(svgKey, bitmap)
            bitmap
        }.onFailure {
            //错误图片占位,防止重复获取
            put(path, errorBitmap)
        }.getOrDefault(errorBitmap)
    }

    fun clear() {
        bitmapLruCache.evictAll()
        synchronized(rawSvgSizeCache) {
            rawSvgSizeCache.evictAll()
        }
        BitmapUtils.clearImageSizeCache()
    }

}
