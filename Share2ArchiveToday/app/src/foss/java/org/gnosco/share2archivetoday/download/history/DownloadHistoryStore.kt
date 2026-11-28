package org.gnosco.share2archivetoday.download.history

import android.content.Context
import android.net.Uri
import org.gnosco.share2archivetoday.download.service.DownloadRequest
import org.json.JSONArray
import org.json.JSONObject

data class HistoryEntry(
    val id: String,
    val url: String,
    val title: String,
    val mediaStoreUri: String?,
    val success: Boolean,
    val error: String?,
    val timestamp: Long,
    val estimatedBytes: Long?,
    /** Canonical single-video URL from yt-dlp; used to match playlist vs direct shares. */
    val webpageUrl: String? = null,
    /** yt-dlp video id when known. */
    val videoId: String? = null,
    /** The request that produced this row; Retry re-runs it with the same id (resumes). */
    val retry: DownloadRequest? = null,
    /** Archivist metadata (manifest, sidecars) kept in app-private storage. */
    val hasArchiveBundle: Boolean = false,
    /** SHA-256 of the primary published media file. */
    val contentHash: String? = null,
    /**
     * Per-download folder under `Downloaded Videos`, e.g. `Clip [abc123]`.
     * Used when exporting archivist metadata next to the media.
     */
    val storageFolder: String? = null,
    /**
     * Set while the user can still undo a delete. The row and its files stay intact until
     * the deletion is finalized, so history and Downloads can never disagree.
     */
    val pendingDeleteAt: Long? = null,
    /** Human-readable result of the RFC 3161 / OpenTimestamps requests, when asked for. */
    val timestampSummary: String? = null,
)

/** Tiny JSON-backed download history (no launcher UI dependency). */
class DownloadHistoryStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(): List<HistoryEntry> {
        val raw = prefs.getString(KEY, "[]") ?: "[]"
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                add(parse(arr.getJSONObject(i)))
            }
        }.sortedByDescending { it.timestamp }
    }

    /** Entries the UI should show: everything not awaiting a finalized delete. */
    fun visible(): List<HistoryEntry> = all().filter { it.pendingDeleteAt == null }

    fun findSuccessful(url: String): HistoryEntry? =
        visible().firstOrNull { it.success && urlsMatch(it, url) && !it.mediaStoreUri.isNullOrBlank() }

    fun findSuccessfulByVideoId(videoId: String?): HistoryEntry? {
        if (videoId.isNullOrBlank()) return null
        return visible().firstOrNull {
            it.success && it.videoId == videoId && !it.mediaStoreUri.isNullOrBlank()
        }
    }

    fun findById(id: String): HistoryEntry? = all().firstOrNull { it.id == id }

    fun add(entry: HistoryEntry) {
        val list = all().toMutableList()
        list.removeAll { it.id == entry.id }
        list.add(0, entry)
        val kept = list.take(MAX_ENTRIES)
        persist(kept)
        // Trimmed rows are no longer reachable from the UI, so their bundles would leak.
        val keptIds = kept.mapTo(HashSet()) { it.id }
        val bundles = ArchiveBundleStore(appContext)
        list.drop(MAX_ENTRIES).forEach { if (it.id !in keptIds) bundles.delete(it.id) }
    }

    fun markPendingDelete(id: String, at: Long = System.currentTimeMillis()) {
        update(id) { it.copy(pendingDeleteAt = at) }
    }

    fun clearPendingDelete(id: String) {
        update(id) { it.copy(pendingDeleteAt = null) }
    }

    /** Pending deletes whose undo window has passed (e.g. the panel was closed or killed). */
    fun expiredPendingDeletes(olderThanMs: Long, now: Long = System.currentTimeMillis()): List<HistoryEntry> =
        all().filter { e -> e.pendingDeleteAt?.let { now - it >= olderThanMs } == true }

    private fun update(id: String, transform: (HistoryEntry) -> HistoryEntry) {
        persist(all().map { if (it.id == id) transform(it) else it })
    }

    fun remove(id: String, deleteArchiveBundle: Boolean = true) {
        persist(all().filterNot { it.id == id })
        if (deleteArchiveBundle) {
            ArchiveBundleStore(appContext).delete(id)
        }
    }

    fun clear(deleteArchiveBundles: Boolean = true) {
        prefs.edit().putString(KEY, "[]").apply()
        if (deleteArchiveBundles) {
            ArchiveBundleStore(appContext).clearAll()
        }
    }

    private fun persist(list: List<HistoryEntry>) {
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun uriStillValid(context: Context, entry: HistoryEntry): Boolean {
        val uri = entry.mediaStoreUri?.let(Uri::parse) ?: return false
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
    }

    private fun urlsMatch(entry: HistoryEntry, url: String): Boolean {
        if (entry.url == url) return true
        if (!entry.webpageUrl.isNullOrBlank() && entry.webpageUrl == url) return true
        return false
    }

    private fun parse(o: JSONObject) = HistoryEntry(
        id = o.getString("id"),
        url = o.getString("url"),
        title = o.optString("title"),
        mediaStoreUri = o.optString("mediaStoreUri").ifEmpty { null },
        success = o.optBoolean("success"),
        error = o.optString("error").ifEmpty { null },
        timestamp = o.optLong("timestamp"),
        estimatedBytes = if (o.isNull("estimatedBytes")) null else o.getLong("estimatedBytes"),
        webpageUrl = o.optString("webpageUrl").ifEmpty { null },
        videoId = o.optString("videoId").ifEmpty { null },
        retry = o.optJSONObject("retry")?.let {
            runCatching { DownloadRequest.fromJson(it, o.getString("id"), o.optString("title")) }.getOrNull()
        },
        hasArchiveBundle = o.optBoolean("hasArchiveBundle"),
        contentHash = o.optString("contentHash").ifEmpty { null },
        storageFolder = o.optString("storageFolder").ifEmpty { null },
        pendingDeleteAt = if (o.isNull("pendingDeleteAt")) null else o.optLong("pendingDeleteAt"),
        timestampSummary = o.optString("timestampSummary").ifEmpty { null },
    )

    private fun toJson(e: HistoryEntry) = JSONObject().apply {
        put("id", e.id)
        put("url", e.url)
        put("title", e.title)
        put("mediaStoreUri", e.mediaStoreUri)
        put("success", e.success)
        put("error", e.error)
        put("timestamp", e.timestamp)
        put("estimatedBytes", e.estimatedBytes)
        put("webpageUrl", e.webpageUrl)
        put("videoId", e.videoId)
        put("hasArchiveBundle", e.hasArchiveBundle)
        put("contentHash", e.contentHash)
        put("storageFolder", e.storageFolder)
        e.pendingDeleteAt?.let { put("pendingDeleteAt", it) }
        e.timestampSummary?.let { put("timestampSummary", it) }
        e.retry?.let { put("retry", it.toJson()) }
    }

    companion object {
        private const val PREFS = "download_history"
        private const val KEY = "entries"
        private const val MAX_ENTRIES = 200
    }
}
