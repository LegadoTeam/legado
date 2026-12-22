package io.legado.app.ui.book.read

import io.legado.app.model.analyzeRule.ReviewRuleParser.DetailItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReviewReplyThreadTest {

    private val root = item("root", name = "作者")

    @Test
    fun `explicit ids group replies to same-name authors in source order`() {
        val replies = listOf(
            item("first", "root", name = "读者"),
            item("second", "root", name = "读者"),
            item("answer", "second"),
            item("other", "first"),
            item("follow-up", "other"),
            item("last", "first", replyToName = "书源昵称"),
        )

        val rows = root.copy(replies = replies).repliesForDisplay()

        assertEquals(listOf("first", "other", "follow-up", "last", "second", "answer"), rows.map { it.id })
        assertEquals(listOf("作者", "读者", "other", "书源昵称", "作者", "读者"), rows.map { it.replyToName })
    }

    @Test
    fun `parent from a later page resolves an earlier reply without changing the stored page`() {
        val first = root.copy(replies = listOf(item(null, "late"), item("plain")))
        assertNull(first.repliesForDisplay().first().replyToName)

        val merged = first.copy(replies = first.replies + item("late", name = "小舟"))
        val rows = merged.repliesForDisplay()

        assertEquals(listOf("plain", "late", null), rows.map { it.id })
        assertEquals("小舟", rows.last().replyToName)
        assertNull(merged.replies.first().replyToName)
        assertEquals("late", merged.replies.first().replyToId)
    }

    @Test
    fun `missing self and cyclic targets stay visible without guessed names`() {
        val replies = listOf(
            item("orphan", "unloaded"), item("plain"),
            item("self", "self"), item("a", "b"), item("b", "a"),
            item("c", "a", replyToName = "书源昵称"),
        )
        assertEquals(replies, root.copy(replies = replies).repliesForDisplay())
    }

    @Test
    fun `legacy replies keep names and order without parent ids`() {
        val replies = listOf(item("a", replyToName = "小舟"), item(null))
        assertEquals(replies, root.copy(replies = replies).repliesForDisplay())
    }

    @Test
    fun `deep reply chains display without recursion`() {
        val replies = (2048 downTo 1).map { item(it.toString(), (it - 1).toString()) }
        val rows = root.copy(id = "0", replies = replies).repliesForDisplay()
        assertEquals(replies.size, rows.size)
        assertEquals("作者", rows.first().replyToName)
        assertEquals("2047", rows.last().replyToName)
    }

    private fun item(
        id: String?,
        replyToId: String? = null,
        name: String? = id,
        replyToName: String? = null,
    ) = DetailItem(
        id = id, name = name, replyToId = replyToId, replyToName = replyToName,
        avatar = null, badges = emptyList(), content = "回复", imageUrl = null,
        audioUrl = null, time = null, likeCount = null, replyCount = null, replies = emptyList(),
    )
}
