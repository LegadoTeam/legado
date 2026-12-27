package io.legado.app.help.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHelpRevisionBatchTest {

    @Test
    fun `disable skips changed missing and blank revisions inside single transaction`() {
        val dbRevisions = linkedMapOf(
            "https://same.example" to "rev-same-1",
            "https://replaced.example" to "rev-new-B",
            "https://blank-db.example" to "",
        )
        val disabledUrls = mutableListOf<String>()

        val targets = listOf(
            BookSourceRevisionTarget(
                bookSourceUrl = "https://same.example",
                expectedRevision = "rev-same-1",
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://same.example",
                expectedRevision = "rev-same-1",
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://replaced.example",
                expectedRevision = "rev-old-A",
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://missing.example",
                expectedRevision = "rev-missing",
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://blank-expected.example",
                expectedRevision = "",
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://blank-db.example",
                expectedRevision = "rev-any",
            ),
        )

        var txCalls = 0
        val result = executeRevisionCheckedDisableCore(
            targets = targets,
            runInTransaction = { block ->
                txCalls++
                block()
            },
            getCurrentRevision = { url -> dbRevisions[url] },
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
        assertEquals(1, result.succeededCount)
        assertEquals(4, result.skippedCount)

        // 仅版本一致的源被禁用；被替换的新源 B 和其余跳过项不受影响
        assertEquals(listOf("https://same.example"), disabledUrls)
        assertTrue("https://replaced.example" in dbRevisions)
        assertFalse("https://replaced.example" in disabledUrls)
    }
}
