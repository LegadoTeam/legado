package io.legado.app.service

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.help.update.UpdateDownload
import io.legado.app.utils.IntentType
import io.legado.app.utils.applyPromotedProgress
import io.legado.app.utils.openFileUri
import io.legado.app.utils.progressPercent
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splitties.init.appCtx
import splitties.systemservices.downloadManager
import splitties.systemservices.notificationManager

internal fun isActiveDownloadStatus(statusCode: Int): Boolean =
    statusCode == DownloadManager.STATUS_PENDING ||
        statusCode == DownloadManager.STATUS_PAUSED ||
        statusCode == DownloadManager.STATUS_RUNNING

/**
 * 下载文件
 */
class DownloadService : BaseService() {
    companion object {
        private const val TERMINAL_NOTIFICATION_DURATION = 4_500L
        private const val RESULT_NOTIFICATION_DELAY = 100L
        private const val EXTRA_DOWNLOAD_ID = "io.legado.app.download.id"
        private const val EXTRA_INITIAL_URL = "io.legado.app.download.initial_url"
        private const val EXTRA_DOWNLOAD_URL = "io.legado.app.download.url"
        private const val EXTRA_DOWNLOAD_FILE_NAME = "io.legado.app.download.file_name"
        private const val EXTRA_RESULT_NOTIFICATION = "io.legado.app.download.result"
    }

    private enum class DownloadState {
        ACTIVE,
        COMPLETED,
        FAILED,
        CANCELED
    }

    private val groupKey = "${appCtx.packageName}.download"
    private val downloads = hashMapOf<Long, DownloadInfo>()
    private val terminalJobs = hashMapOf<Long, Job>()
    private var nextNotificationId = NotificationId.Download
    private var upStateJob: Job? = null
    // 系统下载不会随最近任务一起结束，仍需处理完成回调和安装通知。
    override val stopOnTaskRemoved: Boolean
        get() = downloads.values.none { it.isAppUpdate && it.state == DownloadState.ACTIVE }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            queryState()
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onDestroy() {
        upStateJob?.cancel()
        terminalJobs.values.forEach { it.cancel() }
        downloads.values.forEach { downloadInfo ->
            if (downloadInfo.state == DownloadState.COMPLETED ||
                downloadInfo.state == DownloadState.FAILED
            ) {
                notificationManager.cancel(downloadInfo.notificationId)
                updateResultNotification(downloadInfo)
            } else if (downloadInfo.isPromoted) {
                notificationManager.cancel(downloadInfo.notificationId)
            }
        }
        unregisterReceiver(downloadReceiver)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.start -> startDownload(
                intent.getStringExtra("url"),
                intent.getStringExtra("fileName"),
                intent.getBooleanExtra("isAppUpdate", false),
                intent.getIntExtra("notificationId", 0),
                intent.getStringArrayExtra("mirrors").orEmpty().toList(),
                intent.getLongExtra("expectedSize", 0L)
            )

            IntentAction.play -> {
                val id = intent.getLongExtra("downloadId", 0)
                val fileName = intent.getStringExtra("fileName")
                when (downloads[id]?.state) {
                    DownloadState.COMPLETED -> openDownload(id, downloads[id]?.fileName)
                    DownloadState.CANCELED -> toastOnUi("下载已取消")
                    DownloadState.FAILED -> toastOnUi("下载失败")
                    null -> if (fileName.isNullOrBlank()) {
                        toastOnUi("未完成,下载的文件夹Download")
                    } else {
                        openDownload(id, fileName)
                    }

                    else -> toastOnUi("未完成,下载的文件夹Download")
                }
            }

            IntentAction.stop -> {
                val downloadId = intent.getLongExtra("downloadId", 0)
                if (!intent.getBooleanExtra(EXTRA_RESULT_NOTIFICATION, false)) {
                    cancelDownload(downloadId)
                }
            }
        }
        val result = super.onStartCommand(intent, flags, startId)
        if (downloads.isEmpty()) {
            stopSelfResult(startId)
        }
        return result
    }

    /**
     * 开始下载
     */
    @Synchronized
    private fun startDownload(
        url: String?,
        fileName: String?,
        isAppUpdate: Boolean,
        preferredNotificationId: Int,
        mirrors: List<String>,
        expectedSize: Long
    ) {
        if (url == null || fileName == null) {
            if (downloads.isEmpty()) {
                stopSelf()
            }
            return
        }
        val active = downloads.values.any {
            it.state == DownloadState.ACTIVE &&
                (it.url == url || (isAppUpdate && it.isAppUpdate && it.fileName == fileName))
        }
        if (active) {
            toastOnUi("已在下载列表")
            return
        }
        kotlin.runCatching {
            val update = if (isAppUpdate) {
                val urls = (listOf(url) + mirrors.filter { it.isNotBlank() }).distinct()
                UpdateDownload(urls, expectedSize)
            } else null
            val downloadId = enqueue(url, fileName, update)
            downloads[downloadId] = DownloadInfo(
                downloadId, url, fileName,
                allocateNotificationId(url, fileName, preferredNotificationId),
                update
            )
            queryState()
            if (upStateJob == null) {
                checkDownloadState()
            }
        }.onFailure {
            it.printStackTrace()
            val msg = when (it) {
                is SecurityException -> "下载出错,没有存储权限"
                else -> "下载出错,${it.localizedMessage}"
            }
            toastOnUi(msg)
            AppLog.put(msg, it)
        }
    }

    private fun enqueue(url: String, fileName: String, update: UpdateDownload?): Long {
        val request = DownloadManager.Request(Uri.parse(url))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN)
        val destination = if (update?.renamed == true) {
            "${fileName.substringBeforeLast('.')} (${System.currentTimeMillis()}).apk"
        } else fileName
        if (update != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Android 6–9 写公共下载目录需要额外的存储权限。
            request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, destination)
        } else {
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, destination)
        }
        return downloadManager.enqueue(request)
    }

    /**
     * 取消下载
     */
    @Synchronized
    private fun cancelDownload(downloadId: Long) {
        val downloadInfo = downloads.values.firstOrNull { it.initialId == downloadId } ?: return
        if (downloadInfo.state != DownloadState.ACTIVE) return
        downloadManager.remove(downloadInfo.id)
        markCanceled(downloadInfo)
    }

    private fun markCanceled(downloadInfo: DownloadInfo) {
        downloadInfo.state = DownloadState.CANCELED
        updateTerminalNotification(downloadInfo, getString(R.string.download_live_canceled))
        scheduleTerminalCleanup(downloadInfo.id)
    }

    /**
     * 下载成功
     */
    @Synchronized
    private fun successDownload(downloadId: Long, bytes: Long) {
        val downloadInfo = downloads[downloadId] ?: return
        if (downloadInfo.state != DownloadState.ACTIVE) return
        val update = downloadInfo.update
        if (update != null) {
            if (!update.sizeMatches(bytes)) {
                // 仅清理当前下载返回的错误内容，防止把错误页交给安装器。
                runCatching { downloadManager.remove(downloadId) }
                failDownload(downloadId, DownloadManager.ERROR_HTTP_DATA_ERROR, sizeMismatch = true)
                return
            }
            val uri = downloadManager.getUriForDownloadedFile(downloadId)
            if (uri == null) {
                failDownload(downloadId, DownloadManager.ERROR_FILE_ERROR)
                return
            }
            // Android 12 起不能通过通知启动服务再打开安装器。
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, IntentType.from(downloadInfo.fileName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            downloadInfo.installIntent = PendingIntent.getActivity(
                this, downloadId.toInt(), intent, PendingIntent.FLAG_IMMUTABLE
            )
        }
        downloadInfo.state = DownloadState.COMPLETED
        openDownload(downloadId, downloadInfo.fileName)
        updateTerminalNotification(
            downloadInfo,
            if (downloadInfo.isAppUpdate) {
                getString(R.string.download_live_update_completed)
            } else {
                getString(R.string.download_live_completed)
            }
        )
        scheduleTerminalCleanup(downloadId)
    }

    @Synchronized
    private fun failDownload(downloadId: Long, reason: Int, sizeMismatch: Boolean = false) {
        val downloadInfo = downloads[downloadId] ?: return
        if (downloadInfo.state != DownloadState.ACTIVE) return
        val update = downloadInfo.update
        if (update != null) {
            val detail = when {
                sizeMismatch -> getString(R.string.update_download_size)
                reason in 400..599 -> "HTTP $reason"
                reason == DownloadManager.ERROR_INSUFFICIENT_SPACE ->
                    getString(R.string.update_download_no_space)
                reason == DownloadManager.ERROR_FILE_ALREADY_EXISTS ->
                    getString(R.string.update_download_exists)
                reason == DownloadManager.ERROR_DEVICE_NOT_FOUND ||
                    reason == DownloadManager.ERROR_FILE_ERROR ->
                    getString(R.string.update_download_storage)
                else -> "DownloadManager $reason"
            }
            val host = Uri.parse(update.url).host
            val code = if (sizeMismatch) "" else " ($reason)"
            AppLog.put("更新下载失败 $host $detail$code ${downloadInfo.progress}/${update.expectedSize}")
            val next = update.retry(reason)
            if (next != null && retryUpdate(downloadInfo, next)) return
            downloadInfo.failure = detail
        }
        downloadInfo.state = DownloadState.FAILED
        updateTerminalNotification(
            downloadInfo, getString(R.string.download_live_failed) + downloadInfo.failureText
        )
        scheduleTerminalCleanup(downloadId)
    }

    private fun retryUpdate(info: DownloadInfo, next: UpdateDownload): Boolean {
        val id = runCatching { enqueue(next.url, info.fileName, next) }.getOrElse {
            AppLog.put("无法重新开始更新下载", it)
            return false
        }
        // 换线路只更换系统任务，已发出的取消操作和通知仍指向本次更新。
        val retry = DownloadInfo(
            id, next.url, info.fileName, info.notificationId, next,
            initialId = info.initialId, startTime = info.startTime
        )
        downloads.remove(info.id)
        downloads[id] = retry
        updateActiveNotification(retry, DownloadManager.STATUS_PENDING)
        return true
    }

    private fun scheduleTerminalCleanup(downloadId: Long) {
        terminalJobs.remove(downloadId)?.cancel()
        terminalJobs[downloadId] = lifecycleScope.launch {
            delay(TERMINAL_NOTIFICATION_DURATION + RESULT_NOTIFICATION_DELAY)
            finishDownload(downloadId)
        }
    }

    @Synchronized
    private fun finishDownload(downloadId: Long) {
        val downloadInfo = downloads.remove(downloadId) ?: return
        terminalJobs.remove(downloadId)
        notificationManager.cancel(downloadInfo.notificationId)
        if (downloadInfo.state == DownloadState.COMPLETED ||
            downloadInfo.state == DownloadState.FAILED
        ) {
            updateResultNotification(downloadInfo)
        }
        if (downloads.isEmpty()) {
            stopSelf()
        }
    }

    private fun checkDownloadState() {
        upStateJob?.cancel()
        upStateJob = lifecycleScope.launch {
            while (isActive) {
                queryState()
                delay(1000)
            }
        }
    }

    /**
     * 查询下载进度
     */
    @Synchronized
    private fun queryState() {
        if (downloads.isEmpty()) {
            upStateJob?.cancel()
            upStateJob = null
            stopSelf()
            return
        }
        val activeIds = downloads
            .filterValues { it.state == DownloadState.ACTIVE }
            .keys
        if (activeIds.isEmpty()) {
            upStateJob?.cancel()
            upStateJob = null
            return
        }
        val missing = activeIds.toMutableSet()
        val query = DownloadManager.Query()
        query.setFilterById(*activeIds.toLongArray())
        downloadManager.query(query).use { cursor ->
            if (cursor.moveToFirst()) {
                val idIndex = cursor.getColumnIndex(DownloadManager.COLUMN_ID)
                val progressIndex =
                    cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val fileSizeIndex = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val statusIndex = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val reasonIndex = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                do {
                    val id = cursor.getLong(idIndex)
                    missing.remove(id)
                    val progress = cursor.getLong(progressIndex)
                    val max = cursor.getLong(fileSizeIndex)
                        .coerceIn(0L, Int.MAX_VALUE.toLong())
                        .toInt()
                    val statusCode = cursor.getInt(statusIndex)
                    downloads[id]?.let { downloadInfo ->
                        if (downloadInfo.state != DownloadState.ACTIVE) return@let
                        downloadInfo.missingQueries = 0
                        downloadInfo.progress = progress.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        downloadInfo.max = max
                        when (statusCode) {
                            DownloadManager.STATUS_SUCCESSFUL -> successDownload(id, progress)
                            DownloadManager.STATUS_FAILED -> failDownload(id, cursor.getInt(reasonIndex))
                            else -> updateActiveNotification(downloadInfo, statusCode)
                        }
                    }
                } while (cursor.moveToNext())
            }
        }
        // 用户从系统下载列表移除任务后不会再有完成回调。
        for (id in missing) {
            val info = downloads[id] ?: continue
            if (info.isAppUpdate && ++info.missingQueries >= 2) markCanceled(info)
        }
        if (downloads.values.none { it.state == DownloadState.ACTIVE }) {
            upStateJob?.cancel()
            upStateJob = null
        }
    }

    private fun updateActiveNotification(downloadInfo: DownloadInfo, statusCode: Int) {
        val criticalText = if (downloadInfo.max > 0) {
            getString(
                R.string.download_live_downloading,
                progressPercent(downloadInfo.progress, downloadInfo.max) ?: 0
            )
        } else {
            getString(R.string.download_live_waiting)
        }
        val contentText = when (statusCode) {
            DownloadManager.STATUS_PAUSED -> getString(R.string.pause)
            DownloadManager.STATUS_PENDING -> getString(R.string.wait_download)
            DownloadManager.STATUS_RUNNING -> getString(R.string.downloading)
            else -> getString(R.string.unknown_state)
        }
        downloadInfo.isPromoted = upDownloadNotification(
            downloadInfo,
            contentText,
            criticalText,
            terminal = false
        )
    }

    private fun updateTerminalNotification(downloadInfo: DownloadInfo, statusText: String) {
        downloadInfo.isPromoted = upDownloadNotification(
            downloadInfo,
            statusText,
            statusText,
            terminal = true
        )
    }

    private fun updateResultNotification(downloadInfo: DownloadInfo) {
        val statusText = when (downloadInfo.state) {
            DownloadState.COMPLETED -> getString(R.string.download_success)
            DownloadState.FAILED -> getString(R.string.download_error) + downloadInfo.failureText
            else -> return
        }
        upDownloadNotification(
            downloadInfo,
            statusText,
            statusText,
            terminal = false,
            result = true
        )
    }

    /**
     * 打开下载文件
     */
    private fun openDownload(downloadId: Long, fileName: String?) {
        kotlin.runCatching {
            downloadManager.getUriForDownloadedFile(downloadId)?.let { uri ->
                val type = IntentType.from(fileName)
                openFileUri(uri, type)
            }
        }.onFailure {
            AppLog.put("打开下载文件${fileName}出错", it)
        }
    }

    override fun startForegroundNotification() {
        val notification = NotificationCompat.Builder(this, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_download)
            .setSubText(getString(R.string.action_download))
            .setGroup(groupKey)
            .setGroupSummary(true)
            .setOngoing(true)
            .build()
        startForeground(NotificationId.DownloadService, notification)
    }

    /**
     * 更新通知
     */
    private fun upDownloadNotification(
        downloadInfo: DownloadInfo,
        contentText: String,
        criticalText: String,
        terminal: Boolean,
        result: Boolean = false
    ): Boolean {
        val notificationBuilder = NotificationCompat.Builder(this, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_download)
            .setSubText(getString(R.string.action_download))
            .setContentTitle(contentText)
            .setContentText(downloadInfo.fileName)
            .setOnlyAlertOnce(true)
            .apply {
                if (downloadInfo.installIntent != null) {
                    setContentIntent(downloadInfo.installIntent)
                } else if (result || downloadInfo.state == DownloadState.COMPLETED) {
                    val action = if (result && downloadInfo.state == DownloadState.FAILED) {
                        IntentAction.start
                    } else {
                        IntentAction.play
                    }
                    setContentIntent(
                        servicePendingIntent<DownloadService>(action, downloadInfo.id.toInt()) {
                            putExtra("downloadId", downloadInfo.id)
                            putExtra("fileName", downloadInfo.fileName)
                            if (action == IntentAction.start) {
                                val update = downloadInfo.update
                                putExtra("url", downloadInfo.initialUrl)
                                if (update != null) {
                                    putExtra("mirrors", update.urls.drop(1).toTypedArray())
                                    putExtra("expectedSize", update.expectedSize)
                                }
                                putExtra("isAppUpdate", downloadInfo.isAppUpdate)
                                putExtra("notificationId", downloadInfo.notificationId)
                            }
                        }
                    )
                }
            }
            .addExtras(Bundle().apply {
                putLong(EXTRA_DOWNLOAD_ID, downloadInfo.id)
                putString(EXTRA_DOWNLOAD_URL, downloadInfo.url)
                putString(EXTRA_INITIAL_URL, downloadInfo.initialUrl)
                putString(EXTRA_DOWNLOAD_FILE_NAME, downloadInfo.fileName)
                putBoolean(EXTRA_RESULT_NOTIFICATION, result)
            })
            .setDeleteIntent(
                servicePendingIntent<DownloadService>(IntentAction.stop, downloadInfo.initialId.toInt()) {
                    putExtra("downloadId", downloadInfo.initialId)
                    putExtra("notificationId", downloadInfo.notificationId)
                    putExtra(EXTRA_RESULT_NOTIFICATION, result)
                }
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setWhen(downloadInfo.startTime)
            .apply {
                if (!result) setGroup(groupKey)
            }
            .apply {
                if (terminal) setTimeoutAfter(TERMINAL_NOTIFICATION_DURATION)
            }
        val promoted = notificationBuilder.applyPromotedProgress(
            this,
            AppConst.channelIdDownload,
            eligible = !result,
            ongoing = !result,
            max = downloadInfo.max,
            progress = downloadInfo.progress,
            criticalText = criticalText,
            terminal = terminal
        )
        if (!terminal && !result) {
            notificationBuilder.addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<DownloadService>(IntentAction.stop, downloadInfo.initialId.toInt()) {
                    putExtra("downloadId", downloadInfo.initialId)
                    putExtra("notificationId", downloadInfo.notificationId)
                }
            )
            if (!promoted && downloadInfo.progress < downloadInfo.max) {
                notificationBuilder.setProgress(downloadInfo.max, downloadInfo.progress, false)
            }
        }
        if (result) {
            notificationBuilder.setAutoCancel(true)
        }
        notificationManager.notify(downloadInfo.notificationId, notificationBuilder.build())
        return promoted
    }

    private fun allocateNotificationId(
        url: String,
        fileName: String,
        preferredNotificationId: Int = 0
    ): Int {
        val oldTerminal = downloads.values.firstOrNull {
            it.initialUrl == url && it.fileName == fileName && it.state != DownloadState.ACTIVE
        }
        if (oldTerminal != null) {
            terminalJobs.remove(oldTerminal.id)?.cancel()
            downloads.remove(oldTerminal.id)
            notificationManager.cancel(oldTerminal.notificationId)
            return oldTerminal.notificationId
        }
        val oldResult = notificationManager.activeNotifications.firstOrNull { item ->
            val extras = item.notification.extras
            extras.getBoolean(EXTRA_RESULT_NOTIFICATION) &&
                (extras.getString(EXTRA_INITIAL_URL) ?: extras.getString(EXTRA_DOWNLOAD_URL)) == url &&
                extras.getString(EXTRA_DOWNLOAD_FILE_NAME) == fileName
        }
        if (oldResult != null) {
            notificationManager.cancel(oldResult.id)
            return oldResult.id
        }
        if (preferredNotificationId > 0 && notificationManager.activeNotifications.none {
                it.id == preferredNotificationId
            }) {
            return preferredNotificationId
        }
        val activeIds = notificationManager.activeNotifications.mapTo(hashSetOf()) { it.id }
        while (nextNotificationId in activeIds) {
            nextNotificationId++
        }
        return nextNotificationId++
    }

    private data class DownloadInfo(
        val id: Long,
        val url: String,
        val fileName: String,
        val notificationId: Int,
        val update: UpdateDownload?,
        val initialId: Long = id,
        val startTime: Long = System.currentTimeMillis(),
        var progress: Int = 0,
        var max: Int = 0,
        var state: DownloadState = DownloadState.ACTIVE,
        var isPromoted: Boolean = false,
        var failure: String? = null,
        var missingQueries: Int = 0,
        var installIntent: PendingIntent? = null
    ) {
        val initialUrl: String get() = update?.urls?.first() ?: url
        val isAppUpdate: Boolean get() = update != null
        val failureText: String get() = failure?.let { " · $it" }.orEmpty()
    }

}
