package io.legado.app.ui.book.read

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SearchView
import androidx.core.net.toUri
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PageAnim
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.Bookmark
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isMobi
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.EpubFile
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.localBook.MobiFile
import io.legado.app.service.ParagraphSpeechQueue
import io.legado.app.ui.book.read.config.ClickActionConfigDialog
import io.legado.app.ui.book.toc.ChapterListAdapter
import io.legado.app.ui.book.toc.ChapterListFragment
import io.legado.app.ui.book.toc.TocActivity
import io.legado.app.ui.book.toc.TocListItem
import io.legado.app.ui.widget.TitleBar
import io.legado.app.utils.dpToPx
import io.legado.app.utils.HtmlFormatter
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class EpubHierarchyNavigationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val titles = listOf("第一卷", "第一章", "第一节", "第二卷", "第一章", "番外 一", "第三卷", "第一章", "番外 二", "番外 三")
    private val depths = listOf(0, 1, 2, 0, 1, 0, 0, 1, 0, 0)

    @Test
    fun reporterEpubRetainsAllTenNavigationNodesAndRealContentUrls() {
        fixture("issue1074-reporter.epub").use { fixture ->
            val toc = EpubFile.getToc(fixture.book)
            assertEquals(titles, toc.map { it.title })
            assertEquals(depths, toc.map { it.depth })
            assertEquals(listOf(null, 0, 1, null, 3, null, null, 6, null, null), toc.map { it.parentId })
            val urls = (1..10).map { "OEBPS/Text/${it.toString().padStart(2, '0')}.html" }
            assertEquals(urls, toc.map { it.href })
            assertEquals(urls, fixture.chapters.map { it.url })
            fixture.chapters.forEachIndexed { index, chapter ->
                assertEquals(index, chapter.index)
                assertEquals(urls.getOrNull(index + 1).orEmpty(), chapter.getVariable("nextUrl"))
                assertTrue(EpubFile.getContent(fixture.book, chapter).orEmpty().contains("正文"))
            }
        }
    }

    @Test
    fun emptyPageRestoresOnlyTheMatchingAvailableBackgroundAndLeavesProseAlone() {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(instrumentation.context.assets.open("issue1074-reporter.epub")).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
            }
        }
        val image = "OEBPS/Images/page one.jpg"
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(android.graphics.Color.BLUE)
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            entries[image] = output.toByteArray()
        } finally {
            bitmap.recycle()
        }
        val item = """<item id="plate" href="Images/page%20one.jpg" media-type="image/jpeg"/>"""
        entries["OEBPS/content.opf"] = entries.getValue("OEBPS/content.opf").decodeToString()
            .replace("</manifest>", "$item</manifest>").toByteArray()
        // Wrong selectors point at a real image so a false match cannot pass as a missing file.
        entries["OEBPS/Styles/main.css"] = """
            .missing { background-image: url(../Images/absent.jpg) }
            body#plate { background-image: url(../Images/cover.jpg) }
            body.plate .icon { background-image: url(../Images/cover.jpg) }
            body.plate.dark { background-image: url(../Images/cover.jpg) }
            body.plate { background-image: url("../Images/page one.jpg") }
        """.trimIndent().toByteArray()
        fun page(content: String) = """
            <html xmlns="http://www.w3.org/1999/xhtml"><head>
              <link rel="stylesheet" href="../Styles/bad link.css"/>
              <link rel="stylesheet" href="../Styles/main.css"/>
            </head><body class="missing plate"><p>$content</p></body></html>
        """.trimIndent().toByteArray()
        entries["OEBPS/Text/01.html"] = page("&#160;")
        entries["OEBPS/Text/02.html"] = page("正文")
        val file = File.createTempFile("epub-background-", ".epub", context.cacheDir)
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((name, data) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
            }
            fixture(file).use { fixture ->
                fun chapter(index: Int) =
                    checkNotNull(BookHelp.getContent(fixture.book, fixture.chapters[index])).trim()
                assertEquals("""<img src="$image">""", chapter(0))
                val stream = checkNotNull(EpubFile.getImage(fixture.book, image))
                assertArrayEquals(entries.getValue(image), stream.use { it.readBytes() })
                assertEquals("正文", chapter(1))
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun ncxAndEpub3ContainersAliasesAndCrossResourceFragmentsKeepExactBoundaries() {
        for (asset in listOf("issue1074-containers-fragments.epub", "issue1074-nav3-containers.epub")) {
            fixture(asset).use { fixture ->
                val toc = EpubFile.getToc(fixture.book)
                assertEquals(asset, listOf("Container", "First", "Alias", "Second", "Next"), toc.map { it.title })
                assertEquals(listOf(0, 1, 2, 2, 0), toc.map { it.depth })
                assertNull(toc.first().href)
                assertEquals(listOf("OEBPS/a.xhtml#start", "OEBPS/a.xhtml#cut", "OEBPS/b.xhtml#collision"), fixture.chapters.map { it.url })
                assertEquals("OEBPS/a.xhtml#cut", fixture.chapters[0].getVariable("nextUrl"))
                assertEquals("cut", fixture.chapters[0].endFragmentId)
                assertEquals("OEBPS/b.xhtml#collision", fixture.chapters[1].getVariable("nextUrl"))
                val first = EpubFile.getContent(fixture.book, fixture.chapters[0]).orEmpty()
                val second = EpubFile.getContent(fixture.book, fixture.chapters[1]).orEmpty()
                val next = EpubFile.getContent(fixture.book, fixture.chapters[2]).orEmpty()
                assertTrue(first.contains("ALPHA_ONLY"))
                assertFalse(first.contains("BEFORE_START") || first.contains("SECOND_ONLY"))
                assertTrue(second.contains("SECOND_ONLY") && second.contains("TAIL_AFTER_SHARED_ID"))
                assertFalse(second.contains("ALPHA_ONLY") || second.contains("NEXT_RESOURCE_ONLY"))
                assertTrue(next.contains("NEXT_RESOURCE_ONLY"))
                assertFalse(next.contains("BEFORE_NEXT"))
            }
        }
    }

    @Test
    fun oldFragmentMetadataAndGeneratedCachesRepairWithoutChangingEditsOrChapterIdentity() {
        fixture("issue1074-containers-fragments.epub").use { fixture ->
            val first = fixture.chapters[0].copy().apply {
                // Old imports linked the first alias back to the same href before deduplication.
                putVariable("nextUrl", url)
                endFragmentId = startFragmentId
            }
            appDb.bookChapterDao.update(first)
            val identities = identities(fixture.book)
            EpubFile.clear(fixture.book.bookUrl)
            val corrected = EpubFile.getContent(fixture.book, first).orEmpty()
            assertTrue(corrected.contains("ALPHA_ONLY"))
            assertFalse(corrected.contains("SECOND_ONLY") || corrected.contains("BEFORE_START"))
            val legacy = HtmlFormatter.formatKeepImg("<p>ALPHA_ONLY</p><p>SECOND_ONLY</p><p>TAIL_AFTER_SHARED_ID</p>")
            BookHelp.saveText(fixture.book, first, legacy)
            assertEquals(corrected, BookHelp.getContent(fixture.book, first))
            EpubFile.clear(fixture.book.bookUrl)
            assertEquals(corrected, BookHelp.getContent(fixture.book, first))

            val second = fixture.chapters[1]
            val correctedSecond = EpubFile.getContent(fixture.book, second).orEmpty()
            // The old reader cut this resource at the next resource's colliding fragment ID.
            BookHelp.saveText(fixture.book, second,
                HtmlFormatter.formatKeepImg("<p>SECOND_ONLY</p><p>BEFORE_NEXT</p>"))
            assertEquals(correctedSecond, BookHelp.getContent(fixture.book, second))
            assertTrue(correctedSecond.contains("TAIL_AFTER_SHARED_ID"))

            BookHelp.saveText(fixture.book, first, "My preserved chapter edit")
            EpubFile.clear(fixture.book.bookUrl)
            assertEquals("My preserved chapter edit", BookHelp.getContent(fixture.book, first))
            assertEquals(identities, identities(fixture.book))
            EpubFile.clear(fixture.book.bookUrl)
            assertTrue(fixture.file.delete())
            assertEquals("My preserved chapter edit", BookHelp.getContent(fixture.book, first))
        }
    }

    @Test
    fun oldImportedDirectorySupportsRecursiveUiAndKeepsProgressBookmarksAndReaderTargets() {
        fixture("issue1074-reporter.epub").use { fixture ->
            val book = fixture.book.apply {
                durChapterIndex = 2; durChapterPos = 1; durChapterTitle = titles[2]
            }
            appDb.bookDao.update(book)
            val bookmark = Bookmark(bookName = book.name, chapterIndex = 7, chapterPos = 9, chapterName = titles[7])
            appDb.bookmarkDao.insert(bookmark)
            val identities = identities(book)
            try {
                ActivityScenario.launch<TocActivity>(tocIntent(book)).use { scenario ->
                    await { rows()?.map { it.chapter.title } == titles }
                    assertEquals(depths, rows()!!.map { it.depth })
                    assertVisibleIndent(-1, 0); assertVisibleIndent(-2, 1); assertVisibleIndent(-3, 2)
                    scrollToTop()
                    screenshot("epub-hierarchy-expanded")
                    clickNode(-2, arrow = true)
                    await { rows()?.size == 9 }
                    clickNode(-1, arrow = true)
                    await { rows()?.size == 8 }
                    assertTrue((rows()!!.first() as TocListItem.Volume).containsCurrentChapter)
                    assertTrue(rows()!!.filter { it.chapter.title.startsWith("番外") }.all { it.depth == 0 })
                    screenshot("epub-hierarchy-collapsed")
                    search(scenario, "第一节")
                    await { rows()?.map { it.chapter.title } == titles.take(3) }
                    screenshot("epub-hierarchy-search")
                    closeSearch(scenario)
                    await { rows()?.size == 8 }
                    scenario.onActivity { assertTrue(it.findViewById<View>(R.id.tv_current_chapter_info).performClick()) }
                    await { rows()?.size == 10 }
                    assertTrue(rows()!!.filterIsInstance<TocListItem.Volume>().take(2).all { !it.collapsed })
                    screenshot("epub-hierarchy-current-revealed")
                    reverse(scenario)
                    val reversedTitles = listOf(9, 8, 6, 7, 5, 3, 4, 0, 1, 2).map(titles::get)
                    await { rows()?.map { it.chapter.title } == reversedTitles }
                    scrollToTop()
                    screenshot("epub-hierarchy-reversed")
                    scenario.recreate()
                    await { rows()?.map { it.chapter.title } == reversedTitles }
                    assertEquals(2, appDb.bookDao.getBook(book.bookUrl)!!.durChapterIndex)
                    assertEquals(1, appDb.bookDao.getBook(book.bookUrl)!!.durChapterPos)
                    assertEquals(identities, identities(book))
                    assertEquals(listOf(bookmark), appDb.bookmarkDao.getByBook(book.name, book.author))
                }
                ActivityScenario.launch<ReadBookActivity>(readerIntent(book)).use { reader ->
                    await { ReadBook.book?.bookUrl == book.bookUrl && ReadBook.curTextChapter?.isCompleted == true }
                    dismissFirstRun(reader)
                    reader.onActivity { it.openChapterList() }
                    await { rows()?.size == 10 }
                    clickNode(-9)
                    awaitReaderChapter(8, "OEBPS/Text/09.html")
                    screenshot("epub-hierarchy-reader-extra")
                    assertEquals(identities, identities(book))
                    assertEquals(listOf(bookmark), appDb.bookmarkDao.getByBook(book.name, book.author))
                }
            } finally { appDb.bookmarkDao.delete(bookmark) }
        }
    }

    @Test
    fun oldPhysicallyReversedCacheKeepsIndexesAndContainerClicksCannotOpenPreviousContent() {
        fixture("issue1074-containers-fragments.epub").use { fixture ->
            val book = fixture.book.apply {
                setReverseToc(true); durChapterIndex = 1; durChapterPos = 7; durChapterTitle = "Second"
            }
            val reversed = fixture.chapters.reversed().mapIndexed { index, chapter -> chapter.copy(index = index) }
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookChapterDao.insert(*reversed.toTypedArray())
            appDb.bookDao.update(book)
            val identities = identities(book)
            ActivityScenario.launch<TocActivity>(tocIntent(book)).use { scenario ->
                await { rows()?.map { it.chapter.title } == listOf("Next", "Container", "First", "Second", "Alias") }
                assertNull(rows()!![1].readingChapter)
                assertEquals(1, rows()!![3].readingChapter!!.index)
                clickNode(-1)
                await { rows()?.map { it.chapter.title } == listOf("Next", "Container") }
                scenario.onActivity { assertFalse(it.isFinishing) }
                clickNode(-1)
                await { rows()?.size == 5 }
                reverse(scenario)
                await { rows()?.map { it.chapter.title } == listOf("Container", "First", "Alias", "Second", "Next") }
                assertEquals(identities, identities(book))
                assertEquals(7, appDb.bookDao.getBook(book.bookUrl)!!.durChapterPos)
                screenshot("epub-hierarchy-resource-less-parent")
            }
            ActivityScenario.launch<ReadBookActivity>(readerIntent(book)).use { reader ->
                await { ReadBook.book?.bookUrl == book.bookUrl && ReadBook.curTextChapter?.isCompleted == true }
                dismissFirstRun(reader)
                reader.onActivity { it.openChapterList() }
                await { rows()?.size == 5 }
                clickNode(-4)
                awaitReaderChapter(1, "OEBPS/a.xhtml#cut")
                val chapter = ReadBook.curTextChapter!!.chapter
                val content = EpubFile.getContent(book, chapter).orEmpty()
                assertTrue(content.contains("SECOND_ONLY") && content.contains("TAIL_AFTER_SHARED_ID"))
                assertFalse(content.contains("ALPHA_ONLY") || content.contains("NEXT_RESOURCE_ONLY"))
                assertEquals(identities, identities(book))
            }
        }
    }

    @Test
    fun unchangedPreTableCachesUpgradeAndPersistWithoutReplacingEdits() {
        for ((asset, row) in listOf(
            "issue1460-full-row.epub" to "┃型号┃颜色┃",
            "issue1460-display-table.epub" to "│1000│kg│",
        )) {
            fixture(asset).use { fixture ->
                val book = fixture.book
                val chapter = fixture.chapters.single()
                val current = checkNotNull(LocalBook.getContent(book, chapter))
                assertTrue(current.contains(row))
                // These one-resource fixtures need no fragment slicing or image rewriting.
                // Recreate the old formatter output directly from the unmodified XHTML.
                val legacy = ZipFile(fixture.file).use { zip ->
                    val entry = checkNotNull(zip.getEntry(chapter.url))
                    val html = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    HtmlFormatter.formatKeepImg(Jsoup.parse(html).body().outerHtml())
                }
                assertFalse(legacy.contains(row))
                assertTrue(legacy.contains("│手写"))
                for (edit in listOf(legacy.replace("上文", "改文"), "$legacy ", current.replace("下文", "后记"))) {
                    BookHelp.saveText(book, chapter, edit)
                    EpubFile.clear(book.bookUrl)
                    assertEquals(edit, BookHelp.getContent(book, chapter))
                }

                // A user reversal can produce the old text exactly. Preserve its undo data.
                BookHelp.saveText(book, chapter, legacy.reversed())
                assertTrue(BookHelp.reverseContent(book, chapter))
                EpubFile.clear(book.bookUrl)
                assertEquals(legacy, BookHelp.getContent(book, chapter))
                assertTrue(BookHelp.isContentReversed(book, chapter))
                assertTrue(BookHelp.reverseContent(book, chapter))
                assertEquals(legacy.reversed(), BookHelp.getContent(book, chapter))

                BookHelp.saveText(book, chapter, legacy)
                EpubFile.clear(book.bookUrl)
                assertEquals(current, BookHelp.getContent(book, chapter))
                assertEquals(current, BookHelp.getContent(book, chapter))
                EpubFile.clear(book.bookUrl)
                assertEquals(current, BookHelp.getContent(book, chapter))
                EpubFile.clear(book.bookUrl)
                assertTrue(fixture.file.delete())
                assertEquals(current, BookHelp.getContent(book, chapter))
            }
        }
    }

    @Test
    fun epubCacheComparisonDecodesEntitiesOnceAndKeepsEscapedImagesAsText() {
        assertEquals(
            "A & B < img> &lt;img>",
            LocalBook.decodeEpubContent("A &amp; B &lt;img&gt; &amp;lt;img&gt;")
        )
    }

    @Test
    fun cachedProseStaysUnchangedWithoutATableInTheSource() {
        fixture("issue1074-reporter.epub").use { fixture ->
            val chapter = fixture.chapters.first()
            val original = checkNotNull(LocalBook.getContent(fixture.book, chapter))
            for (text in listOf(original, "$original│手写│文字│")) {
                BookHelp.saveText(fixture.book, chapter, text)
                EpubFile.clear(fixture.book.bookUrl)
                assertEquals(text, BookHelp.getContent(fixture.book, chapter))
            }
        }
    }

    @Test
    fun localTableKeepsTheGridAndReadingOrderThroughPagination() {
        fixture("issue1460-grid.epub").use { fixture ->
            val chapter = fixture.chapters.first()
            val text = BookHelp.getContent(fixture.book, chapter).orEmpty()
            assertTrue(text.contains("┃列1┃列2┃"))
            assertTrue(text.contains("│A│B│"))
            assertTrue(text.contains("│1000│kg│"))
            assertFalse(text.contains("border-collapse"))
            EpubFile.clear(fixture.book.bookUrl) // Reopen from the plain-text chapter cache.
            ActivityScenario.launch<ReadBookActivity>(readerIntent(fixture.book)).use { reader ->
                await { ReadBook.book?.bookUrl == fixture.book.bookUrl && ReadBook.curTextChapter?.isCompleted == true }
                dismissFirstRun(reader)
                val layout = checkNotNull(ReadBook.curTextChapter)
                val lines = layout.pages.flatMap { it.lines }.filter { it.tableCell != null }
                assertEquals(2, lines.count { it.tableCell!!.header })
                val number = lines.single { it.text.contains("│1000") }
                val unit = lines.single { it.text.contains("│kg│") }
                assertSame(number.textPage, unit.textPage)
                assertEquals(number.lineTop, unit.lineTop, 0.01f)
                assertEquals(number.tableCell!!.right, unit.tableCell!!.left, 0.01f)
                val left = lines.first { it.text.contains("左侧") }
                val right = lines.first { it.text.contains("右列") }
                assertSame(left.textPage, right.textPage)
                assertEquals(left.lineTop, right.lineTop, 0.01f)
                assertEquals(left.tableCell!!.right, right.tableCell!!.left, 0.01f)
                assertFalse(left.isInCell(right.startX))
                assertTrue(right.isTouch(right.startX + 1f, right.lineBase, 0f))
                assertTrue(left.tableCell!!.frameHeight > left.height)
                assertTrue(layout.pages.size > 1)
                for (line in lines) {
                    assertEquals(line.text, line.textPage.text.substring(line.pagePosition, line.pagePosition + line.text.length))
                }
                val raw = layout.pages.joinToString("") { it.text }
                assertTrue(raw.contains("││C│"))
                assertTrue(raw.contains("│Row 54│Value 54│"))
                assertTrue(raw.contains("│Tall "))
                assertTrue(layout.pages.flatMap { it.lines }.any { it.isTableRow && it.tableCell == null })
                assertTrue(raw.contains("下文"))
                val speech = layout.getNeedReadAloud(0, false, 0)
                assertEquals(raw.length, speech.length)
                assertTrue(speech.contains(" A B "))
                assertTrue(speech.contains("│原书│文字│"))
                assertTrue(speech.contains(" Tall ") && speech.contains(" End "))
                assertEquals(3, speech.count { it == '│' || it == '┃' })
                val paragraphs = ParagraphSpeechQueue.build(layout.paragraphItems, 2000)
                assertTrue(paragraphs.any { it.text.contains(" A B ") })
                assertTrue(paragraphs.any { it.text.contains(" Tall ") && it.text.contains(" End ") })
                assertTrue(paragraphs.any { it.text.contains("│原书│文字│") })
                screenshot("epub-local-table-grid")
            }
        }
    }

    @Test
    fun fullWidthTableRowsSurviveReopeningThePlainTextCache() {
        fixture("issue1460-full-row.epub").use { fixture ->
            val chapter = fixture.chapters.first()
            val cached = BookHelp.getContent(fixture.book, chapter).orEmpty()
            assertTrue(cached.contains("┃规格说明┃") && cached.contains("│第二组│"))
            assertTrue(BookHelp.hasContent(fixture.book, chapter))
            EpubFile.clear(fixture.book.bookUrl)
            ActivityScenario.launch<ReadBookActivity>(readerIntent(fixture.book)).use { reader ->
                await { ReadBook.book?.bookUrl == fixture.book.bookUrl && ReadBook.curTextChapter?.isCompleted == true }
                dismissFirstRun(reader)
                val layout = checkNotNull(ReadBook.curTextChapter)
                val lines = layout.pages.flatMap { it.lines }
                val left = lines.single { it.text.contains("型号") }.tableCell!!
                val right = lines.single { it.text.contains("颜色") }.tableCell!!
                assertEquals(left.right, right.left, 0.01f)
                for (label in listOf("规格说明", "第二组")) {
                    val line = lines.single { it.text.contains(label) }
                    val cell = checkNotNull(line.tableCell)
                    assertEquals(label == "规格说明", cell.header)
                    assertEquals(left.left, cell.left, 0.01f)
                    assertEquals(right.right, cell.right, 0.01f)
                    assertTrue(line.isTouch(line.startX + 1f, line.lineBase, 0f))
                    assertEquals(line.text, line.textPage.text.substring(line.pagePosition, line.pagePosition + line.text.length))
                }
                assertFalse(lines.single { it.text.contains("手写") }.isTableRow)
                val speech = layout.getNeedReadAloud(0, false, 0)
                assertEquals(layout.pages.sumOf { it.text.length }, speech.length)
                val paragraphs = ParagraphSpeechQueue.build(layout.paragraphItems, 2000)
                for (text in listOf(speech, paragraphs.joinToString("\n") { it.text })) {
                    assertEquals(1, Regex(" 规格说明 ").findAll(text).count())
                    assertEquals(1, Regex(" 第二组 ").findAll(text).count())
                    assertTrue(text.contains("│手写│"))
                    assertEquals(2, text.count { it == '│' || it == '┃' })
                }
                screenshot("epub-local-table-full-row")
            }
        }
    }

    @Test
    fun inlineDisplayRowsKeepTheirGridAfterReopeningCachedEpubText() {
        fixture("issue1460-display-table.epub").use { fixture ->
            val book = fixture.book
            val chapter = fixture.chapters.single()
            val cached = checkNotNull(BookHelp.getContent(book, chapter))
            assertTrue(cached.contains("│数值│单位│") && cached.contains("│1000│kg│"))
            assertTrue(cached.contains("说明") && cached.contains("示例") && cached.contains("下文"))
            assertTrue(BookHelp.hasContent(book, chapter))
            EpubFile.clear(book.bookUrl)
            ActivityScenario.launch<ReadBookActivity>(readerIntent(book)).use { reader ->
                await { ReadBook.book?.bookUrl == book.bookUrl && ReadBook.curTextChapter?.isCompleted == true }
                dismissFirstRun(reader)
                val layout = checkNotNull(ReadBook.curTextChapter)
                val lines = layout.pages.flatMap { it.lines }
                val grid = lines.filter { it.tableCell != null }
                assertEquals(4, grid.size)
                val number = grid.single { it.text.contains("│1000") }
                val unit = grid.single { it.text.contains("│kg│") }
                assertSame(number.textPage, unit.textPage)
                assertEquals(number.lineTop, unit.lineTop, 0.01f)
                assertEquals(number.tableCell!!.right, unit.tableCell!!.left, 0.01f)
                assertFalse(lines.single { it.text.contains("说明") }.isTableRow)
                assertFalse(lines.single { it.text.contains("手写") }.isTableRow)
                for (line in grid) {
                    assertEquals(line.text, line.textPage.text.substring(line.pagePosition, line.pagePosition + line.text.length))
                }
                val speech = layout.getNeedReadAloud(0, false, 0)
                assertEquals(layout.pages.sumOf { it.text.length }, speech.length)
                assertTrue(speech.contains(" 数值 单位 ") && speech.contains(" 1000 kg "))
                assertTrue(speech.indexOf("数值") < speech.indexOf("1000"))
                assertTrue(speech.contains("│手写│文字│"))
                screenshot("epub-local-display-table")
            }
        }
    }

    @Test
    fun bothKindleFormatsPreserveEscapedInlineDisplayRows() {
        val html = """
            <div style="display:table"><div style="display:table-row">
              <span style="display:table-cell">A &amp; B</span>
              <span style="display:table-cell">C</span>
            </div></div>
        """.trimIndent()
        fun assertRow(fixture: Fixture) {
            val chapter = fixture.chapters.single()
            val text = checkNotNull(BookHelp.getContent(fixture.book, chapter))
            assertTrue(text.contains("│A &amp; B│C│"))
            assertEquals(listOf("│A &amp; B│C│"), MobiFile.tableRows(fixture.book, chapter))
        }
        mobiFixture(html).use { assertRow(it) }
        azw3Fixture(listOf("表格章" to html), includeNcx = false).use { assertRow(it) }
    }

    @Test
    fun mobiWithoutPageBreakKeepsItsTableAfterReopeningCachedText() {
        mobiFixture("""
            <table>
              <tr><th>列1</th><th>列2</th></tr>
              <tr><td>1&#x2009;000</td><td>kg</td></tr>
            </table>
            <p>下文</p>
        """.trimIndent()).use { fixture ->
            val book = fixture.book
            val chapter = fixture.chapters.single()
            assertEquals("0:filepos:0000000000", chapter.url)
            val text = checkNotNull(BookHelp.getContent(book, chapter))
            assertTrue(text.contains("┃列1┃列2┃") && text.contains("│1000│kg│"))
            assertTrue(text.contains("下文"))
            // MOBI normally reads the source directly. Exercise a saved chapter as well.
            BookHelp.saveText(book, chapter, text)
            MobiFile.clear(book.bookUrl)
            assertTrue(BookHelp.hasContent(book, chapter))
            ActivityScenario.launch<ReadBookActivity>(readerIntent(book)).use { reader ->
                await { ReadBook.book?.bookUrl == book.bookUrl && ReadBook.curTextChapter?.isCompleted == true }
                dismissFirstRun(reader)
                val lines = checkNotNull(ReadBook.curTextChapter).pages.flatMap { it.lines }
                    .filter { it.tableCell != null }
                assertEquals(2, lines.count { it.tableCell!!.header })
                val number = lines.single { it.text.contains("│1000") }
                val unit = lines.single { it.text.contains("│kg│") }
                assertSame(number.textPage, unit.textPage)
                assertEquals(number.lineTop, unit.lineTop, 0.01f)
                assertEquals(number.tableCell!!.right, unit.tableCell!!.left, 0.01f)
                screenshot("mobi-local-table-grid")
            }
        }
    }

    @Test
    fun azw3LastTocChapterKeepsItsTableAfterReopeningCachedText() {
        val leadIn = "<p>跨片段的前文末尾</p>"
        azw3Fixture(
            listOf("序章" to "<p>前文</p>", "表格章" to kf8TableMarkup),
            includeNcx = true,
            lastChapterLeadIn = leadIn,
        ).use { fixture ->
            val (first, last) = fixture.chapters
            val book = fixture.book
            assertEquals(listOf("序章", "表格章"), fixture.chapters.map { it.title })
            assertEquals("0:kindle:pos:fid:0000:off:0000000000", first.url)
            val lastOffset = leadIn.toByteArray().size.toString(32).uppercase().padStart(10, '0')
            assertEquals("1:kindle:pos:fid:0001:off:$lastOffset", last.url)
            assertEquals(last.url, first.getVariable("nextUrl"))
            assertTrue(last.getVariable("nextUrl").isEmpty())

            val preface = checkNotNull(BookHelp.getContent(book, first))
            assertTrue(preface.contains("前文") && preface.contains("跨片段的前文末尾"))
            assertFalse(preface.contains("1000") || preface.contains("下文"))
            val text = checkNotNull(BookHelp.getContent(book, last))
            assertKf8TableText(text)
            assertFalse(text.contains("前文"))
            BookHelp.saveText(book, last, text)
            MobiFile.clear(book.bookUrl)
            assertTrue(BookHelp.hasContent(book, last))

            book.durChapterIndex = last.index
            book.durChapterTitle = last.title
            appDb.bookDao.update(book)
            ActivityScenario.launch<ReadBookActivity>(readerIntent(book)).use { reader ->
                await { ReadBook.book?.bookUrl == book.bookUrl && ReadBook.curTextChapter?.isCompleted == true }
                dismissFirstRun(reader)
                awaitReaderChapter(last.index, last.url)
                val layout = checkNotNull(ReadBook.curTextChapter)
                val lines = layout.pages.flatMap { it.lines }.filter { it.tableCell != null }
                assertEquals(2, lines.count { it.tableCell!!.header })
                val number = lines.single { it.text.contains("│1000") }
                val unit = lines.single { it.text.contains("│kg│") }
                assertSame(number.textPage, unit.textPage)
                assertEquals(number.lineTop, unit.lineTop, 0.01f)
                assertEquals(number.tableCell!!.right, unit.tableCell!!.left, 0.01f)
                assertTrue(layout.pages.flatMap { it.lines }.any { it.text.contains("下文") })
                screenshot("azw3-last-chapter-table-grid")
            }
        }
    }

    @Test
    fun azw3WithoutNcxReadsTheOnlyChapter() {
        azw3Fixture(listOf("表格章" to kf8TableMarkup), includeNcx = false).use { fixture ->
            val chapter = fixture.chapters.single()
            assertEquals("0:kindle:pos:fid:0000:off:0000000000", chapter.url)
            assertTrue(chapter.getVariable("nextUrl").isEmpty())
            assertKf8TableText(checkNotNull(BookHelp.getContent(fixture.book, chapter)))
            val outside = chapter.copy(url = chapter.url.substringBeforeLast(':') + ":000000VVVV")
            assertTrue(MobiFile.getContent(fixture.book, outside).isNullOrBlank())
        }
    }

    private val kf8TableMarkup = """
        <table>
          <tr><th>列1</th><th>列2</th></tr>
          <tr><td>1&#x2009;000</td><td>kg</td></tr>
        </table>
        <p>下文</p>
    """.trimIndent()

    private fun assertKf8TableText(text: String) {
        assertTrue(text.contains("┃列1┃列2┃"))
        assertTrue(text.contains("│1000│kg│"))
        assertEquals(1, Regex("下文").findAll(text).count())
    }

    private fun azw3Fixture(
        chapters: List<Pair<String, String>>,
        includeNcx: Boolean,
        lastChapterLeadIn: String = "",
    ): Fixture {
        val file = File.createTempFile("kf8-table-", ".azw3", context.cacheDir)
        val title = "KF8 grid ${UUID.randomUUID()}"
        try {
            Kf8TestBook.write(file, title, chapters, includeNcx, lastChapterLeadIn)
            val book = LocalBook.importFile(file.toUri())
            try {
                assertTrue(book.isMobi)
                assertEquals(title, book.name)
                assertNotNull(appDb.bookDao.getBook(book.bookUrl))
                book.setPageAnim(PageAnim.noAnim)
                val toc = LocalBook.getChapterList(book)
                appDb.bookDao.update(book)
                appDb.bookChapterDao.insert(*toc.toTypedArray())
                return Fixture(file, book, toc)
            } catch (error: Throwable) {
                Fixture(file, book, emptyList()).close()
                throw error
            }
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    @Test
    fun mobiWithPageBreakStillIncludesTextOnBothSidesOnce() {
        for (tail in listOf("", "<mbp:pagebreak/>")) {
            mobiFixture("<p>甲段</p><mbp:pagebreak/><p>乙段</p>", tail).use { fixture ->
                val text = checkNotNull(BookHelp.getContent(fixture.book, fixture.chapters.single()))
                assertEquals("甲段乙段", text.filter { it in "甲乙段" })
            }
        }
    }

    private fun mobiFixture(body: String, tail: String = ""): Fixture {
        val html = "<html><head><title>Grid</title></head><body>$body</body></html>$tail".toByteArray()
        val title = "Grid".toByteArray()
        // Palm database with a header record and one uncompressed UTF-8 text record.
        val record0 = 78 + 2 * 8 + 2
        val titleOffset = 16 + 232
        val record1 = record0 + titleOffset + title.size
        val bytes = ByteBuffer.allocate(record1 + html.size).apply {
            put(title)
            position(60)
            put("BOOKMOBI".toByteArray())
            putShort(76, 2)
            putInt(78, record0)
            putInt(86, record1)
            putInt(90, 1)
            putShort(record0, 1)
            putInt(record0 + 4, html.size)
            putShort(record0 + 8, 1)
            putShort(record0 + 10, 4096)
            position(record0 + 16)
            put("MOBI".toByteArray())
            putInt(232) // Header size
            putInt(2) // Book
            putInt(65001) // UTF-8
            putInt(1) // Unique ID
            putInt(6) // KF6
            putInt(record0 + 84, titleOffset)
            putInt(record0 + 88, title.size)
            putInt(record0 + 108, -1) // No images.
            putInt(record0 + 244, -1) // No NCX.
            position(record0 + titleOffset)
            put(title)
            put(html)
        }
        val file = File.createTempFile("grid-", ".mobi", context.cacheDir)
        file.writeBytes(bytes.array())
        return fixture(file)
    }

    private fun fixture(asset: String): Fixture {
        val file = File.createTempFile("epub-hierarchy-", ".epub", context.cacheDir)
        instrumentation.context.assets.open(asset).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        return fixture(file)
    }

    private fun fixture(file: File): Fixture {
        val book = Book(bookUrl = file.absolutePath, originName = file.name,
            name = "${file.extension.uppercase()} ${UUID.randomUUID()}", type = BookType.local or BookType.text, charset = "UTF-8")
        book.setPageAnim(PageAnim.noAnim)
        book.setTocExpanded(true)
        val chapters = if (file.extension == "mobi") {
            LocalBook.getChapterList(book)
        } else {
            EpubFile.getChapterList(book)
        }
        book.totalChapterNum = chapters.size
        book.latestChapterTime = System.currentTimeMillis()
        book.durChapterTitle = chapters.first().title
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        return Fixture(file, book, chapters)
    }

    private class Fixture(val file: File, val book: Book, val chapters: List<BookChapter>) : AutoCloseable {
        override fun close() {
            BookHelp.clearCache(book)
            if (book.isMobi) MobiFile.clear(book.bookUrl) else EpubFile.clear(book.bookUrl)
            appDb.bookDao.delete(book)
            book.coverUrl?.let { File(it).delete() }
            file.delete()
        }
    }

    private fun identities(book: Book) = appDb.bookChapterDao.getChapterList(book.bookUrl).map {
        listOf(it.index, it.url, it.title, it.startFragmentId, it.endFragmentId, it.getVariable("nextUrl"))
    }
    private fun tocIntent(book: Book) = Intent(context, TocActivity::class.java).putExtra("bookUrl", book.bookUrl)
    private fun readerIntent(book: Book) = Intent(context, ReadBookActivity::class.java).putExtra("bookUrl", book.bookUrl)

    private fun awaitReaderChapter(index: Int, url: String) = await {
        // The selected chapter can already be current while the directory is still closing.
        var ready = false
        instrumentation.runOnMainSync {
            val chapter = ReadBook.curTextChapter
            ready = ReadBook.durChapterIndex == index && chapter?.isCompleted == true &&
                chapter.chapter.url == url && ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED).any { it is ReadBookActivity && it.hasWindowFocus() }
        }
        ready
    }

    private fun rows(): List<TocListItem>? {
        var items: List<TocListItem>? = null
        instrumentation.runOnMainSync { items = (recycler()?.adapter as? ChapterListAdapter)?.getItems()?.toList() }
        return items
    }

    private fun recycler(): RecyclerView? = ActivityLifecycleMonitorRegistry.getInstance()
        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<TocActivity>().firstOrNull()
        ?.supportFragmentManager?.fragments?.filterIsInstance<ChapterListFragment>()?.firstOrNull()
        ?.view?.findViewById(R.id.recycler_view)

    private fun clickNode(index: Int, arrow: Boolean = false) {
        await {
            var clicked = false
            instrumentation.runOnMainSync {
                val list = recycler() ?: return@runOnMainSync
                val adapter = list.adapter as? ChapterListAdapter ?: return@runOnMainSync
                val position = adapter.getItems().indexOfFirst { it.chapter.index == index }
                if (position < 0) return@runOnMainSync
                list.scrollToPosition(position)
                val row = list.findViewHolderForAdapterPosition(position)?.itemView ?: return@runOnMainSync
                clicked = (if (arrow) row.findViewById<View>(R.id.end_actions) else row).performClick()
            }
            clicked
        }
    }

    private fun assertVisibleIndent(index: Int, depth: Int) {
        await {
            var ready = false
            instrumentation.runOnMainSync {
                val list = recycler() ?: return@runOnMainSync
                val adapter = list.adapter as? ChapterListAdapter ?: return@runOnMainSync
                val position = adapter.getItems().indexOfFirst { it.chapter.index == index }
                list.scrollToPosition(position)
                val row = list.findViewHolderForAdapterPosition(position)?.itemView ?: return@runOnMainSync
                assertEquals(12.dpToPx() + depth * 10.dpToPx(), row.findViewById<View>(R.id.tv_chapter_item).paddingStart)
                ready = true
            }
            ready
        }
    }

    private fun scrollToTop() = instrumentation.runOnMainSync { recycler()?.scrollToPosition(0) }
    private fun reverse(scenario: ActivityScenario<TocActivity>) = scenario.onActivity { activity ->
        val menu = PopupMenu(activity, activity.window.decorView).menu
        activity.onCompatOptionsItemSelected(menu.add(0, R.id.menu_reverse_toc, 0, "Reverse"))
    }
    private fun search(scenario: ActivityScenario<TocActivity>, query: String) = scenario.onActivity { activity ->
        val search = activity.findViewById<TitleBar>(R.id.title_bar).menu.findItem(R.id.menu_search).actionView as SearchView
        assertTrue(search.findViewById<View>(androidx.appcompat.R.id.search_button).performClick())
        search.setQuery(query, false)
        assertFalse(search.isIconified)
    }
    private fun closeSearch(scenario: ActivityScenario<TocActivity>) = scenario.onActivity { activity ->
        val search = activity.findViewById<TitleBar>(R.id.title_bar).menu.findItem(R.id.menu_search).actionView as SearchView
        search.setQuery("", false)
        assertTrue(search.findViewById<View>(androidx.appcompat.R.id.search_close_btn).performClick())
    }
    private fun dismissFirstRun(reader: ActivityScenario<ReadBookActivity>) = reader.onActivity { activity ->
        activity.supportFragmentManager.fragments.filterIsInstance<ClickActionConfigDialog>()
            .forEach { it.view?.findViewById<View>(R.id.iv_close)?.performClick() }
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        await {
            var settled = false
            instrumentation.runOnMainSync {
                val list = recycler()
                settled = list == null || (!list.isComputingLayout && list.itemAnimator?.isRunning != true)
            }
            settled
        }
        SystemClock.sleep(100)
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        assertTrue("EPUB directory or reader did not reach the expected state", condition())
    }
}
