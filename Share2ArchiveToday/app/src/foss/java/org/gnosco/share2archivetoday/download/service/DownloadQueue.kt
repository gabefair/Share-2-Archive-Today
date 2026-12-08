package org.gnosco.share2archivetoday.download.service

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log
import org.gnosco.share2archivetoday.download.history.DownloadHistoryStore

/**
 * Persists the download backlog and schedules user-initiated jobs while the app is visible.
 *
 * JobScheduler cannot accept new UIDT work from the background, so items that outlive a
 * process death stay in [DownloadQueueStore] until the user opens the app again; [pump]
 * is called from download activities on resume and after each enqueue.
 */
object DownloadQueue {

    private const val TAG = "DownloadQueue"

    /**
     * Queues [request] and schedules as many leading items as concurrency allows.
     *
     * @param replace when false, an identical [DownloadRequest.downloadId] already in the
     *   backlog is left unchanged.
     */
    fun offer(context: Context, request: DownloadRequest, replace: Boolean = false): Boolean {
        DownloadQueueStore.get(context).add(request, replace)
        return pump(context)
    }

    /**
     * Schedules pending backlog entries until [DownloadJobService.maxSlots] jobs are
     * already registered with JobScheduler, or the backlog is exhausted.
     *
     * @param finished a download that just ended. JobScheduler keeps listing a job for a
     *   moment after jobFinished(), so it must not count against the free slots.
     */
    fun pump(context: Context, finished: String? = null): Boolean {
        DownloadScheduler.rescheduleStale(context)
        val app = context.applicationContext
        val store = DownloadQueueStore.get(app)
        reconcilePendingJobsIntoStore(app, store)
        val queue = store.all()
        if (queue.isEmpty()) return true

        val scheduled = pendingIds(app)
        finished?.let(scheduled::remove)
        var room = (DownloadJobService.maxSlots(app) - scheduled.size).coerceAtLeast(0)
        var ok = true
        for (request in queue) {
            if (request.downloadId in scheduled) continue
            if (room <= 0) break
            val scheduledNow = DownloadScheduler.enqueue(app, request)
            ok = ok && scheduledNow
            if (scheduledNow) {
                scheduled += request.downloadId
                room--
                Log.i(TAG, "Scheduled ${request.downloadId} (${scheduled.size}/${queue.size} in backlog)")
            }
        }
        updateSummary(app)
        return ok
    }

    /** Call when a download will not be retried automatically or was cancelled. */
    fun complete(context: Context, downloadId: String) {
        DownloadQueueStore.get(context).remove(downloadId)
        pump(context.applicationContext, finished = downloadId)
    }

    fun cancel(context: Context, downloadId: String?) {
        val app = context.applicationContext
        if (downloadId != null) {
            DownloadQueueStore.get(app).remove(downloadId)
            DownloadScheduler.cancel(app, downloadId)
        } else {
            for (id in DownloadQueueStore.get(app).all().map { it.downloadId }) {
                DownloadScheduler.cancel(app, id)
            }
            DownloadQueueStore.get(app).clear()
        }
        pump(app)
    }

    fun isScheduled(context: Context, downloadId: String): Boolean =
        downloadId in pendingIds(context.applicationContext)

    /** 1-based place in the persisted FIFO, or null if this id is not owed. */
    fun position(context: Context, downloadId: String): Int? {
        val index = DownloadQueueStore.get(context).all().indexOfFirst { it.downloadId == downloadId }
        return if (index < 0) null else index + 1
    }

    fun backlogSize(context: Context): Int = DownloadQueueStore.get(context).all().size

    internal fun updateSummary(context: Context) {
        val app = context.applicationContext
        val scheduled = pendingIds(app)
        val store = DownloadQueueStore.get(app).all()
        val waitingInStore = store.count { it.downloadId !in scheduled }
        val running = DownloadJobService.slots.runningCount
        val slotQueued = DownloadJobService.slots.queuedCount
        DownloadNotifications.updateSummary(app, running, waitingInStore + slotQueued)
    }

    /** Drop backlog rows that already finished successfully. */
    internal fun pruneCompleted(context: Context) {
        val app = context.applicationContext
        val history = DownloadHistoryStore(app)
        val store = DownloadQueueStore.get(app)
        var changed = false
        for (id in store.all().map { it.downloadId }.toList()) {
            val entry = history.findById(id) ?: continue
            if (entry.success && entry.mediaStoreUri != null && history.uriStillValid(app, entry)) {
                store.remove(id)
                changed = true
            }
        }
        if (changed) pump(app)
    }

    /**
     * Adopts jobs scheduled by builds from before the backlog was persisted. Runs once:
     * afterwards every job comes from the store, and re-adopting on each pump would put
     * back a download that just finished but is still listed by JobScheduler.
     */
    private fun reconcilePendingJobsIntoStore(context: Context, store: DownloadQueueStore) {
        if (store.adoptedLegacyJobs) return
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val component = ComponentName(context, DownloadJobService::class.java)
        for (job in scheduler.allPendingJobs) {
            if (job.service != component) continue
            val request = DownloadScheduler.requestFrom(job.extras) ?: continue
            store.add(request, replace = false)
        }
        store.adoptedLegacyJobs = true
    }

    private fun pendingIds(context: Context): MutableSet<String> {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val component = ComponentName(context, DownloadJobService::class.java)
        val out = mutableSetOf<String>()
        for (job in scheduler.allPendingJobs) {
            if (job.service != component) continue
            val id = DownloadScheduler.requestFrom(job.extras)?.downloadId ?: continue
            out += id
        }
        return out
    }

}