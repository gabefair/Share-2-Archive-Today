package org.gnosco.share2archivetoday.download.history

import android.content.Context
import java.io.File

/**
 * Owns the per-download scratch directory.
 *
 * The directory is keyed by the deterministic download id, so a retry finds the chunks and
 * segments a previous attempt already fetched and NativeTransfer resumes from there.
 */
class BestPartialStore(context: Context) {

    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, "download_partials").also { it.mkdirs() }

    fun workDir(downloadId: String): File =
        File(root, downloadId).also { it.mkdirs() }

    fun clear(downloadId: String) {
        workDir(downloadId).deleteRecursively()
    }

    /**
     * Delete scratch directories left behind by downloads that failed and were never
     * resumed. Without this they accumulate in internal storage indefinitely.
     */
    fun gc(maxAgeMs: Long = DEFAULT_MAX_AGE_MS, keepIds: Set<String> = emptySet()): Int {
        // Bookkeeping from the role-based partial tracking this class used to do.
        appContext.deleteSharedPreferences(LEGACY_PREFS)
        val cutoff = System.currentTimeMillis() - maxAgeMs
        var removed = 0
        for (dir in root.listFiles().orEmpty()) {
            if (!dir.isDirectory || dir.name in keepIds) continue
            if (newestTimestamp(dir) > cutoff) continue
            if (dir.deleteRecursively()) removed++
        }
        return removed
    }

    private fun newestTimestamp(dir: File): Long =
        dir.walkTopDown().maxOfOrNull { it.lastModified() } ?: dir.lastModified()

    companion object {
        private const val LEGACY_PREFS = "download_best_partial"
        private const val DEFAULT_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    }
}
