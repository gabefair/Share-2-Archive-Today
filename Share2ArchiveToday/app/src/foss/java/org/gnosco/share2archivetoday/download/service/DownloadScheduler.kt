package org.gnosco.share2archivetoday.download.service

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PersistableBundle
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.gnosco.share2archivetoday.download.history.HistoryEntry
import org.gnosco.share2archivetoday.ytdlp.DownloadNaming
import org.gnosco.share2archivetoday.ytdlp.Preset
import org.json.JSONObject

/**
 * Schedules downloads as user-initiated data transfer (UIDT) jobs.
 *
 * UIDT jobs are exempt from the job quotas Android 16 applies to WorkManager's long-running
 * workers, and are not capped like a `dataSync` foreground service. They must be scheduled
 * while the app is visible, so this is only called from the picker and from History.
 */
object DownloadScheduler {

    private const val TAG = "DownloadScheduler"
    private const val EXTRA_REQUEST = "request_json"
    private const val ATTEMPTS_PREFS = "download_attempts"
    private const val BACKOFF_MS = 30_000L
    const val MAX_ATTEMPTS = 3

    /** Cancel flags for jobs running in this process, polled by the pipeline. */
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    fun jobIdFor(downloadId: String): Int = downloadId.hashCode() and Int.MAX_VALUE

    /**
     * @param replace when false, an identical job that is already pending or running is left
     *   alone (re-sharing the same link); when true it is replaced (History retry).
     */
    fun enqueue(context: Context, request: DownloadRequest, replace: Boolean = false): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val jobId = jobIdFor(request.downloadId)
        if (!replace && scheduler.getPendingJob(jobId) != null) {
            Log.i(TAG, "Download ${request.downloadId} already scheduled")
            return true
        }
        if (replace) resetAttempts(context, request.downloadId)

        val network = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .apply { if (request.wifiOnly) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
            .build()
        val info = JobInfo.Builder(jobId, ComponentName(context, DownloadJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetwork(network)
            .setEstimatedNetworkBytes(
                request.estimatedBytes ?: JobInfo.NETWORK_BYTES_UNKNOWN.toLong(),
                0L,
            )
            .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setExtras(
                PersistableBundle().apply {
                    putString(EXTRA_REQUEST, request.toJson().toString())
                },
            )
            .build()
        val ok = scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
        if (!ok) Log.w(TAG, "JobScheduler rejected ${request.downloadId}")
        return ok
    }

    fun requestFrom(extras: PersistableBundle): DownloadRequest? =
        extras.getString(EXTRA_REQUEST)
            ?.let { runCatching { DownloadRequest.fromJson(JSONObject(it)) }.getOrNull() }

    fun cancel(context: Context, downloadId: String?) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (downloadId != null) {
            cancelFlags[downloadId]?.set(true)
            scheduler.cancel(jobIdFor(downloadId))
        } else {
            cancelFlags.values.forEach { it.set(true) }
            scheduler.cancelAll()
        }
    }

    fun retry(context: Context, entry: HistoryEntry): Boolean {
        val request = entry.retry ?: return false
        // Same id, so the scratch directory and its partial files are reused.
        return enqueue(context, request.copy(downloadId = entry.id), replace = true)
    }

    fun start(
        context: Context,
        url: String,
        title: String,
        originalUrl: String,
        preset: Preset,
        formatIds: List<String>,
        includeComments: Boolean,
        estimatedBytes: Long?,
        webpageUrl: String?,
        videoId: String?,
        wifiOnly: Boolean,
        transcode: Boolean = false,
        keepOriginalStreams: Boolean = false,
        timestampProof: Boolean = false,
    ): Boolean = enqueue(
        context,
        DownloadRequest(
            // A re-encoded copy is a different output from the same streams.
            downloadId = DownloadNaming.downloadId(url, formatIds, preset.key + if (transcode) "+transcode" else ""),
            url = url,
            originalUrl = originalUrl,
            title = title,
            preset = preset,
            formatIds = formatIds,
            includeComments = includeComments,
            estimatedBytes = estimatedBytes,
            webpageUrl = webpageUrl,
            videoId = videoId,
            wifiOnly = wifiOnly,
            transcode = transcode,
            keepOriginalStreams = keepOriginalStreams,
            timestampProof = timestampProof,
        ),
    )

    internal fun registerCancel(downloadId: String, flag: AtomicBoolean) {
        cancelFlags[downloadId] = flag
    }

    internal fun unregisterCancel(downloadId: String, flag: AtomicBoolean) {
        cancelFlags.remove(downloadId, flag)
    }

    /** Counts automatic retries; JobScheduler's own backoff has no attempt limit. */
    internal fun nextAttempt(context: Context, downloadId: String): Int {
        val prefs = context.getSharedPreferences(ATTEMPTS_PREFS, Context.MODE_PRIVATE)
        val next = prefs.getInt(downloadId, 0) + 1
        prefs.edit().putInt(downloadId, next).apply()
        return next
    }

    internal fun resetAttempts(context: Context, downloadId: String) {
        context.getSharedPreferences(ATTEMPTS_PREFS, Context.MODE_PRIVATE)
            .edit().remove(downloadId).apply()
    }
}
