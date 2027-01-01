package io.legado.app.ui.book.read.page.provider

import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.URLSpan
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.PageAnim
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookContent
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.getBookSource
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.isMobi
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.model.ImageProvider
import io.legado.app.model.ReadBook
import io.legado.app.model.jsSource.JsSourceReview
import io.legado.app.model.localBook.EpubFile
import io.legado.app.model.localBook.LocalBookTable
import io.legado.app.model.localBook.MobiFile
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.entities.TextLine
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.entities.column.ImageColumn
import io.legado.app.ui.book.read.page.entities.column.TextColumn
import io.legado.app.utils.dpToPx
import io.legado.app.utils.fastSum
import io.legado.app.utils.getTextWidthsCompat
import io.legado.app.utils.splitNotBlank
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.LinkedList
import kotlin.math.roundToInt
import kotlin.math.ceil
import android.util.Size
import androidx.core.text.HtmlCompat
import io.legado.app.constant.AppPattern.noWordCountRegex
import io.legado.app.data.appDb
import io.legado.app.ui.book.read.page.entities.TextLine.Companion.atLeastApi28
import io.legado.app.ui.book.read.page.entities.column.TextHtmlColumn
import io.legado.app.ui.book.read.page.provider.ChapterProvider.reviewStr
import io.legado.app.ui.book.read.page.provider.ChapterProvider.srcReplaceStr
import io.legado.app.ui.book.read.page.provider.ChapterProvider.srcReplaceChar
import io.legado.app.ui.book.read.page.provider.ChapterProvider.srcReplacementChar
import io.legado.app.utils.StringUtils
import androidx.core.text.parseAsHtml
import io.legado.app.help.TextViewTagHandler
import io.legado.app.help.TextViewTagHandler.Companion.HR_PLACE_CHAR
import io.legado.app.help.TextViewTagHandler.Companion.HR_PLACE_STR
import io.legado.app.model.analyzeRule.AnalyzeUrl.Companion.paramPattern
import io.legado.app.ui.book.read.page.entities.column.BaseColumn
import io.legado.app.ui.book.read.page.entities.column.TextBaseColumn
import io.legado.app.ui.book.read.paragraph.ParagraphItems
import io.legado.app.ui.book.read.page.entities.column.parseImageReviewOption
import io.legado.app.ui.book.read.page.provider.ChapterProvider.reviewChar
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject

class TextChapterLayout(
    scope: CoroutineScope,
    private val textChapter: TextChapter,
    private val textPages: MutableList<TextPage>,
    private val book: Book,
    private val bookContent: BookContent,
    private val saveChapterData: Boolean,
) {

    @Volatile
    private var listener: LayoutProgressListener? = textChapter

    private val paddingLeft = ChapterProvider.paddingLeft
    private val paddingRight = ChapterProvider.paddingRight
    private val paddingTop = ChapterProvider.paddingTop
    private val highlightSpacing = textChapter.highlightSpacing

    private val titlePaint = ChapterProvider.titlePaint
    private val titlePaintTextHeight = ChapterProvider.titlePaintTextHeight
    private val titlePaintFontMetrics = ChapterProvider.titlePaintFontMetrics
    private val titleNumberPaint = ChapterProvider.titleNumberPaint
    private val titleNumberPaintTextHeight = ChapterProvider.titleNumberPaintTextHeight
    private val titleNumberPaintFontMetrics = ChapterProvider.titleNumberPaintFontMetrics

    private val contentPaint = ChapterProvider.contentPaint
    private val reviewCharWidth by lazy { contentPaint.measureText(srcReplaceStr) * 1.5556f }
    private val contentPaintTextHeight = ChapterProvider.contentPaintTextHeight
    private val contentPaintFontMetrics = ChapterProvider.contentPaintFontMetrics

    private val titleTopSpacing = ChapterProvider.titleTopSpacing
    private val titleBottomSpacing = ChapterProvider.titleBottomSpacing
    private val titleNumberSpacing = ReadBookConfig.titleNumberSpacing.dpToPx()
    private val lineSpacingExtra = ChapterProvider.lineSpacingExtra
    private val titleLineSpacingExtra = ChapterProvider.titleLineSpacingExtra
    private val paragraphSpacing = ChapterProvider.paragraphSpacing

    private val visibleHeight = ChapterProvider.visibleHeight
    private val visibleWidth = ChapterProvider.visibleWidth

    private val viewWidth = ChapterProvider.viewWidth
    private val doublePage = ChapterProvider.doublePage
    private val indentCharWidth = ChapterProvider.indentCharWidth
    private val stringBuilder = StringBuilder()
    private val paragraphItems = ParagraphItems()

    private val bookChapter inline get() = textChapter.chapter
    private val displayTitle inline get() = textChapter.title
    private val chaptersSize inline get() = textChapter.chaptersSize

    private val paragraphIndent = ReadBookConfig.paragraphIndent
    private val titleMode = ReadBookConfig.titleMode
    private val useZhLayout = ReadBookConfig.useZhLayout
    private val isMiddleTitle = ReadBookConfig.isMiddleTitle
    private val isRightTitle = ReadBookConfig.isRightTitle
    private val textFullJustify = ReadBookConfig.textFullJustify
    private val hangingPunctuation = ReadBookConfig.hangingPunctuation
    private val punctuationCompressMode = ReadBookConfig.punctuationCompress
    private val punctuationCompressor = if (punctuationCompressMode.enabled) {
        PunctuationCompressor(contentPaint)
    } else {
        null
    }
    private val adaptSpecialStyle = AppConfig.adaptSpecialStyle
    private val pageAnim = book.getPageAnim()
    private val rightTitleHasReview = isRightTitle && ChapterProvider.getReviewCount(
        paragraphNum = 0,
        isTitle = true,
        chapterIndex = bookChapter.index,
    ) > 0
    private val rightTitleMayHaveReview = isRightTitle && if (
        ChapterProvider.hasReviewCountProvider(bookChapter.index)
    ) {
        rightTitleHasReview
    } else {
        ReadBook.bookSource?.let { source ->
            if (source.isJsSource()) {
                JsSourceReview.hasReviewCapability(source)
            } else {
                source.ruleReview?.configuredSummaryUrl() != null
            }
        } == true
    }
    private val rightTitleReviewInset = if (isRightTitle) {
        ReviewColumnGeometry.trailingInset(
            ChapterProvider.getReviewWidth(true),
            paddingRight.toFloat(),
            1.dpToPx().toFloat()
        )
    } else {
        0f
    }
    private val splitTitle = ChapterTitleParser.split(
        displayTitle,
        ReadBookConfig.splitChapterTitle,
        bookChapter.isVolume
    )
    private val reviewTitleOffset = if (
        titleMode != 2 || bookChapter.isVolume || !textChapter.hasBodyContent
    ) {
        if (splitTitle == null) 1 else 2
    } else {
        0
    }

    private var pendingTextPage = TextPage()

    private var durY = 0f
    private var absStartX = paddingLeft
    private var floatArray = FloatArray(128)

    private var isCompleted = false
    private val job: Coroutine<*>

    var exception: Throwable? = null

    var channel = Channel<TextPage>(Channel.UNLIMITED)


    init {
        job = Coroutine.async(
            scope,
            start = CoroutineStart.LAZY,
            executeContext = IO
        ) {
            if (saveChapterData) {
                launch {
                    val bookSource = book.getBookSource() ?: return@launch
                    BookHelp.saveImages(bookSource, book, bookChapter, bookContent.toString())
                }
            }
            getTextChapter(book, bookChapter, displayTitle, bookContent)
        }.onError {
            exception = it
            onException(it)
        }.onCancel {
            channel.cancel()
        }.onFinally {
            isCompleted = true
        }
        job.start()
    }

    fun cancel() {
        job.cancel()
        listener = null
    }

    fun withHighlightSpacing(scope: CoroutineScope, spacing: HighlightSpacing): TextChapter =
        textChapter.copy().apply {
            this.highlightSpacing = spacing
            highlightSpacingBase = textChapter.highlightSpacingBase ?: textChapter
            createLayout(scope, book, bookContent, saveChapterData = false)
        }

    private fun chapterPosition(): Int =
        (textPages.lastOrNull { it.lines.isNotEmpty() }?.let { page ->
            page.chapterPosition + page.text.length
        } ?: 0) + stringBuilder.length

    private fun highlightLineInsets(start: Int, end: Int): Pair<Int, Int> {
        val padding = ceil(highlightSpacing.edgePadding(start, end)).toInt()
        // Existing page margins already provide space for the cap. Reserve only the deficit,
        // on every soft-wrapped line, so a different break cannot consume it again.
        return (padding - paddingLeft).coerceAtLeast(0) to
            (padding - paddingRight).coerceAtLeast(0)
    }

    private fun applyHighlightSpacing(column: BaseColumn, line: TextLine, position: Int,
        isFirst: Boolean = line.columns.isEmpty()) {
        val inset = highlightSpacing[position]
        line.highlightTrailingSpace = inset?.after ?: 0f
        if (inset == null) return
        line.hasHighlightSpacing = true
        if (isFirst) line.highlightLeadingSpace = inset.before
        column.start += inset.before
        column.end = inset.contentWidth?.takeIf { column !is TextBaseColumn || inset.metricStyle != null || line.isHtml }
            ?.let { column.start + it } ?: (column.end - inset.after)
        inset.reviewGap?.let {
            line.highlightReviewGap = it
            line.highlightReviewWidth = inset.reviewWidth
        }
    }

    private fun onPageCompleted() {
        val textPage = pendingTextPage
        textPage.index = textPages.size
        textPage.chapterIndex = bookChapter.index
        textPage.chapterSize = chaptersSize
        textPage.title = displayTitle
        textPage.doublePage = doublePage
        textPage.paddingTop = paddingTop
        textPage.isCompleted = true
        textPage.textChapter = textChapter
        textPage.upLinesPosition()
        textPage.upRenderHeight()
        textPages.add(textPage)
        if (ChapterProvider.hasReviewCountProvider(bookChapter.index)) {
            ChapterProvider.refreshReviewColumns(textPage, bookChapter.index)
        }
        channel.trySend(textPage)
        try {
            listener?.onLayoutPageCompleted(textPages.lastIndex, textPage)
        } catch (e: Exception) {
            e.printStackTrace()
            AppLog.put("调用布局进度监听回调出错\n${e.localizedMessage}", e)
        }
    }

    private fun onCompleted() {
        try {
            listener?.onLayoutCompleted()
        } catch (e: Exception) {
            e.printStackTrace()
            AppLog.put("调用布局进度监听回调出错\n${e.localizedMessage}", e)
        } finally {
            listener = null
            // Publish completion and paragraph items before the sole channel consumer resumes.
            channel.close()
        }
    }

    private fun onException(e: Throwable) {
        channel.close(e)
        if (e is CancellationException) {
            listener = null
            return
        }
        try {
            listener?.onLayoutException(e)
        } catch (e: Exception) {
            e.printStackTrace()
            AppLog.put("调用布局进度监听回调出错\n${e.localizedMessage}", e)
        } finally {
            listener = null
        }
    }

    /**
     * 获取拆分完的章节数据
     */
    private suspend fun getTextChapter(
        book: Book,
        bookChapter: BookChapter,
        displayTitle: String,
        bookContent: BookContent,
    ) {
        val contents = bookContent.textList
        val imageStyle = book.getImageStyle()
        val isSingleImageStyle = imageStyle.equals(Book.imgStyleSingle, true)

        if (titleMode != 2 || bookChapter.isVolume || contents.isEmpty()) {
            paragraphItems.beginBlock("title:image", title = true)
            val titleLines = splitTitle?.let {
                listOf(it.first to true, it.second to false)
            } ?: displayTitle.splitNotBlank("\n").map { it to false }
            val titleImageIndex = titleLines.indexOfFirst { !it.second }.coerceAtLeast(0)
            val titleImg = bookChapter.imgUrl?.takeIf { it.isNotBlank() }
            var titleImgClick: String? = null
            var parsedTitleImgText: Char? = null
            if (titleImg != null) {
                val urlMatcher = paramPattern.matcher(titleImg)
                var style: String? = null
                var imgSize = ImageProvider.getImageSize(book, titleImg, ReadBook.bookSource)
                if (urlMatcher.find()) {
                    var width: String? = null
                    val urlOptionStr = titleImg.substring(urlMatcher.end())
                    GSON.fromJsonObject<Map<String, String>>(urlOptionStr).getOrNull()
                        ?.let { map ->
                            map.forEach { (key, value) ->
                                when (key) {
                                    "style" -> style = value
                                    "width" -> width = value
                                    "click" -> titleImgClick = value
                                }
                            }
                        }
                    width?.let { widthValue ->
                        if (widthValue.endsWith("%")) {
                            widthValue.dropLast(1).toIntOrNull()?.let { percentage ->
                                val imgWidth = visibleWidth * percentage / 100
                                imgSize = scaleImageToWidth(imgSize, imgWidth)
                            }
                        } else {
                            widthValue.toIntOrNull()?.let { width ->
                                imgSize = scaleImageToWidth(imgSize, width)
                            }
                        }
                    }
                }
                if (style == null) {
                    style = if (shouldAutoInlineImage(imgSize.width, imgSize.height, titlePaintTextHeight)) {
                        "text"
                    } else {
                        imageStyle
                    }
                }
                when (style) {
                    "text" -> parsedTitleImgText = srcReplaceChar
                    "TEXT" -> parsedTitleImgText = reviewChar
                    else -> setTypeImage(
                        book,
                        titleImg,
                        contentPaintTextHeight,
                        style,
                        imgSize,
                        titleImgClick,
                        isTitle = true
                    )
                }
            }
            val titleImgText = parsedTitleImgText
            //标题非隐藏
            titleLines.forEachIndexed { lineIndex, (text, isTitleNumber) ->
                paragraphItems.beginBlock("title:$lineIndex", title = true)
                val srcList = LinkedList<String>()
                val clickList = LinkedList<String?>()
                if (lineIndex == titleImageIndex && titleImg != null && titleImgText != null) {
                    srcList.add(titleImg)
                    clickList.add(titleImgClick)
                }
                setTypeText(
                    book,
                    if (lineIndex == titleImageIndex && titleImgText != null) {
                        text + titleImgText
                    } else {
                        text
                    },
                    if (isTitleNumber) titleNumberPaint else titlePaint,
                    if (isTitleNumber) titleNumberPaintTextHeight else titlePaintTextHeight,
                    if (isTitleNumber) titleNumberPaintFontMetrics else titlePaintFontMetrics,
                    imageStyle,
                    srcList = srcList,
                    clickList = clickList,
                    isTitle = true,
                    isTitleNumber = isTitleNumber,
                    emptyContent = contents.isEmpty(),
                    isVolumeTitle = bookChapter.isVolume
                )
                pendingTextPage.lines.lastOrNull()?.let { titleLine ->
                    titleLine.isParagraphEnd = true
                    if (rightTitleHasReview) {
                        ChapterProvider.appendReviewColumnIfNeeded(
                            titleLine,
                            chapterIndex = bookChapter.index,
                        )
                    }
                }
                if (isTitleNumber) durY += titleNumberSpacing
                stringBuilder.append("\n")
            }
            durY += titleBottomSpacing

            // 如果是单图模式且当前页有内容，强制分页
            if (isSingleImageStyle && pendingTextPage.lines.isNotEmpty() && contents.isNotEmpty()) {
                prepareNextPageIfNeed()
            }
        }
        textChapter.layoutTitleLength =
            textPages.sumOf { it.text.length } + stringBuilder.length

        val isTextImageStyle = imageStyle.equals(Book.imgStyleText, true)

        val sb = StringBuffer()
        var isSetTypedImage = false
        var wordCount = 0
        val tableRows = if (book.isEpub || book.isMobi) {
            LocalBookTable.verifiedRows(contents, paragraphIndent) {
                try {
                    if (book.isEpub) EpubFile.tableRows(book, bookChapter)
                    else MobiFile.tableRows(book, bookChapter)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A readable disk cache must remain usable if the source is offline.
                    emptyList()
                }
            }
        } else emptySet()
        contents.forEachIndexed { contentIndex, content ->
            currentCoroutineContext().ensureActive()
            var text = content.replace(srcReplaceChar, srcReplacementChar)
            val row = if (content in tableRows && !AppPattern.imgPattern.matcher(text).find()) {
                LocalBookTable.parse(text, paragraphIndent.length, allowFullSpan = true)
            } else null
            paragraphItems.beginBlock("body:$contentIndex", tableRow = row != null)
            if (adaptSpecialStyle) {
                val text = content.trim()
                if (text == "[newpage]") {
                    prepareNextPageIfNeed()
                    return@forEachIndexed
                } else if (text.startsWith("<usehtml>")) {
                    val endInt = text.lastIndexOf("<")
                    if (endInt > 9) {
                        setTypeHtml(imageStyle, book, text.substring(9, endInt))
                        return@forEachIndexed
                    }
                }
            }
            if (row != null) {
                val newPage = isSingleImageStyle && isSetTypedImage
                if (!setTypeTableRow(text, row, paragraphIndent.length, newPage)) {
                    if (newPage) prepareNextPageIfNeed()
                    setTypeText(
                        book, text, contentPaint, contentPaintTextHeight, contentPaintFontMetrics,
                        "TEXT", clickList = null, tableRow = true
                    )
                }
                isSetTypedImage = false
                wordCount += row.cells.sumOf { it.replace(noWordCountRegex, "").length }
            } else if (isTextImageStyle) {
                //图片样式为文字嵌入类型
                val srcList = LinkedList<String>()
                sb.setLength(0)
                val matcher = AppPattern.imgPattern.matcher(text)
                while (matcher.find()) {
                    matcher.group(1)?.let { src ->
                        srcList.add(src)
                        matcher.appendReplacement(sb, srcReplaceStr)
                    }
                }
                matcher.appendTail(sb)
                text = sb.toString()
                wordCount += text.replace(noWordCountRegex,"").length
                setTypeText(
                    book,
                    text,
                    contentPaint,
                    contentPaintTextHeight,
                    contentPaintFontMetrics,
                    imageStyle,
                    srcList = srcList,
                    clickList = null
                )
            } else {
                if (isSingleImageStyle && isSetTypedImage) {
                    isSetTypedImage = false
                    prepareNextPageIfNeed()
                }
                var start = 0
                val srcList = LinkedList<String>()
                val clickList = LinkedList<String?>()
                sb.setLength(0)
                var isFirstLine = true
                if (content.contains("<img")) {
                    val matcher = AppPattern.imgPattern.matcher(text)
                    while (matcher.find()) {
                        currentCoroutineContext().ensureActive()
                        val imgSrc = matcher.group(1)!!
                        var style: String? = null
                        var click: String? = null
                        var imgSize = ImageProvider.getImageSize(book, imgSrc, ReadBook.bookSource)
                        val urlMatcher = paramPattern.matcher(imgSrc)
                        if (urlMatcher.find()) {
                            var width: String? = null
                            val urlOptionStr = imgSrc.substring(urlMatcher.end())
                            GSON.fromJsonObject<Map<String, String>>(urlOptionStr).getOrNull()?.let { map ->
                                map.forEach { (key, value) ->
                                    when (key) {
                                        "style" -> style = value
                                        "width" -> width = value
                                        "click" -> click = value
                                    }
                                }
                            }
                            width?.let {
                                if (width.endsWith("%")) {
                                    width.dropLast(1).toIntOrNull()?.let { percentage ->
                                        val imgWidth = visibleWidth * percentage / 100
                                        imgSize = scaleImageToWidth(imgSize, imgWidth)
                                    }
                                } else {
                                    width.toIntOrNull()?.let { width ->
                                        imgSize = scaleImageToWidth(imgSize, width)
                                    }
                                }
                            }
                        }
                        if (style == null) {
                            style = if (shouldAutoInlineImage(imgSize.width, imgSize.height, contentPaintTextHeight)) {
                                "text"
                            } else {
                                imageStyle
                            }
                        }
                        if (start < matcher.start()) {
                            sb.append(text.subSequence(start, matcher.start()))
                        }
                        when (style) {
                            "TEXT" -> {
                                sb.append(reviewChar)
                                srcList.add(imgSrc)
                                clickList.add(click)
                            }
                            "text" -> {
                                sb.append(srcReplaceChar)
                                srcList.add(imgSrc)
                                clickList.add(click)
                            }
                            else -> {
                                val textBefore = sb.toString()
                                if (textBefore.isNotBlank()) {
                                    wordCount += textBefore.replace(noWordCountRegex, "").length
                                    setTypeText(
                                        book,
                                        sb.toString(),
                                        contentPaint,
                                        contentPaintTextHeight,
                                        contentPaintFontMetrics,
                                        "TEXT",
                                        isFirstLine = isFirstLine,
                                        srcList = srcList,
                                        clickList = clickList
                                    )
                                    sb.setLength(0)
                                    isFirstLine = false
                                }
                                setTypeImage(
                                    book,
                                    imgSrc,
                                    contentPaintTextHeight,
                                    style,
                                    imgSize,
                                    click
                                )
                                isSetTypedImage = true
                            }
                        }
                        start = matcher.end()
                    }
                }
                if (start < content.length) {
                    if (isSingleImageStyle && isSetTypedImage) {
                        isSetTypedImage = false
                        prepareNextPageIfNeed()
                    }
                    val textAfter = content.subSequence(start, content.length)
                    sb.append(textAfter)
                }
                text = sb.toString()
                if (text.isNotBlank()) {
                    wordCount += text.replace(noWordCountRegex,"").length
                    setTypeText(
                        book,
                        text,
                        contentPaint,
                        contentPaintTextHeight,
                        contentPaintFontMetrics,
                        "TEXT",
                        isFirstLine = isFirstLine,
                        srcList = srcList,
                        clickList = clickList
                    )
                }
            }
            pendingTextPage.lines.lastOrNull()?.let { line ->
                line.isParagraphEnd = true
                ChapterProvider.appendReviewColumnIfNeeded(
                    line,
                    chapterIndex = bookChapter.index,
                )
            }
            stringBuilder.append("\n")
        }
        if (saveChapterData) {
            val chapterWordCount = StringUtils.wordCountFormat(wordCount.toString())
            bookChapter.wordCount = chapterWordCount
            appDb.bookChapterDao.upWordCount(bookChapter.bookUrl, bookChapter.url, chapterWordCount)
        }
        val textPage = pendingTextPage
        val endPadding = 20.dpToPx()
        val durYPadding = durY + endPadding
        if (textPage.height < durYPadding) {
            textPage.height = durYPadding
        } else {
            textPage.height += endPadding
        }
        textPage.text = stringBuilder.toString()
        currentCoroutineContext().ensureActive()
        onPageCompleted()
        textChapter.paragraphItems = paragraphItems.build(
            textPages.lastOrNull()?.let { page ->
                page.lines.firstOrNull()?.chapterPosition?.plus(page.charSize)
            } ?: 0
        )
        onCompleted()
    }

    /**
     * 排版图片
     */
    private suspend fun setTypeImage(
        book: Book,
        src: String,
        textHeight: Float,
        imageStyle: String?,
        size: Size,
        click: String?,
        isTitle: Boolean = false,
        htmlSourcePosition: Int? = null,
    ) {
        if (size.width > 0 && size.height > 0) {
            prepareNextPageIfNeed(durY)
            var height = size.height
            var width = size.width
            when (imageStyle?.uppercase()) {
                Book.imgStyleFull -> {
                    width = visibleWidth
                    height = size.height * visibleWidth / size.width
                    if (pageAnim != PageAnim.scrollPageAnim && height > visibleHeight - durY) {
                        if (height > visibleHeight) {
                            width = width * visibleHeight / height
                            height = visibleHeight
                        }
                        prepareNextPageIfNeed(durY + height)
                    }
                }

                Book.imgStyleSingle -> {
                    width = visibleWidth
                    height = size.height * visibleWidth / size.width
                    if (height > visibleHeight) {
                        width = width * visibleHeight / height
                        height = visibleHeight
                    }
                    if (durY > 0f) {
                        prepareNextPageIfNeed()
                    }

                    // 图片竖直方向居中：调整 Y 坐标
                    if (height < visibleHeight) {
                        val adjustHeight = (visibleHeight - height) / 2f
                        durY = adjustHeight // 将 Y 坐标设置为居中位置
                    }
                }

                else -> {
                    if (size.width > visibleWidth) {
                        height = size.height * visibleWidth / size.width
                        width = visibleWidth
                    }
                    if (height > visibleHeight) {
                        width = width * visibleHeight / height
                        height = visibleHeight
                    }
                    prepareNextPageIfNeed(durY + height)
                }
            }
            val textLine = TextLine(
                isTitle = isTitle,
                isImage = true,
                reviewTitleOffset = reviewTitleOffset,
            )
            if (doublePage) {
                textLine.isLeftLine = absStartX < viewWidth / 2
            }
            textLine.text = " "
            textLine.lineTop = durY + paddingTop
            durY += height
            textLine.lineBottom = durY + paddingTop
            textLine.lineBase = textLine.lineBottom
            val (start, end) = if (visibleWidth > width) {
                when (imageStyle?.uppercase()) {
                    "RIGHT" -> Pair(visibleWidth - width, visibleWidth)
                    "LEFT" -> Pair(0f, width)
                    else -> {
                        val adjustWidth = (visibleWidth - width) / 2f
                        Pair(adjustWidth, adjustWidth + width)
                    }
                }
            } else {
                Pair(0f, width)
            }
            textLine.addColumn(
                ImageColumn(start = absStartX + start.toFloat(), end = absStartX + end.toFloat(), src = src, click = click)
            )
            calcTextLinePosition(textPages, textLine, stringBuilder.length)
            if (htmlSourcePosition != null) {
                paragraphItems.mapSourceImage(htmlSourcePosition, textLine.chapterPosition, click)
            } else {
                recordParagraphLine(textLine)
            }
            stringBuilder.append(" ") // 确保翻页时索引计算正确
            pendingTextPage.addLine(textLine)
        }
        durY += textHeight * paragraphSpacing / 10f
    }

    /**
     * 排版html样式
     */
    private suspend fun setTypeHtml(
        imageStyle: String?,
        book: Book,
        htmlContent: String,
    ) {
        val textViewTagHandler = TextViewTagHandler()
        val spanned = htmlContent.parseAsHtml(HtmlCompat.FROM_HTML_MODE_COMPACT, tagHandler = textViewTagHandler)
        recordHtmlSource(spanned)
        val chapterStart = chapterPosition()
        val layoutWidth = visibleWidth.coerceAtLeast(1)
        var measuredSpanned = highlightSpacing.withSpans(spanned, chapterStart)
        if (highlightSpacing.paragraphEdges.isNotEmpty()) {
            val padded = SpannableString(measuredSpanned)
            var start = 0
            while (start < spanned.length) {
                val end = spanned.indexOf('\n', start).let { if (it < 0) spanned.length else it + 1 }
                val (left, right) = highlightLineInsets(chapterStart + start, chapterStart + end)
                val inset = (left + right).coerceAtMost(layoutWidth - 1)
                if (inset > 0) padded.setSpan(LeadingMarginSpan.Standard(inset), start, end, Spanned.SPAN_PARAGRAPH)
                start = end
            }
            measuredSpanned = padded
        }
        val textPaint = contentPaint
        val textColor = ReadBookConfig.textColor
        if (textPaint.color != textColor) {
            textPaint.color = textColor
        }
        val staticLayout = if (atLeastApi28) {
            StaticLayout.Builder.obtain(measuredSpanned, 0, measuredSpanned.length, textPaint, layoutWidth)
                .setIncludePad(true)
                .setUseLineSpacingFromFallbacks(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            StaticLayout(
                measuredSpanned,
                textPaint,
                layoutWidth,
                Layout.Alignment.ALIGN_NORMAL,
                1f,
                0f,
                true
            )
        }
        val tempPaint = TextPaint(textPaint)
        val clusterWidths = FloatArray(spanned.length)
        textPaint.getTextWidths(spanned, 0, spanned.length, clusterWidths)
        for (lineIndex in 0 until staticLayout.lineCount) {
            val lineStart = staticLayout.getLineStart(lineIndex)
            val lineEnd = staticLayout.getLineEnd(lineIndex)
            val visibleLineEnd = staticLayout.getLineVisibleEnd(lineIndex)
            if (lineStart == lineEnd) { //这一行没有内容，跳过
                continue
            }
            val (leftInset, rightInset) = highlightLineInsets(chapterStart + lineStart, chapterStart + lineEnd)
            val width = (layoutWidth - leftInset - rightInset).coerceAtLeast(1)
            // The span reserves both edges; remove only its logical leading offset before placing the physical left edge.
            val leadingInset = if (staticLayout.getParagraphDirection(lineIndex) > 0) layoutWidth - width else 0
            val textLine = TextLine(
                isHtml = true,
                reviewTitleOffset = reviewTitleOffset,
            )
            val lineText = StringBuilder()
            val lineLeft = staticLayout.getLineLeft(lineIndex) -
                if (staticLayout.getParagraphAlignment(lineIndex) == Layout.Alignment.ALIGN_CENTER) leadingInset else 0
            val mLineTop = staticLayout.getLineTop(lineIndex).toFloat()
            val mLineBottom = staticLayout.getLineBottom(lineIndex).toFloat()
            val lineHeight = mLineBottom - mLineTop
            prepareNextPageIfNeed(durY + lineHeight)
            textLine.startX = absStartX + leftInset + lineLeft //x坐标
            if (doublePage) {
                textLine.isLeftLine = absStartX < viewWidth / 2
            }
            textLine.upTopBottom(durY, lineHeight, textPaint.fontMetrics) //y坐标
            if ((lineStart until lineEnd).any { highlightSpacing[chapterStart + it]?.textAscent != null }) {
                textLine.lineBase = textLine.lineTop + staticLayout.getLineBaseline(lineIndex) - mLineTop
            }

            val columns = mutableListOf<BaseColumn>()
            val inlineImages = arrayListOf<Pair<Int, ImageColumn>>()
            var charIndex = lineStart
            var nativeAdvanceShift = 0f
            while (charIndex < lineEnd) {
                var nextChar = charIndex + 1
                if (spanned.getSpans(charIndex, nextChar, ReplacementSpan::class.java).isEmpty()) {
                    // Keep the same shaped clusters as plain text, including on Android 6–9.
                    while (nextChar < lineEnd && clusterWidths[nextChar] == 0f &&
                        !isZeroWidthChar(spanned[nextChar]) && spanned[nextChar] != '\n' &&
                        spanned.getSpans(nextChar, nextChar + 1, ReplacementSpan::class.java).isEmpty()) nextChar++
                }
                val char = spanned.subSequence(charIndex, nextChar).toString()
                lineText.append(char)
                if (char == "\n") {
                    textLine.isParagraphEnd = true
                    durY += lineHeight * paragraphSpacing / 10f //段距
                    charIndex = nextChar
                    continue
                }
                val charX = staticLayout.getPrimaryHorizontal(charIndex) - leadingInset + nativeAdvanceShift
                val textSize = extractTextSize(spanned, charIndex, textPaint.textSize)
                val textColor = extractTextColor(spanned, charIndex)
                val linkUrl = extractLinkUrl(spanned, charIndex)
                val charRight = if (nextChar < lineEnd) {
                    staticLayout.getPrimaryHorizontal(nextChar) - leadingInset + nativeAdvanceShift
                } else if (char.isNotEmpty() && char.all(Char::isWhitespace)) {
                    val visibleRight = staticLayout.getPrimaryHorizontal(visibleLineEnd) -
                        leadingInset + nativeAdvanceShift
                    if (charIndex >= visibleLineEnd) charX else visibleRight
                } else {
                    tempPaint.textSize = textSize
                    val inset = highlightSpacing[chapterStart + charIndex]
                    val charWidth = (inset?.contentWidth ?: tempPaint.measureText(char)) +
                        (inset?.before ?: 0f) + (inset?.after ?: 0f)
                    charX + charWidth
                }
                val columnCount = columns.size
                var needAddText = true
                spanned.getSpans(charIndex, charIndex + 1, ImageSpan::class.java).firstOrNull()?.let { span -> //处理图片
                    val source = span.source ?: return@let
                    val urlMatcher = paramPattern.matcher(source)
                    if (urlMatcher.find()) {
                        val urlOptionStr = source.substring(urlMatcher.end())
                        val urlOption = GSON.fromJsonObject<Map<String, String>>(urlOptionStr).getOrNull() ?: return@let
                        var iStyle = urlOption["style"]
                        val width = urlOption["width"]
                        val click = urlOption["click"]
                        var imgSize = ImageProvider.getImageSize(book, source, ReadBook.bookSource)
                        width?.let {
                            if (width.endsWith("%")) {
                                width.dropLast(1).toIntOrNull()?.let { percentage ->
                                    val imgWidth = visibleWidth * percentage / 100
                                    imgSize = scaleImageToWidth(imgSize, imgWidth)
                                }
                            } else {
                                width.toIntOrNull()?.let { width ->
                                    imgSize = scaleImageToWidth(imgSize, width)
                                }
                            }
                        }
                        if (iStyle == null) {
                            iStyle = if (shouldAutoInlineImage(imgSize.width, imgSize.height, contentPaintTextHeight)) {
                                "text"
                            } else {
                                imageStyle
                            }
                        }
                        when (iStyle?.uppercase()) {
                            "TEXT" -> {
                                ImageProvider.cacheImage(book, source, ReadBook.bookSource)
                                val imageColumn = ImageColumn(
                                    start = absStartX + leftInset + charX,
                                    end = absStartX + leftInset + charRight,
                                    src = source,
                                    click = click
                                )
                                columns.add(imageColumn)
                                inlineImages.add(charIndex to imageColumn)
                            }
                            else -> {
                                setTypeImage(
                                    book,
                                    source,
                                    contentPaintTextHeight,
                                    iStyle,
                                    imgSize,
                                    click,
                                    htmlSourcePosition = charIndex,
                                )
                            }
                        }
                    } else {
                        val imgSize = ImageProvider.getImageSize(book, source, ReadBook.bookSource)
                        setTypeImage(
                            book,
                            source,
                            contentPaintTextHeight,
                            imageStyle,
                            imgSize,
                            null,
                            htmlSourcePosition = charIndex,
                        )
                    }
                    needAddText = false
                }
                spanned.getSpans(charIndex, charIndex + 1, ReplacementSpan::class.java).firstOrNull()?.let { _ -> //自定义标签
                    if (char == HR_PLACE_CHAR) {
                        columns.add(
                            TextHtmlColumn(
                                (absStartX + leftInset).toFloat(),
                                (absStartX + leftInset + width - paddingRight).toFloat(),
                                HR_PLACE_STR,
                                textSize,
                                textColor,
                                linkUrl
                            )
                        )
                        needAddText = false
                    }
                }
                if (needAddText) {
                    columns.add(
                        TextHtmlColumn(
                            absStartX + leftInset + charX,
                            absStartX + leftInset + charRight,
                            char,
                            textSize,
                            textColor,
                            linkUrl
                        )
                    )
                }
                for (index in columnCount until columns.size) {
                    applyHighlightSpacing(columns[index], textLine, chapterStart + charIndex,
                        isFirst = index == 0)
                    val column = columns[index]
                    val inset = highlightSpacing[chapterStart + charIndex]
                    if ((column is TextHtmlColumn || column is ImageColumn) && inset?.metricStyle == null) {
                        highlightSpacing.nativeHtmlWidths[chapterStart + charIndex]?.let { nativeWidth ->
                            column.end = column.start + nativeWidth
                        }
                    }
                    if (highlightSpacing.nativeHtmlWidths.isNotEmpty()) {
                        nativeAdvanceShift += column.end + (inset?.after ?: 0f) -
                            (absStartX + leftInset + charRight)
                    }
                }
                charIndex = nextChar
                if (charIndex == lineEnd && lineIndex == staticLayout.lineCount - 1) {
                    textLine.isParagraphEnd = true
                    durY += lineHeight * paragraphSpacing / 10f //段距
                }
            }
            textLine.text = lineText.toString()
            if (textFullJustify && !textLine.isParagraphEnd) {
                justifyHtmlLine(columns, textLine, width)
            } else {
                textLine.addColumns(columns)
            }
            calcTextLinePosition(textPages, textLine, stringBuilder.length)
            paragraphItems.mapSourceLine(lineStart, lineEnd, textLine.chapterPosition)
            inlineImages.forEach { (sourcePosition, imageColumn) ->
                paragraphItems.mapSourceImage(
                    sourcePosition,
                    textLine.chapterPosition + sourcePosition - lineStart,
                    imageColumn.click,
                )
            }
            stringBuilder.append(lineText)
            val textPage = pendingTextPage
            textPage.addLine(textLine)
            durY += lineHeight * lineSpacingExtra //行距
            if (textPage.height < durY) {
                textPage.height = durY
            }
        }
    }

    /**
     * 对HTML行进行两端对齐
     */
    private fun justifyHtmlLine(
        columns: MutableList<BaseColumn>,
        textLine: TextLine,
        lineWidth: Int
    ) {
        if (columns.isEmpty()) return
        // 计算当前行的总宽度
        val firstCol = columns.first()
        val lastCol = columns.last()
        val currentWidth = lastCol.end - firstCol.start +
            textLine.highlightLeadingSpace + textLine.highlightTrailingSpace
        // 计算剩余空间
        val residualWidth = lineWidth - currentWidth

        if (residualWidth <= 0) {
            textLine.addColumns(columns)
            return
        }

        // 统计空格数量
        val spaceCount = columns.count {
            (it as? TextBaseColumn)?.charData == " "
        }

        if (textLine.hasHighlightSpacing) {
            // Preserve the measured image/review slots while distributing only spare line width.
            val spaces = columns.dropLast(1).count { (it as? TextBaseColumn)?.charData == " " }
            val gapCount = if (spaceCount > 1) spaces else columns.lastIndex
            val increment = if (gapCount > 0) residualWidth / gapCount else 0f
            var shift = 0f
            columns.forEachIndexed { index, column ->
                column.start += shift
                column.end += shift
                if (index != columns.lastIndex &&
                    (spaceCount <= 1 || (column as? TextBaseColumn)?.charData == " ")) {
                    shift += increment
                }
                textLine.addColumn(column)
            }
            return
        }

        if (spaceCount > 1) {
            // 多个空格：调整空格间距
            val spaceIncrement = residualWidth / spaceCount
            textLine.wordSpacing = spaceIncrement

            // 重新计算字符位置
            var currentX = firstCol.start
            for (i in columns.indices) {
                val col = columns[i]
                val width = col.end - col.start

                if ((col as? TextBaseColumn)?.charData == " " && i != columns.lastIndex) {
                    // 空格，增加额外的间距
                    col.start = currentX
                    col.end = currentX + width + spaceIncrement
                    currentX = col.end
                } else {
                    // 非空格或最后一个字符
                    col.start = currentX
                    col.end = currentX + width
                    currentX = col.end
                }

                textLine.addColumn(col)
            }
        } else {
            // 没有或只有一个空格：调整字符间距
            val gapCount = columns.lastIndex
            if (gapCount > 0) {
                val charIncrement = residualWidth / gapCount
                var currentX = firstCol.start
                for (i in columns.indices) {
                    val col = columns[i]
                    val width = col.end - col.start

                    if (i != columns.lastIndex) {
                        // 非最后一个字符，增加额外的间距
                        col.start = currentX
                        // Keep image geometry intact; justification belongs after its slot.
                        col.end = currentX + width + if (col is ImageColumn) 0f else charIncrement
                        currentX += width + charIncrement
                    } else {
                        // 最后一个字符，不增加额外间距
                        col.start = currentX
                        col.end = currentX + width
                    }

                    textLine.addColumn(col)
                }
            } else {
                // 只有一个字符，不需要调整
                textLine.addColumns(columns)
            }
        }
    }

    private fun extractTextSize(spanned: Spanned, index: Int, defaultSize: Float): Float {
        val relativeSpans = spanned.getSpans(index, index + 1, RelativeSizeSpan::class.java)
        // 如果有 RelativeSizeSpan，基于基准大小计算
        relativeSpans.firstOrNull()?.let { span ->
            return defaultSize * span.sizeChange
        }
//        val sizeSpans = spanned.getSpans(index, index + 1, AbsoluteSizeSpan::class.java)
//        sizeSpans.firstOrNull()?.let { span ->
//            return span.size.toFloat()
//        }
        return defaultSize
    }

    private fun extractTextColor(spanned: Spanned, index: Int): Int? {
        val foregroundSpans = spanned.getSpans(index, index + 1, ForegroundColorSpan::class.java)
        return foregroundSpans.firstOrNull()?.foregroundColor
    }

    private fun extractLinkUrl(spanned: Spanned, index: Int): String? {
        // 检查URLSpan（超链接）
        val urlSpans = spanned.getSpans(index, index + 1, URLSpan::class.java)
        urlSpans.firstOrNull()?.let { span ->
            return span.url
        }
        return null
    }


    /**
     * 排版文字
     */
    @Suppress("DEPRECATION")
    private suspend fun setTypeText(
        book: Book,
        text: String,
        textPaint: TextPaint,
        textHeight: Float,
        fontMetrics: Paint.FontMetrics,
        imageStyle: String?,
        isTitle: Boolean = false,
        isTitleNumber: Boolean = false,
        isFirstLine: Boolean = true,
        emptyContent: Boolean = false,
        isVolumeTitle: Boolean = false,
        srcList: LinkedList<String>? = null,
        clickList: LinkedList<String?>?,
        tableRow: Boolean = false
    ) {
        val lineSpacing = if (isTitle && !isTitleNumber) {
            titleLineSpacingExtra
        } else {
            lineSpacingExtra
        }
        val widthsArray = allocateFloatArray(text.length)
        textPaint.getTextWidthsCompat(text, widthsArray, reviewCharWidth)
        val chapterStart = chapterPosition()
        // Compress the glyph advance before adding the separate capsule/icon space.
        val compressor = if (isTitle) null else punctuationCompressor
        val metricOverrides = if (highlightSpacing.hasTextMetrics) BooleanArray(text.length) {
            highlightSpacing[chapterStart + it]?.metricStyle != null
        } else null
        compressor?.beginParagraph(text, widthsArray, punctuationCompressMode, metricOverrides)
        val (leftInset, rightInset) = highlightLineInsets(chapterStart, chapterStart + text.length)
        val availableLineWidth = (visibleWidth - leftInset - rightInset).coerceAtLeast(1)
        val inlineImageWidths = resolveInlineImageSlotWidths(
            book = book,
            text = text,
            widthsArray = widthsArray,
            textHeight = textHeight,
            availableLineWidth = availableLineWidth,
            isTitle = isTitle,
            isFirstLine = isFirstLine,
            srcList = srcList,
            clickList = clickList,
        )
        for (index in text.indices) {
            highlightSpacing[chapterStart + index]?.let { inset ->
                widthsArray[index] = inset.contentWidth ?: widthsArray[index]
            }
        }
        // Only the punctuation glyph hangs into the indent; extra edge space stays in the line.
        val hangingWidth = hangingPunctuationWidth(text, widthsArray, isTitle, isFirstLine)
        for (index in text.indices) {
            highlightSpacing[chapterStart + index]?.let { widthsArray[index] += it.before + it.after }
        }
        val measuredText = highlightSpacing.withSpans(text, chapterStart)
            .let { if (useZhLayout) it else applyInlineImageWidthSpans(it, inlineImageWidths, widthsArray) }
        val usesRightTitleReviewInset =
            isTitle && rightTitleMayHaveReview && !emptyContent && !isVolumeTitle &&
            imageStyle?.uppercase() != Book.imgStyleSingle &&
            text.indices.none { highlightSpacing[chapterStart + it]?.reviewGap != null }
        // 章评统计异步返回时先稳定换行，出现图标后只平移标题列。
        val textLayoutWidth = if (usesRightTitleReviewInset) {
            (availableLineWidth - rightTitleReviewInset).toInt().coerceAtLeast(1)
        } else {
            availableLineWidth
        }
        val layout = if (useZhLayout) {
            val (words, widths) = measureTextSplit(text, widthsArray)
            val indentSize = if (isFirstLine) paragraphIndent.length else 0
            ZhLayout(text, textPaint, textLayoutWidth, words, widths, indentSize, hangingWidth)
        } else if (hangingWidth > 0f) {
            //悬挂标点不占行宽,首行放宽后其余行缩回版心
            val layoutWidth = HangingLineWidth.layoutWidth(textLayoutWidth, hangingWidth)
            StaticLayout.Builder
                .obtain(measuredText, 0, measuredText.length, textPaint, layoutWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 0f)
                .setIncludePad(true)
                .setIndents(null, HangingLineWidth.rightIndents(textLayoutWidth, layoutWidth))
                .build()
        } else {
            StaticLayout(measuredText, textPaint, textLayoutWidth, Layout.Alignment.ALIGN_NORMAL, 0f, 0f, true)
        }
        val lineMetrics = if (!highlightSpacing.hasTextMetrics) List(layout.lineCount) { fontMetrics }
        else (0 until layout.lineCount).map { line ->
            var minAscent = fontMetrics.ascent
            var maxDescent = fontMetrics.descent
            for (index in layout.getLineStart(line) until layout.getLineEnd(line)) {
                highlightSpacing[chapterStart + index]?.let { inset ->
                    minAscent = minOf(minAscent, inset.textAscent ?: minAscent)
                    maxDescent = maxOf(maxDescent, inset.textDescent ?: maxDescent)
                }
            }
            if (minAscent == fontMetrics.ascent && maxDescent == fontMetrics.descent) fontMetrics
            else Paint.FontMetrics().apply {
                ascent = minAscent
                descent = maxDescent
                top = minOf(fontMetrics.top, minAscent)
                bottom = maxOf(fontMetrics.bottom, maxDescent)
                leading = fontMetrics.leading
            }
        }
        val lineHeights = lineMetrics.map {
            if (it === fontMetrics) textHeight
            else textHeight + fontMetrics.ascent - it.ascent + it.descent - fontMetrics.descent
        }
        val layoutHeight = if (isTitle && !isTitleNumber) {
            if (layout.lineCount == 0) {
                0f
            } else {
                if (!highlightSpacing.hasTextMetrics) textHeight * (1f + (layout.lineCount - 1) * lineSpacing)
                else lineHeights.sum() * lineSpacing + lineHeights.last() * (1f - lineSpacing)
            }
        } else {
            if (!highlightSpacing.hasTextMetrics) layout.lineCount * textHeight else lineHeights.sum()
        }
        durY = when {
            //标题y轴居中
            emptyContent && textPages.isEmpty() -> {
                val textPage = pendingTextPage
                if (textPage.lineSize == 0) {
                    val ty = (visibleHeight - layoutHeight) / 2
                    if (ty > titleTopSpacing) ty else titleTopSpacing.toFloat()
                } else {
                    var textLayoutHeight = layoutHeight
                    val fistLine = textPage.getLine(0)
                    if (fistLine.lineTop < textLayoutHeight + titleTopSpacing) {
                        textLayoutHeight = fistLine.lineTop - titleTopSpacing
                    }
                    textPage.lines.forEach {
                        it.lineTop -= textLayoutHeight
                        it.lineBase -= textLayoutHeight
                        it.lineBottom -= textLayoutHeight
                    }
                    durY - textLayoutHeight
                }
            }

            isTitle && textPages.isEmpty() && pendingTextPage.lines.isEmpty() -> {
                when (imageStyle?.uppercase()) {
                    Book.imgStyleSingle -> {
                        val ty = (visibleHeight - layoutHeight) / 2
                        if (ty > titleTopSpacing) ty else titleTopSpacing.toFloat()
                    }

                    else -> durY + titleTopSpacing
                }
            }

            else -> durY
        }
        for (lineIndex in 0 until layout.lineCount) {
            val textLine = TextLine(
                isTitle = isTitle,
                isTitleNumber = isTitleNumber,
                isTableRow = tableRow,
                reviewTitleOffset = reviewTitleOffset,
                reviewTrailingInset = if (usesRightTitleReviewInset) {
                    rightTitleReviewInset
                } else {
                    0f
                },
                reviewTrailingPadding = paddingRight.toFloat()
                    .takeIf { usesRightTitleReviewInset },
                isReviewTrailingInsetApplied = usesRightTitleReviewInset && rightTitleHasReview,
            )
            val lineHeight = lineHeights[lineIndex]
            prepareNextPageIfNeed(durY + lineHeight)
            val lineStart = layout.getLineStart(lineIndex)
            val lineEnd = layout.getLineEnd(lineIndex)
            textLine.chapterPosition = chapterStart + lineStart
            val lineText = text.substring(lineStart, lineEnd)
            val (words, widths) = measureTextSplit(lineText, widthsArray, lineStart)
            val lineIndentWidth = if (lineIndex == 0 && isFirstLine && !isTitle) {
                if (textFullJustify) {
                    paragraphIndent.length * indentCharWidth
                } else {
                    widths.take(paragraphIndent.length).fastSum()
                }
            } else {
                0f
            }
            // The indent already protects a first-line pill from the page edge.
            val lineLeftInset = if (lineIndentWidth > 0f) 0 else leftInset
            val lineAvailableWidth = if (lineLeftInset != leftInset) {
                (visibleWidth - lineLeftInset - rightInset).coerceAtLeast(1)
            } else {
                availableLineWidth
            }
            val lineStartX = absStartX + lineLeftInset
            if (
                punctuationCompressMode.compressLineEnd &&
                lineIndex < layout.lineCount - 1
            ) {
                //末行的行尾就是段尾,压了只会让右边界无故缩进
                compressor?.compressLineEnd(words, widths, lineStart)
            }
            //挤压过的列窄于字宽,整行一次性绘制会按原字宽排字,须退回逐列绘制
            val drawOffsets = compressor?.lineDrawOffsets(words, lineStart)
            if (drawOffsets != null) {
                textLine.compressedPunctuation = true
            }
            val desiredWidth = widths.fastSum()
            textLine.text = lineText
            val titleStartX = when {
                !isTitle -> null
                emptyContent || isVolumeTitle ||
                        imageStyle?.uppercase() == Book.imgStyleSingle -> {
                    (availableLineWidth - desiredWidth) / 2
                }
                isMiddleTitle -> (availableLineWidth - desiredWidth) / 2
                isRightTitle -> {
                    val trailingInset = if (textLine.isReviewTrailingInsetApplied) {
                        textLine.reviewTrailingInset
                    } else {
                        0f
                    }
                    (availableLineWidth - desiredWidth - trailingInset).coerceAtLeast(0f)
                }
                else -> null
            }
            when (lineIndex) {
                0 if layout.lineCount > 1 && !isTitle && isFirstLine -> {
                    //多行的第一行 非标题
                    addCharsToLineFirst(
                        book, lineStartX, textLine, words, textPaint,
                        desiredWidth, widths, srcList, clickList, hangingWidth, drawOffsets,
                        lineAvailableWidth
                    )
                }
                layout.lineCount - 1 -> {
                    //最后一行、单行
                    addCharsToLineNatural(
                        book, lineStartX, textLine, words,
                        titleStartX ?: 0f, !isTitle && lineIndex == 0 && isFirstLine,
                        widths, srcList, clickList,
                        if (lineIndex == 0) hangingWidth else 0f, drawOffsets, lineAvailableWidth
                    )
                }
                else -> {
                    if (titleStartX != null) {
                        addCharsToLineNatural(
                            book, lineStartX, textLine, words,
                            titleStartX, false, widths, srcList, clickList, lineWidth = lineAvailableWidth
                        )
                    } else {
                        //中间行
                        addCharsToLineMiddle(
                            book, lineStartX, textLine, words, textPaint,
                            desiredWidth, 0f, widths, srcList, clickList, drawOffsets, lineAvailableWidth
                        )
                    }
                }
            }
            if (doublePage) {
                textLine.isLeftLine = absStartX < viewWidth / 2
            }
            calcTextLinePosition(textPages, textLine, stringBuilder.length)
            recordParagraphLine(textLine)
            stringBuilder.append(lineText)
            textLine.upTopBottom(durY, lineHeight, lineMetrics[lineIndex])
            val textPage = pendingTextPage
            textPage.addLine(textLine)
            durY += lineHeight * lineSpacing
            if (textPage.height < durY) {
                textPage.height = durY
            }
        }
        durY += (lineHeights.lastOrNull() ?: textHeight) * paragraphSpacing / 10f
    }

    /**
     * Keep each row together. Lines are stored in reading order (cell first, then line),
     * so selection, speech and search use the same positions as the chapter text.
     * Fall back to the ordinary text path before mutating the page if the row won't fit.
     */
    private suspend fun setTypeTableRow(
        text: String, row: LocalBookTable.Row, indent: Int, newPage: Boolean
    ): Boolean {
        val width = visibleWidth.toFloat() / row.cells.size
        val padding = contentPaint.textSize / 4f
        val pitch = contentPaintTextHeight * lineSpacingExtra.coerceAtLeast(1.2f)
        if (width < contentPaint.textSize * 3) return false
        val start = chapterPosition()
        if (!highlightSpacing.isEmpty && (highlightSpacing.edgePadding(start, start + text.length) > 0 ||
                text.indices.any { highlightSpacing[start + it] != null })) return false

        val separator = text[indent].toString()
        val cells = row.cells.mapIndexed { index, value ->
            val lines = arrayListOf<TextLine>()
            var x = padding
            fun newLine() = TextLine(
                isHtml = true, isTableRow = true, reviewTitleOffset = reviewTitleOffset
            ).also {
                lines.add(it)
                x = padding
            }
            var line = newLine()
            // Keep the cache delimiters in the logical text, with no drawn advance.
            if (index == 0) repeat(indent) {
                line.addColumn(TextColumn(x, x, text[it].toString(), isParagraphIndent = true))
            }
            line.addColumn(TextColumn(x, x, separator))
            if (value.isNotEmpty()) {
                val advances = allocateFloatArray(value.length)
                contentPaint.getTextWidthsCompat(value, advances, reviewCharWidth)
                val (words, widths) = measureTextSplit(value, advances)
                for (i in words.indices) {
                    val advance = widths[i]
                    if (advance > width - 2 * padding) return false
                    if (x + advance > width - padding) {
                        if ((lines.size + 1) * pitch > visibleHeight / 2f) return false
                        line = newLine()
                    }
                    line.addColumn(TextColumn(x, x + advance, words[i]))
                    x += advance
                }
            }
            if (index == row.cells.lastIndex) line.addColumn(TextColumn(x, x, separator))
            lines
        }
        val height = cells.maxOf { it.size } * pitch
        if (height > visibleHeight / 2f) return false
        prepareNextPageIfNeed(if (newPage) -1f else durY + height)
        cells.forEachIndexed { index, lines ->
            val left = absStartX + index * width
            lines.forEachIndexed { y, line ->
                line.tableCell = TextLine.TableCell(left, left + width, row.header, if (y == 0) height else 0f)
                line.startX = left + padding
                line.isLeftLine = !doublePage || absStartX < viewWidth / 2
                line.text = buildString {
                    for (column in line.columns) {
                        column.start += left
                        column.end += left
                        append((column as TextColumn).charData)
                    }
                }
                calcTextLinePosition(textPages, line, stringBuilder.length)
                recordParagraphLine(line)
                stringBuilder.append(line.text)
                line.upTopBottom(durY + y * pitch, pitch, contentPaintFontMetrics)
                line.lineBase -= (pitch - contentPaintTextHeight) / 2
                pendingTextPage.addLine(line)
            }
        }
        durY += height
        pendingTextPage.height = maxOf(pendingTextPage.height, durY)
        return true
    }

    private fun recordParagraphLine(line: TextLine) {
        var position = line.chapterPosition
        var textStart = position
        val text = StringBuilder()
        fun flushText() {
            paragraphItems.appendText(text.toString(), textStart)
            text.setLength(0)
        }
        for (column in line.columns) {
            when (column) {
                is TextBaseColumn -> {
                    text.append(column.charData)
                    position += column.charData.length
                }
                is ImageColumn -> {
                    flushText()
                    paragraphItems.appendImage(column.src, column.click, position)
                    position++
                    textStart = position
                }
            }
        }
        flushText()
    }

    private fun recordHtmlSource(spanned: Spanned) {
        var textStart = 0
        var position = 0
        while (position < spanned.length) {
            val image = spanned.getSpans(position, position + 1, ImageSpan::class.java)
                .firstOrNull { it.source != null }
            if (image != null) {
                paragraphItems.addSourceText(textStart, position, spanned.subSequence(textStart, position))
                val imageEnd = spanned.getSpanEnd(image).coerceAtLeast(position + 1)
                    .coerceAtMost(spanned.length)
                paragraphItems.addSourceImage(position, imageEnd, image.source!!)
                position = imageEnd
                textStart = position
            } else if (spanned[position] == '\n') {
                paragraphItems.addSourceText(textStart, position, spanned.subSequence(textStart, position))
                position++
                textStart = position
            } else {
                position++
            }
        }
        paragraphItems.addSourceText(textStart, position, spanned.subSequence(textStart, position))
    }

    private fun calcTextLinePosition(
        textPages: MutableList<TextPage>,
        textLine: TextLine,
        sbLength: Int
    ) {
        val lastLine = pendingTextPage.lines.lastOrNull { it.paragraphNum > 0 }
            ?: textPages.lastOrNull()?.lines?.lastOrNull { it.paragraphNum > 0 }
        val paragraphNum = when {
            lastLine == null -> 1
            lastLine.isParagraphEnd -> lastLine.paragraphNum + 1
            else -> lastLine.paragraphNum
        }
        textLine.paragraphNum = paragraphNum
        val chapterPosition = textPages.lastOrNull { it.lines.isNotEmpty() }?.let { page ->
            page.chapterPosition + page.text.length
        } ?: 0
        textLine.chapterPosition = chapterPosition + sbLength
        textLine.pagePosition = sbLength
    }

    /**
     * 计算段首标点悬挂宽度,不悬挂时返回0
     */
    private fun hangingPunctuationWidth(
        text: String,
        widthsArray: FloatArray,
        isTitle: Boolean,
        isFirstLine: Boolean
    ): Float {
        if (!hangingPunctuation || isTitle || !isFirstLine) return 0f
        if (!HangingPunctuationRule.shouldHang(text, paragraphIndent)) return 0f
        return LineColumnLayout.hangingWidth(widthsArray, paragraphIndent.length, indentCharWidth)
    }

    /**
     * 有缩进,两端对齐
     */
    private suspend fun addCharsToLineFirst(
        book: Book,
        absStartX: Int,
        textLine: TextLine,
        words: List<String>,
        textPaint: TextPaint,
        /**自然排版长度**/
        desiredWidth: Float,
        textWidths: List<Float>,
        srcList: LinkedList<String>?,
        clickList: LinkedList<String?>?,
        hangingWidth: Float,
        /**挤压过的标点在列内的绘制偏移,与 words 同下标*/
        drawOffsets: FloatArray?,
        lineWidth: Int = visibleWidth,
    ) {
        if (!textFullJustify) {
            addCharsToLineNatural(
                book, absStartX, textLine, words,
                0f, true, textWidths, srcList, clickList, hangingWidth, drawOffsets, lineWidth
            )
            return
        }
        textLine.indentSize = paragraphIndent.length
        val wordStart = LineColumnLayout.justifiedFirst(
            words, textWidths, lineWidth.toFloat(), desiredWidth,
            paragraphIndent.length, indentCharWidth, hangingWidth,
            hangingPadding = highlightSpacing[textLine.chapterPosition + paragraphIndent.length]
                ?.let { it.before + it.after } ?: 0f,
            onIndentWidth = { textLine.indentWidth = it },
            onJustify = { startX, gap, isWordSpacing ->
                applyJustify(textLine, textPaint, absStartX, startX, gap, isWordSpacing)
            }
        ) { index, xStart, xEnd, kind ->
            if (kind == LineColumnLayout.kindIndent) {
                textLine.addColumn(
                    TextColumn(
                        charData = ChapterProvider.indentChar,
                        start = absStartX + xStart,
                        end = absStartX + xEnd,
                        isParagraphIndent = true
                    )
                )
            } else {
                if (kind == LineColumnLayout.kindHanging) {
                    textLine.hangingPunctuation = true
                }
                addCharToLine(
                    book, absStartX, textLine, words[index], drawOffsets?.get(index) ?: 0f,
                    xStart, xEnd, index + 1 == words.size, srcList, clickList
                )
            }
        }
        if (words.size > wordStart) {
            exceed(absStartX, textLine, words.subList(wordStart, words.size), lineWidth)
        }
    }

    /**
     * 两端对齐的行内间距
     */
    private fun applyJustify(
        textLine: TextLine,
        textPaint: TextPaint,
        absStartX: Int,
        startX: Float,
        gap: Float,
        isWordSpacing: Boolean
    ) {
        textLine.startX = absStartX + startX
        if (isWordSpacing) {
            textLine.wordSpacing = gap
        } else {
            textLine.extraLetterSpacingOffsetX = -gap / 2
            textLine.extraLetterSpacing = gap / textPaint.textSize
        }
    }

    /**
     * 无缩进,两端对齐
     */
    private suspend fun addCharsToLineMiddle(
        book: Book,
        absStartX: Int,
        textLine: TextLine,
        words: List<String>,
        textPaint: TextPaint,
        /**自然排版长度**/
        desiredWidth: Float,
        /**起始x坐标**/
        startX: Float,
        textWidths: List<Float>,
        srcList: LinkedList<String>?,
        clickList: LinkedList<String?>?,
        /**挤压过的标点在列内的绘制偏移,与 words 同下标*/
        drawOffsets: FloatArray?,
        lineWidth: Int = visibleWidth,
    ) {
        if (!textFullJustify) {
            addCharsToLineNatural(
                book, absStartX, textLine, words,
                startX, false, textWidths, srcList,
                clickList, drawOffsets = drawOffsets, lineWidth = lineWidth
            )
            return
        }
        LineColumnLayout.justified(
            words, textWidths, lineWidth.toFloat(), desiredWidth, startX,
            onJustify = { x, gap, isWordSpacing ->
                applyJustify(textLine, textPaint, absStartX, x, gap, isWordSpacing)
            }
        ) { index, xStart, xEnd, _ ->
            addCharToLine(
                book, absStartX, textLine, words[index], drawOffsets?.get(index) ?: 0f,
                xStart, xEnd, index + 1 == words.size, srcList,
                clickList
            )
        }
        exceed(absStartX, textLine, words, lineWidth)
    }

    /**
     * 自然排列
     */
    private suspend fun addCharsToLineNatural(
        book: Book,
        absStartX: Int,
        textLine: TextLine,
        words: List<String>,
        startX: Float,
        hasIndent: Boolean,
        textWidths: List<Float>,
        srcList: LinkedList<String>?,
        clickList: LinkedList<String?>?,
        hangingWidth: Float = 0f,
        /**挤压过的标点在列内的绘制偏移,与 words 同下标*/
        drawOffsets: FloatArray? = null,
        lineWidth: Int = visibleWidth,
    ) {
        textLine.startX = absStartX + startX
        LineColumnLayout.natural(
            textWidths, startX, hasIndent, paragraphIndent.length, hangingWidth,
            hangingPadding = highlightSpacing[textLine.chapterPosition + paragraphIndent.length]
                ?.let { it.before + it.after } ?: 0f,
            onIndentWidth = { textLine.indentWidth = it }
        ) { index, xStart, xEnd, kind ->
            if (kind == LineColumnLayout.kindHanging) {
                //段首标点悬挂到缩进内,正文首字与其他段落对齐
                textLine.hangingPunctuation = true
            }
            addCharToLine(
                book, absStartX, textLine, words[index], drawOffsets?.get(index) ?: 0f,
                xStart, xEnd, index + 1 == words.size, srcList, clickList,
                isParagraphIndent = kind == LineColumnLayout.kindIndent
            )
        }
        exceed(absStartX, textLine, words, lineWidth)
    }

    /**
     * 添加字符
     */
    private suspend fun addCharToLine(
        book: Book,
        absStartX: Int,
        textLine: TextLine,
        char: String,
        /**挤压过的标点在列内的绘制偏移*/
        drawOffset: Float,
        xStart: Float,
        xEnd: Float,
        isLineEnd: Boolean,
        srcList: LinkedList<String>?,
        clickList: LinkedList<String?>?,
        isParagraphIndent: Boolean = false
    ) {
        val column = when {
            !srcList.isNullOrEmpty() && (char == srcReplaceStr || char == reviewStr) -> {
                val src = srcList.removeFirst()
                val click = clickList?.removeFirst()
                ImageProvider.cacheImage(book, src, ReadBook.bookSource)
                ImageColumn(
                    start = absStartX + xStart,
                    end = absStartX + xEnd,
                    src = src,
                    click = click
                )
            }
//            isLineEnd && char == ChapterProvider.reviewChar -> {
//                ReviewColumn(
//                    start = absStartX + xStart,
//                    end = absStartX + xEnd,
//                    count = 10
//                )
//            }

            else -> {
                TextColumn(
                    start = absStartX + xStart,
                    end = absStartX + xEnd,
                    charData = char,
                    drawOffset = drawOffset,
                    isParagraphIndent = isParagraphIndent
                )
            }
        }
        applyHighlightSpacing(column, textLine,
            textLine.chapterPosition + textLine.columns.sumOf { it.positionLength })
        textLine.addColumn(column)
    }

    /**
     * 超出边界处理
     */
    private fun exceed(absStartX: Int, textLine: TextLine, words: List<String>, lineWidth: Int) {
        var size = words.size
        if (size < 2) return
        val visibleEnd = absStartX + lineWidth
        val columns = textLine.columns
        var offset = 0
        val endColumn = if (words.last() == " ") {
            size--
            offset++
            columns[columns.lastIndex - 1]
        } else {
            columns.last()
        }
        val explicitPadding = highlightSpacing.hasExplicitPadding(textLine.chapterPosition,
            textLine.chapterPosition + textLine.charSize)
        val endX = if (explicitPadding) endColumn.end else endColumn.end.roundToInt().toFloat()
        if (endX > visibleEnd) {
            textLine.exceed = true
            // Native line breaking can omit edge letter spacing. Keep the fractional
            // correction: integer division leaves small overflows completely unchanged.
            val cc = if (explicitPadding) (endX - visibleEnd) / size
                else ((endX.toInt() - visibleEnd) / size).toFloat()
            for (i in 0..<size) {
                textLine.getColumnReverseAt(i, offset).let {
                    val py = cc * (size - i)
                    it.start -= py
                    it.end -= py
                }
            }
        }
    }

    private suspend fun prepareNextPageIfNeed(requestHeight: Float = -1f) {
        if (requestHeight > visibleHeight || requestHeight == -1f) {
            val textPage = pendingTextPage
            // 双页的 durY 不正确，可能会小于实际高度
            if (textPage.height < durY) {
                textPage.height = durY
            }
            if (doublePage && absStartX < viewWidth / 2) {
                //当前页面左列结束
                textPage.leftLineSize = textPage.lineSize
                absStartX = viewWidth / 2 + paddingLeft
            } else {
                //当前页面结束,设置各种值
                if (textPage.leftLineSize == 0) {
                    textPage.leftLineSize = textPage.lineSize
                }
                textPage.text = stringBuilder.toString()
                currentCoroutineContext().ensureActive()
                onPageCompleted()
                //新建页面
                pendingTextPage = TextPage()
                stringBuilder.clear()
                absStartX = paddingLeft
            }
            durY = 0f
        }
    }

    private fun allocateFloatArray(size: Int): FloatArray {
        if (size > floatArray.size) {
            floatArray = FloatArray(size)
        }
        return floatArray
    }

    private fun measureTextSplit(
        text: String,
        widthsArray: FloatArray,
        start: Int = 0
    ): Pair<ArrayList<String>, ArrayList<Float>> {
        val length = text.length
        var clusterCount = 0
        for (i in start..<start + length) {
            if (widthsArray[i] > 0) clusterCount++
        }
        val widths = ArrayList<Float>(clusterCount)
        val stringList = ArrayList<String>(clusterCount)
        var i = 0
        while (i < length) {
            val clusterBaseIndex = i++
            widths.add(widthsArray[start + clusterBaseIndex])
            while (i < length && widthsArray[start + i] == 0f && !isZeroWidthChar(text[i])) {
                i++
            }
            stringList.add(text.substring(clusterBaseIndex, i))
        }
        return stringList to widths
    }

    private fun isZeroWidthChar(char: Char): Boolean {
        val code = char.code
        // ZWJ stays in its glyph cluster; drawing the following emoji separately creates overlap.
        return code == 8203 || code == 8204 || code == 8288
    }

    private fun scaleImageToWidth(imgSize: Size, targetWidth: Int): Size {
        val (scaledWidth, scaledHeight) = scaleImageDimensionsToWidth(
            imgSize.width,
            imgSize.height,
            targetWidth,
        )
        return Size(scaledWidth, scaledHeight)
    }

    private suspend fun resolveInlineImageSlotWidths(
        book: Book,
        text: String,
        widthsArray: FloatArray,
        textHeight: Float,
        availableLineWidth: Int,
        isTitle: Boolean,
        isFirstLine: Boolean,
        srcList: LinkedList<String>?,
        clickList: LinkedList<String?>?,
    ): Map<Int, Float> {
        if (srcList.isNullOrEmpty()) return emptyMap()
        if (text.indexOf(srcReplaceChar) < 0 && text.indexOf(reviewChar) < 0) return emptyMap()
        val srcIterator = srcList.iterator()
        val clickIterator = clickList?.iterator()
        val indentWidth = if (!isTitle && isFirstLine) {
            paragraphIndent.length * indentCharWidth
        } else {
            0f
        }
        val maxFirstLineWidth = (availableLineWidth - indentWidth).coerceAtLeast(1f)
        val resolved = linkedMapOf<Int, Float>()
        for (index in text.indices) {
            val ch = text[index]
            if (ch != srcReplaceChar && ch != reviewChar) continue
            if (!srcIterator.hasNext()) break
            val src = srcIterator.next()
            val click = if (clickIterator != null && clickIterator.hasNext()) {
                clickIterator.next()
            } else {
                null
            }
            if (ch != srcReplaceChar || parseImageReviewOption(src, click) != null) {
                continue
            }
            var imgSize = ImageProvider.getImageSize(book, src, ReadBook.bookSource)
            var explicitTextStyle = false
            val urlMatcher = paramPattern.matcher(src)
            if (urlMatcher.find()) {
                val urlOptionStr = src.substring(urlMatcher.end())
                GSON.fromJsonObject<Map<String, String>>(urlOptionStr).getOrNull()?.let { map ->
                    explicitTextStyle = map["style"] == "text"
                    map["width"]?.let { widthValue ->
                        if (widthValue.endsWith("%")) {
                            widthValue.dropLast(1).toIntOrNull()?.let { percentage ->
                                val imgWidth = visibleWidth * percentage / 100
                                imgSize = scaleImageToWidth(imgSize, imgWidth)
                            }
                        } else {
                            widthValue.toIntOrNull()?.let { width ->
                                imgSize = scaleImageToWidth(imgSize, width)
                            }
                        }
                    }
                }
            }
            val maxSlotWidth = if (index == paragraphIndent.length && !isTitle && isFirstLine) {
                maxFirstLineWidth
            } else {
                availableLineWidth.toFloat()
            }
            val slotWidth = calculateInlineImageSlotWidth(
                imgWidth = imgSize.width,
                imgHeight = imgSize.height,
                defaultGlyphWidth = widthsArray[index],
                lineTextHeight = textHeight,
                maxLineWidth = maxSlotWidth,
                explicitTextStyle = explicitTextStyle,
            )
            widthsArray[index] = slotWidth
            resolved[index] = slotWidth
        }
        return resolved
    }

    private fun applyInlineImageWidthSpans(
        measuredText: CharSequence,
        inlineImageWidths: Map<Int, Float>,
        widthsArray: FloatArray,
    ): CharSequence {
        if (inlineImageWidths.isEmpty()) return measuredText
        return SpannableString(measuredText).apply {
            inlineImageWidths.keys.forEach { index ->
                if (index !in 0 until length) return@forEach
                getSpans(index, index + 1, ReplacementSpan::class.java).forEach(::removeSpan)
                setSpan(
                    InlineImageWidthSpan(widthsArray[index]),
                    index,
                    index + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }

    private class InlineImageWidthSpan(private val widthPx: Float) : ReplacementSpan() {
        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int {
            if (fm != null) {
                paint.getFontMetricsInt(fm)
            }
            return ceil(widthPx).toInt().coerceAtLeast(1)
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint,
        ) = Unit
    }

}

internal const val MAX_AUTO_INLINE_HEIGHT_RATIO = 1.35f

internal fun scaleImageDimensionsToWidth(
    sourceWidth: Int,
    sourceHeight: Int,
    targetWidth: Int,
): Pair<Int, Int> {
    if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0) {
        return sourceWidth to sourceHeight
    }
    val scaledHeight = (sourceHeight.toLong() * targetWidth / sourceWidth)
        .toInt()
        .coerceAtLeast(1)
    return targetWidth to scaledHeight
}

internal fun shouldAutoInlineImage(
    imgWidth: Int,
    imgHeight: Int,
    lineTextHeight: Float,
): Boolean {
    if (imgWidth !in 1 until 80 || imgHeight !in 1 until 80) return false
    if (lineTextHeight > 0f && imgHeight > lineTextHeight * MAX_AUTO_INLINE_HEIGHT_RATIO) {
        return false
    }
    return true
}

internal fun calculateInlineImageSlotWidth(
    imgWidth: Int,
    imgHeight: Int,
    defaultGlyphWidth: Float,
    lineTextHeight: Float,
    maxLineWidth: Float,
    explicitTextStyle: Boolean = false,
): Float {
    val safeMaxWidth = maxLineWidth.coerceAtLeast(1f)
    val fallbackWidth = defaultGlyphWidth.coerceIn(1f, safeMaxWidth)
    if (imgWidth <= 0 || imgHeight <= 0) return fallbackWidth
    val maxInlineHeight = when {
        lineTextHeight <= 0f -> imgHeight.toFloat()
        explicitTextStyle && imgWidth <= imgHeight -> minOf(defaultGlyphWidth, lineTextHeight)
            .takeIf { it > 0f } ?: lineTextHeight
        else -> lineTextHeight * MAX_AUTO_INLINE_HEIGHT_RATIO
    }
    val targetHeight = minOf(imgHeight.toFloat(), maxInlineHeight)
    val desiredWidth = imgWidth.toFloat() * (targetHeight / imgHeight.toFloat())
    return desiredWidth.coerceIn(1f, safeMaxWidth)
}

/**
 * 段首标点悬挂规则
 * 段落以缩进+起始引号开头时,引号悬挂于缩进内,使正文首字与其他段落对齐
 */
internal object HangingPunctuationRule {

    private const val hangingChars = "“‘「『﹁﹃\"'"

    fun isHangingChar(char: Char): Boolean {
        return hangingChars.indexOf(char) >= 0
    }

    fun shouldHang(text: String, indent: String): Boolean {
        if (indent.isEmpty()) return false
        if (text.length <= indent.length) return false
        if (!text.startsWith(indent)) return false
        if (!isHangingChar(text[indent.length])) return false
        //排版逐字从左往右累加坐标,右向段落的段首在右侧,悬挂会落在错误的一边
        return !isRightToLeft(text, indent.length + 1)
    }

    /**
     * 段落的首个强方向字符是否为右向,中性字符(数字/标点/空白)继续往后找
     */
    fun isRightToLeft(text: String, start: Int): Boolean {
        var index = start
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            when (Character.getDirectionality(codePoint)) {
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
                Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            }
            index += Character.charCount(codePoint)
        }
        return false
    }
}
