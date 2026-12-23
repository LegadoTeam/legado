package io.legado.app.help.storage

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import io.legado.app.ui.font.fontFileNameRegex
import io.legado.app.ui.font.installFontFile
import io.legado.app.ui.font.isValidFont
import io.legado.app.utils.GSON
import io.legado.app.utils.GSONStrict
import io.legado.app.utils.fromJsonArray
import java.io.File

internal const val readingFontManifest = "readingFonts.json"

private fun fontDirectory(root: File): File {
    val directory = File(root.canonicalFile, "font")
    require(directory.canonicalFile == directory) { "Invalid font directory" }
    return directory
}

private fun fontFiles(root: File): List<File> =
    fontDirectory(root).listFiles().orEmpty().filter { file ->
        val name = file.name
        name.matches(fontFileNameRegex) && name == name.trim() && !name.startsWith('.') &&
            name.none { it == '\\' || it == ':' || it.isISOControl() } &&
            file.isFile && file.canonicalFile == file
    }

internal fun requiredReadingFontBytes(backupRoot: File): Long =
    if (File(backupRoot, readingFontManifest).isFile) fontFiles(backupRoot).sumOf { it.length() } else 0L

internal fun prepareReadingFonts(externalFilesRoot: File, backupRoot: File): File? {
    val staged = fontDirectory(backupRoot)
    check(!staged.exists()) { "Font staging directory already exists" }
    val fonts = fontFiles(externalFilesRoot).filter(::isValidFont).sortedBy { it.name }
    if (fonts.isNotEmpty()) check(staged.mkdirs() || staged.isDirectory) {
        "Unable to create font staging directory"
    }
    fonts.forEach { it.copyTo(File(staged, it.name)) }
    val originals = fonts.map { File(externalFilesRoot, "font/${it.name}").absolutePath }
    File(backupRoot, readingFontManifest).writeText(GSON.toJson(originals))
    return staged.takeIf { fonts.isNotEmpty() }
}

internal fun restoreReadingFonts(backupRoot: File, externalFilesRoot: File): Map<String, String> {
    val manifest = File(backupRoot, readingFontManifest)
    if (!manifest.isFile) return emptyMap()
    // Archived paths are lookup keys only. Read files exclusively from the extracted font directory.
    val originals = GSONStrict.fromJsonArray<String>(manifest.readText()).getOrThrow()
        .map { File(it) }
        .filter { it.isAbsolute && it.parentFile?.name == "font" }
        .associate { it.name to it.path }
    val target = fontDirectory(externalFilesRoot)
    return buildMap {
        for (file in fontFiles(backupRoot)) {
            val original = originals[file.name] ?: continue
            val installed = file.inputStream().use { installFontFile(it, file.name, target, ::isValidFont) }
            if (original != installed.absolutePath) put(original, installed.absolutePath)
        }
    }
}

internal fun remapReadingFonts(json: String, paths: Map<String, String>): String {
    if (paths.isEmpty()) return json
    val root = runCatching { JsonParser.parseString(json) }.getOrNull() ?: return json
    val styles: Iterable<JsonElement> = if (root.isJsonArray) root.asJsonArray else listOf(root)
    var changed = false
    for (style in styles) {
        if (!style.isJsonObject) continue
        for (key in listOf("textFont", "titleFont", "fontPath")) {
            val path = style.asJsonObject.get(key) ?: continue
            if (!path.isJsonPrimitive || !path.asJsonPrimitive.isString) continue
            val replacement = paths[path.asString] ?: continue
            style.asJsonObject.addProperty(key, replacement)
            changed = true
        }
    }
    return if (changed) root.toString() else json
}
