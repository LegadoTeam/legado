package io.legado.app.ui.book.audio.quality

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import com.bumptech.glide.Glide
import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.score.Score
import io.legado.app.model.BookCover
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 封面种子色提取：与背景底图走同一条 BookCover.load 链路（含 sourceOrigin、
 * useDefaultCover 与默认/自建封面），128px → ≤64px → QuantizerCelebi(64) + Score，
 * 与 MD3 ImageSeedColorExtractor 一致（fallback #4285F4）。
 */
object QualitySeed {
    suspend fun extract(context: Context, path: String?, sourceOrigin: String? = null): Int =
        withContext(Dispatchers.IO) {
            runCatching {
                val target = BookCover.load(context, path, sourceOrigin = sourceOrigin).submit()
                try {
                    val drawable = target.get(8, TimeUnit.SECONDS)
                    // toBitmap 在尺寸/配置完全匹配时可能直接返回 Glide 持有的共享 Bitmap，
                    // 不能回收它；先复制出取色独占的副本，只回收这份副本和缩放结果。
                    val shared = drawable.toBitmap(128, 128, Bitmap.Config.ARGB_8888)
                    val bitmap = shared.copy(Bitmap.Config.ARGB_8888, false)
                        ?: return@runCatching QualityScheme.FALLBACK_SEED
                    var scaled: Bitmap? = null
                    try {
                        val scaledBitmap = scaleDown(bitmap, 64)
                        scaled = scaledBitmap
                        val pixels = IntArray(scaledBitmap.width * scaledBitmap.height)
                        scaledBitmap.getPixels(pixels, 0, scaledBitmap.width, 0, 0, scaledBitmap.width, scaledBitmap.height)
                        val quantized = QuantizerCelebi.quantize(pixels, 64)
                        Score.score(quantized, 1, QualityScheme.FALLBACK_SEED, true).first()
                    } finally {
                        scaled?.let { if (it !== bitmap) it.recycle() }
                        bitmap.recycle()
                    }
                } finally {
                    Glide.with(context).clear(target)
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
