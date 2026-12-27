package io.legado.app.model.similarity

import io.legado.app.constant.BookSourceType
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.source.LiveBookSourceSnapshot
import io.legado.app.help.source.executeRevisionCheckedDisableCore
import io.legado.app.ui.book.source.filter.SimilarityResultFilter
import io.legado.app.ui.book.source.filter.buildConfirmedBatchActionSnapshot
import io.legado.app.ui.book.source.filter.computeDuplicateSelection
import io.legado.app.ui.book.source.filter.countDepletedEnabledClusters
import io.legado.app.ui.book.source.filter.evaluateDisableConfirmationPreview
import io.legado.app.ui.book.source.filter.isBatchActionSnapshotStillValid
import io.legado.app.ui.book.source.filter.isNeedsManualReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.system.measureTimeMillis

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
        // dupA 与 dupC 为跨站单章相似·待复核，应归入待复核分组而非「通过·重复」
        val allClustered = clustered.values.toList()
        assertEquals(2, allClustered.count { SimilarityResultFilter.RECOMMEND_KEEP.matches(it) })
        assertEquals(0, allClustered.count { SimilarityResultFilter.RECOMMEND_DISABLE.matches(it) })
        assertEquals(1, allClustered.count { SimilarityResultFilter.CONTENT_MISMATCH.matches(it) })
        assertEquals(2, allClustered.count { SimilarityResultFilter.NEEDS_REVIEW.matches(it) })
        assertTrue(isNeedsManualReview(dupA))
        assertTrue(isNeedsManualReview(dupC))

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

    @Test
    fun `same identifier host with different search domains and distant fingerprints only advises review without slower label`() {
        val fpA = 0x0000_0000_0000_0000L
        val fpB = 0x3FFFL // 14 bits flipped -> Hamming distance 14
        assertEquals(14, TextSimilarity.hammingDistance(fpA, fpB))

        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem(
                    url = "https://shared-id.example/a",
                    name = "高分慢源",
                    similarity = 0.96f,
                    respondTime = 200L,
                    hostKey = "search-a.example",
                    fingerprint = fpA,
                ),
                makeItem(
                    url = "https://shared-id.example/b",
                    name = "低分快源",
                    similarity = 0.90f,
                    respondTime = 100L,
                    hostKey = "search-b.example",
                    fingerprint = fpB,
                ),
            )
        )
        val byUrl = clustered.associateBy { it.source.bookSourceUrl }
        val fasterLowerScore = byUrl.getValue("https://shared-id.example/b")

        assertTrue(fasterLowerScore.isDuplicate)
        assertEquals(DuplicateMatchReason.SAME_HOST_ADVISORY, fasterLowerScore.duplicateMatchReason)
        assertTrue(fasterLowerScore.duplicateMatchReason.isAdvisoryReview)
        assertTrue(fasterLowerScore.duplicateHint.contains("待复核"))
        assertTrue(fasterLowerScore.duplicateHint.contains("相似度较低"))
        assertFalse("100ms 源按分数落后时不得被标成较慢: ${fasterLowerScore.duplicateHint}", fasterLowerScore.duplicateHint.contains("较慢"))

        // 分组条件与行内待复核提示一致
        assertEquals(1, clustered.count { SimilarityResultFilter.NEEDS_REVIEW.matches(it) })
        assertEquals(0, clustered.count { SimilarityResultFilter.RECOMMEND_DISABLE.matches(it) })

        // 证据不足时「勾选同站重复源」不得勾选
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
    fun `retained source disabled externally blocks duplicate selection raises depleted risk and invalidates snapshot`() {
        val fp = 0x5555_5555_5555_5555L
        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem("https://same.test/a", "A", similarity = 0.98f, respondTime = 100L, hostKey = "same.test", fingerprint = fp, sourceRevision = "rev-a"),
                makeItem("https://same.test/b", "B", similarity = 0.95f, respondTime = 200L, hostKey = "same.test", fingerprint = fp, sourceRevision = "rev-b"),
            )
        )
        val sessionState = SimilarityFilterSessionState(
            sessionId = 99L,
            running = false,
            finished = true,
            results = clustered,
            stateVersion = 1L,
        )

        // 对照组：A 仍启用 -> 可勾选 B，风险计数 0，快照有效，并携带对 A 的保留源守卫
        val liveControl = mapOf(
            "https://same.test/a" to LiveBookSourceSnapshot("https://same.test/a", true, BookSourceType.default, "rev-a"),
            "https://same.test/b" to LiveBookSourceSnapshot("https://same.test/b", true, BookSourceType.default, "rev-b"),
        )
        val (selectedControl, resControl) = computeDuplicateSelection(clustered, emptySet(), emptyMap(), liveControl)
        assertEquals(setOf("https://same.test/b"), selectedControl)
        assertEquals(1, resControl.added)
        assertEquals(0, countDepletedEnabledClusters(clustered, selectedControl, liveControl))
        val snapshot = buildConfirmedBatchActionSnapshot(sessionState, selectedControl)!!
        assertEquals(1, snapshot.clusterGuards.size)
        assertEquals(listOf("https://same.test/a"), snapshot.clusterGuards.single().retainedSources.map { it.bookSourceUrl })
        assertTrue(isBatchActionSnapshotStillValid(snapshot, sessionState, selectedControl, liveControl))

        // 变化组：A 在书源管理里被停用 -> 不得勾选 B，风险计数为 1，预检不可执行，快照失效
        val liveDisabledA = mapOf(
            "https://same.test/a" to LiveBookSourceSnapshot("https://same.test/a", false, BookSourceType.default, "rev-a"),
            "https://same.test/b" to LiveBookSourceSnapshot("https://same.test/b", true, BookSourceType.default, "rev-b"),
        )
        val (selectedChanged, resChanged) = computeDuplicateSelection(clustered, emptySet(), emptyMap(), liveDisabledA)
        assertTrue(selectedChanged.isEmpty())
        assertEquals(0, resChanged.added)
        assertEquals(1, resChanged.skippedRetainedChanged)
        assertEquals(1, countDepletedEnabledClusters(clustered, setOf("https://same.test/b"), liveDisabledA))
        assertFalse(isBatchActionSnapshotStillValid(snapshot, sessionState, setOf("https://same.test/b"), liveDisabledA))

        val preview = evaluateDisableConfirmationPreview(sessionState, setOf("https://same.test/b"), liveDisabledA)!!
        assertEquals(1, preview.depletedClusterCount)
        assertEquals(1, preview.retainedChangedClusterCount)
        assertEquals(0, preview.actionableTargetCount)
    }

    @Test
    fun `non-text source is excluded from batch snapshot and duplicate selection`() {
        val nonTextItem = SimilarityFilterItemResult(
            source = BookSourcePart(
                bookSourceUrl = "https://audio.test/1",
                bookSourceName = "听书源",
                enabled = true,
                bookSourceType = BookSourceType.audio,
                sourceRevision = "rev-audio",
            ),
            status = SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH,
        )
        val textItem = makeItem("https://text.test/1", "文本源", status = SimilarityFilterStatus.LOW_SIMILARITY)
        val state = SimilarityFilterSessionState(
            sessionId = 7L,
            running = false,
            finished = true,
            results = listOf(nonTextItem, textItem),
            stateVersion = 1L,
        )
        val snapshot = buildConfirmedBatchActionSnapshot(
            state,
            setOf("https://audio.test/1", "https://text.test/1"),
        )!!
        assertEquals(setOf("https://text.test/1"), snapshot.targetUrls)
    }

    @Test
    fun `four primary preview groups partition passed login sources without double counting`() {
        val fp = 0x7777_7777_7777_7777L
        val items = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                SimilarityFilterItemResult(
                    source = BookSourcePart(
                        bookSourceUrl = "https://login-pass.example",
                        bookSourceName = "通过需登录源",
                        enabled = true,
                        hasLoginUrl = true,
                    ),
                    status = SimilarityFilterStatus.PASSED,
                    similarity = 0.96f,
                    respondTime = 100L,
                    hostKey = "login-pass.example",
                    contentFingerprint = fp,
                ),
                makeItem("https://normal-pass.example", "普通通过源", similarity = 0.95f, respondTime = 120L, hostKey = "normal-pass.example", fingerprint = fp xor 0xFFFL),
                makeItem("https://bad.example", "内容不符源", status = SimilarityFilterStatus.LOW_SIMILARITY, similarity = 0.2f),
            )
        )
        val keep = items.count { SimilarityResultFilter.RECOMMEND_KEEP.matches(it) }
        val dup = items.count { SimilarityResultFilter.RECOMMEND_DISABLE.matches(it) }
        val review = items.count { SimilarityResultFilter.NEEDS_REVIEW.matches(it) }
        val mismatch = items.count { SimilarityResultFilter.CONTENT_MISMATCH.matches(it) }

        assertEquals(1, keep)
        assertEquals(0, dup)
        assertEquals(1, review)
        assertEquals(1, mismatch)
        assertEquals(items.size, keep + dup + review + mismatch)
    }

    @Test
    fun `multi-site same content preserves each site's confirmed same-site duplicates and keeps advisory leader badge clean`() {
        val fp1 = 0x1111_2222_3333_4444L
        val fp2 = fp1 xor 0x3FFFL // Hamming 14
        val clustered = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem("https://site-a.example/1", "A1", similarity = 0.99f, respondTime = 100L, hostKey = "site-a.example", fingerprint = fp1),
                makeItem("https://site-b.example/1", "B1", similarity = 0.96f, respondTime = 110L, hostKey = "site-b.example", fingerprint = fp1),
                makeItem("https://site-b.example/2", "B2", similarity = 0.92f, respondTime = 150L, hostKey = "site-b.example", fingerprint = fp1),
                // 同标识域名不同搜索域且指纹远，即使另有独立站 C 与 B_adv 同指纹也不得丢失 SAME_HOST_ADVISORY
                makeItem("https://shared-id.example/a", "ID-A", similarity = 0.97f, respondTime = 200L, hostKey = "search-a.example", fingerprint = fp1),
                makeItem("https://shared-id.example/b", "ID-B", similarity = 0.91f, respondTime = 100L, hostKey = "search-b.example", fingerprint = fp2),
                makeItem("https://other.example/c", "OTHER-C", similarity = 0.88f, respondTime = 140L, hostKey = "other.example", fingerprint = fp2),
            )
        ).associateBy { it.source.bookSourceUrl }

        // site-b 自己的同站重复源 B2 仍应被识别为 CONTENT_AND_HOST，不被 site-a 掩盖
        val b1 = clustered.getValue("https://site-b.example/1")
        val b2 = clustered.getValue("https://site-b.example/2")
        assertFalse(b1.isDuplicate)
        assertEquals(2, b1.confirmedSameSiteClusterSize)
        assertTrue(b2.isDuplicate)
        assertEquals(DuplicateMatchReason.CONTENT_AND_HOST, b2.duplicateMatchReason)
        assertEquals("https://site-b.example/1", b2.duplicateOfSourceUrl)

        // site-a 只有跨站关联、无同站重复，confirmedSameSiteClusterSize 必须为 1
        assertEquals(1, clustered.getValue("https://site-a.example/1").confirmedSameSiteClusterSize)

        // shared-id/b 仍保留 SAME_HOST_ADVISORY（不被 other/c 破坏）
        val idB = clustered.getValue("https://shared-id.example/b")
        assertEquals(DuplicateMatchReason.SAME_HOST_ADVISORY, idB.duplicateMatchReason)
        assertTrue(isNeedsManualReview(idB))
        assertFalse(idB.duplicateHint.contains("较慢"))
    }

    @Test
    fun `newly enabled peer in live DB is guarded in snapshot and independent cross-site source is not blocked by leader`() {
        val fp = 0x3333_4444_5555_6666L
        // 过滤时 A、B 均停用；过滤后用户在库中同时启用 A、B
        val disabledCluster = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem("https://same.test/a", "A", similarity = 0.98f, respondTime = 100L, hostKey = "same.test", fingerprint = fp, enabled = false, sourceRevision = "rev-a"),
                makeItem("https://same.test/b", "B", similarity = 0.95f, respondTime = 150L, hostKey = "same.test", fingerprint = fp, enabled = false, sourceRevision = "rev-b"),
            )
        )
        val stateDisabled = SimilarityFilterSessionState(
            sessionId = 12L,
            running = false,
            finished = true,
            results = disabledCluster,
            stateVersion = 1L,
        )
        val liveBothEnabled = mapOf(
            "https://same.test/a" to LiveBookSourceSnapshot("https://same.test/a", true, BookSourceType.default, "rev-a"),
            "https://same.test/b" to LiveBookSourceSnapshot("https://same.test/b", true, BookSourceType.default, "rev-b"),
        )
        val preview = evaluateDisableConfirmationPreview(stateDisabled, setOf("https://same.test/b"), liveBothEnabled)!!
        assertEquals(0, preview.depletedClusterCount)
        assertEquals(1, preview.snapshot.clusterGuards.size)
        assertEquals(listOf("https://same.test/a"), preview.snapshot.clusterGuards.single().retainedSources.map { it.bookSourceUrl })

        // 两个独立跨站源：手动禁用独立站 B 不受独立站 A 停用阻塞
        val crossSite = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                makeItem("https://site-a.example", "站A", similarity = 0.98f, respondTime = 100L, hostKey = "site-a.example", fingerprint = fp, sourceRevision = "rev-a"),
                makeItem("https://site-b.example", "站B", similarity = 0.95f, respondTime = 120L, hostKey = "site-b.example", fingerprint = fp, sourceRevision = "rev-b"),
            )
        )
        val crossState = SimilarityFilterSessionState(
            sessionId = 13L,
            running = false,
            finished = true,
            results = crossSite,
            stateVersion = 1L,
        )
        val liveSiteADisabled = mapOf(
            "https://site-a.example" to LiveBookSourceSnapshot("https://site-a.example", false, BookSourceType.default, "rev-a"),
            "https://site-b.example" to LiveBookSourceSnapshot("https://site-b.example", true, BookSourceType.default, "rev-b"),
        )
        val crossPreview = evaluateDisableConfirmationPreview(crossState, setOf("https://site-b.example"), liveSiteADisabled)!!
        assertTrue(crossPreview.snapshot.clusterGuards.isEmpty())
        assertEquals(0, crossPreview.retainedChangedClusterCount)
        assertEquals(1, crossPreview.actionableTargetCount)
    }

    @Test
    fun `confirmed actionable snapshot caps write scope even if blocked retained source recovers while dialog is open`() {
        val fp1 = 0x1111_2222_3333_4444L
        val fp2 = 0x5555_6666_7777_8888L
        val results = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                // 聚类 1：A1 为保留源，B1 为同站重复源
                makeItem("https://site1.test/a", "A1", similarity = 0.98f, respondTime = 100L, hostKey = "site1.test", fingerprint = fp1, sourceRevision = "rev-a1"),
                makeItem("https://site1.test/b", "B1", similarity = 0.95f, respondTime = 150L, hostKey = "site1.test", fingerprint = fp1, sourceRevision = "rev-b1"),
                // 聚类 2：A2 为保留源，B2 为同站重复源
                makeItem("https://site2.test/a", "A2", similarity = 0.98f, respondTime = 100L, hostKey = "site2.test", fingerprint = fp2, sourceRevision = "rev-a2"),
                makeItem("https://site2.test/b", "B2", similarity = 0.94f, respondTime = 160L, hostKey = "site2.test", fingerprint = fp2, sourceRevision = "rev-b2"),
                // 独立源 C
                makeItem("https://other.test/c", "C", status = SimilarityFilterStatus.LOW_SIMILARITY, similarity = 0.2f, respondTime = 120L, hostKey = "other.test", sourceRevision = "rev-c"),
            )
        )
        val state = SimilarityFilterSessionState(
            sessionId = 77L,
            running = false,
            finished = true,
            results = results,
            stateVersion = 2L,
        )
        val selected = setOf("https://site1.test/b", "https://site2.test/b", "https://other.test/c")
        // 确认前 A1 已停用，A2 保持启用 -> 预检仅允许操作 B2 与 C，排除 B1
        val liveAtPreview = mapOf(
            "https://site1.test/a" to LiveBookSourceSnapshot("https://site1.test/a", false, BookSourceType.default, "rev-a1"),
            "https://site1.test/b" to LiveBookSourceSnapshot("https://site1.test/b", true, BookSourceType.default, "rev-b1"),
            "https://site2.test/a" to LiveBookSourceSnapshot("https://site2.test/a", true, BookSourceType.default, "rev-a2"),
            "https://site2.test/b" to LiveBookSourceSnapshot("https://site2.test/b", true, BookSourceType.default, "rev-b2"),
            "https://other.test/c" to LiveBookSourceSnapshot("https://other.test/c", true, BookSourceType.default, "rev-c"),
        )
        val preview = evaluateDisableConfirmationPreview(state, selected, liveAtPreview)!!
        assertEquals(2, preview.actionableTargetCount)
        assertEquals(selected, preview.snapshot.targetUrls)
        assertEquals(setOf("https://site2.test/b", "https://other.test/c"), preview.snapshot.actionableTargetUrls)
        assertEquals(setOf("https://site1.test/b"), preview.snapshot.previewExcludedUrls)
        assertEquals(listOf("https://site2.test/b", "https://other.test/c"), preview.snapshot.revisionTargets.map { it.bookSourceUrl })

        // 全选区校验仍须检测完整勾选集合变化
        assertTrue(isBatchActionSnapshotStillValid(preview.snapshot, state, selected))
        assertFalse(isBatchActionSnapshotStillValid(preview.snapshot, state, setOf("https://other.test/c")))

        // 弹窗保持打开期间：A1 被恢复为启用，同时 A2 被停用
        // 预期：不能扩大写入 B1，且事务复查进一步缩减掉 B2，最终仅禁用 C
        val liveAtConfirm = mapOf(
            "https://site1.test/a" to LiveBookSourceSnapshot("https://site1.test/a", true, BookSourceType.default, "rev-a1"),
            "https://site1.test/b" to LiveBookSourceSnapshot("https://site1.test/b", true, BookSourceType.default, "rev-b1"),
            "https://site2.test/a" to LiveBookSourceSnapshot("https://site2.test/a", false, BookSourceType.default, "rev-a2"),
            "https://site2.test/b" to LiveBookSourceSnapshot("https://site2.test/b", true, BookSourceType.default, "rev-b2"),
            "https://other.test/c" to LiveBookSourceSnapshot("https://other.test/c", true, BookSourceType.default, "rev-c"),
        )
        val disabledUrls = mutableListOf<String>()
        val txResult = executeRevisionCheckedDisableCore(
            targets = preview.snapshot.revisionTargets,
            clusterGuards = preview.snapshot.actionableClusterGuards,
            runInTransaction = { it() },
            getCurrentSource = { url -> liveAtConfirm[url] },
            disableSource = { url -> disabledUrls.add(url) },
        )
        assertEquals(listOf("https://other.test/c"), disabledUrls)
        assertEquals(setOf("https://other.test/c"), txResult.succeededUrls)
        assertEquals(setOf("https://site2.test/b"), txResult.skippedRetainedChangedUrls)
        assertFalse("https://site1.test/b" in disabledUrls)
    }

    @Test
    fun `indexed clustering matches brute-force reference on randomized mixed hosts fingerprints and ties`() {
        val rng = Random(20261227L)
        val baseFps = LongArray(15) { rng.nextLong() }
        val items = ArrayList<SimilarityFilterItemResult>(180)
        for (idx in 0 until 180) {
            val hostBucket = idx % 25
            val sourceHost = if (idx % 19 == 0) "" else "site-$hostBucket.example"
            val searchHost = when (idx % 7) {
                0 -> ""
                1 -> "shared-search-${idx % 4}.example"
                2 -> "alt-search-$hostBucket.example"
                else -> sourceHost.ifEmpty { "search-$idx.example" }
            }
            val baseFp = baseFps[idx % baseFps.size]
            val fp: Long? = when (idx % 10) {
                0 -> null
                1, 2 -> baseFp // 精确相同指纹（测试去重平局决胜）
                3 -> baseFp xor (1L shl (idx % 64)) // Hamming 1
                4 -> baseFp xor (1L shl (idx % 32)) xor (1L shl (32 + idx % 32)) // Hamming 2
                5 -> baseFp xor (1L shl 0) xor (1L shl 20) xor (1L shl 45) // Hamming 3
                6 -> baseFp xor (1L shl 0) xor (1L shl 16) xor (1L shl 32) xor (1L shl 48) // Hamming 4 (不匹配)
                else -> rng.nextLong()
            }
            val url = if (sourceHost.isEmpty()) "custom://source-$idx" else "https://$sourceHost/path/$idx"
            items.add(
                makeItem(
                    url = url,
                    name = "源-$idx",
                    similarity = 0.70f + (idx % 30) * 0.01f,
                    respondTime = 50L + (idx % 11) * 20L,
                    hostKey = searchHost,
                    fingerprint = fp,
                    enabled = idx % 4 != 0,
                )
            )
        }

        val actual = SourceSimilarityFilterManager.annotateDuplicatePassedSources(items)
        val reference = bruteForceAnnotateReference(items)

        assertEquals(reference.size, actual.size)
        for (i in reference.indices) {
            assertEquals("Mismatch at index $i (${reference[i].source.bookSourceUrl})", reference[i], actual[i])
        }

        // 同时验证 maxHammingDistance = 4 的回退路径与参考实现完全一致
        val actualDist4 = SourceSimilarityFilterManager.annotateDuplicatePassedSources(items, maxHammingDistance = 4)
        val refDist4 = bruteForceAnnotateReference(items, maxHammingDistance = 4)
        assertEquals(refDist4, actualDist4)
    }

    @Test
    fun `indexed clustering scales to 5000 distinct and 5000 identical items well within budget`() {
        val rng = Random(42L)
        val distinct5000 = List(5000) { idx ->
            makeItem(
                url = "https://site-$idx.example",
                name = "Site $idx",
                similarity = 0.75f + (idx % 25) * 0.01f,
                respondTime = 100L + (idx % 500),
                hostKey = "search-$idx.example",
                fingerprint = rng.nextLong(),
            )
        }
        // 预热 JIT
        SourceSimilarityFilterManager.annotateDuplicatePassedSources(distinct5000.take(80))

        var distinctOut: List<SimilarityFilterItemResult> = emptyList()
        val distinctMs = measureTimeMillis {
            distinctOut = SourceSimilarityFilterManager.annotateDuplicatePassedSources(distinct5000)
        }
        assertEquals(5000, distinctOut.size)
        assertTrue("5000 独立源聚类耗时过长: ${distinctMs}ms", distinctMs < 1_000L)

        // 全同指纹极端场景（5000 个不同站点返回相同单章指纹）同样保持近线性耗时
        val sameFp = 0x1234_5678_9ABC_DEF0L
        val identical5000 = List(5000) { idx ->
            makeItem(
                url = "https://mirror-$idx.example",
                name = "Mirror $idx",
                similarity = 0.90f,
                respondTime = 100L + idx,
                hostKey = "mirror-$idx.example",
                fingerprint = sameFp,
            )
        }
        var identicalOut: List<SimilarityFilterItemResult> = emptyList()
        val identicalMs = measureTimeMillis {
            identicalOut = SourceSimilarityFilterManager.annotateDuplicatePassedSources(identical5000)
        }
        assertEquals(5000, identicalOut.size)
        assertEquals(1, identicalOut.count { !it.isDuplicate })
        assertEquals(4999, identicalOut.count { it.isDuplicate && it.duplicateMatchReason == DuplicateMatchReason.CONTENT_FINGERPRINT })
        assertTrue("5000 同指纹源聚类耗时过长: ${identicalMs}ms", identicalMs < 1_000L)

        // 5000 条共用占位标识域名（如 github.com#0..4999）但 searchHost 各异同样保持近线性耗时
        val sharedPlaceholder5000 = List(5000) { idx ->
            makeItem(
                url = "https://placeholder.example/repo#$idx",
                name = "Placeholder $idx",
                similarity = 0.85f,
                respondTime = 100L + (idx % 200),
                hostKey = "search-host-$idx.example",
                fingerprint = rng.nextLong(),
            )
        }
        val placeholderMs = measureTimeMillis {
            val out = SourceSimilarityFilterManager.annotateDuplicatePassedSources(sharedPlaceholder5000)
            assertEquals(5000, out.size)
        }
        assertTrue("5000 同占位域名不同搜索域聚类耗时过长: ${placeholderMs}ms", placeholderMs < 1_000L)
    }

    private fun bruteForceAnnotateReference(
        items: List<SimilarityFilterItemResult>,
        maxHammingDistance: Int = TextSimilarity.DEFAULT_SIMHASH_MAX_HAMMING_DISTANCE,
    ): List<SimilarityFilterItemResult> {
        data class RefCluster(
            var id: Int,
            val leader: SimilarityFilterItemResult,
            val leaderSourceHost: String,
            val leaderSearchHost: String,
            var confirmedSize: Int = 1,
            var totalSize: Int = 1,
            var absorbed: Boolean = false,
            var parent: RefCluster? = null,
        ) {
            fun root(): RefCluster {
                var c = this
                while (c.parent != null) c = c.parent!!
                return c
            }
        }
        data class RefEntry(
            val item: SimilarityFilterItemResult,
            val cluster: RefCluster,
            val peer: SimilarityFilterItemResult,
            val reason: DuplicateMatchReason,
        )
        fun compatible(a: String, b: String) = a.isEmpty() || b.isEmpty() || a == b
        fun adv(item: SimilarityFilterItemResult, leader: SimilarityFilterItemResult) = when {
            leader.source.enabled && !item.source.enabled -> "已停用"
            leader.similarity > item.similarity -> "相似度较低"
            leader.respondTime < item.respondTime -> "响应较慢"
            else -> ""
        }

        val sorted = items.filter { it.status == SimilarityFilterStatus.PASSED }.sortedWith(
            compareByDescending<SimilarityFilterItemResult> { it.source.enabled }
                .thenByDescending { it.similarity }
                .thenBy { it.respondTime }
                .thenBy { it.source.bookSourceUrl }
        )
        val clusters = ArrayList<RefCluster>()
        val assigned = HashMap<String, RefEntry>()
        for (item in sorted) {
            val url = item.source.bookSourceUrl
            val fp = item.contentFingerprint
            val srcHost = BookSourceUrlNormalizer.extractHttpHost(url).orEmpty()
            val searchHost = item.hostKey
            var matched: RefCluster? = null
            var reason = DuplicateMatchReason.NONE
            if (srcHost.isNotEmpty()) {
                if (fp != null) {
                    var bestDist = maxHammingDistance + 1
                    for (c in clusters) {
                        if (c.leaderSourceHost != srcHost || !compatible(searchHost, c.leaderSearchHost)) continue
                        val lfp = c.leader.contentFingerprint ?: continue
                        val d = TextSimilarity.hammingDistance(fp, lfp)
                        if (d <= maxHammingDistance && d < bestDist) {
                            bestDist = d
                            matched = c
                        }
                    }
                    if (matched != null) reason = DuplicateMatchReason.CONTENT_AND_HOST
                }
                if (matched == null) {
                    matched = clusters.firstOrNull { c ->
                        c.leaderSourceHost == srcHost &&
                            compatible(searchHost, c.leaderSearchHost) &&
                            (fp == null || c.leader.contentFingerprint == null)
                    }
                    if (matched != null) reason = DuplicateMatchReason.SAME_HOST
                }
            }
            if (matched != null) {
                matched.confirmedSize++
                matched.totalSize++
                assigned[url] = RefEntry(item, matched, matched.leader, reason)
            } else {
                val nc = RefCluster(clusters.size + 1, item, srcHost, searchHost)
                clusters.add(nc)
                assigned[url] = RefEntry(item, nc, item, DuplicateMatchReason.NONE)
            }
        }
        for (i in clusters.indices) {
            val c = clusters[i]
            if (c.absorbed || c.confirmedSize != 1) continue
            val fp = c.leader.contentFingerprint
            var earlier: RefCluster? = null
            var reason = DuplicateMatchReason.NONE
            if (fp != null) {
                var bestDist = maxHammingDistance + 1
                for (j in 0 until i) {
                    val e = clusters[j]
                    val efp = e.leader.contentFingerprint ?: continue
                    val d = TextSimilarity.hammingDistance(fp, efp)
                    if (d <= maxHammingDistance && d < bestDist) {
                        bestDist = d
                        earlier = e
                    }
                }
                if (earlier != null) reason = DuplicateMatchReason.CONTENT_FINGERPRINT
            }
            if (earlier == null && c.leaderSourceHost.isNotEmpty()) {
                for (j in 0 until i) {
                    if (clusters[j].leaderSourceHost == c.leaderSourceHost) {
                        earlier = clusters[j]
                        reason = DuplicateMatchReason.SAME_HOST_ADVISORY
                        break
                    }
                }
            }
            if (earlier == null && c.leaderSearchHost.isNotEmpty()) {
                for (j in 0 until i) {
                    if (clusters[j].leaderSearchHost == c.leaderSearchHost) {
                        earlier = clusters[j]
                        reason = DuplicateMatchReason.SHARED_SEARCH_HOST
                        break
                    }
                }
            }
            if (earlier != null) {
                val root = earlier.root()
                c.absorbed = true
                c.parent = root
                root.totalSize++
                assigned[c.leader.source.bookSourceUrl] = RefEntry(c.leader, root, earlier.leader, reason)
            }
        }
        var nextId = 1
        for (c in clusters) if (!c.absorbed) c.id = nextId++
        return items.map { item ->
            val e = if (item.status == SimilarityFilterStatus.PASSED) assigned[item.source.bookSourceUrl] else null
            if (e == null) item else {
                val isDup = e.reason != DuplicateMatchReason.NONE
                val leaderUrl = if (isDup) e.peer.source.bookSourceUrl else ""
                val leaderName = if (isDup) e.peer.source.bookSourceName.ifBlank { leaderUrl } else ""
                val a = if (isDup) adv(e.item, e.peer) else ""
                val hint = when (e.reason) {
                    DuplicateMatchReason.NONE -> ""
                    DuplicateMatchReason.CONTENT_AND_HOST -> if (a.isNotEmpty()) "同站内容重复（$a，保留 $leaderName）" else "同站内容重复（保留 $leaderName）"
                    DuplicateMatchReason.CONTENT_FINGERPRINT -> "跨站单章相似·待复核（代表 $leaderName）"
                    DuplicateMatchReason.SHARED_SEARCH_HOST -> "共用搜索域·待复核（代表 $leaderName）"
                    DuplicateMatchReason.SAME_HOST_ADVISORY -> if (a.isNotEmpty()) "同标识域名·待复核（$a，代表 $leaderName）" else "同标识域名·待复核（代表 $leaderName）"
                    DuplicateMatchReason.SAME_HOST -> if (a.isNotEmpty()) "同站重复（$a，保留 $leaderName）" else "同站重复（保留 $leaderName）"
                }
                item.copy(
                    duplicateHint = hint,
                    isDuplicate = isDup,
                    duplicateClusterId = e.cluster.id,
                    duplicateClusterSize = e.cluster.totalSize,
                    confirmedSameSiteClusterSize = if (e.reason.isAdvisoryReview) 1 else e.cluster.confirmedSize,
                    duplicateMatchReason = e.reason,
                    duplicateOfSourceUrl = leaderUrl,
                    duplicateOfSourceName = leaderName,
                )
            }
        }
    }
}
