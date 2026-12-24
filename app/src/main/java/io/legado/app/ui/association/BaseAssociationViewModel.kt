package io.legado.app.ui.association

import android.app.Application
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import com.google.gson.JsonElement
import io.legado.app.base.BaseViewModel
import io.legado.app.data.entities.HighlightRuleFile
import io.legado.app.utils.GSON
import io.legado.app.utils.inputStream
import java.io.File

abstract class BaseAssociationViewModel(application: Application) : BaseViewModel(application) {

    val successLive = MutableLiveData<Pair<String, String>>()
    val errorLive = MutableLiveData<String>()

    fun importJson(uri: Uri) {
        val map = readFirstJsonObject(uri)
        val type = map?.let(::jsonImportType)
        if (type == null) errorLive.postValue("格式不对")
        else successLive.postValue(type to uri.toString())
    }

    /** 同时支持 JSON 数组和单个 JSON 对象，兼容书单、高亮、字典、目录、替换和定时任务规则。 */
    protected fun readFirstJsonObject(uri: Uri): Map<String, *>? =
        uri.inputStream(context).getOrThrow().use { readFirstJsonObject(it) }
}

internal fun readFirstJsonObject(input: java.io.InputStream): Map<String, *>? {
    val element = runCatching {
        input.bufferedReader().use { GSON.fromJson(it, JsonElement::class.java) }
    }.getOrNull() ?: return null
    val obj = when {
        element.isJsonArray -> element.asJsonArray.firstOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject
        element.isJsonObject -> element.asJsonObject
        else -> null
    } ?: return null
    // jsonImportType 仅依赖键名与字符串型 type 字段
    return obj.entrySet().associate { entry ->
        entry.key to entry.value.takeIf { it.isJsonPrimitive }?.asString
    }
}

internal fun readFirstJsonObject(file: File): Map<String, *>? =
    file.inputStream().use { readFirstJsonObject(it) }

internal fun jsonImportType(map: Map<String, *>): String? =
        when {
            map["type"] == HighlightRuleFile.TYPE ->
                "highlightRule"

            map.containsKey("bookSourceUrl") ->
                "bookSource"

            map.containsKey("sourceUrl") ->
                "rssSource"

            map.containsKey("pattern") && map.containsKey("style") &&
                map.containsKey("uuid") && !map.containsKey("replacement") ->
                "highlightRule"

            map.containsKey("pattern") && (map.containsKey("style") || map.containsKey("uuid")) ->
                null

            map.containsKey("pattern") ->
                "replaceRule"

            map.containsKey("themeName") ->
                "theme"

            map.containsKey("showRule") ->
                "dictRule"

            map.containsKey("name") && map.containsKey("rule") ->
                "txtRule"

            map.containsKey("cron") && map.containsKey("script") ->
                "autoTask"

            map.containsKey("name") && map.containsKey("url") ->
                "httpTts"

            map.containsKey("name") && map.containsKey("author") ->
                "bookshelf"

            else -> null
        }
