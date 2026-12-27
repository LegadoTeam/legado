package io.legado.app.model.localBook

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.utils.FileUtils
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.encodeURI
import io.legado.app.utils.isXml
import io.legado.app.utils.printOnDebug
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.domain.Resource
import me.ag2s.epublib.domain.TOCReference
import me.ag2s.epublib.epub.EpubReader
import me.ag2s.epublib.util.zip.AndroidZipFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import org.jsoup.select.Elements
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.Charset

class EpubFile(var book: Book) : AutoCloseable {

    companion object : BaseLocalBookParse {
        private val cache = CloseableCache<EpubFile>()
        private val cssRuleRegex = "([^{}]+)\\{([^{}]*)\\}".toRegex()
        private val bgImageRegex =
            "background-image\\s*:\\s*url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)".toRegex(
                RegexOption.IGNORE_CASE
            )

        @Synchronized
        private fun getEFile(book: Book): EpubFile {
            return cache.getOrCreate(
                matches = { it.openedBookUrl == book.bookUrl },
                create = { EpubFile(book) },
            ).also { it.book = book }
        }

        @Synchronized
        override fun getChapterList(book: Book): ArrayList<BookChapter> {
            return getEFile(book).getChapterList()
        }

        @Synchronized
        fun getToc(book: Book): List<EpubTocNode> =
            epubTocNodes(getEFile(book).epubBook?.tableOfContents?.tocReferences.orEmpty())

        @Synchronized
        override fun getContent(book: Book, chapter: BookChapter): String? {
            return getEFile(book).getContent(chapter)
        }

        @Synchronized
        internal fun tableRows(book: Book, chapter: BookChapter): List<String> {
            val file = getEFile(book)
            return file.tableSources.rows(chapter.url) { file.getContent(chapter) }
        }

        @Synchronized
        fun repairCachedContent(book: Book, chapter: BookChapter, content: String): String =
            getEFile(book).repairCachedContent(chapter, content)

        @Synchronized
        override fun getImage(
            book: Book,
            href: String
        ): InputStream? {
            return getEFile(book).getImage(href)
        }

        @Synchronized
        override fun upBookInfo(book: Book) {
            return getEFile(book).upBookInfo()
        }

        @Synchronized
        fun clear() {
            cache.clear()
        }

        @Synchronized
        fun clear(bookUrl: String) {
            cache.clearIf { it.openedBookUrl == bookUrl }
        }
    }

    private val openedBookUrl = book.bookUrl

    private var mCharset: Charset = Charset.defaultCharset()

    /**
     *持有引用，避免被回收
     */
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var zipFile: AndroidZipFile? = null
    private var readingBoundaries: Map<String, BookChapter>? = null
    private val checkedContentCaches = HashSet<String>()
    private val tableHints = HashMap<String, Boolean>()
    private val tableSources = LocalBookTable.Sources()
    private var epubBook: EpubBook? = null
        get() {
            if (field == null || fileDescriptor == null) {
                field = readEpub()
            }
            return field
        }
    private var epubBookContents: List<Resource>? = null
        get() {
            if (field == null || fileDescriptor == null) {
                field = epubBook?.contents
            }
            return field
        }

    init {
        upBookCover(true)
    }

    /**
     * 重写epub文件解析代码，直接读出压缩包文件生成Resources给epublib，这样的好处是可以逐一修改某些文件的格式错误
     */
    private fun readEpub(): EpubBook? {
        return kotlin.runCatching {
            close()
            BookHelp.getBookPFD(book)?.let { descriptor ->
                val openedZip = try {
                    AndroidZipFile(descriptor, book.originName)
                } catch (error: Throwable) {
                    descriptor.close()
                    throw error
                }
                fileDescriptor = descriptor
                zipFile = openedZip
                EpubReader().readEpubLazy(openedZip, "utf-8")
            }
        }.onFailure {
            close()
            AppLog.put("读取Epub文件失败\n${it.localizedMessage}", it)
            it.printOnDebug()
        }.getOrThrow()
    }

    private fun readingBoundary(chapter: BookChapter): BookChapter {
        if (readingBoundaries == null) getChapterList()
        return readingBoundaries?.get(chapter.url) ?: chapter
    }

    private fun repairCachedContent(chapter: BookChapter, content: String): String {
        val boundary = readingBoundary(chapter)
        if (!checkedContentCaches.add(chapter.url)) return content
        val changedBoundary = boundary.startFragmentId != chapter.startFragmentId ||
            boundary.endFragmentId != chapter.endFragmentId ||
            boundary.getVariable("nextUrl") != chapter.getVariable("nextUrl")
        val crossResourceFragment = !chapter.endFragmentId.isNullOrBlank() &&
            chapter.url.substringBeforeLast("#") != chapter.getVariable("nextUrl").substringBeforeLast("#")
        if (changedBoundary || crossResourceFragment) {
            val legacy = getContent(chapter, legacyBoundary = true)
            if (legacy != null && content == LocalBook.decodeEpubContent(legacy)) {
                return getContent(chapter)?.let(LocalBook::decodeEpubContent) ?: content
            }
        }
        // A cache made after the boundary fix can still predate table support.
        return getContent(chapter, cachedText = content)?.let(LocalBook::decodeEpubContent) ?: content
    }

    private fun getContent(
        chapter: BookChapter,
        legacyBoundary: Boolean = false,
        cachedText: String? = null,
    ): String? {
        /*获取当前章节文本*/
        val contents = epubBookContents ?: return null
        val boundary = if (legacyBoundary) chapter else readingBoundary(chapter)
        val nextChapterFirstResourceHref = boundary.getVariable("nextUrl").substringBeforeLast("#")
        val currentChapterFirstResourceHref = chapter.url.substringBeforeLast("#")
        val isLastChapter = nextChapterFirstResourceHref.isBlank()
        val startFragmentId = boundary.startFragmentId
        val endFragmentId = boundary.endFragmentId
        val resources = ArrayList<Resource>()
        var findChapterFirstSource = false
        val includeNextChapterResource = !endFragmentId.isNullOrBlank()
        /*一些书籍依靠href索引的resource会包含多个章节，需要依靠fragmentId来截取到当前章节的内容*/
        /*注:这里较大增加了内容加载的时间，所以首次获取内容后可存储到本地cache，减少重复加载*/
        for (res in contents) {
            if (!findChapterFirstSource) {
                if (currentChapterFirstResourceHref != res.href) continue
                findChapterFirstSource = true
                // 第一个xhtml文件
                resources.add(res)
                // 不是最后章节 且 已经遍历到下一章节的内容时停止
                if (!isLastChapter && res.href == nextChapterFirstResourceHref) break
                continue
            }
            if (nextChapterFirstResourceHref != res.href) {
                // 其余部分
                resources.add(res)
            } else {
                // 下一章节的第一个xhtml
                if (includeNextChapterResource) {
                    //有Fragment 则添加到上一章节
                    resources.add(res)
                }
                break
            }
        }
        if (cachedText != null && resources.none(::mayContainTable)) return null
        val elements = Elements()
        resources.forEachIndexed { index, res ->
            val start = startFragmentId.takeIf { index == 0 }
            val end = endFragmentId.takeIf {
                res.href == nextChapterFirstResourceHref || (index == 0 && legacyBoundary)
            }
            elements.add(getBody(res, start, end))
        }
        //title标签中的内容不需要显示在正文中，去除
        elements.select("title").remove()
        elements.select("[style*=display:none]").remove()
        elements.select("img[src=\"cover.jpeg\"]").forEachIndexed { i, it ->
            if (i > 0) it.remove()
        }
        elements.select("img").forEach {
            if (it.attributesSize() <= 1) {
                return@forEach
            }
            val src = it.attr("src")
            it.clearAttributes()
            it.attr("src", src)
        }
        val tag = Book.rubyTag
        if (book.getDelTag(tag)) {
            elements.select("rp, rt").remove()
        }
        if (!legacyBoundary) {
            val candidates = elements.select(LocalBookTable.CANDIDATES)
            // preserve() mutates the DOM. Compare the complete pre-table output exactly,
            // including the entity decoding applied before BookHelp wrote the cache.
            val original = if (cachedText != null && candidates.isNotEmpty()) {
                LocalBook.decodeEpubContent(HtmlFormatter.formatKeepImg(elements.outerHtml()))
            } else null
            val rows = LocalBookTable.preserve(candidates)
            tableSources.remember(chapter.url, rows)
            if (cachedText != null && (rows.isEmpty() || original != cachedText)) return null
        }
        val html = elements.outerHtml()
        return HtmlFormatter.formatKeepImg(html)
    }

    // Several chapters may share one XHTML file. Probe it once without retaining
    // a lazy resource's full contents just to rule out table markup.
    private fun mayContainTable(res: Resource): Boolean = tableHints.getOrPut(res.href) {
        res.inputStream.bufferedReader(mCharset).useLines { lines ->
            lines.any { it.contains("table", ignoreCase = true) }
        }
    }

    private fun getBody(res: Resource, startFragmentId: String?, endFragmentId: String?): Element {
        /**
         * <image width="1038" height="670" xlink:href="..."/>
         * ...titlepage.xhtml
         * 大多数epub文件的封面页都会带有cover，可以一定程度上解决封面读取问题
         */
        if (res.href.contains("titlepage.xhtml") ||
            res.href.contains("cover")
        ) {
            return Jsoup.parseBodyFragment("<img src=\"cover.jpeg\" />")
        }

        // Jsoup可能会修复不规范的xhtml文件 解析处理后再获取
        var bodyElement = Jsoup.parse(String(res.data, mCharset)).body()
        bodyElement.children().run {
            select("script").remove()
            select("style").remove()
        }
        // 获取body对应的文本
        var bodyString = bodyElement.outerHtml()
        val originBodyString = bodyString
        /**
         * 某些xhtml文件 章节标题和内容不在一个节点或者不是兄弟节点
         * <div>
         *    <a class="mulu1>目录1</a>
         * </div>
         * <p>....</p>
         * <div>
         *    <a class="mulu2>目录2</a>
         * </div>
         * <p>....</p>
         * 先找到FragmentId对应的Element 然后直接截取之间的html
         */
        if (!startFragmentId.isNullOrBlank()) {
            bodyElement.getElementById(startFragmentId)?.outerHtml()?.let {
                val tagStart = it.substringBefore("\n")
                bodyString = tagStart + bodyString.substringAfter(tagStart)
            }
        }
        if (!endFragmentId.isNullOrBlank() && endFragmentId != startFragmentId) {
            bodyElement.getElementById(endFragmentId)?.outerHtml()?.let {
                val tagStart = it.substringBefore("\n")
                bodyString = bodyString.substringBefore(tagStart)
            }
        }
        //截取过再重新解析
        if (bodyString != originBodyString) {
            bodyElement = Jsoup.parse(bodyString).body()
        }
        /*选择去除正文中的H标签，部分书籍标题与阅读标题重复待优化*/
        val tag = Book.hTag
        if (book.getDelTag(tag)) {
            bodyElement.run {
                select("h1, h2, h3, h4, h5, h6").remove()
                //getElementsMatchingOwnText(chapter.title)?.remove()
            }
        }
        bodyElement.select("image").forEach {
            it.tagName("img", Parser.NamespaceHtml)
            it.attr("src", it.attr("xlink:href"))
        }
        bodyElement.select("img").forEach {
            val src = it.attr("src").trim().encodeURI()
            val href = res.href.encodeURI()
            val resolvedHref = URLDecoder.decode(URI(href).resolve(src).toString(), "UTF-8")
            it.attr("src", resolvedHref)
        }
        recoverBackgroundImage(res, bodyElement)
        return bodyElement
    }

    /**
     * 部分扉页/占位章没有内联文字与图片，整幅插图写在外部样式表的 body 类选择器
     * `background-image` 上。清洗后正文既无可视文字又无内联图时，从关联样式表恢复
     * 背景图并合成内联 `<img>`，避免被当成空章节返回“加载正文失败”。
     */
    private fun recoverBackgroundImage(res: Resource, body: Element) {
        val classes = body.classNames().filter { it.isNotBlank() }
        if (classes.isEmpty()) return
        if (body.select("img").isNotEmpty()) return
        val probe = body.clone()
        probe.select("title,[style*=display:none]").remove()
        val visibleText = probe.text().replace("\u00A0", "").trim()
        if (visibleText.isNotBlank()) return
        val backgroundHref = linkedStylesheets(res).firstNotNullOfOrNull { (cssHref, css) ->
            classes.firstNotNullOfOrNull { cls ->
                runCatching {
                    backgroundImageUrl(css, cls)?.let { url ->
                        val encoded = url.trim().replace(" ", "%20")
                        val resolved = URI(cssHref).resolve(encoded).toString()
                        URLDecoder.decode(resolved, "UTF-8")
                    }
                }.getOrNull()?.takeIf { epubBook?.resources?.getByHref(it) != null }
            }
        } ?: return
        val img = Jsoup.parseBodyFragment("<img src=\"$backgroundHref\" />").body().child(0)
        body.appendChild(img)
    }

    private fun linkedStylesheets(res: Resource): List<Pair<String, String>> {
        val resources = epubBook?.resources ?: return emptyList()
        return runCatching {
            val doc = Jsoup.parse(String(res.data, mCharset))
            doc.getElementsByTag("link")
                .filter { it.attr("rel").contains("stylesheet", ignoreCase = true) }
                .mapNotNull { link ->
                    runCatching {
                        val href = link.attr("href")
                        if (href.isBlank()) return@runCatching null
                        val resolvedHref = URLDecoder.decode(
                            URI(res.href).resolve(href).toString(), "UTF-8"
                        )
                        val css = resources.getByHref(resolvedHref) ?: return@runCatching null
                        resolvedHref to String(css.data, mCharset)
                    }.getOrNull()
                }
        }.getOrDefault(emptyList())
    }

    private fun backgroundImageUrl(css: String, cls: String): String? {
        cssRuleRegex.findAll(css).forEach { match ->
            if (!selectorMatchesBody(match.groupValues[1].trim(), cls)) return@forEach
            // 规则体里已注释停用的背景图不能参与匹配，先剥掉块注释
            val declaration = cssCommentRegex.replace(match.groupValues[2], "")
            bgImageRegex.find(declaration)?.let { return it.groupValues[1] }
        }
        return null
    }

    private fun selectorMatchesBody(selector: String, cls: String): Boolean =
        bodySelectorClass(selector) == cls

    private fun getImage(href: String): InputStream? {
        if (href == "cover.jpeg") return epubBook?.coverImage?.inputStream
        val abHref = URLDecoder.decode(href, "UTF-8")
        return epubBook?.resources?.getByHref(abHref)?.inputStream
    }

    private fun upBookCover(fastCheck: Boolean = false) {
        try {
            epubBook?.let {
                if (book.coverUrl.isNullOrEmpty()) {
                    book.coverUrl = LocalBook.getCoverPath(book)
                }
                if (fastCheck && File(book.coverUrl!!).exists()) {
                    return
                }
                /*部分书籍DRM处理后，封面获取异常，待优化*/
                it.coverImage?.inputStream?.use { input ->
                    val cover = BitmapFactory.decodeStream(input)
                    val out = FileOutputStream(FileUtils.createFileIfNotExist(book.coverUrl!!))
                    cover.compress(Bitmap.CompressFormat.JPEG, 90, out)
                    out.flush()
                    out.close()
                } ?: AppLog.putDebug("Epub: 封面获取为空. path: ${book.bookUrl}")
            }
        } catch (e: Exception) {
            AppLog.put("加载书籍封面失败\n${e.localizedMessage}", e)
            e.printOnDebug()
        }
    }

    private fun upBookInfo() {
        if (epubBook == null) {
            cache.clearIf { it === this }
            book.intro = "书籍导入异常"
        } else {
            upBookCover()
            val metadata = epubBook!!.metadata
            book.name = metadata.firstTitle
            if (book.name.isEmpty()) {
                book.name = book.originName.replace(".epub", "")
            }

            if (metadata.authors.isNotEmpty()) {
                val author =
                    metadata.authors[0].toString().replace("^, |, $".toRegex(), "")
                book.author = author
            }
            if (metadata.descriptions.isNotEmpty()) {
                val desc = metadata.descriptions[0]
                book.intro = if (desc.isXml()) {
                    Jsoup.parse(metadata.descriptions[0]).text()
                } else {
                    desc
                }
            }
        }
    }

    private fun getChapterList(): ArrayList<BookChapter> {
        val chapterList = ArrayList<BookChapter>()
        epubBook?.let { eBook ->
            val refs = eBook.tableOfContents.tocReferences
            if (refs == null || refs.isEmpty()) {
                AppLog.putDebug("Epub: NCX file parse error, check the file: ${book.bookUrl}")
                val spineReferences = eBook.spine.spineReferences
                var i = 0
                val size = spineReferences.size
                while (i < size) {
                    val resource = spineReferences[i].resource
                    var title = resource.title
                    if (TextUtils.isEmpty(title)) {
                        try {
                            val doc =
                                Jsoup.parse(String(resource.data, mCharset))
                            val elements = doc.getElementsByTag("title")
                            if (elements.isNotEmpty()) {
                                title = elements[0].text()
                            }
                        } catch (e: IOException) {
                            e.printStackTrace()
                        }
                    }
                    val chapter = BookChapter()
                    chapter.index = i
                    chapter.bookUrl = book.bookUrl
                    chapter.url = resource.href
                    if (i == 0 && title.isEmpty()) {
                        chapter.title = "封面"
                    } else {
                        chapter.title = title
                    }
                    chapterList.lastOrNull()?.putVariable("nextUrl", chapter.url)
                    chapterList.add(chapter)
                    i++
                }
            } else {
                parseFirstPage(chapterList, refs)
                parseMenu(chapterList, refs)
            }
        }
        // Multiple navigation labels may point to the same content. Keep the established
        // reading identities, and link boundaries between actual, distinct resources only.
        val readingChapters = ArrayList(chapterList.distinctBy { it.url })
        readingChapters.forEachIndexed { index, chapter ->
            chapter.index = index
            val next = readingChapters.getOrNull(index + 1)
            chapter.endFragmentId = next?.startFragmentId
            chapter.putVariable("nextUrl", next?.url)
        }
        getWordCount(readingChapters, book)
        readingBoundaries = readingChapters.associate { it.url to it.copy() }
        return readingChapters
    }

    /*获取书籍起始页内容。部分书籍第一章之前存在封面，引言，扉页等内容*/
    /*tile获取不同书籍风格杂乱，格式化处理待优化*/
    private fun parseFirstPage(
        chapterList: ArrayList<BookChapter>,
        refs: List<TOCReference>?
    ) {
        val contents = epubBook?.contents
        if (epubBook == null || contents == null || refs == null) return
        val firstHref = epubTocNodes(refs).firstOrNull { it.href != null }?.href ?: return
        var i = 0
        while (i < contents.size) {
            val content = contents[i]
            if (!content.mediaType.toString().contains("htm")) {
                i++
                continue
            }
            /**
             * 检索到第一章href停止
             * completeHref可能有fragment(#id) 必须去除
             * fix https://github.com/gedoor/legado/issues/1932
             */
            if (firstHref.substringBeforeLast("#") == content.href) break
            val chapter = BookChapter()
            var title = content.title
            if (TextUtils.isEmpty(title)) {
                val elements = Jsoup.parse(
                    String(epubBook!!.resources.getByHref(content.href).data, mCharset)
                ).getElementsByTag("title")
                title =
                    if (elements.isNotEmpty() && elements[0].text().isNotBlank())
                        elements[0].text()
                    else
                        "--卷首--"
            }
            chapter.bookUrl = book.bookUrl
            chapter.title = title
            chapter.url = content.href
            chapter.startFragmentId =
                if (content.href.substringAfter("#") == content.href) null
                else content.href.substringAfter("#")

            chapterList.lastOrNull()?.endFragmentId = chapter.startFragmentId
            chapterList.lastOrNull()?.putVariable("nextUrl", chapter.url)
            chapterList.add(chapter)
            i++
        }
    }

    private fun parseMenu(
        chapterList: ArrayList<BookChapter>,
        refs: List<TOCReference>?,
    ) {
        refs?.forEach { ref ->
            if (ref.resource != null) {
                val chapter = BookChapter()
                chapter.bookUrl = book.bookUrl
                chapter.title = ref.title
                chapter.url = ref.completeHref
                chapter.startFragmentId = ref.fragmentId
                chapter.isVolume = !ref.children.isNullOrEmpty()
                chapterList.add(chapter)
            }
            if (ref.children != null && ref.children.isNotEmpty()) {
                parseMenu(chapterList, ref.children)
            }
        }
    }


    override fun close() {
        readingBoundaries = null
        checkedContentCaches.clear()
        tableHints.clear()
        tableSources.clear()
        epubBookContents = null
        epubBook = null
        val openedZip = zipFile
        val descriptor = fileDescriptor
        zipFile = null
        fileDescriptor = null
        kotlin.runCatching {
            if (openedZip != null) {
                openedZip.close()
            } else {
                descriptor?.close()
            }
        }.onFailure {
            kotlin.runCatching { descriptor?.close() }
            it.printOnDebug()
        }
    }

    private fun getWordCount(list: ArrayList<BookChapter>, book: Book) {
        if (!AppConfig.tocCountWords) {
            return
        }
        val chapterList = appDb.bookChapterDao.getChapterList(book.bookUrl)
        if (chapterList.isNotEmpty()) {
            val map = chapterList.associateBy({ it.getFileName() }, { it.wordCount })
            for (bookChapter in list) {
                val wordCount = map[bookChapter.getFileName()]
                if (wordCount != null) {
                    bookChapter.wordCount = wordCount
                }
            }
        }
    }

}

private val cssClassTokenRegex = "[^a-zA-Z0-9_-]".toRegex()
private val cssCommentRegex = "/\\*.*?\\*/".toRegex(RegexOption.DOT_MATCHES_ALL)

/**
 * 解析 CSS 选择器，返回 body 选择器上的单个类名；非 body、组合/后代/子/相邻/伪类、ID、属性选择器返回 null。
 * 先剥掉块注释，避免注释和换行被并入选择器分组导致规则被跳过。
 */
internal fun bodySelectorClass(selector: String): String? {
    val s = cssCommentRegex.replace(selector, "").trim()
    if (s.isBlank()) return null
    if (Regex("\\s").containsMatchIn(s)) return null
    if (s.contains('#') || s.contains('[')) return null
    // 子/相邻/兄弟组合器、伪类与通配选择器都不作用在 body 的单个类名上
    if (s.contains('>') || s.contains('+') || s.contains('~') ||
        s.contains(':') || s.contains('*') || s.contains(',')) return null
    val element = Regex("^[A-Za-z0-9-]+").find(s)?.value.orEmpty()
    if (element.isNotEmpty() && element != "body") return null
    val classes = s.split(cssClassTokenRegex).filter { it.isNotBlank() && it != element }
    return classes.singleOrNull()
}
