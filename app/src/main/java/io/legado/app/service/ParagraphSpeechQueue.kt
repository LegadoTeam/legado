package io.legado.app.service

import io.legado.app.constant.AppPattern
import io.legado.app.ui.book.read.paragraph.ParagraphItem

internal data class ParagraphSpeechItem(
    val item: ParagraphItem,
    val textStart: Int,
    val text: String
)

/** Keeps display-item identity and canonical offsets when an engine requires chunks. */
internal object ParagraphSpeechQueue {
    private val silentChunk = Regex("^(\\s|\\p{C}|\\p{P}|\\p{Z})+$")

    fun adjacentItemStart(items: List<ParagraphSpeechItem>, currentIndex: Int, next: Boolean): Int? {
        val currentId = items.getOrNull(currentIndex)?.item?.id ?: return null
        val indices = if (next) currentIndex + 1..items.lastIndex else currentIndex - 1 downTo 0
        val adjacentId = indices.firstOrNull { items[it].item.id != currentId }
            ?.let { items[it].item.id } ?: return null
        return items.indexOfFirst { it.item.id == adjacentId }.takeIf { it >= 0 }
    }

    /** Limit complete readable display items, rather than an engine's speech chunks. */
    fun buildPrefetch(
        items: List<ParagraphItem>,
        maxInputLength: Int,
        itemLimit: Int = NEXT_CHAPTER_TTS_PREFETCH_ITEM_LIMIT
    ): List<ParagraphSpeechItem> {
        require(maxInputLength >= 2)
        require(itemLimit >= 0)
        return items.asSequence()
            .map { build(listOf(it), maxInputLength) }
            .filter { it.isNotEmpty() }
            .take(itemLimit)
            .flatten()
            .toList()
    }

    fun build(items: List<ParagraphItem>, maxInputLength: Int): List<ParagraphSpeechItem> {
        require(maxInputLength >= 2)
        return items.flatMap { item ->
            val original = item.text.toString()
            val text = if (item.isTableRow) original.replace('│', ' ').replace('┃', ' ') else original
            if (item.isImage || text.isBlank() || text.matches(AppPattern.notReadAloudRegex)) {
                emptyList()
            } else {
                val chunks = arrayListOf<ParagraphSpeechItem>()
                var start = 0
                while (start < text.length) {
                    var end = (start.toLong() + maxInputLength)
                        .coerceAtMost(text.length.toLong()).toInt()
                    if (end < text.length) {
                        if (Character.isHighSurrogate(text[end - 1])) end--
                        val sentenceEnd = (end - 1 downTo start).firstOrNull {
                            text[it] in "。！？.!?；;\n"
                        }
                        if (sentenceEnd != null) end = sentenceEnd + 1
                    }
                    val chunk = text.substring(start, end)
                    if (!chunk.matches(silentChunk)) {
                        chunks.add(ParagraphSpeechItem(item, start, chunk))
                    }
                    start = end
                }
                chunks
            }
        }
    }
}
