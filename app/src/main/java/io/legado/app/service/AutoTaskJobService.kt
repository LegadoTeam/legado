package io.legado.app.service

import android.app.job.JobParameters
import android.app.job.JobService
import io.legado.app.constant.AppLog
import io.legado.app.model.AutoTaskCheckpoint
import io.legado.app.model.AutoTaskDiagnostics
import io.legado.app.model.AutoTaskRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class AutoTaskJobService : JobService() {

    // Serialize slot ownership and completion with the framework's start/stop callbacks.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = ConcurrentHashMap<Int, Job>()
    private var nextScheduled = false

    override fun onStartJob(params: JobParameters): Boolean {
        val jobId = params.jobId
        if (jobId != AutoTaskScheduler.JOB_ID_FIRST &&
            jobId != AutoTaskScheduler.JOB_ID_SECOND
        ) {
            return false
        }
        jobs.remove(jobId)?.cancel()
        if (!AutoTaskScheduler.shouldRetry(this)) {
            AutoTaskScheduler.markStopped(jobId)
            AutoTaskScheduler.refresh(this)
            return false
        }

        AutoTaskScheduler.markRunning(jobId)
        nextScheduled = AutoTaskScheduler.refresh(this, afterBatch = true)
        val checkpoint = AutoTaskCheckpoint(this)
        lateinit var currentJob: Job
        currentJob = scope.launch(start = CoroutineStart.LAZY) {
            var retry = false
            var hasMore = false
            try {
                hasMore = withContext(Dispatchers.IO) {
                    executionLock.withLock {
                        AutoTaskRunner.runDueTasks(this@AutoTaskJobService, checkpoint)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                retry = true
                AppLog.put("Automatic task job failed", error)
            } finally {
                if (jobs.remove(jobId, currentJob)) {
                    if (!checkpoint.enabled()) {
                        retry = false
                    } else if (retry) {
                        AutoTaskScheduler.cancelPendingAlternate(this@AutoTaskJobService, jobId)
                    } else if (jobs.isEmpty() && (hasMore || !nextScheduled)) {
                        // Keep this slot occupied. An already-running alternate drains the tail.
                        val context = this@AutoTaskJobService
                        retry = !AutoTaskScheduler.refresh(context) &&
                                AutoTaskScheduler.shouldRetry(context)
                    }
                    AutoTaskScheduler.markStopped(jobId)
                    jobFinished(params, retry)
                    AutoTaskDiagnostics.finished(retry, hasMore)
                }
            }
        }
        jobs[jobId] = currentJob
        currentJob.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val jobId = params.jobId
        val job = jobs.remove(jobId) ?: return false
        job.cancel()
        AutoTaskScheduler.cancelPendingAlternate(this, jobId)
        AutoTaskScheduler.markStopped(jobId)
        return AutoTaskScheduler.shouldRetry(this).also(AutoTaskDiagnostics::stopped)
    }

    override fun onDestroy() {
        jobs.keys.toList().forEach { jobId ->
            jobs.remove(jobId)?.cancel()
            AutoTaskScheduler.markStopped(jobId)
        }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private val executionLock = Mutex()
    }
}
