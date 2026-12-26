package io.legado.app.ui.book.audio

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.audio.AudioCacheManager
import io.legado.app.model.AudioCacheKey
import io.legado.app.utils.FileDoc
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.createFileIfNotExist
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.delete
import io.legado.app.utils.list
import io.legado.app.utils.writeText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AudioCacheStorageTest {

    private val payloads = List(2) { index -> ByteArray(16_537 + index) { (it + index).toByte() } }

    @Test
    fun treeRenameUsesTheNewUriAndKeepsBothChaptersOffline() {
        AudioCacheDocumentsProvider.withTree(true) { tree -> checkOfflineCache(tree) }
    }

    @Test
    fun treeWithoutRenameCopiesBothChaptersAndRemovesTemporaryFiles() {
        AudioCacheDocumentsProvider.withTree(false) { tree -> checkOfflineCache(tree) }
    }

    private inner class Fixture(val tree: Uri, base: String) {
        val folder = tree.toString()
        private val source = BookSource(bookSourceUrl = base, bookSourceName = "Offline audio",
            bookSourceType = BookType.audio)
        val book = Book(bookUrl = "$base/book", name = "Cache test", origin = base,
            type = BookType.audio, totalChapterNum = payloads.size)
        val chapters = payloads.indices.map { index ->
            BookChapter(bookUrl = book.bookUrl, index = index, title = "第${index + 1}章",
                url = "$base/$index.mp3")
        }
        val root get() = FileDoc.fromDir(tree).child("LegadoAudioCache")
        val markers get() = root.child("LegadoMeta").child("${MD5Utils.md5Encode16(book.bookUrl)}_${book.name}")

        fun cache(chapter: BookChapter, owner: Book = book) = runBlocking {
            AudioCacheManager.cacheChapter(folder, source, owner, chapter).getOrThrow()
        }

        fun uri(chapter: BookChapter) =
            AudioCacheManager.getCachedUriString(folder, chapter.bookUrl, chapter)

        fun keys() = AudioCacheManager.listCachedChapterKeys(folder, book.bookUrl)
    }

    private fun FileDoc.child(name: String) = list()!!.single { it.name == name }

    private fun withServer(tree: Uri, download: Fixture.() -> Unit): Fixture {
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val data = payloads[session.uri.removePrefix("/").substringBefore('.').toInt()]
                return newFixedLengthResponse(Response.Status.OK, "audio/mpeg",
                    data.inputStream(), data.size.toLong())
            }
        }
        assertTrue(AudioCacheManager.isCacheDirAvailable(tree.toString()))
        server.start()
        return try {
            Fixture(tree, "http://127.0.0.1:${server.listeningPort}").apply(download)
        } finally {
            server.stop()
        }
    }

    private fun checkOfflineCache(tree: Uri) {
        val installed = mutableListOf<String>()
        val fixture = withServer(tree) { chapters.mapTo(installed) { cache(it) } }
        val chapters = fixture.chapters
        assertEquals(chapters.map { AudioCacheKey.from(it) }.toSet(), fixture.keys())
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        for (chapter in chapters) {
            val cached = checkNotNull(AudioCacheManager.getCachedAudio(fixture.folder, chapter.bookUrl, chapter))
            assertEquals(installed[chapter.index], cached.mediaUri)
            assertEquals(chapter.url, cached.playUrl)
            val input = checkNotNull(resolver.openInputStream(Uri.parse(cached.mediaUri)))
            assertArrayEquals(payloads[chapter.index], input.use { it.readBytes() })
        }
        val audio = fixture.root.child(fixture.book.name)
        assertEquals(listOf("第1章.mp3", "第2章.mp3"), audio.list()!!.map { it.name }.sorted())
        val markers = chapters.map { "${AudioCacheKey.from(it)}_${payloads[it.index].size}_${it.title}.mp3.complete" }
        assertEquals(markers.sorted(), fixture.markers.list()!!.map { it.name }.sorted())
    }

    @Test
    fun sameNamesStayIsolatedAfterReorderingAndDeletingByKey() {
        AudioCacheDocumentsProvider.withTree(true) { tree ->
            withServer(tree) {
                val first = chapters.first()
                val second = chapters.last().copy(title = first.title)
                val otherBook = book.copy(bookUrl = book.bookUrl + "-other")
                val other = first.copy(bookUrl = otherBook.bookUrl)
                val firstUri = cache(first)
                val secondUri = cache(second, book.copy(name = "新书名"))
                val otherUri = cache(other, otherBook)
                val audio = root.child(book.name)
                assertEquals(audio.child("第1章.mp3").uri.toString(), firstUri)
                assertEquals(audio.child("第1章 (2).mp3").uri.toString(), secondUri)
                assertEquals(root.child("Cache test (2)").child("第1章.mp3").uri.toString(), otherUri)

                val moved = first.copy(title = "新标题", index = 17)
                assertEquals(firstUri, uri(moved))
                assertTrue(runBlocking {
                    AudioCacheManager.removeCachedChapter(folder, book.bookUrl, AudioCacheKey.from(moved))
                })
                assertNull(uri(first))
                assertEquals(setOf(AudioCacheKey.from(second)), keys())
                assertEquals(secondUri, uri(second))
                assertEquals(otherUri, uri(other))
                assertEquals("第1章 (2).mp3", audio.list()!!.single().name)
                assertEquals("${AudioCacheKey.from(second)}_${payloads[1].size}_第1章 (2).mp3.complete", markers.list()!!.single().name)
            }
        }
    }

    @Test
    fun replacedAudioAndMovedBookDirectoryAreNotReused() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val temp = File(context.cacheDir, "audio-${UUID.randomUUID()}")
        check(temp.mkdir())
        try {
            withServer(Uri.fromFile(temp)) {
                val first = chapters.first()
                val initial = cache(first)
                root.child("LegadoMeta").createFolderIfNotExist("备份_${book.name}")
                markers.list()!!.single().writeText("invalid")
                assertEquals(setOf(AudioCacheKey.from(first)), keys())
                assertEquals(initial, uri(first))
                assertNull(AudioCacheManager.getCachedAudio(folder, book.bookUrl, first)?.playUrl)
                val original = root.child(book.name).child("第1章.mp3")
                original.writeText("other file")
                assertNull(uri(first))
                assertTrue(keys().isEmpty())
                val retry = cache(first)
                assertEquals(root.child(book.name).child("第1章 (2).mp3").uri.toString(), retry)
                assertEquals("other file", original.readText())
                val moved = File(temp, "saved")
                assertTrue(checkNotNull(root.child(book.name).asFile()).renameTo(moved))
                assertNull(uri(first))
                val latest = cache(first)
                assertEquals(latest, uri(first))
                assertEquals("other file", File(moved, "第1章.mp3").readText())
                assertTrue(File(moved, "第1章 (2).mp3").isFile)
            }
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun legacyAndNewChaptersCoexistWithoutClaimingUnmarkedFiles() {
        AudioCacheDocumentsProvider.withTree(false) { tree ->
            withServer(tree) {
                val legacy = BookChapter(bookUrl = book.bookUrl, title = "旧章", url = "${book.origin}/old.mp3")
                val legacyDir = FileDoc.fromDir(tree).createFolderIfNotExist(
                    "LegadoAudioCache", "book_${MD5Utils.md5Encode16(book.bookUrl)}"
                )
                // Reproduce the old on-disk format independently of the current writer.
                val key = AudioCacheKey.from(legacy)
                val hash = MD5Utils.md5Encode16(legacy.url)
                val name = "00000_${key}_旧章_${hash}_deadbeef.mp3"
                val old = legacyDir.createFileIfNotExist(name).also { it.writeText("old") }
                legacyDir.createFileIfNotExist("$name.complete").writeText("1\n$hash\n${legacy.url}")

                val (first, second) = chapters
                val firstUri = cache(first)
                val audio = root.child(book.name)
                val userFile = audio.createFileIfNotExist("第2章.mp3").also { it.writeText("user") }
                assertNull(uri(second))
                val secondUri = cache(second)
                assertEquals(audio.child("第2章 (2).mp3").uri.toString(), secondUri)
                assertEquals(setOf(key, AudioCacheKey.from(first), AudioCacheKey.from(second)), keys())
                val cached = checkNotNull(AudioCacheManager.getCachedAudio(folder, book.bookUrl, legacy))
                assertEquals(old.uri.toString(), cached.mediaUri)
                assertEquals(legacy.url, cached.playUrl)

                markers.child("${AudioCacheKey.from(second)}_${payloads[1].size}_第2章 (2).mp3.complete").delete()
                assertNull(uri(second))
                assertEquals(setOf(key, AudioCacheKey.from(first)), keys())
                assertTrue(runBlocking { AudioCacheManager.removeCachedChapter(folder, book.bookUrl, key) })
                assertNull(uri(legacy))
                assertEquals(firstUri, uri(first))
                assertEquals("user", userFile.readText())
            }
        }
    }
}
