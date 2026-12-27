package io.legado.app.model.similarity

import io.legado.app.constant.AppConst
import io.legado.app.help.CacheManager
import io.legado.app.help.config.AppConfig
import kotlin.math.min

data class SimilarityFilterBenchmark(
    val bookName: String,
    val author: String = "",
    val chapterTitle: String,
    val rawContent: String,
    val minLengthRatio: Float = TextSimilarity.DEFAULT_MIN_LENGTH_RATIO,
    val maxLengthRatio: Float = TextSimilarity.DEFAULT_MAX_LENGTH_RATIO,
    val minSimilarity: Float = TextSimilarity.DEFAULT_MIN_SIMILARITY,
    val timeoutSeconds: Int = SourceSimilarityFilterConfig.DEFAULT_TIMEOUT_SECONDS,
    val concurrency: Int = SourceSimilarityFilterConfig.defaultConcurrency(),
    val perHostLimit: Int = SourceSimilarityFilterConfig.DEFAULT_PER_HOST_LIMIT,
    val incrementalOnly: Boolean = false,
) {
    val searchKeyword: String by lazy { bookName.trim() }
    val normalizedBookName: String by lazy { ChapterTitleMatcher.normalizeBookTitle(bookName) }
    val normalizedAuthor: String by lazy { ChapterTitleMatcher.normalizeAuthor(author) }
    val parsedChapterTitle: ParsedChapterTitle by lazy { ChapterTitleMatcher.parseChapterTitle(chapterTitle) }
    val normalizedChapterTitle: String by lazy { parsedChapterTitle.cleanCoreTitle }
    val normalizedContent: NormalizedContent by lazy { ContentNormalizer.normalize(rawContent, chapterTitle) }
    val benchmarkHash: String by lazy {
        TextSimilarity.computeBenchmarkHash(
            normalizedBookName = normalizedBookName,
            normalizedChapterTitle = parsedChapterTitle.toCacheKey(),
            cleanContent = normalizedContent.cleanText,
            normalizedAuthor = normalizedAuthor,
            searchKeyword = searchKeyword,
        )
    }
}

enum class BenchmarkValidationError {
    EMPTY_BOOK_NAME,
    INVALID_BOOK_NAME,
    EMPTY_CHAPTER_TITLE,
    INVALID_CHAPTER_TITLE,
    CONTENT_TOO_SHORT,
}

fun validateBenchmarkInputs(
    bookName: String,
    chapterTitle: String,
    rawContent: String,
    minCleanContentLength: Int = 20,
    toSimplified: (String) -> String = ContentNormalizer::safeToSimplified,
): BenchmarkValidationError? {
    if (bookName.isBlank()) return BenchmarkValidationError.EMPTY_BOOK_NAME
    if (ChapterTitleMatcher.normalizeBookTitle(bookName, toSimplified).isEmpty()) {
        return BenchmarkValidationError.INVALID_BOOK_NAME
    }
    if (chapterTitle.isBlank()) return BenchmarkValidationError.EMPTY_CHAPTER_TITLE
    val parsedChapter = ChapterTitleMatcher.parseChapterTitle(chapterTitle, toSimplified)
    if (parsedChapter.cleanCoreTitle.isEmpty() && parsedChapter.chapterNumber == null) {
        return BenchmarkValidationError.INVALID_CHAPTER_TITLE
    }
    val cleanLength = ContentNormalizer.normalize(
        rawContent = rawContent,
        chapterTitle = chapterTitle,
        toSimplified = toSimplified,
    ).cleanLength
    if (cleanLength < minCleanContentLength) {
        return BenchmarkValidationError.CONTENT_TOO_SHORT
    }
    return null
}

/**
 * 持久化上次输入的基准模板与过滤参数，同时承接来自阅读页/详情页的大文本预填草稿（避免 Intent 过载）。
 */
object SourceSimilarityFilterConfig {

    const val DEFAULT_TIMEOUT_SECONDS = 30
    const val DEFAULT_PER_HOST_LIMIT = 2
    const val MAX_CONTENT_CHARS = 50_000

    private const val KEY_BOOK_NAME = "similarityFilter_bookName"
    private const val KEY_AUTHOR = "similarityFilter_author"
    private const val KEY_CHAPTER_TITLE = "similarityFilter_chapterTitle"
    private const val KEY_RAW_CONTENT = "similarityFilter_rawContent"
    private const val KEY_MIN_LENGTH_RATIO = "similarityFilter_minLengthRatio"
    private const val KEY_MAX_LENGTH_RATIO = "similarityFilter_maxLengthRatio"
    private const val KEY_MIN_SIMILARITY = "similarityFilter_minSimilarity"
    private const val KEY_TIMEOUT_SECONDS = "similarityFilter_timeoutSeconds"
    private const val KEY_CONCURRENCY = "similarityFilter_concurrency"
    private const val KEY_PER_HOST_LIMIT = "similarityFilter_perHostLimit"
    private const val KEY_INCREMENTAL_ONLY = "similarityFilter_incrementalOnly"

    fun defaultConcurrency(): Int = min(AppConfig.threadCount.coerceAtLeast(1), AppConst.MAX_THREAD)

    var bookName: String
        get() = CacheManager.get(KEY_BOOK_NAME).orEmpty()
        set(value) { CacheManager.put(KEY_BOOK_NAME, value) }

    var author: String
        get() = CacheManager.get(KEY_AUTHOR).orEmpty()
        set(value) { CacheManager.put(KEY_AUTHOR, value) }

    var chapterTitle: String
        get() = CacheManager.get(KEY_CHAPTER_TITLE).orEmpty()
        set(value) { CacheManager.put(KEY_CHAPTER_TITLE, value) }

    var rawContent: String
        get() = runCatching {
            CacheManager.get(KEY_RAW_CONTENT).orEmpty()
        }.getOrElse {
            runCatching { CacheManager.delete(KEY_RAW_CONTENT) }
            ""
        }.let { text ->
            if (text.length > MAX_CONTENT_CHARS) text.substring(0, MAX_CONTENT_CHARS) else text
        }
        set(value) {
            val bounded = if (value.length > MAX_CONTENT_CHARS) {
                value.substring(0, MAX_CONTENT_CHARS)
            } else {
                value
            }
            CacheManager.put(KEY_RAW_CONTENT, bounded)
        }

    var minLengthRatio: Float
        get() = CacheManager.getFloat(KEY_MIN_LENGTH_RATIO) ?: TextSimilarity.DEFAULT_MIN_LENGTH_RATIO
        set(value) { CacheManager.put(KEY_MIN_LENGTH_RATIO, value) }

    var maxLengthRatio: Float
        get() = CacheManager.getFloat(KEY_MAX_LENGTH_RATIO) ?: TextSimilarity.DEFAULT_MAX_LENGTH_RATIO
        set(value) { CacheManager.put(KEY_MAX_LENGTH_RATIO, value) }

    var minSimilarity: Float
        get() = CacheManager.getFloat(KEY_MIN_SIMILARITY) ?: TextSimilarity.DEFAULT_MIN_SIMILARITY
        set(value) { CacheManager.put(KEY_MIN_SIMILARITY, value) }

    var timeoutSeconds: Int
        get() = CacheManager.getInt(KEY_TIMEOUT_SECONDS) ?: DEFAULT_TIMEOUT_SECONDS
        set(value) { CacheManager.put(KEY_TIMEOUT_SECONDS, value.coerceIn(5, 180)) }

    var concurrency: Int
        get() = CacheManager.getInt(KEY_CONCURRENCY) ?: defaultConcurrency()
        set(value) { CacheManager.put(KEY_CONCURRENCY, value.coerceIn(1, 32)) }

    var perHostLimit: Int
        get() = CacheManager.getInt(KEY_PER_HOST_LIMIT) ?: DEFAULT_PER_HOST_LIMIT
        set(value) { CacheManager.put(KEY_PER_HOST_LIMIT, value.coerceIn(1, 8)) }

    var incrementalOnly: Boolean
        get() = CacheManager.get(KEY_INCREMENTAL_ONLY)?.toBooleanStrictOrNull() ?: false
        set(value) { CacheManager.put(KEY_INCREMENTAL_ONLY, value.toString()) }

    fun savePrefillDraft(bookName: String, author: String, chapterTitle: String, rawContent: String) {
        this.bookName = bookName.trim()
        this.author = author.trim()
        this.chapterTitle = chapterTitle.trim()
        this.rawContent = rawContent
    }

    fun saveFromBenchmark(benchmark: SimilarityFilterBenchmark) {
        bookName = benchmark.bookName
        author = benchmark.author
        chapterTitle = benchmark.chapterTitle
        rawContent = benchmark.rawContent
        minLengthRatio = benchmark.minLengthRatio
        maxLengthRatio = benchmark.maxLengthRatio
        minSimilarity = benchmark.minSimilarity
        timeoutSeconds = benchmark.timeoutSeconds
        concurrency = benchmark.concurrency
        perHostLimit = benchmark.perHostLimit
        incrementalOnly = benchmark.incrementalOnly
    }

    fun loadDraft(): SimilarityFilterBenchmark {
        return SimilarityFilterBenchmark(
            bookName = bookName,
            author = author,
            chapterTitle = chapterTitle,
            rawContent = rawContent,
            minLengthRatio = minLengthRatio,
            maxLengthRatio = maxLengthRatio,
            minSimilarity = minSimilarity,
            timeoutSeconds = timeoutSeconds,
            concurrency = concurrency,
            perHostLimit = perHostLimit,
            incrementalOnly = incrementalOnly,
        )
    }
}
