package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import com.bumptech.glide.request.RequestOptions
import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.score.Score
import io.legado.app.help.glide.ImageLoader
import io.legado.app.help.glide.OkHttpModelLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 封面种子色提取：与 MD3 ImageSeedColorExtractor 一致——128 框等比解码（不裁方）→ ≤64px 双边等比缩 →
 * QuantizerCelebi(64) + Score，fallback #4285F4。
 */
object QualitySeed {
    suspend fun extract(context: Context, path: String?, sourceOrigin: String? = null): Int =
        withContext(Dispatchers.IO) {
            runCatching {
                val options = RequestOptions().apply {
                    sourceOrigin?.let { set(OkHttpModelLoader.sourceOriginOption, it) }
                }
                val drawable = ImageLoader.load(context, path).apply(options)
                    .submit()
                    .get(8, TimeUnit.SECONDS)
                    ?: return@runCatching QualityScheme.FALLBACK_SEED
                val bitmap = drawable.toBitmap()
                var scaled128: Bitmap? = null
                var scaled64: Bitmap? = null
                try {
                    scaled128 = scaleProportional(bitmap, 128)
                    scaled64 = scaleProportional(scaled128, 64)
                    val pixels = IntArray(scaled64.width * scaled64.height)
                    scaled64.getPixels(pixels, 0, scaled64.width, 0, 0, scaled64.width, scaled64.height)
                    val quantized = QuantizerCelebi.quantize(pixels, 64)
                    Score.score(quantized, 1, QualityScheme.FALLBACK_SEED, true).first()
                } finally {
                    scaled64?.let { if (it !== scaled128) it.recycle() }
                    scaled128?.let { if (it !== bitmap) it.recycle() }
                    bitmap.recycle()
                }
            }.getOrElse { QualityScheme.FALLBACK_SEED }
        }

    /** 双边等比缩放到 ≤ maxSize 框，保持宽高比、不裁方（对齐 MD3 minOf(max/w, max/h)）。 */
    private fun scaleProportional(source: Bitmap, maxSize: Int): Bitmap {
        val scale = minOf(1f, maxSize.toFloat() / source.width, maxSize.toFloat() / source.height)
        if (scale >= 1f) return source
        return Bitmap.createScaledBitmap(
            source,
            (source.width * scale).toInt().coerceAtLeast(1),
            (source.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }
}
