package io.legado.app.help.update

import android.os.Build
import androidx.annotation.Keep
import androidx.annotation.StringRes
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import kotlinx.coroutines.CoroutineScope
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Response
import splitties.init.appCtx

@Keep
@Suppress("unused")
object AppUpdateGitHub : AppUpdate.AppUpdateInterface {

    private val checkVariant: AppVariant
        get() = AppConst.appInfo.appVariant.takeUnless { it == AppVariant.UNKNOWN }
            ?: AppVariant.OFFICIAL

    internal suspend fun getLatestRelease(client: OkHttpClient = okHttpClient): List<AppReleaseInfo> {
        val lastReleaseUrl =
            "https://api.github.com/repos/LegadoTeam/legado/releases?per_page=30"
        val body = client.newCallResponse { url(lastReleaseUrl) }.use {
            it.releaseBody(R.string.check_update_failed)
        }
        val releases = GSON.fromJsonArray<GithubRelease>(body).getOrElse {
            throw NoStackTraceException(appCtx.getString(R.string.check_update_failed))
        }
        return releases
            .filterNot { it.isPreRelease }
            .flatMap { it.gitReleaseToAppReleaseInfo() }
            .sortedByDescending { it.createdAt }
    }

    internal suspend fun getBetaRelease(client: OkHttpClient = okHttpClient): List<AppReleaseInfo> {
        val body = client.newCallResponse {
            url("https://api.github.com/repos/LegadoTeam/legado/releases/tags/beta")
        }.use { it.releaseBody(R.string.check_beta_update_failed) }
        return runCatching {
            GSON.fromJson(body, GithubRelease::class.java).gitReleaseToAppReleaseInfo()
        }.getOrElse {
            throw NoStackTraceException(
                appCtx.getString(R.string.check_beta_update_failed) + " " + it.localizedMessage
            )
        }
    }

    private fun Response.releaseBody(@StringRes failureMessage: Int): String {
        if (!isSuccessful) {
            val limit = gitHubUpdateRateLimit(code, headers)
            val message = when {
                limit?.minutes != null ->
                    appCtx.getString(R.string.update_rate_limited_wait, code, limit.minutes)
                limit != null -> appCtx.getString(R.string.update_rate_limited, code)
                code == 403 -> appCtx.getString(R.string.update_access_denied)
                else -> "${appCtx.getString(failureMessage)} ($code)"
            }
            throw NoStackTraceException(message)
        }
        return body.text().ifBlank { throw NoStackTraceException(appCtx.getString(failureMessage)) }
    }

    override fun check(
        scope: CoroutineScope,
    ): Coroutine<AppUpdate.UpdateInfo> {
        return Coroutine.async(scope) {
            selectUpdateRelease(
                releases = getLatestRelease(),
                appVariant = checkVariant,
                currentVersionName = AppConst.appInfo.versionName,
                supportedAbis = Build.SUPPORTED_ABIS.toList()
            )
                ?.let { return@async it.toUpdateInfo() }
            throw NoStackTraceException("已是最新版本")
        }.timeout(10000)
    }

    fun checkBeta(scope: CoroutineScope): Coroutine<AppUpdate.UpdateInfo> {
        return Coroutine.async(scope) {
            val variant = AppConst.betaUpdateVariant
                ?: throw NoStackTraceException(appCtx.getString(R.string.beta_update_unsupported))
            val releases = getBetaRelease()
            selectUpdateRelease(
                releases = releases,
                appVariant = variant,
                currentVersionName = AppConst.appInfo.versionName,
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                currentVersionCode = AppConst.appInfo.versionCode
            )
                ?.let { return@async it.toUpdateInfo(isBeta = true) }
            if (releases.any {
                    it.appVariant == variant && it.isNewerThan(
                        AppConst.appInfo.versionName,
                        AppConst.appInfo.versionCode
                    )
                }) {
                throw NoStackTraceException(appCtx.getString(R.string.beta_update_no_compatible_apk))
            }
            throw NoStackTraceException(appCtx.getString(R.string.latest_beta_version))
        }.timeout(10000)
    }
}

internal data class UpdateRateLimit(val minutes: Long?)

// An ordinary 403 does not prove that the GitHub API quota was exhausted.
internal fun gitHubUpdateRateLimit(
    code: Int,
    headers: Headers,
    nowSeconds: Long = System.currentTimeMillis() / 1000
): UpdateRateLimit? {
    if (code != 403 && code != 429) return null
    val exhausted = headers["X-RateLimit-Remaining"] == "0"
    val now = headers.getDate("Date")?.time?.div(1000) ?: nowSeconds
    val retry = headers["Retry-After"]?.toLongOrNull()?.takeIf { it >= 0 }
        ?: headers.getDate("Retry-After")?.let { it.time / 1000 - now }
    if (code == 403 && !exhausted && retry == null) return null
    val reset = if (exhausted) headers["X-RateLimit-Reset"]?.toLongOrNull() else null
    val wait = maxOf(retry ?: 0L, reset?.minus(now) ?: 0L)
    // Ignore unusable clocks and malformed delays, while keeping the rate-limit notice.
    return UpdateRateLimit(wait.takeIf { it in 1L..86_400L }?.let { (it + 59) / 60 })
}

internal fun AppReleaseInfo.toUpdateInfo(isBeta: Boolean = false): AppUpdate.UpdateInfo {
    val cdnUrls = resolveAppUpdateCdnUrls(name, isBeta)
    val primaryUrl = cdnUrls.firstOrNull() ?: downloadUrl
    return AppUpdate.UpdateInfo(
        tagName = versionName,
        updateLog = note,
        downloadUrl = primaryUrl,
        fileName = name,
        backupDownloadUrl = downloadUrl.takeUnless { it == primaryUrl },
        mirrorDownloadUrl = cdnUrls.getOrNull(1),
        alternateMirrorDownloadUrl = cdnUrls.getOrNull(2),
        size = size,
        createdAt = createdAt,
        isBeta = isBeta
    )
}
