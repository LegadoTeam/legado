package io.legado.app.model

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getPrefBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest

// Clearing logs and sorting tasks must not invalidate a queued occurrence.
internal fun AutoTaskRule.executionSnapshot() = copy(
    comment = null, customOrder = 0, lastResult = null, lastLog = null, lastError = null
)

private fun AutoTaskRule.executionKey(): String = MessageDigest.getInstance("SHA-256")
    .digest(GSON.toJson(executionSnapshot()).toByteArray()).toHexString()

/**
 * Ordered by first admission. Zero means unstarted. A positive value is an attempt whose
 * outcome may be unknown after a stop or process death. Never replay that cron occurrence.
 */
internal class AutoTaskBatch(
    private val taskTimeoutMs: Long = 90_000,
    private val batchBudgetMs: Long = 120_000,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val now: () -> Long = System::currentTimeMillis,
    private val diagnostics: AutoTaskDiagnostics.Batch? = null
) {
    /** True when another job is needed to drain the unstarted tail. */
    suspend fun run(
        rules: List<AutoTaskRule>,
        previous: Map<String, Long>,
        save: (Map<String, Long>) -> Unit,
        enabled: () -> Boolean,
        read: (String) -> AutoTaskRule?,
        execute: suspend (AutoTaskRule) -> AutoTaskRunner.Result,
        record: (AutoTaskRule, AutoTaskRunner.Result?) -> Unit
    ): Boolean {
        val start = elapsedMs()
        fun canStartTask() = elapsedMs() - start <= batchBudgetMs - taskTimeoutMs
        val byKey = rules.filter { it.enable }.associateBy {
            currentCoroutineContext().ensureActive()
            it.executionKey()
        }
        val pending = previous.filterTo(linkedMapOf<String, Long>()) { it.key in byKey }
        val scanTime = now()
        var changed = pending.size != previous.size
        var newFirstRun = false
        for ((key, rule) in byKey) {
            currentCoroutineContext().ensureActive()
            val attemptedAt = pending[key]
            if (attemptedAt == 0L) continue
            val candidate = attemptedAt?.let { rule.copy(lastRunAt = it) } ?: rule
            if (AutoTaskSchedulePolicy.isDue(candidate, scanTime)) {
                // Newly due occurrences go behind the entire previous tail.
                pending.remove(key)
                pending[key] = 0L
                changed = true
                if (candidate.lastRunAt <= 0L) newFirstRun = true
            }
        }

        // A first run is only discoverable during its grace period. A stop or database
        // error in the first read must leave it queued, without marking it attempted.
        // Later runs can still be rediscovered from their previous attempt time.
        if (newFirstRun) {
            currentCoroutineContext().ensureActive()
            if (!enabled()) return false
            save(pending)
            changed = false
        }
        for (key in pending.filterValues { it == 0L }.keys) {
            currentCoroutineContext().ensureActive()
            if (!enabled()) return false
            // Don't turn the last few seconds of the batch into a spurious task timeout.
            if (!canStartTask()) break
            val queued = byKey.getValue(key)
            val task = read(queued.id)
            currentCoroutineContext().ensureActive()
            if (!enabled()) return false
            if (task == null || task.executionSnapshot() != queued.executionSnapshot()) {
                pending.remove(key)
                changed = true
                continue
            }
            // Room may have blocked while another task or an import was writing.
            if (!canStartTask()) break
            pending[key] = now()
            save(pending)
            changed = false
            currentCoroutineContext().ensureActive()
            if (!enabled()) return false
            if (!canStartTask()) {
                // Only this live job knows the save finished before we invoked the script.
                // Leave the occurrence unstarted. Never rewind an ambiguous earlier attempt.
                pending[key] = 0L
                changed = true
                break
            }
            val result = try {
                withTimeoutOrNull(taskTimeoutMs) {
                    execute(task).also { currentCoroutineContext().ensureActive() }
                }
            } catch (_: CancellationException) {
                // A nested script cancellation must not abort unrelated tasks.
                diagnostics?.interrupted()
                currentCoroutineContext().ensureActive()
                continue
            }
            currentCoroutineContext().ensureActive()
            if (!enabled()) return false
            record(task, result)
            diagnostics?.recorded(result?.success)
            pending.remove(key)
            changed = true
        }
        currentCoroutineContext().ensureActive()
        if (!enabled()) return false
        if (changed) save(pending)
        return pending.containsValue(0L)
    }
}

/** Private to this installation. Only version digests and attempt times go to disk. */
internal class AutoTaskCheckpoint(private val context: Context) {
    private val generation = currentGeneration
    private val prefs = preferences(context)

    fun enabled() = generation == currentGeneration && context.getPrefBoolean(PreferKey.autoTaskService)

    fun load(): Map<String, Long> {
        val queue = prefs.getString("queue", null)
            ?.let { GSON.fromJsonObject<LinkedHashMap<String, Long>>(it).getOrNull() }.orEmpty()
        return if (hasUnstarted(context)) queue else queue.filterValues { it > 0L }
    }

    fun save(pending: Map<String, Long>) = synchronized(Companion) {
        if (!enabled()) return@synchronized
        val written = prefs.edit()
            .putString("queue", GSON.toJson(pending))
            .putBoolean("unstarted", pending.containsValue(0L))
            .commit()
        check(written) { "Unable to persist automatic task queue" }
    }

    companion object {
        @Volatile
        private var currentGeneration = 0L

        private fun preferences(context: Context) =
            context.getSharedPreferences("auto_task_queue", Context.MODE_PRIVATE)

        fun hasUnstarted(context: Context) = preferences(context).getBoolean("unstarted", false)

        @Synchronized
        fun discardUnstarted(context: Context) {
            currentGeneration++
            // Turning the switch back on must not replay an already attempted occurrence.
            if (hasUnstarted(context)) preferences(context).edit { putBoolean("unstarted", false) }
        }
    }
}
