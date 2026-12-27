package io.legado.app.model.similarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSimilarityTest {

    private val sampleChapterTitle = "风暴将至，孤城防线的坚守"

    private fun buildBaseBody(): String {
        val paragraphs = listOf(
            "青石河谷中部偏南，是青石河与两条支流交汇的冲积平原。数百年来肥沃的河谷孕育了密布的城镇与商路，也成为各方势力反复争夺的战略咽喉。",
            "白塔城矗立在河流分岔的高地之上，青灰石块筑成的内墙历经多次围城依然坚不可摧，瞭望塔顶端的信号灯火彻夜不息，照亮了外围繁忙的码头与军营。",
            "城主府深处的议事厅里，长桌上铺开着大幅手绘地形地图，标注着北境关隘、东岸渡口以及外敌近三个月调动主力队伍的全部行军路线。",
            "林远将手中的炭笔轻轻放下，目光落在南侧山谷的隘口处，缓缓开口分析对方骑兵补给线的薄弱环节与雨季泥泞道路带来的滞后风险。",
            "周明站在窗边俯瞰校场上整齐列阵的守城士卒，金属甲片在午后阳光下折射出冷冽的银光，每一次迈步都伴随着低沉而富有节奏的震动。",
            "这支耗费数年府库积蓄打造的守备精锐，不仅装备了改良后的连弩与盾牌，更经过了严苛的夜战演练，能够在密集箭雨下稳固阵型。",
            "斥候队长快步推门而入，递上一封火漆尚未完全冷却的密信，汇报边境哨卡在黎明前截获了敌方前锋营地发出的旗语信号与粮草车队清单。",
            "几位老将交换了眼神，他们清楚正面强攻只会陷入漫长消耗，唯有借助山道伏兵打乱对方中军指挥，方能以最小代价确立胜势。",
            "随着号角声在城头响起，传令兵策马奔向四方驻地，工坊区的锻造炉火再次升腾，成箱的羽箭与伤药正源源不断装上马车运往前线。",
            "夜幕降临之时，天际云层翻涌着沉重的雷声，远处地平线上隐约浮现出成片火把，一场决定整个河谷归属的守城之战已然拉开序幕。",
        )
        return buildString {
            appendLine("第217章 风暴将至，孤城防线的坚守")
            // 组合 4 组微调变体，确保 3-gram 多样且总有效字数接近 3000 字
            val stages = listOf("拂晓", "正午", "黄昏", "子夜")
            val flanks = listOf("左翼", "右翼", "中军", "后卫")
            for (round in stages.indices) {
                for ((idx, p) in paragraphs.withIndex()) {
                    appendLine("　　${stages[round]}时分，${flanks[(round + idx) % flanks.size]}防线传来急报：$p")
                }
            }
        }
    }

    @Test
    fun `normalizer strips duplicate title line and keeps clean prose length`() {
        val raw = buildBaseBody()
        val normalized = ContentNormalizer.normalize(raw, sampleChapterTitle)
        assertTrue("Expected cleanLength > 2500, got ${normalized.cleanLength}", normalized.cleanLength > 2500)
        assertTrue(!normalized.cleanText.startsWith("第217章"))
    }

    @Test
    fun `truncating chapter content triggers LENGTH_MISMATCH`() {
        val bench = ContentNormalizer.normalize(buildBaseBody(), sampleChapterTitle)
        val shortCandidate = bench.cleanText.take(400)
        val eval = TextSimilarity.evaluate(bench.cleanText, shortCandidate)
        assertEquals(SimilarityFilterStatus.LENGTH_MISMATCH, eval.status)
        assertTrue(eval.lengthRatio < 0.25f)
        assertNull(eval.contentFingerprint)
    }

    @Test
    fun `adding head and tail ads still passes with high similarity`() {
        val raw = buildBaseBody()
        val withAds = buildString {
            appendLine("天才一秒记住本站域名 https://example.com 无弹窗免费阅读全文")
            appendLine(raw)
            appendLine("PS：求月票求订阅求推荐票！")
            appendLine("本章未完，请点击下一页继续阅读")
        }
        val bench = ContentNormalizer.normalize(raw, sampleChapterTitle)
        val cand = ContentNormalizer.normalize(withAds, sampleChapterTitle)
        val eval = TextSimilarity.evaluate(bench.cleanText, cand.cleanText)
        assertEquals(SimilarityFilterStatus.PASSED, eval.status)
        assertTrue("Expected score > 0.85, got ${eval.similarity}", eval.similarity > 0.85f)
    }

    @Test
    fun `five percent random anti-piracy char replacement passes under 3-gram 0_65 threshold`() {
        val bench = ContentNormalizer.normalize(buildBaseBody(), sampleChapterTitle)
        val chars = bench.cleanText.toCharArray()
        // 稳定替换 5%（每 20 字替换 1 字）
        for (i in chars.indices step 20) {
            chars[i] = '甲'
        }
        val eval = TextSimilarity.evaluate(bench.cleanText, String(chars))
        assertEquals(SimilarityFilterStatus.PASSED, eval.status)
        assertTrue("Expected score > 0.65, got ${eval.similarity}", eval.similarity > 0.65f)
    }

    @Test
    fun `ten percent random char replacement sits near 3-gram boundary and passes if threshold lowered`() {
        val bench = ContentNormalizer.normalize(buildBaseBody(), sampleChapterTitle)
        val chars = bench.cleanText.toCharArray()
        for (i in chars.indices step 10) {
            chars[i] = '乙'
        }
        val defaultEval = TextSimilarity.evaluate(bench.cleanText, String(chars), minSimilarity = 0.65f)
        assertTrue(
            "Expected 10% replacement 3-gram score in [0.55, 0.72], got ${defaultEval.similarity}",
            defaultEval.similarity in 0.55f..0.72f,
        )
        val relaxedEval = TextSimilarity.evaluate(bench.cleanText, String(chars), minSimilarity = 0.55f)
        assertEquals(SimilarityFilterStatus.PASSED, relaxedEval.status)
    }

    @Test
    fun `unrelated content of similar length triggers LOW_SIMILARITY`() {
        val bench = ContentNormalizer.normalize(buildBaseBody(), sampleChapterTitle)
        val fake = buildString {
            repeat(bench.cleanLength / 18 + 1) { i ->
                append("青云宗外门演武场灵气翻涌剑气纵横长老宣布大比开始第${i}轮")
            }
        }.take(bench.cleanLength)
        val eval = TextSimilarity.evaluate(bench.cleanText, fake)
        assertEquals(SimilarityFilterStatus.LOW_SIMILARITY, eval.status)
        assertTrue("Expected score < 0.20, got ${eval.similarity}", eval.similarity < 0.20f)
        // 低分结果也保留 64-bit SimHash 指纹，避免放宽阈值后增量升格通过时缺失指纹导致聚类偏差
        assertNotNull(eval.contentFingerprint)
    }

    @Test
    fun `traditional chinese copy matches simplified benchmark after normalization`() {
        val traditional = "青石河谷中部偏南，是青石河與兩條支流交匯的沖積平原。先民收復此地後，在原來的遺址上重建城池，並將其定為北境重鎮，命名為白塔城。"
            .repeat(10)
        val target = "青石河谷中部偏南，是青石河与两条支流交汇的冲积平原。先民收复此地后，在原来的遗址上重建城池，并将其定为北境重镇，命名为白塔城。"
            .repeat(10)
        val bench = ContentNormalizer.normalize(target)
        val cand = ContentNormalizer.normalize(traditional)
        val eval = TextSimilarity.evaluate(bench.cleanText, cand.cleanText)
        assertEquals(SimilarityFilterStatus.PASSED, eval.status)
        assertTrue("Expected score >= 0.95, got ${eval.similarity}", eval.similarity >= 0.95f)
    }

    @Test
    fun `simhash64 uses full 64-bit space and separates unrelated text`() {
        val bench = ContentNormalizer.normalize(buildBaseBody(), sampleChapterTitle)
        val fp1 = TextSimilarity.computeSimHash64(bench.cleanText)
        val slightlyModified = bench.cleanText.dropLast(15)
        val fp2 = TextSimilarity.computeSimHash64(slightlyModified)
        val unrelated = "完全不同的科幻星际战舰跃迁曲率引擎量子通信舰队司令部".repeat(120)
        val fp3 = TextSimilarity.computeSimHash64(unrelated)

        // 验证高 32 位非全 0 且非全 1（非 32-bit hashCode 退化）
        val high32 = (fp1 ushr 32).toInt()
        assertNotEquals(0, high32)
        assertNotEquals(-1, high32)
        assertTrue(TextSimilarity.hammingDistance(fp1, fp2) <= 3)
        assertTrue(TextSimilarity.hammingDistance(fp1, fp3) > 8)
    }

    @Test
    fun `incremental reclassify triggers recheck when tightened thresholds fail previously passed source`() {
        // 收紧相似度阈值：原 PASSED(0.70) 在新阈值 0.80 下应返回 null 触发重查（避免漏掉上次提前返回时未检查的 95% 同名候选）
        assertNull(
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.PASSED,
                candidateCleanLength = 3000,
                lengthRatio = 1.0f,
                similarity = 0.70f,
                minLengthRatio = 0.5f,
                maxLengthRatio = 2.0f,
                minSimilarity = 0.80f,
            ),
        )
        // 原 PASSED(0.95) 在新阈值 0.80 下仍满足条件，可直接复用缓存
        assertEquals(
            SimilarityFilterStatus.PASSED,
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.PASSED,
                candidateCleanLength = 3000,
                lengthRatio = 1.0f,
                similarity = 0.95f,
                minLengthRatio = 0.5f,
                maxLengthRatio = 2.0f,
                minSimilarity = 0.80f,
            ),
        )
        // 原 LOW_SIMILARITY(0.70) 在放宽后的阈值 0.65 下可离线升格为 PASSED
        assertEquals(
            SimilarityFilterStatus.PASSED,
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.LOW_SIMILARITY,
                candidateCleanLength = 3000,
                lengthRatio = 1.0f,
                similarity = 0.70f,
                minLengthRatio = 0.5f,
                maxLengthRatio = 2.0f,
                minSimilarity = 0.65f,
            ),
        )
        // 放宽字数比阈值：原 LENGTH_MISMATCH(0.40) 在新下限 0.30 下未算过相似度，应返回 null 触发重抓
        assertNull(
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.LENGTH_MISMATCH,
                candidateCleanLength = 1200,
                lengthRatio = 0.40f,
                similarity = 0f,
                minLengthRatio = 0.30f,
                maxLengthRatio = 2.0f,
                minSimilarity = 0.65f,
            ),
        )
        // 网络异常总是返回 null 重新抓取
        assertNull(
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.NETWORK_OR_ERROR,
                candidateCleanLength = 0,
                lengthRatio = 0f,
                similarity = 0f,
                minLengthRatio = 0.5f,
                maxLengthRatio = 2.0f,
                minSimilarity = 0.65f,
            ),
        )
        // 低分记录缺少指纹（旧缓存）时，放宽阈值升格为 PASSED 必须返回 null 重新抓取补算指纹
        assertNull(
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.LOW_SIMILARITY,
                candidateCleanLength = 3000,
                lengthRatio = 1.0f,
                similarity = 0.76f,
                minLengthRatio = 0.5f,
                maxLengthRatio = 2.0f,
                minSimilarity = 0.65f,
                hasContentFingerprint = false,
            ),
        )
        // 多候选来源在阈值不变时可复用缓存，阈值变更（如上限 1.1 -> 2.0）时必须返回 null 重查
        assertEquals(
            SimilarityFilterStatus.LENGTH_MISMATCH,
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.LENGTH_MISMATCH,
                candidateCleanLength = 3000,
                lengthRatio = 3.0f,
                similarity = 0f,
                minLengthRatio = 0.5f,
                maxLengthRatio = 1.1f,
                minSimilarity = 0.65f,
                hasMultipleCandidates = true,
                evaluatedMinLengthRatio = 0.5f,
                evaluatedMaxLengthRatio = 1.1f,
                evaluatedMinSimilarity = 0.65f,
            ),
        )
        assertNull(
            TextSimilarity.reclassifyWithThresholds(
                cachedStatus = SimilarityFilterStatus.LENGTH_MISMATCH,
                candidateCleanLength = 3000,
                lengthRatio = 3.0f,
                similarity = 0f,
                minLengthRatio = 0.5f,
                maxLengthRatio = 2.0f,
                minSimilarity = 0.65f,
                hasMultipleCandidates = true,
                evaluatedMinLengthRatio = 0.5f,
                evaluatedMaxLengthRatio = 1.1f,
                evaluatedMinSimilarity = 0.65f,
            ),
        )
    }

    @Test
    fun `benchmarkHash distinguishes chapter number and split part while matching equivalent titles`() {
        val body = buildBaseBody()
        val ch1 = SimilarityFilterBenchmark(
            bookName = "示例长篇小说",
            chapterTitle = "第1章 归途",
            rawContent = body,
            concurrency = 4,
        )
        val ch2 = SimilarityFilterBenchmark(
            bookName = "示例长篇小说",
            chapterTitle = "第2章 归途",
            rawContent = body,
            concurrency = 4,
        )
        val ch2Equivalent = SimilarityFilterBenchmark(
            bookName = "示例长篇小说",
            chapterTitle = "第二章 归途（求月票）",
            rawContent = body,
            concurrency = 4,
        )
        val ch2Part1 = SimilarityFilterBenchmark(
            bookName = "示例长篇小说",
            chapterTitle = "第2章 归途(1/3)",
            rawContent = body,
            concurrency = 4,
        )
        val ch2Part2 = SimilarityFilterBenchmark(
            bookName = "示例长篇小说",
            chapterTitle = "第2章 归途(2/3)",
            rawContent = body,
            concurrency = 4,
        )
        assertNotEquals(ch1.benchmarkHash, ch2.benchmarkHash)
        assertEquals(ch2.benchmarkHash, ch2Equivalent.benchmarkHash)
        assertNotEquals(ch2.benchmarkHash, ch2Part1.benchmarkHash)
        assertNotEquals(ch2Part1.benchmarkHash, ch2Part2.benchmarkHash)
    }

    @Test
    fun `validateBenchmarkInputs rejects unmatchable titles and accepts valid inputs`() {
        val validBody = buildBaseBody()
        assertEquals(
            BenchmarkValidationError.INVALID_BOOK_NAME,
            validateBenchmarkInputs("《》！？---", "第2章 归途", validBody),
        )
        assertEquals(
            BenchmarkValidationError.INVALID_CHAPTER_TITLE,
            validateBenchmarkInputs("示例小说", "（求月票）", validBody),
        )
        assertEquals(
            BenchmarkValidationError.INVALID_CHAPTER_TITLE,
            validateBenchmarkInputs("示例小说", "(1/2)", validBody),
        )
        assertEquals(
            BenchmarkValidationError.CONTENT_TOO_SHORT,
            validateBenchmarkInputs("示例小说", "第2章 归途", "太短了"),
        )
        assertNull(validateBenchmarkInputs("1984", "第217章", validBody))
        assertNull(validateBenchmarkInputs("示例小说", "归途", validBody))
    }

    @Test
    fun `benchmarkHash incorporates normalizedAuthor`() {
        val withoutAuthor = TextSimilarity.computeBenchmarkHash(
            normalizedBookName = "示例长篇小说",
            normalizedChapterTitle = "风暴将至孤城防线的坚守",
            cleanContent = "正文样本内容",
            normalizedAuthor = "",
        )
        val withAuthor = TextSimilarity.computeBenchmarkHash(
            normalizedBookName = "示例长篇小说",
            normalizedChapterTitle = "风暴将至孤城防线的坚守",
            cleanContent = "正文样本内容",
            normalizedAuthor = "示例作者",
        )
        assertNotEquals(withoutAuthor, withAuthor)
    }

    @Test
    fun `benchmarkHash invalidates cache when actual search keyword changes`() {
        val body = buildBaseBody()
        val plain = SimilarityFilterBenchmark(
            bookName = "青石河谷纪事",
            chapterTitle = "第2章 归途",
            rawContent = body,
            concurrency = 4,
        )
        val padded = SimilarityFilterBenchmark(
            bookName = "  青石河谷纪事  ",
            chapterTitle = "第2章 归途",
            rawContent = body,
            concurrency = 4,
        )
        val bracketed = SimilarityFilterBenchmark(
            bookName = "《青石河谷纪事》",
            chapterTitle = "第2章 归途",
            rawContent = body,
            concurrency = 4,
        )
        val traditional = SimilarityFilterBenchmark(
            bookName = "青石河谷紀事",
            chapterTitle = "第2章 归途",
            rawContent = body,
            concurrency = 4,
        )
        assertEquals(plain.benchmarkHash, padded.benchmarkHash)
        assertNotEquals(plain.benchmarkHash, bracketed.benchmarkHash)
        assertNotEquals(plain.benchmarkHash, traditional.benchmarkHash)
    }

    @Test
    fun `aggregateChapterParts flags ad-only split part as missing while leaving complete or single-chapter untouched`() {
        val part1Text = "青石河谷中部偏南是青石河与两条支流交汇的冲积平原肥沃河谷孕育了密布城镇与商路".repeat(8)
        val part2Text = "白塔城矗立在河流分岔的高地之上青灰石块筑成的内墙历经多次围城依然坚不可摧".repeat(8)

        // 两节目录齐全，但第二节清洗后仅含「请记住本站域名」广告 -> 视作缺节
        val adOnlySecond = ContentNormalizer.aggregateChapterParts(
            parts = listOf(
                "第2章 归途(1/2)" to part1Text,
                "第2章 归途(2/2)" to "请记住本站域名",
            ),
            toSimplified = { it },
        )
        assertTrue(adOnlySecond.hasEmptySplitPart)
        assertEquals(listOf("第2章 归途(2/2)"), adOnlySecond.emptyCleanPartTitles)
        assertEquals(1, adOnlySecond.nonEmptyPartCount)
        assertEquals(2, adOnlySecond.totalPartCount)
        assertEquals(part1Text.length, adOnlySecond.combinedClean.length)
        assertTrue(adOnlySecond.matchedChapterTitle.contains("第2章 归途(1/2)"))
        assertTrue(adOnlySecond.matchedChapterTitle.contains("缺节"))
        assertFalse(adOnlySecond.matchedChapterTitle == "第2章 归途(1/2) + 第2章 归途(2/2)")

        // 两节均含有效正文 -> 不标记缺节
        val completeTwo = ContentNormalizer.aggregateChapterParts(
            parts = listOf(
                "第2章 归途(1/2)" to part1Text,
                "第2章 归途(2/2)" to part2Text,
            ),
            toSimplified = { it },
        )
        assertFalse(completeTwo.hasEmptySplitPart)
        assertTrue(completeTwo.emptyCleanPartTitles.isEmpty())
        assertEquals("第2章 归途(1/2) + 第2章 归途(2/2)", completeTwo.matchedChapterTitle)
        assertEquals(part1Text.length + part2Text.length, completeTwo.combinedClean.length)

        // 单章仅广告或两节全空 -> 不触发「部分缺节」，留给字数比逻辑判 0 字内容不符
        val singleAdOnly = ContentNormalizer.aggregateChapterParts(
            parts = listOf("第2章 归途" to "请记住本站域名"),
            toSimplified = { it },
        )
        assertFalse(singleAdOnly.hasEmptySplitPart)
        assertEquals("", singleAdOnly.combinedClean)

        val bothAdOnly = ContentNormalizer.aggregateChapterParts(
            parts = listOf(
                "第2章 归途(1/2)" to "请记住本站域名",
                "第2章 归途(2/2)" to "最新章节请访问 www.example.com",
            ),
            toSimplified = { it },
        )
        assertFalse(bothAdOnly.hasEmptySplitPart)
        assertEquals("", bothAdOnly.combinedClean)

        // 繁体广告占位行（如「請記住本站域名」）经繁转简判定同样视作清洗后空节
        val traditionalAdSecond = ContentNormalizer.aggregateChapterParts(
            parts = listOf(
                "第2章 归途(1/2)" to part1Text,
                "第2章 归途(2/2)" to "請記住本站域名",
            ),
            toSimplified = { it.replace("請記住", "请记住") },
        )
        assertTrue(traditionalAdSecond.hasEmptySplitPart)
        assertEquals(listOf("第2章 归途(2/2)"), traditionalAdSecond.emptyCleanPartTitles)
    }

    @Test
    fun `pagination prompt before a short final paragraph keeps the split chapter complete`() {
        val split = ContentNormalizer.aggregateChapterParts(
            parts = listOf(
                "第2章 归途(1/2)" to "城门已经关闭。",
                "第2章 归途(2/2)" to "【本章未完，请点击下一页继续阅读】林远转身离去。",
            ),
            toSimplified = { it },
        )
        assertFalse(split.hasEmptySplitPart)
        assertEquals("城门已经关闭林远转身离去", split.combinedClean)
        assertTrue(split.combinedBody.endsWith("林远转身离去。"))
    }

    @Test
    fun `pagination prompt stops at the end of the hint or its closing bracket`() {
        fun clean(text: String) = ContentNormalizer.normalize(text, toSimplified = { it }).cleanText

        assertEquals("雨停了这里很静", clean("雨停了。（本章未完，请点击下一页继续阅读）这里很静。"))
        assertEquals("林远转身离去", clean("本章未完，请点击下一页继续阅读，林远转身离去。"))
        assertEquals("夜深了进入小院", clean("夜深了。本章未完，请点击【下一页】，进入小院。"))
        assertEquals("", clean("本章未完，请点击[下一页]继续阅读"))
        assertEquals("", clean("本章未完，请点击[下一页]继续阅读后面的精彩内容。"))
        assertEquals("林远转身离去", clean("本章未完，请点击【下一页】继续阅读全文。林远转身离去。"))
        assertEquals("", clean("本章未完，请点击下一页继续阅读后面的精彩内容。"))
    }

    @Test
    fun `pagination prompt cleaning strips standalone and inline prompts without losing real prose`() {
        val part1Text = "青石河谷中部偏南是青石河与两条支流交汇的冲积平原肥沃河谷孕育了密布城镇与商路".repeat(8)

        // 整行分页提示必须彻底清空（不得残余「下一页继续阅读」7 字）
        val standalone = ContentNormalizer.normalize(
            "本章未完，请点击下一页继续阅读",
            toSimplified = { it },
        )
        assertEquals("", standalone.cleanText)
        assertEquals("", standalone.bodyWithoutTitle)

        val bracketed = ContentNormalizer.normalize(
            "（本章未完，请点击下一页继续阅读！）",
            toSimplified = { it },
        )
        assertEquals("", bracketed.cleanText)

        val traditional = ContentNormalizer.normalize(
            "本章未完，請點擊下一頁繼續閱讀",
            toSimplified = {
                it.replace("請點擊下一頁繼續閱讀", "请点击下一页继续阅读")
            },
        )
        assertEquals("", traditional.cleanText)

        // 同一行含真正正文 + 尾随分页提示：仅剔除完整分页提示，保留正文
        val inlineTrailing = ContentNormalizer.normalize(
            "青石河谷夜色渐深，守军仍在城头警戒。本章未完，请点击下一页继续阅读！",
            toSimplified = { it },
        )
        assertEquals("青石河谷夜色渐深守军仍在城头警戒", inlineTrailing.cleanText)
        assertFalse(inlineTrailing.bodyWithoutTitle.contains("下一页"))
        assertFalse(inlineTrailing.bodyWithoutTitle.contains("继续阅读"))

        // 同一行前后均有真正正文，中间夹分页提示：前后正文均保留
        val inlineMiddle = ContentNormalizer.normalize(
            "青石河谷夜色渐深。本章未完，请点击下一页继续阅读。林远转身离去。",
            toSimplified = { it },
        )
        assertEquals("青石河谷夜色渐深林远转身离去", inlineMiddle.cleanText)

        // 简繁混排行内分页提示同样完整剥除并保留正文
        val inlineMixedTrad = ContentNormalizer.normalize(
            "青石河谷夜色渐深。本章未完，请点击下一頁繼續閱讀",
            toSimplified = { it.replace("下一頁繼續閱讀", "下一页继续阅读") },
        )
        assertEquals("青石河谷夜色渐深", inlineMixedTrad.cleanText)

        // 非分页提示的正常对话不得误删
        val realProse = ContentNormalizer.normalize(
            "林远说道：本章未完，请大家明日再来。",
            toSimplified = { it },
        )
        assertEquals("林远说道本章未完请大家明日再来", realProse.cleanText)

        // 两节目录中第二节仅含「本章未完，请点击下一页继续阅读」必须判定缺节
        val splitPrompt = ContentNormalizer.aggregateChapterParts(
            parts = listOf(
                "第2章 归途(1/2)" to part1Text,
                "第2章 归途(2/2)" to "本章未完，请点击下一页继续阅读",
            ),
            toSimplified = { it },
        )
        assertTrue(splitPrompt.hasEmptySplitPart)
        assertEquals(listOf("第2章 归途(2/2)"), splitPrompt.emptyCleanPartTitles)
        assertEquals(part1Text.length, splitPrompt.combinedClean.length)
    }
}
