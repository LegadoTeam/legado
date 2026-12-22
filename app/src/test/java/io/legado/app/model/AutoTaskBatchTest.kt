package io.legado.app.model

import io.legado.app.data.entities.AutoTaskRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class AutoTaskBatchTest {
    private val ok = AutoTaskRunner.Result(true, log = "done")
    private var now = LocalDateTime.of(2026, 6, 1, 12, 1)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private var elapsed = 0L
    private var enabled = true
    private val rules = listOf("a", "b", "c").associateWith {
        AutoTaskRule(id = it, script = "1", cron = "* * * * *")
    }.toMutableMap()
    private var saved = emptyMap<String, Long>()
    private val results = mutableMapOf<String, AutoTaskRunner.Result?>()
    private val calls = mutableListOf<String>()

    private suspend fun runBatch(
        timeout: Long = 90_000L,
        execute: suspend (AutoTaskRule) -> AutoTaskRunner.Result = { ok }
    ) = AutoTaskBatch(timeout, 120_000, { elapsed }, { now }).run(
        rules = rules.values.toList(),
        previous = saved,
        save = { saved = it.toMap() },
        enabled = { enabled },
        read = rules::get,
        execute = {
            calls.add(it.id)
            execute(it)
        },
        record = { task, result ->
            results[task.id] = result
            rules[task.id] = task.copy(lastRunAt = now)
        }
    )

    @Test
    fun timeoutAndOrdinaryFailureEachConsumeOneOccurrenceAndLetTheTailRun() = runBlocking {
        val failure = AutoTaskRunner.Result(false, error = "script error", log = "error")
        assertFalse(runBatch(timeout = 100L) {
            when (it.id) {
                "a" -> awaitCancellation()
                "b" -> failure
                else -> ok
            }
        })
        assertEquals(setOf("a", "b", "c"), results.keys)
        assertNull(results["a"])
        assertEquals(failure, results["b"])
        assertEquals(ok, results["c"])
        assertTrue(saved.isEmpty())
        assertFalse(runBatch())
        assertEquals(listOf("a", "b", "c"), calls)
    }

    @Test
    fun newlyDueHeadCannotStarveAnUnstartedTailEvenAfterFirstRunGrace() = runBlocking {
        rules["c"] = rules.getValue("c").copy(cron = "0 12 * * *")
        repeat(3) {
            assertTrue(runBatch {
                elapsed += 90_000L
                ok
            })
            now += 10 * 60_000L
        }
        assertEquals(listOf("a", "b", "c"), calls)
        assertTrue(saved.keys.all { it.matches(Regex("[0-9a-f]{64}")) })
    }

    @Test
    fun systemStopPropagatesAndRetrySkipsAnAmbiguousAttemptUntilItsNextCron() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val job = launch {
            runBatch {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(results.isEmpty())
        assertEquals(listOf(now, 0L, 0L), saved.values.toList())
        assertFalse(runBatch())
        assertEquals(listOf("a", "b", "c"), calls)
        now += 60_000L
        assertFalse(runBatch())
        assertEquals(listOf("a", "b", "c", "a", "b", "c"), calls)
    }

    @Test
    fun scriptLocalCancellationDoesNotAbortTheBatchOrRecordCompletion() = runBlocking {
        assertFalse(runBatch {
            if (it.id == "a") throw CancellationException("local")
            ok
        })
        assertEquals(setOf("b", "c"), results.keys)
        assertFalse(runBatch())
        assertEquals(listOf("a", "b", "c"), calls)
    }

    @Test
    fun globalDisablePreventsRecordingAndFurtherExecution() = runBlocking {
        assertFalse(runBatch {
            enabled = false
            ok
        })
        assertTrue(results.isEmpty())
        assertEquals(listOf("a"), calls)
    }

    @Test
    fun skipsDeletedDisabledEditedAndAlreadyCompletedSnapshots() = runBlocking {
        rules["d"] = rules.getValue("c").copy(id = "d")
        rules["e"] = rules.getValue("c").copy(id = "e")
        assertFalse(runBatch {
            rules.remove("b")
            rules["c"] = rules.getValue("c").copy(enable = false)
            rules["d"] = rules.getValue("d").copy(script = "2")
            rules["e"] = rules.getValue("e").copy(lastRunAt = now)
            ok
        })
        assertEquals(listOf("a"), calls)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun persistedTailRetainsOrderButDropsEditedOrCompletedVersions() = runBlocking {
        rules.replaceAll { _, task -> task.copy(cron = "0 12 * * *") }
        rules["d"] = rules.getValue("c").copy(id = "d")
        assertTrue(runBatch {
            elapsed += 90_000L
            ok
        })
        now += 10 * 60_000L
        rules["b"] = rules.getValue("b").copy(header = "edited")
        rules["c"] = rules.getValue("c").copy(lastRunAt = now)
        rules["d"] = rules.getValue("d").copy(customOrder = 11, lastLog = "updated")
        assertFalse(runBatch())
        assertEquals(listOf("a", "d"), calls)
        assertTrue(saved.isEmpty())
    }
}
