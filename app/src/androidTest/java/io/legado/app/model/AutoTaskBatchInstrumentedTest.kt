package io.legado.app.model

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.help.config.AppConfig
import io.legado.app.help.globalExecutor
import io.legado.app.utils.AsyncFileHandler
import io.legado.app.utils.LogUtils
import io.legado.app.utils.putPrefBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.logging.Formatter
import java.util.logging.LogRecord

@RunWith(AndroidJUnit4::class)
class AutoTaskBatchInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun diagnosticsRespectTheSwitchAndWriteOnlyAggregates() = runBlocking(Dispatchers.IO) {
        val original = AppConfig.recordLog
        val file = File.createTempFile("task-diagnostics-", ".log", context.cacheDir)
        // Keep this isolated sink enabled even when the app switch is off to verify the producer.
        val sink = AsyncFileHandler(file.absolutePath).apply {
            setFilter { it.message?.startsWith("AutoTaskDiag ") == true }
            formatter = object : Formatter() {
                override fun format(record: LogRecord) = record.message + "\n"
            }
        }
        fun lines(): List<String> {
            // The production file handler submits to this same single-thread executor.
            globalExecutor.submit(Runnable { sink.flush() }).get(10, TimeUnit.SECONDS)
            return file.readLines()
        }
        val rules = (1..4).map {
            AutoTaskRule(id = "private-$it", name = "private", script = "private", cron = "* * * * *")
        }
        suspend fun exercise() {
            AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.ACCEPTED)
            val hasMore = AutoTaskDiagnostics.traceBatch { diagnostics ->
                AutoTaskBatch(taskTimeoutMs = 200, diagnostics = diagnostics).run(
                    rules = rules,
                    previous = emptyMap(),
                    save = {},
                    enabled = { true },
                    read = rules.associateBy { it.id }::get,
                    execute = { task ->
                        when (task.id) {
                            "private-1" -> AutoTaskRunner.Result(true, result = "private", log = "private")
                            "private-2" -> AutoTaskRunner.Result(false, error = "private", log = "private")
                            "private-3" -> awaitCancellation()
                            else -> throw CancellationException("private")
                        }
                    },
                    record = { _, _ -> }
                )
            }
            AutoTaskDiagnostics.finished(retry = false, hasMore = hasMore)
            AutoTaskDiagnostics.stopped(retry = true)
        }
        val expected = listOf(
            "AutoTaskDiag schedule result=ACCEPTED",
            "AutoTaskDiag batch success=1 failure=1 timeout=1 interrupted=1",
            "AutoTaskDiag finish retry=false hasMore=false",
            "AutoTaskDiag stop retry=true"
        )
        val report = try {
            LogUtils.logger.addHandler(sink)
            AppConfig.recordLog = false
            exercise()
            val off = lines()
            assertTrue(off.isEmpty())
            AppConfig.recordLog = true
            exercise()
            val on = lines()
            assertEquals(expected, on)
            AppConfig.recordLog = false
            exercise()
            val offAgain = lines()
            assertEquals(on, offAgain)
            "off=${off.size} on=${on.size} offAgain=${offAgain.size - on.size}\n${on[1]}\n"
        } finally {
            AppConfig.recordLog = original
            LogUtils.logger.removeHandler(sink)
            sink.close()
            file.delete()
        }
        val directory = checkNotNull(context.getExternalFilesDir("ui-regression"))
        File(directory, "auto-task-log.txt").writeText(report)
    }

    @Test
    fun rhinoTimeoutLeavesOnlyUnstartedWorkForANewBatch() = runBlocking(Dispatchers.IO) {
        val prefix = "batch-test-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(prefix, 0)
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        val slow = AutoTaskRule(
            cron = "* * * * *",
            // Bound the loop independently in case the instruction observer regresses.
            script = "var end = Date.now() + 5000; while (Date.now() < end) {} 'late'"
        )
        val tail = AutoTaskRule(cron = "* * * * *", script = "'tail'")
        val rules = linkedMapOf(slow.id to slow, tail.id to tail)
        val results = linkedMapOf<String, AutoTaskRunner.Result?>()
        var elapsed = 0L
        val now = System.currentTimeMillis()
        suspend fun runBatch(timeout: Long): Boolean {
            val checkpoint = AutoTaskCheckpoint(isolated)
            return AutoTaskBatch(timeout, timeout + 100L, { elapsed }, { now }).run(
                rules = rules.values.toList(),
                previous = checkpoint.load(),
                save = checkpoint::save,
                enabled = checkpoint::enabled,
                read = rules::get,
                execute = { AutoTaskRunner.runTask(context, it) },
                record = { task, result ->
                    results[task.id] = result
                    rules[task.id] = task.copy(lastRunAt = now)
                    elapsed += 200
                }
            )
        }
        try {
            isolated.putPrefBoolean(PreferKey.autoTaskService, true)
            assertTrue(AutoTaskRunner.runTask(context, tail).success)
            val startedAt = SystemClock.elapsedRealtime()
            assertTrue(runBatch(300L))
            assertTrue(SystemClock.elapsedRealtime() - startedAt < 4_500L)
            assertEquals(setOf(slow.id), results.keys)
            assertNull(results[slow.id])
            assertTrue(AutoTaskCheckpoint.hasUnstarted(isolated))
            assertEquals(listOf(0L), AutoTaskCheckpoint(isolated).load().values.toList())
            assertFalse(runBatch(5_000L))
            assertEquals("tail", results[tail.id]?.result)
            assertFalse(AutoTaskCheckpoint.hasUnstarted(isolated))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun staleRunCannotReplaceAnEditedScriptOrANewerCompletion() {
        val dao = appDb.autoTaskRuleDao
        val original = AutoTaskRule(script = "1", cron = "0 0 31 2 *")
        val edited = original.copy(script = "2")
        try {
            dao.upsert(edited)
            AutoTask.updateRunState(original, 10L, "stale", null, "old")
            assertEquals(edited, dao.getById(original.id))
            AutoTask.updateRunState(edited, 20L, "current", null, "ok")
            AutoTask.updateRunState(edited, 30L, null, "stale error", "old")
            assertEquals(
                edited.copy(lastRunAt = 20L, lastResult = "current", lastLog = "ok"),
                dao.getById(original.id)
            )
        } finally {
            dao.deleteByIds(listOf(original.id))
        }
    }
}
