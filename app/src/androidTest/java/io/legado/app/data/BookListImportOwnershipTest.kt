package io.legado.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.ui.main.bookshelf.completeBookListImport
import io.legado.app.ui.main.bookshelf.failBookListImport
import io.legado.app.ui.main.bookshelf.insertBookListPlaceholders
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BookListImportOwnershipTest {
    private lateinit var db: AppDatabase
    private val shelfBook = Book(
        bookUrl = "https://books.invalid/on-shelf", name = "Existing", author = "Author",
        group = 4, durChapterIndex = 12, customCoverUrl = "my-cover",
    )

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java,
        ).build()
    }

    @After
    fun close() = db.close()

    @Test
    fun existingBooksAndOverlappingBatchesKeepOneOwner() {
        db.bookDao.insert(shelfBook)
        db.bookMemoDao.save(shelfBook.bookUrl, "Existing memo", 123)
        val duplicate = placeholder("duplicate", shelfBook.name)
        assertTrue(db.insertBookListPlaceholders(listOf(duplicate)).isEmpty())

        val first = placeholder("first")
        val second = placeholder("second")
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val inserts = listOf(first, second).map { book ->
                workers.submit<List<Book>> {
                    check(start.await(5, TimeUnit.SECONDS))
                    db.insertBookListPlaceholders(listOf(book))
                }
            }
            start.countDown()
            val inserted = inserts.flatMap { it.get(10, TimeUnit.SECONDS) }.single()
            assertEquals(inserted.bookUrl, db.bookDao.getBook(first.name, first.author)!!.bookUrl)
        } finally {
            workers.shutdownNow()
        }
        assertShelfBookUnchanged()
        assertEquals("Existing memo", db.bookMemoDao.get(shelfBook.bookUrl)!!.content)
        assertNull(db.bookDao.getBook(duplicate.bookUrl))
    }

    @Test
    fun resultCannotReplaceAnOwnerOfItsUrlOrCanonicalName() {
        db.bookDao.insert(shelfBook)
        db.bookMemoDao.save(shelfBook.bookUrl, "Existing memo", 123)
        val pending = placeholder("pending")
        db.insertBookListPlaceholders(listOf(pending))
        db.bookMemoDao.save(pending.bookUrl, "Pending memo", 456)

        assertThrows(IllegalStateException::class.java) {
            val conflicting = pending.copy(bookUrl = shelfBook.bookUrl, type = BookType.text)
            db.completeBookListImport(pending.bookUrl, BookType.importing, conflicting)
        }
        assertEquals(BookType.importing, db.bookDao.getBook(pending.bookUrl)!!.type)
        assertEquals("Pending memo", db.bookMemoDao.get(pending.bookUrl)!!.content)

        val sameName = shelfBook.copy(bookUrl = "https://books.invalid/alias", durChapterIndex = 0)
        val skipped = db.completeBookListImport(pending.bookUrl, BookType.importing, sameName)!!
        assertEquals(shelfBook.bookUrl, skipped.book.bookUrl)
        assertFalse(skipped.inserted)
        assertNull(db.bookDao.getBook(pending.bookUrl))
        assertNull(db.bookDao.getBook(sameName.bookUrl))
        assertShelfBookUnchanged()
        assertEquals("Existing memo", db.bookMemoDao.get(shelfBook.bookUrl)!!.content)
    }

    @Test
    fun cancelledCommitRollsBackAndDeletedPlaceholderCannotReappear() {
        val pending = placeholder("pending")
        val resolved = Book(bookUrl = "https://books.invalid/resolved", name = pending.name, author = pending.author)
        db.insertBookListPlaceholders(listOf(pending))
        db.bookMemoDao.save(pending.bookUrl, "Pending memo", 456)

        var checks = 0
        assertThrows(CancellationException::class.java) {
            db.completeBookListImport(pending.bookUrl, BookType.importing, resolved) {
                if (++checks == 2) throw CancellationException("Import cancelled during commit")
            }
        }
        assertEquals(BookType.importing, db.bookDao.getBook(pending.bookUrl)!!.type)
        assertNull(db.bookDao.getBook(resolved.bookUrl))
        assertEquals("Pending memo", db.bookMemoDao.get(pending.bookUrl)!!.content)
        assertNull(db.bookMemoDao.get(resolved.bookUrl))

        db.bookDao.delete(pending)
        assertNull(db.completeBookListImport(pending.bookUrl, BookType.importing, resolved))
        assertFalse(db.failBookListImport(pending.bookUrl))
        assertNull(db.bookDao.getBook(resolved.bookUrl))
    }

    @Test
    fun addingToShelfWhileSearchRunsInvalidatesTheOldResult() {
        val pending = placeholder("replaced", shelfBook.name)
        db.insertBookListPlaceholders(listOf(pending))
        db.bookDao.insert(shelfBook)
        db.bookMemoDao.save(shelfBook.bookUrl, "Manual addition", 123)

        val resolved = shelfBook.copy(bookUrl = "https://books.invalid/late-search")
        assertNull(db.completeBookListImport(pending.bookUrl, BookType.importing, resolved))
        assertNull(db.bookDao.getBook(resolved.bookUrl))
        assertShelfBookUnchanged()
        assertEquals("Manual addition", db.bookMemoDao.get(shelfBook.bookUrl)!!.content)
    }

    @Test
    fun manualChangeOwnsItsResultUntilReplacementCommitsWithChapters() {
        val pending = placeholder("manual")
        val resolved = Book(bookUrl = "https://books.invalid/manual", name = pending.name, author = pending.author)
        val chapter = BookChapter(url = resolved.bookUrl + "/1", bookUrl = resolved.bookUrl)
        db.insertBookListPlaceholders(listOf(pending))
        db.bookMemoDao.save(pending.bookUrl, "Pending memo", 456)

        assertTrue(db.failBookListImport(pending.bookUrl))
        assertNull(db.completeBookListImport(pending.bookUrl, BookType.importing, resolved))
        assertEquals(BookType.importFailed, db.bookDao.getBook(pending.bookUrl)!!.type)
        val completion = db.completeBookListImport(pending.bookUrl, BookType.importFailed, resolved, listOf(chapter))!!
        assertTrue(completion.inserted)
        val saved = completion.book
        assertEquals(pending.group, saved.group)
        assertEquals(pending.order, saved.order)
        assertTrue(saved.canUpdate)
        assertNull(db.bookDao.getBook(pending.bookUrl))
        assertNull(db.bookMemoDao.get(pending.bookUrl))
        assertEquals("Pending memo", db.bookMemoDao.get(resolved.bookUrl)!!.content)
        assertEquals(chapter.url, db.bookChapterDao.getChapter(resolved.bookUrl, 0)!!.url)
    }

    private fun assertShelfBookUnchanged() {
        val saved = db.bookDao.getBook(shelfBook.bookUrl)!!
        assertEquals(shelfBook.name, saved.name)
        assertEquals(shelfBook.author, saved.author)
        assertEquals(shelfBook.group, saved.group)
        assertEquals(shelfBook.durChapterIndex, saved.durChapterIndex)
        assertEquals(shelfBook.customCoverUrl, saved.customCoverUrl)
    }

    private fun placeholder(id: String, name: String = "Import") = Book(
        bookUrl = "legado-importing://$id", name = name, author = "Author",
        type = BookType.importing, group = 2, order = -5, canUpdate = false,
    )
}
