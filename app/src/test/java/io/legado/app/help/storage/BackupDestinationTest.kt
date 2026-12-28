package io.legado.app.help.storage

import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File
import java.io.InputStream

class BackupDestinationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun truncatedSourceDoesNotReplaceTheLastFileOrLeaveAPartialCopy() {
        val directory = temporary.newFolder()
        val target = directory.resolve("backup.zip").apply { writeText("old") }
        val source = temporary.newFile().apply { writeText("new") }
        val truncated = object : File(source.path) {
            override fun length() = super.length() + 1L
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { copyBackup(truncated, directory, target.name) }
        }
        assertEquals("old", target.readText())
        assertEquals(listOf(target), directory.listFiles()!!.toList())
    }

    @Test fun providerMustReturnTheNewBytesBeforeThePreviousDocumentIsMoved() {
        val directory = temporary.newFolder()
        val target = directory.resolve("backup.zip").apply { writeText("old") }
        val source = temporary.newFile().apply { writeText("new") }
        val documents = Documents(directory)
        documents.read = { "bad".byteInputStream() }
        assertThrows(IllegalStateException::class.java) { documents.save(source) }
        assertEquals("old", target.readText())
        assertEquals(listOf(target), directory.listFiles()!!.toList())
        assertTrue(documents.renames.isEmpty())
    }

    @Test fun failedDocumentReplacementRollsBackBeforeRetry() {
        val directory = temporary.newFolder()
        val source = temporary.newFile().apply { writeText("new") }
        val target = directory.resolve("backup.zip").apply { writeText("old") }
        val documents = Documents(directory)
        for (failures in listOf(setOf(1), setOf(2))) {
            documents.renames.clear()
            documents.failRenames = failures
            assertThrows(IllegalStateException::class.java) { documents.save(source) }
            assertEquals("old", target.readText())
            assertEquals(listOf(target), directory.listFiles()!!.toList())
        }
        documents.failRenames = emptySet()
        documents.save(source)
        assertEquals("new", target.readText())
        assertEquals(listOf(target), directory.listFiles()!!.toList())
    }

    @Test fun failedRollbackLeavesAnIdentifiableZipEvenAfterRetry() {
        val directory = temporary.newFolder()
        directory.resolve("backup.zip").writeText("old")
        val source = temporary.newFile().apply { writeText("new") }
        val documents = Documents(directory)
        documents.failRenames = setOf(2, 3)
        val error = assertThrows(IllegalStateException::class.java) { documents.save(source) }
        val preserved = directory.listFiles()!!.single()
        assertTrue(error.message!!.contains(preserved.name))
        assertEquals("zip", preserved.extension)
        assertEquals("old", preserved.readText())
        documents.save(source)
        assertEquals("old", preserved.readText())
        assertEquals("new", directory.resolve("backup.zip").readText())
    }

    // Simulate provider rename failures while writing, reading and deleting real files.
    private class Documents(private val root: File) {
        private val folder = mock(DocumentFile::class.java)
        var read: (File) -> InputStream = { it.inputStream() }
        val renames = arrayListOf<String>()
        var failRenames = emptySet<Int>()

        init {
            `when`(folder.findFile(anyString())).thenAnswer {
                root.resolve(it.getArgument<String>(0)).takeIf(File::exists)?.let(::document)
            }
            `when`(folder.createFile(anyString(), anyString())).thenAnswer {
                val file = root.resolve(it.getArgument<String>(1))
                check(file.createNewFile())
                document(file)
            }
        }

        private fun document(initial: File): DocumentFile {
            var file = initial
            val doc = mock(DocumentFile::class.java)
            val uri = mock(Uri::class.java)
            `when`(doc.uri).thenReturn(uri)
            `when`(doc.name).thenAnswer { file.name }
            `when`(doc.isFile).thenAnswer { file.isFile }
            `when`(doc.delete()).thenAnswer { file.delete() }
            `when`(doc.renameTo(anyString())).thenAnswer {
                val next = root.resolve(it.getArgument<String>(0))
                renames += next.name
                if (renames.size in failRenames || !file.renameTo(next)) false
                else {
                    file = next
                    true
                }
            }
            return doc
        }

        fun save(source: File) = runBlocking {
            copyBackup(source, folder, "backup.zip",
                openOutput = { root.resolve(checkNotNull(it.name)).outputStream() },
                openInput = { read(root.resolve(checkNotNull(it.name))) },
            )
        }
    }
}
