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
import io.legado.app.utils.list
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioCacheStorageTest {

    @Test
    fun treeRenameUsesTheNewUriAndKeepsBothChaptersOffline() {
        AudioCacheDocumentsProvider.withTree(true) { tree -> checkOfflineCache(tree) }
    }

    @Test
    fun treeWithoutRenameCopiesBothChaptersAndRemovesTemporaryFiles() {
        AudioCacheDocumentsProvider.withTree(false) { tree -> checkOfflineCache(tree) }
    }

    private fun checkOfflineCache(tree: Uri) {
        val payloads = List(2) { index -> ByteArray(16_537 + index) { (it + index).toByte() } }
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val data = payloads[session.uri.removePrefix("/").substringBefore('.').toInt()]
                return newFixedLengthResponse(Response.Status.OK, "audio/mpeg",
                    data.inputStream(), data.size.toLong())
            }
        }
        val folder = tree.toString()
        assertTrue(AudioCacheManager.isCacheDirAvailable(folder))
        server.start()
        val base = "http://127.0.0.1:${server.listeningPort}"
        val source = BookSource(bookSourceUrl = base, bookSourceName = "Offline audio",
            bookSourceType = BookType.audio)
        val book = Book(bookUrl = "$base/book", name = "Cache test", origin = base,
            type = BookType.audio, totalChapterNum = payloads.size)
        val chapters = payloads.indices.map { index ->
            BookChapter(bookUrl = book.bookUrl, index = index, title = "第${index + 1}章",
                url = "$base/$index.mp3")
        }
        val installed = try {
            runBlocking {
                chapters.map { chapter ->
                    AudioCacheManager.cacheChapter(folder, source, book, chapter).getOrThrow()
                }
            }
        } finally {
            server.stop()
        }

        val keys = AudioCacheManager.listCachedChapterKeys(folder, book.bookUrl)
        assertEquals(chapters.map { AudioCacheKey.from(it) }.toSet(), keys)
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        for (chapter in chapters) {
            val cached = checkNotNull(AudioCacheManager.getCachedAudio(folder, book.bookUrl, chapter))
            assertEquals(installed[chapter.index], cached.mediaUri)
            assertEquals(chapter.url, cached.playUrl)
            val input = checkNotNull(resolver.openInputStream(Uri.parse(cached.mediaUri)))
            assertArrayEquals(payloads[chapter.index], input.use { it.readBytes() })
        }
        val root = FileDoc.fromDir(tree).list()!!.single { it.name == "LegadoAudioCache" }
        val files = root.list()!!.single().list()!!
        val names = files.map { it.name }
        val audio = names.filter { it.endsWith(".mp3") }
        assertEquals(2, audio.size)
        assertEquals((audio + audio.map { "$it.complete" }).sorted(), names.sorted())
    }
}
