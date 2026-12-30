package io.legado.app.help.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.constant.AppLog
import io.legado.app.utils.MD5Utils
import splitties.init.appCtx
import java.io.File

/**
 * AI 在校对单章时提取出的增量前文信息。
 */
data class BookContextDelta(
    val characters: List<String> = emptyList(),
    val relationships: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val items: List<String> = emptyList(),
    val plotSummary: String = "",
) {
    fun isEmpty(): Boolean =
        characters.isEmpty() &&
            relationships.isEmpty() &&
            locations.isEmpty() &&
            items.isEmpty() &&
            plotSummary.isBlank()
}

/**
 * 按书籍维度持久化的前文设定档案：记录人物、人物关系、地址/地点、物品/专有名词、前文概要及已校对章节索引。
 * 每次 AI 校对后可自动合并更新，也支持用户在界面中手动查看与编辑。
 */
data class BookProofreadContext(
    val bookUrl: String = "",
    val bookName: String = "",
    val characters: List<String> = emptyList(),
    val relationships: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val items: List<String> = emptyList(),
    val plotSummary: String = "",
    val proofreadChapterIndices: List<Int> = emptyList(),
    val lastUpdatedChapterIndex: Int = -1,
    val updatedAt: Long = 0L,
) {
    val totalEntityCount: Int
        get() = characters.size + relationships.size + locations.size + items.size

    fun isEmpty(): Boolean = totalEntityCount == 0 && plotSummary.isBlank()

    fun isChapterProofread(chapterIndex: Int): Boolean {
        return chapterIndex in proofreadChapterIndices
    }

    fun markChapterProofread(
        chapterIndex: Int,
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        if (chapterIndex < 0 || chapterIndex in proofreadChapterIndices) return this
        val updated = (proofreadChapterIndices + chapterIndex)
            .distinct()
            .sorted()
            .takeLast(MAX_PROOFREAD_CHAPTER_RECORDS)
        return copy(
            proofreadChapterIndices = updated,
            updatedAt = now,
        )
    }

    fun unmarkChapterProofread(
        chapterIndex: Int,
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        if (chapterIndex !in proofreadChapterIndices) return this
        return copy(
            proofreadChapterIndices = proofreadChapterIndices.filterNot { it == chapterIndex },
            updatedAt = now,
        )
    }

    fun merge(
        delta: BookContextDelta,
        chapterIndex: Int,
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        if (delta.isEmpty()) return this
        return copy(
            characters = mergeDistinctItems(characters, delta.characters, MAX_CHARACTERS),
            relationships = mergeDistinctItems(relationships, delta.relationships, MAX_RELATIONSHIPS),
            locations = mergeDistinctItems(locations, delta.locations, MAX_LOCATIONS),
            items = mergeDistinctItems(items, delta.items, MAX_ITEMS),
            plotSummary = mergePlotSummary(plotSummary, delta.plotSummary),
            lastUpdatedChapterIndex = maxOf(lastUpdatedChapterIndex, chapterIndex),
            updatedAt = now,
        )
    }

    /**
     * 完整展示本书已累计的全部前文档案（用于弹窗查看）。
     */
    fun toPromptText(): String = formatContextText(
        chars = characters,
        rels = relationships,
        locs = locations,
        its = items,
        summary = plotSummary,
    )

    /**
     * 面向 AI 提示词的智能筛选版本：优先保留本章正文提及到的老设定，
     * 再补足最近活跃的条目，兼顾长篇不丢早期核心设定与控制 token 体积。
     */
    fun toPromptTextForChapter(chapterContent: String): String {
        if (isEmpty()) return ""
        val lowerChapter = chapterContent.lowercase()
        return formatContextText(
            chars = selectForPrompt(characters, lowerChapter, PROMPT_MAX_CHARACTERS),
            rels = selectForPrompt(relationships, lowerChapter, PROMPT_MAX_RELATIONSHIPS),
            locs = selectForPrompt(locations, lowerChapter, PROMPT_MAX_LOCATIONS),
            its = selectForPrompt(items, lowerChapter, PROMPT_MAX_ITEMS),
            summary = plotSummary.takeLast(PROMPT_MAX_PLOT_SUMMARY_CHARS),
        )
    }

    private fun formatContextText(
        chars: List<String>,
        rels: List<String>,
        locs: List<String>,
        its: List<String>,
        summary: String,
    ): String {
        if (chars.isEmpty() && rels.isEmpty() && locs.isEmpty() && its.isEmpty() && summary.isBlank()) {
            return ""
        }
        val sb = StringBuilder()
        if (chars.isNotEmpty()) {
            sb.appendLine("【人物】")
            chars.forEach { sb.appendLine("- $it") }
        }
        if (rels.isNotEmpty()) {
            sb.appendLine("【人物关系】")
            rels.forEach { sb.appendLine("- $it") }
        }
        if (locs.isNotEmpty()) {
            sb.appendLine("【地址/地点】")
            locs.forEach { sb.appendLine("- $it") }
        }
        if (its.isNotEmpty()) {
            sb.appendLine("【物品/专有名词】")
            its.forEach { sb.appendLine("- $it") }
        }
        if (summary.isNotBlank()) {
            sb.appendLine("【前文剧情概要】")
            sb.appendLine(summary.trim())
        }
        return sb.toString().trim()
    }

    /**
     * 显式序列化为 JSON，避免 R8 混淆或泛型擦除导致 Gson 反射失败/数字类型错乱。
     */
    fun toJsonString(): String = JsonObject().apply {
        addProperty("bookUrl", bookUrl)
        addProperty("bookName", bookName)
        add("characters", stringArray(characters))
        add("relationships", stringArray(relationships))
        add("locations", stringArray(locations))
        add("items", stringArray(items))
        addProperty("plotSummary", plotSummary)
        add("proofreadChapterIndices", JsonArray().apply {
            proofreadChapterIndices.forEach { add(it) }
        })
        addProperty("lastUpdatedChapterIndex", lastUpdatedChapterIndex)
        addProperty("updatedAt", updatedAt)
    }.toString()

    companion object {
        private const val MAX_CHARACTERS = 120
        private const val MAX_RELATIONSHIPS = 80
        private const val MAX_LOCATIONS = 80
        private const val MAX_ITEMS = 80
        private const val MAX_PLOT_SUMMARY_CHARS = 1500
        private const val MAX_PROOFREAD_CHAPTER_RECORDS = 1000

        private const val PROMPT_MAX_CHARACTERS = 45
        private const val PROMPT_MAX_RELATIONSHIPS = 30
        private const val PROMPT_MAX_LOCATIONS = 30
        private const val PROMPT_MAX_ITEMS = 30
        private const val PROMPT_MAX_PLOT_SUMMARY_CHARS = 900

        /**
         * 显式从 JSON 反序列化，避免 R8 下 Gson 将 `List<Int>` 还原为 `List<Double>` 引发强转异常。
         */
        fun fromJsonString(
            json: String,
            fallbackBookUrl: String = "",
            fallbackBookName: String = "",
        ): BookProofreadContext {
            val obj = JsonParser.parseString(json).asJsonObject
            return BookProofreadContext(
                bookUrl = readString(obj, "bookUrl").ifBlank { fallbackBookUrl },
                bookName = readString(obj, "bookName").ifBlank { fallbackBookName },
                characters = readStringList(obj, "characters"),
                relationships = readStringList(obj, "relationships"),
                locations = readStringList(obj, "locations"),
                items = readStringList(obj, "items"),
                plotSummary = readString(obj, "plotSummary"),
                proofreadChapterIndices = readIntList(obj, "proofreadChapterIndices"),
                lastUpdatedChapterIndex = readInt(obj, "lastUpdatedChapterIndex", -1),
                updatedAt = readLong(obj, "updatedAt", 0L),
            )
        }

        private fun stringArray(items: List<String>): JsonArray = JsonArray().apply {
            items.forEach { add(it) }
        }

        private fun readString(obj: JsonObject, key: String): String {
            val elem = obj.get(key) ?: return ""
            return if (elem.isJsonPrimitive) elem.asString else ""
        }

        private fun readInt(obj: JsonObject, key: String, default: Int): Int {
            val elem = obj.get(key) ?: return default
            return runCatching { elem.asInt }.getOrDefault(default)
        }

        private fun readLong(obj: JsonObject, key: String, default: Long): Long {
            val elem = obj.get(key) ?: return default
            return runCatching { elem.asLong }.getOrDefault(default)
        }

        private fun readStringList(obj: JsonObject, key: String): List<String> {
            val elem = obj.get(key) ?: return emptyList()
            if (!elem.isJsonArray) return emptyList()
            return elem.asJsonArray.mapNotNull { item ->
                if (item.isJsonPrimitive) item.asString else null
            }
        }

        private fun readIntList(obj: JsonObject, key: String): List<Int> {
            val elem = obj.get(key) ?: return emptyList()
            if (!elem.isJsonArray) return emptyList()
            return elem.asJsonArray.mapNotNull { item ->
                if (item.isJsonPrimitive) {
                    runCatching { item.asNumber.toInt() }.getOrNull()
                } else {
                    null
                }
            }.distinct().sorted().takeLast(MAX_PROOFREAD_CHAPTER_RECORDS)
        }

        /**
         * 按实体主键去重并采用 LRU 留存策略：
         * 再次提及的已有条目会刷新到队尾，避免早期核心人物/地点因后续新增配角而被顶掉。
         */
        internal fun mergeDistinctItems(
            existing: List<String>,
            incoming: List<String>,
            maxCount: Int,
        ): List<String> {
            val ordered = LinkedHashMap<String, String>(existing.size + incoming.size)
            fun putItem(raw: String, refreshOrder: Boolean) {
                val cleaned = raw.trim().removePrefix("-").removePrefix("•").trim()
                if (cleaned.isEmpty()) return
                val key = entityKey(cleaned)
                val prev = ordered[key]
                val chosen = if (prev != null && prev.length >= cleaned.length) prev else cleaned
                if (prev != null && refreshOrder) {
                    ordered.remove(key).let { }
                }
                ordered[key] = chosen
            }
            existing.forEach { putItem(it, refreshOrder = false) }
            incoming.forEach { putItem(it, refreshOrder = true) }
            val result = ordered.values.toList()
            return if (result.size > maxCount) {
                result.takeLast(maxCount)
            } else {
                result
            }
        }

        private fun selectForPrompt(
            items: List<String>,
            lowerChapter: String,
            limit: Int,
        ): List<String> {
            if (items.size <= limit) return items
            val matched = ArrayList<String>()
            val others = ArrayList<String>()
            for (item in items) {
                val key = entityKey(item)
                if (key.length >= 2 && lowerChapter.contains(key)) {
                    matched.add(item)
                } else {
                    others.add(item)
                }
            }
            if (matched.size >= limit) return matched.takeLast(limit)
            val remaining = limit - matched.size
            return others.takeLast(remaining) + matched
        }

        private fun entityKey(entry: String): String {
            // 取冒号/括号前的核心名称作为去重主键，避免同一人物因补充描述而重复堆叠
            val splitIndex = entry.indexOfAny(charArrayOf('：', ':', '（', '(', '—', '-'))
            val head = if (splitIndex > 0) entry.substring(0, splitIndex) else entry
            return head.trim().lowercase()
        }

        private fun mergePlotSummary(existing: String, incoming: String): String {
            val cleanIncoming = incoming.trim()
            if (cleanIncoming.isEmpty()) return existing.trim()
            val cleanExisting = existing.trim()
            if (cleanExisting.isEmpty() || cleanIncoming.contains(cleanExisting)) {
                return cleanIncoming.takeLast(MAX_PLOT_SUMMARY_CHARS)
            }
            if (cleanExisting.contains(cleanIncoming)) {
                return cleanExisting.takeLast(MAX_PLOT_SUMMARY_CHARS)
            }
            val combined = "$cleanExisting\n$cleanIncoming"
            return if (combined.length <= MAX_PLOT_SUMMARY_CHARS) {
                combined
            } else {
                combined.takeLast(MAX_PLOT_SUMMARY_CHARS)
            }
        }
    }
}

/**
 * 基于应用私有目录 JSON 文件的书籍前文档案存储，无需改动 Room 数据库版本。
 */
object BookContextMemoryStore {
    private val dir: File
        get() = File(appCtx.filesDir, "ai_proofread_context").apply {
            if (!exists()) mkdirs()
        }

    private fun fileFor(bookUrl: String): File {
        val key = MD5Utils.md5Encode(bookUrl)
        return File(dir, "$key.json")
    }

    @Synchronized
    fun load(bookUrl: String, bookName: String = ""): BookProofreadContext {
        val file = fileFor(bookUrl)
        if (!file.exists()) {
            return BookProofreadContext(bookUrl = bookUrl, bookName = bookName)
        }
        return runCatching {
            BookProofreadContext.fromJsonString(
                json = file.readText(),
                fallbackBookUrl = bookUrl,
                fallbackBookName = bookName,
            )
        }.onFailure {
            AppLog.put("读取 AI 校对前文档案失败: ${it.localizedMessage}", it)
        }.getOrDefault(BookProofreadContext(bookUrl = bookUrl, bookName = bookName))
    }

    @Synchronized
    fun isChapterProofread(bookUrl: String, chapterIndex: Int): Boolean {
        if (bookUrl.isBlank() || chapterIndex < 0) return false
        return load(bookUrl).isChapterProofread(chapterIndex)
    }

    @Synchronized
    fun save(context: BookProofreadContext) {
        if (context.bookUrl.isBlank()) return
        try {
            val file = fileFor(context.bookUrl)
            file.writeText(context.toJsonString())
        } catch (e: Throwable) {
            AppLog.put("保存 AI 校对前文档案失败: ${e.localizedMessage}", e)
        }
    }

    /**
     * 原子化合并最新磁盘档案并记录已校对章节索引，避免多章并发/连续校对时旧快照覆盖新记录。
     */
    @Synchronized
    fun saveProofreadResult(
        bookUrl: String,
        bookName: String,
        delta: BookContextDelta?,
        chapterIndex: Int,
        saveEntities: Boolean,
    ): BookProofreadContext {
        val latest = load(bookUrl, bookName)
        val withEntities = if (saveEntities && delta != null && !delta.isEmpty()) {
            latest.merge(delta, chapterIndex)
        } else {
            latest
        }
        val finalContext = withEntities.markChapterProofread(chapterIndex)
        save(finalContext)
        return finalContext
    }

    @Synchronized
    fun markChapterProofread(bookUrl: String, chapterIndex: Int, bookName: String = "") {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        val current = load(bookUrl, bookName)
        val updated = current.markChapterProofread(chapterIndex)
        if (updated !== current) {
            save(updated)
        }
    }

    @Synchronized
    fun unmarkChapterProofread(bookUrl: String, chapterIndex: Int) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        val current = load(bookUrl)
        val updated = current.unmarkChapterProofread(chapterIndex)
        if (updated !== current) {
            save(updated)
        }
    }

    @Synchronized
    fun clear(bookUrl: String) {
        try {
            val file = fileFor(bookUrl)
            if (file.exists()) file.delete().let { }
        } catch (e: Throwable) {
            AppLog.put("清空 AI 校对前文档案失败: ${e.localizedMessage}", e)
        }
    }
}

/**
 * 章节原始正文备份存储：在首次写回 AI 校对结果前保留原始缓存正文，支持随时一键还原。
 */
object BookOriginalBackupStore {
    private val rootDir: File
        get() = File(appCtx.filesDir, "ai_proofread_backups").apply {
            if (!exists()) mkdirs().let { }
        }

    private fun fileFor(bookUrl: String, chapterIndex: Int): File {
        val bookDir = File(rootDir, MD5Utils.md5Encode(bookUrl)).apply {
            if (!exists()) mkdirs().let { }
        }
        return File(bookDir, "$chapterIndex.txt")
    }

    @Synchronized
    fun saveBackup(bookUrl: String, chapterIndex: Int, rawContent: String) {
        if (bookUrl.isBlank() || chapterIndex < 0 || rawContent.isEmpty()) return
        try {
            saveBackupToDir(rootDir, bookUrl, chapterIndex, rawContent)
        } catch (e: Throwable) {
            AppLog.put("备份 AI 校对章节原文失败: ${e.localizedMessage}", e)
        }
    }

    @Synchronized
    fun saveOriginalIfAbsent(bookUrl: String, chapterIndex: Int, rawContent: String) {
        if (bookUrl.isBlank() || chapterIndex < 0 || rawContent.isEmpty()) return
        try {
            val file = fileFor(bookUrl, chapterIndex)
            if (!file.exists()) {
                file.writeText(rawContent)
            }
        } catch (e: Throwable) {
            AppLog.put("备份 AI 校对章节原文失败: ${e.localizedMessage}", e)
        }
    }

    @Synchronized
    fun loadOriginal(bookUrl: String, chapterIndex: Int): String? {
        if (bookUrl.isBlank() || chapterIndex < 0) return null
        return try {
            loadBackupFromDir(rootDir, bookUrl, chapterIndex)
        } catch (e: Throwable) {
            AppLog.put("读取 AI 校对章节原文备份失败: ${e.localizedMessage}", e)
            null
        }
    }

    @Synchronized
    fun hasBackup(bookUrl: String, chapterIndex: Int): Boolean {
        if (bookUrl.isBlank() || chapterIndex < 0) return false
        return fileFor(bookUrl, chapterIndex).exists()
    }

    @Synchronized
    fun deleteBackup(bookUrl: String, chapterIndex: Int) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        try {
            deleteBackupFromDir(rootDir, bookUrl, chapterIndex)
        } catch (e: Throwable) {
            AppLog.put("删除 AI 校对章节原文备份失败: ${e.localizedMessage}", e)
        }
    }

    internal fun saveBackupToDir(baseDir: File, bookUrl: String, chapterIndex: Int, rawContent: String) {
        val bookDir = File(baseDir, MD5Utils.md5Encode(bookUrl)).apply {
            if (!exists()) mkdirs().let { }
        }
        File(bookDir, "$chapterIndex.txt").writeText(rawContent)
    }

    internal fun loadBackupFromDir(baseDir: File, bookUrl: String, chapterIndex: Int): String? {
        val file = File(File(baseDir, MD5Utils.md5Encode(bookUrl)), "$chapterIndex.txt")
        return if (file.exists()) file.readText() else null
    }

    internal fun deleteBackupFromDir(baseDir: File, bookUrl: String, chapterIndex: Int) {
        val file = File(File(baseDir, MD5Utils.md5Encode(bookUrl)), "$chapterIndex.txt")
        if (file.exists()) file.delete().let { }
    }
}
