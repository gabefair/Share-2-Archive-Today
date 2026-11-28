package org.gnosco.share2archivetoday.download

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import org.gnosco.share2archivetoday.R
import org.gnosco.share2archivetoday.ytdlp.DownloadsPublisher
import org.gnosco.share2archivetoday.ytdlp.MediaTypes

/** Open, share, or export archivist metadata from app-private storage. */
object OpenArchiveBundle {

    private const val TAG = "OpenArchiveBundle"
    private const val AUTHORITY_SUFFIX = ".archivefiles"

    fun authority(context: Context): String =
        context.packageName + AUTHORITY_SUFFIX

    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, authority(context), file)

    fun open(activity: Activity, file: File) {
        val uri = uriFor(activity, file)
        val mime = MediaTypes.sidecarMime(file.name)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            clipData = ClipData.newUri(activity.contentResolver, file.name, uri)
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(
                Intent.createChooser(intent, activity.getString(R.string.download_open_with)).apply {
                    clipData = intent.clipData
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.download_no_viewer, Toast.LENGTH_LONG).show()
        }
    }

    fun share(activity: Activity, files: List<File>) {
        if (files.isEmpty()) return
        val intent = if (files.size == 1) {
            val file = files.first()
            Intent(Intent.ACTION_SEND).apply {
                type = MediaTypes.sidecarMime(file.name)
                putExtra(Intent.EXTRA_STREAM, uriFor(activity, file))
                clipData = ClipData.newUri(activity.contentResolver, file.name, uriFor(activity, file))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            val uris = files.map { uriFor(activity, it) }
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                val clip = ClipData.newUri(
                    activity.contentResolver,
                    files.first().name,
                    uris.first(),
                )
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        try {
            activity.startActivity(
                Intent.createChooser(intent, activity.getString(R.string.download_share_via)),
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.download_share_failed, Toast.LENGTH_LONG).show()
        }
    }

    fun exportToDownloads(
        context: Context,
        file: File,
        displayName: String,
        storageFolder: String? = null,
    ): Boolean =
        runCatching {
            DownloadsPublisher.publish(
                context,
                file,
                displayName,
                MediaTypes.sidecarMime(file.name),
                storageFolder?.takeIf { it.isNotBlank() },
            )
            true
        }.onFailure { Log.w(TAG, "Export of ${file.name} failed", it) }
            .getOrDefault(false)

    fun exportAllToDownloads(
        context: Context,
        files: List<File>,
        storageFolder: String? = null,
    ): Int {
        var ok = 0
        for (file in files) {
            if (exportToDownloads(context, file, file.name, storageFolder)) ok++
        }
        return ok
    }
}
