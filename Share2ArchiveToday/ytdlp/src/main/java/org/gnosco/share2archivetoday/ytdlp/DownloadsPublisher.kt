package org.gnosco.share2archivetoday.ytdlp

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest

/** Publishes completed media into the public Downloads collection (MediaStore, API 34+). */
object DownloadsPublisher {

    const val ROOT_DIR = "Share2Archive"
    /** Parent folder under [ROOT_DIR] for every saved video/audio download. */
    const val VIDEOS_DIR = "Downloaded Videos"
    private const val REL_VIDEOS = "Download/$ROOT_DIR/$VIDEOS_DIR"

    /**
     * @param displayName the name MediaStore actually used. It can differ from the one
     *   requested, because MediaStore silently de-duplicates by appending " (1)".
     * @param sha256 digest of the bytes written, computed during the copy so a multi-GB
     *   file is not read again just to hash it.
     */
    data class Published(val uri: Uri, val displayName: String, val sha256: String)

    /**
     * @param itemFolder per-download folder under `Share2Archive/Downloaded Videos`, or
     *   null for the videos root.
     */
    fun publish(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        itemFolder: String? = null,
    ): Published {
        require(sourceFile.exists()) { "Missing file: ${sourceFile.absolutePath}" }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(itemFolder))
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: error("MediaStore insert failed")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            resolver.openOutputStream(uri)?.use { output ->
                DigestInputStream(sourceFile.inputStream(), digest).use { it.copyTo(output, BUFFER) }
            } ?: error("Cannot open MediaStore output stream")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            // Leaving IS_PENDING set would strand an invisible row for a week.
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        return Published(
            uri = uri,
            displayName = actualDisplayName(context, uri) ?: displayName,
            sha256 = digest.digest().toHex(),
        )
    }

    /** MediaStore RELATIVE_PATH for an item folder (or the videos root). */
    internal fun relativePath(itemFolder: String?): String {
        val folder = itemFolder?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
        return if (folder == null) REL_VIDEOS else "$REL_VIDEOS/$folder"
    }

    private fun actualDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    /** Free space on the volume backing the app's private work directory. */
    fun freeBytesForWork(context: Context): Long = freeBytes(context.filesDir)

    /** Free space on the volume backing public Downloads (shared external storage). */
    fun freeBytesForDownloads(context: Context): Long =
        freeBytes(context.getExternalFilesDir(null) ?: context.filesDir)

    private fun freeBytes(path: File): Long = runCatching {
        val stat = StatFs(path.absolutePath)
        stat.availableBlocksLong * stat.blockSizeLong
    }.getOrDefault(Long.MAX_VALUE)

    /**
     * Publishing copies rather than moves, so a download needs room for the work file
     * and the published copy at the same time. Checked up front because discovering it
     * mid-copy means throwing away a completed transfer.
     *
     * @param copies peak concurrent occupancy multiplier. Single stream ≈ 3 (download +
     *   remuxed copy + publish). A video+audio pair ≈ 4 (both streams + merged + publish).
     */
    fun hasRoomFor(context: Context, estimatedBytes: Long?, copies: Int = 3): Boolean {
        if (estimatedBytes == null || estimatedBytes <= 0) return true
        val needed = estimatedBytes * copies + SAFETY_MARGIN_BYTES
        return minOf(freeBytesForWork(context), freeBytesForDownloads(context)) >= needed
    }

    /** Peak occupancy multiplier for the download about to run. */
    fun peakCopies(streamCount: Int): Int = if (streamCount > 1) 4 else 3

    /**
     * Deletes published files for a forgotten download.
     *
     * @param mediaOnly when true, only remove video/audio streams so just-exported
     *   archivist sidecars in the same folder can remain; when false, remove every
     *   MediaStore row under the item folder (or at least the primary URI).
     */
    fun forgetPublished(
        context: Context,
        mediaStoreUri: String?,
        storageFolder: String?,
        mediaOnly: Boolean = false,
    ): Int {
        var deleted = 0
        val folder = storageFolder?.takeIf { it.isNotBlank() }
        if (folder != null) {
            deleted += runCatching { deleteUnderItemFolder(context, folder, mediaOnly) }
                .onFailure { Log.w(TAG, "Folder cleanup failed for $folder", it) }
                .getOrDefault(0)
        }
        // Always try the primary URI in case the folder query missed it (older entries).
        mediaStoreUri?.let { raw ->
            val uri = Uri.parse(raw)
            if (mediaOnly && !isMediaMime(context, uri)) return@let
            if (safeDelete(context, uri)) deleted++
        }
        return deleted
    }

    /**
     * Rows the app no longer owns (after a reinstall, or once another app has touched the
     * file) throw RecoverableSecurityException; a failed cleanup must not crash the caller.
     */
    private fun safeDelete(context: Context, uri: Uri): Boolean =
        runCatching { context.contentResolver.delete(uri, null, null) > 0 }
            .onFailure { Log.w(TAG, "Could not delete $uri", it) }
            .getOrDefault(false)

    private fun deleteUnderItemFolder(
        context: Context,
        itemFolder: String,
        mediaOnly: Boolean,
    ): Int {
        val relative = relativePath(itemFolder)
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME,
        )
        // MediaStore often stores RELATIVE_PATH with a trailing slash. Subfolders (original
        // streams) belong to the same capture.
        val selection =
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=? OR " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        val escaped = relative.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val args = arrayOf(relative, "$relative/", "$escaped/%")
        var deleted = 0
        context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val mime = cursor.getString(mimeCol).orEmpty()
                val name = cursor.getString(nameCol).orEmpty()
                if (mediaOnly && !isMediaMimeType(mime) && !MediaTypes.isMediaFileName(name)) continue
                val uri = Uri.withAppendedPath(collection, cursor.getLong(idCol).toString())
                if (safeDelete(context, uri)) deleted++
            }
        }
        return deleted
    }

    private fun isMediaMime(context: Context, uri: Uri): Boolean {
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        return isMediaMimeType(mime)
    }

    private fun isMediaMimeType(mime: String): Boolean =
        mime.startsWith("video/") || mime.startsWith("audio/")

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private const val TAG = "DownloadsPublisher"
    private const val BUFFER = 256 * 1024
    private const val SAFETY_MARGIN_BYTES = 64L * 1024 * 1024
}
