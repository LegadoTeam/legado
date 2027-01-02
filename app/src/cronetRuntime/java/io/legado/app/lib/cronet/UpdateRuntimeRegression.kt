package io.legado.app.lib.cronet

import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.update.AppUpdateGitHub
import io.legado.app.help.update.AppVariant
import io.legado.app.help.update.selectUpdateRelease
import io.legado.app.help.update.toUpdateInfo
import kotlinx.coroutines.runBlocking
import org.chromium.net.CronetEngine
import splitties.init.appCtx

internal fun verifyUpdateRequests(engine: CronetEngine): String {
    val stable = "legado_app_3.26122500_universal_release.apk"
    val beta = "legado_app_3.26122500_universal_release_vc39001.apk"
    fun release(file: String, preview: Boolean) = """
        {"tag_name":"${if (preview) "beta" else "3.26122500"}",
         "prerelease":$preview, "body":"Notes", "assets":[{
            "name":"$file", "content_type":"application/vnd.android.package-archive",
            "created_at":"2026-12-25T00:00:00Z", "state":"uploaded", "size":1234,
            "url":"https://example.invalid/asset", "browser_download_url":"https://example.invalid/$file"
        }]}
    """.trimIndent()
    val path = "/repos/LegadoTeam/legado/releases"
    val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            if (session.uri == "/limited" || session.uri == "/denied") {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "refused")
                    .apply {
                        addHeader("Cache-Control", "no-store")
                        if (session.uri == "/limited") addHeader("Retry-After", "61")
                    }
            }
            val json = when (session.uri) {
                path -> "[${release(beta, true)},${release(stable, false)}]"
                "$path/tags/beta" -> release(beta, true)
                else -> return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "missing")
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", json)
                .apply { addHeader("Cache-Control", "no-store") }
        }
    }
    server.start()
    try {
        val base = "http://127.0.0.1:${server.listeningPort}"
        // Only route the two GitHub requests to the fixture. Retain the production interceptors.
        val client = okHttpClient.newBuilder().apply {
            interceptors().add(0) { chain ->
                val request = chain.request()
                check(request.url.isHttps && request.url.host == "api.github.com")
                val url = request.url.toString().replaceFirst("https://api.github.com", base)
                chain.proceed(request.newBuilder().url(url).build())
            }
        }.build()
        verifyCronetRequests(engine, setOf("$base$path?per_page=30", "$base$path/tags/beta")) {
            runBlocking {
                val abis = listOf("x86_64")
                val releases = AppUpdateGitHub.getLatestRelease(client)
                check(releases.single().name == stable)
                val info = checkNotNull(selectUpdateRelease(
                    releases, AppVariant.BETA_RELEASE, "3.26122400", abis
                )).toUpdateInfo()
                check(!info.isBeta && info.fileName == stable)
                check(info.updateLog == "Notes" && info.size == 1234L)
                check(info.downloadUrl == "https://cdn.mgz.la/app/$stable")
                check(info.mirrorDownloadUrl == "https://cdn.gigu.edu.kg/app/$stable")
                check(info.alternateMirrorDownloadUrl == "https://cdn.cgu.edu.kg/app/$stable")
                check(info.backupDownloadUrl == "https://example.invalid/$stable")

                val builds = AppUpdateGitHub.getBetaRelease(client)
                val preview = checkNotNull(selectUpdateRelease(
                    builds, AppVariant.BETA_RELEASE, "3.26122500", abis, currentVersionCode = 39000
                )).toUpdateInfo(isBeta = true)
                check(preview.isBeta && preview.fileName == beta)
                check(preview.downloadUrl == "https://example.invalid/$beta")
                check(preview.mirrorDownloadUrl == null && preview.alternateMirrorDownloadUrl == null)
                check(preview.backupDownloadUrl == null)
            }
        }
        // Exercise both 403 messages through the same client, including the localized resources.
        runBlocking {
            for (route in listOf("limited", "denied")) {
                val failureClient = okHttpClient.newBuilder().apply {
                    interceptors().add(0) { chain ->
                        val request = chain.request()
                        check(request.url.host == "api.github.com")
                        chain.proceed(request.newBuilder().url("$base/$route").build())
                    }
                }.build()
                val expected = if (route == "limited") {
                    appCtx.getString(R.string.update_rate_limited_wait, 403, 2L)
                } else {
                    appCtx.getString(R.string.update_access_denied)
                }
                for (preview in listOf(false, true)) {
                    val error = runCatching {
                        if (preview) AppUpdateGitHub.getBetaRelease(failureClient)
                        else AppUpdateGitHub.getLatestRelease(failureClient)
                    }.exceptionOrNull()
                    check(error is NoStackTraceException && error.message == expected) {
                        "Unexpected $route result (beta=$preview): $error"
                    }
                }
            }
        }
        return "updates=stable,beta,limited,denied"
    } finally {
        server.stop()
    }
}
