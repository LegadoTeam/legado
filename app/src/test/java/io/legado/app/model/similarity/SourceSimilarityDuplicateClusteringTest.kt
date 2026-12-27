package io.legado.app.model.similarity

import io.legado.app.data.entities.BookSourcePart
import io.legado.app.ui.book.source.filter.SimilarityResultFilter
import io.legado.app.ui.book.source.filter.buildConfirmedBatchActionSnapshot
import io.legado.app.ui.book.source.filter.computeDuplicateSelection
import io.legado.app.ui.book.source.filter.countDepletedEnabledClusters
import io.legado.app.ui.book.source.filter.isBatchActionSnapshotStillValid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        enabled: Boolean = true,
        sourceRevision: String = "rev-1",
    ): SimilarityFilterItemResult {
        return SimilarityFilterItemResult(
            source = BookSourcePart(
                bookSourceUrl = url,
                bookSourceName = name,
                enabled = enabled,
                sourceRevision = sourceRevision,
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
        assertTrue(dupA.duplicateMatchReason.isCrossSiteAdvisory)
        assertEquals("https://site-b.com", dupA.duplicateOfSourceUrl)
        assertTrue(dupA.duplicateHint.contains("跨站单章相似"))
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

        // 验证预览分组：通过·保留 / 通过·重复 / 待复核 / 内容不符
        val allClustered = clustered.values.toList()
        assertEquals(2, allClustered.count { SimilarityResultFilter.RECOMMEND_KEEP.matches(it) })
        assertEquals(2, allClustered.count { SimilarityResultFilter.RECOMMEND_DISABLE.matches(it) })
        assertEquals(1, allClustered.count { SimilarityResultFilter.CONTENT_MISMATCH.matches(it) })
        assertEquals(0, allClustered.count { SimilarityResultFilter.NEEDS_REVIEW.matches(it) })

        val reviewItems = listOf(
            makeItem("https://timeout.test", "超时源", status = SimilarityFilterStatus.NETWORK_OR_ERROR),
            makeItem("https://nochapter.test", "缺章源", status = SimilarityFilterStatus.CHAPTER_NOT_FOUND),
            SimilarityFilterItemResult(
                source = BookSourcePart(
                    bookSourceUrl = "https://login.test",
                    bookSourceName = "登录源",
                    hasLoginUrl = true,
                ),
                status = SimilarityFilterStatus.LOW_SIMILARITY,
            ),
        )
        assertEquals(3, reviewItems.count { SimilarityResultFilter.NEEDS_REVIEW.matches(it) })
        assertEquals(0, reviewItems.count { SimilarityResultFilter.CONTENT_MISMATCH.matches(it) })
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

    @Test
    fun `prefers enabled source over faster disabled source as cluster representative`() {
        val fp = 0x1122_3344_5566_7788L
        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem(
                    url = "https://same.test/a",
                    name = "A-已停用更快",
                    similarity = 0.96f,
                    respondTime = 100L,
                    hostKey = "same.test",
                    fingerprint = fp,
                    enabled = false,
                ),
                makeItem(
                    url = "https://same.test/b",
                    name = "B-唯一启用",
                    similarity = 0.96f,
                    respondTime = 200L,
                    hostKey = "same.test",
                    fingerprint = fp,
                    enabled = true,
                ),
            )
        ).associateBy { it.source.bookSourceUrl }

        val leaderB = clustered.getValue("https://same.test/b")
        val dupA = clustered.getValue("https://same.test/a")
        assertFalse(leaderB.isDuplicate)
        assertTrue(dupA.isDuplicate)
        assertEquals("https://same.test/b", dupA.duplicateOfSourceUrl)
    }

    @Test
    fun `marks shared search host across different source hosts as advisory and skips auto selection`() {
        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem(
                    url = "https://site-a.example",
                    name = "站点A",
                    similarity = 0.95f,
                    respondTime = 100L,
                    hostKey = "shared-search.example",
                    fingerprint = null,
                ),
                makeItem(
                    url = "https://site-b.example",
                    name = "站点B",
                    similarity = 0.92f,
                    respondTime = 150L,
                    hostKey = "shared-search.example",
                    fingerprint = null,
                ),
            )
        )
        val byUrl = clustered.associateBy { it.source.bookSourceUrl }
        val dupB = byUrl.getValue("https://site-b.example")
        assertTrue(dupB.isDuplicate)
        assertEquals(DuplicateMatchReason.SHARED_SEARCH_HOST, dupB.duplicateMatchReason)
        assertTrue(dupB.duplicateMatchReason.isCrossSiteAdvisory)

        val (selected, dupResult) = computeDuplicateSelection(
            results = clustered,
            currentSelectedUrls = emptySet(),
            bookshelfCounts = emptyMap(),
        )
        assertTrue(selected.isEmpty())
        assertEquals(0, dupResult.added)
        assertEquals(1, dupResult.skippedCrossSiteAdvisory)
    }

    @Test
    fun `select duplicate sources keeps at least one enabled source unselected when leader was manually selected`() {
        val fp = 0x2233_4455_6677_8899L
        val twoItems = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem("https://same.test/a", "A", similarity = 0.98f, respondTime = 100L, hostKey = "same.test", fingerprint = fp),
                makeItem("https://same.test/b", "B", similarity = 0.95f, respondTime = 200L, hostKey = "same.test", fingerprint = fp),
            )
        )
        // 先手动只勾 A，再点「勾选重复源」不得把 B 也勾上导致整组无可用源
        val (selectedTwo, resultTwo) = computeDuplicateSelection(
            results = twoItems,
            currentSelectedUrls = setOf("https://same.test/a"),
            bookshelfCounts = emptyMap(),
        )
        assertEquals(setOf("https://same.test/a"), selectedTwo)
        assertEquals(0, resultTwo.added)
        assertEquals(1, resultTwo.skippedKeepAvailable)

        // 三源同组时手动勾 A，再点「勾选重复源」只勾最慢的 C，保留次优启用源 B
        val threeItems = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem("https://same.test/a", "A", similarity = 0.98f, respondTime = 100L, hostKey = "same.test", fingerprint = fp),
                makeItem("https://same.test/b", "B", similarity = 0.95f, respondTime = 150L, hostKey = "same.test", fingerprint = fp),
                makeItem("https://same.test/c", "C", similarity = 0.90f, respondTime = 300L, hostKey = "same.test", fingerprint = fp),
            )
        )
        val (selectedThree, resultThree) = computeDuplicateSelection(
            results = threeItems,
            currentSelectedUrls = setOf("https://same.test/a"),
            bookshelfCounts = emptyMap(),
        )
        assertEquals(setOf("https://same.test/a", "https://same.test/c"), selectedThree)
        assertEquals(1, resultThree.added)
        assertEquals(1, resultThree.skippedKeepAvailable)
        assertEquals(0, countDepletedEnabledClusters(threeItems, selectedThree))
        assertEquals(1, countDepletedEnabledClusters(twoItems, setOf("https://same.test/a", "https://same.test/b")))
    }

    @Test
    fun `batch action snapshot rejects execution when selection session or revision changes while dialog is open`() {
        val itemB = makeItem("https://dup-b.test", "B", sourceRevision = "rev-b")
        val itemC = makeItem("https://bad-c.test", "C", status = SimilarityFilterStatus.LOW_SIMILARITY, sourceRevision = "rev-c")
        val initialState = SimilarityFilterSessionState(
            sessionId = 42L,
            running = false,
            finished = true,
            results = listOf(itemB, itemC),
            stateVersion = 3L,
        )
        val snapshot = buildConfirmedBatchActionSnapshot(initialState, setOf("https://bad-c.test"))
        assertNotNull(snapshot)
        assertTrue(isBatchActionSnapshotStillValid(snapshot!!, initialState, setOf("https://bad-c.test")))

        // 书架计数首帧延迟返回后自动补选了 B -> 勾选集合变化，必须拒绝执行并要求重新确认
        assertFalse(
            isBatchActionSnapshotStillValid(
                snapshot = snapshot,
                currentState = initialState,
                currentSelectedUrls = setOf("https://bad-c.test", "https://dup-b.test"),
            )
        )
        // 会话变化或修订号变化也必须拒绝
        assertFalse(
            isBatchActionSnapshotStillValid(
                snapshot = snapshot,
                currentState = initialState.copy(sessionId = 43L),
                currentSelectedUrls = setOf("https://bad-c.test"),
            )
        )
        assertFalse(
            isBatchActionSnapshotStillValid(
                snapshot = snapshot,
                currentState = initialState.copy(
                    results = listOf(itemB, itemC.copy(source = itemC.source.copy(sourceRevision = "rev-c-new")))
                ),
                currentSelectedUrls = setOf("https://bad-c.test"),
            )
        )
    }
}
