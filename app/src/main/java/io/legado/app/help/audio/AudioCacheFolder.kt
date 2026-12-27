package io.legado.app.help.audio

import io.legado.app.model.AudioCacheKey
import io.legado.app.utils.FileDoc
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.list
import io.legado.app.utils.normalizeFileName
import java.util.Locale

private const val META_FOLDER = "LegadoMeta"
private const val COMPLETE_SUFFIX = ".complete"
private val legacyFolder = Regex("book_[0-9a-f]{16}", RegexOption.IGNORE_CASE)
private val indexedAudio = Regex("([0-9a-f]{16})_([0-9]+)_(.+)")
private val indexedName = Regex("([0-9a-f]{16})_(.+)")

/** Keep room for the key, extension, disambiguating suffix and .complete on byte-limited volumes. */
internal fun cacheTitle(title: String, fallback: String): String =
    title.normalizeFileName().filterNot(Char::isISOControl)
        .replace('\u2028', ' ').replace('\u2029', ' ')
        .trim { it.isWhitespace() || it == '.' }
        .take(64).trimEnd { it.isHighSurrogate() || it.isWhitespace() || it == '.' }
        .ifBlank { fallback }

private fun availableName(base: String, extension: String, taken: Collection<String>): String {
    val names = taken.mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) }
    var name = base + extension
    var index = 2
    while (name.lowercase(Locale.ROOT) in names || legacyFolder.matches(name)) {
        name = "$base (${index++})$extension"
    }
    return name
}

internal data class AudioCacheEntry(
    val key: AudioCacheKey,
    val audio: FileDoc?,
    val marker: FileDoc,
) {
    val complete get() = audio != null && audio.size > 0L && marker.size > 0L
}

/**
 * New files live in <book>/<chapter>.mp3. LegadoMeta/<book-id>_<book> contains
 * <chapter-id>_<size>_<chapter>.mp3.complete. List both directories once to join by name,
 * never construct paths from the contents of an externally editable marker.
 */
internal class AudioCacheFolder(
    val media: FileDoc,
    val markers: FileDoc,
) {
    private val legacy get() = media == markers

    fun entries(): List<AudioCacheEntry> {
        val files = media.list() ?: return emptyList()
        val audio = files.filterNot { it.isDir }.groupBy { it.name }
        val metadata = if (legacy) files else markers.list().orEmpty()
        return metadata.mapNotNull { marker ->
            if (marker.isDir || !marker.name.endsWith(COMPLETE_SUFFIX)) return@mapNotNull null
            val name = marker.name.removeSuffix(COMPLETE_SUFFIX)
            if (legacy) {
                val key = AudioCachePolicy.parseFileName(name)?.key ?: return@mapNotNull null
                AudioCacheEntry(key, audio[name]?.singleOrNull(), marker)
            } else {
                val match = indexedAudio.matchEntire(name) ?: return@mapNotNull null
                val fileName = match.groupValues[3]
                if (!AudioCachePolicy.isAudioFile(fileName)) return@mapNotNull null
                // A different size means the file was replaced or truncated.
                val size = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                val file = audio[fileName]?.singleOrNull()?.takeIf { it.size == size }
                AudioCacheEntry(AudioCacheKey(match.groupValues[1]), file, marker)
            }
        }
    }

    fun availableAudioName(title: String, index: Int, extension: String): String {
        check(!legacy)
        val taken = checkNotNull(media.list()).map { it.name }
        // A user may have moved an audio file out of the directory, leaving its marker.
        val reserved = checkNotNull(markers.list()).mapNotNull {
            indexedAudio.matchEntire(it.name.removeSuffix(COMPLETE_SUFFIX))?.groupValues?.get(3)
        }
        return availableName(cacheTitle(title, "第${index + 1}章"), ".$extension", taken + reserved)
    }

    fun markerName(key: AudioCacheKey, file: FileDoc) =
        "${key.value}_${file.size}_${file.name}$COMPLETE_SUFFIX"

    companion object {
        /** Include old book_<id> folders for playback and deletion, never rename existing files. */
        fun find(root: FileDoc, bookUrl: String): List<AudioCacheFolder> {
            val id = MD5Utils.md5Encode16(bookUrl)
            val folders = root.list { it.isDir }.orEmpty()
            val meta = folders.singleOrNull { it.name == META_FOLDER }
            val indices = meta?.list { it.isDir && indexedName.matches(it.name) }.orEmpty()
            val old = folders.singleOrNull { it.name == "book_$id" }
            return buildList {
                // Ignore orphan indices when the user has moved a book out of the cache.
                for (index in indices) {
                    if (!index.name.startsWith("${id}_")) continue
                    val name = index.name.removePrefix("${id}_")
                    if (name.isBlank() || legacyFolder.matches(name) || name == META_FOLDER) continue
                    if (indices.count { it.name.substringAfter('_') == name } != 1) continue
                    folders.singleOrNull { it.name == name }?.let { add(AudioCacheFolder(it, index)) }
                }
                if (old != null) add(AudioCacheFolder(old, old))
            }
        }

        fun writable(root: FileDoc, bookUrl: String, title: String): AudioCacheFolder {
            find(root, bookUrl).firstOrNull { !it.legacy }?.let { return it }
            val id = MD5Utils.md5Encode16(bookUrl)
            val meta = root.createFolderIfNotExist(META_FOLDER)
            val reserved = checkNotNull(meta.list()).mapNotNull {
                indexedName.matchEntire(it.name)?.groupValues?.get(2)
            }
            val taken = checkNotNull(root.list()).map { it.name }
            val name = availableName(cacheTitle(title, "未命名书籍"), "", taken + reserved)
            val media = root.createFolderIfNotExist(name)
            check(media.isDir && media.name == name) { "无法创建音频缓存目录" }
            val markers = meta.createFolderIfNotExist("${id}_$name")
            check(markers.isDir && markers.name == "${id}_$name") { "无法创建音频缓存索引" }
            return AudioCacheFolder(media, markers)
        }
    }
}
