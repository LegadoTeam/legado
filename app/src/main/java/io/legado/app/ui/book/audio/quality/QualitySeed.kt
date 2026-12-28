package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Bitmap
import com.bumptech.glide.Glide
import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.score.Score
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** 封面种子色提取：128px 解码 → ≤64px 缩放 → QuantizerCelebi(64) + Score（fallback #4285F4，与 MD3 一致）。 */
object QualitySeed {
    suspend fun extract(context: Context, path: String?): Int = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) return@withContext QualityScheme.FALLBACK_SEED
        runCatching {
            val bitmap = Glide.with(context.applicationContext)
                .asBitmap()
                .load(path)
                .override(128, 128)
                .submit()
                .get(8, TimeUnit.SECONDS)
            try {
                val scaled = scaleDown(bitmap, 64)
                val pixels = IntArray(scaled.width * scaled.height)
                scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
                val quantized = QuantizerCelebi.quantize(pixels, 64)
                Score.score(quantized, 1, QualityScheme.FALLBACK_SEED, true).first()
            } finally {
                bitmap.recycle()
            }
        }.getOrElse { QualityScheme.FALLBACK_SEED }
    }

    private fun scaleDown(source: Bitmap, maxSize: Int): Bitmap {
        val maxSide = maxOf(source.width, source.height)
        if (maxSide <= maxSize) return source
        val scale = maxSize.toFloat() / maxSide
        return Bitmap.createScaledBitmap(
            source,
            (source.width * scale).toInt().coerceAtLeast(1),
            (source.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }
}
