package org.gnosco.share2archivetoday.ytdlp

import java.util.Locale

/** Human-readable summaries for the preset cards (pure, unit-testable). */
object PresetLabels {

    /** "AV1", "VP9", "H.264", … from a yt-dlp codec string such as "av01.0.08M.08". */
    fun videoCodec(raw: String?): String? {
        val c = raw?.lowercase()?.takeIf { it.isNotBlank() && it != "none" } ?: return null
        return when {
            c.startsWith("av01") || c == "av1" -> "AV1"
            c.startsWith("vp09") || c.startsWith("vp9") -> "VP9"
            c.startsWith("vp08") || c.startsWith("vp8") -> "VP8"
            c.startsWith("hev1") || c.startsWith("hvc1") || c.startsWith("h265") -> "HEVC"
            c.startsWith("avc") || c.startsWith("h264") -> "H.264"
            else -> c.substringBefore('.').uppercase(Locale.US)
        }
    }

    fun audioCodec(raw: String?): String? {
        val c = raw?.lowercase()?.takeIf { it.isNotBlank() && it != "none" } ?: return null
        return when {
            c.startsWith("opus") -> "Opus"
            c.startsWith("mp4a") || c.startsWith("aac") -> "AAC"
            c.startsWith("vorbis") -> "Vorbis"
            c.startsWith("mp3") -> "MP3"
            c.startsWith("flac") -> "FLAC"
            else -> c.substringBefore('.').uppercase(Locale.US)
        }
    }

    fun size(bytes: Long?): String? {
        if (bytes == null || bytes <= 0) return null
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.0f MB", maxOf(mb, 1.0))
        }
    }

    /** e.g. "1080p60 · AV1 + Opus · 312 MB"; parts that are unknown are left out. */
    fun detail(choice: PresetChoice, audioOnly: Boolean = false): String {
        val resolution = if (audioOnly) null else choice.height?.let { h ->
            val fps = choice.fps?.toInt()?.takeIf { it > 30 }
            if (fps != null) "${h}p$fps" else "${h}p"
        }
        val codecs = listOfNotNull(
            if (audioOnly) null else videoCodec(choice.vcodec),
            audioCodec(choice.acodec),
        ).joinToString(" + ").ifEmpty { null }
        return listOfNotNull(resolution, codecs, size(choice.estimatedBytes)).joinToString(" · ")
    }
}
