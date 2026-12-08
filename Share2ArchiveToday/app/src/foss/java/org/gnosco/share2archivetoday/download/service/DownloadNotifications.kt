package org.gnosco.share2archivetoday.download.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.gnosco.share2archivetoday.ArchiveToday
import org.gnosco.share2archivetoday.R
import org.gnosco.share2archivetoday.download.ui.ChallengeActivity
import org.gnosco.share2archivetoday.download.ui.DownloadHistoryActivity

/**
 * Rate-limited notifications for one download.
 *
 * [notificationId] is the UIDT job's notification; several downloads can run at once, so
 * every PendingIntent request code is derived from the download id rather than a constant.
 */
class DownloadNotifications(
    private val context: Context,
    private val notificationId: Int,
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastNotifyAtMs = 0L
    private var lastNotifyPct = -1
    private var lastStatusText: String? = null

    init {
        ensureChannel(context)
    }

    fun ongoing(
        content: String,
        title: String,
        downloadId: String,
        progress: Int = 0,
        max: Int = 0,
        indeterminate: Boolean = true,
    ): Notification {
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(content)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setGroup(GROUP_ACTIVE)
            // The channel alerts for finished downloads; progress updates stay quiet.
            .setSilent(true)
            .setOngoing(true)
            .addAction(0, context.getString(R.string.download_cancel), cancelPendingIntent(downloadId))
            .addAction(0, context.getString(R.string.download_history_action), historyPendingIntent())
        if (indeterminate) b.setProgress(0, 0, true) else b.setProgress(max, progress, false)
        return b.build()
    }

    fun queued(position: Int, title: String, downloadId: String): Notification =
        ongoing(context.getString(R.string.download_queued_position, position), title, downloadId)

    fun postProgress(title: String, downloadId: String, downloaded: Long, total: Long, publish: (Notification) -> Unit) {
        mainHandler.post {
            val now = System.currentTimeMillis()
            if (total > 0) {
                val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                if (pct != 100 && pct == lastNotifyPct) return@post
                if (pct != 100 && now - lastNotifyAtMs < NOTIFY_MIN_INTERVAL_MS) return@post
                if (pct != 100 && pct - lastNotifyPct < NOTIFY_MIN_PCT_STEP) return@post
                lastNotifyPct = pct
                lastNotifyAtMs = now
                lastStatusText = null
                publish(ongoing("Downloading… $pct%", title, downloadId, pct, 100, indeterminate = false))
            } else if (now - lastNotifyAtMs >= NOTIFY_MIN_INTERVAL_MS) {
                lastNotifyAtMs = now
                publish(ongoing("Downloading…", title, downloadId, indeterminate = true))
            }
        }
    }

    fun postStatus(content: String, title: String, downloadId: String, publish: (Notification) -> Unit) {
        mainHandler.post {
            val now = System.currentTimeMillis()
            if (content == lastStatusText) return@post
            if (now - lastNotifyAtMs < NOTIFY_STATUS_MIN_INTERVAL_MS) return@post
            lastStatusText = content
            lastNotifyAtMs = now
            publish(ongoing(content, title, downloadId, indeterminate = true))
        }
    }

    /** Posted after the job ends; tagged by download id so concurrent results don't collide. */
    fun finished(
        success: Boolean,
        title: String,
        downloadId: String,
        uri: Uri?,
        error: String?,
        pageUrl: String? = null,
        verifyUrl: String? = null,
    ) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val text = if (success) "Download complete" else (error ?: "Download failed")
        val code = downloadId.hashCode()
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .addAction(0, context.getString(R.string.download_history_action), historyPendingIntent())
        pageUrl?.let {
            builder.addAction(0, context.getString(R.string.download_archive_page), archivePendingIntent(it, code))
        }
        verifyUrl?.let {
            val verify = ChallengeActivity.intent(context, it, retryDownloadId = downloadId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pending = PendingIntent.getActivity(
                context, code + 1, verify,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, context.getString(R.string.download_verify_in_browser), pending)
            builder.setContentIntent(pending)
        }
        if (success && uri != null) {
            val open = org.gnosco.share2archivetoday.download.OpenDownloadedMedia
                .viewIntent(context, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            builder.setContentIntent(
                PendingIntent.getActivity(
                    context, code, open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        }
        nm.notify(downloadId, NOTIFICATION_DONE_ID, builder.build())
    }

    private fun cancelPendingIntent(downloadId: String): PendingIntent {
        val i = Intent(context, DownloadCancelReceiver::class.java)
            .setAction(ACTION_CANCEL)
            .putExtra(EXTRA_DOWNLOAD_ID, downloadId)
        return PendingIntent.getBroadcast(
            context, downloadId.hashCode(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun archivePendingIntent(pageUrl: String, requestCode: Int): PendingIntent {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(ArchiveToday.submissionUrl(pageUrl)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context, requestCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun historyPendingIntent(): PendingIntent {
        val i = Intent(context, DownloadHistoryActivity::class.java)
        return PendingIntent.getActivity(
            context, 1, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL_ID = "video_downloads_v2"
        /** Was IMPORTANCE_LOW, which hides downloads from the status bar; importance can't be raised in place. */
        private const val LEGACY_CHANNEL_ID = "video_downloads"
        private const val GROUP_ACTIVE = "org.gnosco.share2archivetoday.downloads"
        private const val NOTIFICATION_SUMMARY_ID = 40
        const val NOTIFICATION_DONE_ID = 43
        const val ACTION_CANCEL = "org.gnosco.share2archivetoday.action.CANCEL_DOWNLOAD"
        const val EXTRA_DOWNLOAD_ID = "download_id"
        private const val NOTIFY_MIN_INTERVAL_MS = 2_500L
        private const val NOTIFY_STATUS_MIN_INTERVAL_MS = 1_200L
        private const val NOTIFY_MIN_PCT_STEP = 10

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.deleteNotificationChannel(LEGACY_CHANNEL_ID)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.download_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
            )
        }

        /** One expandable entry in the shade once two or more downloads are running or queued. */
        fun updateSummary(context: Context, running: Int, queued: Int) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (running + queued < 2) {
                nm.cancel(NOTIFICATION_SUMMARY_ID)
                return
            }
            ensureChannel(context)
            val text = context.getString(R.string.download_summary, running, queued)
            val history = PendingIntent.getActivity(
                context, 1, Intent(context, DownloadHistoryActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            nm.notify(
                NOTIFICATION_SUMMARY_ID,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(context.getString(R.string.download_channel_name))
                    .setContentText(text)
                    .setSubText(text)
                    .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                    .setGroup(GROUP_ACTIVE)
                    .setGroupSummary(true)
                    .setSilent(true)
                    .setOngoing(true)
                    .setContentIntent(history)
                    .build(),
            )
        }
    }
}
