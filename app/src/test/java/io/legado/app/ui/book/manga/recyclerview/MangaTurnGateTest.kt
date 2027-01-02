package io.legado.app.ui.book.manga.recyclerview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTurnGateTest {
    private val gate = MangaTurnGate()
    private val first = MangaTurnAnchor("book", 0, 1, 0, 0, "a")
    private val next = first.copy(index = 1, imageUrl = "b")

    @Test
    fun `长图按图内偏移判断方向，原地不触发`() {
        val middle = first.copy(offset = 1080)
        gate.request(first, middle, false)
        assertEquals(true, gate.consume(middle, true))
        gate.request(middle, first, false)
        assertEquals(false, gate.consume(first, true))
        gate.request(first, first, false)
        assertFalse(gate.hasPending)
    }

    @Test
    fun `章节和图号优先于偏移，反向阅读只反转动效方向`() {
        val end = next.copy(offset = 2000)
        val chapter = first.copy(chapter = 2)
        gate.request(end, chapter, false)
        assertEquals(true, gate.consume(chapter, true))
        gate.request(first.copy(offset = 2000), next, true)
        assertEquals(false, gate.consume(next, true))
        gate.request(next, first, true)
        assertEquals(true, gate.consume(first, true))
    }

    @Test
    fun `加载帧不消耗请求，主图就绪时只触发一次`() {
        gate.request(first, next, false)
        repeat(3) {
            assertNull(gate.consume(next, false))
            assertTrue(gate.hasPending)
        }
        assertEquals(true, gate.consume(next.copy(), true))
        assertFalse(gate.hasPending)
        assertNull(gate.consume(next, true))
    }

    @Test
    fun `目标失效后即使原图恢复也不补播`() {
        for (invalid in listOf(
            null, next.copy(bookUrl = "other"), next.copy(rotation = 1),
            next.copy(imageUrl = "replacement"), next.copy(offset = 20),
            next.copy(index = 3), next.copy(chapter = 2),
        )) {
            gate.request(first, next, false)
            assertNull(gate.consume(invalid, false))
            assertFalse(gate.hasPending)
            assertNull(gate.consume(next, true))
        }
    }

    @Test
    fun `分隔项和无效跳转不能创建请求`() {
        for (target in listOf(
            null, next.copy(imageUrl = null), next.copy(bookUrl = "other"),
            next.copy(rotation = 1), first.copy(imageUrl = "other", offset = 100),
        )) {
            gate.request(first, target, false)
            assertFalse(gate.hasPending)
        }
        gate.request(null, next, false)
        assertFalse(gate.hasPending)
    }

    @Test
    fun `连续翻页看净位移，返回起点不触发`() {
        val last = next.copy(index = 2, imageUrl = "c")
        gate.request(first, last, false)
        gate.request(last, next, false)
        assertEquals(true, gate.consume(next, true))
        gate.request(next, first, false)
        gate.request(first, next, false)
        assertFalse(gate.hasPending)
    }

    @Test
    fun `取消或中途跳转不能沿用旧起点`() {
        gate.request(first, next, false)
        gate.clear()
        assertNull(gate.consume(next, true))
        gate.request(first, next, false)
        gate.request(next.copy(index = 3), next, false)
        assertEquals(false, gate.consume(next, true))
    }
}
