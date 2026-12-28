package io.legado.app.ui.association

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.os.Process
import android.view.View
import androidx.core.content.FileProvider
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.ViewModelProvider
import androidx.preference.Preference
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.openActionBarOverflowOrOptionsMenu
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.hasSibling
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.HighlightRule
import io.legado.app.data.entities.HighlightRuleFile
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isImportFailed
import io.legado.app.help.book.isImportPending
import io.legado.app.help.book.getLocalUri
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.BackupConfig
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.import.local.ImportBookActivity
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.config.ConfigTag
import io.legado.app.ui.config.OtherConfigFragment
import io.legado.app.ui.file.HandleFileActivity
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.utils.FileDoc
import io.legado.app.utils.GSON
import io.legado.app.utils.defaultSharedPreferences
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class SharedFileImportTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefs = context.defaultSharedPreferences
    private val savedPrefs = HashMap(prefs.all)
    private val savedIgnore = HashMap(BackupConfig.ignoreConfig)
    private val savedLocal = listOf("privacyPolicyOk", "readHelpVersion", "readMenuHelpVersion")
        .associateWith { LocalConfig.all[it] }
    private val savedBackupTime = LocalConfig.lastBackup
    private val id = UUID.randomUUID().toString()
    private val directory = File(context.cacheDir, "shared-file-$id")
    private val books = arrayListOf<Book>()
    private val sources = arrayListOf<BookSource>()
    private val rules = arrayListOf<HighlightRule>()
    private val replacements = arrayListOf<ReplaceRule>()
    private val txtTocRules = arrayListOf<TxtTocRule>()

    @Before fun setUp() {
        directory.mkdirs()
        File(directory, "books").mkdirs()
        prefs.edit().putBoolean(PreferKey.cronet, false)
            .putBoolean(PreferKey.autoBackup, false)
            .putString(PreferKey.defaultBookTreeUri, File(directory, "books").path)
            .putBoolean(PreferKey.onlyLatestBackup, true).commit()
        LocalConfig.edit().putBoolean("privacyPolicyOk", true)
            .putInt("readHelpVersion", 1).putInt("readMenuHelpVersion", 1).commit()
    }

    @After fun tearDown() {
        closeReaders()
        rules.forEach { rule -> appDb.highlightRuleDao.all.find { it.uuid == rule.uuid }
            ?.let { appDb.highlightRuleDao.delete(it) } }
        replacements.forEach { appDb.replaceRuleDao.delete(it) }
        txtTocRules.forEach { appDb.txtTocRuleDao.delete(it) }
        books.forEach { book ->
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookDao.delete(book)
            BookHelp.clearCache(book)
        }
        sources.forEach { appDb.bookSourceDao.delete(it) }
        BackupConfig.ignoreConfig.clear()
        BackupConfig.ignoreConfig.putAll(savedIgnore)
        prefs.edit().clear().apply {
            savedPrefs.forEach { (key, value) ->
                when (value) {
                    is String -> putString(key, value)
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is Set<*> -> { @Suppress("UNCHECKED_CAST") putStringSet(key, value as Set<String>) }
                }
            }
        }.commit()
        LocalConfig.edit().apply {
            savedLocal.forEach { (key, value) ->
                when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                }
            }
        }.commit()
        LocalConfig.lastBackup = savedBackupTime
        directory.deleteRecursively()
    }

    @Test(timeout = 120_000) fun sharedBookListConfirmsThenUsesEnabledSourceSearchAndPersistsTheMatchedBook() {
        val name = "Shared book $id"
        val author = "Shared author"
        val missing = "Missing book $id"
        val mixed = AtomicBoolean()
        val requests = AtomicInteger()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                requests.incrementAndGet()
                if (mixed.get()) {
                    if (session.parameters["key"]?.firstOrNull() == missing) return newFixedLengthResponse("<html></html>")
                    Thread.sleep(600)
                }
                return newFixedLengthResponse("<article><h2>$name</h2><span class='author'>$author</span>" +
                    "<a href='/book/$id'>Details</a></article>")
            }
        }.apply { start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        val source = BookSource("http://127.0.0.1:${server.listeningPort}", "Share fixture",
            customOrder = Int.MIN_VALUE, searchUrl = "/search?key={{key}}",
            ruleSearch = SearchRule(bookList = "article", name = "h2@text", author = ".author@text", bookUrl = "a@href"))
        sources.add(source)
        appDb.bookSourceDao.insert(source)
        val file = File(directory, "renamed-list.json").apply {
            writeText(GSON.toJson(listOf(
                mapOf("name" to name, "author" to author, "intro" to "intro"),
                mapOf("name" to missing, "author" to author),
            )))
        }
        try {
            launchShare(file, "application/json").use { scenario ->
                awaitDialog(scenario)
                onView(withText(R.string.book_list_import_preview)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText("$missing · $author")).inRoot(isDialog()).perform(click())
                onView(withText("$missing · $author")).inRoot(isDialog()).check(matches(not(isChecked())))
                assertFalse(appDb.bookDao.has(name, author))
                assertEquals(0, requests.get())
                scenario.recreate()
                awaitDialog(scenario)
                onView(withText("$missing · $author")).inRoot(isDialog()).check(matches(not(isChecked())))
                onView(withText("$name · $author")).inRoot(isDialog()).check(matches(isChecked()))
                assertEquals(0, requests.get())
                assertFalse(appDb.bookDao.has(name, author))
                screenshot("share-bookshelf-confirmation")
                onView(withId(R.id.tv_ok)).inRoot(isDialog()).perform(click())
                await { appDb.bookDao.getBook(name, author)?.isImportPending == false }
                assertFalse(appDb.bookDao.has(missing, author))
                await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
                val book = checkNotNull(appDb.bookDao.getBook(name, author))
                books.add(book)
                assertEquals("${source.bookSourceUrl}/book/$id", book.bookUrl)
                assertEquals(source.bookSourceUrl, book.origin)
                assertTrue(requests.get() > 0)
            }
            val savedEnabled = appDb.bookSourceDao.allEnabled.filter { it.bookSourceUrl != source.bookSourceUrl }
            savedEnabled.forEach { appDb.bookSourceDao.enable(it.bookSourceUrl, false) }
            try {
                appDb.bookDao.delete(books.single())
                mixed.set(true)
                requests.set(0)
                file.writeText(GSON.toJson(listOf(mapOf("name" to missing, "author" to author),
                    mapOf("name" to name, "author" to author))))
                launchShare(file, "application/json").use { scenario ->
                    awaitDialog(scenario)
                    onView(withId(R.id.tv_ok)).inRoot(isDialog()).perform(click())
                    await {
                        appDb.bookDao.getBook(name, author)?.isImportPending == false &&
                            appDb.bookDao.getBook(missing, author)?.isImportFailed == true
                    }
                    val failed = checkNotNull(appDb.bookDao.getBook(missing, author))
                    books.add(failed)
                    assertFalse(failed.canUpdate)
                    assertTrue(failed.bookUrl.startsWith("legado-importing://"))
                    assertTrue(requests.get() >= 2)
                    assertEquals(source.bookSourceUrl, appDb.bookDao.getBook(name, author)!!.origin)
                }
            } finally { savedEnabled.forEach { appDb.bookSourceDao.enable(it.bookSourceUrl, true) } }
        } finally { server.stop() }
    }

    @Test(timeout = 120_000) fun rawAndTypedHighlightFilesUseTheHighlightPreviewWhileReplacementFilesKeepTheirRoute() {
        for (typed in listOf(false, true)) {
            val rule = HighlightRule(name = "Shared highlight $typed", pattern = "target-$id-$typed",
                style = """{"bold":true,"textColor":123456,"fill":123456,"fillShape":"PILL","pillPaddingScale":1.5}""", group = "Share group",
                applyToTitle = true, applyToBody = false, isEnabled = false)
            rules.add(rule)
            val file = File(directory, "unrelated-$typed.json").apply {
                writeText(GSON.toJson(if (typed) HighlightRuleFile(HighlightRuleFile.TYPE, listOf(rule)) else listOf(rule)))
            }
            launchShare(file, "application/octet-stream").use { scenario ->
                awaitDialog(scenario)
                onView(withText(rule.name)).check(matches(isDisplayed()))
                assertFalse(appDb.highlightRuleDao.all.any { it.uuid == rule.uuid })
                screenshot("share-highlight-$typed")
                onView(withId(R.id.tv_ok)).perform(click())
                await { appDb.highlightRuleDao.all.any { it.uuid == rule.uuid } }
                val saved = appDb.highlightRuleDao.all.single { it.uuid == rule.uuid }
                assertEquals(rule.styleObj(), saved.styleObj())
                assertEquals(rule.pattern, saved.pattern)
                assertEquals(rule.group, saved.group)
                assertEquals(rule.applyToBody, saved.applyToBody)
                assertFalse(saved.isEnabled)
            }
        }
        val rule = ReplaceRule(id = System.currentTimeMillis(), name = "Shared replacement", pattern = id, replacement = "changed")
        replacements.add(rule)
        val file = File(directory, "misleading-highlight-name.json").apply { writeText(GSON.toJson(listOf(rule))) }
        launchShare(file, "application/json").use { scenario ->
            awaitDialog(scenario)
            onView(withText(R.string.import_replace_rule)).check(matches(isDisplayed()))
            onView(withText(rule.name)).check(matches(isDisplayed()))
            onView(withId(R.id.tv_ok)).perform(click())
            await { appDb.replaceRuleDao.all.any { it.id == rule.id } }
            assertEquals("changed", appDb.replaceRuleDao.all.single { it.id == rule.id }.replacement)
            assertFalse(appDb.highlightRuleDao.all.any { it.pattern == id })
        }
    }

    @Test(timeout = 120_000) fun txtTocPreviewSelectsChangedContentAndPersistsOnlyAfterConfirmation() {
        val original = TxtTocRule(id = System.nanoTime(), name = "TXT update",
            rule = "^Old (\\d+)$", replacement = "$0", example = "Old 1", serialNumber = 12)
        val unchanged = original.copy(id = original.id + 1, name = "TXT unchanged")
        val updated = original.copy(rule = "^New (\\d+)$", replacement = "$1",
            example = "New 1", serialNumber = 13, enable = false)
        val added = original.copy(id = original.id + 2, name = "TXT new", rule = "^Added (\\d+)$")
        val candidates = listOf(updated, unchanged, added)
        candidates.forEach { assertNull(appDb.txtTocRuleDao.get(it.id)) }
        txtTocRules.addAll(candidates)
        appDb.txtTocRuleDao.insert(original, unchanged)
        val file = File(directory, "txt-toc-rules.json").apply { writeText(GSON.toJson(candidates)) }

        launchShare(file, "application/json").use { scenario ->
            awaitDialog(scenario)
            onView(withText(R.string.import_txt_toc_rule)).inRoot(isDialog()).check(matches(isDisplayed()))
            for ((rule, status, selected) in listOf(
                Triple(updated, R.string.import_status_update, true),
                Triple(unchanged, R.string.import_status_exist, false),
                Triple(added, R.string.import_status_new, true)
            )) {
                val name = allOf(withId(R.id.cb_source_name), withText(rule.name))
                onView(name).inRoot(isDialog()).check(matches(if (selected) isChecked() else not(isChecked())))
                onView(allOf(withId(R.id.tv_source_state), hasSibling(name))).inRoot(isDialog())
                    .check(matches(withText(status)))
            }
            assertEquals(GSON.toJson(original), GSON.toJson(appDb.txtTocRuleDao.get(original.id)))
            assertEquals(GSON.toJson(unchanged), GSON.toJson(appDb.txtTocRuleDao.get(unchanged.id)))
            assertNull(appDb.txtTocRuleDao.get(added.id))
            screenshot("share-txt-toc-preview")
            onView(withId(R.id.tv_ok)).inRoot(isDialog()).perform(click())
            await { appDb.txtTocRuleDao.get(updated.id)?.rule == updated.rule &&
                appDb.txtTocRuleDao.get(added.id) != null }
            candidates.forEach { rule ->
                assertEquals(GSON.toJson(rule), GSON.toJson(appDb.txtTocRuleDao.get(rule.id)))
            }
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
    }

    @Test(timeout = 120_000) fun actualBackupZipConfirmsBeforeRestoringBooksSourcesRulesAndSettings() = runBlocking {
        val source = BookSource("https://shared-backup-$id.invalid", "Backup source")
        val book = Book(bookUrl = "${source.bookSourceUrl}/book", origin = source.bookSourceUrl,
            name = "Backup book $id", author = "Author", durChapterIndex = 7)
        val rule = HighlightRule(name = "Backup rule $id", pattern = id,
            style = """{"bold":true,"fill":123456,"fillShape":"PILL","pillPaddingScale":1.75}""")
        sources.add(source); books.add(book); rules.add(rule)
        appDb.bookSourceDao.insert(source)
        appDb.bookDao.insert(book)
        appDb.highlightRuleDao.insert(rule)
        val marker = "shared-backup-$id"
        prefs.edit().putString(marker, "restored value").commit()
        BackupConfig.contentKeys.forEach { BackupConfig.ignoreConfig[it] = true }
        listOf(BackupConfig.bookshelfContentKey, BackupConfig.annotationContentKey,
            BackupConfig.sourceContentKey, BackupConfig.settingContentKey)
            .forEach { BackupConfig.ignoreConfig[it] = false }
        val output = File(directory, "backup").apply { mkdirs() }
        Backup.backupLocked(context, output.path, uploadWebDav = false)
        val archive = output.listFiles()!!.single { it.extension == "zip" }
        ZipFile(archive).use { zip ->
            listOf("bookshelf.json", "bookSource.json", "highlightRule.json", "config.xml")
                .forEach { assertNotNull(it, zip.getEntry(it)) }
        }
        val renamed = File(directory, "any-name.zip")
        archive.copyTo(renamed)
        appDb.bookDao.delete(book)
        appDb.bookSourceDao.delete(source)
        appDb.highlightRuleDao.all.find { it.uuid == rule.uuid }!!.let { appDb.highlightRuleDao.delete(it) }
        prefs.edit().remove(marker).commit()
        launchShare(renamed, "application/zip").use { scenario ->
            awaitDialog(scenario)
            onView(withText(R.string.restore_confirmation)).inRoot(isDialog()).check(matches(isDisplayed()))
            assertFalse(appDb.bookDao.has(book.bookUrl))
            screenshot("share-backup-confirmation")
            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
        }
        assertFalse(appDb.bookDao.has(book.bookUrl))
        assertFalse(prefs.contains(marker))
        launchShare(renamed, "application/zip").use { scenario ->
            awaitDialog(scenario)
            lateinit var model: FileAssociationViewModel
            scenario.onActivity { model = ViewModelProvider(it)[FileAssociationViewModel::class.java] }
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            await { model.importedData.value == true }
            assertEquals("restored value", prefs.getString(marker, null))
            assertEquals(7, appDb.bookDao.getBook(book.bookUrl)!!.durChapterIndex)
            assertEquals(source.bookSourceName, appDb.bookSourceDao.getBookSource(source.bookSourceUrl)!!.bookSourceName)
            assertEquals(rule.styleObj(), appDb.highlightRuleDao.all.single { it.uuid == rule.uuid }.styleObj())
        }
    }

    @Test(timeout = 120_000) fun sharedTxtEpubPdfAndBookZipCopyDurablyAndOpenTheRealReader() {
        val txt = File(directory, "shared-txt-$id.txt").apply { writeText("Chapter one\n" + "SHARED_TEXT_VISIBLE $id\n".repeat(20)) }
        val epub = File(directory, "shared-epub-$id.epub").apply {
            instrumentation.context.assets.open("issue1074-containers-fragments.epub").use { input -> outputStream().use(input::copyTo) }
        }
        val pdf = File(directory, "shared-pdf-$id.pdf").apply {
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(600, 800, 1).create())
                page.canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 100, 170) }
                page.canvas.drawRect(24f, 24f, 576f, 120f, paint)
                paint.color = Color.WHITE
                paint.textSize = 32f
                page.canvas.drawText("SHARED PDF VISIBLE", 40f, 85f, paint)
                document.finishPage(page)
                outputStream().use(document::writeTo)
            } finally { document.close() }
        }
        listOf(txt to "text/plain", epub to "application/epub+zip", pdf to "application/pdf").forEach { (file, mime) ->
            val expected = file.readBytes()
            launchShare(file, mime).use { scenario ->
                confirmLocalPreview(scenario)
                val copied = File(directory, "books/${file.name}")
                await { copied.isFile && appDb.bookDao.has(copied.path) }
                val book = appDb.bookDao.getBook(copied.path)!!
                books.add(book)
                assertArrayEquals(expected, copied.readBytes())
                assertTrue(file.delete())
                openReader(book)
                awaitReader(book)
                val chapters = appDb.bookChapterDao.getChapterList(book.bookUrl)
                assertTrue(chapters.isNotEmpty())
                assertFalse(LocalBook.getContent(book, chapters.first()).isNullOrBlank())
                if (file.extension == "pdf") await { pdfMarkerIsVisible() }
                screenshot("share-reader-${copied.extension}")
                closeReaders()
            }
        }
        val archive = File(directory, "book-container.zip")
        val chapter = "Ordinary archive text $id"
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("archive-$id.txt")); zip.write(chapter.toByteArray()); zip.closeEntry()
        }
        launchShare(archive, "application/zip").use { scenario ->
            confirmLocalPreview(scenario)
            val path = File(directory, "books/archive-$id.txt").path
            await { appDb.bookDao.has(path) }
            val book = appDb.bookDao.getBook(path)!!
            openReader(book)
            books.add(book)
            awaitReader(book)
            val renderedPages = ReadBook.curTextChapter!!.pages.map { it.text }
            screenshot("share-reader-zip")
            assertEquals(chapter, File(path).readText())
            assertTrue("Expected archive text <$chapter>; rendered pages: $renderedPages",
                renderedPages.any { it.contains(chapter) })
            closeReaders()
        }
    }

    @Test(timeout = 120_000) fun firstSharedBookRetainsItsSelectedBatchAcrossRecreationAndTheFolderResult() {
        prefs.edit().remove(PreferKey.defaultBookTreeUri).commit()
        val file = File(directory, "first-share-$id.txt").apply { writeText("FIRST_SHARED_STREAM $id\n".repeat(15)) }
        val folderRequests = AtomicInteger()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className != HandleFileActivity::class.java.name) return null
                assertEquals(HandleFileContract.DIR_SYS, intent.getIntExtra("mode", -1))
                folderRequests.incrementAndGet()
                val activity = listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED)
                    .flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                    .filterIsInstance<FileAssociationActivity>().single()
                val model = ViewModelProvider(activity)[FileAssociationViewModel::class.java]
                assertEquals(1, model.pendingLocalBooks.size)
                assertTrue(model.choosingLocalBookDirectory)
                assertNotNull(activity.supportFragmentManager.findFragmentByTag("sharedLocalBooks"))
                return Instrumentation.ActivityResult(Activity.RESULT_OK,
                    Intent().setData(Uri.fromFile(File(directory, "books"))))
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            launchShare(file, "text/plain").use { scenario ->
                awaitLocalPreview(scenario)
                assertEquals(0, folderRequests.get())
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertEquals(1, activity.supportFragmentManager.fragments.filterIsInstance<ImportLocalBookDialog>().size)
                }
                awaitLocalPreview(scenario)
                confirmLocalPreview(scenario)
                onView(withText(R.string.shared_local_books_storage)).inRoot(isDialog()).check(matches(isDisplayed()))
                screenshot("share-local-folder-after-confirmation")
                onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                val copied = File(directory, "books/${file.name}")
                await { copied.exists() && appDb.bookDao.has(copied.path) }
                val book = appDb.bookDao.getBook(copied.path)!!
                books.add(book)
                assertEquals(1, folderRequests.get())
                assertEquals(file.readText(), copied.readText())
                openReader(book)
                awaitReader(book)
                assertTrue(ReadBook.curTextChapter!!.pages.any { it.text.contains("FIRST_SHARED_STREAM") })
                closeReaders()
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test(timeout = 120_000) fun saveFolderMenusUpdateTheSharedSettingWithoutMovingExistingBooks() {
        AppConfig.importBookPath = directory.path
        val oldFile = File(directory, "books/old-menu-$id.txt").apply { writeText("ORIGINAL MENU BOOK") }
        val oldBook = LocalBook.importFile(Uri.fromFile(oldFile)).also(books::add)
        val newDirectory = File(directory, "changed").apply { mkdirs() }
        val settingsDirectory = File(directory, "settings-changed").apply { mkdirs() }
        val defaultUri = Uri.fromFile(File(checkNotNull(context.getExternalFilesDir(null)), "books")).toString()
        val finalDirectory = File(directory, "preview-changed").apply { mkdirs() }
        var destination = newDirectory
        val requests = AtomicInteger()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className != HandleFileActivity::class.java.name) return null
                assertEquals(HandleFileContract.DIR_SYS, intent.getIntExtra("mode", -1))
                requests.incrementAndGet()
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(destination)))
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch<ImportBookActivity>(Intent(context, ImportBookActivity::class.java)).use {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                    onView(withText(R.string.tip_perm_request_storage)).inRoot(isDialog())
                        .check(matches(isDisplayed()))
                    // Declining the existing scan permission must still leave the save-folder menu usable.
                    pressBack()
                }
                openActionBarOverflowOrOptionsMenu(context)
                onView(withText(R.string.local_book_save_path)).inRoot(isPlatformPopup()).perform(click())
                onView(withText(R.string.local_book_save_path)).inRoot(isDialog()).check(matches(isDisplayed()))
                screenshot("local-import-save-folder-menu")
                onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                await { AppConfig.defaultBookTreeUri == Uri.fromFile(newDirectory).toString() }
            }
            destination = settingsDirectory
            val settingsIntent = Intent(context, ConfigActivity::class.java)
                .putExtra("configTag", ConfigTag.OTHER_CONFIG)
            ActivityScenario.launch<ConfigActivity>(settingsIntent).use { settings ->
                fun openFolderSetting(expected: String) {
                    settings.onActivity {
                        val fragment = it.supportFragmentManager.findFragmentByTag(ConfigTag.OTHER_CONFIG)
                            as OtherConfigFragment
                        val preference = fragment.findPreference<Preference>(PreferKey.defaultBookTreeUri)!!
                        assertEquals(expected, preference.summary?.toString())
                        preference.performClick()
                    }
                    onView(withText(containsString(expected))).inRoot(isDialog()).check(matches(isDisplayed()))
                }
                openFolderSetting(Uri.fromFile(newDirectory).toString())
                pressBack()
                openFolderSetting(Uri.fromFile(newDirectory).toString())
                onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                await { AppConfig.defaultBookTreeUri == Uri.fromFile(settingsDirectory).toString() }
                openFolderSetting(Uri.fromFile(settingsDirectory).toString())
                screenshot("other-settings-book-save-folder")
                onView(withText(R.string.shared_local_books_private)).inRoot(isDialog()).perform(click())
                await { AppConfig.defaultBookTreeUri == defaultUri }
                openFolderSetting(defaultUri)
                pressBack()
                assertEquals(directory.path, AppConfig.importBookPath)
            }
            destination = finalDirectory
            val source = File(directory, "menu-share-$id.txt").apply { writeText("MENU SHARED BOOK") }
            launchShare(source, "text/plain").use { scenario ->
                awaitLocalPreview(scenario)
                onView(withContentDescription(androidx.appcompat.R.string.abc_action_menu_overflow_description))
                    .inRoot(isDialog()).perform(click())
                onView(withText(R.string.local_book_save_path)).inRoot(isPlatformPopup()).perform(click())
                onView(withText(containsString(defaultUri))).inRoot(isDialog()).check(matches(isDisplayed()))
                screenshot("share-local-preview-save-folder-menu")
                onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                await { AppConfig.defaultBookTreeUri == Uri.fromFile(finalDirectory).toString() }
                assertTrue(finalDirectory.listFiles()!!.isEmpty())
                confirmLocalPreview(scenario)
                val copy = File(finalDirectory, source.name)
                await { appDb.bookDao.has(copy.path) }
                books.add(appDb.bookDao.getBook(copy.path)!!)
                assertArrayEquals(source.readBytes(), copy.readBytes())
            }
            assertEquals(3, requests.get())
            assertEquals("ORIGINAL MENU BOOK", oldFile.readText())
            assertEquals(oldBook, appDb.bookDao.getBook(oldBook.bookUrl))
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test(timeout = 120_000) fun baseDialogKeepsItsTagForQueuedDuplicateRequestsAndRecreation() {
        val file = File(directory, "dialog-tag-$id.txt").apply { writeText("DIALOG TEST") }
        launchShare(file, "text/plain").use { scenario ->
            awaitLocalPreview(scenario)
            scenario.onActivity { activity ->
                val manager = activity.supportFragmentManager
                val dialog = SharedImportTagTestDialog()
                dialog.show(manager, "retainedTag")
                dialog.show(manager, "retainedTag")
                manager.executePendingTransactions()
                assertSame(dialog, manager.findFragmentByTag("retainedTag"))
                assertEquals(1, manager.fragments.filterIsInstance<SharedImportTagTestDialog>().size)
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                val manager = activity.supportFragmentManager
                val dialog = manager.findFragmentByTag("retainedTag") as SharedImportTagTestDialog
                dialog.show(manager, "retainedTag")
                manager.executePendingTransactions()
                assertEquals(1, manager.fragments.filterIsInstance<SharedImportTagTestDialog>().size)
                dialog.dismissNow()
                dialog.show(manager, "retainedTag")
                manager.executePendingTransactions()
                assertSame(dialog, manager.findFragmentByTag("retainedTag"))
                dialog.dismissNow()
            }
        }
    }

    @Test(timeout = 120_000) fun archivePreviewsEverySupportedTypeAndOnlyImportsTheSelection() {
        val pdfFile = File(directory, "batch-$id.pdf")
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(300, 400, 1).create())
            page.canvas.drawColor(Color.WHITE)
            pdf.finishPage(page)
            pdfFile.outputStream().use(pdf::writeTo)
        } finally { pdf.close() }
        val contents = linkedMapOf(
            "alpha-$id.txt" to "ALPHA $id".toByteArray(),
            "omit-$id.pdf" to pdfFile.readBytes(),
            "nested/gamma-$id.TXT" to "GAMMA $id".toByteArray(),
            "batch-$id.epub" to instrumentation.context.assets.open("issue1074-containers-fragments.epub").use { it.readBytes() },
            pdfFile.name to pdfFile.readBytes(),
            "notes.json" to "{}".toByteArray(), "picture.jpg" to byteArrayOf(1, 2, 3))
        val archive = File(directory, "five-books-$id.zip")
        writeArchive(archive, contents)
        val original = archive.readBytes()
        val previousBook = ReadBook.book?.bookUrl
        lateinit var previewCover: File
        lateinit var omittedCover: File
        lateinit var coverBytes: ByteArray
        lateinit var acceptedCover: File
        launchShare(archive, "application/zip").use { scenario ->
            awaitLocalPreview(scenario)
            lateinit var model: FileAssociationViewModel
            scenario.onActivity { model = ViewModelProvider(it)[FileAssociationViewModel::class.java] }
            val items = model.localBookBatch.value!!
            assertEquals(5, items.size)
            assertEquals(setOf("txt", "epub", "pdf"), items.map { it.file.name.substringAfterLast('.').lowercase() }.toSet())
            assertEquals(previousBook, ReadBook.book?.bookUrl)
            items.forEach { assertFalse(appDb.bookDao.has(it.preview!!.name, it.preview.author)) }
            val omitted = items.indexOfFirst { it.file.name.startsWith("omit-") }
            previewCover = File(checkNotNull(items.single { it.file.name == pdfFile.name }.preview!!.coverUrl))
            omittedCover = File(checkNotNull(items[omitted].preview!!.coverUrl))
            assertTrue(previewCover.length() > 0)
            assertTrue(omittedCover.length() > 0)
            coverBytes = previewCover.readBytes()
            scenario.onActivity { activity ->
                activity.supportFragmentManager.findFragmentByTag("sharedLocalBooks")!!.requireView()
                    .findViewById<RecyclerView>(R.id.recycler_view).scrollToPosition(omitted)
            }
            val omittedBook = items[omitted].preview!!
            val label = if (omittedBook.author.isBlank()) omittedBook.name
                else "${omittedBook.name} / ${omittedBook.author}"
            onView(withText(label)).inRoot(isDialog()).perform(click())
            assertEquals(4, model.selectedLocalBooks.size)
            scenario.recreate()
            awaitLocalPreview(scenario)
            scenario.onActivity { activity ->
                assertEquals(1, activity.supportFragmentManager.fragments.filterIsInstance<ImportLocalBookDialog>().size)
            }
            assertEquals(4, model.selectedLocalBooks.size)
            screenshot("share-local-archive-selection")
            val selected = items.filter { it.file.uri in model.selectedLocalBooks }
            confirmLocalPreview(scenario)
            await { model.importedLocalBooks.value == true }
            assertEquals(previousBook, ReadBook.book?.bookUrl)
            selected.forEach { item ->
                val book = appDb.bookDao.getBook(File(directory, "books/${item.file.name}").path)!!
                books.add(book)
                assertEquals(item.preview!!.name, book.name)
                assertArrayEquals(contents.entries.single { File(it.key).name == item.file.name }.value,
                    File(book.bookUrl).readBytes())
                if (item.file.name == pdfFile.name) {
                    assertEquals(LocalBook.getCoverPath(book), book.coverUrl)
                    acceptedCover = File(book.coverUrl!!)
                    assertNotEquals(previewCover.path, acceptedCover.path)
                }
            }
            assertFalse(appDb.bookDao.has(items[omitted].preview!!.name, items[omitted].preview!!.author))
            assertFalse(File(directory, "books/${items[omitted].file.name}").exists())
            assertArrayEquals(original, archive.readBytes())
            assertEquals(File(directory, "books").path, AppConfig.defaultBookTreeUri)
        }
        await { !previewCover.exists() && !omittedCover.exists() }
        assertArrayEquals(coverBytes, acceptedCover.readBytes())
        lateinit var cancelledCover: File
        launchShare(pdfFile, "application/pdf").use { scenario ->
            awaitLocalPreview(scenario)
            scenario.onActivity {
                val preview = ViewModelProvider(it)[FileAssociationViewModel::class.java]
                    .localBookBatch.value!!.single().preview!!
                cancelledCover = File(preview.coverUrl!!)
                assertTrue(cancelledCover.length() > 0)
                assertFalse(appDb.bookDao.has(preview.name, preview.author))
            }
            onView(withId(R.id.tv_cancel)).inRoot(isDialog()).perform(click())
        }
        await { !cancelledCover.exists() }
        assertArrayEquals(coverBytes, acceptedCover.readBytes())
        assertArrayEquals(original, archive.readBytes())
    }

    @Test(timeout = 120_000) fun multipleSharesKeepAllThreeIdentityConflictsAndOriginalFiles() {
        AppConfig.bookImportFileName = "name='Shared identity $id';author='Shared author';"
        val existingFile = File(directory, "books/one.txt").apply { writeText("EXISTING BOOK") }
        val existing = LocalBook.importFile(Uri.fromFile(existingFile)).also(books::add)
        val missingOriginal = Book(bookUrl = File(directory, "books/two.txt").path,
            originName = "two.txt", name = "Missing original $id", author = "Preserved author")
        appDb.bookDao.insert(missingOriginal)
        books.add(missingOriginal)
        val originals = listOf("one.txt", "two.txt", "three.txt").mapIndexed { index, name ->
            File(directory, name).apply { writeText("SHARED COPY $index $id") }
        }
        val unsupported = File(directory, "ignore.png").apply { writeBytes(byteArrayOf(1, 2)) }
        launchMultipleShare(originals + unsupported).use { scenario ->
            awaitLocalPreview(scenario)
            lateinit var model: FileAssociationViewModel
            scenario.onActivity { model = ViewModelProvider(it)[FileAssociationViewModel::class.java] }
            val preview = model.localBookBatch.value!!.map { it.preview!! }
            assertEquals(listOf(2, 3, 4).map { "${existing.name} ($it)" }, preview.map { it.name })
            assertEquals(3, preview.size)
            preview.forEach { assertFalse(appDb.bookDao.has(it.name, it.author)) }
            screenshot("share-local-multiple-conflicts")
            confirmLocalPreview(scenario)
            await { model.importedLocalBooks.value == true }
            preview.forEachIndexed { index, item ->
                val copy = appDb.bookDao.getBook(item.name, item.author)!!
                books.add(copy)
                assertNotEquals(existing.bookUrl, copy.bookUrl)
                assertArrayEquals(originals[index].readBytes(), File(copy.bookUrl).readBytes())
                assertTrue(originals[index].isFile)
            }
            assertEquals("EXISTING BOOK", existingFile.readText())
            assertEquals(existing, appDb.bookDao.getBook(existing.bookUrl))
            assertEquals(missingOriginal.name, appDb.bookDao.getBook(missingOriginal.bookUrl)!!.name)
            assertFalse(File(missingOriginal.bookUrl).exists())
            assertFalse(File(directory, "books/ignore.png").exists())
        }
    }

    @Test(timeout = 120_000) fun archiveRejectsBooksMixedWithRecognizedRulesBeforeWritingEitherType() {
        val rule = HighlightRule(name = "Mixed archive $id", pattern = id, style = "{\"bold\":true}")
        val archive = File(directory, "mixed-types-$id.zip")
        writeArchive(archive, linkedMapOf("book-$id.txt" to "BOOK $id".toByteArray(),
            "highlightRule.json" to GSON.toJson(HighlightRuleFile(HighlightRuleFile.TYPE, listOf(rule))).toByteArray()))
        val original = archive.readBytes()
        launchShare(archive, "application/zip").use { scenario ->
            onView(withText(R.string.shared_local_books_mixed_types)).inRoot(isDialog()).check(matches(isDisplayed()))
            scenario.onActivity {
                assertNull(it.supportFragmentManager.findFragmentByTag("sharedLocalBooks"))
                assertFalse(it.findViewById<android.view.View>(R.id.rotate_loading).isShown)
            }
            assertTrue(File(directory, "books").listFiles()!!.isEmpty())
            assertFalse(appDb.highlightRuleDao.all.any { it.uuid == rule.uuid })
            screenshot("share-local-mixed-types-rejected")
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            assertArrayEquals(original, archive.readBytes())
        }
    }

    @Test(timeout = 120_000) fun archiveCombinesSameCategoryJsonIntoItsExistingSelectionPreview() {
        val imported = (1..3).map { index ->
            HighlightRule(name = "Archive highlight $index $id", pattern = "$index-$id", style = "{\"bold\":true}")
        }
        rules.addAll(imported)
        val archive = File(directory, "rules-$id.zip")
        writeArchive(archive, linkedMapOf("unrelated.json" to GSON.toJson(imported.take(2)).toByteArray(),
            "typed.json" to GSON.toJson(HighlightRuleFile(HighlightRuleFile.TYPE, imported.drop(2))).toByteArray(),
            "ignored.json" to "{}".toByteArray(), "picture.jpg" to byteArrayOf(1, 2)))
        val original = archive.readBytes()
        launchShare(archive, "application/zip").use { scenario ->
            awaitDialog(scenario)
            imported.forEach { rule ->
                onView(withText(rule.name)).inRoot(isDialog()).check(matches(isDisplayed()))
                assertFalse(appDb.highlightRuleDao.all.any { it.uuid == rule.uuid })
            }
            screenshot("share-local-archive-json-preview")
            onView(withId(R.id.tv_ok)).inRoot(isDialog()).perform(click())
            await { imported.all { rule -> appDb.highlightRuleDao.all.any { it.uuid == rule.uuid } } }
            imported.forEach { rule ->
                assertEquals(rule.styleObj(), appDb.highlightRuleDao.all.single { it.uuid == rule.uuid }.styleObj())
            }
            assertArrayEquals(original, archive.readBytes())
        }
    }

    @Test(timeout = 120_000) fun unsupportedMultipleSharesReportNoSupportedFilesWithoutMentioningArchives() {
        val files = listOf("photo.png", "data.bin").map { name ->
            File(directory, name).apply { writeText(name) }
        }
        val chinese = context.createConfigurationContext(Configuration().apply {
            setLocale(Locale.SIMPLIFIED_CHINESE)
        })
        assertEquals("没有支持的文件", chinese.getString(R.string.unsupport_archivefile_entry))
        launchMultipleShare(files).use { scenario ->
            lateinit var model: FileAssociationViewModel
            scenario.onActivity { model = ViewModelProvider(it)[FileAssociationViewModel::class.java] }
            await { model.errorLive.value == context.getString(R.string.unsupport_archivefile_entry) }
            assertNull(model.localBookBatch.value)
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            assertTrue(File(directory, "books").listFiles()!!.isEmpty())
            files.forEach { assertEquals(it.name, it.readText()) }
        }
    }

    @Test(timeout = 120_000) fun unsupportedArchiveReportsTheFormatAndEndsInsteadOfLoadingForever() {
        val archive = File(directory, "no-books-$id.zip")
        writeArchive(archive, linkedMapOf("readme.md" to "No books".toByteArray(), "data.bin" to byteArrayOf(1)))
        launchShare(archive, "application/zip").use { scenario ->
            lateinit var model: FileAssociationViewModel
            scenario.onActivity { model = ViewModelProvider(it)[FileAssociationViewModel::class.java] }
            await { model.errorLive.value == context.getString(R.string.unsupport_archivefile_entry) }
            assertNull(model.localBookBatch.value)
            scenario.onActivity { assertFalse(it.findViewById<android.view.View>(R.id.rotate_loading).isShown) }
            screenshot("share-local-unsupported-archive")
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            assertTrue(archive.isFile)
        }
    }

    @Test(timeout = 120_000) fun openWithReadsOriginalInBookFolderWithoutCreatingAnotherCopy() {
        val folder = File(directory, "books")
        val text = "OPEN_ORIGINAL $id\n".repeat(20)
        val original = File(folder, "original-$id.txt").apply { writeText(text) }
        repeat(2) { round ->
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(providerUri(original), "text/plain")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .setComponent(ComponentName(context, FileAssociationActivity::class.java))
            ActivityScenario.launch<FileAssociationActivity>(intent).use {
                await { appDb.bookDao.has(original.path) }
                val book = appDb.bookDao.getBook(original.path)!!
                if (round == 0) books.add(book)
                awaitReader(book)
                assertTrue(ReadBook.curTextChapter!!.pages.any { it.text.contains("OPEN_ORIGINAL") })
                assertEquals(listOf(original), folder.listFiles()!!.toList())
                assertEquals(text, original.readText())
                if (round == 1) screenshot("open-with-original-book")
                closeReaders()
            }
        }
    }

    @Test(timeout = 120_000) fun confirmedUnknownFileOpensAfterItsSenderRevokesReadAccess() {
        val sender = instrumentation.context.packageName
        val uri = TemporaryBookProvider.bookUri(sender, id)
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        fun setGrant(grant: Boolean) {
            context.sendBroadcast(Intent("io.legado.app.test.SET_BOOK_GRANT")
                .setClassName(sender, TemporaryBookProvider.Grants::class.java.name)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra("id", id).putExtra("grant", grant))
            await {
                val access = context.checkUriPermission(uri, Process.myPid(), Process.myUid(), read)
                (access == PackageManager.PERMISSION_GRANTED) == grant
            }
        }

        val folder = File(directory, "books")
        val existing = File(folder, "Story-$id.log").apply { writeText("Keep this file") }
        val copy = File(folder, "Story-$id (2).log")
        prefs.edit().remove(PreferKey.defaultBookTreeUri).remove(PreferKey.bookImportFileName).commit()
        try {
            setGrant(true)
            val text = context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            val intent = Intent(context, FileAssociationActivity::class.java).setAction(Intent.ACTION_VIEW)
                .setDataAndType(uri, "text/plain").addFlags(read)
            ActivityScenario.launch<FileAssociationActivity>(intent).use { scenario ->
                onView(withText(context.getString(R.string.file_not_supported, existing.name)))
                    .inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                onView(withText(R.string.shared_local_books_storage)).inRoot(isDialog()).check(matches(isDisplayed()))
                setGrant(false)
                val denied = runCatching { context.contentResolver.openInputStream(uri)?.use { it.read() } }
                assertNull("The source must no longer be readable", denied.getOrNull())
                assertFalse(appDb.bookDao.has(uri.toString()))
                assertFalse(copy.exists())

                // The picker can outlive the sender. Retry from the saved preview without asking again.
                pressBack()
                awaitLocalPreview(scenario)
                scenario.recreate()
                AppConfig.defaultBookTreeUri = folder.path
                confirmLocalPreview(scenario)
                await { appDb.bookDao.has(copy.path) }
                val book = appDb.bookDao.getBook(copy.path)!!.also(books::add)
                assertEquals("Story-$id", book.name)
                assertEquals(copy.name, book.originName)
                assertEquals("Keep this file", existing.readText())
                assertEquals(text, copy.readText())
                assertFalse(appDb.bookDao.has(uri.toString()))
                awaitReader(book)
                assertTrue(ReadBook.curTextChapter!!.pages.any { it.text.contains("TEMPORARY_BOOK") })
                screenshot("open-with-revoked-unknown-file")
            }
        } finally { setGrant(false) }
    }

    @Test fun copyOfAnExtensionlessBookDoesNotInventAnExtensionOnConflict() {
        val original = File(directory, "story-$id").apply { writeText("new") }
        val existing = File(directory, "books/${original.name}").apply { writeText("existing") }
        val uri = copySharedLocalBook(FileDoc.fromFile(original), Uri.fromFile(existing.parentFile!!))
        assertEquals("${original.name} (2)", uri.lastPathSegment)
        assertEquals("new", File(uri.path!!).readText())
        assertEquals("existing", existing.readText())
    }

    @Test fun openWithRequiresTheSameReadableFileAndAnUnchangedSnapshot() {
        val folder = File(directory, "books")
        val destination = Uri.fromFile(folder)
        val original = File(folder, "file-$id.txt").apply { writeText("original") }
        val other = original.copyTo(File(directory, original.name))
        val snapshot = FileDoc.fromFile(original.copyTo(File(directory, "staged/${original.name}")))
        val originalUri = Uri.fromFile(original)
        assertEquals(originalUri, findOpenedLocalBook(originalUri, snapshot, destination))
        val otherUri = providerUri(other)
        assertNull(findOpenedLocalBook(otherUri, snapshot, destination))
        other.writeText("distinct")
        assertNull(findOpenedLocalBook(otherUri, FileDoc.fromFile(other), destination))
        assertTrue(other.delete())
        assertNull(findOpenedLocalBook(otherUri, snapshot, destination))
        original.writeText("modified")
        assertNull(findOpenedLocalBook(originalUri, snapshot, destination))
        val copy = copySharedLocalBook(snapshot, destination)
        assertNotEquals(originalUri, copy)
        assertEquals("original", File(copy.path!!).readText())
        assertEquals("modified", original.readText())
    }

    @Test fun movingPrivateCopiesKeepsBookIdentityAndNeverClaimsAnUnrelatedFile() {
        val legacy = File(context.filesDir, "books").apply { mkdirs() }
        val destination = File(checkNotNull(context.getExternalFilesDir(null)), "books").apply { mkdirs() }
        val source = legacy.resolve("book #$id.txt").apply { writeText("original") }
        val orphan = legacy.resolve("removed-$id.pdf").apply { writeText("unlisted") }
        val conflict = legacy.resolve("conflict-$id.txt").apply { writeText("private") }
        val files = arrayOf(source, orphan, conflict)
        val moved = destination.resolve(source.name)
        val existing = destination.resolve(conflict.name).apply { writeText("external") }
        try {
            val book = LocalBook.importFile(Uri.fromFile(source)).also(books::add)
            assertEquals(Uri.fromFile(source), book.getLocalUri())
            for (old in listOf(legacy.path, Uri.fromFile(legacy).toString())) {
                AppConfig.defaultBookTreeUri = old
                assertEquals(Uri.fromFile(destination).toString(), AppConfig.defaultBookTreeUri)
                assertTrue(source.exists())
                assertFalse(moved.exists())
            }
            val custom = Uri.fromFile(directory).toString()
            AppConfig.defaultBookTreeUri = custom
            directory.resolve(source.name).writeText("unrelated")
            val intent = Intent(context, ConfigActivity::class.java)
                .putExtra("configTag", ConfigTag.OTHER_CONFIG)
            ActivityScenario.launch<ConfigActivity>(intent).use { settings ->
                settings.onActivity {
                    val fragment = it.supportFragmentManager.findFragmentByTag(ConfigTag.OTHER_CONFIG)
                        as OtherConfigFragment
                    val entry = fragment.findPreference<Preference>("moveLegacyBooks")!!
                    assertTrue(entry.isVisible)
                    entry.performClick()
                }
                onView(withText(containsString(destination.path))).inRoot(isDialog())
                    .check(matches(isDisplayed()))
                screenshot("local-books-migration-confirm")
                pressBack()
            }
            assertTrue(source.isFile)
            assertFalse(moved.exists())
            assertEquals(2 to 1, LocalBookStorage.moveLegacyBooks(files))
            assertEquals(custom, AppConfig.defaultBookTreeUri)
            assertEquals("private", conflict.readText())
            assertEquals("external", existing.readText())
            assertEquals("unlisted", destination.resolve(orphan.name).readText())
            assertFalse(orphan.exists())
            assertFalse(source.exists())
            assertEquals(Uri.fromFile(moved), book.getLocalUri())
            book.removeLocalUriCache()
            assertEquals("original", LocalBook.getBookInputStream(book).bufferedReader().use { it.readText() })
            assertEquals(source.path, LocalBook.importFile(Uri.fromFile(moved)).bookUrl)
            assertTrue(appDb.bookDao.has(source.path))
            assertFalse(appDb.bookDao.has(moved.path))
            source.writeText("new private file")
            book.removeLocalUriCache()
            assertEquals(Uri.fromFile(moved), book.getLocalUri())
            moved.writeText("replaced")
            assertNull(LocalBookStorage.movedBookAt(moved.path))
            LocalBook.deleteBook(book, true)
            assertEquals("new private file", source.readText())
            assertEquals("replaced", moved.readText())
            assertEquals("unrelated", directory.resolve(source.name).readText())
            moved.writeText("original")
            LocalBook.deleteBook(book, true)
            assertFalse(moved.exists())
            assertEquals("new private file", source.readText())
            assertEquals(0 to 1, LocalBookStorage.moveLegacyBooks(arrayOf(source)))
            assertEquals("new private file", source.readText())
            assertFalse(moved.exists())
            val restored = book.copy(bookUrl = legacy.resolve("restored-$id.txt").path)
            assertEquals(directory.resolve(source.name).path, restored.getLocalUri().path)
            LocalBook.deleteBook(restored, true)
            assertEquals("unrelated", directory.resolve(source.name).readText())
        } finally {
            val editor = LocalConfig.edit()
            files.forEach {
                editor.remove("movedLocalBook:${it.name}")
                it.delete()
                destination.resolve(it.name).delete()
            }
            editor.commit()
        }
    }

    @Test(timeout = 120_000) fun cancelledPathReturnsToPreviewAndExplicitDefaultIsSharedWithOpenWith() {
        val defaultDirectory = File(checkNotNull(context.getExternalFilesDir(null)), "books")
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                if (intent.component?.className == HandleFileActivity::class.java.name)
                    Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null) else null
        }
        instrumentation.addMonitor(monitor)
        try {
            for (firstOpen in listOf(false, true)) for (choice in listOf("dismiss", "picker")) {
                prefs.edit().remove(PreferKey.defaultBookTreeUri).commit()
                // Exercise both directions: SHARE remembers the default for VIEW and vice versa.
                for (round in 0..1) {
                    val open = if (round == 0) firstOpen else !firstOpen
                    val file = File(directory, "private-$firstOpen-$choice-$round-$id.txt").apply {
                        writeText("PRIVATE COPY $choice $id\n".repeat(20))
                    }
                    val copy = File(defaultDirectory, file.name)
                    val scenario = if (open) {
                        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(providerUri(file), "text/plain")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            .setComponent(ComponentName(context, FileAssociationActivity::class.java))
                        ActivityScenario.launch<FileAssociationActivity>(intent)
                    } else launchShare(file, "text/plain")
                    scenario.use {
                        if (!open) confirmLocalPreview(scenario)
                        if (round == 0) {
                            onView(withText(R.string.shared_local_books_storage)).inRoot(isDialog()).check(matches(isDisplayed()))
                            if (open) scenario.onActivity {
                                assertNull(it.supportFragmentManager.findFragmentByTag("sharedLocalBooks"))
                            }
                            if (choice == "dismiss") pressBack()
                            else onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                            awaitLocalPreview(scenario)
                            scenario.onActivity {
                                val model = ViewModelProvider(it)[FileAssociationViewModel::class.java]
                                assertFalse(model.localBookDestination.value == true)
                                assertFalse(model.choosingLocalBookDirectory)
                                assertFalse(model.importingLocalBooks.value == true)
                            }
                            assertFalse(copy.exists())
                            assertFalse(appDb.bookDao.has(copy.path))
                            assertNull(AppConfig.defaultBookTreeUri)
                            scenario.recreate()
                            confirmLocalPreview(scenario)
                            onView(withText(R.string.shared_local_books_storage)).inRoot(isDialog()).check(matches(isDisplayed()))
                            screenshot("share-local-explicit-path-$firstOpen-$choice")
                            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
                        }
                        await { copy.isFile && appDb.bookDao.has(copy.path) }
                        val book = appDb.bookDao.getBook(copy.path)!!.also(books::add)
                        assertEquals(Uri.fromFile(defaultDirectory).toString(), AppConfig.defaultBookTreeUri)
                        assertArrayEquals(file.readBytes(), copy.readBytes())
                        assertTrue(file.isFile)
                        if (open) {
                            awaitReader(book)
                            assertTrue(ReadBook.curTextChapter!!.pages.any { it.text.contains("PRIVATE COPY $choice") })
                            closeReaders()
                        }
                        assertTrue(copy.delete())
                    }
                }
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    private fun providerUri(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileProvider", file)

    private fun writeArchive(file: File, contents: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { zip ->
            contents.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
    }
    private fun awaitLocalPreview(scenario: ActivityScenario<FileAssociationActivity>) {
        var state = ""
        try {
            await {
                var ready = false
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[FileAssociationViewModel::class.java]
                    val fragment = activity.supportFragmentManager.findFragmentByTag("sharedLocalBooks") as? DialogFragment
                    val recycler = fragment?.view?.findViewById<RecyclerView>(R.id.recycler_view)
                    state = "batch=${model.localBookBatch.value?.size}; selected=${model.selectedLocalBooks.size}; " +
                        "pending=${model.pendingLocalBooks.size}; destination=${model.localBookDestination.value}; " +
                        "error=${model.errorLive.value}; fragments=${activity.supportFragmentManager.fragments.map { it.javaClass.simpleName to it.tag }}; " +
                        "view=${fragment?.view}; adapter=${recycler?.adapter}; count=${recycler?.adapter?.itemCount}; " +
                        "focus=${fragment?.dialog?.window?.decorView?.hasWindowFocus()}"
                    ready = (recycler?.adapter?.itemCount ?: 0) > 0 && recycler?.isShown == true &&
                        fragment?.dialog?.window?.decorView?.hasWindowFocus() == true
                }
                ready
            }
        } catch (error: AssertionError) {
            screenshot("share-local-preview-failure-$id")
            throw AssertionError(state, error)
        }
    }

    private fun confirmLocalPreview(scenario: ActivityScenario<FileAssociationActivity>) {
        awaitLocalPreview(scenario)
        onView(withId(R.id.tv_ok)).inRoot(isDialog()).perform(click())
    }

    private fun openReader(book: Book) {
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, ReadBookActivity::class.java)
                .putExtra("bookUrl", book.bookUrl).putExtra("inBookshelf", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
    private fun launchMultipleShare(files: List<File>): ActivityScenario<FileAssociationActivity> {
        val uris = files.map(::providerUri)
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").setPackage(context.packageName)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("books", uris[0]).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        assertTrue(context.packageManager.queryIntentActivities(intent, 0)
            .any { it.activityInfo.name == FileAssociationActivity::class.java.name })
        intent.component = ComponentName(context, FileAssociationActivity::class.java)
        return ActivityScenario.launch(intent)
    }

    private fun launchShare(file: File, mime: String): ActivityScenario<FileAssociationActivity> {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileProvider", file)
        val intent = Intent(Intent.ACTION_SEND).setType(mime).setPackage(context.packageName)
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(file.name, uri)
        assertTrue(context.packageManager.queryIntentActivities(intent, 0)
            .any { it.activityInfo.name == FileAssociationActivity::class.java.name })
        intent.component = ComponentName(context, FileAssociationActivity::class.java)
        return ActivityScenario.launch(intent)
    }

    private fun awaitReader(book: Book) {
        await {
            var readerVisible = false
            instrumentation.runOnMainSync {
                readerVisible = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<ReadBookActivity>().any { it.window.decorView.hasWindowFocus() }
            }
            ReadBook.book?.bookUrl == book.bookUrl &&
                ReadBook.curTextChapter?.chapter?.bookUrl == book.bookUrl &&
                ReadBook.curTextChapter?.isCompleted == true &&
                ReadBook.curTextChapter?.pages?.isNotEmpty() == true && readerVisible
        }
    }

    private fun awaitDialog(scenario: ActivityScenario<FileAssociationActivity>) {
        await {
            var ready = false
            scenario.onActivity { activity ->
                ready = activity.supportFragmentManager.fragments.filterIsInstance<DialogFragment>()
                    .any { dialog ->
                        dialog.dialog?.isShowing == true &&
                            dialog.dialog?.window?.decorView?.hasWindowFocus() == true &&
                            (dialog.view?.findViewById<RecyclerView>(R.id.recycler_view)?.adapter?.itemCount ?: 1) > 0
                    }
            }
            ready
        }
    }

    private fun closeReaders() {
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ReadBookActivity>().forEach { it.finish() }
        }
        instrumentation.waitForIdleSync()
    }

    @Test fun importWaitRetriesWhenReadinessIsLostBeforeConfirmation() {
        var checks = 0
        await {
            checks++
            // The first ready state disappears. Only the next pair is stable.
            checks == 1 || checks >= 3
        }
        assertTrue(checks >= 4)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            if (condition()) {
                instrumentation.waitForIdleSync()
                if (condition()) return
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                throw AssertionError("Shared import did not reach the expected database/reader state")
            }
            SystemClock.sleep(50)
        }
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        instrumentation.uiAutomation.waitForIdle(100, 5000)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.getExternalFilesDir(null), "ui-regression/$name.png").apply {
            parentFile!!.mkdirs()
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        bitmap.recycle()
    }

    private fun pdfMarkerIsVisible(): Boolean {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return false
        return try {
            (0 until bitmap.height step 4).sumOf { y ->
                (0 until bitmap.width step 4).count { x ->
                    val pixel = bitmap.getPixel(x, y)
                    Color.red(pixel) < 40 && Color.green(pixel) in 80..120 && Color.blue(pixel) > 150
                }
            } > 100
        } finally { bitmap.recycle() }
    }
}

class SharedImportTagTestDialog : BaseDialogFragment(R.layout.dialog_recycler_view) {
    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) = Unit
}
