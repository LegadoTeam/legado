package io.legado.app.ui.book.read

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/** Writes one uncompressed KF8 section with one fragment per chapter. */
internal object Kf8TestBook {
    private const val PALM_HEADER = 78
    private const val PALM_RECORD_ENTRY = 8
    private const val MOBI_HEADER = 264
    private const val PALM_DOC_HEADER = 16
    private const val INDEX_HEADER = 192

    private data class Tag(val id: Int, val valueCount: Int = 1)
    private data class Entry(val label: String, val values: List<Int>)

    fun write(
        file: File,
        title: String,
        chapters: List<Pair<String, String>>,
        includeNcx: Boolean,
        lastChapterLeadIn: String,
    ) {
        require(chapters.isNotEmpty())
        val start = "<html><head><title>KF8 fixture</title></head><body>".toByteArray()
        val skeleton = start + "</body></html>".toByteArray()
        val lastChapterOffset = lastChapterLeadIn.toByteArray().size
        val fragments = chapters.mapIndexed { index, (_, html) ->
            (if (index == chapters.lastIndex) lastChapterLeadIn + html else html).toByteArray()
        }
        val text = ByteArrayOutputStream().apply {
            write(skeleton)
            fragments.forEach { write(it) }
        }.toByteArray()
        val records = mutableListOf(ByteArray(0), text)

        val fdst = records.size
        records.add(ByteBuffer.allocate(20).apply {
            put("FDST".toByteArray())
            putInt(12)
            putInt(1)
            putInt(0)
            putInt(text.size)
        }.array())

        val skel = records.size
        records.addAll(index(
            tags = listOf(Tag(1), Tag(6, 2)),
            entries = listOf(Entry("skeleton", listOf(fragments.size, 0, skeleton.size))),
        ))

        val frag = records.size
        var textOffset = 0
        val fragmentEntries = fragments.mapIndexed { fid, html ->
            Entry((start.size + textOffset).toString(), listOf(0, fid, textOffset, html.size))
                .also { textOffset += html.size }
        }
        records.addAll(index(
            tags = listOf(Tag(2), Tag(4), Tag(6, 2)),
            entries = fragmentEntries,
            cncx = strings(listOf("body")).first,
        ))

        val ncx = if (includeNcx) {
            val record = records.size
            val (labels, offsets) = strings(chapters.map { it.first })
            records.addAll(index(
                tags = listOf(Tag(3), Tag(4), Tag(6, 2)),
                entries = offsets.mapIndexed { fid, offset ->
                    val position = if (fid == fragments.lastIndex) lastChapterOffset else 0
                    Entry(fid.toString(), listOf(offset, 0, fid, position))
                },
                cncx = labels,
            ))
            record
        } else {
            -1
        }

        val titleBytes = title.toByteArray()
        val titleOffset = PALM_DOC_HEADER + MOBI_HEADER
        records[0] = ByteBuffer.allocate(titleOffset + titleBytes.size).apply {
            putShort(0, 1) // Uncompressed PalmDOC.
            putInt(4, text.size)
            putShort(8, 1)
            putShort(10, 4096)
            position(PALM_DOC_HEADER)
            put("MOBI".toByteArray())
            putInt(MOBI_HEADER)
            putInt(2) // Book.
            putInt(65001) // UTF-8.
            putInt(1) // Unique ID.
            putInt(8) // KF8.
            putInt(84, titleOffset)
            putInt(88, titleBytes.size)
            putInt(108, -1) // No images.
            putInt(192, fdst)
            putInt(196, 1)
            putInt(244, ncx)
            putInt(248, frag)
            putInt(252, skel)
            putInt(260, -1) // No guide.
            position(titleOffset)
            put(titleBytes)
        }.array()

        var recordOffset = PALM_HEADER + records.size * PALM_RECORD_ENTRY + 2
        val bytes = ByteBuffer.allocate(recordOffset + records.sumOf { it.size }).apply {
            put("KF8 fixture".toByteArray())
            position(60)
            put("BOOKMOBI".toByteArray())
            putShort(76, records.size.toShort())
            records.forEachIndexed { index, record ->
                val entry = PALM_HEADER + index * PALM_RECORD_ENTRY
                putInt(entry, recordOffset)
                putInt(entry + 4, index)
                position(recordOffset)
                put(record)
                recordOffset += record.size
            }
        }
        file.writeBytes(bytes.array())
    }

    private fun index(tags: List<Tag>, entries: List<Entry>, cncx: ByteArray? = null): List<ByteArray> {
        val tagLength = 12 + tags.size * 4
        val header = ByteBuffer.allocate(INDEX_HEADER + tagLength).apply {
            put("INDX".toByteArray())
            putInt(INDEX_HEADER)
            putInt(24, 1) // One INDX data record follows.
            putInt(36, entries.size)
            putInt(52, if (cncx == null) 0 else 1)
            position(INDEX_HEADER)
            put("TAGX".toByteArray())
            putInt(tagLength)
            putInt(1) // All tags use the same control byte.
            tags.forEachIndexed { index, tag ->
                put(tag.id.toByte())
                put(tag.valueCount.toByte())
                put((1 shl index).toByte())
                put(0)
            }
        }.array()

        val rows = entries.map { entry ->
            val label = entry.label.toByteArray()
            ByteArrayOutputStream().apply {
                write(label.size)
                write(label)
                write((1 shl tags.size) - 1)
                entry.values.forEach { writeNumber(it) }
            }.toByteArray()
        }
        val idxt = INDEX_HEADER + rows.sumOf { it.size }
        val data = ByteBuffer.allocate(idxt + 4 + rows.size * 2).apply {
            put("INDX".toByteArray())
            putInt(INDEX_HEADER)
            putInt(20, idxt)
            putInt(24, rows.size)
            position(INDEX_HEADER)
            rows.forEach { put(it) }
            put("IDXT".toByteArray())
            var offset = INDEX_HEADER
            for (row in rows) {
                putShort(offset.toShort())
                offset += row.size
            }
        }.array()
        return listOfNotNull(header, data, cncx)
    }

    private fun strings(values: List<String>): Pair<ByteArray, List<Int>> {
        val output = ByteArrayOutputStream()
        val offsets = values.map { value ->
            val offset = output.size()
            val bytes = value.toByteArray()
            output.writeNumber(bytes.size)
            output.write(bytes)
            offset
        }
        return output.toByteArray() to offsets
    }

    // MOBI's forward variable-width numbers store the most significant group first.
    private fun ByteArrayOutputStream.writeNumber(value: Int) {
        var shift = 0
        while ((value ushr shift) > 127) shift += 7
        for (bits in shift downTo 7 step 7) write((value ushr bits) and 127)
        write((value and 127) or 128)
    }
}
