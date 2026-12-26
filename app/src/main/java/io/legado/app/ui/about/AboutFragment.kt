package io.legado.app.ui.about

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.annotation.StringRes
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.legado.app.R
import io.legado.app.constant.AppConst.appInfo
import io.legado.app.constant.AppLog
import io.legado.app.help.CrashHandler
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.lib.dialogs.selector
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.widget.dialog.TextDialog
import io.legado.app.utils.FileDoc
import io.legado.app.utils.LogUtils
import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.createFileIfNotExist
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.delete
import io.legado.app.utils.externalCache
import io.legado.app.utils.externalFiles
import io.legado.app.utils.find
import io.legado.app.utils.list
import io.legado.app.utils.openInputStream
import io.legado.app.utils.openOutputStream
import io.legado.app.utils.openUrl
import io.legado.app.utils.sendMail
import io.legado.app.utils.share
import io.legado.app.utils.sendToClip
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splitties.init.appCtx
import java.io.File

class AboutFragment : PreferenceFragmentCompat() {

    private val selectBackupPath = registerForActivityResult(HandleFileContract()) { result ->
        val uri = result.uri ?: return@registerForActivityResult
        val path = if (uri.isContentScheme()) uri.toString() else uri.path
        if (path.isNullOrBlank()) return@registerForActivityResult
        AppConfig.backupPath = path
        saveLogTo(path)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.about)
        findPreference<Preference>("update_log")?.summary =
            "${getString(R.string.version)} ${appInfo.versionName}"
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listView.overScrollMode = View.OVER_SCROLL_NEVER
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        when (preference.key) {
            "contributors" -> openUrl(R.string.contributors_url)
            "update_log" -> showMdFile(getString(R.string.update_log), "updateLog.md")
            "check_update" -> checkAppUpdate()
            "check_beta_update" -> checkAppUpdate(beta = true)
            "mail" -> requireContext().sendMail(getString(R.string.email))
            "license" -> showMdFile(getString(R.string.license), "LICENSE.md")
            "disclaimer" -> showMdFile(getString(R.string.disclaimer), "disclaimer.md")
            "privacyPolicy" -> showMdFile(getString(R.string.privacy_policy), "privacyPolicy.md")
            "gzGzh" -> requireContext().sendToClip(getString(R.string.legado_gzh))
            "crashLog" -> showDialogFragment<CrashLogsDialog>()
            "saveLog" -> saveLog()
            "createHeapDump" -> createHeapDump()
        }
        return super.onPreferenceTreeClick(preference)
    }

    @Suppress("SameParameterValue")
    private fun openUrl(@StringRes addressID: Int) {
        requireContext().openUrl(getString(addressID))
    }

    /**
     * 显示md文件
     */
    private fun showMdFile(title: String, fileName: String) {
        val mdText = String(requireContext().assets.open(fileName).readBytes())
        showDialogFragment(TextDialog(title, mdText, TextDialog.Mode.MD))
    }

    /**
     * 加入qq群
     */
    private fun joinQQGroup(key: String): Boolean {
        val intent = Intent()
        intent.data =
            Uri.parse("mqqopensdkapi://bizAgent/qm/qr?url=http%3A%2F%2Fqm.qq.com%2Fcgi-bin%2Fqm%2Fqr%3Ffrom%3Dapp%26p%3Dandroid%26k%3D$key")
        // 此Flag可根据具体产品需要自定义，如设置，则在加群界面按返回，返回手Q主界面，不设置，按返回会返回到呼起产品界面
        // intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        kotlin.runCatching {
            startActivity(intent)
            return true
        }.onFailure {
            toastOnUi("添加失败,请手动添加")
        }
        return false
    }

    private fun saveLog() {
        val backupPath = AppConfig.backupPath
        if (!backupPath.isNullOrBlank()) {
            saveLogTo(backupPath)
            return
        }
        context?.selector(
            title = getString(R.string.save_log),
            items = listOf(
                getString(R.string.default_path),
                getString(R.string.select_folder),
                getString(R.string.share_selected_source)
            )
        ) { _, index ->
            if (!isAdded) return@selector
            when (index) {
                0 -> saveLogTo(appCtx.externalFiles.absolutePath)
                1 -> selectBackupPath.launch {}
                2 -> shareLogZip()
            }
        }
    }

    private fun saveLogTo(path: String) {
        Coroutine.async {
            if (!AppConfig.recordLog) {
                appCtx.toastOnUi("未开启日志记录，请去其他设置打开记录日志")
                delay(3000)
            }
            val doc = FileDoc.fromUri(Uri.parse(path), true)
            copyLogs(doc)
            copyHeapDump(doc)
            appCtx.toastOnUi("已保存至备份目录")
        }.onError {
            AppLog.put("保存日志出错\n${it.localizedMessage}", it, true)
        }
    }

    private fun logZipName(): String =
        "logs-${LogUtils.getCurrentDateStr("yyyyMMdd-HHmmss")}.zip"

    private fun cleanupExpiredLogZips() {
        val now = System.currentTimeMillis()
        appCtx.externalCache.listFiles()?.forEach { file ->
            if (file.isFile && tempLogZipRegex.matches(file.name) &&
                now - file.lastModified() > EXPIRE_LOG_ZIP_MS
            ) {
                file.delete()
            }
        }
    }

    private fun shareLogZip() {
        Coroutine.async {
            if (!AppConfig.recordLog) {
                appCtx.toastOnUi("未开启日志记录，请去其他设置打开记录日志")
                delay(3000)
            }
            cleanupExpiredLogZips()
            logZipMutex.withLock {
                val zipFile = newTempLogZipFile()
                zipLogs(zipFile)
                zipFile
            }
        }.onSuccess { zipFile ->
            if (isAdded) {
                context?.share(zipFile, "application/zip")
            } else {
                zipFile.delete()
            }
        }.onError {
            AppLog.put("分享日志出错\n${it.localizedMessage}", it, true)
        }
    }

    private fun createHeapDump() {
        Coroutine.async {
            val backupPath = AppConfig.backupPath ?: let {
                appCtx.toastOnUi("未设置备份目录")
                return@async
            }
            if (!AppConfig.recordHeapDump) {
                appCtx.toastOnUi("未开启堆转储记录，请去其他设置打开记录堆转储")
                delay(3000)
            }
            appCtx.toastOnUi("开始创建堆转储")
            System.gc()
            CrashHandler.doHeapDump(true)
            val doc = FileDoc.fromUri(Uri.parse(backupPath), true)
            if (!copyHeapDump(doc)) {
                appCtx.toastOnUi("未找到堆转储文件")
            } else {
                appCtx.toastOnUi("已保存至备份目录")
            }
        }.onError {
            AppLog.put("保存堆转储失败\n${it.localizedMessage}", it)
        }
    }

    private fun zipLogs(zipFile: File) {
        val cacheDir = appCtx.externalCache
        val logFiles = File(cacheDir, "logs")
        val crashFiles = File(cacheDir, "crash")
        val logcatFile = File(cacheDir, "logcat.txt")

        dumpLogcat(logcatFile)
        ZipUtils.zipFiles(arrayListOf(logFiles, crashFiles, logcatFile), zipFile)
    }

    private suspend fun copyLogs(doc: FileDoc) {
        logZipMutex.withLock {
            val zipFile = newTempLogZipFile()
            try {
                zipLogs(zipFile)
                val targetName = resolveConflictName(doc, logZipName())
                val target = doc.createFileIfNotExist(targetName)
                val out = target.openOutputStream().getOrThrow()
                zipFile.inputStream().use { input ->
                    out.use { output -> input.copyTo(output) }
                }
            } finally {
                zipFile.delete()
            }
        }
    }

    private fun newTempLogZipFile(): File {
        val dir = appCtx.externalCache
        val base = logZipName()
        val dot = base.lastIndexOf('.')
        val stem = base.substring(0, dot)
        val ext = base.substring(dot + 1)
        var candidate = File(dir, base)
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem-$i.$ext")
            i++
        }
        return candidate
    }

    private fun resolveConflictName(doc: FileDoc, baseName: String): String {
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val ext = if (dot > 0) baseName.substring(dot + 1) else ""
        if (doc.find(baseName, 5) == null) return baseName
        var i = 1
        while (true) {
            val candidate = if (ext.isEmpty()) "$stem-$i" else "$stem-$i.$ext"
            if (doc.find(candidate, 5) == null) return candidate
            i++
        }
    }

    private fun copyHeapDump(doc: FileDoc): Boolean {
        val heapFile = FileDoc.fromFile(File(appCtx.externalCache, "heapDump")).list()
            ?.firstOrNull() ?: return false
        doc.find("heapDump")?.delete()
        val heapDumpDoc = doc.createFolderIfNotExist("heapDump")
        heapFile.openInputStream().getOrNull()?.use { input ->
            heapDumpDoc.createFileIfNotExist(heapFile.name).openOutputStream().getOrNull()
                ?.use {
                    input.copyTo(it)
                }
        }
        return true
    }

    private fun dumpLogcat(file: File) {
        try {
            val process = Runtime.getRuntime().exec("logcat -d")
            file.outputStream().use {
                process.inputStream.copyTo(it)
            }
        } catch (e: Exception) {
            AppLog.put("保存Logcat失败\n$e", e)
        }
    }

    companion object {
        private val logZipMutex = Mutex()
        private val tempLogZipRegex = Regex("""^logs-\d{8}-\d{6}(-\d+)?\.zip$""")
        private const val EXPIRE_LOG_ZIP_MS = 2L * 60 * 60 * 1000
    }

}
