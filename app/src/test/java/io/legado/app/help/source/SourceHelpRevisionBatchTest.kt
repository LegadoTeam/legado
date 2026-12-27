package io.legado.app.help.source

import io.legado.app.constant.BookSourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHelpRevisionBatchTest {

    @Test
    fun `disable skips changed missing blank non-text and retained-changed targets inside single transaction`() {
        val dbSources = linkedMapOf(
            "https://same.example" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://same.example",
                enabled = true,
                bookSourceType = BookSourceType.default,
                sourceRevision = "rev-same-1",
            ),
            "https://replaced.example" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://replaced.example",
                enabled = true,
                bookSourceType = BookSourceType.default,
                sourceRevision = "rev-new-B",
            ),
            "https://blank-db.example" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://blank-db.example",
                enabled = true,
                bookSourceType = BookSourceType.default,
                sourceRevision = "",
            ),
            "https://audio.example" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://audio.example",
                enabled = true,
                bookSourceType = BookSourceType.audio,
                sourceRevision = "rev-audio-1",
            ),
            "https://cluster.example/a" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://cluster.example/a",
                enabled = false, // 保留源已被停用
                bookSourceType = BookSourceType.default,
                sourceRevision = "rev-cluster-a",
            ),
            "https://cluster.example/b" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://cluster.example/b",
                enabled = true,
                bookSourceType = BookSourceType.default,
                sourceRevision = "rev-cluster-b",
            ),
        )
        val disabledUrls = mutableListOf<String>()

        val targets = listOf(
            BookSourceRevisionTarget("https://same.example", "rev-same-1"),
            BookSourceRevisionTarget("https://same.example", "rev-same-1"),
            BookSourceRevisionTarget("https://replaced.example", "rev-old-A"),
            BookSourceRevisionTarget("https://missing.example", "rev-missing"),
            BookSourceRevisionTarget("https://blank-expected.example", ""),
            BookSourceRevisionTarget("https://blank-db.example", "rev-any"),
            BookSourceRevisionTarget("https://audio.example", "rev-audio-1"),
            BookSourceRevisionTarget("https://cluster.example/b", "rev-cluster-b"),
        )
        val guards = listOf(
            BookSourceClusterRetentionGuard(
                clusterId = 1,
                guardedTargetUrls = setOf("https://cluster.example/b"),
                retainedSources = listOf(
                    BookSourceRevisionTarget("https://cluster.example/a", "rev-cluster-a")
                ),
            )
        )

        var txCalls = 0
        val result = executeRevisionCheckedDisableCore(
            targets = targets,
            clusterGuards = guards,
            runInTransaction = { block ->
                txCalls++
                block()
            },
            getCurrentSource = { url -> dbSources[url] },
            disableSource = { url -> disabledUrls.add(url) },
        )

        assertEquals(1, txCalls)
        assertEquals(setOf("https://same.example"), result.succeededUrls)
        assertEquals(setOf("https://replaced.example"), result.skippedChangedUrls)
        assertEquals(setOf("https://missing.example"), result.skippedMissingUrls)
        assertEquals(
            setOf("https://blank-expected.example", "https://blank-db.example"),
            result.skippedInvalidRevisionUrls,
        )
        assertEquals(setOf("https://audio.example"), result.skippedNonTextUrls)
        assertEquals(setOf("https://cluster.example/b"), result.skippedRetainedChangedUrls)
        assertEquals(1, result.succeededCount)
        assertEquals(6, result.skippedCount)

        // 仅版本一致、仍为文本源且保留源未变的 same.example 被禁用
        assertEquals(listOf("https://same.example"), disabledUrls)
        assertFalse("https://audio.example" in disabledUrls)
        assertFalse("https://cluster.example/b" in disabledUrls)
        assertTrue("https://replaced.example" in dbSources)
    }

    @Test
    fun `disable succeeds for cluster duplicate when retained source remains enabled text with same revision`() {
        val dbSources = linkedMapOf(
            "https://cluster.example/a" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://cluster.example/a",
                enabled = true,
                bookSourceType = BookSourceType.default,
                sourceRevision = "rev-cluster-a",
            ),
            "https://cluster.example/b" to LiveBookSourceSnapshot(
                bookSourceUrl = "https://cluster.example/b",
                enabled = true,
                bookSourceType = BookSourceType.default,
                sourceRevision = "rev-cluster-b",
            ),
        )
        val disabledUrls = mutableListOf<String>()

        val result = executeRevisionCheckedDisableCore(
            targets = listOf(BookSourceRevisionTarget("https://cluster.example/b", "rev-cluster-b")),
            clusterGuards = listOf(
                BookSourceClusterRetentionGuard(
                    clusterId = 1,
                    guardedTargetUrls = setOf("https://cluster.example/b"),
                    retainedSources = listOf(
                        BookSourceRevisionTarget("https://cluster.example/a", "rev-cluster-a")
                    ),
                )
            ),
            runInTransaction = { it() },
            getCurrentSource = { url -> dbSources[url] },
            disableSource = { url -> disabledUrls.add(url) },
        )

        assertEquals(setOf("https://cluster.example/b"), result.succeededUrls)
        assertEquals(0, result.skippedCount)
        assertEquals(listOf("https://cluster.example/b"), disabledUrls)
    }
}
