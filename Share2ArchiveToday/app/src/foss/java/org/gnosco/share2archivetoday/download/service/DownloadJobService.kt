package org.gnosco.share2archivetoday.download.service

import android.app.Notification
import android.app.job.JobParameters
import android.app.job.JobService
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs one download per user-initiated data transfer job.
 *
 * A stop from the system (lost network, constraints, memory) keeps the partial files and
 * asks JobScheduler to reschedule, so the download resumes. A stop by the user (Cancel, or
 * the system Task Manager) ends it.
 */
class DownloadJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = ConcurrentHashMap<Int, Running>()

    private class Running(
        val cancel: AtomicBoolean,
        val systemStop: AtomicBoolean,
    )

    override fun onStartJob(params: JobParameters): Boolean {
        val request = DownloadScheduler.requestFrom(params.extras) ?: run {
            Log.w(TAG, "Job ${params.jobId} has no request; dropping")
            return false
        }
        val id = request.downloadId
        val title = request.title
        val notifications = DownloadNotifications(this, params.jobId)
        val publish: (Notification) -> Unit = { n ->
            runCatching {
                setNotification(params, params.jobId, n, JOB_END_NOTIFICATION_POLICY_REMOVE)
            }.onFailure { Log.w(TAG, "setNotification failed", it) }
        }
        // UIDT jobs must show their notification promptly after starting.
        publish(notifications.ongoing("Starting download…", title, id, indeterminate = true))

        val state = Running(AtomicBoolean(false), AtomicBoolean(false))
        running[params.jobId] = state
        DownloadScheduler.registerCancel(id, state.cancel)

        scope.launch {
            var lastTransferReport = 0L
            val pipeline = DownloadPipeline(
                context = this@DownloadJobService,
                onProgress = { done, total ->
                    notifications.postProgress(title, id, done, total, publish)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastTransferReport >= TRANSFER_REPORT_INTERVAL_MS) {
                        lastTransferReport = now
                        runCatching { updateTransferredNetworkBytes(params, done, 0) }
                    }
                },
                onStatus = { msg ->
                    notifications.postStatus(msg, title, id, publish)
                },
                interrupted = { state.systemStop.get() },
            )
            var reschedule = false
            val outcome = try {
                pipeline.run(request, state.cancel)
            } catch (t: Throwable) {
                Log.e(TAG, "Pipeline crashed for $id", t)
                DownloadOutcome.Failed(t.message ?: "Download failed", retryable = false)
            } finally {
                DownloadScheduler.unregisterCancel(id, state.cancel)
            }

            when (outcome) {
                is DownloadOutcome.Failed -> {
                    reschedule = outcome.retryable &&
                        DownloadScheduler.nextAttempt(applicationContext, id) < DownloadScheduler.MAX_ATTEMPTS
                }
                is DownloadOutcome.Success -> DownloadScheduler.resetAttempts(applicationContext, id)
                else -> Unit
            }

            // onStopJob already answered JobScheduler for stopped jobs.
            if (running.remove(params.jobId) != null) jobFinished(params, reschedule)

            when (outcome) {
                is DownloadOutcome.Success -> notifications.finished(
                    success = true,
                    title = title,
                    downloadId = id,
                    uri = outcome.uri,
                    error = null,
                    pageUrl = request.originalUrl,
                )
                is DownloadOutcome.Failed -> if (!reschedule) {
                    notifications.finished(false, title, id, null, outcome.message, verifyUrl = outcome.verifyUrl)
                }
                DownloadOutcome.Cancelled, DownloadOutcome.Interrupted -> Unit
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val state = running.remove(params.jobId) ?: return false
        val byUser = params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP ||
            params.stopReason == JobParameters.STOP_REASON_USER
        state.systemStop.set(!byUser)
        state.cancel.set(true)
        Log.i(TAG, "Job ${params.jobId} stopped (reason=${params.stopReason}, byUser=$byUser)")
        return !byUser
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadJobService"
        private const val TRANSFER_REPORT_INTERVAL_MS = 2_000L
    }
}
