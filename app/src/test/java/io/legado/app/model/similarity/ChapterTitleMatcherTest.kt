package io.legado.app.model.similarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterTitleMatcherTest {

    @Test
    fun `matches chapter variants with prefixes punctuation suffixes and offset numbers`() {
        val chapters = listOf(
            ChapterCandidate(0, "第216章 战前会议", "u0"),
            ChapterCandidate(1, "第218章 风暴将至,孤城防线的坚守（求月票）", "u1"),
            ChapterCandidate(2, "第219章 后续发展", "u2"),
        )
        val matched = ChapterTitleMatcher.matchTargetChapters(
            chapters = chapters,
            benchmarkTitle = "风暴将至，孤城防线的坚守",
        )
        assertEquals(1, matched.size)
        assertEquals("u1", matched.first().url)
    }

    @Test
    fun `collects consecutive split chapter parts`() {
        val chapters = listOf(
            ChapterCandidate(0, "第216章 前情提要", "u0"),
            ChapterCandidate(1, "第217章 风暴将至，孤城防线的坚守(1/2)", "u1"),
            ChapterCandidate(2, "第217章 风暴将至，孤城防线的坚守(2/2)", "u2"),
            ChapterCandidate(3, "第218章 下一章", "u3"),
        )
        val matched = ChapterTitleMatcher.matchTargetChapters(
            chapters = chapters,
            benchmarkTitle = "第217章 风暴将至，孤城防线的坚守",
        )
        assertEquals(listOf("u1", "u2"), matched.map { it.url })
    }

    @Test
    fun `handles volume prefix trailing notes before split part and duplicate latest headers`() {
        val parsedVol = ChapterTitleMatcher.parseChapterTitle("第一卷 第217章 风暴将至，孤城防线的坚守")
        assertEquals(217, parsedVol.chapterNumber)
        assertEquals("风暴将至孤城防线的坚守", parsedVol.cleanCoreTitle)

        val parsedSplitWithNote = ChapterTitleMatcher.parseChapterTitle("第217章 风暴将至，孤城防线的坚守(1/2)（求月票）")
        assertEquals(217, parsedSplitWithNote.chapterNumber)
        assertEquals(1, parsedSplitWithNote.splitPartIndex)
        assertEquals(2, parsedSplitWithNote.splitPartTotal)
        assertEquals("风暴将至孤城防线的坚守", parsedSplitWithNote.cleanCoreTitle)

        // 顶部重复“最新章节”含单独一节 (1/2)，正文目录区才是连续的 (1/2) + (2/2)
        val chapters = listOf(
            ChapterCandidate(0, "第217章 风暴将至，孤城防线的坚守(1/2)（求月票）", "top_dup"),
            ChapterCandidate(1, "第一章 序幕", "c1"),
            ChapterCandidate(10, "第217章 风暴将至，孤城防线的坚守(1/2)（求月票）", "real_1"),
            ChapterCandidate(11, "第217章 风暴将至，孤城防线的坚守(2/2)", "real_2"),
        )
        val matched = ChapterTitleMatcher.matchTargetChapters(
            chapters = chapters,
            benchmarkTitle = "风暴将至，孤城防线的坚守",
        )
        assertEquals(listOf("real_1", "real_2"), matched.map { it.url })

        val shangXia = listOf(
            ChapterCandidate(0, "第217章 风暴将至，孤城防线的坚守（上）", "part_1"),
            ChapterCandidate(1, "第217章 风暴将至，孤城防线的坚守（下）", "part_2"),
        )
        val matchedCn = ChapterTitleMatcher.matchTargetChapters(shangXia, "风暴将至，孤城防线的坚守")
        assertEquals(listOf("part_1", "part_2"), matchedCn.map { it.url })
    }

    @Test
    fun `falls back to chapter number only when benchmark specifies number`() {
        val chapters = listOf(
            ChapterCandidate(0, "第216章 风云突变", "u0"),
            ChapterCandidate(1, "第二百一十七章 未知新标题", "u1"),
        )
        val withNum = ChapterTitleMatcher.matchTargetChapters(chapters, "第217章 风暴将至，孤城防线的坚守")
        assertEquals(listOf("u1"), withNum.map { it.url })

        val withoutNum = ChapterTitleMatcher.matchTargetChapters(chapters, "风暴将至，孤城防线的坚守")
        assertTrue(withoutNum.isEmpty())
    }

    @Test
    fun `normalizes http urls fragments and non-http identifiers safely`() {
        assertEquals(
            "https://www.example.com",
            BookSourceUrlNormalizer.normalize("  HTTPS://WWW.EXAMPLE.COM///  "),
        )
        assertEquals(
            "https://www.example.com#tag1",
            BookSourceUrlNormalizer.normalize("https://www.example.com/#tag1"),
        )
        assertEquals(
            "测试源-甲",
            BookSourceUrlNormalizer.normalize("  测试源-甲  "),
        )
        assertEquals(
            "🌙 示例源",
            BookSourceUrlNormalizer.normalize("🌙 示例源"),
        )
        assertEquals(
            "SourceKey#001",
            BookSourceUrlNormalizer.normalize("SourceKey#001"),
        )
        assertEquals(
            "search.example.com",
            BookSourceUrlNormalizer.extractRateLimitHostKey(
                "https://search.example.com/s?q={{key}}",
                "测试源-甲",
            ),
        )
        assertEquals(
            "测试源-甲",
            BookSourceUrlNormalizer.extractRateLimitHostKey(null, "测试源-甲"),
        )
    }
}
