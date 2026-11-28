package org.gnosco.share2archivetoday.download.history

import android.content.Context
import java.io.File

/**
 * Permanent app-private storage for archivist metadata (manifest, .info.json,
 * subtitles, thumbnail, log, …). Media files are published to public Downloads;
 * this bundle stays in internal storage until the history entry is removed.
 */
class ArchiveBundleStore(context: Context) {

    private val root =
        File(context.applicationContext.filesDir, "archive_bundles").also { it.mkdirs() }

    data class Artifact(
        val file: File,
        val kind: String,
        val displayName: String,
    )

    fun bundleDir(downloadId: String): File =
        File(root, downloadId).also { it.mkdirs() }

    fun exists(downloadId: String): Boolean =
        bundleDir(downloadId).isDirectory && listArtifacts(downloadId).isNotEmpty()

    fun listArtifacts(downloadId: String): List<Artifact> {
        val dir = File(root, downloadId)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.name }
            ?.map { file -> Artifact(file, kindFor(file.name), file.name) }
            ?: emptyList()
    }

    fun delete(downloadId: String) {
        File(root, downloadId).deleteRecursively()
    }

    fun clearAll() {
        root.listFiles()?.forEach { it.deleteRecursively() }
    }

    /** Copy [source] into the bundle as [destName], replacing any existing file. */
    fun putFile(downloadId: String, source: File, destName: String): File {
        val dest = File(bundleDir(downloadId), destName)
        source.copyTo(dest, overwrite = true)
        return dest
    }

    fun writeText(downloadId: String, destName: String, text: String): File {
        val dest = File(bundleDir(downloadId), destName)
        dest.writeText(text, Charsets.UTF_8)
        return dest
    }

    private fun kindFor(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".manifest.json") -> "manifest"
            lower.endsWith(".info.json") -> "infojson"
            lower.endsWith(".description") -> "description"
            lower.endsWith(".ytdlp.log") -> "log"
            lower.endsWith(".vtt") || lower.endsWith(".srt") ||
                lower.endsWith(".ass") || lower.endsWith(".ssa") -> "subtitle"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".png") || lower.endsWith(".webp") -> "thumbnail"
            else -> "other"
        }
    }
}
