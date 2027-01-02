package io.legado.app.help.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookChapter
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
 * 单章校对持久化记录：用于「本书已校对目录」展示（区分已应用/未应用）以及跨重启保留修改说明。
 */
data class ChapterProofreadRecord(
    val chapterUrl: String = "",
    val chapterIndex: Int = -1,
    val chapterTitle: String = "",
    val applied: Boolean = false,
    val changeSummary: String = "",
    val diffLine: String = "",
    val updatedAt: Long = 0L,
)

/**
 * 「本书已校对目录」列表条目（整合持久化记录与内存中最新运行态）。
 */
data class ProofreadCatalogEntry(
    val chapterIndex: Int,
    val chapterUrl: String,
    val chapterTitle: String,
    val applied: Boolean,
    val changeSummary: String = "",
    val diffLine: String = "",
    val updatedAt: Long = 0L,
    val inCurrentToc: Boolean = true,
)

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
    val restoredChapterIndices: List<Int> = emptyList(),
    val proofreadChapterUrls: List<String> = emptyList(),
    val restoredChapterUrls: List<String> = emptyList(),
    val usesUrlIdentity: Boolean = false,
    val chapterRecords: List<ChapterProofreadRecord> = emptyList(),
    val lastUpdatedChapterIndex: Int = -1,
    val updatedAt: Long = 0L,
) {
    val totalEntityCount: Int
        get() = characters.size + relationships.size + locations.size + items.size

    fun isEmpty(): Boolean = totalEntityCount == 0 && plotSummary.isBlank()

    fun isChapterProofread(chapterIndex: Int, chapterUrl: String? = null): Boolean {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        if (normalizedUrl != null) {
            if (normalizedUrl in proofreadChapterUrls) return true
            if (normalizedUrl in restoredChapterUrls) return false
            // 已启用按 chapterUrl 的稳定章节身份记录时，不再回退到易漂移的索引，避免目录前插或清空 URL 列表后误标新章节
            if (usesUrlIdentity || proofreadChapterUrls.isNotEmpty() || restoredChapterUrls.isNotEmpty()) return false
        }
        return chapterIndex in proofreadChapterIndices
    }

    fun isChapterRestored(chapterIndex: Int, chapterUrl: String? = null): Boolean {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        if (normalizedUrl != null) {
            if (normalizedUrl in restoredChapterUrls) return true
            if (normalizedUrl in proofreadChapterUrls) return false
            if (usesUrlIdentity || proofreadChapterUrls.isNotEmpty() || restoredChapterUrls.isNotEmpty()) return false
        }
        return chapterIndex in restoredChapterIndices
    }

    fun findChapterRecord(
        chapterIndex: Int,
        chapterUrl: String? = null,
    ): ChapterProofreadRecord? {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        if (normalizedUrl != null) {
            chapterRecords.lastOrNull { it.chapterUrl == normalizedUrl }?.let { return it }
            if (usesUrlIdentity ||
                proofreadChapterUrls.isNotEmpty() ||
                restoredChapterUrls.isNotEmpty() ||
                chapterRecords.any { it.chapterUrl.isNotBlank() }
            ) {
                return null
            }
        }
        return chapterRecords.lastOrNull { it.chapterIndex == chapterIndex }
    }

    fun upsertChapterRecord(
        chapterIndex: Int,
        chapterUrl: String? = null,
        chapterTitle: String = "",
        applied: Boolean,
        changeSummary: String = "",
        diffLine: String = "",
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        if (chapterIndex < 0 && normalizedUrl == null) return this
        val existing = if (normalizedUrl != null) {
            chapterRecords.lastOrNull { it.chapterUrl == normalizedUrl }
        } else {
            chapterRecords.lastOrNull { it.chapterUrl.isBlank() && it.chapterIndex == chapterIndex }
        }
        val mergedTitle = chapterTitle.trim().ifBlank { existing?.chapterTitle.orEmpty() }
        val mergedSummary = changeSummary.trim().ifBlank { existing?.changeSummary.orEmpty() }
            .take(MAX_CHAPTER_SUMMARY_CHARS)
        val mergedDiffLine = diffLine.trim().ifBlank { existing?.diffLine.orEmpty() }
            .take(MAX_CHAPTER_DIFF_LINE_CHARS)
        val updatedRecord = ChapterProofreadRecord(
            chapterUrl = normalizedUrl.orEmpty(),
            chapterIndex = if (chapterIndex >= 0) chapterIndex else (existing?.chapterIndex ?: -1),
            chapterTitle = mergedTitle,
            applied = applied,
            changeSummary = mergedSummary,
            diffLine = mergedDiffLine,
            updatedAt = now,
        )
        val filtered = if (normalizedUrl != null) {
            chapterRecords.filterNot { it.chapterUrl == normalizedUrl }
        } else {
            chapterRecords.filterNot { it.chapterUrl.isBlank() && it.chapterIndex == chapterIndex }
        }
        return copy(
            chapterRecords = (filtered + updatedRecord).takeLast(MAX_PROOFREAD_CHAPTER_RECORDS),
            usesUrlIdentity = usesUrlIdentity || normalizedUrl != null,
            updatedAt = now,
        )
    }

    fun markChapterProofread(
        chapterIndex: Int,
        chapterUrl: String? = null,
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        if (chapterIndex < 0 && normalizedUrl == null) return this
        val indexAlreadySet = chapterIndex < 0 ||
            (chapterIndex in proofreadChapterIndices && chapterIndex !in restoredChapterIndices)
        val urlAlreadySet = normalizedUrl == null ||
            (normalizedUrl in proofreadChapterUrls && normalizedUrl !in restoredChapterUrls)
        if (indexAlreadySet && urlAlreadySet) return this
        val updatedIndices = if (chapterIndex >= 0) {
            (proofreadChapterIndices + chapterIndex)
                .distinct()
                .sorted()
                .takeLast(MAX_PROOFREAD_CHAPTER_RECORDS)
        } else {
            proofreadChapterIndices
        }
        val updatedUrls = if (normalizedUrl != null) {
            (proofreadChapterUrls.filterNot { it == normalizedUrl } + normalizedUrl)
                .takeLast(MAX_PROOFREAD_CHAPTER_RECORDS)
        } else {
            proofreadChapterUrls
        }
        return copy(
            proofreadChapterIndices = updatedIndices,
            restoredChapterIndices = if (chapterIndex >= 0) {
                restoredChapterIndices.filterNot { it == chapterIndex }
            } else {
                restoredChapterIndices
            },
            proofreadChapterUrls = updatedUrls,
            restoredChapterUrls = if (normalizedUrl != null) {
                restoredChapterUrls.filterNot { it == normalizedUrl }
            } else {
                restoredChapterUrls
            },
            usesUrlIdentity = usesUrlIdentity || normalizedUrl != null,
            updatedAt = now,
        )
    }

    fun unmarkChapterProofread(
        chapterIndex: Int,
        chapterUrl: String? = null,
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        val hasIndex = chapterIndex in proofreadChapterIndices
        val hasUrl = normalizedUrl != null && normalizedUrl in proofreadChapterUrls
        val hasRecord = if (normalizedUrl != null) {
            chapterRecords.any { it.chapterUrl == normalizedUrl }
        } else {
            chapterRecords.any { it.chapterUrl.isBlank() && it.chapterIndex == chapterIndex }
        }
        if (!hasIndex && !hasUrl && !hasRecord) return this
        val remainingRecords = if (normalizedUrl != null) {
            chapterRecords.filterNot { it.chapterUrl == normalizedUrl }
        } else {
            chapterRecords.filterNot { it.chapterUrl.isBlank() && it.chapterIndex == chapterIndex }
        }
        return copy(
            proofreadChapterIndices = proofreadChapterIndices.filterNot { it == chapterIndex },
            proofreadChapterUrls = if (normalizedUrl != null) {
                proofreadChapterUrls.filterNot { it == normalizedUrl }
            } else {
                proofreadChapterUrls
            },
            chapterRecords = remainingRecords,
            updatedAt = now,
        )
    }

    fun markChapterRestored(
        chapterIndex: Int,
        chapterUrl: String? = null,
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        if (chapterIndex < 0 && normalizedUrl == null) return this
        val updatedRestoredIndices = if (chapterIndex >= 0) {
            (restoredChapterIndices + chapterIndex)
                .distinct()
                .sorted()
                .takeLast(MAX_PROOFREAD_CHAPTER_RECORDS)
        } else {
            restoredChapterIndices
        }
        val updatedRestoredUrls = if (normalizedUrl != null) {
            (restoredChapterUrls.filterNot { it == normalizedUrl } + normalizedUrl)
                .takeLast(MAX_PROOFREAD_CHAPTER_RECORDS)
        } else {
            restoredChapterUrls
        }
        val remainingRecords = if (normalizedUrl != null) {
            chapterRecords.filterNot { it.chapterUrl == normalizedUrl }
        } else {
            chapterRecords.filterNot { it.chapterUrl.isBlank() && it.chapterIndex == chapterIndex }
        }
        return copy(
            proofreadChapterIndices = if (chapterIndex >= 0) {
                proofreadChapterIndices.filterNot { it == chapterIndex }
            } else {
                proofreadChapterIndices
            },
            restoredChapterIndices = updatedRestoredIndices,
            proofreadChapterUrls = if (normalizedUrl != null) {
                proofreadChapterUrls.filterNot { it == normalizedUrl }
            } else {
                proofreadChapterUrls
            },
            restoredChapterUrls = updatedRestoredUrls,
            chapterRecords = remainingRecords,
            usesUrlIdentity = usesUrlIdentity || normalizedUrl != null,
            updatedAt = now,
        )
    }

    fun clearChapterRestored(
        chapterIndex: Int,
        chapterUrl: String? = null,
        now: Long = System.currentTimeMillis(),
    ): BookProofreadContext {
        val normalizedUrl = chapterUrl?.takeIf { it.isNotBlank() }
        val hasIndex = chapterIndex in restoredChapterIndices
        val hasUrl = normalizedUrl != null && normalizedUrl in restoredChapterUrls
        if (!hasIndex && !hasUrl) return this
        return copy(
            restoredChapterIndices = restoredChapterIndices.filterNot { it == chapterIndex },
            restoredChapterUrls = if (normalizedUrl != null) {
                restoredChapterUrls.filterNot { it == normalizedUrl }
            } else {
                restoredChapterUrls
            },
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
        add("restoredChapterIndices", JsonArray().apply {
            restoredChapterIndices.forEach { add(it) }
        })
        add("proofreadChapterUrls", stringArray(proofreadChapterUrls))
        add("restoredChapterUrls", stringArray(restoredChapterUrls))
        addProperty("usesUrlIdentity", usesUrlIdentity)
        add("chapterRecords", JsonArray().apply {
            chapterRecords.forEach { rec ->
                add(JsonObject().apply {
                    addProperty("chapterUrl", rec.chapterUrl)
                    addProperty("chapterIndex", rec.chapterIndex)
                    addProperty("chapterTitle", rec.chapterTitle)
                    addProperty("applied", rec.applied)
                    addProperty("changeSummary", rec.changeSummary)
                    addProperty("diffLine", rec.diffLine)
                    addProperty("updatedAt", rec.updatedAt)
                })
            }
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
        private const val MAX_CHAPTER_SUMMARY_CHARS = 2000
        private const val MAX_CHAPTER_DIFF_LINE_CHARS = 240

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
                restoredChapterIndices = readIntList(obj, "restoredChapterIndices"),
                proofreadChapterUrls = readStringList(obj, "proofreadChapterUrls")
                    .filter { it.isNotBlank() }
                    .distinct()
                    .takeLast(MAX_PROOFREAD_CHAPTER_RECORDS),
                restoredChapterUrls = readStringList(obj, "restoredChapterUrls")
                    .filter { it.isNotBlank() }
                    .distinct()
                    .takeLast(MAX_PROOFREAD_CHAPTER_RECORDS),
                usesUrlIdentity = readBoolean(
                    obj,
                    "usesUrlIdentity",
                    readStringList(obj, "proofreadChapterUrls").any { it.isNotBlank() } ||
                        readStringList(obj, "restoredChapterUrls").any { it.isNotBlank() },
                ),
                chapterRecords = readChapterRecords(obj),
                lastUpdatedChapterIndex = readInt(obj, "lastUpdatedChapterIndex", -1),
                updatedAt = readLong(obj, "updatedAt", 0L),
            )
        }

        private fun readChapterRecords(obj: JsonObject): List<ChapterProofreadRecord> {
            val elem = obj.get("chapterRecords") ?: return emptyList()
            if (!elem.isJsonArray) return emptyList()
            return elem.asJsonArray.mapNotNull { item ->
                if (!item.isJsonObject) return@mapNotNull null
                val recObj = item.asJsonObject
                val url = readString(recObj, "chapterUrl")
                val idx = readInt(recObj, "chapterIndex", -1)
                if (url.isBlank() && idx < 0) return@mapNotNull null
                ChapterProofreadRecord(
                    chapterUrl = url,
                    chapterIndex = idx,
                    chapterTitle = readString(recObj, "chapterTitle"),
                    applied = readBoolean(recObj, "applied", false),
                    changeSummary = readString(recObj, "changeSummary").take(MAX_CHAPTER_SUMMARY_CHARS),
                    diffLine = readString(recObj, "diffLine").take(MAX_CHAPTER_DIFF_LINE_CHARS),
                    updatedAt = readLong(recObj, "updatedAt", 0L),
                )
            }.takeLast(MAX_PROOFREAD_CHAPTER_RECORDS)
        }

        /**
         * 汇总本书「已校对目录」：合并持久化章节记录、历史已应用记录与内存中最新运行态。
         * 已匹配当前目录的章节按章节索引升序排列，不在当前目录中的历史记录置于末尾按更新时间倒序排列。
         */
        fun buildProofreadCatalogEntries(
            context: BookProofreadContext,
            tocChapters: List<BookChapter>,
            liveStates: List<AiProofreadTaskState> = emptyList(),
        ): List<ProofreadCatalogEntry> {
            val byUrl = tocChapters.associateBy { it.url }
            val byIndex = tocChapters.associateBy { it.index }
            val merged = LinkedHashMap<String, ProofreadCatalogEntry>()

            // 1. 持久化章节记录（含已应用与未应用，以及保存的修改说明）
            for (rec in context.chapterRecords) {
                val matchedChapter = when {
                    rec.chapterUrl.isNotBlank() -> byUrl[rec.chapterUrl]
                    !context.usesUrlIdentity && rec.chapterIndex >= 0 -> byIndex[rec.chapterIndex]
                    else -> null
                }
                val key = rec.chapterUrl.ifBlank { "idx:${rec.chapterIndex}" }
                merged[key] = ProofreadCatalogEntry(
                    chapterIndex = matchedChapter?.index ?: rec.chapterIndex,
                    chapterUrl = matchedChapter?.url ?: rec.chapterUrl,
                    chapterTitle = matchedChapter?.title?.takeIf { it.isNotBlank() }
                        ?: rec.chapterTitle,
                    applied = rec.applied,
                    changeSummary = rec.changeSummary,
                    diffLine = rec.diffLine,
                    updatedAt = rec.updatedAt,
                    inCurrentToc = matchedChapter != null,
                )
            }

            // 2. 兼容旧版本仅保存 proofreadChapterUrls / proofreadChapterIndices 的已应用章节
            for (url in context.proofreadChapterUrls) {
                if (url.isBlank() || merged.containsKey(url)) continue
                val matchedChapter = byUrl[url]
                merged[url] = ProofreadCatalogEntry(
                    chapterIndex = matchedChapter?.index ?: -1,
                    chapterUrl = url,
                    chapterTitle = matchedChapter?.title.orEmpty(),
                    applied = true,
                    updatedAt = context.updatedAt,
                    inCurrentToc = matchedChapter != null,
                )
            }
            if (!context.usesUrlIdentity && context.proofreadChapterUrls.isEmpty()) {
                for (idx in context.proofreadChapterIndices) {
                    val matchedChapter = byIndex[idx]
                    val key = matchedChapter?.url?.takeIf { it.isNotBlank() } ?: "idx:$idx"
                    if (merged.containsKey(key)) continue
                    merged[key] = ProofreadCatalogEntry(
                        chapterIndex = matchedChapter?.index ?: idx,
                        chapterUrl = matchedChapter?.url.orEmpty(),
                        chapterTitle = matchedChapter?.title.orEmpty(),
                        applied = true,
                        updatedAt = context.updatedAt,
                        inCurrentToc = matchedChapter != null,
                    )
                }
            }

            // 3. 合并内存中最新 SUCCEEDED 任务状态（确保刚完成的未应用结果或最新修改说明实时可见）
            for (state in liveStates) {
                if (state.bookUrl != context.bookUrl) continue
                if (state.status != AiProofreadTaskState.Status.SUCCEEDED) continue
                val stateUrl = state.chapterUrl.ifBlank { state.outcome?.chapterUrl.orEmpty() }
                val matchedChapter = when {
                    stateUrl.isNotBlank() -> byUrl[stateUrl]
                    state.chapterIndex >= 0 -> byIndex[state.chapterIndex]
                    else -> null
                }
                val key = stateUrl.ifBlank { "idx:${state.chapterIndex}" }
                val existing = merged[key]
                merged[key] = ProofreadCatalogEntry(
                    chapterIndex = matchedChapter?.index ?: existing?.chapterIndex ?: state.chapterIndex,
                    chapterUrl = matchedChapter?.url ?: stateUrl.ifBlank { existing?.chapterUrl.orEmpty() },
                    chapterTitle = matchedChapter?.title?.takeIf { it.isNotBlank() }
                        ?: existing?.chapterTitle.orEmpty(),
                    applied = state.autoApplied,
                    changeSummary = state.outcome?.changeSummary.orEmpty()
                        .ifBlank { existing?.changeSummary.orEmpty() },
                    diffLine = state.outcome?.diffLine.orEmpty()
                        .ifBlank { existing?.diffLine.orEmpty() },
                    updatedAt = existing?.updatedAt?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    inCurrentToc = matchedChapter != null,
                )
            }

            return merged.values.sortedWith(
                compareByDescending<ProofreadCatalogEntry> { it.inCurrentToc }
                    .thenComparator { a, b ->
                        if (a.inCurrentToc && b.inCurrentToc) {
                            a.chapterIndex.compareTo(b.chapterIndex)
                        } else {
                            b.updatedAt.compareTo(a.updatedAt)
                        }
                    }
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

        private fun readBoolean(obj: JsonObject, key: String, default: Boolean): Boolean {
            val elem = obj.get(key) ?: return default
            return runCatching { elem.asBoolean }.getOrDefault(default)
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

    private fun resolveChapterUrl(bookUrl: String, chapterIndex: Int, chapterUrl: String?): String? {
        val explicit = chapterUrl?.takeIf { it.isNotBlank() }
        if (explicit != null) return explicit
        if (bookUrl.isBlank() || chapterIndex < 0) return null
        return runCatching {
            appDb.bookChapterDao.getChapter(bookUrl, chapterIndex)?.url?.takeIf { it.isNotBlank() }
        }.getOrNull()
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
    fun isChapterProofread(bookUrl: String, chapterIndex: Int, chapterUrl: String? = null): Boolean {
        if (bookUrl.isBlank() || (chapterIndex < 0 && chapterUrl.isNullOrBlank())) return false
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        return load(bookUrl).isChapterProofread(chapterIndex, resolvedUrl)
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
     * 原子化合并最新磁盘档案并记录已校对章节（同时记录稳定 chapterUrl 与索引），避免多章并发/目录移动后状态错位。
     */
    @Synchronized
    fun saveProofreadResult(
        bookUrl: String,
        bookName: String,
        delta: BookContextDelta?,
        chapterIndex: Int,
        saveEntities: Boolean,
        chapterUrl: String? = null,
        chapterTitle: String = "",
        changeSummary: String = "",
        diffLine: String = "",
    ): BookProofreadContext {
        val latest = load(bookUrl, bookName)
        val withEntities = if (saveEntities && delta != null && !delta.isEmpty()) {
            latest.merge(delta, chapterIndex)
        } else {
            latest
        }
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        val finalContext = withEntities
            .markChapterProofread(chapterIndex, resolvedUrl)
            .upsertChapterRecord(
                chapterIndex = chapterIndex,
                chapterUrl = resolvedUrl,
                chapterTitle = chapterTitle,
                applied = true,
                changeSummary = changeSummary,
                diffLine = diffLine,
            )
        save(finalContext)
        return finalContext
    }

    /**
     * 持久化单章校对记录与修改说明（不改动 proofreadChapterUrls/Indices，
     * 供「校对完成但尚未应用」的章节在重启或内存淘汰后仍能出现在已校对目录并保留修改说明）。
     */
    @Synchronized
    fun recordChapterProofreadState(
        bookUrl: String,
        bookName: String,
        chapterIndex: Int,
        chapterUrl: String? = null,
        chapterTitle: String = "",
        applied: Boolean,
        changeSummary: String = "",
        diffLine: String = "",
    ): BookProofreadContext {
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        val current = load(bookUrl, bookName)
        val updated = current.upsertChapterRecord(
            chapterIndex = chapterIndex,
            chapterUrl = resolvedUrl,
            chapterTitle = chapterTitle,
            applied = applied,
            changeSummary = changeSummary,
            diffLine = diffLine,
        )
        save(updated)
        return updated
    }

    /**
     * 仅清空累计的前文设定实体与剧情概要，完整保留已校对目录、已还原标记与修改说明。
     */
    @Synchronized
    fun clearEntities(bookUrl: String) {
        if (bookUrl.isBlank()) return
        val current = load(bookUrl)
        save(
            current.copy(
                characters = emptyList(),
                relationships = emptyList(),
                locations = emptyList(),
                items = emptyList(),
                plotSummary = "",
                lastUpdatedChapterIndex = -1,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    @Synchronized
    fun markChapterProofread(
        bookUrl: String,
        chapterIndex: Int,
        bookName: String = "",
        chapterUrl: String? = null,
    ) {
        if (bookUrl.isBlank() || (chapterIndex < 0 && chapterUrl.isNullOrBlank())) return
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        val current = load(bookUrl, bookName)
        val updated = current.markChapterProofread(chapterIndex, resolvedUrl)
        if (updated !== current) {
            save(updated)
        }
    }

    @Synchronized
    fun unmarkChapterProofread(bookUrl: String, chapterIndex: Int, chapterUrl: String? = null) {
        if (bookUrl.isBlank() || (chapterIndex < 0 && chapterUrl.isNullOrBlank())) return
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        val current = load(bookUrl)
        val updated = current.unmarkChapterProofread(chapterIndex, resolvedUrl)
        if (updated !== current) {
            save(updated)
        }
    }

    @Synchronized
    fun isChapterRestored(bookUrl: String, chapterIndex: Int, chapterUrl: String? = null): Boolean {
        if (bookUrl.isBlank() || (chapterIndex < 0 && chapterUrl.isNullOrBlank())) return false
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        return load(bookUrl).isChapterRestored(chapterIndex, resolvedUrl)
    }

    @Synchronized
    fun markChapterRestored(
        bookUrl: String,
        chapterIndex: Int,
        bookName: String = "",
        chapterUrl: String? = null,
    ) {
        if (bookUrl.isBlank() || (chapterIndex < 0 && chapterUrl.isNullOrBlank())) return
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        val current = load(bookUrl, bookName)
        val updated = current.markChapterRestored(chapterIndex, resolvedUrl)
        save(updated)
    }

    @Synchronized
    fun clearChapterRestored(bookUrl: String, chapterIndex: Int, chapterUrl: String? = null) {
        if (bookUrl.isBlank() || (chapterIndex < 0 && chapterUrl.isNullOrBlank())) return
        val resolvedUrl = resolveChapterUrl(bookUrl, chapterIndex, chapterUrl)
        val current = load(bookUrl)
        val updated = current.clearChapterRestored(chapterIndex, resolvedUrl)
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
 * 章节原始正文备份记录：除原文外还记录最近一次写回的校对正文哈希，
 * 用于在还原前识别“校对后用户再次手动编辑过章节”的冲突，避免静默覆盖手改内容。
 */
data class BackupRecord(
    val originalContent: String,
    val appliedContentHash: String? = null,
)

/**
 * 章节原始正文备份存储：按稳定章节身份（chapterUrl）落盘并回读校验，
 * 目录增删重排导致 chapterIndex 移动后仍可准确找到原备份，且不会错配到同索引的其他章节。
 */
object BookOriginalBackupStore {
    private val rootDir: File
        get() = File(appCtx.filesDir, "ai_proofread_backups")

    @Synchronized
    fun saveBackup(
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        rawContent: String,
        appliedContentHash: String? = null,
    ): Boolean {
        if (bookUrl.isBlank() || chapterUrl.isBlank() || rawContent.isEmpty()) {
            return false
        }
        return try {
            saveBackupToDir(rootDir, bookUrl, chapterIndex, chapterUrl, rawContent, appliedContentHash)
        } catch (e: Throwable) {
            AppLog.put("备份 AI 校对章节原文失败: ${e.localizedMessage}", e)
            false
        }
    }

    @Synchronized
    fun loadBackupRecord(
        bookUrl: String,
        chapterIndex: Int,
        expectedChapterUrl: String,
    ): BackupRecord? {
        if (bookUrl.isBlank() || expectedChapterUrl.isBlank()) return null
        return try {
            loadBackupRecordFromDir(rootDir, bookUrl, chapterIndex, expectedChapterUrl)
        } catch (e: Throwable) {
            AppLog.put("读取 AI 校对章节原文备份失败: ${e.localizedMessage}", e)
            null
        }
    }

    @Synchronized
    fun loadOriginal(
        bookUrl: String,
        chapterIndex: Int,
        expectedChapterUrl: String,
    ): String? {
        return loadBackupRecord(bookUrl, chapterIndex, expectedChapterUrl)?.originalContent
    }

    @Synchronized
    fun hasBackup(
        bookUrl: String,
        chapterIndex: Int,
        expectedChapterUrl: String,
    ): Boolean {
        return loadBackupRecord(bookUrl, chapterIndex, expectedChapterUrl) != null
    }

    @Synchronized
    fun deleteBackup(bookUrl: String, chapterIndex: Int, chapterUrl: String? = null) {
        if (bookUrl.isBlank() || (chapterIndex < 0 && chapterUrl.isNullOrBlank())) return
        try {
            deleteBackupFromDir(rootDir, bookUrl, chapterIndex, chapterUrl)
        } catch (e: Throwable) {
            AppLog.put("删除 AI 校对章节原文备份失败: ${e.localizedMessage}", e)
        }
    }

    private fun urlBackupFile(bookDir: File, chapterUrl: String): File {
        return File(bookDir, "u_${MD5Utils.md5Encode(chapterUrl)}.json")
    }

    private fun readRecordIfUrlMatches(file: File, expectedChapterUrl: String): BackupRecord? {
        if (!file.isFile) return null
        return runCatching {
            val obj = JsonParser.parseString(file.readText()).asJsonObject
            val savedUrl = obj.get("chapterUrl")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val savedContent = obj.get("content")?.takeIf { it.isJsonPrimitive }?.asString
            val appliedHash = obj.get("appliedContentHash")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
            if (savedUrl == expectedChapterUrl && !savedContent.isNullOrEmpty()) {
                BackupRecord(originalContent = savedContent, appliedContentHash = appliedHash)
            } else {
                null
            }
        }.getOrNull()
    }

    internal fun saveBackupToDir(
        baseDir: File,
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String,
        rawContent: String,
        appliedContentHash: String? = null,
    ): Boolean {
        if (bookUrl.isBlank() || chapterUrl.isBlank() || rawContent.isEmpty()) {
            return false
        }
        return runCatching {
            if (!baseDir.exists() && !baseDir.mkdirs()) return false
            if (!baseDir.isDirectory) return false
            val bookDir = File(baseDir, MD5Utils.md5Encode(bookUrl))
            if (!bookDir.exists() && !bookDir.mkdirs()) return false
            if (!bookDir.isDirectory) return false
            val payload = JsonObject().apply {
                addProperty("chapterUrl", chapterUrl)
                addProperty("chapterIndex", chapterIndex)
                addProperty("content", rawContent)
                if (!appliedContentHash.isNullOrBlank()) {
                    addProperty("appliedContentHash", appliedContentHash)
                }
            }.toString()
            val target = urlBackupFile(bookDir, chapterUrl)
            target.writeText(payload)
            // 写入后立刻回读校验，确认备份真实可读且章节身份、正文与校对基线哈希完全一致
            val verified = loadBackupRecordFromDir(baseDir, bookUrl, chapterIndex, chapterUrl)
            verified?.originalContent == rawContent &&
                (appliedContentHash.isNullOrBlank() || verified.appliedContentHash == appliedContentHash)
        }.getOrDefault(false)
    }

    internal fun loadBackupRecordFromDir(
        baseDir: File,
        bookUrl: String,
        chapterIndex: Int,
        expectedChapterUrl: String,
    ): BackupRecord? {
        if (bookUrl.isBlank() || expectedChapterUrl.isBlank()) return null
        val bookDir = File(baseDir, MD5Utils.md5Encode(bookUrl))
        readRecordIfUrlMatches(urlBackupFile(bookDir, expectedChapterUrl), expectedChapterUrl)?.let { return it }
        // 兼容旧版按 chapterIndex 命名的备份文件（仍严格校验保存的 chapterUrl 一致）
        if (chapterIndex >= 0) {
            val legacyFile = File(bookDir, "$chapterIndex.txt")
            readRecordIfUrlMatches(legacyFile, expectedChapterUrl)?.let { return it }
        }
        return null
    }

    internal fun loadBackupFromDir(
        baseDir: File,
        bookUrl: String,
        chapterIndex: Int,
        expectedChapterUrl: String,
    ): String? {
        return loadBackupRecordFromDir(baseDir, bookUrl, chapterIndex, expectedChapterUrl)?.originalContent
    }

    internal fun deleteBackupFromDir(
        baseDir: File,
        bookUrl: String,
        chapterIndex: Int,
        chapterUrl: String? = null,
    ) {
        val bookDir = File(baseDir, MD5Utils.md5Encode(bookUrl))
        if (!chapterUrl.isNullOrBlank()) {
            val urlFile = urlBackupFile(bookDir, chapterUrl)
            if (urlFile.exists()) urlFile.delete().let { }
        } else if (chapterIndex >= 0 && bookDir.isDirectory) {
            bookDir.listFiles()?.forEach { candidate ->
                if (candidate.isFile && candidate.name.startsWith("u_") && candidate.name.endsWith(".json")) {
                    val matchesIndex = runCatching {
                        val obj = JsonParser.parseString(candidate.readText()).asJsonObject
                        obj.get("chapterIndex")?.takeIf { it.isJsonPrimitive }?.asInt == chapterIndex
                    }.getOrDefault(false)
                    if (matchesIndex) candidate.delete().let { }
                }
            }
        }
        if (chapterIndex >= 0) {
            val legacyFile = File(bookDir, "$chapterIndex.txt")
            if (legacyFile.isFile) {
                if (chapterUrl.isNullOrBlank() || readRecordIfUrlMatches(legacyFile, chapterUrl) != null) {
                    legacyFile.delete().let { }
                }
            }
        }
    }
}
