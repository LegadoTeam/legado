package io.legado.app.help.storage

import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.http.cookieStore
import io.legado.app.help.http.taskCookies
import io.legado.app.model.AutoTask
import io.legado.app.utils.GSON
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.fromJsonArray
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class BackupRestoreConcurrencyTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = UUID.randomUUID().toString()
    private val source = BookSource("https://restore-$id.example", "Restored source $id")
    private val book = Book(bookUrl = "${source.bookSourceUrl}/book", origin = source.bookSourceUrl,
        name = "Restored book $id", author = "Backup regression", durChapterIndex = 12)
    private val savedIgnore = HashMap(BackupConfig.ignoreConfig)
    private val savedLastBackup = LocalConfig.lastBackup
    private val savedPassword = LocalConfig.password
    private val importing = Book(
        bookUrl = "legado-importing://restore-active-$id", name = "Pending $id",
        type = BookType.importing, canUpdate = false,
    )
    private val failed = Book(
        bookUrl = "legado-importing://restore-failed-$id", name = "Failed $id",
        type = BookType.importFailed, canUpdate = false,
    )
    private lateinit var input: File
    private var output: File? = null

    @Before fun setUp() {
        BackupConfig.contentKeys.forEach { BackupConfig.ignoreConfig[it] = true }
        BackupConfig.ignoreConfig[BackupConfig.bookshelfContentKey] = false
        BackupConfig.ignoreConfig[BackupConfig.sourceContentKey] = false
        LocalConfig.lastBackup = 0
        input = File.createTempFile("restore-race-", ".zip", context.cacheDir)
        ZipOutputStream(input.outputStream()).use { zip ->
            for ((name, content) in mapOf("bookshelf.json" to listOf(book), "bookSource.json" to listOf(source))) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(GSON.toJson(content).toByteArray())
                zip.closeEntry()
            }
        }
    }

    @After fun cleanUp() {
        appDb.bookDao.delete(book, importing, failed)
        appDb.bookSourceDao.delete(source)
        input.delete()
        output?.parentFile?.deleteRecursively()
        BackupConfig.ignoreConfig.clear()
        BackupConfig.ignoreConfig.putAll(savedIgnore)
        LocalConfig.lastBackup = savedLastBackup
        LocalConfig.password = savedPassword
    }

    @Test fun firstLocalRestoreSurvivesConcurrentBackupAndStartupCleanup(): Unit = runBlocking {
        withTimeout(30_000) {
            // Hold an active operation while real restore/backup calls queue behind it.
            backupRestoreMutex.lock()
            val sentinel = File(Backup.backupPath, "active-$id").apply {
                parentFile!!.mkdirs()
                writeText("active operation")
            }
            val restore = async(start = CoroutineStart.UNDISPATCHED) { Restore.restore(context, input.toUri()) }
            val backup = async(start = CoroutineStart.UNDISPATCHED) {
                Backup.backupForLanTransferLocked(context).also { output = it }
            }
            try {
                assertFalse(restore.isCompleted)
                assertFalse(backup.isCompleted)
                assertFalse(appDb.bookDao.has(book.bookUrl))
                assertFalse(appDb.bookSourceDao.has(source.bookSourceUrl))
                Backup.clearCache()
                assertEquals("active operation", sentinel.readText())
            } finally {
                backupRestoreMutex.unlock()
            }
            restore.await()
            assertRestored()
            assertTrue(LocalConfig.lastBackup > 0)
            ZipFile(backup.await()).use { zip ->
                val books = zip.getInputStream(checkNotNull(zip.getEntry("bookshelf.json")))
                    .bufferedReader().use { GSON.fromJsonArray<Book>(it.readText()).getOrThrow() }
                val sources = zip.getInputStream(checkNotNull(zip.getEntry("bookSource.json")))
                    .bufferedReader().use { GSON.fromJsonArray<BookSource>(it.readText()).getOrThrow() }
                assertEquals(12, books.single { it.bookUrl == book.bookUrl }.durChapterIndex)
                assertEquals(source.bookSourceName, sources.single { it.bookSourceUrl == source.bookSourceUrl }.bookSourceName)
            }
        }
    }

    @Test fun cancellingQueuedRestoreDoesNotExtractOrBlockTheNextRestore(): Unit = runBlocking {
        withTimeout(30_000) {
            backupRestoreMutex.lock()
            val sentinel = File(Backup.backupPath, "cancel-$id").apply {
                parentFile!!.mkdirs()
                writeText("keep staging")
            }
            try {
                val restore = async(start = CoroutineStart.UNDISPATCHED) {
                    Restore.restoreOrThrow(context, input.toUri())
                }
                restore.cancelAndJoin()
                assertEquals("keep staging", sentinel.readText())
                assertFalse(appDb.bookDao.has(book.bookUrl))
                assertEquals(0L, LocalConfig.lastBackup)
            } finally {
                sentinel.delete()
                backupRestoreMutex.unlock()
            }
            Restore.restoreOrThrow(context, input.toUri(), lanTransfer = true)
            assertRestored()
            assertTrue(LocalConfig.lastBackup > 0)
        }
    }

    @Test fun partialRestorePreservesPendingImports(): Unit = runBlocking {
        appDb.bookDao.insert(importing, failed)
        val sourceJson = GSON.toJson(listOf(source))
        writeInput(mapOf("bookSource.json" to sourceJson))
        Restore.restoreOrThrow(context, input.toUri())
        assertEquals(source.bookSourceName, appDb.bookSourceDao.getBookSource(source.bookSourceUrl)!!.bookSourceName)
        assertPendingImportsUnchanged()

        writeInput(mapOf("bookshelf.json" to "[]", "bookSource.json" to sourceJson))
        Restore.restoreOrThrow(context, input.toUri())
        assertPendingImportsUnchanged()
    }

    @Test fun emptySettingsSnapshotPreservesLocalPreferences(): Unit = runBlocking {
        withAutoBackupDisabled {
            LocalConfig.password = "existing-local-password"
            writeInput(mapOf("config.xml" to "<map/>"))

            Restore.restoreOrThrow(context, input.toUri())

            assertFalse(context.defaultSharedPreferences.getBoolean(PreferKey.autoBackup, true))
            assertEquals("existing-local-password", LocalConfig.password)
        }
    }

    @Test fun partialTaskRestoreWithEmptySettingsRotatesOnlyTheReplacedLogin(): Unit = runBlocking {
        withAutoBackupDisabled {
            val task = AutoTaskRule(name = "Restore task $id", enable = false, script = "'original'")
            val unchanged = AutoTaskRule(name = "Unchanged task $id", enable = false, script = "'unchanged'")
            val updated = task.copy(script = "'restored'")
            val cookieUrl = "${source.bookSourceUrl}/cookies"
            try {
                AutoTask.upsert(task, context, isolateCookies = true)
                AutoTask.upsert(unchanged, context, isolateCookies = true)
                val oldSource = AutoTask.buildSource(task)
                val unchangedSource = AutoTask.buildSource(unchanged)
                assertNotNull(oldSource.taskCookies)
                assertNotNull(unchangedSource.taskCookies)
                oldSource.cookieStore.setCookie(cookieUrl, "sid=old")
                oldSource.putLoginHeader("""{"Cookie":"sid=old-login"}""")
                unchangedSource.cookieStore.setCookie(cookieUrl, "sid=unchanged")
                appDb.bookDao.insert(importing, failed)
                writeInput(
                    mapOf(
                        "autoTask.json" to GSON.toJson(listOf(updated, unchanged)),
                        "config.xml" to "<map/>",
                    )
                )

                Restore.restoreOrThrow(context, input.toUri())

                val restored = checkNotNull(AutoTask.get(task.id))
                assertEquals(updated.script, restored.script)
                val restoredSource = AutoTask.buildSource(restored)
                assertNotNull(restoredSource.taskCookies)
                oldSource.cookieStore.setCookie(cookieUrl, "sid=stale")
                assertEquals("", restoredSource.getCookie(cookieUrl))
                assertNull(restoredSource.getLoginHeader())
                val retained = AutoTask.buildSource(checkNotNull(AutoTask.get(unchanged.id)))
                assertEquals("sid=unchanged", retained.getCookie(cookieUrl))
                assertPendingImportsUnchanged()
                assertFalse(context.defaultSharedPreferences.getBoolean(PreferKey.autoBackup, true))
            } finally {
                AutoTask.delete(listOf(task.id, unchanged.id), context)
            }
        }
    }

    @Test fun invalidArchiveCannotRestoreAnEmptyBackupOrChangeSettings(): Unit = runBlocking {
        val preferences = context.defaultSharedPreferences
        val autoBackup = preferences.getBoolean(PreferKey.autoBackup, true)
        val hadAutoBackup = preferences.contains(PreferKey.autoBackup)
        appDb.bookDao.insert(importing, failed)
        LocalConfig.password = "existing-local-password"
        try {
            preferences.edit().putBoolean(PreferKey.autoBackup, false).commit()

            input.writeText("not a zip")
            assertRejectedArchive()
            writeInput(emptyMap())
            assertRejectedArchive()
            writeInput(mapOf("book.txt" to "unrelated file"))
            assertRejectedArchive()
            writeInput(mapOf("config.xml" to "<map><boolean name=\"autoBackup\" value=\"true\"></map>"))
            assertRejectedArchive()

            assertFalse(preferences.getBoolean(PreferKey.autoBackup, true))
            assertEquals("existing-local-password", LocalConfig.password)
            assertEquals(0L, LocalConfig.lastBackup)
            assertPendingImportsUnchanged()
        } finally {
            preferences.edit().apply {
                if (hadAutoBackup) putBoolean(PreferKey.autoBackup, autoBackup)
                else remove(PreferKey.autoBackup)
            }.commit()
        }
    }

    @Test fun largeBackupUsesFullRestoreValidationInsteadOfCheckingATruncatedEntry(): Unit = runBlocking {
        BackupConfig.ignoreConfig["ignoreCookies"] = false
        val password = "large-backup"
        // Valid JSON with enough padding to put the encoded entry just above the preview limit.
        val encoded = BackupAES(password).encryptBase64("[" + " ".repeat(6 * 1024 * 1024) + "]")
        assertTrue(encoded.length > 8 * 1024 * 1024)
        writeInput(mapOf(BackupConfig.cookieFileName to encoded))
        assertTrue(BackupArchivePasswordCheck.inspect(context, input.toUri()) ===
            BackupPasswordState.VerifyOnRestore)
        Restore.restoreOrThrow(context, input.toUri(), backupPassword = password)
        assertEquals(password, LocalConfig.password)
        assertTrue(LocalConfig.lastBackup > 0)
    }

    @Test fun enteredPasswordIsSavedOnlyAfterProtectedRestoreSucceeds(): Unit = runBlocking {
        val entered = "backup-password"
        LocalConfig.password = "existing-local-password"
        BackupConfig.ignoreConfig["ignoreCookies"] = false
        writeInput(mapOf(BackupConfig.cookieFileName to BackupAES(entered).encryptBase64("[]")))

        assertTrue(runCatching {
            Restore.restoreOrThrow(context, input.toUri(), backupPassword = "incorrect-password")
        }.isFailure)
        assertEquals("existing-local-password", LocalConfig.password)
        assertEquals(0L, LocalConfig.lastBackup)

        Restore.restoreOrThrow(context, input.toUri(), backupPassword = entered)
        assertEquals(entered, LocalConfig.password)
        assertTrue(LocalConfig.lastBackup > 0)
    }

    private suspend fun assertRejectedArchive() {
        assertTrue(runCatching {
            Restore.restoreOrThrow(context, input.toUri(), backupPassword = "entered-password")
        }.isFailure)
    }

    private suspend fun withAutoBackupDisabled(block: suspend () -> Unit) {
        val preferences = context.defaultSharedPreferences
        val previous = preferences.all[PreferKey.autoBackup] as? Boolean
        preferences.edit().putBoolean(PreferKey.autoBackup, false).commit()
        try {
            block()
        } finally {
            preferences.edit().apply {
                if (previous == null) remove(PreferKey.autoBackup)
                else putBoolean(PreferKey.autoBackup, previous)
            }.commit()
        }
    }

    private fun assertPendingImportsUnchanged() {
        assertEquals(BookType.importing, appDb.bookDao.getBook(importing.bookUrl)!!.type)
        assertEquals(BookType.importFailed, appDb.bookDao.getBook(failed.bookUrl)!!.type)
    }

    private fun writeInput(entries: Map<String, String>) {
        ZipOutputStream(input.outputStream()).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
    }

    private fun assertRestored() {
        assertEquals(12, appDb.bookDao.getBook(book.bookUrl)!!.durChapterIndex)
        assertEquals(source.bookSourceName, appDb.bookSourceDao.getBookSource(source.bookSourceUrl)!!.bookSourceName)
    }
}
