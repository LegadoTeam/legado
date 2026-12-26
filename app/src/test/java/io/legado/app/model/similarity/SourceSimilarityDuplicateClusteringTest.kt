package io.legado.app.model.similarity

import io.legado.app.data.entities.BookSourcePart
import io.legado.app.ui.book.source.filter.SimilarityResultFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSimilarityDuplicateClusteringTest {

    private fun makeItem(
        url: String,
        name: String,
        status: SimilarityFilterStatus = SimilarityFilterStatus.PASSED,
        similarity: Float = 0.90f,
        respondTime: Long = 200L,
        hostKey: String = "",
        fingerprint: Long? = null,
    ): SimilarityFilterItemResult {
        return SimilarityFilterItemResult(
            source = BookSourcePart(
                bookSourceUrl = url,
                bookSourceName = name,
            ),
            status = status,
            similarity = similarity,
            respondTime = respondTime,
            hostKey = hostKey,
            contentFingerprint = fingerprint,
        )
    }

    @Test
    fun `clusters cross-host passed sources by SimHash and keeps highest similarity then fastest`() {
        val baseFp = 0x1234_5678_9ABC_DEF0L
        // Hamming distance 2 from baseFp (bits 0 and 1 flipped)
        val nearFp = baseFp xor 0b11L
        // Hamming distance 12 from baseFp (distinct cluster)
        val distinctFp = baseFp xor 0xFFFL

        val items = listOf(
            makeItem(
                url = "https://site-a.com",
                name = "源A-慢",
                similarity = 0.95f,
                respondTime = 450L,
                hostKey = "site-a.com",
                fingerprint = baseFp,
            ),
            makeItem(
                url = "https://site-b.com",
                name = "源B-最快最高",
                similarity = 0.95f,
                respondTime = 120L,
                hostKey = "site-b.com",
                fingerprint = baseFp,
            ),
            makeItem(
                url = "https://site-c.com",
                name = "源C-近指纹低分",
                similarity = 0.88f,
                respondTime = 80L,
                hostKey = "site-c.com",
                fingerprint = nearFp,
            ),
            makeItem(
                url = "https://site-d.com",
                name = "源D-不同内容",
                similarity = 0.91f,
                respondTime = 150L,
                hostKey = "site-d.com",
                fingerprint = distinctFp,
            ),
            makeItem(
                url = "https://site-e.com",
                name = "源E-假源",
                status = SimilarityFilterStatus.LOW_SIMILARITY,
                similarity = 0.15f,
                respondTime = 90L,
                hostKey = "site-e.com",
                fingerprint = null,
            ),
        )

        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(items)
            .associateBy { it.source.bookSourceUrl }

        val best = clustered.getValue("https://site-b.com")
        assertFalse(best.isDuplicate)
        assertEquals(1, best.duplicateClusterId)
        assertEquals(3, best.duplicateClusterSize)
        assertEquals(DuplicateMatchReason.NONE, best.duplicateMatchReason)
        assertEquals("", best.duplicateHint)

        val dupA = clustered.getValue("https://site-a.com")
        assertTrue(dupA.isDuplicate)
        assertEquals(1, dupA.duplicateClusterId)
        assertEquals(3, dupA.duplicateClusterSize)
        assertEquals(DuplicateMatchReason.CONTENT_FINGERPRINT, dupA.duplicateMatchReason)
        assertEquals("https://site-b.com", dupA.duplicateOfSourceUrl)
        assertTrue(dupA.duplicateHint.contains("内容指纹重复"))
        assertTrue(dupA.duplicateHint.contains("源B-最快最高"))

        val dupC = clustered.getValue("https://site-c.com")
        assertTrue(dupC.isDuplicate)
        assertEquals(1, dupC.duplicateClusterId)
        assertEquals(3, dupC.duplicateClusterSize)
        assertEquals(DuplicateMatchReason.CONTENT_FINGERPRINT, dupC.duplicateMatchReason)

        val distinct = clustered.getValue("https://site-d.com")
        assertFalse(distinct.isDuplicate)
        assertEquals(2, distinct.duplicateClusterId)
        assertEquals(1, distinct.duplicateClusterSize)
        assertEquals("", distinct.duplicateHint)

        val fake = clustered.getValue("https://site-e.com")
        assertFalse(fake.isDuplicate)
        assertEquals(0, fake.duplicateClusterId)
        assertEquals(0, fake.duplicateClusterSize)

        // 验证预览三分组：保留 / 禁用·重复 / 删除·不符
        val allClustered = clustered.values.toList()
        assertEquals(2, allClustered.count { SimilarityResultFilter.RECOMMEND_KEEP.matches(it) })
        assertEquals(2, allClustered.count { SimilarityResultFilter.RECOMMEND_DISABLE.matches(it) })
        assertEquals(1, allClustered.count { SimilarityResultFilter.RECOMMEND_DELETE.matches(it) })
    }

    @Test
    fun `marks content and host match as CONTENT_AND_HOST and falls back to SAME_HOST when fingerprint missing`() {
        val fp = 0x55AA_55AA_55AA_55AAL
        val items = listOf(
            makeItem(
                url = "https://same.example/1",
                name = "主源",
                similarity = 0.96f,
                respondTime = 100L,
                hostKey = "same.example",
                fingerprint = fp,
            ),
            makeItem(
                url = "https://same.example/2",
                name = "同域名同内容",
                similarity = 0.94f,
                respondTime = 150L,
                hostKey = "same.example",
                fingerprint = fp xor 0b1L,
            ),
            makeItem(
                url = "https://same.example/3",
                name = "同域名无指纹",
                similarity = 0.85f,
                respondTime = 200L,
                hostKey = "same.example",
                fingerprint = null,
            ),
        )

        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(items)
            .associateBy { it.source.bookSourceUrl }

        assertEquals(3, clustered.getValue("https://same.example/1").duplicateClusterSize)
        assertEquals(
            DuplicateMatchReason.CONTENT_AND_HOST,
            clustered.getValue("https://same.example/2").duplicateMatchReason,
        )
        assertEquals(
            DuplicateMatchReason.SAME_HOST,
            clustered.getValue("https://same.example/3").duplicateMatchReason,
        )
    }

    @Test
    fun `re-clustering after removing leader promotes next best member in cluster`() {
        val fp = 0x0F0F_0F0F_0F0F_0F0FL
        val initial = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem("https://a.test", "A", similarity = 0.98f, respondTime = 100L, hostKey = "a.test", fingerprint = fp),
                makeItem("https://b.test", "B", similarity = 0.92f, respondTime = 120L, hostKey = "b.test", fingerprint = fp),
                makeItem("https://c.test", "C", similarity = 0.92f, respondTime = 300L, hostKey = "c.test", fingerprint = fp),
            )
        )
        assertTrue(initial.first { it.source.bookSourceUrl == "https://b.test" }.isDuplicate)

        val afterLeaderRemoved = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            initial.filterNot { it.source.bookSourceUrl == "https://a.test" }
        ).associateBy { it.source.bookSourceUrl }

        val promotedB = afterLeaderRemoved.getValue("https://b.test")
        assertFalse(promotedB.isDuplicate)
        assertEquals(2, promotedB.duplicateClusterSize)
        assertEquals("", promotedB.duplicateHint)

        val dupC = afterLeaderRemoved.getValue("https://c.test")
        assertTrue(dupC.isDuplicate)
        assertEquals("https://b.test", dupC.duplicateOfSourceUrl)
        assertTrue(dupC.duplicateHint.contains("B"))
    }
}
