package io.legado.app.ui.main.bookshelf

import android.content.Context
import android.os.Parcelable
import com.google.gson.JsonObject
import com.google.gson.stream.JsonWriter
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isImportPending
import io.legado.app.exception.NoStackTraceException
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import kotlinx.parcelize.Parcelize
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/**
 * 书单 JSON 中的一条书籍记录，导入前仅展示书名、作者和简介。
 */
@Parcelize
data class BookListItem(
    val name: String,
    val author: String = "",
    val intro: String? = null,
) : Parcelable {
    val displayName: String
        get() = if (author.isBlank()) name else "$name · $author"
}

internal fun parseBookList(json: String): List<BookListItem> {
    val text = json.trim()
    require(text.startsWith("[")) { "格式不对" }
    val items = GSON.fromJsonArray<JsonObject>(text).getOrThrow().map { book ->
        val name = book.get("name")
        val author = book.get("author")
        val intro = book.get("intro")
        require(name != null && name.isJsonPrimitive && name.asJsonPrimitive.isString)
        require(author == null || author.isJsonNull ||
            author.isJsonPrimitive && author.asJsonPrimitive.isString)
        val introText = when {
            intro == null || intro.isJsonNull -> null
            intro.isJsonPrimitive && intro.asJsonPrimitive.isString -> intro.asString
            else -> null
        }
        BookListItem(
            name = name.asString.also { require(it.isNotBlank()) },
            author = author?.takeUnless { it.isJsonNull }?.asString.orEmpty(),
            intro = introText,
        )
    }
    if (items.isEmpty()) throw NoStackTraceException("书单中没有可导入的书籍")
    return items.distinctBy { it.name to it.author }
}

/** 书单导出 JSON，首页导出全部与书架管理导出所选共用。 */
internal fun writeBookListJson(context: Context, books: List<Book>): File {
    // 书单导入产生的占位书（导入中/导入失败）不算真实书籍，导出时跳过
    val exportBooks = books.filterNot { it.isImportPending }
    require(exportBooks.isNotEmpty()) { "书籍不能为空" }
    val path = "${context.filesDir}/books.json"
    FileUtils.delete(path)
    val file = FileUtils.createFileWithReplace(path)
    FileOutputStream(file).use { out ->
        val writer = JsonWriter(OutputStreamWriter(out, "UTF-8"))
        writer.setIndent("  ")
        writer.beginArray()
        exportBooks.forEach { book ->
            val bookMap = hashMapOf<String, String?>()
            bookMap["name"] = book.name
            bookMap["author"] = book.author
            bookMap["intro"] = book.getDisplayIntro()
            GSON.toJson(bookMap, bookMap::class.java, writer)
        }
        writer.endArray()
        writer.close()
    }
    return file
}
