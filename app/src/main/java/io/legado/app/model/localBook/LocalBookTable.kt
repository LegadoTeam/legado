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
    const val CANDIDATES = "table, div[style*=table], span[style*=table]"
    private const val CELL = '│'
    private const val HEADER = '┃'
    private const val MAX_COLUMNS = 8
    private const val MAX_LENGTH = 4096
    private val layoutRoles = setOf("presentation", "none")
    private val inlineTags = setOf("span", "a", "strong", "em", "b", "i", "u", "small", "sup", "sub")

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

    // Only accept unambiguous inline declarations. Quoted strings, functions, escapes,
    // comments and competing display values would need a CSS parser or the cascade.
    private fun inlineDisplay(element: Element): String? {
        val style = element.attr("style")
        if (style.any { it in "'\"\\/(){}[]" }) return null
        var display: String? = null
        for (declaration in style.split(';')) {
            if (!declaration.substringBefore(':').trim().equals("display", true)) continue
            if (display != null) return null
            display = declaration.substringAfter(':', "").trim().lowercase()
        }
        return display
    }

    fun preserve(candidates: Elements, keepEntities: Boolean = false): List<String> {
        if (candidates.isEmpty()) return emptyList()
        val tables = linkedSetOf<Element>()
        val displays = mutableMapOf<Element, String>()
        for (element in candidates) {
            if (element.normalName() == "table") {
                tables.add(element)
                continue
            }
            when (val display = inlineDisplay(element) ?: continue) {
                "table" -> tables.add(element)
                "table-row", "table-cell" -> displays[element] = display
            }
        }
        // Reject both sides of a nested table before replacing any rows, including
        // mixed CSS/HTML nesting. An unsupported outer table must keep all its text.
        val nested = mutableSetOf<Element>()
        for (table in tables) {
            val outer = table.parents().firstOrNull { it in tables } ?: continue
            nested.add(outer)
            nested.add(table)
        }
        val encoded = arrayListOf<String>()
        for (table in tables) {
            // Layout tables and rich cells must keep the normal image/paragraph handling.
            if (table in nested || table.attr("role").trim().lowercase() in layoutRoles) continue
            val html = table.normalName() == "table"
            val rows = if (html) {
                if (table.selectFirst(
                        "img, image, svg, br, hr, pre, ul, ol, audio, video, dl, article, h1, h2, h3, h4, h5, h6"
                    ) != null) continue
                table.select("tr")
            } else {
                if (table.normalName() != "div" || table.ownText().isNotBlank()) continue
                table.children()
            }
            val text = encodeRows(rows, if (html) null else displays) ?: continue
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

    private fun encodeRows(rows: Elements, displays: Map<Element, String>?): List<String>? {
        // A single cell can fill the entire row, but cannot establish the table's width.
        val count = rows.firstOrNull { it.childrenSize() > 1 }?.childrenSize() ?: return null
        if (count !in 2..MAX_COLUMNS) return null
        return rows.map { row ->
            val cells = row.children()
            if (displays != null) {
                if (row.normalName() != "div" || displays[row] != "table-row") return null
                if (row.ownText().isNotBlank() || cells.size != count) return null
            } else if (cells.size != 1 && cells.size != count) return null
            val expectedSpan = if (cells.size == 1) count.toString() else "1"
            val values = cells.map { cell ->
                if (displays != null) {
                    if (displays[cell] != "table-cell") return null
                    if (cell.childrenSize() > 0) {
                        for (child in cell.getAllElements()) {
                            if (child === cell) continue
                            if (child.normalName() !in inlineTags || child in displays) return null
                        }
                    }
                } else if (cell.normalName() != "td" && cell.normalName() != "th") return null
                val span = if (cell.hasAttr("colspan")) cell.attr("colspan").trim() else "1"
                if (span != expectedSpan) return null
                if (cell.hasAttr("rowspan") && cell.attr("rowspan") != "1") return null
                val value = cell.text()
                if (displays == null) {
                    val blocks = cell.select("p, div")
                    if (blocks.isNotEmpty() && blocks.singleOrNull()?.text() != value) return null
                }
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
