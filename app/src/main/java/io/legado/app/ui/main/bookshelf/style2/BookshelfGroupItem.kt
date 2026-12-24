package io.legado.app.ui.main.bookshelf.style2

import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookshelfBook
import io.legado.app.utils.cnCompare
import kotlin.math.max

data class BookshelfGroupItem(
    val group: BookGroup,
    val previewBooks: List<BookshelfBook>,
) {
    val coverSignature: List<List<String?>> = previewBooks.map { book ->
        listOf(
            book.bookUrl,
            book.displayCover,
            book.name,
            book.author,
            book.coverSourceOrigin,
        )
    }
}

internal fun buildBookshelfGroupItems(
    groups: List<BookGroup>,
    books: List<BookshelfBook>,
): List<BookshelfGroupItem> {
    return groups.map { group ->
        val previewBooks = if (group.cover.isNullOrBlank()) {
            sortBookshelfBooks(
                books.filter { it.belongsToGroup(group.groupId) },
                group.getRealBookSort(),
            ).take(4)
        } else {
            emptyList()
        }
        BookshelfGroupItem(group, previewBooks)
    }
}

internal fun sortBookshelfBooks(books: List<BookshelfBook>, sort: Int): List<BookshelfBook> {
    return when (sort) {
        1 -> books.sortedByDescending { it.latestChapterTime }
        2 -> books.sortedWith { first, second -> first.name.cnCompare(second.name) }
        3 -> books.sortedBy { it.order }
        4 -> books.sortedByDescending { max(it.latestChapterTime, it.durChapterTime) }
        else -> books.sortedByDescending { it.durChapterTime }
    }
}

private fun BookshelfBook.belongsToGroup(groupId: Long): Boolean {
    val isAudio = type and BookType.audio > 0
    val isLocal = type and BookType.local > 0
    val isVideo = type and BookType.video > 0
    // 书单导入占位书只出现在「导入中」「导入失败」和它所属的自定义分组里，
    // 与「全部」「未分组」等列表保持一致，不参与这些分组的封面预览。
    val isImportPending = type and BookType.importing > 0 || type and BookType.importFailed > 0
    return when (groupId) {
        BookGroup.IdAll -> !isImportPending
        BookGroup.IdLocal -> isLocal
        BookGroup.IdAudio -> isAudio
        BookGroup.IdNetNone -> !isImportPending && !isLocal && !isAudio && !isVideo && !hasUserGroup
        BookGroup.IdLocalNone -> isLocal && !hasUserGroup
        BookGroup.IdVideo -> isVideo
        BookGroup.IdError -> !isImportPending && type and BookType.updateError > 0
        BookGroup.IdImporting -> type and BookType.importing > 0
        BookGroup.IdImportFailed -> type and BookType.importFailed > 0
        else -> groupId > 0 && (group and groupId) > 0
    }
}
