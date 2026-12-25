package io.legado.app.help.storage

import android.content.Context
import android.content.SharedPreferences
import android.util.Xml
import io.legado.app.R
import org.xmlpull.v1.XmlPullParser
import io.legado.app.utils.getSharedPreferences
import java.io.File
import java.util.UUID

internal fun writePreferenceSnapshot(
    context: Context,
    path: String,
    fileName: String,
    populate: SharedPreferences.Editor.() -> Unit,
) {
    val directory = File(path).apply {
        check(mkdirs() || isDirectory) { "无法创建配置备份目录" }
    }
    val temporaryName = "${fileName}_${UUID.randomUUID()}"
    val temporaryFile = File(directory, "${temporaryName}.xml")
    var preferences: SharedPreferences? = null
    try {
        preferences = checkNotNull(context.getSharedPreferences(path, temporaryName)) {
            "无法创建配置备份"
        }
        val editor = preferences.edit().clear()
        editor.populate()
        check(editor.commit()) { "写入配置备份失败" }
        check(temporaryFile.isFile) { "配置备份文件不存在" }
        temporaryFile.copyTo(File(directory, "${fileName}.xml"), overwrite = true)
    } finally {
        clearTemporaryPreferences(preferences, temporaryFile)
    }
}

internal fun readPreferenceSnapshot(
    context: Context,
    path: String,
    fileName: String,
): Map<String, *>? {
    val directory = File(path)
    val source = File(directory, "${fileName}.xml").takeIf { it.isFile } ?: return null
    val hasPreferences = source.inputStream().use { input ->
        val parser = Xml.newPullParser()
        parser.setInput(input, null)
        require(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "map") {
            context.getString(R.string.wrong_format)
        }
        var hasChildren = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.depth == 2) hasChildren = true
        }
        hasChildren
    }
    val temporaryName = "${fileName}_${UUID.randomUUID()}"
    val temporaryFile = File(directory, "${temporaryName}.xml")
    var preferences: SharedPreferences? = null
    try {
        source.copyTo(temporaryFile, overwrite = true)
        preferences = checkNotNull(context.getSharedPreferences(path, temporaryName)) {
            "无法读取配置备份"
        }
        val snapshot = HashMap(preferences.all)
        require(!hasPreferences || snapshot.isNotEmpty()) { context.getString(R.string.wrong_format) }
        return snapshot
    } finally {
        clearTemporaryPreferences(preferences, temporaryFile)
    }
}

private fun clearTemporaryPreferences(
    preferences: SharedPreferences?,
    file: File,
) {
    runCatching { preferences?.edit()?.clear()?.commit() }
    file.delete()
    File("${file.absolutePath}.bak").delete()
}
