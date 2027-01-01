package io.legado.app.model

import android.util.Log
import io.legado.app.BuildConfig
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.PageAnim.scrollPageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookHighlight
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.HighlightRule
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.ReadRecord
import io.legado.app.data.entities.updateSnapshot
import io.legado.app.data.entities.saveWithCover
import io.legado.app.help.AppWebDav
import io.legado.app.help.EnhancedProgressSync
import io.legado.app.help.HighlightAnchor
import io.legado.app.help.HighlightMatcher
import io.legado.app.help.HighlightRuleMatcher
import io.legado.app.help.HighlightStyle
import io.legado.app.help.HighlightTextBuilder
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentSaveToken
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isPdf
import io.legado.app.model.localBook.PdfFile
import io.legado.app.ui.book.read.page.findPdfPagePosition
import io.legado.app.help.book.isSameNameAuthor
import io.legado.app.help.book.readSimulating
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.book.update
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.globalExecutor
import io.legado.app.help.source.SourceVerificationHelp
import io.legado.app.model.localBook.TextFile
import io.legado.app.model.webBook.WebBook
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.CacheBookService
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.entities.column.ImageColumn
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.ui.book.read.page.provider.HighlightSpacing
import io.legado.app.ui.book.read.page.provider.LayoutProgressListener
import io.legado.app.utils.GSON
import io.legado.app.utils.postEvent
import io.legado.app.utils.putPrefString
import io.legado.app.utils.replace
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

internal fun resolveHighlightChapterPosition(
    rawPosition: Int,
    sourceTitleLength: Int,
    currentTitleLength: Int
): Int {
    val currentLength = currentTitleLength.coerceAtLeast(0)
    val sourceLength = sourceTitleLength.takeIf { it >= 0 } ?: currentLength
    return (rawPosition - sourceLength).coerceAtLeast(0) + currentLength
}

// ponytail: fixed 64-character anchor; use contextual matching if sources rewrite larger spans.
private const val REFRESH_POSITION_ANCHOR_LENGTH = 64

internal fun resolveLayoutBodyPosition(source: String, position: Int, target: String): Int? {
    if (source == target) return position.coerceIn(0, target.length)
    val sourceParagraphs = source.split('\n')
    val targetParagraphs = target.split('\n')
    // Indentation contributes to chapterPosition. Match the entire body before using
    // paragraph order, so repeated sentences stay in their original paragraph.
    if (sourceParagraphs.size != targetParagraphs.size || sourceParagraphs.indices.any {
            sourceParagraphs[it].trimStart() != targetParagraphs[it].trimStart()
        }) return null
    var sourceStart = 0
    var targetStart = 0
    for (index in sourceParagraphs.indices) {
        val old = sourceParagraphs[index]
        val new = targetParagraphs[index]
        if (position <= sourceStart + old.length) {
            val oldIndent = old.length - old.trimStart().length
            val newIndent = new.length - new.trimStart().length
            val offset = (position - sourceStart - oldIndent).coerceAtLeast(0)
            return targetStart + (newIndent + offset).coerceAtMost(new.length)
        }
        sourceStart += old.length + 1
        targetStart += new.length + 1
    }
    return target.length
}

internal fun resolveReplacePreviewPosition(
    sourceText: String,
    sourceTitleLength: Int,
    sourcePosition: Int,
    previewText: String,
    previewTitleLength: Int,
): Int {
    val sourceTitle = sourceTitleLength.coerceAtLeast(0)
    val previewTitle = previewTitleLength.coerceAtLeast(0)
    val sourceBody = sourceText.drop(sourceTitle)
    val previewBody = previewText.drop(previewTitle)
    val sourceBodyPosition = (sourcePosition - sourceTitle).coerceIn(0, sourceBody.length)
    val anchor = sourceBody.drop(sourceBodyPosition).take(REFRESH_POSITION_ANCHOR_LENGTH)
    val previewBodyPosition = (if (anchor.isEmpty()) {
        sourceBodyPosition.coerceAtMost(previewBody.length)
    } else {
        HighlightAnchor.jumpPos(previewBody, sourceBodyPosition, anchor)
    }).coerceIn(0, previewBody.length)
    return previewTitle + previewBodyPosition
}

internal fun findNextReplaceRulePosition(
    text: String,
    rule: ReplaceRule,
    startPosition: Int,
): Int? {
    if (rule.pattern.isEmpty()) return null
    val regex = if (rule.isRegex) rule.regex else Regex(Regex.escape(rule.pattern))
    var marker = "\u0000LEGADO_REPLACE_LOCATION\u0000"
    while (text.contains(marker)) marker += "\u0000"

    fun findFrom(start: Int): Int? {
        val replaced = text.substring(start).replace(
            rule.name,
            regex,
            marker,
            rule.getValidTimeoutMillisecond(),
            includeContentInTimeoutMessage = false,
        )
        return replaced.indexOf(marker).takeIf { it >= 0 }?.plus(start)
    }

    val start = startPosition.coerceIn(0, text.length)
    return findFrom(start) ?: if (start > 0) findFrom(0) else null
}


@Suppress("MemberVisibilityCanBePrivate")
object ReadBook : CoroutineScope by MainScope() {
    /** Nonzero while the paragraph reader is resumed; scopes delayed speech events to that view. */
    @Volatile var paragraphReaderVisibleSession = 0L

    data class ReplacePreview(
        val sourceChapter: TextChapter,
        val previewChapter: TextChapter,
        val sourcePosition: Int,
        val sourceProgressPosition: Int,
        val chapterPosition: Int,
        val bookUrl: String,
        val chapterIndex: Int,
    )

    private data class ManualReplaceRules(
        val title: List<ReplaceRule>,
        val content: List<ReplaceRule>,
    ) {
        val enabled get() = title.isNotEmpty() || content.isNotEmpty()
    }

    // Book info and source changes can also replace the reader outside resetData/upData.
    @Volatile var book: Book? = null
        set(value) = synchronized(positionLock) { field = value }
    @Volatile var callBack: CallBack? = null
    var highlights: List<BookHighlight> = emptyList()
        private set
    @Volatile
    private var highlightsVersion = 0L
    var highlightRules: List<HighlightRule> = emptyList()
        private set
    private var highlightRulesVersion = 0L
    private var highlightRulesBookUrl: String? = null
    var inBookshelf = false
    var chapterSize = 0
    var simulatedChapterSize = 0
    var durChapterIndex = 0
    var durChapterPos = 0
    var isLocalBook = true
    var chapterChanged = false
    var prevTextChapter: TextChapter? = null
    var curTextChapter: TextChapter? = null
    var nextTextChapter: TextChapter? = null
    @Volatile var bookSource: BookSource? = null
    var msg: String? = null
    @Volatile private var readerSession = Any()
    @Volatile private var pendingSpeechChapter: Int? = null
    private val loadingChapters = hashMapOf<Int, ChapterRequest>()

    // The same book (even the same instance) may reopen before an old lookup finishes.
    internal class ChapterRequest(val book: Book, val source: BookSource?, private val session: Any) {
        val bookUrl = book.bookUrl
        private val origin = book.origin
        private val sourceUrl = source?.bookSourceUrl

        // Reimporting the same source replaces its instance without reloading the chapter.
        fun isCurrent() = ReadBook.readerSession === session && ReadBook.book === book &&
            book.bookUrl == bookUrl && book.origin == origin &&
            source?.bookSourceUrl == sourceUrl && ReadBook.bookSource?.bookSourceUrl == sourceUrl
    }

    @Synchronized
    private fun chapterRequest() = book?.let { ChapterRequest(it, bookSource, readerSession) }

    private val readRecordLock = Any()
    // Keep reader callbacks independent of database work under readRecordLock.
    private val positionLock = Any()
    private var readRecord = ReadRecord()
    private val chapterLoadingJobs = ConcurrentHashMap<Int, Coroutine<*>>()
    private val prevChapterLoadingLock = Mutex()
    private val curChapterLoadingLock = Mutex()
    private val nextChapterLoadingLock = Mutex()
    private var pendingHighlightJump: PendingHighlightJump? = null
    private var pendingHighlightAnchor: PendingHighlightAnchor? = null
    private data class PendingPdfJump(
        val bookUrl: String,
        val chapterIndex: Int,
        val pageIndex: Int,
        val onResolved: ((Int, Int) -> Unit)?,
    )
    private var pendingPdfJump: PendingPdfJump? = null
    var readStartTime: Long = System.currentTimeMillis()

    /* 跳转进度前进度记录 */
    var lastBookProgress: BookProgress? = null

    /* web端阅读进度记录 */
    var webBookProgress: BookProgress? = null

    @Volatile var preDownloadTask: Job? = null
    val downloadedChapters = hashSetOf<Int>()
    val downloadFailChapters = hashMapOf<Int, Int>()
    var contentProcessor: ContentProcessor? = null
    val downloadScope = CoroutineScope(SupervisorJob() + IO)
    val preDownloadSemaphore = Semaphore(2)
    val executor = globalExecutor

    fun resetData(book: Book) {
        val positionAnchor = pendingHighlightAnchor
        releaseAndCancel()
        clearTextChapter()
        synchronized(readRecordLock) {
            synchronized(positionLock) {
                durChapterIndex = book.durChapterIndex
                durChapterPos = book.durChapterPos
                bookSource = null
                ReadBook.book = book
            }
            resetReadRecord(book)
        }
        loadHighlights(book)
        loadHighlightRules(book)
        chapterSize = appDb.bookChapterDao.getChapterCount(book.bookUrl)
        simulatedChapterSize = if (book.readSimulating()) {
            book.simulatedTotalChapterNum()
        } else {
            chapterSize
        }
        contentProcessor = ContentProcessor.get(book)
        isLocalBook = book.isLocal
        upWebBook(book)
        pendingHighlightAnchor = positionAnchor?.takeIf {
            it.waitForLayout &&
                it.bookUrl == book.bookUrl &&
                it.chapterIndex == book.durChapterIndex &&
                it.rawPosition == book.durChapterPos
        }
        callBack?.upContent()
        callBack?.upMenuView()
        callBack?.upPageAnim()
        lastBookProgress = null
        webBookProgress = null
        TextFile.clear()
    }

    private fun manualReplaceRules(book: Book): ManualReplaceRules? {
        if (!AppConfig.manualReplaceRule) return null
        val ids = book.config.manualReplaceRuleIds
        val rules = if (ids.isEmpty()) {
            emptyList()
        } else {
            appDb.replaceRuleDao.findByIds(*ids.toLongArray())
        }
        return ManualReplaceRules(
            title = rules.filter { it.scopeTitle },
            content = rules.filter { it.scopeContent },
        )
    }

    internal fun processChapterContent(book: Book, chapter: BookChapter, content: String) =
        ContentProcessor.get(book).let { processor ->
            val manualRules = manualReplaceRules(book)
            val title = chapter.getDisplayTitle(
                manualRules?.title ?: processor.getTitleReplaceRules(),
                manualRules?.enabled ?: book.getUseReplaceRule(),
                replaceBook = book.toReplaceBook(),
            )
            title to processor.getContent(
                book, chapter, content, includeTitle = false,
                replaceEnabledOverride = manualRules?.enabled,
                titleReplaceRulesOverride = manualRules?.title,
                contentReplaceRulesOverride = manualRules?.content,
            )
        }

    fun loadHighlights(book: Book) {
        invalidateHighlightSpacing()
        highlights = appDb.bookHighlightDao.getByBook(book.bookUrl)
        highlightsVersion++
    }

    fun loadHighlightRules(book: Book) {
        invalidateHighlightRuleMatches()
        highlightRules = appDb.highlightRuleDao.findEnabledByBook(book.name, book.origin)
        highlightRulesBookUrl = book.bookUrl
        highlightRulesVersion++
    }

    fun upHighlightRules() {
        book?.let { loadHighlightRules(it) }
        callBack?.upContent(resetPageOffset = false)
    }

    fun ruleMatchesOfChapter(textChapter: TextChapter): List<HighlightRuleMatcher.RuleMatch> {
        val currentBook = book ?: return emptyList()
        if (highlightRules.isEmpty() || !textChapter.isCompleted) return emptyList()
        if (!textChapter.isForBook(currentBook) || !isActiveTextChapter(textChapter)) {
            return emptyList()
        }
        val version = highlightRulesVersion
        val bookUrl = currentBook.bookUrl
        if (textChapter.highlightRuleMatchesVersion == version &&
            textChapter.highlightRuleMatchesBookUrl == bookUrl
        ) {
            return textChapter.highlightRuleMatches ?: emptyList()
        }
        if (textChapter.highlightRuleMatchesJob?.isActive == true) return emptyList()
        val rules = highlightRules.map {
            HighlightRuleMatcher.Rule(
                it.id,
                it.pattern,
                it.isRegex,
                it.styleObj(),
                it.timeoutMillisecond,
                applyToTitle = it.applyToTitle,
                applyToBody = it.applyToBody
            )
        }
        val chapterBookUrl = textChapter.chapter.bookUrl
        val chapterIndex = textChapter.chapter.index
        lateinit var job: Job
        job = launch(Default, start = CoroutineStart.LAZY) {
            val matchResult = HighlightRuleMatcher.matchDetailed(
                chapterText(textChapter),
                rules,
                shouldContinue = { job.isActive },
                titleLength = textChapter.layoutTitleLength
            )
            withContext(Main) {
                if (highlightRulesVersion != version ||
                    highlightRulesBookUrl != bookUrl ||
                    book?.bookUrl != bookUrl ||
                    textChapter.chapter.bookUrl != chapterBookUrl ||
                    textChapter.chapter.index != chapterIndex ||
                    !textChapter.isCompleted ||
                    !isActiveTextChapter(textChapter) ||
                    textChapter.highlightRuleMatchesJob !== job
                ) return@withContext
                textChapter.highlightRuleMatches = if (matchResult.completed) {
                    matchResult.matches
                } else {
                    emptyList()
                }
                textChapter.highlightRuleMatchesVersion = version
                textChapter.highlightRuleMatchesBookUrl = bookUrl
                callBack?.upContent(resetPageOffset = false)
            }
        }
        textChapter.highlightRuleMatchesJob = job
        job.invokeOnCompletion {
            if (textChapter.highlightRuleMatchesJob === job) {
                textChapter.highlightRuleMatchesJob = null
            }
        }
        job.start()
        return emptyList()
    }

    private fun chapterText(textChapter: TextChapter): String {
        textChapter.highlightText?.let { return it }
        val cacheResult = textChapter.isCompleted
        val text = HighlightTextBuilder.build(
            textChapter.pages.flatMap { page ->
                page.lines.map { line ->
                    HighlightTextBuilder.LineInput(line.text, line.isParagraphEnd)
                }
            }
        )
        if (cacheResult) textChapter.highlightText = text
        return text
    }

    private fun isActiveTextChapter(textChapter: TextChapter): Boolean {
        return prevTextChapter === textChapter ||
            curTextChapter === textChapter ||
            nextTextChapter === textChapter
    }

    private fun observeHighlightRuleLayout(textChapter: TextChapter) {
        textChapter.setProgressListener(object : LayoutProgressListener {
            override fun onLayoutCompleted() {
                launch { ruleMatchesOfChapter(textChapter) }
            }
        })
        if (textChapter.isCompleted) ruleMatchesOfChapter(textChapter)
    }

    private fun invalidateHighlightRuleMatches() {
        invalidateHighlightSpacing()
        prevTextChapter?.invalidateHighlightRuleMatches()
        curTextChapter?.invalidateHighlightRuleMatches()
        nextTextChapter?.invalidateHighlightRuleMatches()
    }

    private fun invalidateHighlightSpacing() {
        listOfNotNull(prevTextChapter, curTextChapter, nextTextChapter).forEach {
            it.highlightSpacingJob?.cancel()
            it.highlightSpacingJob = null
            it.highlightSpacingRequest = null
        }
    }

    fun highlightRangesOfChapter(chapter: TextChapter): List<HighlightMatcher.Range> {
        val rules = ruleMatchesOfChapter(chapter).map {
            HighlightMatcher.Range(it.start, it.end, it.style, it.applyToTitle, it.applyToBody)
        }
        val titleLength = chapter.layoutTitleLength
        val manual = if (titleLength >= 0) {
            anchoredHighlightsOfChapter(chapter, titleLength).map { (highlight, anchor) ->
                HighlightMatcher.Range(anchor.start + titleLength, anchor.end + titleLength,
                    highlight.styleObj())
            }
        } else emptyList()
        return rules + manual
    }

    private fun highlightLayoutState() = listOf(
        ReadBookConfig.config.copy(), ReadBookConfig.useZhLayout,
        ReadBookConfig.textFullJustify, ReadBookConfig.hangingPunctuation,
        ReadBookConfig.punctuationCompress, AppConfig.adaptSpecialStyle,
        book?.getPageAnim(), book?.getImageStyle(),
        listOf(ChapterProvider.titlePaint, ChapterProvider.titleNumberPaint,
            ChapterProvider.contentPaint).map {
            listOf(it, it.textSize, it.textScaleX, it.textSkewX, it.letterSpacing,
                it.typeface, it.color, it.flags, it.fontFeatureSettings)
        },
        ChapterProvider.viewWidth, ChapterProvider.viewHeight, ChapterProvider.doublePage,
        ChapterProvider.visibleWidth, ChapterProvider.visibleHeight,
        ChapterProvider.paddingLeft, ChapterProvider.paddingTop, ChapterProvider.paddingRight,
        ChapterProvider.paddingBottom,
        ChapterProvider.lineSpacingExtra, ChapterProvider.titleLineSpacingExtra,
        ChapterProvider.paragraphSpacing, ChapterProvider.titleTopSpacing,
        ChapterProvider.titleBottomSpacing, ChapterProvider.indentCharWidth,
    )

    /** Whether styles can be applied to the currently visible, coherent layout. */
    fun upHighlightSpacing(chapter: TextChapter, ranges: List<HighlightMatcher.Range>): Boolean {
        val currentBook = book ?: return true
        if (!chapter.isCompleted || chapter.isTransient || !chapter.isForBook(currentBook) ||
            !isActiveTextChapter(chapter)
        ) return true
        if (chapter.highlightSpacingJob?.isActive == true ||
            (chapter.highlightRuleMatchesJob?.isActive == true &&
                chapter.highlightRuleMatchesVersion != highlightRulesVersion)
        ) return false
        if (chapter.highlightSpacing.isEmpty && ranges.none {
                it.style.changesTextMetrics || it.style.resolvedHorizontalPadding != null ||
                    it.style.fill != 0 && it.style.resolvedFillShape == HighlightStyle.FillShape.PILL
            }) return true
        // Always measure from the original advances; measuring the replacement compounds padding.
        val base = chapter.highlightSpacingBase ?: chapter
        // Completed lines receive review columns on Main. Snapshot their advances here.
        val spacing = HighlightSpacing.resolve(base, ranges)
        if (spacing == chapter.highlightSpacing) return true
        val manualVersion = highlightsVersion
        val ruleVersion = highlightRulesVersion
        val bookUrl = currentBook.bookUrl
        val chapterUrl = chapter.chapter.url
        val chapterIndex = chapter.chapter.index
        val contentToken = BookHelp.contentSaveToken(currentBook, chapter.chapter)
        val layoutState = highlightLayoutState()
        lateinit var job: Job
        fun isCurrent() = book === currentBook && book?.bookUrl == bookUrl &&
            chapter.chapter.url == chapterUrl && chapter.chapter.index == chapterIndex &&
            isActiveTextChapter(chapter) && chapter.highlightSpacingJob === job &&
            highlightsVersion == manualVersion && highlightRulesVersion == ruleVersion &&
            BookHelp.isContentSaveCurrent(contentToken)
        job = launch(start = CoroutineStart.LAZY) {
            var retry = false
            try {
                if (!isCurrent() || layoutState != highlightLayoutState()) return@launch
                chapter.highlightSpacingRequest = spacing
                val replacement = if (spacing.isEmpty) base else coroutineScope {
                    val result = base.layoutWithHighlightSpacing(this, spacing)
                        ?: return@coroutineScope null
                    for (page in result.layoutChannel) {
                        ensureActive()
                        if (!isCurrent()) throw CancellationException("Highlight layout was superseded")
                    }
                    result
                } ?: return@launch
                val sameText = withContext(Default) { chapterText(base) == chapterText(replacement) }
                if (!isCurrent()) return@launch
                if (layoutState != highlightLayoutState()) {
                    retry = true
                    return@launch
                }
                check(sameText && base.layoutTitleLength == replacement.layoutTitleLength) {
                    "Highlight spacing changed canonical chapter text"
                }
                if (!replacement.isCompleted) return@launch
                // Review counts can arrive while layout runs without changing highlight versions.
                if (HighlightSpacing.resolve(base, ranges) != spacing) {
                    retry = true
                    return@launch
                }
                replacement.highlightRuleMatches = chapter.highlightRuleMatches
                replacement.highlightRuleMatchesVersion = chapter.highlightRuleMatchesVersion
                replacement.highlightRuleMatchesBookUrl = chapter.highlightRuleMatchesBookUrl
                replacement.manualHighlightAnchors = chapter.manualHighlightAnchors
                replacement.manualHighlightAnchorsVersion = chapter.manualHighlightAnchorsVersion
                replacement.manualHighlightAnchorsTitleLength = chapter.manualHighlightAnchorsTitleLength
                // Publish a complete chapter on Main. Keep the latest durChapterPos, including
                // any user navigation that happened while the replacement was being laid out.
                if (prevTextChapter === chapter) prevTextChapter = replacement
                if (curTextChapter === chapter) curTextChapter = replacement
                if (nextTextChapter === chapter) nextTextChapter = replacement
                callBack?.upContent(chapterIndex - durChapterIndex, resetPageOffset = false)
                publishTextChapterReady(currentBook, replacement, contentToken)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.put("Highlight spacing layout failed", error)
            } finally {
                if (chapter.highlightSpacingJob === job) {
                    chapter.highlightSpacingJob = null
                    chapter.highlightSpacingRequest = null
                    if (retry) upHighlightSpacing(chapter, highlightRangesOfChapter(chapter))
                }
            }
        }
        chapter.highlightSpacingJob = job
        job.start()
        return false
    }

    fun highlightsOfChapter(
        chapter: TextChapter,
        layoutTitleLength: Int? = null
    ): List<BookHighlight> {
        val currentBook = book ?: return emptyList()
        val bookChapter = chapter.chapter
        val legacyBound = highlights.filter {
            it.bindLegacyChapter(currentBook, bookChapter, chapter.title)
        }
        if (legacyBound.isNotEmpty()) {
            val legacyTimes = legacyBound.map { it.time }
            executor.execute {
                appDb.bookHighlightDao.bindChapterUrl(legacyTimes, bookChapter.url)
            }
        }
        val chapterHighlights = highlights
            .filter { it.isForChapter(currentBook, bookChapter) }
            .sortedWith(compareBy(BookHighlight::chapterPos, BookHighlight::time))
        val titleLength = layoutTitleLength ?: return chapterHighlights
        val pinned = chapterHighlights.filter { it.pinLayoutTitleLength(titleLength) }
        if (pinned.isNotEmpty()) {
            executor.execute {
                appDb.bookHighlightDao.pinLayoutTitleLength(
                    currentBook.bookUrl,
                    bookChapter.url,
                    titleLength
                )
            }
        }
        return chapterHighlights
    }

    fun anchoredHighlightsOfChapter(
        chapter: TextChapter,
        layoutTitleLength: Int
    ): List<Pair<BookHighlight, HighlightAnchor.Anchor>> {
        val version = highlightsVersion
        if (chapter.isCompleted &&
            chapter.manualHighlightAnchorsVersion == version &&
            chapter.manualHighlightAnchorsTitleLength == layoutTitleLength
        ) {
            return chapter.manualHighlightAnchors.orEmpty()
        }
        val chapterHighlights = highlightsOfChapter(chapter, layoutTitleLength)
        if (!chapter.isCompleted) {
            return chapterHighlights.map { highlight ->
                highlight to HighlightAnchor.Anchor(
                    highlight.bodyStart(layoutTitleLength),
                    highlight.bodyEnd(layoutTitleLength)
                )
            }
        }
        val anchors = if (chapterHighlights.isEmpty()) {
            emptyList()
        } else {
            val bodyText = chapterText(chapter).drop(layoutTitleLength)
            chapterHighlights.mapNotNull { highlight ->
                HighlightAnchor.reanchor(
                    bodyText,
                    highlight.bodyStart(layoutTitleLength),
                    highlight.bodyEnd(layoutTitleLength),
                    highlight.bookText
                )?.let { highlight to it }
            }
        }
        if (highlightsVersion == version) {
            chapter.manualHighlightAnchors = anchors
            chapter.manualHighlightAnchorsTitleLength = layoutTitleLength
            chapter.manualHighlightAnchorsVersion = version
        }
        return anchors
    }

    fun addHighlight(highlight: BookHighlight) {
        appDb.bookHighlightDao.insert(highlight)
        if (!highlight.isForBook(book)) return
        highlights = (highlights.filterNot { it.time == highlight.time } + highlight)
            .sortedWith(
                compareBy(BookHighlight::chapterIndex, BookHighlight::chapterPos, BookHighlight::time)
            )
        highlightsVersion++
        invalidateHighlightSpacing()
        callBack?.upContent(resetPageOffset = false)
    }

    fun updateHighlightStyle(highlight: BookHighlight, style: HighlightStyle) {
        highlight.applyStyle(style)
        val chapter = listOfNotNull(prevTextChapter, curTextChapter, nextTextChapter)
            .firstOrNull { highlight.isForChapter(book, it.chapter) }
        val anchors = chapter?.takeIf { it.layoutTitleLength >= 0 }?.let {
            anchoredHighlightsOfChapter(it, it.layoutTitleLength)
        }.orEmpty()
        val anchor = anchors.firstOrNull { it.first.time == highlight.time }?.second
        // Older versions could stack records on the same range; keep their notes and identities.
        val matching = if (anchor == null) listOf(highlight) else {
            anchors.filter { it.second == anchor }.map { it.first }
        }
        matching.forEach { it.applyStyle(style) }
        updateHighlight(*matching.toTypedArray())
    }

    fun updateHighlight(vararg updatedHighlights: BookHighlight) {
        appDb.bookHighlightDao.update(*updatedHighlights)
        val updated = updatedHighlights.filter { it.isForBook(book) }.associateBy { it.time }
        if (updated.isEmpty()) return
        highlights = highlights.map { updated[it.time] ?: it }
        highlightsVersion++
        invalidateHighlightSpacing()
        callBack?.upContent(resetPageOffset = false)
    }

    fun removeHighlight(highlight: BookHighlight) {
        appDb.bookHighlightDao.delete(highlight)
        if (!highlight.isForBook(book)) return
        highlights = highlights.filter { it.time != highlight.time }
        highlightsVersion++
        invalidateHighlightSpacing()
        callBack?.upContent(resetPageOffset = false)
    }

    fun saveLastHighlightStyle(style: HighlightStyle) {
        appCtx.putPrefString(PreferKey.highlightLastStyle, GSON.toJson(style.normalized()))
    }

    fun upData(book: Book) {
        releaseAndCancel()
        synchronized(readRecordLock) {
            if (readRecord.bookName != book.name || readRecord.author != book.author) {
                upReadTime()
                resetReadRecord(book)
            }
            ReadBook.book = book
        }
        loadHighlights(book)
        loadHighlightRules(book)
        chapterSize = appDb.bookChapterDao.getChapterCount(book.bookUrl)
        simulatedChapterSize = if (book.readSimulating()) {
            book.simulatedTotalChapterNum()
        } else {
            chapterSize
        }
        if (durChapterIndex != book.durChapterIndex ||
            (chapterChanged && durChapterPos != book.durChapterPos)
        ) {
            durChapterIndex = book.durChapterIndex
            durChapterPos = book.durChapterPos
            clearTextChapter()
        }
        if (curTextChapter?.isCompleted == false) {
            curTextChapter = null
        }
        if (nextTextChapter?.isCompleted == false) {
            nextTextChapter = null
        }
        if (prevTextChapter?.isCompleted == false) {
            prevTextChapter = null
        }
        upWebBook(book)
        callBack?.upMenuView()
    }

    fun upWebBook(book: Book) {
        if (book.isLocal) {
            bookSource = null
            if (book.getImageStyle().isNullOrBlank() && (book.isImage || book.isPdf)) {
                book.setImageStyle(Book.imgStyleFull)
            }
        } else {
            appDb.bookSourceDao.getBookSource(book.origin)?.let {
                bookSource = it
                if (book.getImageStyle().isNullOrBlank()) {
                    var imageStyle = it.getContentRule().imageStyle
                    if (imageStyle.isNullOrBlank() && (book.isImage || book.isPdf)) {
                        imageStyle = Book.imgStyleFull
                    }
                    book.setImageStyle(imageStyle)
                    if (imageStyle.equals(Book.imgStyleSingle, true)) {
                        book.setPageAnim(0)
                    }
                }
            } ?: let {
                bookSource = null
            }
        }
    }

    fun upReadBookConfig(book: Book) {
        val oldIndex = ReadBookConfig.styleSelect
        ReadBookConfig.isComic = book.isImage
        if (oldIndex != ReadBookConfig.styleSelect) {
            postEvent(EventBus.UP_CONFIG, arrayListOf(1, 2, 5))
            if (AppConfig.readBarStyleFollowPage) {
                postEvent(EventBus.UPDATE_READ_ACTION_BAR, true)
            }
        }
    }

    private val enhancedSync = EnhancedProgressSync.shared

    private fun awaitingPdfPosition() = pendingPdfJump?.let {
        it.bookUrl == book?.bookUrl && it.chapterIndex == durChapterIndex
    } == true

    private fun awaitingAnchorPosition() = pendingHighlightAnchor?.let {
        it.onResolved != null && it.bookUrl == book?.bookUrl && it.chapterIndex == durChapterIndex
    } == true

    private fun awaitingJumpPosition() =
        awaitingPdfPosition() || hasPendingHighlightJump() || awaitingAnchorPosition()

    internal fun setParagraphPosition(
        chapter: TextChapter,
        anchor: Book.ParagraphAnchor,
        movedAt: Long? = null
    ): Boolean = synchronized(positionLock) {
        val current = book ?: return false
        if (curTextChapter !== chapter || !chapter.isForBook(current) ||
            chapter.chapter.index != durChapterIndex || chapter.chapter.url != anchor.chapterUrl
        ) return false
        enhancedSync.resolvePosition(current, durChapterIndex, durChapterPos, anchor.chapterPosition)
        durChapterPos = anchor.chapterPosition
        current.config.paragraphAnchor = anchor
        if (movedAt != null) enhancedSync.moved(current, durChapterIndex, durChapterPos, movedAt)
        true
    }

    fun markProgressChanged(time: Long = System.currentTimeMillis()) =
        enhancedSync.moved(book, durChapterIndex, durChapterPos, time)

    fun setProgress(progress: BookProgress) {
        applyProgress(progress, null)
    }

    private fun applyProgress(progress: BookProgress, target: ProgressTarget?): Boolean {
        val changed = synchronized(positionLock) {
            if (target != null && !target.isCurrent()) return false
            if (progress.durChapterIndex >= chapterSize ||
                (durChapterIndex == progress.durChapterIndex && durChapterPos == progress.durChapterPos)
            ) return@synchronized false
            durChapterIndex = progress.durChapterIndex
            durChapterPos = progress.durChapterPos
            enhancedSync.accepted(book)
            saveRead()
            true
        }
        if (target != null && !target.isCurrent()) return false
        if (BaseReadAloudService.isRun) {
            ReadAloud.detachReadAloudFollow()
        }
        if (changed) {
            clearTextChapter()
            callBack?.upContent()
            loadContent(resetPageOffset = true)
        }
        return true
    }

    //暂时保存跳转前进度
    fun saveCurrentBookProgress() {
        if (lastBookProgress != null) return //避免进度条连续跳转不能覆盖最初的进度记录
        lastBookProgress = book?.let { BookProgress(it) }
    }

    //恢复跳转前进度
    fun restoreLastBookProgress() {
        lastBookProgress?.let {
            val moved = durChapterIndex != it.durChapterIndex || durChapterPos != it.durChapterPos
            setProgress(it)
            if (moved && durChapterIndex == it.durChapterIndex && durChapterPos == it.durChapterPos) {
                markProgressChanged()
            }
            lastBookProgress = null
        }
    }

    fun clearTextChapter() {
        clearExpiredChapterLoadingJob(true)
        clearPendingJumps()
        invalidateHighlightRuleMatches()
        prevTextChapter = null
        curTextChapter = null
        nextTextChapter = null
    }

    private fun clearPendingJumps() {
        pendingHighlightJump = null
        pendingHighlightAnchor = null
        pendingPdfJump = null
    }

    fun preserveCurrentPositionForRefresh() {
        pendingHighlightAnchor = currentPositionAnchor()
        if (BuildConfig.DEBUG) Log.d("ReadPosition",
            "anchor position=$durChapterPos pending=${pendingHighlightAnchor?.rawPosition} " +
                "chapter=${System.identityHashCode(curTextChapter)}")
    }

    fun resourceImageSources(indexes: IntRange): Set<String> =
        listOfNotNull(prevTextChapter, curTextChapter, nextTextChapter)
            .filter { it.chapter.index in indexes }
            .flatMap { chapter -> chapter.pages.flatMap { it.lines }.flatMap { it.columns } }
            .filterIsInstance<ImageColumn>().map { it.src }.toSet()

    @Synchronized
    fun clearResourceChapters(indexes: IntRange) {
        if (durChapterIndex in indexes && curTextChapter != null) preserveCurrentPositionForRefresh()
        preDownloadTask?.cancel()
        listOfNotNull(prevTextChapter, curTextChapter, nextTextChapter)
            .filter { it.chapter.index in indexes }.forEach {
                it.cancelLayout()
                it.invalidateHighlightRuleMatches()
            }
        indexes.forEach { index ->
            chapterLoadingJobs.remove(index)?.cancel()
            loadingChapters.remove(index)
            downloadedChapters.remove(index)
            downloadFailChapters.remove(index)
        }
        if (prevTextChapter?.chapter?.index?.let { it in indexes } == true) prevTextChapter = null
        if (curTextChapter?.chapter?.index?.let { it in indexes } == true) curTextChapter = null
        if (nextTextChapter?.chapter?.index?.let { it in indexes } == true) nextTextChapter = null
    }

    fun clearSearchResult() {
        curTextChapter?.clearSearchResult()
        prevTextChapter?.clearSearchResult()
        nextTextChapter?.clearSearchResult()
    }

    /** Background speech saves the spoken paragraph without moving the visible reader. */
    fun syncAloudProgress() {
        if (!AppConfig.syncBookProgressPlus) return uploadProgress()
        if (awaitingJumpPosition()) return
        val current = book ?: return
        if (!AppConfig.paragraphReadMode || paragraphReaderVisibleSession != 0L) {
            syncProgress()
            return
        }
        executor.execute {
            if (book !== current || paragraphReaderVisibleSession != 0L) return@execute
            val chapter = current.durChapterIndex
            val position = current.durChapterPos
            enhancedSync.sync(current, chapter, position, null, null, null) {
                book === current && paragraphReaderVisibleSession == 0L &&
                    current.durChapterIndex == chapter && current.durChapterPos == position
            }
        }
    }

    fun uploadProgress(toast: Boolean = false, successAction: (() -> Unit)? = null) {
        book?.let {
            launch(IO) {
                AppWebDav.uploadBookProgress(it, toast) {
                    successAction?.invoke()
                }
                ensureActive()
                it.update()
            }
        }
    }

    /** A WebDAV response and any later confirmation belong to the reader that requested it. */
    class ProgressTarget internal constructor(private val book: Book) {
        private val url = book.bookUrl
        private val reader = ReadBook.callBack

        internal fun isCurrent() = ReadBook.book === book && book.bookUrl == url && ReadBook.callBack === reader

        internal fun applyIfCurrent(progress: BookProgress) = ReadBook.applyProgress(progress, this)
    }

    /**
     * 同步阅读进度
     * 增强模式只推送实际阅读移动，普通手动同步保留原来的进度比较。
     */
    fun syncProgress(
        newProgressAction: ((ProgressTarget, BookProgress) -> Unit)? = null,
        uploadSuccessAction: (() -> Unit)? = null,
        syncSuccessAction: (() -> Unit)? = null
    ) {
        if (!AppConfig.syncBookProgress) return
        val book = book ?: return
        val target = ProgressTarget(book)
        if (AppConfig.syncBookProgressPlus) {
            if (awaitingJumpPosition()) return
            val chapter = durChapterIndex
            val position = durChapterPos
            val notify = newProgressAction?.let { action ->
                { progress: BookProgress -> action(target, progress) }
            }
            enhancedSync.sync(book, chapter, position, notify, uploadSuccessAction, syncSuccessAction) {
                this.book === book && durChapterIndex == chapter && durChapterPos == position &&
                    (newProgressAction == null || target.isCurrent())
            }
            return
        }
        Coroutine.async {
            AppWebDav.getBookProgress(book)
        }.onError {
            AppLog.put("拉取阅读进度失败", it)
        }.onSuccess { progress ->
            if (!target.isCurrent()) return@onSuccess
            if (progress == null || progress.durChapterIndex < book.durChapterIndex ||
                (progress.durChapterIndex == book.durChapterIndex
                        && progress.durChapterPos < book.durChapterPos)
            ) {
                // 服务器没有进度或者进度比服务器快，上传现有进度
                Coroutine.async {
                    if (!target.isCurrent()) return@async
                    AppWebDav.uploadBookProgress(BookProgress(book), uploadSuccessAction)
                    book.update()
                }
            } else if (progress.durChapterIndex > book.durChapterIndex ||
                progress.durChapterPos > book.durChapterPos
            ) {
                // 进度比服务器慢，执行传入动作
                newProgressAction?.invoke(target, progress)
            } else {
                syncSuccessAction?.invoke()
            }
        }
    }

    private fun resetReadRecord(book: Book) {
        readRecord = appDb.readRecordDao.getRecord(AppConst.androidId, book.name, book.author)
            ?: ReadRecord(deviceId = AppConst.androidId, bookName = book.name, author = book.author)
    }

    fun upReadTime() {
        if (!AppConfig.enableReadRecord) {
            return
        }
        val (record, currentBook, elapsed) = synchronized(readRecordLock) {
            val currentBook = book?.copy() ?: return
            // Book details may fill in an author on the existing Book instance.
            if (readRecord.bookName != currentBook.name || readRecord.author != currentBook.author) {
                resetReadRecord(currentBook)
            }
            val now = System.currentTimeMillis()
            val elapsed = (now - readStartTime).coerceAtLeast(0)
            readRecord.readTime += elapsed
            readStartTime = now
            readRecord.lastRead = now
            readRecord.updateSnapshot(currentBook, durChapterIndex, durChapterPos)
            Triple(readRecord.copy(), currentBook, elapsed)
        }
        executor.execute {
            record.saveWithCover(currentBook, elapsed)
        }
    }

    fun upMsg(msg: String?) {
        if (ReadBook.msg != msg) {
            ReadBook.msg = msg
            callBack?.upContent()
        }
    }

    private fun prepareReadAloudPageNavigation(syncReadAloudFollow: Boolean): Boolean {
        val restartReadAloud = ReadAloudManualPagePolicy.shouldRestartFromVisiblePage(
            isReadAloudRunning = BaseReadAloudService.isRun,
            speechDrivenNavigation = syncReadAloudFollow,
            followManualPageTurns = AppConfig.readAloudFollowManualPage,
            followingReadAloudPosition = BaseReadAloudService.isFollowingOrPendingFollow
        )
        if (BaseReadAloudService.isRun && !syncReadAloudFollow && !restartReadAloud) {
            ReadAloud.detachReadAloudFollow()
        }
        return restartReadAloud
    }

    fun moveToNextPage(syncReadAloudFollow: Boolean = false): Boolean {
        if (BaseReadAloudService.isRun && !syncReadAloudFollow) {
            ReadAloud.detachReadAloudFollow()
        }
        if (syncReadAloudFollow && !BaseReadAloudService.shouldSyncSpeechNavigation()) {
            return false
        }
        var hasNextPage = false
        curTextChapter?.let {
            val nextPagePos = it.getNextPageLength(durChapterPos)
            if (nextPagePos >= 0) {
                hasNextPage = true
                it.getPage(durPageIndex)?.removePageAloudSpan()
                durChapterPos = nextPagePos
                markProgressChanged()
                callBack?.cancelSelect()
                callBack?.upContent()
                saveRead(true)
            }
        }
        return hasNextPage
    }

    fun moveToPrevPage(syncReadAloudFollow: Boolean = false): Boolean {
        if (BaseReadAloudService.isRun && !syncReadAloudFollow) {
            ReadAloud.detachReadAloudFollow()
        }
        if (syncReadAloudFollow && !BaseReadAloudService.shouldSyncSpeechNavigation()) {
            return false
        }
        var hasPrevPage = false
        curTextChapter?.let {
            val prevPagePos = it.getPrevPageLength(durChapterPos)
            if (prevPagePos >= 0) {
                hasPrevPage = true
                durChapterPos = prevPagePos
                markProgressChanged()
                callBack?.upContent()
                saveRead(true)
            }
        }
        return hasPrevPage
    }

    fun moveToNextChapter(
        upContent: Boolean,
        upContentInPlace: Boolean = true,
        syncReadAloudFollow: Boolean = false
    ): Boolean {
        if (syncReadAloudFollow && !BaseReadAloudService.shouldSyncSpeechNavigation()) {
            return false
        }
        if (durChapterIndex < simulatedChapterSize - 1) {
            val restartReadAloud = prepareReadAloudPageNavigation(syncReadAloudFollow)
            durChapterPos = 0
            durChapterIndex++
            clearPendingJumps()
            markProgressChanged()
            clearExpiredChapterLoadingJob()
            prevTextChapter?.invalidateHighlightRuleMatches()
            prevTextChapter = curTextChapter
            curTextChapter = nextTextChapter
            nextTextChapter = null
            if (curTextChapter == null) {
                AppLog.putDebug("moveToNextChapter-章节未加载,开始加载")
                if (upContentInPlace) callBack?.upContent()
                loadContent(durChapterIndex, upContent, resetPageOffset = false)
            } else if (upContent && upContentInPlace) {
                AppLog.putDebug("moveToNextChapter-章节已加载,刷新视图")
                callBack?.upContent()
            }
            loadContent(durChapterIndex.plus(1), upContent, false)
            saveRead()
            callBack?.upMenuView()
            AppLog.putDebug("moveToNextChapter-curPageChanged()")
            curPageChanged(
                syncReadAloudFollow = syncReadAloudFollow,
                restartReadAloudFromVisiblePage = restartReadAloud
            )
            return true
        } else {
            AppLog.putDebug("跳转下一章失败,没有下一章")
            return false
        }
    }

    suspend fun moveToNextChapterAwait(
        upContent: Boolean,
        upContentInPlace: Boolean = true,
        syncReadAloudFollow: Boolean = false
    ): Boolean {
        val session = readerSession
        if (BaseReadAloudService.isRun && !syncReadAloudFollow) {
            ReadAloud.detachReadAloudFollow()
        }
        if (syncReadAloudFollow && !BaseReadAloudService.shouldSyncSpeechNavigation()) {
            return false
        }
        if (durChapterIndex < simulatedChapterSize - 1) {
            durChapterPos = 0
            durChapterIndex++
            clearPendingJumps()
            markProgressChanged()
            clearExpiredChapterLoadingJob()
            prevTextChapter?.invalidateHighlightRuleMatches()
            prevTextChapter = curTextChapter
            curTextChapter = nextTextChapter
            nextTextChapter = null
            if (curTextChapter == null) {
                AppLog.putDebug("moveToNextChapter-章节未加载,开始加载")
                if (upContentInPlace) callBack?.upContentAwait()
                if (session !== readerSession) return false
                loadContentAwait(durChapterIndex, upContent, resetPageOffset = false)
            } else if (upContent && upContentInPlace) {
                AppLog.putDebug("moveToNextChapter-章节已加载,刷新视图")
                callBack?.upContentAwait()
            }
            if (session !== readerSession) return false
            loadContent(durChapterIndex.plus(1), upContent, false)
            saveRead()
            callBack?.upMenuView()
            AppLog.putDebug("moveToNextChapter-curPageChanged()")
            curPageChanged(syncReadAloudFollow = syncReadAloudFollow)
            return true
        } else {
            AppLog.putDebug("跳转下一章失败,没有下一章")
            return false
        }
    }

    fun moveToPrevChapter(
        upContent: Boolean,
        toLast: Boolean = true,
        upContentInPlace: Boolean = true,
        syncReadAloudFollow: Boolean = false
    ): Boolean {
        if (syncReadAloudFollow && !BaseReadAloudService.shouldSyncSpeechNavigation()) {
            return false
        }
        if (durChapterIndex > 0) {
            val restartReadAloud = prepareReadAloudPageNavigation(syncReadAloudFollow)
            durChapterPos = if (toLast) prevTextChapter?.lastReadLength ?: Int.MAX_VALUE else 0
            durChapterIndex--
            clearPendingJumps()
            markProgressChanged()
            clearExpiredChapterLoadingJob()
            nextTextChapter?.invalidateHighlightRuleMatches()
            nextTextChapter = curTextChapter
            curTextChapter = prevTextChapter
            prevTextChapter = null
            if (curTextChapter == null) {
                if (upContentInPlace) callBack?.upContent()
                loadContent(durChapterIndex, upContent, resetPageOffset = false)
            } else if (upContent && upContentInPlace) {
                callBack?.upContent()
            }
            loadContent(durChapterIndex.minus(1), upContent, false)
            saveRead()
            callBack?.upMenuView()
            curPageChanged(
                syncReadAloudFollow = syncReadAloudFollow,
                restartReadAloudFromVisiblePage = restartReadAloud
            )
            return true
        } else {
            return false
        }
    }

    fun skipToPage(index: Int, success: (() -> Unit)? = null) {
        if (BaseReadAloudService.isRun) {
            ReadAloud.detachReadAloudFollow()
        }
        val previous = durChapterPos
        durChapterPos = curTextChapter?.getReadLength(index) ?: index
        if (previous != durChapterPos) markProgressChanged()
        callBack?.upContent {
            success?.invoke()
        }
        curPageChanged()
        saveRead(true)
    }

    fun setPageIndex(index: Int, syncReadAloudFollow: Boolean = false) {
        if (syncReadAloudFollow && !BaseReadAloudService.shouldSyncSpeechNavigation()) {
            return
        }
        val restartReadAloud = prepareReadAloudPageNavigation(syncReadAloudFollow)
        recycleRecorders(durPageIndex, index)
        val previous = durChapterPos
        durChapterPos = curTextChapter?.getReadLength(index) ?: index
        if (previous != durChapterPos) markProgressChanged()
        saveRead(true)
        curPageChanged(
            pageChanged = true,
            syncReadAloudFollow = syncReadAloudFollow,
            restartReadAloudFromVisiblePage = restartReadAloud
        )
    }

    fun recycleRecorders(beforeIndex: Int, afterIndex: Int) {
        if (!AppConfig.optimizeRender) {
            return
        }
        executor.execute {
            val textChapter = curTextChapter ?: return@execute
            if (afterIndex > beforeIndex) {
                textChapter.getPage(afterIndex - 2)?.recycleRecorders()
            }
            if (afterIndex < beforeIndex) {
                textChapter.getPage(afterIndex + 3)?.recycleRecorders()
            }
        }
    }

    fun openChapter(
        index: Int,
        durChapterPos: Int = 0,
        upContent: Boolean = true,
        highlightLayoutTitleLength: Int? = null,
        highlightAnchorText: String? = null,
        pdfPageIndex: Int? = null,
        navigation: Boolean = true,
        success: (() -> Unit)? = null
    ) {
        if (BaseReadAloudService.isRun) {
            ReadAloud.detachReadAloudFollow()
        }
        if (index < chapterSize) {
            clearTextChapter()
            if (upContent) callBack?.upContent()
            val oldChapter = durChapterIndex
            val oldPosition = ReadBook.durChapterPos
            val pdfPage = pdfPageIndex?.takeIf {
                it >= 0 && it / PdfFile.PAGE_SIZE == index && book?.isPdf == true
            }
            val anchor = highlightAnchorText?.takeIf(String::isNotEmpty)
            val delayed = pdfPage != null || highlightLayoutTitleLength != null || anchor != null
            val onResolved = if (navigation && delayed) {
                book?.let { enhancedSync.deferredMove(it) }?.let { moved ->
                    { chapter: Int, position: Int ->
                        if (chapter != oldChapter || position != oldPosition) moved(chapter, position)
                    }
                }
            } else null
            durChapterIndex = index
            ReadBook.durChapterPos = durChapterPos
            if (navigation && !delayed && (index != oldChapter || durChapterPos != oldPosition)) {
                markProgressChanged()
            }
            pendingHighlightJump = highlightLayoutTitleLength?.let { sourceTitleLength ->
                book?.let {
                    PendingHighlightJump(
                        it.bookUrl,
                        index,
                        durChapterPos,
                        sourceTitleLength,
                        onResolved.takeIf { anchor == null }
                    )
                }
            }
            pendingHighlightAnchor = anchor?.let {
                book?.let { currentBook ->
                    PendingHighlightAnchor(
                        currentBook.bookUrl,
                        index,
                        durChapterPos,
                        highlightLayoutTitleLength ?: -1,
                        it,
                        onResolved = onResolved
                    )
                }
            }
            pendingPdfJump = pdfPage?.let { page ->
                book?.let { PendingPdfJump(it.bookUrl, index, page, onResolved) }
            }
            if (pendingHighlightJump == null) {
                saveRead()
            }
            loadContent(resetPageOffset = true) {
                success?.invoke()
            }
        }
    }

    /**
     * 当前页面变化
     */
    private fun curPageChanged(
        pageChanged: Boolean = false,
        syncReadAloudFollow: Boolean = false,
        restartReadAloudFromVisiblePage: Boolean = false,
        updateReadAloud: Boolean = true
    ) {
        pendingSpeechChapter = durChapterIndex.takeIf {
            syncReadAloudFollow && updateReadAloud && curTextChapter?.isCompleted != true &&
                curTextChapter?.contentLoadFailed != true
        }
        callBack?.pageChanged()
        curTextChapter?.let {
            // A prefetched error page can become current while its layout is still running.
            if (updateReadAloud && BaseReadAloudService.isRun && (it.isCompleted || it.contentLoadFailed)) {
                if (!syncReadAloudFollow) {
                    if (!restartReadAloudFromVisiblePage) {
                        ReadAloud.detachReadAloudFollow()
                        return@let
                    }
                }
                if (restartReadAloudFromVisiblePage) {
                    readAloud(!BaseReadAloudService.pause)
                } else {
                    val scrollPageAnim = !AppConfig.paragraphReadMode && pageAnim() == 3
                    if (scrollPageAnim && pageChanged) {
                        ReadAloud.pause(appCtx)
                    } else {
                        readAloud(!BaseReadAloudService.pause)
                    }
                }
            }
        }
        upReadTime()
        preDownload()
    }

    /**
     * 朗读
     */
    fun readAloud(
        play: Boolean = true,
        startPos: Int = 0,
        rewindToSentenceStart: Boolean = false
    ) {
        book ?: return
        val textChapter = curTextChapter ?: return
        if (textChapter.isCompleted || textChapter.contentLoadFailed) {
            if (AppConfig.paragraphReadMode) {
                if (BaseReadAloudService.isRun && !ReadAloud.followReadAloudPosition) return
                ReadAloud.playParagraph(
                    appCtx, durChapterPos, play = play,
                    preservePlaybackState = BaseReadAloudService.isRun,
                )
            } else {
                ReadAloud.play(
                    appCtx,
                    play,
                    startPos = startPos,
                    rewindToSentenceStart = rewindToSentenceStart
                )
            }
        }
    }

    /**
     * 当前页数
     */
    val durPageIndex: Int
        get() {
            return curTextChapter?.getPageIndexByCharIndex(durChapterPos) ?: durChapterPos
        }

    /**
     * 是否排版到了当前阅读位置
     */
    val isLayoutAvailable inline get() = durPageIndex >= 0

    val isScroll inline get() = pageAnim() == scrollPageAnim

    val contentLoadFinish get() = curTextChapter != null || msg != null

    /**
     * chapterOnDur: 0为当前页,1为下一页,-1为上一页
     */
    fun textChapter(chapterOnDur: Int = 0): TextChapter? {
        return when (chapterOnDur) {
            0 -> curTextChapter
            1 -> nextTextChapter
            -1 -> prevTextChapter
            else -> null
        }
    }

    /**
     * 加载当前章节和前后一章内容
     * @param resetPageOffset 滚动阅读是否重置滚动位置
     * @param success 当前章节加载完成回调
     */
    fun loadContent(
        resetPageOffset: Boolean,
        readPositionVersion: Long? = null,
        success: (() -> Unit)? = null,
    ) {
        loadContent(
            durChapterIndex,
            resetPageOffset = resetPageOffset,
            readPositionVersion = readPositionVersion,
            success = { success?.invoke() },
        )
        loadContent(
            durChapterIndex + 1,
            resetPageOffset = resetPageOffset,
            readPositionVersion = readPositionVersion,
        )
        loadContent(
            durChapterIndex - 1,
            resetPageOffset = resetPageOffset,
            readPositionVersion = readPositionVersion,
        )
    }

    fun loadOrUpContent(success: (() -> Unit)? = null) {
        if (curTextChapter == null) {
            loadContent(durChapterIndex) {
                success?.invoke()
            }
        } else {
            callBack?.upContent()
        }
        if (nextTextChapter == null) {
            loadContent(durChapterIndex + 1)
        }
        if (prevTextChapter == null) {
            loadContent(durChapterIndex - 1)
        }
    }

    suspend fun buildReplacePreview(
        sourcePosition: Int,
        locateRule: ReplaceRule? = null,
    ): ReplacePreview? {
        val currentBook = book ?: return null
        val sourceChapter = curTextChapter?.takeIf {
            it.isCompleted &&
                it.chapter.index == durChapterIndex &&
                it.chapter.bookUrl == currentBook.bookUrl
        } ?: return null
        if (locateRule != null &&
            sourceChapter.effectiveReplaceRules?.any { it.id == locateRule.id } != true
        ) return null
        val sourceProgressPosition = durChapterPos
        val chapterIndex = durChapterIndex
        return withContext(IO) {
            val chapter = sourceChapter.chapter
            val rawContent = BookHelp.getContent(currentBook, chapter)
                ?: return@withContext null
            val processor = ContentProcessor.get(currentBook)
            val manualRules = manualReplaceRules(currentBook)
            val replaceEnabled = if (manualRules != null) {
                false
            } else {
                !currentBook.getUseReplaceRule()
            }
            val titleRules = manualRules?.let { emptyList<ReplaceRule>() }
                ?: processor.getTitleReplaceRules()
            val displayTitle = chapter.getDisplayTitle(
                titleRules,
                useReplace = replaceEnabled,
                replaceBook = currentBook.toReplaceBook(),
            )
            val contents = processor.getContent(
                currentBook,
                chapter,
                rawContent,
                includeTitle = false,
                replaceEnabledOverride = replaceEnabled,
                titleReplaceRulesOverride = manualRules?.let { emptyList<ReplaceRule>() },
                contentReplaceRulesOverride = manualRules?.let { emptyList<ReplaceRule>() },
            )
            val previewChapter = ChapterProvider.getTextChapterAsync(
                this,
                currentBook,
                chapter,
                displayTitle,
                contents,
                simulatedChapterSize,
                saveChapterData = false,
            )
            try {
                previewChapter.layoutChannel.receiveAsFlow().collect()
                ensureActive()
                val sourceText = chapterText(sourceChapter)
                val previewText = chapterText(previewChapter)
                val mappedPosition = resolveReplacePreviewPosition(
                    sourceText = sourceText,
                    sourceTitleLength = sourceChapter.layoutTitleLength,
                    sourcePosition = sourcePosition,
                    previewText = previewText,
                    previewTitleLength = previewChapter.layoutTitleLength,
                )
                val chapterPosition = if (locateRule == null) {
                    mappedPosition
                } else {
                    findNextReplaceRulePosition(
                        text = previewText.drop(previewChapter.layoutTitleLength.coerceAtLeast(0)),
                        rule = locateRule,
                        startPosition = (mappedPosition - previewChapter.layoutTitleLength)
                            .coerceAtLeast(0),
                    )?.plus(previewChapter.layoutTitleLength.coerceAtLeast(0))
                        ?: run {
                            previewChapter.cancelLayout()
                            return@withContext null
                        }
                }
                ReplacePreview(
                    sourceChapter = sourceChapter,
                    previewChapter = previewChapter,
                    sourcePosition = sourcePosition,
                    sourceProgressPosition = sourceProgressPosition,
                    chapterPosition = chapterPosition,
                    bookUrl = currentBook.bookUrl,
                    chapterIndex = chapterIndex,
                )
            } catch (e: CancellationException) {
                previewChapter.cancelLayout()
                throw e
            } catch (e: Exception) {
                previewChapter.cancelLayout()
                throw e
            }
        }
    }

    fun isCurrentReplacePreview(preview: ReplacePreview): Boolean {
        return book?.bookUrl == preview.bookUrl &&
            durChapterIndex == preview.chapterIndex &&
            durChapterPos == preview.sourceProgressPosition &&
            curTextChapter === preview.sourceChapter
    }

    /**
     * 加载章节内容
     * @param index 章节序号
     * @param upContent 是否更新视图
     * @param resetPageOffset 滚动阅读是否重置滚动位置
     * @param success 加载完成回调
     */
    fun loadContent(
        index: Int,
        upContent: Boolean = true,
        resetPageOffset: Boolean = false,
        readPositionVersion: Long? = null,
        success: (() -> Unit)? = null,
    ) {
        val request = chapterRequest() ?: return
        Coroutine.async(this) {
            if (!request.isCurrent()) return@async
            val book = request.book
            val chapter = appDb.bookChapterDao.getChapter(request.bookUrl, index) ?: return@async
            val contentToken = BookHelp.contentSaveToken(book, chapter)
            if (!addLoading(index, request)) return@async
            try {
                val content = BookHelp.getContent(book, chapter)
                ensureActive()
                if (content != null) {
                    contentLoadFinish(
                        book,
                        chapter,
                        ChapterLoadResult(content),
                        upContent,
                        resetPageOffset,
                        readPositionVersion = readPositionVersion,
                        contentToken = contentToken,
                        request = request,
                        success = success
                    )
                } else {
                    download(request, chapter, contentToken, resetPageOffset,
                        readPositionVersion = readPositionVersion, success = success)
                }
            } catch (e: Throwable) {
                removeLoading(index, request)
                throw e
            }
        }.onError {
            if (it !is CancellationException) AppLog.put("加载正文出错\n${it.localizedMessage}")
        }
    }

    suspend fun loadContentAwait(
        index: Int,
        upContent: Boolean = true,
        resetPageOffset: Boolean = false,
        readPositionVersion: Long? = null,
        success: (() -> Unit)? = null,
    ) {
        val request = chapterRequest() ?: return
        // Release cancels this child even if the caller belongs to a service or activity.
        currentCoroutineContext().ensureActive()
        val task = async(IO, start = CoroutineStart.LAZY) {
            if (!request.isCurrent()) return@async
            val book = request.book
            val chapter = appDb.bookChapterDao.getChapter(request.bookUrl, index) ?: return@async
            val contentToken = BookHelp.contentSaveToken(book, chapter)
            if (!addLoading(index, request)) return@async
            try {
                val content = BookHelp.getContent(book, chapter)?.let { ChapterLoadResult(it) }
                    ?: downloadAwait(request, chapter)
                ensureActive()
                contentLoadFinishAwait(
                    book,
                    chapter,
                    content,
                    upContent,
                    resetPageOffset,
                    readPositionVersion,
                    contentToken,
                    request,
                )
                ensureActive()
                if (request.isCurrent() && BookHelp.isContentSaveCurrent(contentToken)) success?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("加载正文出错\n${e.localizedMessage}")
            } finally {
                removeLoading(index, request)
            }
        }
        try {
            task.await()
        } finally {
            task.cancel()
        }
    }

    /**
     * 下载正文
     */
    private suspend fun downloadIndex(request: ChapterRequest, index: Int) {
        currentCoroutineContext().ensureActive()
        if (index < 0 || !request.isCurrent()) return
        if (index > chapterSize - 1) {
            upToc(request)
            return
        }
        val chapter = appDb.bookChapterDao.getChapter(request.bookUrl, index) ?: return
        if (BookHelp.hasContent(request.book, chapter)) {
            markDownloaded(request, index)
        } else {
            delay(1000)
            val contentToken = BookHelp.contentSaveToken(request.book, chapter)
            if (addLoading(index, request)) {
                download(request, chapter, contentToken, false, preDownloadSemaphore)
            }
        }
    }

    /**
     * 下载正文
     */
    private fun download(
        request: ChapterRequest,
        chapter: BookChapter,
        contentToken: ContentSaveToken,
        resetPageOffset: Boolean,
        semaphore: Semaphore? = null,
        readPositionVersion: Long? = null,
        success: (() -> Unit)? = null,
    ) {
        fun finish(content: ChapterLoadResult, callback: (() -> Unit)?) {
            contentLoadFinish(
                request.book, chapter, content, resetPageOffset = resetPageOffset,
                readPositionVersion = readPositionVersion, contentToken = contentToken,
                request = request, success = callback
            )
        }
        if (request.source == null) return finish(missingContent(request.book), success)
        val task = Coroutine.async(
            downloadScope, IO, start = CoroutineStart.LAZY, executeContext = IO, semaphore = semaphore
        ) {
            downloadAwait(request, chapter)
        }.onSuccess { content ->
            finish(content, success)
        }.onError {
            if (it !is CancellationException) finish(ChapterLoadResult.downloadFailure(it), null)
        }
        task.invokeOnCompletion { removeLoading(chapter.index, request) }
        task.start()
    }

    private fun missingContent(book: Book): ChapterLoadResult {
        val msg = if (book.isLocal) "无内容" else "没有书源"
        return ChapterLoadResult("加载正文失败\n$msg", failed = true)
    }

    private suspend fun downloadAwait(request: ChapterRequest, chapter: BookChapter): ChapterLoadResult {
        currentCoroutineContext().ensureActive()
        if (!request.isCurrent() || chapter.bookUrl != request.bookUrl) {
            throw CancellationException("Reader changed")
        }
        if (request.source == null) return missingContent(request.book)
        return CacheBook.getOrCreate(request).downloadResultAwait(chapter, request)
    }

    @Synchronized
    private fun addLoading(index: Int, request: ChapterRequest): Boolean {
        if (!request.isCurrent() || loadingChapters[index]?.isCurrent() == true) return false
        loadingChapters[index] = request
        return true
    }

    @Synchronized
    private fun removeLoading(index: Int, request: ChapterRequest) {
        if (loadingChapters[index] === request) loadingChapters.remove(index)
    }

    /**
     * 内容加载完成
     */
    @Synchronized
    internal fun contentLoadFinish(
        book: Book,
        chapter: BookChapter,
        content: ChapterLoadResult,
        upContent: Boolean = true,
        resetPageOffset: Boolean,
        readPositionVersion: Long? = null,
        contentToken: ContentSaveToken = BookHelp.contentSaveToken(book, chapter),
        request: ChapterRequest? = null,
        success: (() -> Unit)? = null,
    ) {
        if (request != null) {
            if (loadingChapters[chapter.index] !== request) return
            loadingChapters.remove(chapter.index)
            if (!request.isCurrent()) return
        } else if (callBack == null && loadingChapters[chapter.index]?.isCurrent() != true) {
            // After exit speech owns its layout. Only an active reader request needs a refresh here.
            return
        }
        if (this.book?.bookUrl != book.bookUrl || !BookHelp.isContentSaveCurrent(contentToken)) return
        if (chapter.index !in durChapterIndex - 1..durChapterIndex + 1) {
            return
        }
        // Restoring visual follow during layout must not create a new speech session.
        val updateReadAloud = BaseReadAloudService.shouldSyncSpeechNavigation()
        val shouldResetPageOffset = resetPageOffset &&
            shouldApplyReadPositionReset(readPositionVersion)
        chapterLoadingJobs[chapter.index]?.cancel()
        val job = Coroutine.async(this, start = CoroutineStart.LAZY) {
            ensureContentCurrent(book, contentToken)
            val (displayTitle, contents) = processChapterContent(book, chapter, content.text)
            ensureActive()
            val textChapter = ChapterProvider.getTextChapterAsync(
                this, book, chapter, displayTitle, contents, simulatedChapterSize,
                contentLoadFailed = content.failed,
            )
            when (val offset = chapter.index - durChapterIndex) {
                0 -> curChapterLoadingLock.withLock {
                    withContext(Main) {
                        ensureContentCurrent(book, contentToken)
                        ensureActive()
                        curTextChapter?.invalidateHighlightRuleMatches()
                        curTextChapter = textChapter
                        observeHighlightRuleLayout(textChapter)
                    }
                    callBack?.upMenuView()
                    var available = false
                    for (page in textChapter.layoutChannel) {
                        ensureContentCurrent(book, contentToken)
                        val index = page.index
                        val positionReady = resolvePendingPdfJump(book, textChapter, page) &&
                            resolvePendingHighlightJump(book, textChapter)
                        if (positionReady && !available && page.containPos(durChapterPos)) {
                            if (upContent) {
                                callBack?.upContent(
                                    offset,
                                    shouldResetPageOffset,
                                    readPositionVersion = readPositionVersion,
                                )
                            }
                            available = true
                        }
                        if (positionReady && upContent && isScroll) {
                            if (max(index - 3, 0) < durPageIndex) {
                                callBack?.upContent(offset, false)
                            }
                        }
                        callBack?.onLayoutPageCompleted(index, page)
                    }
                    ensureContentCurrent(book, contentToken)
                    finishPendingPdfJump(book, textChapter)
                    val restoredAnchor = resolvePendingHighlightAnchor(book, textChapter)
                    if (upContent) {
                        callBack?.upContent(
                            offset,
                            restoredAnchor || (!available && shouldResetPageOffset),
                            readPositionVersion = readPositionVersion,
                        )
                    }
                    curPageChanged(
                        syncReadAloudFollow = BaseReadAloudService.shouldSyncSpeechNavigation(),
                        updateReadAloud = updateReadAloud
                    )
                    callBack?.contentLoadFinish()
                }

                -1 -> prevChapterLoadingLock.withLock {
                    withContext(Main) {
                        ensureContentCurrent(book, contentToken)
                        ensureActive()
                        prevTextChapter?.invalidateHighlightRuleMatches()
                        prevTextChapter = textChapter
                        observeHighlightRuleLayout(textChapter)
                    }
                    textChapter.layoutChannel.receiveAsFlow().collect { ensureContentCurrent(book, contentToken) }
                    if (upContent) {
                        callBack?.upContent(
                            offset,
                            shouldResetPageOffset,
                            readPositionVersion = readPositionVersion,
                        )
                    }
                }

                1 -> nextChapterLoadingLock.withLock {
                    withContext(Main) {
                        ensureContentCurrent(book, contentToken)
                        ensureActive()
                        nextTextChapter?.invalidateHighlightRuleMatches()
                        nextTextChapter = textChapter
                        observeHighlightRuleLayout(textChapter)
                    }
                    for (page in textChapter.layoutChannel) {
                        ensureContentCurrent(book, contentToken)
                        if (page.index > 1) {
                            continue
                        }
                        if (upContent) {
                            callBack?.upContent(
                                offset,
                                shouldResetPageOffset,
                                readPositionVersion = readPositionVersion,
                            )
                        }
                    }
                }
            }

            publishTextChapterReady(book, textChapter, contentToken)
            return@async
        }.onError {
            if (it is CancellationException) {
                return@onError
            }
            AppLog.put("ChapterProvider ERROR", it)
            appCtx.toastOnUi("ChapterProvider ERROR:\n${it.stackTraceStr}")
        }.onSuccess {
            if (request?.isCurrent() != false && BookHelp.isContentSaveCurrent(contentToken)) success?.invoke()
        }
        chapterLoadingJobs[chapter.index] = job
        job.start()
    }

    private suspend fun contentLoadFinishAwait(
        book: Book,
        chapter: BookChapter,
        content: ChapterLoadResult,
        upContent: Boolean = true,
        resetPageOffset: Boolean,
        readPositionVersion: Long? = null,
        contentToken: ContentSaveToken,
        request: ChapterRequest,
    ) {
        synchronized(this) {
            if (!request.isCurrent() || loadingChapters[chapter.index] !== request ||
                !BookHelp.isContentSaveCurrent(contentToken)) return
            loadingChapters.remove(chapter.index)
            if (chapter.index !in durChapterIndex - 1..durChapterIndex + 1) return
        }
        // Restoring visual follow during layout must not create a new speech session.
        val updateReadAloud = BaseReadAloudService.shouldSyncSpeechNavigation()
        val shouldResetPageOffset = resetPageOffset &&
            shouldApplyReadPositionReset(readPositionVersion)
        kotlin.runCatching {
            val (displayTitle, contents) = processChapterContent(book, chapter, content.text)
            ensureContentCurrent(book, contentToken)
            val textChapter = ChapterProvider.getTextChapterAsync(
                this@ReadBook, book, chapter, displayTitle, contents, simulatedChapterSize,
                contentLoadFailed = content.failed,
            )
            when (val offset = chapter.index - durChapterIndex) {
                0 -> {
                    withContext(Main) {
                        ensureContentCurrent(book, contentToken)
                        curTextChapter?.cancelLayout()
                        curTextChapter = textChapter
                        observeHighlightRuleLayout(textChapter)
                    }
                    callBack?.upMenuView()
                    var available = false
                    for (page in textChapter.layoutChannel) {
                        ensureContentCurrent(book, contentToken)
                        val index = page.index
                        val positionReady = resolvePendingPdfJump(book, textChapter, page) &&
                            resolvePendingHighlightJump(book, textChapter)
                        if (positionReady && !available && page.containPos(durChapterPos)) {
                            if (upContent) {
                                callBack?.upContent(
                                    offset,
                                    shouldResetPageOffset,
                                    readPositionVersion = readPositionVersion,
                                )
                            }
                            available = true
                        }
                        if (positionReady && upContent && isScroll) {
                            if (max(index - 3, 0) < durPageIndex) {
                                callBack?.upContent(offset, false)
                            }
                        }
                        callBack?.onLayoutPageCompleted(index, page)
                    }
                    ensureContentCurrent(book, contentToken)
                    finishPendingPdfJump(book, textChapter)
                    val restoredAnchor = resolvePendingHighlightAnchor(book, textChapter)
                    if (upContent) {
                        callBack?.upContent(
                            offset,
                            restoredAnchor || (!available && shouldResetPageOffset),
                            readPositionVersion = readPositionVersion,
                        )
                    }
                    curPageChanged(
                        syncReadAloudFollow = BaseReadAloudService.shouldSyncSpeechNavigation(),
                        updateReadAloud = updateReadAloud
                    )
                    callBack?.contentLoadFinish()
                }

                -1 -> {
                    withContext(Main) {
                        ensureContentCurrent(book, contentToken)
                        prevTextChapter?.cancelLayout()
                        prevTextChapter = textChapter
                        observeHighlightRuleLayout(textChapter)
                    }
                    textChapter.layoutChannel.receiveAsFlow().collect { ensureContentCurrent(book, contentToken) }
                    if (upContent) {
                        callBack?.upContent(
                            offset,
                            shouldResetPageOffset,
                            readPositionVersion = readPositionVersion,
                        )
                    }
                }

                1 -> {
                    withContext(Main) {
                        ensureContentCurrent(book, contentToken)
                        nextTextChapter?.cancelLayout()
                        nextTextChapter = textChapter
                        observeHighlightRuleLayout(textChapter)
                    }
                    for (page in textChapter.layoutChannel) {
                        ensureContentCurrent(book, contentToken)
                        if (page.index > 1) {
                            continue
                        }
                        if (upContent) {
                            callBack?.upContent(
                                offset,
                                shouldResetPageOffset,
                                readPositionVersion = readPositionVersion,
                            )
                        }
                    }
                }
            }
            publishTextChapterReady(book, textChapter, contentToken)
        }.onFailure {
            if (it is CancellationException) {
                return@onFailure
            }
            AppLog.put("ChapterProvider ERROR", it)
            appCtx.toastOnUi("ChapterProvider ERROR:\n${it.stackTraceStr}")
        }
    }

    private suspend fun publishTextChapterReady(
        book: Book,
        textChapter: TextChapter,
        token: ContentSaveToken
    ) = withContext(Main.immediate) {
        ensureContentCurrent(book, token)
        ensureActive()
        if (textChapter.isCompleted && isActiveTextChapter(textChapter)) {
            if (curTextChapter === textChapter && durChapterIndex == textChapter.chapter.index &&
                durChapterPos == Int.MAX_VALUE && !textChapter.isTransient && textChapter.pageSize > 0 &&
                enhancedSync.resolveChapterEnd(book, durChapterIndex, textChapter.lastReadLength)
            ) {
                durChapterPos = textChapter.lastReadLength
                saveRead()
            }
            postEvent(EventBus.TEXT_CHAPTER_READY, textChapter)
        }
    }

    private suspend fun ensureContentCurrent(book: Book, token: ContentSaveToken) {
        currentCoroutineContext().ensureActive()
        if (this.book?.bookUrl != book.bookUrl || !BookHelp.isContentSaveCurrent(token)) {
            throw CancellationException("Chapter resources were refreshed")
        }
    }

    /**
     * 预下载时，章节已完，更新目录
     */
    @Synchronized
    private fun upToc(request: ChapterRequest) {
        if (!request.isCurrent()) return
        val bookSource = request.source ?: return
        val book = request.book
        if (!book.canUpdate) return
        if (chapterSize - durChapterIndex - 1 >= 3) return
        if (System.currentTimeMillis() - book.lastCheckTime < 600000) return
        book.lastCheckTime = System.currentTimeMillis()
        val oldBook = book.copy()
        WebBook.getChapterList(this, bookSource, book).onSuccess(IO) { cList ->
            ensureActive()
            if (cList.size > chapterSize) {
                if (oldBook.bookUrl == book.bookUrl) {
                    book.update()
                } else {
                    appDb.bookDao.replace(oldBook, book)
                    BookHelp.updateCacheFolder(oldBook, book)
                }
                appDb.bookChapterDao.delByBook(oldBook.bookUrl)
                appDb.bookChapterDao.insert(*cList.toTypedArray())
                ensureActive()
                onChapterListUpdated(book, false)
                nextTextChapter ?: loadContent(durChapterIndex + 1)
            }
        }
    }

    fun pageAnim(): Int {
        return book?.getPageAnim() ?: ReadBookConfig.pageAnim
    }

    fun setCharset(charset: String) {
        book?.let {
            it.charset = charset
            callBack?.loadChapterList(it)
        }
        saveRead()
    }

    /** Persist background speech without moving the visible reader or replacing its layout. */
    fun saveParagraphSpeechProgress(
        bookUrl: String,
        chapterIndex: Int,
        chapterPosition: Int,
        anchor: Book.ParagraphAnchor
    ) {
        val book = book?.takeIf { it.bookUrl == bookUrl } ?: return
        if (!AppConfig.paragraphReadMode || paragraphReaderVisibleSession != 0L) return
        val source = bookSource
        val time = System.currentTimeMillis()
        executor.execute {
            if (this.book?.bookUrl != bookUrl || paragraphReaderVisibleSession != 0L) return@execute
            runCatching {
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, chapterIndex)
                    ?.takeIf { it.url == anchor.chapterUrl } ?: return@runCatching
                if (book.durChapterIndex != chapterIndex || book.durChapterPos != chapterPosition) {
                    enhancedSync.moved(book, chapterIndex, chapterPosition, time)
                }
                book.lastCheckCount = 0
                book.durChapterTime = time
                book.durChapterIndex = chapterIndex
                book.durChapterPos = chapterPosition
                book.config.paragraphAnchor = anchor
                book.durChapterTitle = chapter.getDisplayTitle(
                    ContentProcessor.get(book.name, book.origin).getTitleReplaceRules(),
                    book.getUseReplaceRule(),
                    replaceBook = book.toReplaceBook()
                )
                SourceCallBack.callBackBook(
                    SourceCallBack.SAVE_READ, source, book, chapter, time.toString()
                )
                book.update()
            }.onFailure {
                AppLog.put("保存段落朗读进度信息出错\n$it", it)
            }
        }
    }

    fun saveRead(pageChanged: Boolean = false) {
        // The shared writer may still be queued when the reader switches books or pages.
        val book: Book
        val durChapterIndex: Int
        val durChapterPos: Int
        val bookSource: BookSource?
        synchronized(positionLock) {
            if (awaitingPdfPosition()) return
            if (hasPendingHighlightJump()) return
            if (awaitingAnchorPosition()) return
            book = this.book ?: return
            durChapterIndex = this.durChapterIndex
            durChapterPos = this.durChapterPos
            bookSource = this.bookSource
        }
        val durTime = System.currentTimeMillis()
        executor.execute {
            kotlin.runCatching {
                book.lastCheckCount = 0
                book.durChapterTime = durTime
                val chapterChanged = book.durChapterIndex != durChapterIndex
                book.durChapterIndex = durChapterIndex
                book.durChapterPos = durChapterPos
                if (!pageChanged || chapterChanged) {
                    appDb.bookChapterDao.getChapter(book.bookUrl, durChapterIndex)?.let {
                        book.durChapterTitle = it.getDisplayTitle(
                            ContentProcessor.get(book.name, book.origin).getTitleReplaceRules(),
                            book.getUseReplaceRule(),
                            replaceBook = book.toReplaceBook()
                        )
                        SourceCallBack.callBackBook(SourceCallBack.SAVE_READ, bookSource, book, it, durTime.toString())
                    }
                }
                book.update()
            }.onFailure {
                AppLog.put("保存书籍阅读进度信息出错\n$it", it)
            }
        }
    }

    /**
     * 预下载
     */
    private fun preDownload() {
        val request = chapterRequest() ?: return
        if (request.book.isLocal) return
        executor.execute {
            if (!request.isCurrent()) return@execute
            if (AppConfig.preDownloadNum < 2) {
                upToc(request)
                return@execute
            }
            val task = launch(IO, start = CoroutineStart.LAZY) {
                if (!request.isCurrent()) return@launch
                //书源支持批量正文时先整批预取,没取到的章节走下面的单章流程兜底
                request.source?.takeIf { it.supportContentBatch() }?.let { source ->
                    preDownloadBatch(request, source)
                }
                //预下载
                launch {
                    val maxChapterIndex =
                        min(durChapterIndex + AppConfig.preDownloadNum, chapterSize)
                    for (i in durChapterIndex.plus(2)..maxChapterIndex) {
                        if (needsDownload(request, i)) downloadIndex(request, i)
                    }
                }
                launch {
                    val minChapterIndex = durChapterIndex - min(5, AppConfig.preDownloadNum)
                    for (i in durChapterIndex.minus(2) downTo minChapterIndex) {
                        if (needsDownload(request, i)) downloadIndex(request, i)
                    }
                }
            }
            val previous = synchronized(this) {
                if (!request.isCurrent()) {
                    task.cancel()
                    return@execute
                }
                preDownloadTask.also { preDownloadTask = task }
            }
            previous?.cancel()
            task.start()
        }
    }

    @Synchronized
    private fun needsDownload(request: ChapterRequest, index: Int) =
        request.isCurrent() && index !in downloadedChapters && (downloadFailChapters[index] ?: 0) < 3

    @Synchronized
    private fun markDownloaded(request: ChapterRequest, index: Int) {
        if (request.isCurrent()) downloadedChapters.add(index)
    }

    /**
     * 批量预下载。
     * 按书源声明的最大批量数量分批,书源没回存的章节留给单章流程兜底。
     */
    private suspend fun preDownloadBatch(request: ChapterRequest, bookSource: BookSource) {
        val book = request.book
        val batchSize = bookSource.contentBatchSize()
        if (batchSize <= 1) return
        val maxChapterIndex = min(durChapterIndex + AppConfig.preDownloadNum, chapterSize)
        val minChapterIndex = durChapterIndex - min(5, AppConfig.preDownloadNum)
        val indexes = (durChapterIndex.plus(2)..maxChapterIndex) +
            (durChapterIndex.minus(2) downTo minChapterIndex)
        val pending = indexes.mapNotNull { index ->
            currentCoroutineContext().ensureActive()
            if (index < 0 || index > chapterSize - 1) return@mapNotNull null
            if (!needsDownload(request, index)) return@mapNotNull null
            val chapter = appDb.bookChapterDao.getChapter(request.bookUrl, index)
                ?: return@mapNotNull null
            if (chapter.isVolume || BookHelp.hasContent(book, chapter)) {
                markDownloaded(request, index)
                return@mapNotNull null
            }
            chapter
        }
        if (pending.size < 2 || !request.isCurrent()) return
        currentCoroutineContext().ensureActive()
        val cacheBook = CacheBook.getOrCreate(request)
        pending.chunked(batchSize).forEach { batch ->
            if (batch.size < 2) return@forEach
            currentCoroutineContext().ensureActive()
            if (!request.isCurrent()) return
            cacheBook.downloadBatchAwait(batch, request)
        }
    }

    fun cancelPreDownloadTask() {
        if (!contentLoadFinish) return
        // 验证页本身会让阅读页失焦。只保留发起验证的任务，退出阅读仍由 releaseAndCancel 全部取消。
        preDownloadTask?.takeUnless(SourceVerificationHelp::isAwaitingVerification)?.cancel()
        downloadScope.coroutineContext[Job]?.children?.forEach { request ->
            if (!SourceVerificationHelp.isAwaitingVerification(request)) request.cancel()
        }
    }

    fun onChapterListUpdated(newBook: Book, loadContent: Boolean = true) {
        if (newBook.isSameNameAuthor(book)) {
            val positionAnchor = if (callBack == null) currentPositionAnchor() else null
            book = newBook
            chapterSize = newBook.totalChapterNum
            simulatedChapterSize = newBook.simulatedTotalChapterNum()
            if (simulatedChapterSize > 0 && durChapterIndex > simulatedChapterSize - 1) {
                durChapterIndex = simulatedChapterSize - 1
            }
            callBack?.upMenuView()
            if (callBack == null) {
                clearTextChapter()
                pendingHighlightAnchor = positionAnchor?.takeIf {
                    it.bookUrl == newBook.bookUrl && it.chapterIndex == durChapterIndex
                }
            } else if (loadContent) {
                loadContent(
                    resetPageOffset = true,
                    readPositionVersion = callBack?.readPositionVersion(),
                )
            }
        }
    }

    private fun shouldApplyReadPositionReset(readPositionVersion: Long?): Boolean {
        return readPositionVersion == null ||
            callBack?.isReadPositionVersionCurrent(readPositionVersion) != false
    }

    private fun clearExpiredChapterLoadingJob(clearAll: Boolean = false) {
        val iterator = chapterLoadingJobs.iterator()
        while (iterator.hasNext()) {
            val (index, job) = iterator.next()
            if (clearAll || index !in durChapterIndex - 1..durChapterIndex + 1) {
                job.cancel()
                iterator.remove()
            }
        }
    }

    private fun resolvePendingPdfJump(layoutBook: Book, textChapter: TextChapter, page: TextPage): Boolean {
        val pending = pendingPdfJump ?: return true
        if (curTextChapter !== textChapter) return false
        if (pending.bookUrl != layoutBook.bookUrl || pending.chapterIndex != textChapter.chapter.index ||
            pending.chapterIndex != durChapterIndex) {
            pendingPdfJump = null
            return true
        }
        val position = findPdfPagePosition(page, pending.pageIndex) ?: return false
        durChapterPos = position
        pending.onResolved?.invoke(pending.chapterIndex, position)
        pendingPdfJump = null
        saveRead()
        return true
    }

    private fun finishPendingPdfJump(layoutBook: Book, textChapter: TextChapter) {
        val pending = pendingPdfJump ?: return
        if (curTextChapter === textChapter && pending.bookUrl == layoutBook.bookUrl &&
            pending.chapterIndex == textChapter.chapter.index) {
            pendingPdfJump = null
            AppLog.put("PDF 目录目标页未能完成排版：${pending.pageIndex + 1}")
        }
    }

    private fun resolvePendingHighlightJump(
        layoutBook: Book,
        textChapter: TextChapter
    ): Boolean {
        if (curTextChapter !== textChapter) return false
        val pending = pendingHighlightJump
            ?: return pendingHighlightAnchor?.waitForLayout != true
        if (pending.bookUrl != layoutBook.bookUrl ||
            pending.chapterIndex != durChapterIndex ||
            pending.chapterIndex != textChapter.chapter.index ||
            pending.rawPosition != durChapterPos
        ) {
            pendingHighlightJump = null
            return true
        }
        val currentTitleLength = textChapter.layoutTitleLength
        if (currentTitleLength < 0) return false
        durChapterPos = resolveHighlightChapterPosition(
            pending.rawPosition,
            pending.sourceTitleLength,
            currentTitleLength
        )
        if (!textChapter.contentLoadFailed && !textChapter.isTransient) {
            pending.onResolved?.invoke(pending.chapterIndex, durChapterPos)
        }
        pendingHighlightJump = null
        saveRead()
        return pendingHighlightAnchor?.waitForLayout != true
    }

    private fun hasPendingHighlightJump(): Boolean {
        val pending = pendingHighlightJump ?: return false
        if (pending.bookUrl == book?.bookUrl &&
            pending.chapterIndex == durChapterIndex &&
            pending.rawPosition == durChapterPos
        ) {
            return true
        }
        pendingHighlightJump = null
        return false
    }

    private fun resolvePendingHighlightAnchor(
        layoutBook: Book,
        textChapter: TextChapter
    ): Boolean {
        val pending = pendingHighlightAnchor ?: return false
        if (curTextChapter !== textChapter) return false
        if (pending.bookUrl != layoutBook.bookUrl ||
            pending.chapterIndex != durChapterIndex ||
            pending.chapterIndex != textChapter.chapter.index
        ) {
            pendingHighlightAnchor = null
            return false
        }
        val currentTitleLength = textChapter.layoutTitleLength.takeIf { it >= 0 } ?: return false
        val expectedPosition = resolveHighlightChapterPosition(
            pending.rawPosition,
            pending.sourceTitleLength,
            currentTitleLength
        )
        val bodyText = chapterText(textChapter).drop(currentTitleLength)
        if (durChapterPos == pending.rawPosition) {
            val layoutPosition = pending.layoutBodyText?.let {
                resolveLayoutBodyPosition(
                    it, pending.rawPosition - pending.sourceTitleLength, bodyText
                )
            }
            if (layoutPosition != null) {
                pendingHighlightAnchor = null
                durChapterPos = if (pending.rawPosition < pending.sourceTitleLength) {
                    pending.rawPosition.coerceIn(0, currentTitleLength)
                } else {
                    currentTitleLength + layoutPosition
                }
                if (BuildConfig.DEBUG) Log.d("ReadPosition",
                    "restore raw=${pending.rawPosition} position=$durChapterPos " +
                        "chapter=${System.identityHashCode(textChapter)}")
                saveRead()
                return true
            }
        }
        if (durChapterPos != expectedPosition) {
            pendingHighlightAnchor = null
            return false
        }
        val bodyPosition = (expectedPosition - currentTitleLength).coerceAtLeast(0)
        durChapterPos = currentTitleLength +
            HighlightAnchor.jumpPos(bodyText, bodyPosition, pending.bookText)
        if (!textChapter.contentLoadFailed && !textChapter.isTransient) {
            pending.onResolved?.invoke(pending.chapterIndex, durChapterPos)
        }
        pendingHighlightAnchor = null
        saveRead()
        return true
    }

    private fun currentPositionAnchor(): PendingHighlightAnchor? {
        val currentBook = book ?: return null
        val textChapter = curTextChapter?.takeIf {
            it.isCompleted &&
                it.chapter.index == durChapterIndex &&
                it.chapter.bookUrl == currentBook.bookUrl
        } ?: return null
        val titleLength = textChapter.layoutTitleLength.takeIf { it >= 0 } ?: return null
        val bodyText = chapterText(textChapter).drop(titleLength)
        val bodyPosition = (durChapterPos - titleLength).coerceAtLeast(0)
        val anchorText = bodyText.drop(bodyPosition).take(REFRESH_POSITION_ANCHOR_LENGTH)
        if (anchorText.isEmpty()) return null
        return PendingHighlightAnchor(
            currentBook.bookUrl,
            durChapterIndex,
            durChapterPos,
            titleLength,
            anchorText,
            waitForLayout = true,
            layoutBodyText = bodyText,
        )
    }

    private data class PendingHighlightJump(
        val bookUrl: String,
        val chapterIndex: Int,
        val rawPosition: Int,
        val sourceTitleLength: Int,
        val onResolved: ((Int, Int) -> Unit)?,
    )

    private data class PendingHighlightAnchor(
        val bookUrl: String,
        val chapterIndex: Int,
        val rawPosition: Int,
        val sourceTitleLength: Int,
        val bookText: String,
        val waitForLayout: Boolean = false,
        val layoutBodyText: String? = null,
        val onResolved: ((Int, Int) -> Unit)? = null,
    )

    /**
     * 注册回调
     */
    fun register(cb: CallBack) {
        callBack?.notifyBookChanged()
        callBack = cb
    }

    /**
     * 取消注册回调
     */
    fun unregister(cb: CallBack): Boolean {
        if (callBack !== cb) return false
        val speechTarget = pendingSpeechChapter?.takeIf { it == durChapterIndex }
        callBack = null
        releaseAndCancel()
        // A speech transition may still be waiting for the newly selected chapter.
        // Only the service can continue that one request, without restarting reader prefetch.
        speechTarget?.let { BaseReadAloudService.continuePendingChapter(it) }
        return true
    }

    private fun releaseAndCancel() {
        val prefetch = synchronized(this) {
            readerSession = Any()
            pendingSpeechChapter = null
            loadingChapters.clear()
            downloadedChapters.clear()
            downloadFailChapters.clear()
            preDownloadTask.also { preDownloadTask = null }
        }
        msg = null
        prefetch?.cancel()
        invalidateHighlightRuleMatches()
        downloadScope.coroutineContext.cancelChildren()
        coroutineContext.cancelChildren()
        ImageProvider.clear()
        clearExpiredChapterLoadingJob(true)
        if (!CacheBookService.isRun) {
            CacheBook.close()
        }
    }

    interface CallBack : LayoutProgressListener {
        fun upMenuView()

        fun loadChapterList(book: Book)

        fun upContent(
            relativePosition: Int = 0,
            resetPageOffset: Boolean = true,
            readPositionVersion: Long? = null,
            success: (() -> Unit)? = null
        )

        fun readPositionVersion(): Long? = null

        fun isReadPositionVersionCurrent(version: Long): Boolean = true

        suspend fun upContentAwait(
            relativePosition: Int = 0,
            resetPageOffset: Boolean = true,
            readPositionVersion: Long? = null,
            success: (() -> Unit)? = null
        )

        fun pageChanged()

        fun contentLoadFinish()

        fun upPageAnim(upRecorder: Boolean = false)

        fun notifyBookChanged()

        fun sureNewProgress(target: ProgressTarget, progress: BookProgress)

        fun cancelSelect()
    }

}

internal fun BookHighlight.isForBook(book: Book?): Boolean {
    return book != null && bookUrl == book.bookUrl
}

internal fun BookHighlight.isForChapter(book: Book?, chapter: BookChapter): Boolean {
    return isForBook(book) && book?.bookUrl == chapter.bookUrl && chapterUrl == chapter.url
}

internal fun BookHighlight.bindLegacyChapter(
    book: Book?,
    chapter: BookChapter,
    displayTitle: String = chapter.title
): Boolean {
    if (!isForBook(book) || chapterUrl.isNotBlank()) return false
    if (book?.bookUrl != chapter.bookUrl) return false
    if (chapterIndex != chapter.index) return false
    if (chapterName != chapter.title && chapterName != displayTitle) return false
    chapterUrl = chapter.url
    return true
}

internal fun TextChapter.isForBook(book: Book?): Boolean {
    return book != null && chapter.bookUrl == book.bookUrl
}
