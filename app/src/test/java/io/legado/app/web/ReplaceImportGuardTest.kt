package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplaceImportGuardTest {

    @Test
    fun `saveBookSources parses body before checking replace mode`() {
        val source = readProjectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")
        val parseIndex = source.indexOf("session.parseBody(files)")
        val guardIndex = source.indexOf("replaceImport && !hasValidTokenStrict")

        assertTrue(parseIndex >= 0)
        assertTrue(guardIndex > parseIndex)
        assertTrue(source.contains("BookSourceController.saveSources("))
        assertTrue(source.contains("replaceImport,"))
        assertFalse(source.contains("saveSources(postData, replace)"))
    }

    @Test
    fun `cheap token check runs before reading the body`() {
        val source = readProjectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")
        val tokenCheck = source.indexOf("ApiRoutes.requiresToken(uri)")
        val parseIndex = source.indexOf("session.parseBody(files)")

        assertTrue(tokenCheck >= 0)
        assertTrue(parseIndex >= 0)
        assertTrue(tokenCheck < parseIndex)
        assertTrue(source.contains("PostBodyGuard.check("))
        assertTrue(source.contains("bodySize"))
    }

    @Test
    fun `replace mode is computed once and reused`() {
        val source = readProjectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")

        assertEquals(1, source.split("isReplaceImport(session)").size - 1)
    }

    private fun readProjectFile(path: String): String {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        val repositoryRoot = generateSequence(userDirectory) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
        requireNotNull(repositoryRoot) { "Repository root not found from $userDirectory" }
        val file = File(repositoryRoot, path)
        require(file.isFile) { "Project file not found: $file" }
        return file.readText()
    }
}
