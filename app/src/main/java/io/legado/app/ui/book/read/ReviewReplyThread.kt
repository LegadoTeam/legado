package io.legado.app.ui.book.read

import io.legado.app.model.analyzeRule.ReviewRuleParser.DetailItem

/** Resolve against all loaded pages without changing the flat list used for paging and deduplication. */
internal fun DetailItem.repliesForDisplay(): List<DetailItem> {
    if (replies.none { it.replyToId != null }) return replies

    val rootId = id?.trim()
    val byId = HashMap<String, Int?>()
    replies.forEachIndexed { index, reply ->
        val replyId = reply.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
        byId[replyId] = if (replyId in byId) null else index
    }

    // Push siblings in reverse so the iterative depth-first walk preserves their source order.
    val pending = ArrayDeque<Int>()
    val children = HashMap<Int, MutableList<Int>>()
    for (index in replies.indices.reversed()) {
        val target = replies[index].replyToId
        val parent = if (target == null || target == rootId) null else byId[target]
        if (parent == null) {
            pending.addLast(index)
        } else {
            children.getOrPut(parent) { ArrayList() }.add(index)
        }
    }

    val result = ArrayList<DetailItem>(replies.size)
    val visited = BooleanArray(replies.size)
    while (pending.isNotEmpty()) {
        val index = pending.removeLast()
        visited[index] = true
        val reply = replies[index]
        val targetName = when (val target = reply.replyToId) {
            null -> null
            rootId -> name
            else -> byId[target]?.let { replies[it].name }
        }
        result.add(
            if (reply.replyToName == null && !targetName.isNullOrBlank()) {
                reply.copy(replyToName = targetName)
            } else reply
        )
        children[index]?.let { pending.addAll(it) }
    }

    // A cycle has no reachable root. Keep its rows visible without inferring any target names.
    replies.forEachIndexed { index, reply -> if (!visited[index]) result.add(reply) }
    return result
}
