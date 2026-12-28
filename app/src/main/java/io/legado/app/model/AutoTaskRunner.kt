package io.legado.app.model

import android.content.Context
import com.script.rhino.RhinoInterruptError
import com.script.rhino.runScriptWithContext
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object AutoTaskRunner {

    data class Result(
        val success: Boolean,
        val result: String? = null,
        val error: String? = null,
        val log: String
    )

    internal suspend fun runDueTasks(context: Context, checkpoint: AutoTaskCheckpoint): Boolean {
        currentCoroutineContext().ensureActive()
        if (!checkpoint.enabled()) return false
        return AutoTaskDiagnostics.traceBatch { diagnostics ->
            AutoTaskBatch(diagnostics = diagnostics).run(
                rules = AutoTask.enabled(),
                previous = checkpoint.load(),
                save = checkpoint::save,
                enabled = checkpoint::enabled,
                read = appDb.autoTaskRuleDao::getById,
                execute = { runTask(context, it, scheduled = true) },
                record = { task, result ->
                    // Persist once, outside the timeout. Actions may already have had side effects.
                    val outcome = result ?: failure(task, IllegalStateException("自动任务执行超过 90 秒"))
                    AutoTask.updateRunState(
                        task, System.currentTimeMillis(), outcome.result, outcome.error, outcome.log
                    )
                }
            )
        }
    }

    suspend fun runTask(
        context: Context,
        task: AutoTaskRule,
        scheduled: Boolean = false
    ): Result {
        currentCoroutineContext().ensureActive()
        val script = AutoTask.normalizeScript(task.script)
        if (script.isBlank()) {
            return failure(task, IllegalArgumentException("Task script is empty"))
        }
        val startedAt = System.currentTimeMillis()
        return try {
            val source = AutoTask.sourceForRun(task, scheduled)
                ?: return failure(task, IllegalStateException("自动任务已修改或删除，请重新打开"))
            currentCoroutineContext().ensureActive()
            Debug.log(source.bookSourceUrl, "Running ${task.name}")
            val rawResult = runScriptWithContext {
                source.evalJS(script)
            }
            currentCoroutineContext().ensureActive()
            val actionLogs = mutableListOf<String>()
            val protocolSummary = AutoTaskProtocol.handle(rawResult, context, task.name) {
                actionLogs.add(it)
                Debug.log(source.bookSourceUrl, it)
            }
            currentCoroutineContext().ensureActive()
            val resultText = rawResult?.toString()?.take(500)
            currentCoroutineContext().ensureActive()
            val finishedAt = System.currentTimeMillis()
            val log = AutoTaskLogFormatter.success(
                finishedAt,
                finishedAt - startedAt,
                actionLogs,
                protocolSummary ?: resultText
            )
            AppLog.put("AutoTask[${task.id}] ${task.name} completed")
            Debug.log(source.bookSourceUrl, "Task completed", state = 1000)
            Result(true, resultText, log = log)
        } catch (error: Throwable) {
            error.autoTaskCancellation()?.let { throw it }
            currentCoroutineContext().ensureActive()
            failure(task, error)
        }
    }

    private fun failure(task: AutoTaskRule, error: Throwable): Result {
        val finishedAt = System.currentTimeMillis()
        val message = AutoTaskLogFormatter.trimError(error.localizedMessage ?: error.toString())
        val log = AutoTaskLogFormatter.failure(finishedAt, message, error.stackTraceStr)
        AppLog.put("AutoTask[${task.id}] ${task.name} failed: $message", error)
        Debug.log("${AutoTask.SOURCE_KEY}:${task.id}", message, state = -1)
        return Result(false, error = message, log = log)
    }
}

object AutoTaskLogFormatter {

    const val MAX_LENGTH = 4_000
    const val MAX_ERROR_LENGTH = 1_000
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun success(runAt: Long, elapsedMs: Long, actions: List<String>, detail: String?): String {
        return trim(buildString {
            append("[OK] ").append(formatTime(runAt))
            append('\n').append("Elapsed: ").append(elapsedMs).append("ms")
            actions.forEach { append('\n').append("- ").append(it) }
            if (!detail.isNullOrBlank() && detail != actions.joinToString(" | ")) {
                append('\n').append("Result: ").append(detail)
            }
        })
    }

    fun failure(runAt: Long, message: String, stackTrace: String?): String {
        return trim(buildString {
            append("[ERROR] ").append(formatTime(runAt))
            append('\n').append(message)
            if (!stackTrace.isNullOrBlank()) append('\n').append(stackTrace)
        })
    }

    fun trim(text: String): String = text.take(MAX_LENGTH)

    fun trimError(text: String): String = text.take(MAX_ERROR_LENGTH)

    private fun formatTime(epochMs: Long): String {
        return timeFormat.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
    }
}

internal fun Throwable.autoTaskCancellation(): CancellationException? {
    return when (this) {
        is CancellationException -> this
        is RhinoInterruptError -> cause as? CancellationException
        else -> null
    }
}
