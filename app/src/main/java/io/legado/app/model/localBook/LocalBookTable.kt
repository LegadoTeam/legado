package io.legado.app.model.localBook

import androidx.collection.LruCache
import io.legado.app.utils.HtmlFormatter
import org.jsoup.nodes.Element
import org.jsoup.select.Elements

/**
 * Keep cell boundaries through the plain-text chapter cache. The rows are also readable
 * without the grid, e.g. in an export or when the screen cannot fit the columns.
 */
internal object LocalBookTable {
    private const val CELL = '│'
    private const val HEADER = '┃'
    private const val MAX_COLUMNS = 8
    private const val MAX_LENGTH = 4096
    private val layoutRoles = setOf("presentation", "none")

    data class Row(val cells: List<String>, val header: Boolean)

    // Only a source table may opt a paragraph into the grid. Box-drawing characters are
    // valid prose too. Keep this small index per open parser, never in the exported text.
    class Sources {
        private val chapters = LruCache<String, List<String>>(4)

        fun remember(url: String, rows: List<String>) {
            chapters.put(url, rows)
        }

        fun rows(url: String, load: () -> Unit): List<String> {
            chapters[url]?.let { return it }
            load() // A cold EPUB chapter can come from a plain-text disk cache.
            return chapters[url].orEmpty()
        }

        fun clear() = chapters.evictAll()
    }

    fun verifiedRows(
        paragraphs: List<String>, indent: String, source: () -> List<String>
    ): Set<String> {
        val counts = mutableMapOf<String, Int>()
        for (text in paragraphs) {
            val first = text.getOrNull(indent.length)
            if ((first != CELL && first != HEADER) || first != text.last() || !text.startsWith(indent)) continue
            counts[text] = (counts[text] ?: 0) + 1
        }
        if (counts.isEmpty()) return emptySet()
        // If prose and a real row have identical text, leave both on the text path.
        val expected = source().groupingBy { indent + it }.eachCount()
        return counts.filter { (text, count) -> expected[text] == count }.keys
    }

    fun preserve(tables: Elements, keepEntities: Boolean = false): List<String> {
        val encoded = arrayListOf<String>()
        for (table in tables) {
            // Layout tables and rich cells must keep the normal image/paragraph handling.
            if (table.attr("role").trim().lowercase() in layoutRoles ||
                table.parents().any { it.normalName() == "table" } ||
                table.getElementsByTag("table").size != 1 ||
                table.selectFirst(
                    "img, image, svg, br, hr, pre, ul, ol, audio, video, dl, article, h1, h2, h3, h4, h5, h6"
                ) != null
            ) continue
            val rows = table.select("tr")
            val text = encodeRows(rows) ?: continue
            rows.forEachIndexed { index, row ->
                val block = Element("div").text(text[index])
                row.replaceWith(block)
                // The formatter strips these characters from cached chapter text. Match it
                // without interpreting literal text such as "&thinsp;" as an HTML entity.
                val source = if (keepEntities) block.html() else text[index]
                encoded.add(source.filterNot { it in HtmlFormatter.NON_PRINTING_CHARS })
            }
        }
        return encoded
    }

    private fun encodeRows(rows: Elements): List<String>? {
        // A single cell can fill the entire row, but cannot establish the table's width.
        val count = rows.firstOrNull { it.childrenSize() > 1 }?.childrenSize() ?: return null
        if (count !in 2..MAX_COLUMNS) return null
        return rows.map { row ->
            val cells = row.children()
            if (cells.size != 1 && cells.size != count) return null
            val expectedSpan = if (cells.size == 1) count.toString() else "1"
            val values = cells.map { cell ->
                if (cell.normalName() != "td" && cell.normalName() != "th") return null
                val span = if (cell.hasAttr("colspan")) cell.attr("colspan").trim() else "1"
                if (span != expectedSpan) return null
                if (cell.hasAttr("rowspan") && cell.attr("rowspan") != "1") return null
                val value = cell.text()
                val blocks = cell.select("p, div")
                if (blocks.isNotEmpty() && blocks.singleOrNull()?.text() != value) return null
                if (CELL in value || HEADER in value || "\\n" in value || "\\r" in value) return null
                value
            }
            val header = cells.all { it.normalName() == "th" } || row.parent()?.normalName() == "thead"
            val separator = (if (header) HEADER else CELL).toString()
            values.joinToString(separator, prefix = separator, postfix = separator)
                .takeIf { it.length <= MAX_LENGTH } ?: return null
        }
    }

    fun parse(text: String, indent: Int = 0, allowFullSpan: Boolean = false): Row? {
        val separator = text.getOrNull(indent) ?: return null
        if (separator != CELL && separator != HEADER) return null
        if (text.length - indent !in 2..MAX_LENGTH || text.last() != separator) return null
        val cells = text.substring(indent + 1, text.lastIndex).split(separator, limit = MAX_COLUMNS + 1)
        if (cells.size > MAX_COLUMNS || (cells.size == 1 && !allowFullSpan)) return null
        return Row(cells, separator == HEADER)
    }
}
