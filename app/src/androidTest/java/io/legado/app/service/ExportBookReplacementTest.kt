package io.legado.app.service

import android.app.Activity
import android.app.ActivityManager
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.permission.PermissionActivity
import io.legado.app.lib.permission.Permissions
import io.legado.app.lib.permission.RequestPlugins
import io.legado.app.ui.book.cache.CacheActivity
import io.legado.app.utils.defaultSharedPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import splitties.systemservices.notificationManager
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class ExportBookReplacementTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val id = UUID.randomUUID().toString()
    private val origin = "https://export-$id.invalid"
    private val book = Book(
        bookUrl = "$origin/book",
        name = "Export-$id",
        origin = origin,
        totalChapterNum = 1
    ).apply { setUseReplaceRule(true) }
    private val root = File(context.cacheDir, "export-$id")
    private val target = "$origin/word.png"
    private val kept = "$origin/illustration.png"

    @Test
    fun replaceOriginalImageBeforeWritingTxtAndBothEpubFormats() {
        val chapter = BookChapter(bookUrl = book.bookUrl, url = "$origin/1", title = "第一章")
        val tag = """<img src="$target">"""
        val body = """正文开始${tag}中间<img src="$kept">正文结束 链接：$kept"""
        val rule = ReplaceRule(
            id = 0,
            name = "Export-$id",
            scope = book.name,
            isRegex = false,
            pattern = tag,
            replacement = "替换成功"
        )
        val prefs = context.defaultSharedPreferences
        val saved = listOf(
            PreferKey.manualReplaceRule,
            PreferKey.exportUseReplace,
            PreferKey.exportPictureFile,
            PreferKey.exportToWebDav
        ).associateWith { prefs.all[it] }
        // 首个服务可能连续提示通知与后台权限。按取消流程完成这两项，避免遗留请求遮挡后续页面。
        val permissionsMonitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className != PermissionActivity::class.java.name) return null
                val permissions = intent.getStringArrayExtra(PermissionActivity.KEY_INPUT_PERMISSIONS)
                    ?: return null
                when (permissions.singleOrNull()) {
                    Permissions.POST_NOTIFICATIONS, Permissions.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ->
                        checkNotNull(RequestPlugins.sRequestCallback)
                            .onRequestPermissionsResult(permissions, IntArray(0))
                    else -> return null
                }
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(permissionsMonitor)
        try {
            AppConfig.manualReplaceRule = false
            AppConfig.exportToWebDav = false
            AppConfig.exportPictureFile = true
            rule.id = appDb.replaceRuleDao.insert(rule).single()
            appDb.bookDao.insert(book)
            appDb.bookChapterDao.insert(chapter)
            BookHelp.saveText(book, chapter, body)
            BookHelp.writeImage(book, target, context.assets.open("epub/logo.png").use { it.readBytes() })
            val illustration = context.resources.openRawResource(R.drawable.image_legado).use { it.readBytes() }
            BookHelp.writeImage(book, kept, illustration)

            ActivityScenario.launch(CacheActivity::class.java).use {
                for (enabled in listOf(true, false)) {
                    AppConfig.exportUseReplace = enabled
                    val txt = export("txt")
                    val text = txt.readText(charset(AppConfig.exportCharset))
                    val expected = if (enabled) "正文开始替换成功中间正文结束" else "正文开始中间正文结束"
                    assertTrue(text, text.contains(expected))
                    assertFalse(text, text.contains("<img"))
                    val attachments = txt.parentFile!!.walkTopDown().filter { it.extension == "jpg" }.toList()
                    for (url in listOf(target, kept)) {
                        val bytes = BookHelp.getImage(book, url).readBytes()
                        assertTrue(url, attachments.any { file -> file.readBytes().contentEquals(bytes) })
                    }
                    checkEpub(export("epub"), enabled)
                    checkEpub(export("epub", scope = "1"), enabled)
                }
            }
        } finally {
            context.stopService(Intent(context, ExportBookService::class.java))
            instrumentation.waitForIdleSync()
            instrumentation.removeMonitor(permissionsMonitor)
            notificationManager.cancel(NotificationId.ExportBook)
            prefs.edit().apply {
                saved.forEach { (key, value) -> if (value is Boolean) putBoolean(key, value) else remove(key) }
            }.commit()
            if (rule.id != 0L) appDb.replaceRuleDao.delete(rule)
            appDb.bookDao.delete(book)
            BookHelp.clearCache(book)
            root.deleteRecursively()
        }
    }

    @Suppress("DEPRECATION")
    private fun export(type: String, scope: String? = null): File {
        val dir = File(root, "${AppConfig.exportUseReplace}-$type-$scope").apply { mkdirs() }
        val service = ExportBookService::class.java
        context.startService(Intent(context, service).apply {
            action = IntentAction.start
            putExtra("bookUrl", book.bookUrl)
            putExtra("exportPath", dir.absolutePath)
            putExtra("exportType", type)
            if (scope != null) putExtra("epubScope", scope).putExtra("epubSize", 1)
        })
        // 文件会在写入前创建，等服务退出后再检查完整内容。
        val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val file = dir.listFiles()?.singleOrNull { it.extension == type }
            val running = manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == service.name }
            if (file != null && !running) {
                val report = File(context.getExternalFilesDir("ui-regression"), "export-${dir.name}.$type")
                file.copyTo(report, overwrite = true)
                return file
            }
            SystemClock.sleep(50)
        }
        error("Export timed out for $dir")
    }

    private fun checkEpub(file: File, enabled: Boolean) = ZipFile(file).use { zip ->
        fun bytes(path: String) = zip.getInputStream(checkNotNull(zip.getEntry("OEBPS/$path")) { path })
            .use { it.readBytes() }
        val html = bytes("Text/chapter_0.html").decodeToString()
        assertTrue(html, html.contains("正文开始") && html.contains("中间") && html.contains("正文结束 链接：$kept"))
        assertEquals(html, enabled, html.contains("替换成功"))
        for (url in listOf(target, kept)) {
            val image = BookHelp.getImage(book, url)
            val path = "Images/${image.name}"
            val present = !enabled || url == kept
            assertFalse(html, html.contains("src=\"$url\""))
            assertEquals(html, present, html.contains("src=\"../$path\""))
            assertEquals(path, present, zip.getEntry("OEBPS/$path") != null)
            if (present) assertArrayEquals(image.readBytes(), bytes(path))
        }
    }
}
