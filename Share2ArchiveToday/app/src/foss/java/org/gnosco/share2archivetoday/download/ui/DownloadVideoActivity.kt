package org.gnosco.share2archivetoday.download.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.gnosco.share2archivetoday.MainActivity
import org.gnosco.share2archivetoday.R
import org.gnosco.share2archivetoday.download.DownloadErrorMessages
import org.gnosco.share2archivetoday.download.OpenDownloadedMedia
import org.gnosco.share2archivetoday.download.history.DownloadHistoryStore
import org.gnosco.share2archivetoday.download.history.HistoryEntry
import org.gnosco.share2archivetoday.download.service.DownloadQueue
import org.gnosco.share2archivetoday.download.service.DownloadScheduler
import org.gnosco.share2archivetoday.ytdlp.DownloadNaming
import org.gnosco.share2archivetoday.ytdlp.Preset
import org.gnosco.share2archivetoday.ytdlp.PresetChoice
import org.gnosco.share2archivetoday.ytdlp.PresetLabels
import org.gnosco.share2archivetoday.ytdlp.ProbeResult
import org.gnosco.share2archivetoday.ytdlp.VideoTranscoder
import org.gnosco.share2archivetoday.ytdlp.YtDlpBridge
import org.gnosco.share2archivetoday.ytdlp.YtDlpFailureClassifier

/**
 * Share-target entry: clean URL -> duplicate check -> probe -> preset picker ->
 * optional cellular warning -> user-initiated download job.
 *
 * Three presets cover the people this app serves: Share (long videos, small file),
 * 1080p, and Archive (max fidelity plus metadata). yt-dlp picks the streams for each,
 * preferring AV1/Opus where offered since every supported device decodes them.
 */
class DownloadVideoActivity : MainActivity() {

    private val job = Job()
    /** (mime, codec name) of the hardware encoder a re-encode would use, or null. */
    private var encoder: Pair<String, String>? = null
    private val scope = CoroutineScope(Dispatchers.Main + job)
    private var pendingShareUrl: String? = null
    private var urlAwaitingVerification: String? = null

    override fun deferShareIntentHandling(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        if (deferShareIntentHandling()) {
            pendingShareUrl = intent?.let { extractUrlFromShare(it) }
                ?: intent?.getStringExtra(Intent.EXTRA_TEXT)
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIF,
            )
        }
        super.onCreate(savedInstanceState)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_NOTIF) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            // The download still runs (visible in the system Task Manager), just without
            // progress in the shade.
            Toast.makeText(this, R.string.download_notifications_denied, Toast.LENGTH_LONG).show()
        }
        pendingShareUrl?.let { url ->
            pendingShareUrl = null
            fourSteps(url)
        }
    }

    private fun extractUrlFromShare(intent: Intent): String? {
        if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain") return null
        return intent.getStringExtra(Intent.EXTRA_TEXT)?.let { extractUrl(it) }
    }

    override fun fourSteps(url: String) {
        val processed = processArchiveUrl(url)
        val cleaned = handleURL(processed)
        if (cleaned != url) Log.i(TAG, "Cleaned shared URL: $url -> $cleaned")

        val history = DownloadHistoryStore(this)
        val existing = history.findSuccessful(cleaned)
        if (existing != null && history.uriStillValid(this, existing)) {
            offerExisting(existing) { beginProbe(cleaned) }
            return
        }
        beginProbe(cleaned)
    }

    override fun shouldFinishAfterShareIntent(): Boolean = false

    private fun beginProbe(url: String) {
        val progress = AlertDialog.Builder(this)
            .setMessage(R.string.download_analyzing)
            .setCancelable(true)
            .setOnCancelListener { finish() }
            .create()
        progress.show()

        scope.launch {
            try {
                Log.i(TAG, "Probe starting for $url")
                val probe = withContext(Dispatchers.IO) {
                    YtDlpBridge.get(this@DownloadVideoActivity).probe(url)
                }
                encoder = withContext(Dispatchers.IO) { runCatching { VideoTranscoder.hardwareEncoder() }.getOrNull() }
                runCatching { progress.dismiss() }
                Log.i(TAG, "Probe ok: ${probe.title}, presets=${probe.presets.keys}")

                if (!probe.webpageUrl.isNullOrBlank() && url != probe.webpageUrl) {
                    Toast.makeText(applicationContext, R.string.download_playlist_first, Toast.LENGTH_LONG).show()
                }

                val history = DownloadHistoryStore(this@DownloadVideoActivity)
                val existing = history.findSuccessful(probe.webpageUrl ?: url)
                    ?: history.findSuccessfulByVideoId(probe.id)
                if (existing != null && history.uriStillValid(this@DownloadVideoActivity, existing)) {
                    offerExisting(existing) { showPresetPicker(url, probe) }
                    return@launch
                }
                showPresetPicker(url, probe)
            } catch (t: Throwable) {
                runCatching { progress.dismiss() }
                val kind = YtDlpFailureClassifier.classify(t)
                Log.e(TAG, "Probe failed kind=$kind", t)
                if (!isFinishing) {
                    val dialog = AlertDialog.Builder(this@DownloadVideoActivity)
                        .setTitle(DownloadErrorMessages.title(this@DownloadVideoActivity, t))
                        .setMessage(DownloadErrorMessages.message(this@DownloadVideoActivity, t))
                        .setOnCancelListener { finish() }
                    if (kind == YtDlpFailureClassifier.Kind.BOT_CHECK ||
                        kind == YtDlpFailureClassifier.Kind.PRIVATE_OR_LOGIN
                    ) {
                        dialog.setPositiveButton(R.string.download_verify_in_browser) { _, _ -> verifyInBrowser(url, kind) }
                        dialog.setNegativeButton(R.string.download_cancel) { _, _ -> finish() }
                    } else {
                        dialog.setPositiveButton(R.string.download_err_ok) { _, _ -> finish() }
                    }
                    dialog.show()
                }
            }
        }
    }

    /** The person passes the site's check in a real browser; then the probe runs again. */
    private fun verifyInBrowser(url: String, kind: YtDlpFailureClassifier.Kind) {
        urlAwaitingVerification = url
        val mode = if (kind == YtDlpFailureClassifier.Kind.PRIVATE_OR_LOGIN) {
            ChallengeActivity.MODE_SIGN_IN
        } else {
            ChallengeActivity.MODE_CHALLENGE
        }
        @Suppress("DEPRECATION")
        startActivityForResult(ChallengeActivity.intent(this, url, mode), REQ_CHALLENGE)
    }

    @Deprecated("Activity results without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CHALLENGE) return
        val url = urlAwaitingVerification
        urlAwaitingVerification = null
        if (resultCode == RESULT_OK && url != null) beginProbe(url) else finish()
    }

    private fun offerExisting(existing: HistoryEntry, onAgain: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(R.string.download_already_title)
            .setItems(
                arrayOf(
                    getString(R.string.download_open_existing),
                    getString(R.string.download_again),
                    getString(R.string.download_cancel),
                )
            ) { _, which ->
                when (which) {
                    0 -> {
                        OpenDownloadedMedia.open(this, android.net.Uri.parse(existing.mediaStoreUri!!))
                        window.decorView.post { finish() }
                    }
                    1 -> onAgain()
                    else -> finish()
                }
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun showPresetPicker(originalUrl: String, probe: ProbeResult) {
        val videoPresets = VIDEO_PRESETS.filter { it in probe.presets }
        val audio = probe.presets[Preset.AUDIO]
        if (videoPresets.isEmpty() && audio == null) {
            AlertDialog.Builder(this)
                .setTitle(R.string.download_err_title)
                .setMessage(R.string.download_err_no_formats)
                .setPositiveButton(R.string.download_err_ok) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }

        val content = layoutInflater.inflate(R.layout.dialog_download_quality, null)
        val cards = content.findViewById<LinearLayout>(R.id.quality_presets)
        val compat = Option(content, R.id.quality_compat, R.id.quality_compat_hint)
        val transcode = Option(content, R.id.quality_transcode, R.id.quality_transcode_hint)
        val comments = Option(content, R.id.quality_include_comments, R.id.quality_include_comments_hint)
        val originals = Option(content, R.id.quality_keep_originals, R.id.quality_keep_originals_hint)
        val timestamp = Option(content, R.id.quality_timestamp, R.id.quality_timestamp_hint)
        if (probe.isYouTube && !probe.jsChallengesSolved) {
            content.findViewById<View>(R.id.quality_js_notice).visibility = View.VISIBLE
        }
        if (probe.genericFallback) {
            content.findViewById<View>(R.id.quality_generic_notice).visibility = View.VISIBLE
        }
        val encoderName = encoder?.first?.let { if (it.endsWith("av01")) "AV1" else "HEVC" }
        encoderName?.let { transcode.box.text = getString(R.string.download_transcode, it) }

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        originals.box.isChecked = prefs.getBoolean(KEY_KEEP_ORIGINALS, false)
        timestamp.box.isChecked = prefs.getBoolean(KEY_TIMESTAMP, false)
        transcode.box.isChecked = prefs.getBoolean(KEY_TRANSCODE, true)
        val remembered = Preset.fromKey(prefs.getString(KEY_LAST_PRESET, null))
        compat.box.isChecked = remembered == Preset.SHARE_COMPAT
        var selected = (if (remembered == Preset.SHARE_COMPAT) Preset.SHARE else remembered)
            ?.takeIf { it in videoPresets }
            ?: videoPresets.firstOrNull { it == Preset.HD }
            ?: videoPresets.firstOrNull()
        val cardViews = mutableMapOf<Preset, View>()

        fun effective(preset: Preset): Preset =
            if (preset == Preset.SHARE && compat.box.isChecked && Preset.SHARE_COMPAT in probe.presets) {
                Preset.SHARE_COMPAT
            } else {
                preset
            }

        fun refreshOptions() {
            val preset = selected ?: return
            val archive = preset == Preset.ARCHIVE
            val choice = probe.presets[effective(preset)]
            compat.show(preset == Preset.SHARE && Preset.SHARE_COMPAT in probe.presets)
            transcode.show(
                !archive && encoderName != null && effective(preset) != Preset.SHARE_COMPAT &&
                    VideoTranscoder.isLegacyCodec(choice?.vcodec),
            )
            comments.show(archive)
            originals.show(archive)
            timestamp.show(archive)
        }

        fun select(preset: Preset) {
            selected = preset
            cardViews.forEach { (p, v) -> v.isActivated = p == preset }
            if (preset != Preset.ARCHIVE) comments.box.isChecked = false
            refreshOptions()
        }
        compat.box.setOnCheckedChangeListener { _, _ -> refreshOptions() }

        for (preset in videoPresets) {
            val choice = probe.presets.getValue(preset)
            val card = layoutInflater.inflate(R.layout.item_download_preset, cards, false)
            card.findViewById<TextView>(R.id.preset_title).text = getString(titleFor(preset))
            card.findViewById<TextView>(R.id.preset_detail).text =
                PresetLabels.detail(choice).ifEmpty { getString(R.string.download_size_unknown) }
            card.findViewById<TextView>(R.id.preset_description).text = getString(descriptionFor(preset))
            card.setOnClickListener { select(preset) }
            cards.addView(card)
            cardViews[preset] = card
        }
        selected?.let(::select)

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.download_pick_quality)
            .setView(content)
            .setNegativeButton(R.string.download_cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
        if (videoPresets.isNotEmpty()) {
            builder.setPositiveButton(R.string.download_pick_download) { _, _ ->
                val preset = effective(selected ?: return@setPositiveButton)
                val archive = preset == Preset.ARCHIVE
                prefs.edit()
                    .putString(KEY_LAST_PRESET, preset.key)
                    .apply { if (transcode.visible) putBoolean(KEY_TRANSCODE, transcode.box.isChecked) }
                    .apply {
                        if (archive) {
                            putBoolean(KEY_KEEP_ORIGINALS, originals.box.isChecked)
                            putBoolean(KEY_TIMESTAMP, timestamp.box.isChecked)
                        }
                    }
                    .apply()
                start(
                    originalUrl, probe, preset, probe.presets.getValue(preset),
                    Options(
                        includeComments = archive && comments.box.isChecked,
                        transcode = transcode.visible && transcode.box.isChecked,
                        keepOriginalStreams = archive && originals.box.isChecked,
                        timestampProof = archive && timestamp.box.isChecked,
                    ),
                )
            }
        }
        if (audio != null) {
            builder.setNeutralButton(R.string.download_audio_only) { _, _ ->
                start(originalUrl, probe, Preset.AUDIO, audio, Options())
            }
        }
        builder.show()
    }

    /** A checkbox and its hint, shown or hidden together. */
    private class Option(root: View, boxId: Int, hintId: Int) {
        val box: CheckBox = root.findViewById(boxId)
        private val hint: View = root.findViewById(hintId)
        val visible: Boolean get() = box.visibility == View.VISIBLE

        fun show(show: Boolean) {
            box.visibility = if (show) View.VISIBLE else View.GONE
            hint.visibility = box.visibility
        }
    }

    private data class Options(
        val includeComments: Boolean = false,
        val transcode: Boolean = false,
        val keepOriginalStreams: Boolean = false,
        val timestampProof: Boolean = false,
    )

    private fun start(
        originalUrl: String,
        probe: ProbeResult,
        preset: Preset,
        choice: PresetChoice,
        options: Options,
    ) {
        maybeWarnCellular(choice.estimatedBytes) { wifiOnly ->
            val pageUrl = probe.webpageUrl ?: originalUrl
            val downloadId = DownloadNaming.downloadId(
                pageUrl,
                choice.formatIds,
                preset.key + if (options.transcode) "+transcode" else "",
            )
            val scheduled = DownloadScheduler.start(
                this,
                url = pageUrl,
                title = probe.title,
                originalUrl = originalUrl,
                preset = preset,
                formatIds = choice.formatIds,
                includeComments = options.includeComments,
                estimatedBytes = choice.estimatedBytes,
                webpageUrl = probe.webpageUrl,
                videoId = probe.id,
                wifiOnly = wifiOnly,
                transcode = options.transcode,
                keepOriginalStreams = options.keepOriginalStreams,
                timestampProof = options.timestampProof,
            )
            val toast = when {
                !scheduled -> getString(R.string.download_schedule_failed)
                wifiOnly -> getString(R.string.download_waiting_for_wifi)
                !DownloadQueue.isScheduled(this, downloadId) -> {
                    val place = DownloadQueue.position(this, downloadId)
                    if (place != null) {
                        getString(R.string.download_queued_position, place)
                    } else {
                        getString(R.string.download_queued)
                    }
                }
                else -> getString(R.string.download_continue_in_notifications)
            }
            Toast.makeText(applicationContext, toast, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** @param onContinue receives true when the download should wait for an unmetered network. */
    private fun maybeWarnCellular(estimatedBytes: Long?, onContinue: (wifiOnly: Boolean) -> Unit) {
        if (!isMetered()) {
            onContinue(false)
            return
        }
        val size = PresetLabels.size(estimatedBytes) ?: getString(R.string.download_size_unknown)
        AlertDialog.Builder(this)
            .setTitle(R.string.download_cellular_title)
            .setMessage(getString(R.string.download_cellular_message) + "\n\n$size")
            .setPositiveButton(R.string.download_continue) { _, _ -> onContinue(false) }
            .setNeutralButton(R.string.download_wait_wifi) { _, _ -> onContinue(true) }
            .setNegativeButton(R.string.download_cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun isMetered(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    override fun onResume() {
        super.onResume()
        DownloadQueue.pump(this)
    }

    override fun onDestroy() {
        job.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadVideo"
        private const val REQ_NOTIF = 1001
        private const val REQ_CHALLENGE = 1002
        private const val PREFS = "download_prefs"
        private const val KEY_LAST_PRESET = "last_preset"
        private const val KEY_TRANSCODE = "transcode"
        private const val KEY_KEEP_ORIGINALS = "keep_originals"
        private const val KEY_TIMESTAMP = "timestamp_proof"
        private val VIDEO_PRESETS = listOf(Preset.SHARE, Preset.HD, Preset.ARCHIVE)

        private fun titleFor(preset: Preset): Int = when (preset) {
            Preset.SHARE, Preset.SHARE_COMPAT -> R.string.download_preset_share
            Preset.HD -> R.string.download_preset_hd
            Preset.ARCHIVE -> R.string.download_preset_archive
            Preset.AUDIO -> R.string.download_audio_only
        }

        private fun descriptionFor(preset: Preset): Int = when (preset) {
            Preset.SHARE, Preset.SHARE_COMPAT -> R.string.download_preset_share_desc
            Preset.HD -> R.string.download_preset_hd_desc
            Preset.ARCHIVE -> R.string.download_preset_archive_desc
            Preset.AUDIO -> R.string.download_audio_only
        }
    }
}
