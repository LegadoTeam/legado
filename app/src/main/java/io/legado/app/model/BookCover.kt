package io.legado.app.model

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.ViewGroup
import android.view.View
import android.os.Looper
import android.os.Handler
import androidx.annotation.Keep
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Transformation
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.RequestOptions
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.request.target.Target.SIZE_ORIGINAL
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.help.CacheManager
import io.legado.app.help.DefaultData
import io.legado.app.help.config.AppConfig
import io.legado.app.help.glide.BlurTransformation
import io.legado.app.help.glide.ImageLoader
import io.legado.app.help.glide.OkHttpModelLoader
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.ui.widget.image.CoverImageView
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.BitmapUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import kotlinx.coroutines.currentCoroutineContext
import splitties.init.appCtx
import java.io.File
import androidx.core.graphics.drawable.toDrawable

data class CoverFontSizes(
    val titleLarge: Int,
    val titleSmall: Int,
    val authorLarge: Int,
    val authorSmall: Int,
)

@Keep
@Suppress("ConstPropertyName")
object BookCover {

    private const val coverRuleConfigKey = "legadoCoverRuleConfig"
    const val configFileName = "coverRule.json"
    const val fontBackupFileName = "coverFont.ttf"

    var drawBookName = true
        private set
    var drawBookAuthor = true
        private set
    var drawBookNameHorizontal = false
        private set
    var adaptiveTitleSize = true
        private set
    var keepPunctuation = false
        private set
    @Volatile
    var fontSizes: CoverFontSizes? = null
        private set
    var fontTypeface: Typeface? = null
        private set
    var fontCacheKey: String = ""
        private set
    lateinit var defaultDrawable: Drawable
        private set


    init {
        upDefaultCover()
    }

    @SuppressLint("UseCompatLoadingForDrawables")
    fun upDefaultCover() {
        var path: String?
        val isNightTheme = AppConfig.isNightTheme
        if (isNightTheme) {
            drawBookName = appCtx.getPrefBoolean(PreferKey.coverShowNameN, true)
            drawBookAuthor = appCtx.getPrefBoolean(PreferKey.coverShowAuthorN, true)
            path = appCtx.getPrefString(PreferKey.defaultCoverDark)
        } else {
            drawBookName = appCtx.getPrefBoolean(PreferKey.coverShowName, true)
            drawBookAuthor = appCtx.getPrefBoolean(PreferKey.coverShowAuthor, true)
            path = appCtx.getPrefString(PreferKey.defaultCover)
        }
        drawBookNameHorizontal = appCtx.getPrefBoolean(PreferKey.coverHorizontal, false)
        adaptiveTitleSize = appCtx.getPrefBoolean(PreferKey.coverTitleAdaptive, true)
        keepPunctuation = appCtx.getPrefBoolean(PreferKey.coverKeepPunctuation, false)
        val fontFile = appCtx.getPrefString(PreferKey.coverFont)?.takeIf { it.isNotBlank() }?.let(::File)
        val fontKey = fontFile?.let { "${it.path}:${it.length()}:${it.lastModified()}" }.orEmpty()
        if (fontCacheKey != fontKey) {
            fontTypeface = fontFile?.let { runCatching { Typeface.createFromFile(it) }.getOrNull() }
            fontCacheKey = fontKey
        }
        fontSizes = if (appCtx.getPrefBoolean(PreferKey.coverCustomFontSize, false)) {
            CoverFontSizes(
                appCtx.getPrefInt(PreferKey.coverTitleLargeSize, 100).coerceIn(50, 200),
                appCtx.getPrefInt(PreferKey.coverTitleSmallSize, 100).coerceIn(50, 200),
                appCtx.getPrefInt(PreferKey.coverAuthorLargeSize, 100).coerceIn(50, 200),
                appCtx.getPrefInt(PreferKey.coverAuthorSmallSize, 100).coerceIn(50, 200),
            )
        } else null
        defaultDrawable = runCatching {
            BitmapUtils.decodeBitmap(path!!, 600, 900)!!.toDrawable(appCtx.resources)
        }.getOrDefault(appCtx.resources.getDrawable(R.drawable.image_cover_default, null))
    }

    /**
     * 没有封面时用「详情页那张封面」的快照：离屏渲染 [CoverImageView]（默认封面 + 书名 + 作者，
     * 与详情页同一套字体、断行和主题色），输出的就是一张普通图片，
     * 长宽和铺满圆的逻辑完全交给封面控件，与有封面的书一样。
     * 名字层由 CoverImageView 内部协程异步绘制，所以先返回首帧，稍后再回调带字的完整版。
     */
    fun buildDetailSnapshot(
        context: Context,
        book: Book,
        size: Int,
        onReady: ((Bitmap) -> Unit)? = null,
    ): Bitmap? {
        if (size <= 0) return null
        val first = renderDetailSnapshot(context, book, size) ?: return null
        val callback = onReady ?: return first
        val handler = Handler(Looper.getMainLooper())
        // 名字层要等内部协程生成（有 160ms 节流），重渲染两次把带字的版本换上去
        for (delay in longArrayOf(240L, 560L)) {
            handler.postDelayed({
                renderDetailSnapshot(context, book, size)?.let(callback)
            }, delay)
        }
        return first
    }

    /** 离屏渲染详情页那张 3:4 封面，当成一张普通封面图返回。 */
    private fun renderDetailSnapshot(context: Context, book: Book, size: Int): Bitmap? {
        if (size <= 0) return null
        // 用 applicationContext 加载，离屏 View 不依赖 Activity 生命周期
        val safeContext = context.applicationContext ?: context
        return runCatching {
            val height = size * 4 / 3
            val view = CoverImageView(safeContext).apply {
                layoutParams = ViewGroup.LayoutParams(size, height)
                load(book)
                setImageDrawable(defaultDrawable)
            }
            view.measure(
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, size, height)
            val full = Bitmap.createBitmap(size, height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(full))
            // 输出 3:4 的图片，和普通封面一样交给 CircleImageView 自己 CENTER_CROP 铺满圆
            full
        }.getOrNull()
    }

    /**
     * 加载封面
     */
    fun load(
        context: Context,
        path: String?,
        loadOnlyWifi: Boolean = false,
        sourceOrigin: String? = null,
        onLoadFinish: (() -> Unit)? = null,
    ): RequestBuilder<Drawable> {
        if (AppConfig.useDefaultCover) {
            return ImageLoader.load(context, defaultDrawable)
                .centerCrop()
        }
        var options = RequestOptions().set(OkHttpModelLoader.loadOnlyWifiOption, loadOnlyWifi)
        if (sourceOrigin != null) {
            options = options.set(OkHttpModelLoader.sourceOriginOption, sourceOrigin)
        }
        var builder = ImageLoader.load(context, path)
            .apply(options)
        if (onLoadFinish != null) {
            builder = builder.addListener(object : RequestListener<Drawable> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Drawable?>,
                    isFirstResource: Boolean,
                ): Boolean {
                    onLoadFinish.invoke()
                    return false
                }

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable?>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean,
                ): Boolean {
                    onLoadFinish.invoke()
                    return false
                }
            })
        }
        return builder.placeholder(defaultDrawable)
            .error(defaultDrawable)
            .centerCrop()
    }

    /**
     * 加载漫画图片
     */
    fun loadManga(
        context: Context,
        path: String?,
        loadOnlyWifi: Boolean = false,
        sourceOrigin: String? = null,
        transformation: Transformation<Bitmap>? = null,
    ): RequestBuilder<Drawable> {
        var options = RequestOptions().set(OkHttpModelLoader.loadOnlyWifiOption, loadOnlyWifi)
            .set(OkHttpModelLoader.mangaOption, true)
        if (sourceOrigin != null) {
            options = options.set(OkHttpModelLoader.sourceOriginOption, sourceOrigin)
        }
        return ImageLoader.load(context, path)
            .apply(options)
            .override(context.resources.displayMetrics.widthPixels, SIZE_ORIGINAL)
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .skipMemoryCache(true).let {
                if (transformation != null) {
                    it.transform(transformation)
                } else {
                    it
                }
            }
    }

    fun preloadManga(
        context: Context,
        path: String?,
        loadOnlyWifi: Boolean = false,
        sourceOrigin: String? = null,
    ): RequestBuilder<File> {
        var options = RequestOptions().set(OkHttpModelLoader.loadOnlyWifiOption, loadOnlyWifi)
            .set(OkHttpModelLoader.mangaOption, true)
        if (sourceOrigin != null) {
            options = options.set(OkHttpModelLoader.sourceOriginOption, sourceOrigin)
        }
        return ImageLoader.loadFile(context, path).apply(options)
    }

    /**
     * 加载模糊封面
     */
    fun loadBlur(
        context: Context,
        path: String?,
        loadOnlyWifi: Boolean = false,
        sourceOrigin: String? = null,
    ): RequestBuilder<Drawable> {
        val loadBlur = ImageLoader.load(context, defaultDrawable)
            .transform(BlurTransformation(25), CenterCrop())
        if (AppConfig.useDefaultCover) {
            return loadBlur
        }
        var options = RequestOptions().set(OkHttpModelLoader.loadOnlyWifiOption, loadOnlyWifi)
        if (sourceOrigin != null) {
            options = options.set(OkHttpModelLoader.sourceOriginOption, sourceOrigin)
        }
        return ImageLoader.load(context, path)
            .apply(options)
            .transform(BlurTransformation(25), CenterCrop())
            .transition(DrawableTransitionOptions.withCrossFade(1500))
            .thumbnail(loadBlur)
    }

    fun getCoverRule(): CoverRule {
        return getConfig() ?: DefaultData.coverRule
    }

    fun getConfig(): CoverRule? {
        return GSON.fromJsonObject<CoverRule>(CacheManager.get(coverRuleConfigKey))
            .getOrNull()
    }

    suspend fun searchCover(book: Book): String? {
        val config = getCoverRule()
        if (!config.enable || config.searchUrl.isBlank() || config.coverRule.isBlank()) {
            return null
        }
        val analyzeUrl = AnalyzeUrl(
            config.searchUrl,
            book.name,
            source = config,
            coroutineContext = currentCoroutineContext(),
            hasLoginHeader = false
        )
        val res = analyzeUrl.getStrResponseAwait()
        val analyzeRule = AnalyzeRule(book, config)
        analyzeRule.setCoroutineContext(currentCoroutineContext())
        analyzeRule.setContent(res.body)
        analyzeRule.setRedirectUrl(res.url)
        return analyzeRule.getString(config.coverRule, isUrl = true)
    }

    fun saveCoverRule(config: CoverRule) {
        val json = GSON.toJson(config)
        saveCoverRule(json)
    }

    fun saveCoverRule(json: String) {
        CacheManager.put(coverRuleConfigKey, json)
    }

    fun delCoverRule() {
        CacheManager.delete(coverRuleConfigKey)
    }

    @Keep
    data class CoverRule(
        var enable: Boolean = true,
        var searchUrl: String,
        var coverRule: String,
        override var concurrentRate: String? = null,
        override var loginUrl: String? = null,
        override var loginUi: String? = null,
        override var header: String? = null,
        override var jsLib: String? = null,
        override var enabledCookieJar: Boolean? = false,
    ) : BaseSource {

        override fun getTag(): String {
            return "CoverRule"
        }

        override fun getKey(): String {
            return searchUrl
        }
    }

}
