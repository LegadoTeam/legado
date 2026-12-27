package io.legado.app.model.similarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `single split part benchmark matches only corresponding part without aggregating all parts`() {
        val chapters = listOf(
            ChapterCandidate(0, "第6章 启程", "u0"),
            ChapterCandidate(1, "第7章 归途(1/3)", "u1"),
            ChapterCandidate(2, "第7章 归途(2/3)", "u2"),
            ChapterCandidate(3, "第7章 归途(3/3)", "u3"),
            ChapterCandidate(4, "第8章 抵达", "u4"),
        )
        val matched = ChapterTitleMatcher.matchTargetChapters(
            chapters = chapters,
            benchmarkTitle = "第7章 归途(1/3)",
        )
        assertEquals(listOf("u1"), matched.map { it.url })

        val missingPartChapters = listOf(
            ChapterCandidate(0, "第7章 归途(2/3)", "u2"),
            ChapterCandidate(1, "第7章 归途(3/3)", "u3"),
            ChapterCandidate(2, "第15章 归途的尽头", "u15"),
        )
        val missingPart = ChapterTitleMatcher.matchTargetChapters(
            chapters = missingPartChapters,
            benchmarkTitle = "第7章 归途(1/3)",
        )
        assertTrue(missingPart.isEmpty())

        val chineseVsNumeric = listOf(
            ChapterCandidate(0, "第7章 归途(1/2)", "num1"),
            ChapterCandidate(1, "第7章 归途(2/2)", "num2"),
        )
        assertEquals(
            listOf("num2"),
            ChapterTitleMatcher.matchTargetChapters(chineseVsNumeric, "第7章 归途（下）").map { it.url },
        )
    }

    @Test
    fun `full chapter benchmark prefers same chapter number unsplit and never mixes different chapter numbers`() {
        val chaptersWithOtherSplit = listOf(
            ChapterCandidate(0, "第7章 归途", "ch7_full"),
            ChapterCandidate(1, "第12章 归途(1/2)", "ch12_p1"),
            ChapterCandidate(2, "第12章 归途(2/2)", "ch12_p2"),
        )
        val matchedFull = ChapterTitleMatcher.matchTargetChapters(
            chapters = chaptersWithOtherSplit,
            benchmarkTitle = "第7章 归途",
        )
        assertEquals(listOf("ch7_full"), matchedFull.map { it.url })

        val crossChapterSplits = listOf(
            ChapterCandidate(0, "第7章 归途(1/2)", "ch7_p1"),
            ChapterCandidate(1, "第8章 归途(2/2)", "ch8_p2"),
        )
        val matchedSameNumSplit = ChapterTitleMatcher.matchTargetChapters(
            chapters = crossChapterSplits,
            benchmarkTitle = "第7章 归途",
        )
        assertEquals(listOf("ch7_p1"), matchedSameNumSplit.map { it.url })

        val duplicateUnsplit = listOf(
            ChapterCandidate(0, "第7章 归途", "top_latest"),
            ChapterCandidate(1, "第1章 序幕", "c1"),
            ChapterCandidate(20, "第7章 归途", "body_ch7"),
        )
        assertEquals(
            listOf("body_ch7"),
            ChapterTitleMatcher.matchTargetChapters(duplicateUnsplit, "第7章 归途").map { it.url },
        )
    }

    @Test
    fun `number only chapter title clears core title and matches via L3 without fuzzy false hit`() {
        val parsedArabic = ChapterTitleMatcher.parseChapterTitle("第217章")
        val parsedChinese = ChapterTitleMatcher.parseChapterTitle("第二百一十七章")
        assertEquals(217, parsedArabic.chapterNumber)
        assertEquals("", parsedArabic.cleanCoreTitle)
        assertEquals(parsedArabic.toCacheKey(), parsedChinese.toCacheKey())

        val chapters = listOf(
            ChapterCandidate(0, "关于第217章的说明", "note"),
            ChapterCandidate(1, "第217章 归途", "real"),
        )
        assertEquals(
            listOf("real"),
            ChapterTitleMatcher.matchTargetChapters(chapters, "第217章").map { it.url },
        )
    }

    @Test
    fun `selectCandidateBooks prioritizes exact author match over partial matches`() {
        data class FakeSearchBook(val name: String, val author: String)

        val searchBooks = listOf(
            FakeSearchBook("示例小说", "小白兔"),
            FakeSearchBook("示例小说", "白兔君"),
            FakeSearchBook("示例小说", "白兔"),
        )
        val selected = ChapterTitleMatcher.selectCandidateBooks(
            candidates = searchBooks,
            benchmarkBookName = "示例小说",
            benchmarkAuthor = "白兔",
            maxCandidates = 2,
            bookNameSelector = { it.name },
            authorSelector = { it.author },
        )
        assertEquals(listOf("白兔", "小白兔"), selected.map { it.author })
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

    @Test
    fun `fuzzy mismatch on different chapter split falls back to L3 chapter number`() {
        val chapters = listOf(
            ChapterCandidate(0, "第7章 回家(1/2)", "ch7_p1"),
            ChapterCandidate(1, "第7章 回家(2/2)", "ch7_p2"),
            ChapterCandidate(2, "第8章 漫长归途续篇(2/2)", "ch8_p2"),
        )
        val matchResult = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = chapters,
            benchmarkTitle = "第7章 漫长归途(1/2)",
        )
        assertEquals(listOf("ch7_p1"), matchResult.chapters.map { it.url })
        assertFalse(matchResult.granularityMismatch)
    }

    @Test
    fun `flags granularity mismatch between single split part and full chapter`() {
        // 单节基准命中未拆节整章 -> granularityMismatch = true
        val singleVsFull = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(ChapterCandidate(0, "第7章 漫长归途", "ch7_full")),
            benchmarkTitle = "第7章 漫长归途(1/2)",
        )
        assertEquals(listOf("ch7_full"), singleVsFull.chapters.map { it.url })
        assertTrue(singleVsFull.granularityMismatch)

        // 整章基准仅命中残缺单节 (1/2) -> granularityMismatch = true
        val fullVsPartialSplit = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(ChapterCandidate(0, "第7章 漫长归途(1/2)", "ch7_p1")),
            benchmarkTitle = "第7章 漫长归途",
        )
        assertEquals(listOf("ch7_p1"), fullVsPartialSplit.chapters.map { it.url })
        assertTrue(fullVsPartialSplit.granularityMismatch)

        // 整章基准命中完整分节 (1/2)+(2/2) -> granularityMismatch = false
        val fullVsCompleteSplit = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(
                ChapterCandidate(0, "第7章 漫长归途(1/2)", "ch7_p1"),
                ChapterCandidate(1, "第7章 漫长归途(2/2)", "ch7_p2"),
            ),
            benchmarkTitle = "第7章 漫长归途",
        )
        assertEquals(listOf("ch7_p1", "ch7_p2"), fullVsCompleteSplit.chapters.map { it.url })
        assertFalse(fullVsCompleteSplit.granularityMismatch)
    }
}
