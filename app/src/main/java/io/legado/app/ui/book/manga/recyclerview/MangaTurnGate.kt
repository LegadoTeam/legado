package io.legado.app.ui.book.manga.recyclerview

// 用章节和图号定位屏幕中心；向前预加载章节会改变 adapter 下标。
internal data class MangaTurnAnchor(
    val bookUrl: String,
    val rotation: Int,
    val chapter: Int,
    val index: Int,
    val offset: Int,
    val imageUrl: String?,
) {
    fun directionFrom(start: MangaTurnAnchor, reverseLayout: Boolean): Boolean? {
        if (imageUrl == null || bookUrl != start.bookUrl || rotation != start.rotation) return null
        val order = when {
            chapter != start.chapter -> chapter.compareTo(start.chapter)
            index != start.index -> index.compareTo(start.index)
            imageUrl != start.imageUrl -> return null
            else -> offset.compareTo(start.offset) // 条漫翻一屏后可能仍在同一张图里。
        }
        if (order == 0) return null
        return (order > 0) xor reverseLayout
    }
}

internal class MangaTurnGate {
    private data class Turn(val start: MangaTurnAnchor, val target: MangaTurnAnchor, val forward: Boolean)

    private var pending: Turn? = null
    val hasPending get() = pending != null

    fun request(before: MangaTurnAnchor?, target: MangaTurnAnchor?, reverseLayout: Boolean) {
        // 同一帧前连续翻页，只比较原来显示的位置与最后的目标。
        val start = pending?.takeIf { it.target == before }?.start ?: before
        pending = null
        if (start == null || target == null) return
        val forward = target.directionFrom(start, reverseLayout) ?: return
        pending = Turn(start, target, forward)
    }

    // 与小说一致：加载帧正常显示，不消耗请求；目标失效则取消。
    fun consume(current: MangaTurnAnchor?, ready: Boolean): Boolean? {
        val turn = pending ?: return null
        if (current != turn.target) {
            clear()
            return null
        }
        if (!ready) return null
        clear()
        return turn.forward
    }

    fun clear() {
        pending = null
    }
}
