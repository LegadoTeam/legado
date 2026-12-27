package io.legado.app.model.similarity

import io.legado.app.data.entities.BookSourcePart
import io.legado.app.ui.book.source.filter.SimilarityResultFilter
import io.legado.app.ui.book.source.filter.computeDuplicateSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对应上游 Issue #1580 审计建议：以脱敏虚构样本对五类场景（正确正文、仅缺段、同章分节、错章、不同站点同正文）
 * 在默认预览参数（minSimilarity=0.65, lengthRatio=0.50..2.00）下统计判定结果与误判数。
 */
class SourceSimilarityLabeledSamplesTest {

    private val chapterTitle = "第217章 风暴将至，孤城防线的坚守"

    private fun buildBenchmarkParagraphs(): List<String> {
        val base = listOf(
            "青石河谷中部偏南，是青石河与两条支流交汇的冲积平原，肥沃河谷孕育了密布城镇与商路。",
            "白塔城矗立在河流分岔的高地之上，青灰石块筑成的内墙历经多次围城依然坚不可摧。",
            "城主府深处的议事厅里，长桌上铺开大幅手绘地形图，标注着北境关隘与东岸渡口。",
            "林远放下手中炭笔，目光落在南侧山谷隘口，分析对方骑兵补给线与泥泞山道风险。",
            "周明站在窗边俯瞰校场上整齐列阵的守城士卒，连弩盾牌在午后阳光下泛着冷光。",
            "斥候队长快步推门而入，递上一封火漆尚未完全冷却的密信，汇报敌方前锋营地动向。",
            "几位老将交换眼神，清楚正面强攻只会陷入漫长消耗，决定借山道伏兵打乱中军指挥。",
            "号角声在城头响起，工坊区锻造炉火升腾，成箱羽箭与伤药源源不断运往前线阵地。",
        )
        val stages = listOf("拂晓", "正午", "黄昏", "子夜")
        val flanks = listOf("左翼", "右翼", "中军", "后卫")
        val result = ArrayList<String>(stages.size * base.size)
        for (sIdx in stages.indices) {
            for (bIdx in base.indices) {
                result.add("${stages[sIdx]}时分，${flanks[(sIdx + bIdx) % flanks.size]}防线回报：${base[bIdx]}")
            }
        }
        return result
    }

    private fun buildBenchmarkText(): String {
        return buildString {
            appendLine(chapterTitle)
            buildBenchmarkParagraphs().forEach { appendLine("　　$it") }
        }
    }

    @Test
    fun `evaluates five labeled categories and reports zero misclassifications on core boundaries`() {
        val benchParagraphs = buildBenchmarkParagraphs()
        val benchRaw = buildBenchmarkText()
        val benchClean = ContentNormalizer.normalize(benchRaw, chapterTitle).cleanText

        // 1. 正确正文（4 例）：原文、含站点头尾广告、繁体版、5% 轻度防盗字替换
        val withAds = buildString {
            appendLine("天才一秒记住本站域名 https://demo.example 无弹窗阅读")
            appendLine(benchRaw)
            appendLine("PS：求月票求订阅！")
        }
        val mildOcrChars = benchClean.toCharArray().also { chars ->
            for (i in chars.indices step 20) chars[i] = '甲'
        }
        val traditionalText = benchRaw
            .replace("冲积", "沖積")
            .replace("城镇", "城鎮")
            .replace("围城", "圍城")
            .replace("补给线", "補給線")
            .replace("阵地", "陣地")
        val validSamples = listOf(
            "exact" to benchRaw,
            "with_ads" to withAds,
            "traditional" to traditionalText,
            "mild_5pct_noise" to String(mildOcrChars),
        )
        val validMisclassified = validSamples.count { (_, raw) ->
            val candClean = ContentNormalizer.normalize(raw, chapterTitle).cleanText
            TextSimilarity.evaluate(benchClean, candClean).status != SimilarityFilterStatus.PASSED
        }
        assertEquals("正确正文不应出现误杀", 0, validMisclassified)

        // 2. 仅缺段（3 例）：仅保留前 35%（明显截断）、缺失后半 55%（字数不足）、缺失约 25% 段落（预览边界样本）
        val truncated35 = benchParagraphs.take((benchParagraphs.size * 0.35).toInt()).joinToString("\n")
        val missingHalf = benchParagraphs.take((benchParagraphs.size * 0.45).toInt()).joinToString("\n")
        val missingQuarter = benchParagraphs.filterIndexed { idx, _ -> idx % 4 != 0 }.joinToString("\n")
        val severeMissing = listOf(truncated35, missingHalf)
        val severeMissingMisclassified = severeMissing.count { raw ->
            val candClean = ContentNormalizer.normalize(raw, chapterTitle).cleanText
            TextSimilarity.evaluate(benchClean, candClean).status != SimilarityFilterStatus.LENGTH_MISMATCH
        }
        assertEquals("严重缺段（<50%字数）应全部判为 LENGTH_MISMATCH", 0, severeMissingMisclassified)

        // 轻度缺段（75%字数）：默认 0.5-2.0 / 0.65 仅作预览参考，验证其长度比与相似度能如实呈现供人工对比
        val quarterEval = TextSimilarity.evaluate(
            benchClean,
            ContentNormalizer.normalize(missingQuarter, chapterTitle).cleanText,
        )
        assertTrue("轻度缺段字数比应在 0.70..0.80 附近，实际 ${quarterEval.lengthRatio}", quarterEval.lengthRatio in 0.68f..0.82f)
        assertTrue("轻度缺段综合分应明显低于完整正文（<0.92），实际 ${quarterEval.similarity}", quarterEval.similarity < 0.92f)

        // 3. 同章分节（3 例）：完整分节合并、单节对单节、单节基准遇整章目录（标粒度不匹配转待复核）
        val splitFullMatch = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(
                ChapterCandidate(0, "第217章 风暴将至，孤城防线的坚守(1/2)", "p1"),
                ChapterCandidate(1, "第217章 风暴将至，孤城防线的坚守(2/2)", "p2"),
            ),
            benchmarkTitle = chapterTitle,
        )
        val splitSingleMatch = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(
                ChapterCandidate(0, "第217章 风暴将至，孤城防线的坚守(1/2)", "p1"),
                ChapterCandidate(1, "第217章 风暴将至，孤城防线的坚守(2/2)", "p2"),
            ),
            benchmarkTitle = "第217章 风暴将至，孤城防线的坚守(1/2)",
        )
        val singleVsUnsplit = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(
                ChapterCandidate(0, "第217章 风暴将至，孤城防线的坚守", "full"),
            ),
            benchmarkTitle = "第217章 风暴将至，孤城防线的坚守(1/2)",
        )
        assertEquals(listOf("p1", "p2"), splitFullMatch.chapters.map { it.url })
        assertFalse(splitFullMatch.granularityMismatch)
        assertEquals(listOf("p1"), splitSingleMatch.chapters.map { it.url })
        assertFalse(splitSingleMatch.granularityMismatch)
        assertEquals(listOf("full"), singleVsUnsplit.chapters.map { it.url })
        assertTrue("单节基准遇未拆节整章应标记 granularityMismatch 保留待复核", singleVsUnsplit.granularityMismatch)

        // 明确缺节（整章仅命中 (1/2)）与总节数不一致（(2/2) 对三节）均标记 granularityMismatch 转待复核
        val incompleteHalf = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(ChapterCandidate(0, "第217章 风暴将至，孤城防线的坚守(1/2)", "only_p1")),
            benchmarkTitle = chapterTitle,
        )
        assertTrue(incompleteHalf.granularityMismatch)
        assertEquals(GranularityMismatchReason.INCOMPLETE_SPLIT_PARTS, incompleteHalf.granularityMismatchReason)

        val splitTotalMismatch = ChapterTitleMatcher.matchTargetChaptersWithInfo(
            chapters = listOf(
                ChapterCandidate(0, "第217章 风暴将至，孤城防线的坚守(1/3)", "t1"),
                ChapterCandidate(1, "第217章 风暴将至，孤城防线的坚守(2/3)", "t2"),
                ChapterCandidate(2, "第217章 风暴将至，孤城防线的坚守(3/3)", "t3"),
            ),
            benchmarkTitle = "第217章 风暴将至，孤城防线的坚守(2/2)",
        )
        assertTrue(splitTotalMismatch.granularityMismatch)
        assertEquals(GranularityMismatchReason.SPLIT_TOTAL_MISMATCH, splitTotalMismatch.granularityMismatchReason)

        // 4. 错章（3 例）：同长度他章、同长度异书内容、反盗版占位公告
        val wrongChapterSameLen = buildString {
            repeat(benchClean.length / 22 + 1) { i ->
                append("东海群岛商船夜航迷雾礁石灯塔水手修正罗盘航向第${i}节")
            }
        }.take(benchClean.length)
        val unrelatedBookSameLen = buildString {
            repeat(benchClean.length / 20 + 1) { i ->
                append("青云宗外门大比灵气翻涌剑气纵横长老宣读名次第${i}轮")
            }
        }.take(benchClean.length)
        val antiPiracyNotice = "本章为防盗章节，请支持正版订阅，两小时后自动替换为正常正文内容。"
        val wrongChapterSamples = listOf(wrongChapterSameLen, unrelatedBookSameLen, antiPiracyNotice)
        val wrongChapterMisclassified = wrongChapterSamples.count { raw ->
            val candClean = ContentNormalizer.normalize(raw, chapterTitle).cleanText
            TextSimilarity.evaluate(benchClean, candClean).status == SimilarityFilterStatus.PASSED
        }
        assertEquals("错章与防盗占位章不得误判为 PASSED", 0, wrongChapterMisclassified)

        // 5. 不同站点同正文（3 例）：三家不同域名均返回同章正文，应全标跨站待复核且自动勾选 0 个
        val evalBench = TextSimilarity.evaluate(benchClean, benchClean)
        val crossSiteItems = listOf("site-a.example", "site-b.example", "site-c.example").mapIndexed { idx, host ->
            SimilarityFilterItemResult(
                source = BookSourcePart(
                    bookSourceUrl = "https://$host",
                    bookSourceName = "独立站$idx",
                    enabled = true,
                ),
                status = evalBench.status,
                similarity = evalBench.similarity,
                respondTime = 100L + idx * 40L,
                hostKey = host,
                contentFingerprint = evalBench.contentFingerprint,
            )
        }
        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(crossSiteItems)
        val crossSiteDups = clustered.filter { it.isDuplicate }
        assertEquals(2, crossSiteDups.size)
        assertTrue(crossSiteDups.all { it.duplicateMatchReason == DuplicateMatchReason.CONTENT_FINGERPRINT })
        assertTrue(crossSiteDups.all { it.duplicateMatchReason.isCrossSiteAdvisory })

        val (autoSelected, dupResult) = computeDuplicateSelection(
            results = clustered,
            currentSelectedUrls = emptySet(),
            bookshelfCounts = emptyMap(),
        )
        assertTrue("不同站点仅单章相同不得被自动勾选", autoSelected.isEmpty())
        assertEquals(2, dupResult.skippedCrossSiteAdvisory)
        assertEquals(2, clustered.count { SimilarityResultFilter.NEEDS_REVIEW.matches(it) })
        assertEquals(0, clustered.count { SimilarityResultFilter.RECOMMEND_DISABLE.matches(it) })
    }
}
