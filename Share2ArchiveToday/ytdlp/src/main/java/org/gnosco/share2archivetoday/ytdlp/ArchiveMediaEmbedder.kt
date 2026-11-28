package org.gnosco.share2archivetoday.ytdlp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/**
 * Embeds archivist metadata into an MP4 using iTunes/QuickTime tags (`©nam`, `©des`,
 * `©cmt`, `©ART`, `covr`, …) plus Nero chapters (`chpl`), so players like VLC and mpv show
 * them. Sidecar files are still published separately; this is an extra in-file copy for the
 * merge path where ffmpeg would normally have done EmbedThumbnail / Metadata / Chapters.
 *
 * The tags are prepared before muxing ([prepare]) so StreamRemuxer can reserve exactly
 * enough padding, then written in place by [Mp4MoovEditor] without copying the file.
 */
object ArchiveMediaEmbedder {

    /** A ready-to-write `udta` box and the fields it carries. */
    class Tags(val udta: ByteArray, val embedded: List<String>)

    data class Result(
        val file: File,
        val embedded: List<String>,
        val notes: List<String> = emptyList(),
    )

    /**
     * @param sidecars yt-dlp description / thumbnail / info.json next to the streams
     * @param titleFallback download title when info.json is missing
     * @param provenance resolve() provenance (uploader, webpage_url, chapters, …)
     */
    fun prepare(
        sidecars: List<DownloadSidecar>,
        titleFallback: String? = null,
        provenance: JSONObject? = null,
    ): Tags? {
        val info = sidecars.firstOrNull { it.kind == "infojson" }?.let { readJson(File(it.path)) }
        val title = firstNonBlank(info?.optString("title"), provenance?.optString("title"), titleFallback)
        val description = firstNonBlank(
            readTextSidecar(sidecars, "description"),
            info?.optString("description"),
        )?.take(MAX_DESCRIPTION_CHARS)
        val artist = firstNonBlank(
            info?.optString("uploader"),
            info?.optString("channel"),
            provenance?.optString("uploader"),
        )
        val album = firstNonBlank(info?.optString("extractor_key"), provenance?.optString("extractor"))
        val date = firstNonBlank(info?.optString("upload_date"), provenance?.optString("upload_date"))
        val url = firstNonBlank(info?.optString("webpage_url"), provenance?.optString("webpage_url"))
        val comment = buildComment(description, url, info?.optString("id"))
        val coverJpeg = loadCoverJpeg(sidecars)
        val chapters = parseChapters(info?.optJSONArray("chapters") ?: provenance?.optJSONArray("chapters"))

        val atoms = buildList {
            title?.let { add(textAtom(apple("nam"), it)) }
            artist?.let { add(textAtom(apple("ART"), it)) }
            album?.let { add(textAtom(apple("alb"), it)) }
            description?.let {
                add(textAtom(apple("des"), it))
                add(textAtom("desc".toAsciiType(), it))
            }
            comment?.let { add(textAtom(apple("cmt"), it)) }
            date?.let { add(textAtom(apple("day"), formatUploadDate(it))) }
            url?.let { add(textAtom(apple("lyr"), it)) }
            coverJpeg?.let { add(covrAtom(it)) }
        }
        if (atoms.isEmpty() && chapters.isEmpty()) return null

        val embedded = buildList {
            if (title != null) add("title")
            if (artist != null) add("artist")
            if (description != null) add("description")
            if (comment != null) add("comment")
            if (date != null) add("date")
            if (coverJpeg != null) add("thumbnail")
            if (url != null) add("url")
            if (chapters.isNotEmpty()) add("chapters")
        }
        return Tags(buildUdta(atoms, chapters), embedded)
    }

    /**
     * Applies tags, HDR static metadata and audio-track grouping to a muxed MP4 in place.
     * Any of them may be absent; a failure leaves the file as it was and is reported in notes.
     */
    fun finalizeContainer(
        media: File,
        tags: Tags?,
        hdr: Mp4MoovEditor.HdrStaticInfo? = null,
        audioTracks: Int = 1,
    ): Result {
        if (!media.isFile || media.length() < 32L) {
            return Result(media, emptyList(), listOf("Skip embed: media missing or empty"))
        }
        val lower = media.name.lowercase()
        if (!lower.endsWith(".mp4") && !lower.endsWith(".m4a") && !lower.endsWith(".m4v")) {
            return Result(media, emptyList(), listOf("Skip embed: not an MP4 container"))
        }
        val edits = Mp4MoovEditor.Edits(udta = tags?.udta, hdr = hdr, groupAudioTracks = audioTracks > 1)
        if (edits.isEmpty) return Result(media, emptyList(), listOf("Skip embed: no metadata available"))
        return try {
            when (val outcome = Mp4MoovEditor.apply(media, edits)) {
                is Mp4MoovEditor.Outcome.Written -> {
                    val embedded = buildList {
                        if ("udta" in outcome.applied) addAll(tags?.embedded.orEmpty())
                        if (outcome.applied.any { it in HDR_BOXES }) add("hdr static metadata")
                        if ("audio alternate group" in outcome.applied) add("audio track group")
                    }
                    Result(media, embedded, listOf("Embedded ${embedded.joinToString(", ")} into MP4"))
                }
                is Mp4MoovEditor.Outcome.Skipped ->
                    Result(media, emptyList(), listOf("Skip embed: ${outcome.reason}"))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MP4 metadata embed failed", t)
            Result(media, emptyList(), listOf("Could not embed metadata into MP4 (${t.message})"))
        }
    }

    /** prepare() + finalizeContainer() for a file that is already muxed. */
    fun embed(
        media: File,
        sidecars: List<DownloadSidecar>,
        titleFallback: String? = null,
        provenance: JSONObject? = null,
    ): Result {
        val tags = prepare(sidecars, titleFallback, provenance)
            ?: return Result(media, emptyList(), listOf("Skip embed: no metadata available"))
        return finalizeContainer(media, tags)
    }

    internal fun moovFollowsMdat(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val types = Mp4MoovEditor.readTopLevel(raf).map { it.type }
            val moov = types.indexOf("moov")
            val mdat = types.indexOf("mdat")
            moov >= 0 && mdat >= 0 && moov > mdat
        }
    }.getOrDefault(false)

    internal data class Chapter(val startSeconds: Double, val title: String)

    internal fun parseChapters(arr: JSONArray?): List<Chapter> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val start = o.optDouble("start_time", Double.NaN).takeIf { !it.isNaN() && it >= 0 }
                ?: return@mapNotNull null
            Chapter(start, o.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: "Chapter ${i + 1}")
        }.sortedBy { it.startSeconds }.take(MAX_CHAPTERS)
    }

    private fun buildComment(description: String?, url: String?, id: String?): String? {
        val parts = listOfNotNull(
            description?.take(1_500),
            url?.let { "Source: $it" },
            id?.takeIf { it.isNotBlank() && it != "null" }?.let { "id=$it" },
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    private fun formatUploadDate(raw: String): String {
        // yt-dlp uses YYYYMMDD; iTunes prefers YYYY-MM-DD.
        if (raw.length == 8 && raw.all { it.isDigit() }) {
            return "${raw.substring(0, 4)}-${raw.substring(4, 6)}-${raw.substring(6, 8)}"
        }
        return raw
    }

    private fun loadCoverJpeg(sidecars: List<DownloadSidecar>): ByteArray? {
        val thumb = sidecars.firstOrNull { it.kind == "thumbnail" }?.let { File(it.path) }
            ?: return null
        if (!thumb.isFile) return null
        val name = thumb.name.lowercase()
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            return thumb.readBytes().takeIf { it.isNotEmpty() && it.size <= MAX_COVER_BYTES }
        }
        // webp/png → JPEG so the covr atom type is universally understood.
        val bitmap = BitmapFactory.decodeFile(thumb.absolutePath) ?: return null
        return try {
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            bitmap.recycle()
            if (!ok) null else out.toByteArray().takeIf { it.isNotEmpty() && it.size <= MAX_COVER_BYTES }
        } catch (_: Throwable) {
            runCatching { bitmap.recycle() }
            null
        }
    }

    private fun readTextSidecar(sidecars: List<DownloadSidecar>, kind: String): String? {
        val file = sidecars.firstOrNull { it.kind == kind }?.let { File(it.path) } ?: return null
        if (!file.isFile) return null
        return runCatching { file.readText(StandardCharsets.UTF_8).trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun readJson(file: File): JSONObject? {
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(StandardCharsets.UTF_8)) }.getOrNull()
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() && s != "null" } }.firstOrNull()

    // region MP4 box builders

    private fun textAtom(type: ByteArray, text: String): ByteArray {
        require(type.size == 4) { "MP4 type must be 4 bytes" }
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        // [size|type][size|data|typeIndicator|locale|utf8]
        val total = 8 + 16 + payload.size
        val data = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        data.putInt(total)
        data.put(type)
        data.putInt(16 + payload.size)
        data.put("data".toAsciiType())
        data.putInt(1) // type = UTF-8 text
        data.putInt(0) // locale
        data.put(payload)
        return data.array()
    }

    private fun covrAtom(jpeg: ByteArray): ByteArray {
        val total = 8 + 16 + jpeg.size
        val data = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        data.putInt(total)
        data.put("covr".toAsciiType())
        data.putInt(16 + jpeg.size)
        data.put("data".toAsciiType())
        data.putInt(13) // JPEG
        data.putInt(0)
        data.put(jpeg)
        return data.array()
    }

    /** Nero chapter list: version 1, start times in 100 ns units, titles up to 255 bytes. */
    internal fun chplBox(chapters: List<Chapter>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(1, 0, 0, 0)) // version 1, flags 0
        body.write(ByteArray(4)) // reserved
        body.write(chapters.size)
        for (c in chapters) {
            body.write(ByteBuffer.allocate(8).putLong(Math.round(c.startSeconds * 10_000_000)).array())
            val title = utf8Prefix(c.title, 255)
            body.write(title.size)
            body.write(title)
        }
        return box("chpl", body.toByteArray())
    }

    private fun utf8Prefix(text: String, maxBytes: Int): ByteArray {
        var end = text.length
        while (true) {
            val bytes = text.substring(0, end).toByteArray(StandardCharsets.UTF_8)
            if (bytes.size <= maxBytes) return bytes
            end--
            if (end > 0 && Character.isLowSurrogate(text[end])) end--
        }
    }

    private fun box(type: String, content: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + content.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(8 + content.size)
        buf.put(type.toAsciiType())
        buf.put(content)
        return buf.array()
    }

    /** iTunes fourcc: 0xA9 ('©' in MacRoman) + three ASCII letters. */
    private fun apple(suffix: String): ByteArray {
        require(suffix.length == 3)
        return byteArrayOf(0xA9.toByte()) + suffix.toByteArray(StandardCharsets.US_ASCII)
    }

    private fun String.toAsciiType(): ByteArray {
        val b = toByteArray(StandardCharsets.US_ASCII)
        require(b.size == 4) { "MP4 type must be 4 ASCII chars: $this" }
        return b
    }

    private fun buildUdta(atoms: List<ByteArray>, chapters: List<Chapter>): ByteArray {
        val children = ByteArrayOutputStream()
        if (atoms.isNotEmpty()) {
            val ilst = box("ilst", atoms.fold(ByteArray(0)) { acc, a -> acc + a })
            // QuickTime meta: 4-byte version/flags then hdlr + ilst
            val hdlrBody = ByteBuffer.allocate(25).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0) // version/flags
                putInt(0) // pre_defined
                put("mdir".toByteArray(StandardCharsets.US_ASCII))
                putInt(0); putInt(0); putInt(0) // reserved
                put(0) // name
            }.array()
            val hdlr = box("hdlr", hdlrBody)
            val metaBody = ByteBuffer.allocate(4 + hdlr.size + ilst.size).order(ByteOrder.BIG_ENDIAN)
            metaBody.putInt(0) // version/flags
            metaBody.put(hdlr)
            metaBody.put(ilst)
            children.write(box("meta", metaBody.array()))
        }
        if (chapters.isNotEmpty()) children.write(chplBox(chapters))
        return box("udta", children.toByteArray())
    }

    // endregion

    private const val TAG = "ArchiveMediaEmbedder"
    private const val MAX_DESCRIPTION_CHARS = 8_000
    private const val MAX_COVER_BYTES = 2_500_000
    private const val MAX_CHAPTERS = 255
    private val HDR_BOXES = setOf("mdcv", "clli", "SmDm", "CoLL")
}
