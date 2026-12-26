package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ApiRoutesContractTest {

    @Test
    fun `HttpServer dispatches every documented route`() {
        val server = readProjectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")
        val handledOutsideDispatch = setOf(
            "/llms.txt",
            "/legacyReviewPage",
            "/backup",
            "/restoreBackup",
            "/searchBook",
        )

        ApiRoutes.routes.forEach { route ->
            if (route.path in handledOutsideDispatch) return@forEach
            assertTrue(
                "HttpServer 缺少分派：${route.path}",
                server.contains("\"${route.path}\" ->")
            )
        }
        assertTrue(server.contains("uri == \"/llms.txt\""))
        assertTrue(server.contains("uri == \"/legacyReviewPage\""))
        assertTrue(server.contains("uri == \"/backup\""))
        assertTrue(server.contains("uri == \"/restoreBackup\""))
        assertTrue(server.contains("uri == \"/searchBook\""))
    }

    @Test
    fun `every dispatched path is documented`() {
        val server = readProjectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")
        val dispatched = Regex("\"(/[A-Za-z0-9_]+)\"\\s*->")
            .findAll(server)
            .map { it.groupValues[1] }
            .toSet()
        val documented = ApiRoutes.routes.map { it.path }.toSet()

        assertEquals(emptySet<String>(), dispatched - documented)
    }

    @Test
    fun `authentication precedes all dispatch including files and websocket upgrades`() {
        val http = readProjectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")
        val ws = readProjectFile("app/src/main/java/io/legado/app/web/WebSocketServer.kt")
        for (operation in listOf("WebService.serve()", "session.parseBody", "assetsWeb.getResponse", "uri == \"/llms.txt\"")) {
            assertTrue(http.indexOf("access.check(session)") in 0 until http.indexOf(operation))
        }
        assertTrue(ws.indexOf("access.check(session, socket = true)") in 0 until ws.indexOf("super.serve(session)"))
    }

    @Test
    fun `token protection matches the documented route set`() {
        val protected = ApiRoutes.routes
            .filter { it.auth == ApiRoutes.Auth.TOKEN }
            .map { it.path }
            .toSet()
        val expected = setOf(
            "/saveBookSource",
            "/saveBookSources",
            "/saveJsSource",
            "/deleteBookSources",
            "/startBookSourceCheck",
            "/stopBookSourceCheck",
            "/getBookSourceCheckStates",
            "/getBookSourcesForManagement",
            "/saveRssSource",
            "/saveRssSources",
            "/deleteRssSources",
            "/saveReplaceRule",
            "/deleteReplaceRule",
            "/testReplaceRule",
            "/getHttpLogs",
            "/getHttpLog",
            "/openLegacyReview",
            "/runLegacyReview",
            "/backup",
            "/restoreBackup",
            "/restoreBackupFromUrl",
            "/searchBook",
        )

        assertEquals(expected, protected)
    }

    @Test
    fun `dangerous routes are explicitly marked`() {
        val dangerous = ApiRoutes.routes.filter { it.dangerous }.map { it.path }.toSet()
        val expected = setOf(
            "/deleteBook",
            "/deleteBookSources",
            "/deleteRssSources",
            "/deleteReplaceRule",
            "/restoreBackup",
            "/restoreBackupFromUrl",
        )

        assertEquals(expected, dangerous)
    }

    @Test
    fun `routes behind the dangerous switch are marked`() {
        val gated = ApiRoutes.routes
            .filter { it.requiresDangerousOps }
            .map { it.path }
            .toSet()

        assertEquals(
            setOf(
                "/restoreBackup",
                "/restoreBackupFromUrl",
                "/deleteBook",
                "/deleteBookSources",
                "/deleteRssSources",
                "/deleteReplaceRule",
            ),
            gated
        )
    }

    @Test
    fun `route paths are unique`() {
        val paths = ApiRoutes.routes.map { it.path }

        assertEquals(paths.size, paths.toSet().size)
    }

    @Test
    fun `llms txt documents every route`() {
        val text = ApiRoutes.renderLlmsTxt(loginEnabled = false, tokenRequired = true)

        ApiRoutes.routes.forEach { route ->
            assertTrue("llms.txt 缺少 ${route.path}", text.contains(route.path))
        }
        assertTrue(text.contains("x-legado-token"))
        assertTrue(text.contains("危险开关"))
        assertTrue(text.contains("`[token]`"))
        val open = ApiRoutes.renderLlmsTxt(loginEnabled = false, tokenRequired = false)
        assertTrue(open.contains("未开启 Web 统一登录和访问令牌保护"))
        val login = ApiRoutes.renderLlmsTxt(loginEnabled = true, tokenRequired = true)
        assertTrue(login.contains("已开启 Web 统一登录"))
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
