package org.gnosco.share2archivetoday.download.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import org.gnosco.share2archivetoday.R
import org.gnosco.share2archivetoday.download.OpenDownloadedMedia
import org.gnosco.share2archivetoday.download.OpenArchiveBundle
import org.gnosco.share2archivetoday.download.history.ArchiveBundleStore
import org.gnosco.share2archivetoday.download.history.DownloadHistoryStore
import org.gnosco.share2archivetoday.download.history.HistoryEntry
import org.gnosco.share2archivetoday.ytdlp.DownloadsPublisher
import org.gnosco.share2archivetoday.ytdlp.SiteSessions
import org.gnosco.share2archivetoday.ytdlp.YtDlpBridge
import org.gnosco.share2archivetoday.ytdlp.YtDlpUpdater

/**
 * Floating history panel — opened from notifications or the share sheet.
 *
 * Swipe left on a row → open the file.
 * Swipe right → remove from history (with undo).
 * Tap → share.
 * Long-press → action sheet (summary + Details, Open, Retry, …).
 */
class DownloadHistoryActivity : Activity() {

    private lateinit var store: DownloadHistoryStore
    private lateinit var archiveBundles: ArchiveBundleStore
    private lateinit var listView: ListView
    private lateinit var subtitle: TextView
    private lateinit var swipeHint: TextView
    private lateinit var clearButton: Button
    private lateinit var emptyView: LinearLayout
    private lateinit var undoBar: View
    private lateinit var swipeController: HistorySwipeController
    private val mainHandler = Handler(Looper.getMainLooper())
    private var entries: List<HistoryEntry> = emptyList()
    private var pendingUndo: HistoryEntry? = null
    private var undoHideRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DownloadHistoryStore(this)
        archiveBundles = ArchiveBundleStore(this)
        setContentView(R.layout.activity_download_history)

        subtitle = findViewById(R.id.history_subtitle)
        swipeHint = findViewById(R.id.history_swipe_hint)
        listView = findViewById(R.id.history_list)
        clearButton = findViewById(R.id.history_clear)
        emptyView = findViewById(R.id.history_empty)
        undoBar = findViewById(R.id.history_undo_bar)
        findViewById<Button>(R.id.history_close).setOnClickListener { finish() }
        findViewById<Button>(R.id.history_more).setOnClickListener { showMoreMenu() }
        findViewById<Button>(R.id.history_undo).setOnClickListener { undoDelete() }
        clearButton.setOnClickListener { confirmClear() }

        // A delete whose undo window ended while the panel was closed (or the process died).
        store.expiredPendingDeletes(UNDO_MS).forEach(::finalizeDelete)

        listView.adapter = HistoryAdapter()
        swipeController = HistorySwipeController(
            listView = listView,
            onOpen = { position ->
                if (position in entries.indices) openEntry(entries[position])
            },
            onDelete = { position ->
                if (position in entries.indices) deleteEntry(entries[position], offerUndo = true)
            },
        )
        swipeController.attach()
        listView.setOnItemClickListener { _, _, position, _ ->
            if (swipeController.shouldSuppressItemInteraction()) return@setOnItemClickListener
            shareFromRow(entries[position])
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            // Consume the event either way so a mid-swipe long-press never opens the sheet.
            if (swipeController.shouldSuppressItemInteraction()) return@setOnItemLongClickListener true
            showEntryActions(entries[position])
            true
        }

        reload()
    }

    override fun onResume() {
        super.onResume()
        if (::store.isInitialized) reload()
        val pump = org.gnosco.share2archivetoday.download.service.DownloadQueue
        pump.pruneCompleted(this)
        pump.pump(this)
    }

    override fun onDestroy() {
        // Leaving the panel ends the undo window; finish the delete rather than dropping it.
        finalizePendingUndo()
        super.onDestroy()
    }

    private fun shareFromRow(entry: HistoryEntry) {
        val canOpen = entry.success && store.uriStillValid(this, entry)
        shareEntry(entry, buildEntryDetailText(entry, canOpen), canOpen)
    }

    private fun openEntry(entry: HistoryEntry) {
        val canOpen = entry.success && store.uriStillValid(this, entry)
        if (!canOpen) {
            Toast.makeText(this, R.string.download_file_missing, Toast.LENGTH_SHORT).show()
            return
        }
        OpenDownloadedMedia.open(this, Uri.parse(entry.mediaStoreUri!!))
    }

    private fun deleteEntry(entry: HistoryEntry, offerUndo: Boolean) {
        val hasMeta = entry.hasArchiveBundle || archiveBundles.exists(entry.id)
        if (hasMeta) {
            confirmDeleteWithArchiveMetadata(entry)
            return
        }
        if (offerUndo) {
            store.markPendingDelete(entry.id)
            showUndo(entry)
        } else {
            finalizePendingUndo()
            finalizeDelete(entry)
        }
        reload()
    }

    /** Removes the files first, then the row, so a crash in between leaves a retryable row. */
    private fun finalizeDelete(entry: HistoryEntry) {
        forgetPublishedFiles(entry, mediaOnly = false)
        store.remove(entry.id, deleteArchiveBundle = true)
    }

    /**
     * Archivist metadata lives in app storage until the history row is removed.
     * Ask whether to move those files into Downloads before forgetting the download
     * (history + published media).
     */
    private fun confirmDeleteWithArchiveMetadata(entry: HistoryEntry) {
        val artifacts = archiveBundles.listArtifacts(entry.id)
        AlertDialog.Builder(this)
            .setTitle(R.string.download_delete_meta_title)
            .setMessage(
                getString(R.string.download_delete_meta_message, artifacts.size.coerceAtLeast(1)),
            )
            .setPositiveButton(R.string.download_move_meta_to_downloads) { _, _ ->
                val count = OpenArchiveBundle.exportAllToDownloads(
                    this,
                    artifacts.map { it.file },
                    entry.storageFolder,
                )
                store.remove(entry.id, deleteArchiveBundle = true)
                // Keep the just-exported sidecars; remove video/audio only.
                forgetPublishedFiles(entry, mediaOnly = true)
                finalizePendingUndo()
                Toast.makeText(
                    this,
                    if (count > 0) {
                        getString(R.string.download_meta_moved_and_forgotten, count)
                    } else {
                        getString(R.string.download_export_failed)
                    },
                    Toast.LENGTH_LONG,
                ).show()
                reload()
            }
            .setNeutralButton(R.string.download_discard_meta) { _, _ ->
                store.remove(entry.id, deleteArchiveBundle = true)
                forgetPublishedFiles(entry, mediaOnly = false)
                finalizePendingUndo()
                Toast.makeText(this, R.string.download_history_removed, Toast.LENGTH_SHORT).show()
                reload()
            }
            .setNegativeButton(R.string.download_cancel, null)
            .show()
    }

    private fun forgetPublishedFiles(entry: HistoryEntry, mediaOnly: Boolean) {
        DownloadsPublisher.forgetPublished(
            this,
            entry.mediaStoreUri,
            entry.storageFolder,
            mediaOnly = mediaOnly,
        )
    }

    private fun showUndo(entry: HistoryEntry) {
        // Only one undo is offered at a time; the previous delete becomes final.
        finalizePendingUndo()
        pendingUndo = entry
        undoBar.visibility = View.VISIBLE
        val runnable = Runnable { finalizePendingUndo() }
        undoHideRunnable = runnable
        mainHandler.postDelayed(runnable, UNDO_MS)
    }

    private fun finalizePendingUndo() {
        undoHideRunnable?.let(mainHandler::removeCallbacks)
        undoHideRunnable = null
        val pending = pendingUndo
        pendingUndo = null
        if (::undoBar.isInitialized) undoBar.visibility = View.GONE
        if (pending != null) finalizeDelete(pending)
    }

    private fun undoDelete() {
        val entry = pendingUndo ?: return
        undoHideRunnable?.let(mainHandler::removeCallbacks)
        undoHideRunnable = null
        pendingUndo = null
        undoBar.visibility = View.GONE
        store.clearPendingDelete(entry.id)
        reload()
    }

    private fun reload() {
        entries = store.visible()
        val hasEntries = entries.isNotEmpty()
        listView.visibility = if (hasEntries) View.VISIBLE else View.GONE
        emptyView.visibility = if (hasEntries) View.GONE else View.VISIBLE
        swipeHint.visibility = if (hasEntries) View.VISIBLE else View.GONE
        clearButton.isEnabled = hasEntries

        if (hasEntries) {
            subtitle.text = getString(R.string.download_history_count, entries.size)
            (listView.adapter as HistoryAdapter).notifyDataSetChanged()
        } else {
            subtitle.text = getString(R.string.download_history_empty)
        }
    }

    private fun confirmClear() {
        val snapshot = entries.toList()
        val withMeta = snapshot.count { it.hasArchiveBundle || archiveBundles.exists(it.id) }
        val message = if (withMeta > 0) {
            getString(R.string.download_history_clear_meta_confirm, withMeta)
        } else {
            getString(R.string.download_history_clear_confirm)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.download_history_clear)
            .setMessage(message)
            .setNegativeButton(R.string.download_cancel, null)
        if (withMeta > 0) {
            builder
                .setPositiveButton(R.string.download_move_meta_to_downloads) { _, _ ->
                    finalizePendingUndo()
                    var moved = 0
                    for (entry in snapshot) {
                        val artifacts = archiveBundles.listArtifacts(entry.id)
                        if (artifacts.isNotEmpty()) {
                            moved += OpenArchiveBundle.exportAllToDownloads(
                                this,
                                artifacts.map { it.file },
                                entry.storageFolder,
                            )
                        }
                        forgetPublishedFiles(entry, mediaOnly = artifacts.isNotEmpty())
                    }
                    store.clear(deleteArchiveBundles = true)
                    Toast.makeText(
                        this,
                        getString(R.string.download_history_cleared_meta_moved, moved),
                        Toast.LENGTH_LONG,
                    ).show()
                    reload()
                }
                .setNeutralButton(R.string.download_discard_meta) { _, _ ->
                    finalizePendingUndo()
                    for (entry in snapshot) {
                        forgetPublishedFiles(entry, mediaOnly = false)
                    }
                    store.clear(deleteArchiveBundles = true)
                    Toast.makeText(this, R.string.download_history_cleared, Toast.LENGTH_SHORT).show()
                    reload()
                }
        } else {
            builder.setPositiveButton(R.string.download_history_clear) { _, _ ->
                finalizePendingUndo()
                for (entry in snapshot) {
                    forgetPublishedFiles(entry, mediaOnly = false)
                }
                store.clear(deleteArchiveBundles = true)
                Toast.makeText(this, R.string.download_history_cleared, Toast.LENGTH_SHORT).show()
                reload()
            }
        }
        builder.show()
    }

    private fun showEntryActions(entry: HistoryEntry) {
        val canOpen = entry.success && store.uriStillValid(this, entry)
        val detailText = buildEntryDetailText(entry, canOpen)
        // Keep the message short: AlertDialog + setMessage + setItems often collapses
        // the action list (Share disappears below a long URL wall of text).
        val summary = buildEntrySummary(entry, canOpen)
        val items = mutableListOf<String>()
        if (canOpen) items.add(getString(R.string.download_open))
        items.add(getString(R.string.download_share))
        items.add(getString(R.string.download_archive_page))
        val metaFiles = archiveBundles.listArtifacts(entry.id)
        if (metaFiles.isNotEmpty()) {
            items.add(getString(R.string.download_archive_metadata_count, metaFiles.size))
        }
        val botCheck = !entry.success && entry.error == getString(R.string.download_err_bot_check)
        if (botCheck) items.add(getString(R.string.download_verify_in_browser))
        if (!entry.success && entry.retry != null) {
            items.add(getString(R.string.download_retry))
        }
        items.add(getString(R.string.download_again))
        items.add(getString(R.string.download_details))
        items.add(getString(R.string.download_copy_url))
        items.add(getString(R.string.download_delete_entry))
        items.add(getString(R.string.download_cancel))

        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setMessage(summary)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    getString(R.string.download_open) -> openEntry(entry)
                    getString(R.string.download_share) -> shareEntry(entry, detailText, canOpen)
                    getString(R.string.download_archive_page) -> archivePage(entry)
                    getString(R.string.download_archive_metadata_count, metaFiles.size) ->
                        showArchiveMetadataMenu(entry, metaFiles)
                    getString(R.string.download_retry) -> retryEntry(entry)
                    getString(R.string.download_verify_in_browser) -> {
                        startActivity(ChallengeActivity.intent(this, entry.url, retryDownloadId = entry.id))
                        finish()
                    }
                    getString(R.string.download_again) -> {
                        startActivity(
                            Intent(this, DownloadVideoActivity::class.java).apply {
                                action = Intent.ACTION_SEND
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, entry.url)
                            },
                        )
                        finish()
                    }
                    getString(R.string.download_details) -> showEntryDetails(entry, detailText)
                    getString(R.string.download_copy_url) -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("url", entry.url))
                        Toast.makeText(this, R.string.download_url_copied, Toast.LENGTH_SHORT).show()
                    }
                    getString(R.string.download_delete_entry) -> deleteEntry(entry, offerUndo = true)
                }
            }
            .show()
    }

    private fun showArchiveMetadataMenu(
        entry: HistoryEntry,
        artifacts: List<ArchiveBundleStore.Artifact>,
    ) {
        val fileLabels = artifacts.map { artifactLabel(it) }
        val bulkLabels = listOf(
            getString(R.string.download_export_all),
            getString(R.string.download_share_all),
        )
        val allLabels = fileLabels + bulkLabels
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setItems(allLabels.toTypedArray()) { _, which ->
                when {
                    which < artifacts.size ->
                        showArtifactActions(entry, artifacts[which])
                    which == artifacts.size ->
                        exportAllMetadata(entry, artifacts)
                    else -> OpenArchiveBundle.share(this, artifacts.map { it.file })
                }
            }
            .setNegativeButton(R.string.download_cancel, null)
            .show()
    }

    private fun showArtifactActions(
        entry: HistoryEntry,
        artifact: ArchiveBundleStore.Artifact,
    ) {
        val actions = mutableListOf(
            getString(R.string.download_open),
            getString(R.string.download_share),
            getString(R.string.download_export_to_downloads),
        )
        if (artifact.kind in TEXT_KINDS) {
            actions.add(getString(R.string.download_copy_text))
        }
        AlertDialog.Builder(this)
            .setTitle(artifact.displayName)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.download_open) ->
                        OpenArchiveBundle.open(this, artifact.file)
                    getString(R.string.download_share) ->
                        OpenArchiveBundle.share(this, listOf(artifact.file))
                    getString(R.string.download_export_to_downloads) ->
                        exportMetadataFile(entry, artifact)
                    getString(R.string.download_copy_text) ->
                        copyTextFile(artifact.file)
                }
            }
            .setNegativeButton(R.string.download_cancel, null)
            .show()
    }

    private fun exportMetadataFile(entry: HistoryEntry, artifact: ArchiveBundleStore.Artifact) {
        val ok = OpenArchiveBundle.exportToDownloads(
            this,
            artifact.file,
            artifact.displayName,
            entry.storageFolder,
        )
        Toast.makeText(
            this,
            if (ok) R.string.download_exported else R.string.download_export_failed,
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun exportAllMetadata(
        entry: HistoryEntry,
        artifacts: List<ArchiveBundleStore.Artifact>,
    ) {
        val count = OpenArchiveBundle.exportAllToDownloads(
            this,
            artifacts.map { it.file },
            entry.storageFolder,
        )
        Toast.makeText(
            this,
            if (count > 0) getString(R.string.download_exported) + " ($count)"
            else getString(R.string.download_export_failed),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun copyTextFile(file: java.io.File) {
        val text = runCatching { file.readText() }.getOrNull()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, R.string.download_export_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(file.name, text))
        Toast.makeText(this, R.string.download_text_copied, Toast.LENGTH_SHORT).show()
    }

    private fun artifactLabel(artifact: ArchiveBundleStore.Artifact): String {
        val size = formatSize(artifact.file.length())
        val kind = when (artifact.kind) {
            "manifest" -> "manifest"
            "infojson" -> "info.json"
            "description" -> "description"
            "subtitle" -> "subtitle"
            "thumbnail" -> "thumbnail"
            "log" -> "log"
            else -> artifact.kind
        }
        return "${artifact.displayName} · $kind · $size"
    }

    private fun showEntryDetails(entry: HistoryEntry, detailText: String) {
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setMessage(detailText)
            .setPositiveButton(R.string.download_copy_url) { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("url", entry.url))
                Toast.makeText(this, R.string.download_url_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.download_err_ok, null)
            .show()
    }

    /** Site sessions and the yt-dlp version: the closest thing this panel has to settings. */
    private fun showMoreMenu() {
        val app = applicationContext
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += getString(R.string.settings_signin_youtube) to {
            startActivity(ChallengeActivity.intent(this, ChallengeActivity.YOUTUBE_SIGN_IN_URL, ChallengeActivity.MODE_SIGN_IN))
        }
        actions += getString(R.string.settings_signin_site) to { promptSignInSite() }
        if (SiteSessions.hasSession(this)) {
            actions += getString(R.string.settings_clear_sessions) to {
                SiteSessions.clear(this)
                Thread { runCatching { YtDlpBridge.peek()?.refreshSessions() } }.start()
                Toast.makeText(this, R.string.settings_sessions_cleared, Toast.LENGTH_SHORT).show()
            }
        }
        val bridge = YtDlpBridge.peek()
        val version = bridge?.version ?: "…"
        if (YtDlpUpdater.enabled) {
            actions += getString(R.string.settings_update_ytdlp, version) to { updateYtdlp() }
        }
        if (bridge?.updatedVersion != null) {
            actions += getString(R.string.settings_revert_ytdlp) to {
                runInBackground(
                    work = { bridge.revertToBundled(); bridge.version },
                    done = { v -> getString(R.string.settings_ytdlp_reverted, v) },
                )
            }
        }
        AlertDialog.Builder(this)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton(R.string.download_cancel, null)
            .show()
    }

    private fun promptSignInSite() {
        val input = EditText(this).apply {
            hint = "https://"
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_signin_site_prompt)
            .setView(input)
            .setPositiveButton(R.string.download_continue) { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isNotEmpty()) {
                    val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
                    startActivity(ChallengeActivity.intent(this, url, ChallengeActivity.MODE_SIGN_IN))
                }
            }
            .setNegativeButton(R.string.download_cancel, null)
            .show()
    }

    private fun updateYtdlp() {
        val app = applicationContext
        runInBackground(
            work = {
                val bridge = YtDlpBridge.get(app)
                YtDlpUpdater(app, bridge).update()
            },
            done = { outcome ->
                when (outcome) {
                    is YtDlpUpdater.Outcome.Installed -> getString(R.string.settings_ytdlp_updated, outcome.version)
                    is YtDlpUpdater.Outcome.UpToDate -> getString(R.string.settings_ytdlp_current, outcome.version)
                    is YtDlpUpdater.Outcome.Disabled -> getString(R.string.settings_ytdlp_updates_disabled)
                }
            },
        )
    }

    /** Runs [work] off the main thread behind a progress dialog, then toasts the outcome. */
    private fun <T> runInBackground(work: () -> T, done: (T) -> String) {
        val progress = AlertDialog.Builder(this)
            .setMessage(R.string.settings_working)
            .setCancelable(false)
            .show()
        Thread {
            val result = runCatching(work)
            mainHandler.post {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@post
                val message = result.fold(
                    onSuccess = done,
                    onFailure = { getString(R.string.settings_ytdlp_update_failed, it.message ?: it.javaClass.simpleName) },
                )
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun buildEntrySummary(entry: HistoryEntry, canOpen: Boolean): String =
        buildString {
            append(formatRelativeTime(entry.timestamp))
            entry.estimatedBytes?.takeIf { it > 0 }?.let {
                append(" · ")
                append(formatSize(it))
            }
            urlHost(entry.url)?.let {
                append("\n")
                append(it)
            }
            when {
                !entry.success -> {
                    append("\n")
                    append(entry.error?.take(80) ?: getString(R.string.download_status_fail))
                }
                !canOpen -> {
                    append("\n")
                    append(getString(R.string.download_file_missing))
                }
            }
        }

    private fun retryEntry(entry: HistoryEntry) {
        val ok = org.gnosco.share2archivetoday.download.service.DownloadScheduler.retry(this, entry)
        Toast.makeText(
            this,
            if (ok) R.string.download_retry_started else R.string.download_retry_unavailable,
            Toast.LENGTH_SHORT,
        ).show()
        if (ok) finish()
    }

    /** Snapshot the page the media came from, so the download keeps its context. */
    private fun archivePage(entry: HistoryEntry) {
        val intent = Intent(
            Intent.ACTION_VIEW,
            android.net.Uri.parse(
                org.gnosco.share2archivetoday.ArchiveToday.submissionUrl(entry.url),
            ),
        )
        runCatching { startActivity(intent) }
            .onFailure { Toast.makeText(this, R.string.download_no_browser, Toast.LENGTH_LONG).show() }
    }

    private fun buildEntryDetailText(entry: HistoryEntry, canOpen: Boolean): String =
        buildString {
            append(entry.title)
            append("\n\n")
            append(formatRelativeTime(entry.timestamp))
            entry.estimatedBytes?.takeIf { it > 0 }?.let {
                append(" · ")
                append(formatSize(it))
            }
            urlHost(entry.url)?.let {
                append("\n")
                append(it)
            }
            if (!entry.success) {
                append("\n\n")
                append(entry.error?.take(240) ?: getString(R.string.download_status_fail))
            } else if (!canOpen) {
                append("\n\n")
                append(getString(R.string.download_file_missing))
            }
            entry.contentHash?.takeIf { it.isNotBlank() }?.let {
                append("\n\nSHA-256: ")
                append(it)
            }
            entry.storageFolder?.takeIf { it.isNotBlank() }?.let {
                append("\nFolder: Downloaded Videos/")
                append(it)
            }
            entry.timestampSummary?.let {
                append("\n\n")
                append(it)
            }
            append("\n\n")
            append(entry.url)
        }

    private fun shareEntry(entry: HistoryEntry, detailText: String, canOpen: Boolean) {
        val shareText = detailText
        val intent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_SUBJECT, entry.title)
            putExtra(Intent.EXTRA_TEXT, shareText)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (canOpen && !entry.mediaStoreUri.isNullOrBlank()) {
            val uri = Uri.parse(entry.mediaStoreUri)
            val mime = contentResolver.getType(uri)?.takeIf { it.isNotBlank() } ?: "video/*"
            intent.type = mime
            intent.putExtra(Intent.EXTRA_STREAM, uri)
            intent.clipData = ClipData.newUri(contentResolver, entry.title, uri)
        } else {
            intent.type = "text/plain"
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.download_share_via)))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.download_share_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun formatRelativeTime(timestamp: Long): String =
        DateUtils.getRelativeDateTimeString(
            this,
            timestamp,
            DateUtils.MINUTE_IN_MILLIS,
            DateUtils.WEEK_IN_MILLIS,
            DateUtils.FORMAT_ABBREV_RELATIVE,
        ).toString()

    private fun urlHost(url: String): String? =
        runCatching { Uri.parse(url).host?.removePrefix("www.") }.getOrNull()

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        }
    }

    private inner class HistoryAdapter : BaseAdapter() {
        override fun getCount(): Int = entries.size
        override fun getItem(position: Int): HistoryEntry = entries[position]
        override fun getItemId(position: Int): Long = entries[position].id.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_download_history, parent, false)
            if (::swipeController.isInitialized) swipeController.resetRow(view)

            val entry = entries[position]
            val status = view.findViewById<TextView>(R.id.row_status)
            val meta = view.findViewById<TextView>(R.id.row_meta)
            val title = view.findViewById<TextView>(R.id.row_title)
            val detail = view.findViewById<TextView>(R.id.row_detail)
            val chevron = view.findViewById<TextView>(R.id.row_chevron)

            title.text = entry.title
            meta.text = formatRelativeTime(entry.timestamp)

            val canOpen = entry.success && store.uriStillValid(this@DownloadHistoryActivity, entry)
            chevron.visibility = if (canOpen) View.VISIBLE else View.GONE

            when {
                entry.success && canOpen -> {
                    status.text = getString(R.string.download_status_ok)
                    status.setTextColor(0xFF1B5E20.toInt())
                    status.setBackgroundResource(R.drawable.bg_history_status)
                    bindDetail(detail, entry, showSize = true)
                }
                entry.success -> {
                    status.text = getString(R.string.download_status_missing)
                    status.setTextColor(0xFFE65100.toInt())
                    status.setBackgroundResource(R.drawable.bg_history_status_missing)
                    bindDetail(detail, entry, showSize = false, fallback = getString(R.string.download_file_missing))
                }
                else -> {
                    status.text = getString(R.string.download_status_fail)
                    status.setTextColor(0xFFB71C1C.toInt())
                    status.setBackgroundResource(R.drawable.bg_history_status_fail)
                    val err = entry.error?.take(120)
                    bindDetail(detail, entry, showSize = false, fallback = err)
                }
            }
            return view
        }

        private fun bindDetail(
            detail: TextView,
            entry: HistoryEntry,
            showSize: Boolean,
            fallback: String? = null,
        ) {
            val host = urlHost(entry.url)
            val size = entry.estimatedBytes?.takeIf { it > 0 && showSize }?.let { formatSize(it) }
            val text = when {
                host != null && size != null -> "$host · $size"
                host != null -> host
                size != null -> size
                !fallback.isNullOrBlank() -> fallback
                else -> null
            }
            if (text.isNullOrBlank()) {
                detail.visibility = View.GONE
            } else {
                detail.visibility = View.VISIBLE
                detail.text = text
            }
        }
    }

    companion object {
        private const val UNDO_MS = 5_000L
        private val TEXT_KINDS = setOf("manifest", "infojson", "description", "log", "subtitle")
    }
}
