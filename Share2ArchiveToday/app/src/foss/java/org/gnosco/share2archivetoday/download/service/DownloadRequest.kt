package org.gnosco.share2archivetoday.download.service

import org.gnosco.share2archivetoday.ytdlp.Preset
import org.json.JSONArray
import org.json.JSONObject

/**
 * One download job. Also stored on history rows so Retry can re-run it unchanged
 * (same id, so the scratch directory and its partial files are reused).
 *
 * @param formatIds the streams yt-dlp selected for [preset] at probe time (video first,
 *   then audio, or a single combined stream). Archive may list several audio streams, one
 *   per language.
 * @param transcode re-encode an H.264-class video to AV1/HEVC (Share and 1080p only).
 * @param keepOriginalStreams also save every stream exactly as the origin sent it (Archive).
 * @param timestampProof request RFC 3161 and OpenTimestamps proofs of the manifest (Archive).
 */
data class DownloadRequest(
    val downloadId: String,
    val url: String,
    val originalUrl: String,
    val title: String,
    val preset: Preset,
    val formatIds: List<String>,
    val includeComments: Boolean = false,
    val estimatedBytes: Long? = null,
    val webpageUrl: String? = null,
    val videoId: String? = null,
    val wifiOnly: Boolean = false,
    val transcode: Boolean = false,
    val keepOriginalStreams: Boolean = false,
    val timestampProof: Boolean = false,
) {
    val audioOnly: Boolean get() = preset == Preset.AUDIO
    val archiveMetadata: Boolean get() = preset == Preset.ARCHIVE

    fun toJson(): JSONObject = JSONObject().apply {
        put("downloadId", downloadId)
        put("url", url)
        put("originalUrl", originalUrl)
        put("title", title)
        put("preset", preset.key)
        put("formatIds", JSONArray(formatIds))
        put("includeComments", includeComments)
        put("estimatedBytes", estimatedBytes)
        put("webpageUrl", webpageUrl)
        put("videoId", videoId)
        put("wifiOnly", wifiOnly)
        put("transcode", transcode)
        put("keepOriginalStreams", keepOriginalStreams)
        put("timestampProof", timestampProof)
    }

    companion object {
        /**
         * @param fallbackId / [fallbackTitle] fill in rows written before requests carried
         *   their own id (history entries from earlier versions).
         */
        fun fromJson(o: JSONObject, fallbackId: String? = null, fallbackTitle: String? = null): DownloadRequest {
            val ids = o.optJSONArray("formatIds")?.let { arr -> List(arr.length()) { arr.getString(it) } }
                ?: legacyFormatIds(o)
            val preset = Preset.fromKey(o.optStringOrNull("preset")) ?: when {
                o.optBoolean("audioOnly") -> Preset.AUDIO
                o.optBoolean("archiveMetadata") -> Preset.ARCHIVE
                else -> Preset.HD
            }
            return DownloadRequest(
                downloadId = o.optStringOrNull("downloadId") ?: fallbackId
                    ?: error("Download request without an id"),
                url = o.getString("url"),
                originalUrl = o.optStringOrNull("originalUrl") ?: o.getString("url"),
                title = o.optStringOrNull("title") ?: fallbackTitle ?: "video",
                preset = preset,
                formatIds = ids,
                includeComments = o.optBoolean("includeComments"),
                estimatedBytes = if (o.isNull("estimatedBytes")) null else o.optLong("estimatedBytes"),
                webpageUrl = o.optStringOrNull("webpageUrl"),
                videoId = o.optStringOrNull("videoId"),
                wifiOnly = o.optBoolean("wifiOnly"),
                transcode = o.optBoolean("transcode"),
                keepOriginalStreams = o.optBoolean("keepOriginalStreams"),
                timestampProof = o.optBoolean("timestampProof"),
            )
        }

        /** Rows from before presets stored video / audio / combined ids separately. */
        private fun legacyFormatIds(o: JSONObject): List<String> {
            val audio = o.optJSONArray("audioFormatIds")
                ?.let { arr -> List(arr.length()) { arr.getString(it) } }
                .orEmpty()
            val combined = o.optStringOrNull("combinedFormatId")
            val video = o.optStringOrNull("videoFormatId")
            return when {
                combined != null -> listOf(combined)
                video != null -> listOfNotNull(video, audio.firstOrNull())
                else -> audio.take(1)
            }
        }

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (isNull(key)) null else optString(key).ifEmpty { null }
    }
}
