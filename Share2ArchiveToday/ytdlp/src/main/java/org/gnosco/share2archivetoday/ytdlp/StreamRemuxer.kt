package org.gnosco.share2archivetoday.ytdlp

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import androidx.media3.muxer.OggMuxer
import androidx.media3.muxer.SeekableMuxerOutput
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/** The input has no track this muxer can carry (e.g. MP3 or VP8); publish it as delivered. */
class UnsupportedRemuxException(message: String) : IOException(message)

/**
 * Copies elementary streams into a new container without re-encoding: the platform
 * MediaExtractor demuxes (MP4, WebM/Matroska, MPEG-TS, Ogg), Media3's in-app muxers write.
 *
 * Media3's Mp4Muxer carries AV1, VP9, HEVC and AVC with AAC, Opus or Vorbis, so the most
 * space-efficient streams a site offers no longer have to be avoided. Runs on the calling
 * thread; no main-thread Transformer.
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
class StreamRemuxer(private val cancelled: () -> Boolean = { false }) {

    enum class Container(val ext: String, val mimeType: String) {
        MP4("mp4", "video/mp4"),
        M4A("m4a", "audio/mp4"),
        OPUS("opus", "audio/opus"),
        OGG("ogg", "audio/ogg"),
    }

    /** One downloaded stream; [language] overrides a missing tag (YouTube DASH audio has none). */
    data class Input(val file: File, val language: String? = null)

    data class Output(
        val file: File,
        val container: Container,
        val sampleMimeTypes: List<String>,
        val audioTracks: Int = 1,
        /** HDR10 static metadata of the video source; Mp4Muxer has no box for it. */
        val hdrStaticInfo: Mp4MoovEditor.HdrStaticInfo? = null,
        /** Colour or HDR facts the output lost relative to the input. */
        val colorNotes: List<String> = emptyList(),
    )

    private class Source(val file: File, val track: Int, val format: MediaFormat, val language: String?) {
        val mime: String = format.getString(MediaFormat.KEY_MIME).orEmpty()
    }

    fun remux(
        inputs: List<File>,
        outDir: File,
        baseName: String,
        audioOnly: Boolean,
        streamable: Boolean,
    ): Output = remuxInputs(inputs.map { Input(it) }, outDir, baseName, audioOnly, streamable)

    /**
     * @param inputs stream files; the first video track is kept, and the first audio track of
     *   each input when [allAudio] is set (multi-language archive captures), else only the first.
     * @param streamable moov before mdat (plays while still downloading when shared).
     * @param reserveBytes padding left next to moov so [Mp4MoovEditor] can add tags, chapters
     *   and HDR boxes afterwards without moving mdat.
     */
    fun remuxInputs(
        inputs: List<Input>,
        outDir: File,
        baseName: String,
        audioOnly: Boolean,
        streamable: Boolean,
        allAudio: Boolean = false,
        reserveBytes: Int = 0,
    ): Output {
        val video = if (audioOnly) null else findTracks(inputs, "video/").firstOrNull()
        val audioTracks = findTracks(inputs, "audio/").let { all ->
            if (allAudio && !audioOnly) all.distinctBy { it.file } else all.take(1)
        }
        val sources = listOfNotNull(video) + audioTracks
        if (sources.isEmpty()) throw UnsupportedRemuxException("No audio or video track found")

        val firstAudio = audioTracks.firstOrNull()
        val container = when {
            video != null -> Container.MP4
            firstAudio!!.mime == MimeTypes.AUDIO_OPUS -> Container.OPUS
            firstAudio.mime == MimeTypes.AUDIO_VORBIS -> Container.OGG
            else -> Container.M4A
        }
        for (s in sources) checkSupported(s.mime, container)

        val out = File(outDir, "$baseName.${container.ext}")
        val tmp = File(outDir, "$baseName.${container.ext}.tmp")
        tmp.delete()
        FileOutputStream(tmp).use { stream ->
            val muxer: Muxer = when (container) {
                Container.MP4, Container.M4A -> Mp4Muxer.Builder(SeekableMuxerOutput.of(stream))
                    .setAttemptStreamableOutputEnabled(streamable)
                    .apply { if (reserveBytes > 0) experimentalSetFreeSpaceAfterFileTypeBox(reserveBytes) }
                    .build()
                Container.OPUS, Container.OGG -> OggMuxer.Builder(stream.channel).build()
            }
            try {
                copySamples(sources, muxer)
            } finally {
                muxer.close()
            }
        }
        if (out.exists()) out.delete()
        if (!tmp.renameTo(out)) throw IOException("Could not finalize ${out.name}")

        val hdr = video?.format?.byteArray(MediaFormat.KEY_HDR_STATIC_INFO)
        return Output(
            file = out,
            container = container,
            sampleMimeTypes = sources.map { it.mime },
            audioTracks = audioTracks.size,
            hdrStaticInfo = Mp4MoovEditor.HdrStaticInfo.fromAndroid(hdr),
            colorNotes = if (video != null) colorLoss(video.format, out) else emptyList(),
        )
    }

    private fun findTracks(inputs: List<Input>, prefix: String): List<Source> {
        val found = mutableListOf<Source>()
        for (input in inputs) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(input.file.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    if (format.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) {
                        found += Source(input.file, i, format, input.language)
                        break
                    }
                }
            } catch (e: IOException) {
                throw UnsupportedRemuxException("Cannot read ${input.file.name}: ${e.message}")
            } finally {
                extractor.release()
            }
        }
        return found
    }

    private fun checkSupported(mime: String, container: Container) {
        val ok = when (container) {
            Container.MP4, Container.M4A ->
                mime in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES ||
                    mime in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES
            Container.OPUS, Container.OGG -> mime == MimeTypes.AUDIO_OPUS || mime == MimeTypes.AUDIO_VORBIS
        }
        if (!ok) throw UnsupportedRemuxException("$mime cannot be stored in ${container.ext}")
    }

    private fun trackFormat(source: Source): androidx.media3.common.Format {
        val format = MediaFormatUtil.createFormatFromMediaFormat(source.format)
        val language = source.language?.takeIf { it.isNotBlank() }
        return if (format.language.isNullOrBlank() && language != null) {
            format.buildUpon().setLanguage(language).build()
        } else {
            format
        }
    }

    /** Interleaves samples by timestamp, rebased so the earliest presentation time is zero. */
    private fun copySamples(sources: List<Source>, muxer: Muxer) {
        class Reader(val source: Source, val trackId: Int) {
            val extractor = MediaExtractor().apply {
                setDataSource(source.file.absolutePath)
                selectTrack(source.track)
            }
            val done: Boolean get() = extractor.sampleTime < 0
        }

        val origin = sources.mapNotNull(::earliestPresentationUs).minOrNull() ?: 0L
        val readers = sources.map { s -> Reader(s, muxer.addTrack(trackFormat(s))) }
        try {
            var buffer = ByteBuffer.allocateDirect(initialBufferSize(sources))
            var written = 0L
            while (true) {
                val next = readers.filter { !it.done }.minByOrNull { it.extractor.sampleTime } ?: break
                if (written++ % CANCEL_CHECK_EVERY == 0L && cancelled()) throw TransferCancelled()
                var size: Int
                while (true) {
                    buffer.clear()
                    size = try {
                        next.extractor.readSampleData(buffer, 0)
                    } catch (e: IllegalArgumentException) {
                        buffer = ByteBuffer.allocateDirect(buffer.capacity() * 2)
                        continue
                    }
                    break
                }
                if (size < 0) {
                    next.extractor.advance()
                    continue
                }
                buffer.position(0)
                buffer.limit(size)
                val flags = if (next.extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    C.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                val pts = (next.extractor.sampleTime - origin).coerceAtLeast(0L)
                muxer.writeSampleData(next.trackId, buffer, BufferInfo(pts, size, flags))
                next.extractor.advance()
            }
        } finally {
            readers.forEach { it.extractor.release() }
        }
    }

    /**
     * Smallest presentation time near the start of a track. Samples come in decode order,
     * so with B-frames (open GOP, common in HLS) the first sample is not the earliest one
     * shown; rebasing on it would clamp the leading frames onto one timestamp.
     */
    private fun earliestPresentationUs(source: Source): Long? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(source.file.absolutePath)
            extractor.selectTrack(source.track)
            var earliest: Long? = null
            var seen = 0
            while (seen < PTS_SCAN_SAMPLES) {
                val t = extractor.sampleTime
                if (t < 0) break
                earliest = if (earliest == null) t else minOf(earliest, t)
                seen++
                if (!extractor.advance()) break
            }
            earliest
        } catch (_: IOException) {
            null
        } finally {
            extractor.release()
        }
    }

    /** What the container lost: Mp4Muxer writes colr from ColorInfo but has no HDR10 box. */
    private fun colorLoss(input: MediaFormat, output: File): List<String> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(output.absolutePath)
            val out = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: return emptyList()
            buildList {
                for (key in COLOR_KEYS) {
                    if (input.containsKey(key) && (!out.containsKey(key) || out.getInteger(key) != input.getInteger(key))) {
                        add("Remux changed $key (${input.getInteger(key)} → ${if (out.containsKey(key)) out.getInteger(key) else "absent"})")
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            extractor.release()
        }
    }

    private fun MediaFormat.byteArray(key: String): ByteArray? {
        if (!containsKey(key)) return null
        val buf = getByteBuffer(key) ?: return null
        val dup = buf.duplicate().apply { rewind() }
        return ByteArray(dup.remaining()).also { dup.get(it) }
    }

    private fun initialBufferSize(sources: List<Source>): Int {
        val declared = sources.maxOf { s ->
            if (s.format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                s.format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
        }
        return maxOf(declared, DEFAULT_BUFFER)
    }

    companion object {
        private const val DEFAULT_BUFFER = 2 * 1024 * 1024
        private const val CANCEL_CHECK_EVERY = 256L
        private const val PTS_SCAN_SAMPLES = 120
        private val COLOR_KEYS = listOf(
            MediaFormat.KEY_COLOR_STANDARD,
            MediaFormat.KEY_COLOR_TRANSFER,
            MediaFormat.KEY_COLOR_RANGE,
        )
    }
}
