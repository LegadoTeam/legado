package io.legado.app.help.source

import io.legado.app.data.entities.BookSourceBlacklist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHelpRevisionBatchTest {

    @Test
    fun `delete and blacklist skips changed missing and blank revisions without touching new source`() {
        val dbRevisions = linkedMapOf(
            "https://same.example" to "rev-same-1",
            "https://replaced.example" to "rev-new-B",
            "https://blank-db.example" to "",
        )
        val deletedUrls = mutableListOf<String>()
        val blacklisted = mutableListOf<BookSourceBlacklist>()

        val targets = listOf(
            BookSourceRevisionTarget(
                bookSourceUrl = "https://same.example",
                expectedRevision = "rev-same-1",
                blacklistEntry = BookSourceBlacklist(
                    normalizedUrl = "https://same.example",
                    bookSourceUrl = "https://same.example",
                    bookSourceName = "Same",
                ),
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://replaced.example",
                expectedRevision = "rev-old-A",
                blacklistEntry = BookSourceBlacklist(
                    normalizedUrl = "https://replaced.example",
                    bookSourceUrl = "https://replaced.example",
                    bookSourceName = "Old A",
                ),
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://missing.example",
                expectedRevision = "rev-missing",
                blacklistEntry = BookSourceBlacklist(
                    normalizedUrl = "https://missing.example",
                    bookSourceUrl = "https://missing.example",
                    bookSourceName = "Missing",
                ),
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://blank-expected.example",
                expectedRevision = "",
                blacklistEntry = BookSourceBlacklist(
                    normalizedUrl = "https://blank-expected.example",
                    bookSourceUrl = "https://blank-expected.example",
                    bookSourceName = "BlankExpected",
                ),
            ),
            BookSourceRevisionTarget(
                bookSourceUrl = "https://blank-db.example",
                expectedRevision = "rev-any",
                blacklistEntry = BookSourceBlacklist(
                    normalizedUrl = "https://blank-db.example",
                    bookSourceUrl = "https://blank-db.example",
                    bookSourceName = "BlankDb",
                ),
            ),
        )

        var txCalls = 0
        val result = executeRevisionCheckedBookSourceActionCore(
            targets = targets,
            action = BookSourceRevisionAction.DELETE_AND_BLACKLIST,
            runInTransaction = { block ->
                txCalls++
                block()
            },
            getCurrentRevision = { url -> dbRevisions[url] },
            disableSource = { error("Should not disable") },
            deleteSource = { url ->
                deletedUrls.add(url)
                dbRevisions.remove(url)
            },
            insertBlacklist = { entries -> blacklisted.addAll(entries) },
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

        // 仅版本一致的源被删除并拉黑；被替换的新源 B 和其余跳过项完好无损
        assertEquals(listOf("https://same.example"), deletedUrls)
        assertEquals(listOf("https://same.example"), blacklisted.map { it.normalizedUrl })
        assertTrue("https://replaced.example" in dbRevisions)
        assertFalse("https://same.example" in dbRevisions)
    }

    @Test
    fun `disable action checks revision inside transaction and counts only actually disabled`() {
        val dbRevisions = linkedMapOf(
            "https://ok.example" to "rev-1",
            "https://changed.example" to "rev-2-new",
        )
        val disabled = mutableListOf<String>()

        val result = executeRevisionCheckedBookSourceActionCore(
            targets = listOf(
                BookSourceRevisionTarget("https://ok.example", "rev-1"),
                BookSourceRevisionTarget("https://ok.example", "rev-1"),
                BookSourceRevisionTarget("https://changed.example", "rev-2-old"),
            ),
            action = BookSourceRevisionAction.DISABLE,
            runInTransaction = { it() },
            getCurrentRevision = { dbRevisions[it] },
            disableSource = { disabled.add(it) },
            deleteSource = { error("Should not delete") },
            insertBlacklist = { error("Should not blacklist") },
        )

        assertEquals(listOf("https://ok.example"), disabled)
        assertEquals(1, result.succeededCount)
        assertEquals(1, result.skippedCount)
        assertEquals(setOf("https://changed.example"), result.skippedChangedUrls)
    }

    @Test
    fun `delete and blacklist skips blacklisting when surviving source shares normalized key`() {
        val dbRevisions = linkedMapOf(
            "https://a.test" to "rev-a-keep",
            "https://a.test/" to "rev-a-slash-del",
            "https://b.test/" to "rev-b-del",
        )
        val deletedUrls = mutableListOf<String>()
        val blacklisted = mutableListOf<BookSourceBlacklist>()

        val result = executeRevisionCheckedBookSourceActionCore(
            targets = listOf(
                BookSourceRevisionTarget(
                    bookSourceUrl = "https://a.test/",
                    expectedRevision = "rev-a-slash-del",
                    blacklistEntry = BookSourceBlacklist(
                        normalizedUrl = "https://a.test",
                        bookSourceUrl = "https://a.test/",
                        bookSourceName = "A Slash",
                    ),
                ),
                BookSourceRevisionTarget(
                    bookSourceUrl = "https://b.test/",
                    expectedRevision = "rev-b-del",
                    blacklistEntry = BookSourceBlacklist(
                        normalizedUrl = "https://b.test",
                        bookSourceUrl = "https://b.test/",
                        bookSourceName = "B Slash",
                    ),
                ),
            ),
            action = BookSourceRevisionAction.DELETE_AND_BLACKLIST,
            runInTransaction = { it() },
            getCurrentRevision = { dbRevisions[it] },
            disableSource = { error("Should not disable") },
            deleteSource = { url ->
                deletedUrls.add(url)
                dbRevisions.remove(url)
            },
            insertBlacklist = { entries -> blacklisted.addAll(entries) },
            getRemainingSourceUrls = { dbRevisions.keys.toList() },
        )

        assertEquals(listOf("https://a.test/", "https://b.test/"), deletedUrls)
        assertEquals(setOf("https://a.test/", "https://b.test/"), result.succeededUrls)
        assertEquals(setOf("https://a.test/"), result.skippedBlacklistConflictUrls)
        assertEquals(1, result.skippedBlacklistConflictCount)
        // https://a.test 仍存活，不得写入 https://a.test 黑名单；无冲突的 https://b.test 正常加黑
        assertEquals(listOf("https://b.test"), blacklisted.map { it.normalizedUrl })
    }
}
