package io.legado.app.web

import android.graphics.Bitmap
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import fi.iki.elonen.NanoHTTPD
import io.legado.app.api.ReturnData
import io.legado.app.api.controller.BookController
import io.legado.app.api.controller.BookSourceController
import io.legado.app.api.controller.BookSourceImport
import io.legado.app.api.controller.BookSourceCheckController
import io.legado.app.api.controller.HttpLogController
import io.legado.app.api.controller.ReplaceRuleController
import io.legado.app.api.controller.ReviewController
import io.legado.app.api.controller.RssSourceController
import io.legado.app.api.controller.SearchController
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.Restore
import io.legado.app.service.WebService
import io.legado.app.utils.GSON
import io.legado.app.utils.LogUtils
import io.legado.app.utils.stackTraceStr
import io.legado.app.web.utils.AssetsWeb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okio.Pipe
import okio.buffer
import splitties.init.appCtx
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.UUID
import kotlin.system.exitProcess

internal class HttpServer(private val access: WebAccess) : NanoHTTPD(access.address, access.port) {
    private val assetsWeb = AssetsWeb("web")

    override fun serve(session: IHTTPSession): Response {
        access.check(session)?.let { return it }
        WebService.serve()
        var returnData: ReturnData? = null
        var shouldCloseConnection = false
        val ct = ContentType(session.headers["content-type"]).tryUTF8()
        session.headers["content-type"] = ct.contentTypeHeader
        var uri = session.uri

        val startAt = System.currentTimeMillis()
        LogUtils.d(TAG) {
            "${session.method.name} - $uri - Start($startAt)"
        }

        if ((session.method == Method.GET || session.method == Method.HEAD) && uri == "/llms.txt") {
            return newFixedLengthResponse(
                Response.Status.OK,
                "text/plain; charset=utf-8",
                ApiRoutes.renderLlmsTxt(access.loginEnabled, access.tokenRequired)
            ).apply {
                addWebHeaders(uri)
            }
        }

        if (session.method == Method.GET && uri == "/searchBook") {
            val parameters = session.parameters
            val result = runBlocking {
                SearchController.search(
                    key = parameters["key"]?.firstOrNull(),
                    limit = parameters["limit"]?.firstOrNull()?.toIntOrNull(),
                    timeoutSec = parameters["timeoutSec"]?.firstOrNull()?.toIntOrNull(),
                    threadCount = parameters["threadCount"]?.firstOrNull()?.toIntOrNull(),
                )
            }
            return jsonResponse(result, uri)
        }

        if (session.method == Method.GET && uri == "/backup") {
            if (!hasValidTokenStrict(session.headers)) {
                return access.forbidden()
            }
            return try {
                File(appCtx.cacheDir, "lan_backup/send").listFiles()
                    ?.filter { System.currentTimeMillis() - it.lastModified() > 3_600_000L }
                    ?.forEach { it.deleteRecursively() }
                val zip = runBlocking { Backup.backupForLanTransferLocked(appCtx) }
                newChunkedResponse(Response.Status.OK, "application/zip", zip.inputStream()).apply {
                    addHeader("Content-Disposition", "attachment; filename=\"${zip.name}\"")
                    addWebHeaders(uri)
                }
            } catch (e: Exception) {
                jsonResponse(
                    ReturnData().setErrorMsg(e.localizedMessage ?: "生成备份失败"),
                    uri,
                )
            }
        }

        try {
            when (session.method) {
                Method.OPTIONS -> return access.forbidden()

                Method.POST -> {
                    val files = HashMap<String, String>()
                    val earlyError = postEarlyError(uri, session.headers)
                    val bodyError = if (earlyError == null && uri != "/restoreBackup") {
                        preparePostBody(uri, session, files)
                    } else {
                        null
                    }
                    val replaceImport = earlyError == null &&
                        bodyError == null &&
                        uri == "/saveBookSources" &&
                        isReplaceImport(session)
                    val guardError = if (
                        earlyError == null &&
                        bodyError == null &&
                        uri != "/restoreBackup"
                    ) {
                        postGuardError(session.headers, replaceImport)
                    } else {
                        null
                    }
                    val requestError = earlyError ?: bodyError ?: guardError
                    when {
                        requestError != null -> {
                            if (guardError != null || (earlyError != null && ApiRoutes.requiresDangerousOps(uri))) {
                                return jsonResponse(requestError, uri, Response.Status.FORBIDDEN)
                                    .apply { closeConnection(true) }
                            }
                            returnData = requestError
                            shouldCloseConnection = true
                        }

                        uri == "/restoreBackup" -> {
                            val length = session.headers["content-length"]?.toLongOrNull() ?: -1L
                            when {
                                length <= 0L -> {
                                    returnData = ReturnData().setErrorMsg("请求体为空，请上传 zip")
                                    shouldCloseConnection = true
                                }

                                length > MAX_RESTORE_BYTES -> {
                                    returnData = ReturnData().setErrorMsg("备份文件超过 512MB")
                                    shouldCloseConnection = true
                                }

                                else -> {
                                    val result = runBlocking { restoreFromUpload(session, length) }
                                    if (!result.isSuccess) shouldCloseConnection = true
                                    returnData = result
                                }
                            }
                        }

                        else -> {
                            val postData = files["postData"]
                                ?: session.parameters["postData"]?.firstOrNull()

                            returnData = runBlocking {
                                when (uri) {
                                    "/saveBookSource" -> BookSourceController.saveSource(postData)
                                    "/startBookSourceCheck" -> BookSourceCheckController.start(postData)
                                    "/stopBookSourceCheck" -> BookSourceCheckController.stop(postData)
                                    "/saveBookSources" -> BookSourceController.saveSources(
                                        postData,
                                        replaceImport,
                                    )
                                    "/saveJsSource" -> BookSourceController.saveJsSource(
                                        postData,
                                        session.parameters["openedSourceUrl"]?.firstOrNull(),
                                    )
                                    "/deleteBookSources" -> BookSourceController.deleteSources(postData)
                                    "/saveBook" -> BookController.saveBook(postData)
                                    "/deleteBook" -> BookController.deleteBook(postData)
                                    "/saveBookProgress" -> BookController.saveBookProgress(postData)
                                    "/addLocalBook" -> BookController.addLocalBook(
                                        session.parameters,
                                        files,
                                    )
                                    "/saveReadConfig" -> BookController.saveWebReadConfig(postData)
                                    "/openLegacyReview" -> ReviewController.openLegacyReview(
                                        postData,
                                        session.headers["origin"],
                                    )
                                    "/runLegacyReview" -> ReviewController.runLegacyReview(postData)
                                    "/saveRssSource" -> RssSourceController.saveSource(postData)
                                    "/saveRssSources" -> RssSourceController.saveSources(postData)
                                    "/deleteRssSources" -> RssSourceController.deleteSources(postData)
                                    "/saveReplaceRule" -> ReplaceRuleController.saveRule(postData)
                                    "/deleteReplaceRule" -> ReplaceRuleController.delete(postData)
                                    "/testReplaceRule" -> ReplaceRuleController.testRule(postData)
                                    "/restoreBackupFromUrl" -> restoreFromUrl(postData)
                                    else -> null
                                }
                            }
                        }
                    }
                }

                Method.GET -> {
                    val parameters = session.parameters
                    if (uri == "/legacyReviewPage") {
                        return legacyReviewPageResponse(ReviewController.getLegacyReviewPage(parameters))
                    }
                    returnData = when (uri) {
                        "/getBookSource" -> BookSourceController.getSource(parameters)
                        "/getBookSources" -> BookSourceController.sources
                        "/getBookSourcesForManagement" -> BookSourceCheckController.sources(parameters)
                        "/getBookSourceCheckStates" -> BookSourceCheckController.states()
                        "/getJsSourceApiTokenRequired" -> ReturnData().setData(access.tokenRequired)
                        "/getHttpLogs" -> HttpLogController.getLogs(parameters)
                        "/getHttpLog" -> HttpLogController.getLog(parameters)
                        "/getBookshelf" -> BookController.bookshelf
                        "/getChapterList" -> BookController.getChapterList(parameters)
                        "/refreshToc" -> BookController.refreshToc(parameters)
                        "/getBookContent" -> BookController.getBookContent(parameters)
                        "/getReviewSummary" -> ReviewController.getSummary(parameters)
                        "/getReviewDetail" -> ReviewController.getDetail(parameters)
                        "/getReviewReplies" -> ReviewController.getReplies(parameters)
                        "/cover" -> BookController.getCover(parameters)
                        "/image" -> BookController.getImg(parameters)
                        "/getReadConfig" -> BookController.getWebReadConfig()
                        "/getRssSource" -> RssSourceController.getSource(parameters)
                        "/getRssSources" -> RssSourceController.sources
                        "/getReplaceRules" -> ReplaceRuleController.allRules
                        else -> null
                    }
                }

                else -> Unit
            }

            if (returnData == null) {
                if (uri.endsWith("/"))
                    uri += "index.html"
                return assetsWeb.getResponse(uri).apply {
                    addWebHeaders(uri)
                }
            }

            val response = if (returnData.data is Bitmap) {
                val outputStream = ByteArrayOutputStream()
                (returnData.data as Bitmap).compress(Bitmap.CompressFormat.PNG, 100, outputStream)
                val byteArray = outputStream.toByteArray()
                outputStream.close()
                val inputStream = ByteArrayInputStream(byteArray)
                newFixedLengthResponse(
                    Response.Status.OK,
                    "image/png",
                    inputStream,
                    byteArray.size.toLong()
                )
            } else {
                val data = returnData.data
                if (data is List<*> && data.size > 3000) {
                    val pipe = Pipe(16 * 1024)
                    Coroutine.async {
                        pipe.sink.buffer().outputStream().bufferedWriter(Charsets.UTF_8).use {
                            GSON.toJson(returnData, it)
                        }
                    }
                    newChunkedResponse(
                        Response.Status.OK,
                        JSON_MIME,
                        pipe.source.buffer().inputStream()
                    )
                } else {
                    newFixedLengthResponse(
                        Response.Status.OK,
                        JSON_MIME,
                        GSON.toJson(returnData)
                    )
                }
            }
            if (uri == "/getJsSourceApiTokenRequired") {
                response.addHeader("X-Legado-Web-Login", access.loginEnabled.toString())
            }
            response.addWebHeaders(uri)
            if (shouldCloseConnection) {
                response.closeConnection(true)
            }
            LogUtils.d(TAG) {
                "${session.method.name} - $uri - End($startAt)"
            }
            return response
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtils.d(TAG) {
                "${session.method.name} - $uri - Error End($startAt)\n$e\n${e.stackTraceStr}"
            }
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                "text/plain; charset=utf-8",
                e.message ?: "Internal server error"
            ).apply {
                addWebHeaders(uri)
                closeConnection(true)
            }
        }

    }

    /** 危险操作与备份导出无条件要求令牌：不受「访问令牌保护」开关影响。 */
    private fun hasValidTokenStrict(headers: Map<String, String>): Boolean =
        BookSourceController.hasValidJsSourceApiToken(
            headers,
            AppConfig.jsSourceApiToken,
        )

    /** 不依赖 body 的 POST 校验：尽量在读取请求体之前拒绝 */
    private fun postEarlyError(
        uri: String,
        headers: Map<String, String>,
    ): ReturnData? = when {
        uri == "/saveJsSource" -> {
            BookSourceController.validateJsSourceBody(headers)
        }

        uri != "/saveBookSources" &&
            ApiRoutes.requiresDangerousOps(uri) &&
            !hasValidTokenStrict(headers) -> {
            ReturnData().setErrorMsg(
                "危险操作必须携带正确的访问令牌（不受访问令牌保护开关影响）"
            )
        }

        uri != "/saveBookSources" &&
            ApiRoutes.requiresDangerousOps(uri) &&
            !AppConfig.webDangerousOps -> {
            ReturnData().setErrorMsg(
                "危险操作开关未开启（设置 → 其它设置 → 危险操作开关）"
            )
        }

        else -> null
    }

    /**
     * 解析 POST body，并统一限制大小。
     * `/addLocalBook` 是文件上传，单独放宽；其余 JSON 接口统一 32MB。
     */
    private fun preparePostBody(
        uri: String,
        session: NanoHTTPD.IHTTPSession,
        files: MutableMap<String, String>,
    ): ReturnData? {
        val rawLength = session.headers["content-length"]
        val chunked = session.headers["transfer-encoding"] != null
        val error = PostBodyGuard.check(uri, rawLength, chunked) {
            (session as? NanoHTTPD.HTTPSession)?.bodySize ?: 1L
        }
        if (error != null) {
            return ReturnData().setErrorMsg(error)
        }
        val length = rawLength?.toLongOrNull() ?: 0L
        if (length > 0L) {
            session.parseBody(files)
        }
        return null
    }

    /** 依赖 body 中 mode 的覆盖式导入守卫 */
    private fun postGuardError(
        headers: Map<String, String>,
        replaceImport: Boolean,
    ): ReturnData? = when {
        replaceImport && !hasValidTokenStrict(headers) -> {
            ReturnData().setErrorMsg(
                "覆盖式导入必须携带正确的访问令牌（不受访问令牌保护开关影响）"
            )
        }

        replaceImport && !AppConfig.webDangerousOps -> {
            ReturnData().setErrorMsg(
                "覆盖式导入需要开启危险操作开关（设置 → 其它设置 → 危险操作开关）"
            )
        }

        else -> null
    }

    /** 覆盖式导入（mode=replace）需要危险操作开关 */
    private fun isReplaceImport(session: NanoHTTPD.IHTTPSession): Boolean =
        BookSourceImport.isReplace(session.parameters["mode"]?.firstOrNull())

    private fun jsonResponse(
        returnData: ReturnData,
        uri: String,
        status: Response.Status = Response.Status.OK,
    ): Response =
        newFixedLengthResponse(
            status,
            JSON_MIME,
            GSON.toJson(returnData),
        ).apply {
            addWebHeaders(uri)
        }

    private suspend fun restoreFromUpload(
        session: NanoHTTPD.IHTTPSession,
        contentLength: Long,
    ): ReturnData {
        val restart = RestoreRequest.isTrueFlag(session.parameters["restart"]?.firstOrNull())
        val lanTransfer = try {
            parseLanTransfer(session.parameters["mode"]?.firstOrNull())
        } catch (e: IllegalArgumentException) {
            return ReturnData().setErrorMsg(e.message ?: "mode 不合法")
        }
        val dir = File(appCtx.cacheDir, RESTORE_TMP_DIR).apply { mkdirs() }
        val zip = File(dir, "upload-${UUID.randomUUID()}.zip")
        return try {
            // 不能关闭 session.inputStream：它就是 socket 流，关掉后响应发不出去
            val input = session.inputStream
            zip.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }
            if (isIncompleteUpload(zip, contentLength)) {
                ReturnData().setErrorMsg("上传不完整")
            } else {
                restoreZip(zip, restart, lanTransfer)
            }
        } catch (e: Exception) {
            ReturnData().setErrorMsg("${e.javaClass.simpleName}: ${e.localizedMessage ?: "恢复失败"}")
        } finally {
            zip.delete()
        }
    }

    private fun isIncompleteUpload(zip: File, expected: Long): Boolean = zip.length() != expected

    private suspend fun restoreFromUrl(postData: String?): ReturnData {
        val request = RestoreRequest.parse(postData)
            ?: return ReturnData().setErrorMsg("参数需为 {\"url\":\"http://.../backup.zip\"}")
        val url = request.url ?: return ReturnData().setErrorMsg("URL 不能为空")
        val parsed = runCatching { URI(url) }.getOrNull()
            ?: return ReturnData().setErrorMsg("URL 不合法")
        if (parsed.scheme !in setOf("http", "https")) {
            return ReturnData().setErrorMsg("只支持 http/https")
        }
        val dir = File(appCtx.cacheDir, RESTORE_TMP_DIR).apply { mkdirs() }
        val zip = File(dir, "download-${UUID.randomUUID()}.zip")
        return try {
            val lanTransfer = parseLanTransfer(request.mode)
            downloadZip(url, zip)
            restoreZip(zip, request.restart == true, lanTransfer)
        } catch (e: Exception) {
            ReturnData().setErrorMsg(e.localizedMessage ?: "下载或恢复失败")
        } finally {
            zip.delete()
        }
    }

    private suspend fun restoreZip(zip: File, restart: Boolean, lanTransfer: Boolean): ReturnData {
        // 恢复前先做一次安全备份，放到持久目录并只保留最近 3 份
        val preDir = File(appCtx.filesDir, "$RESTORE_TMP_DIR/pre").apply { mkdirs() }
        val preMode = createPreRestoreBackup(preDir, lanTransfer)
        preDir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(PRE_RESTORE_KEEP)
            ?.forEach { it.delete() }

        Restore.restoreOrThrow(appCtx, Uri.fromFile(zip), lanTransfer = lanTransfer)
        // 默认不重启；只有调用方显式要求且应用在前台时才尽力拉起，避免“杀了拉不起来”
        val restartScheduled = restart && scheduleRestart()
        val data = mutableMapOf<String, Any>(
            "restored" to true,
            "needRestart" to true,
            "restartScheduled" to restartScheduled,
            "mode" to if (lanTransfer) "lan" else "full",
            "preRestoreMode" to preMode,
            "preRestoreBackupDir" to preDir.absolutePath,
        )
        if (restart && !restartScheduled) {
            data["restartSkipped"] = "app_in_background"
        }
        return ReturnData().setData(data)
    }

    /** 生成 pre-restore 备份；full 模式失败（如未设置备份密码）时回退到局域网语义 */
    private suspend fun createPreRestoreBackup(preDir: File, lanTransfer: Boolean): String {
        val target = File(preDir, "pre-restore-${System.currentTimeMillis()}.zip")
        if (lanTransfer) {
            copyLanBackup(target)
            return "lan"
        }
        val tmpDir = File(appCtx.cacheDir, "$RESTORE_TMP_DIR/full-${UUID.randomUUID()}")
            .apply { mkdirs() }
        return try {
            Backup.backupLocked(appCtx, tmpDir.absolutePath, uploadWebDav = false)
            val produced = tmpDir.listFiles()
                ?.firstOrNull { it.isFile && it.extension.equals("zip", true) }
                ?: error("生成完整备份失败")
            produced.copyTo(target, overwrite = true)
            "full"
        } catch (e: Exception) {
            copyLanBackup(target)
            "lan_fallback"
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private suspend fun copyLanBackup(target: File) {
        val pre = Backup.backupForLanTransferLocked(appCtx)
        try {
            pre.copyTo(target, overwrite = true)
        } finally {
            pre.parentFile?.deleteRecursively()
        }
    }

    /** mode=lan（默认，与 /backup 产出一致）/ full（完整备份，可能需要备份密码） */
    private fun parseLanTransfer(mode: String?): Boolean = when (mode?.lowercase()) {
        null, "", "lan" -> true
        "full" -> false
        else -> throw IllegalArgumentException("mode 只支持 lan 或 full")
    }

    private fun downloadZip(url: String, target: File) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = true
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        check(total <= MAX_RESTORE_BYTES) { "备份文件超过 512MB" }
                        output.write(buffer, 0, read)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /** 恢复后尽力重启：仅当应用在前台时拉起启动页并结束进程；后台不杀进程，交给调用方 */
    private fun scheduleRestart(): Boolean {
        if (!isAppForeground()) return false
        Handler(Looper.getMainLooper()).postDelayed({
            // 这 3 秒内被切到后台就不拉也不杀，避免“杀了拉不起来”
            if (!isAppForeground()) return@postDelayed
            runCatching {
                val intent = appCtx.packageManager.getLaunchIntentForPackage(appCtx.packageName)
                intent?.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                intent?.let { appCtx.startActivity(it) }
            }
            exitProcess(0)
        }, RESTART_DELAY_MS)
        return true
    }

    private fun isAppForeground(): Boolean {
        val manager = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        val pid = android.os.Process.myPid()
        return manager.runningAppProcesses?.any {
            it.pid == pid &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } == true
    }

    companion object {
        private const val TAG = "HttpServer"
        private const val JSON_MIME = "application/json; charset=utf-8"
        private const val RESTORE_TMP_DIR = "web_restore"
        private const val PRE_RESTORE_KEEP = 3
        private const val MAX_RESTORE_BYTES = 512L * 1024 * 1024
        private const val RESTART_DELAY_MS = 3_000L
        private const val VUE_CONTENT_SECURITY_POLICY =
            "default-src 'self' data: blob:; " +
                "script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                "img-src * data: blob:; font-src 'self' data: http: https:; " +
                "connect-src * ws: wss:; frame-src 'self' http: https:; " +
                "object-src 'none'; base-uri 'self'"
        private const val LEGACY_REVIEW_RESOURCE_POLICY =
            "default-src 'none'; " +
                "script-src 'unsafe-inline' 'unsafe-eval'; " +
                "style-src 'unsafe-inline'; img-src http: https: data: blob:; " +
                "media-src http: https: data: blob:; font-src http: https: data:; " +
                "connect-src 'none'; object-src 'none'; base-uri http: https:; " +
                "form-action 'none'"
    }

    private fun Response.addWebHeaders(uri: String) {
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("Cache-Control", "no-store")
        addHeader("Cross-Origin-Resource-Policy", "same-origin")
        if (uri != "/legacyReviewPage") addHeader("X-Frame-Options", "SAMEORIGIN")
        if (uri.startsWith("/vue/") && uri.endsWith(".html")) {
            addHeader("Content-Security-Policy", VUE_CONTENT_SECURITY_POLICY)
        }
    }

    private fun legacyReviewPageResponse(
        page: ReviewController.LegacyReviewWebPage?,
    ): Response {
        val protectedHtml = page?.html?.let {
            val meta = "<meta http-equiv=\"Content-Security-Policy\" " +
                "content=\"$LEGACY_REVIEW_RESOURCE_POLICY\">"
            val head = it.indexOf("<head", ignoreCase = true)
            val headEnd = if (head >= 0) it.indexOf('>', head) else -1
            if (headEnd >= 0) it.substring(0, headEnd + 1) + meta + it.substring(headEnd + 1)
            else meta + it
        }
        return if (protectedHtml == null) {
            newFixedLengthResponse(
                Response.Status.NOT_FOUND,
                "text/plain; charset=utf-8",
                "旧评论会话无效或已过期"
            )
        } else {
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", protectedHtml)
        }.apply {
            addWebHeaders("/legacyReviewPage")
            addHeader("Referrer-Policy", "no-referrer")
            addHeader(
                "Content-Security-Policy",
                "sandbox allow-scripts allow-modals; $LEGACY_REVIEW_RESOURCE_POLICY; " +
                    "frame-ancestors ${allowedFrameAncestor(page?.frameOrigin)}"
            )
        }
    }

    private fun allowedFrameAncestor(origin: String?): String {
        val uri = origin?.let { runCatching { URI(it) }.getOrNull() } ?: return "'self'"
        if (uri.scheme !in setOf("http", "https") ||
            uri.rawAuthority.isNullOrBlank() ||
            !uri.rawUserInfo.isNullOrBlank() ||
            !uri.rawPath.isNullOrBlank() ||
            uri.rawQuery != null ||
            uri.rawFragment != null
        ) {
            return "'self'"
        }
        return "${uri.scheme}://${uri.rawAuthority}"
    }

}
