package org.gnosco.share2archivetoday.download.service

import android.content.Context
import android.util.Log
import java.io.File
import org.gnosco.share2archivetoday.download.history.BestPartialStore
import org.gnosco.share2archivetoday.ytdlp.ArchiveManifest
import org.gnosco.share2archivetoday.ytdlp.ArchiveMediaEmbedder
import org.gnosco.share2archivetoday.ytdlp.DownloadSidecar
import org.gnosco.share2archivetoday.ytdlp.DownloadNaming
import org.gnosco.share2archivetoday.ytdlp.Hashing
import org.gnosco.share2archivetoday.ytdlp.MediaTypes
import org.gnosco.share2archivetoday.ytdlp.Mp4MoovEditor
import org.gnosco.share2archivetoday.ytdlp.NativeTransfer
import org.gnosco.share2archivetoday.ytdlp.NativeUnsupportedException
import org.gnosco.share2archivetoday.ytdlp.ResponseFacts
import org.gnosco.share2archivetoday.ytdlp.StreamPlan
import org.gnosco.share2archivetoday.ytdlp.StreamRemuxer
import org.gnosco.share2archivetoday.ytdlp.TransferPlan
import org.gnosco.share2archivetoday.ytdlp.UnsupportedRemuxException
import org.gnosco.share2archivetoday.ytdlp.UrlExpiredException
import org.gnosco.share2archivetoday.ytdlp.VideoTranscoder
import org.gnosco.share2archivetoday.ytdlp.YtDlpBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns a [DownloadRequest] into one finished media file in the scratch directory.
 *
 * yt-dlp resolves the streams; [NativeTransfer] fetches them (yt-dlp's own downloader
 * when a stream needs a feature the native engine lacks) and hashes each as received;
 * [StreamRemuxer] merges or re-containers them when that is needed; [VideoTranscoder]
 * optionally shrinks H.264 for Share/1080p; [ArchiveMediaEmbedder] writes tags, chapters,
 * HDR boxes and audio-track grouping into the moov box in place.
 */
class DownloadExecutor(
    private val context: Context,
    private val bridge: YtDlpBridge,
    private val partials: BestPartialStore,
    private val onProgress: (downloaded: Long, total: Long) -> Unit,
    private val onStatus: (String) -> Unit,
    private val cancelled: () -> Boolean,
) {

    data class Artifact(val file: File, val mimeType: String, val role: String)

    data class Result(
        val primary: Artifact,
        val sidecars: List<DownloadSidecar> = emptyList(),
        val provenance: JSONObject? = null,
        /** Non-null when the container was rewritten on device, for the manifest. */
        val remuxTool: String? = null,
        val remuxOperation: String? = null,
        val notes: List<String> = emptyList(),
        /** Streams exactly as the origin sent them, when the user asked to keep them. */
        val originals: List<Artifact> = emptyList(),
        val transcode: ArchiveManifest.Transcode? = null,
        val containerEdits: List<String> = emptyList(),
    ) {
        val allArtifacts: List<Artifact> get() = listOf(primary)
    }

    private class Fetched(
        val file: File,
        val stream: StreamPlan,
        val transfer: String,
        val sha256: String,
        val response: ResponseFacts?,
    )

    private class Finished(
        val file: File,
        val mime: String,
        val operation: String?,
        val remux: StreamRemuxer.Output?,
    )

    fun execute(request: DownloadRequest): Result {
        val work = partials.workDir(request.downloadId)
        val streamsDir = File(work, STREAMS_DIR).apply { mkdirs() }
        val options = YtDlpBridge.DownloadOptions(
            archiveMetadata = request.archiveMetadata,
            includeComments = request.includeComments,
            writeSubtitles = request.archiveMetadata,
            subtitleLangs = YtDlpBridge.defaultSubtitleLangs(context),
        )

        onStatus(if (request.archiveMetadata) "Fetching metadata…" else "Preparing…")
        var plan = resolve(request, work, options)
        val fetched = try {
            if (plan.native) {
                fetchNative(request, work, streamsDir, options, plan).also { plan = it.second }.first
            } else {
                fetchWithYtDlp(request, streamsDir, options, plan)
            }
        } catch (e: NativeUnsupportedException) {
            // Discovered only once the stream was opened (e.g. a master or live playlist).
            Log.i(TAG, "Native transfer unsupported (${e.message}); using yt-dlp")
            fetchWithYtDlp(request, streamsDir, options, plan)
        }

        val notes = mutableListOf<String>()
        val originals = if (request.keepOriginalStreams) preserveOriginals(work, fetched) else emptyList()

        // Known before muxing, so the muxer can leave exactly enough room to write them.
        val tags = if (request.archiveMetadata) {
            ArchiveMediaEmbedder.prepare(plan.sidecars, plan.title ?: request.title, plan.provenance)
        } else {
            null
        }
        val reserve = Mp4MoovEditor.growthBound(
            Mp4MoovEditor.Edits(udta = tags?.udta, hdr = HDR_PLACEHOLDER),
        )
        var finished = finish(request, work, fetched, notes, reserve)
        finished.remux?.colorNotes?.let(notes::addAll)

        var transcode: ArchiveManifest.Transcode? = null
        val video = fetched.firstOrNull { it.stream.hasVideo }?.stream
        if (request.transcode && !request.archiveMetadata && !request.audioOnly &&
            VideoTranscoder.isLegacyCodec(video?.vcodec) && finished.mime.startsWith("video/")
        ) {
            onStatus("Re-encoding to save space…")
            val result = VideoTranscoder(context, cancelled) { pct -> onStatus("Re-encoding… $pct%") }
                .transcode(finished.file, work, video?.height, video?.tbr?.let { (it * 1000).toLong() })
            if (result != null) {
                transcode = ArchiveManifest.Transcode(
                    sourceCodec = video?.vcodec,
                    targetMime = result.targetMime,
                    encoder = result.encoder,
                    targetBitrate = result.targetBitrate,
                    sourceBytes = result.sourceBytes,
                    outputBytes = result.outputBytes,
                )
                notes += "Re-encoded ${video?.vcodec} to ${result.targetMime} with ${result.encoder}: " +
                    "${result.sourceBytes} → ${result.outputBytes} bytes"
                finished = Finished(result.file, "video/mp4", listOfNotNull(finished.operation, "transcode").joinToString(" + "), null)
            } else {
                notes += "Re-encode skipped: no hardware AV1/HEVC encoder, or no meaningful saving"
            }
        }

        val edits = mutableListOf<String>()
        if (MediaTypes.forFile(finished.file).endsWith("mp4")) {
            val hdr = finished.remux?.hdrStaticInfo
            val audioTracks = finished.remux?.audioTracks ?: 1
            if (tags != null || hdr != null || audioTracks > 1) {
                onStatus("Embedding metadata…")
                val embedded = ArchiveMediaEmbedder.finalizeContainer(finished.file, tags, hdr, audioTracks)
                notes += embedded.notes
                edits += embedded.embedded
            }
        }

        return Result(
            primary = Artifact(finished.file, finished.mime, if (request.audioOnly) "audio" else "video"),
            sidecars = plan.sidecars,
            provenance = provenance(plan, fetched, finished.file),
            remuxTool = when {
                transcode != null -> TRANSFORMER
                finished.operation != null -> MEDIA3
                else -> null
            },
            remuxOperation = finished.operation,
            notes = notes,
            originals = originals,
            transcode = transcode,
            containerEdits = edits,
        )
    }

    private fun resolve(
        request: DownloadRequest,
        work: File,
        options: YtDlpBridge.DownloadOptions,
    ): TransferPlan = bridge.resolve(request.url, request.formatIds, work.absolutePath, options, onLog = ::log)

    /** Returns the files plus the plan in effect at the end (refreshed after a 403). */
    private fun fetchNative(
        request: DownloadRequest,
        work: File,
        dir: File,
        options: YtDlpBridge.DownloadOptions,
        initial: TransferPlan,
    ): Pair<List<Fetched>, TransferPlan> {
        var plan = initial
        var refreshed = false
        val progress = ProgressSum(plan.streams.size, onProgress)
        val out = mutableListOf<Fetched>()
        onStatus("Downloading…")
        for (index in plan.streams.indices) {
            while (true) {
                val stream = plan.streams[index]
                val transfer = NativeTransfer(context, cancelled) { done, total -> progress.update(index, done, total) }
                try {
                    val received = transfer.fetch(stream, streamFile(dir, stream))
                    out += Fetched(received.file, stream, NATIVE, received.sha256, received.response)
                    break
                } catch (e: UrlExpiredException) {
                    // Signed media URLs expire; one fresh extraction usually renews them.
                    // Metadata and comments were written by the first resolve.
                    if (refreshed) throw e
                    refreshed = true
                    onStatus("Refreshing link…")
                    val fresh = resolve(request, work, options.copy(sidecars = false, reuseProbe = false))
                    plan = fresh.copy(sidecars = initial.sidecars)
                }
            }
        }
        return out to plan
    }

    private fun fetchWithYtDlp(
        request: DownloadRequest,
        dir: File,
        options: YtDlpBridge.DownloadOptions,
        plan: TransferPlan,
    ): List<Fetched> {
        onStatus("Downloading…")
        val result = bridge.download(
            url = request.url,
            // Comma: one extraction fetches every stream without asking for ffmpeg's merger.
            formatSpec = request.formatIds.joinToString(","),
            outDir = dir.absolutePath,
            options = options.copy(
                outTemplate = "ytdlp_%(format_id)s.%(ext)s",
                archiveMetadata = false,
                writeSubtitles = false,
            ),
            onProgress = { onProgress(it.downloaded, it.total) },
            cancelSignal = { cancelled() },
            onLog = ::log,
        )
        return request.formatIds.map { id ->
            val file = result.fileFor(id)
                ?: error("yt-dlp did not produce stream $id (got ${result.files.map { it.formatId }})")
            val stream = plan.streams.firstOrNull { it.formatId == id } ?: plan.streams.first()
            val path = File(file.path)
            Fetched(path, stream, YTDLP, Hashing.sha256(path), response = null)
        }
    }

    /**
     * Keeps the streams as received. The remuxer only reads them, but a single delivered
     * file is also the published file and may get metadata written into it, so that one is
     * copied first.
     */
    private fun preserveOriginals(work: File, fetched: List<Fetched>): List<Artifact> {
        val dir = File(work, ORIGINALS_DIR).apply { mkdirs() }
        return fetched.map { f ->
            val copy = File(dir, "f${DownloadNaming.sanitize(f.stream.formatId, maxChars = 40)}.${f.file.extension}")
            if (!copy.isFile || copy.length() != f.file.length()) f.file.copyTo(copy, overwrite = true)
            Artifact(copy, MediaTypes.forFile(copy, preferAudio = !f.stream.hasVideo), "original-stream")
        }
    }

    /**
     * Picks the file to publish. A single progressive stream is kept byte-for-byte as the
     * origin delivered it. Merges, audio extraction and segmented streams go through the
     * remuxer: concatenated HLS segments are MPEG-TS (or fragmented MP4), which yt-dlp would
     * have fixed up with ffmpeg and which must not be published under an .mp4 name as-is.
     */
    private fun finish(
        request: DownloadRequest,
        work: File,
        fetched: List<Fetched>,
        notes: MutableList<String>,
        reserveBytes: Int,
    ): Finished {
        val single = fetched.singleOrNull()
        val segmented = fetched.any { it.stream.protocol.startsWith("m3u8") || it.stream.protocol.startsWith("http_dash") }
        val extractAudio = request.audioOnly && fetched.any { it.stream.hasVideo }
        if (single != null && !segmented && !extractAudio) {
            return Finished(single.file, MediaTypes.forFile(single.file, preferAudio = request.audioOnly), null, null)
        }

        onStatus(if (fetched.size > 1) "Merging…" else "Finishing…")
        val operation = when {
            extractAudio -> "extract-audio"
            fetched.size > 1 -> "mux-audio-video"
            else -> "remux"
        }
        return try {
            val output = StreamRemuxer(cancelled).remuxInputs(
                inputs = fetched.map { StreamRemuxer.Input(it.file, it.stream.language) },
                outDir = work,
                baseName = OUTPUT_BASENAME,
                audioOnly = request.audioOnly,
                streamable = true,
                allAudio = request.archiveMetadata,
                reserveBytes = reserveBytes,
            )
            Finished(output.file, output.container.mimeType, operation, output)
        } catch (e: UnsupportedRemuxException) {
            if (single == null) throw e
            notes += "Saved as delivered: ${e.message}"
            Finished(single.file, MediaTypes.forFile(single.file, preferAudio = request.audioOnly), null, null)
        }
    }

    private fun provenance(plan: TransferPlan, fetched: List<Fetched>, primary: File): JSONObject {
        val p = plan.provenance?.let { JSONObject(it.toString()) } ?: JSONObject()
        p.put(
            "streams",
            JSONArray().apply {
                for (f in fetched) {
                    put(
                        JSONObject()
                            .put("format_id", f.stream.formatId)
                            .put("protocol", f.stream.protocol)
                            .put("ext", f.file.extension)
                            .put("vcodec", f.stream.vcodec ?: JSONObject.NULL)
                            .put("acodec", f.stream.acodec ?: JSONObject.NULL)
                            .put("language", f.stream.language ?: JSONObject.NULL)
                            .put("format_note", f.stream.formatNote ?: JSONObject.NULL)
                            .put("bytes", f.file.length())
                            .put("sha256_as_received", f.sha256)
                            .put("transfer", f.transfer)
                            .put("response", f.response?.toJson() ?: JSONObject.NULL),
                    )
                }
            },
        )
        p.put("container", primary.extension)
        p.put("bytes", primary.length())
        return p
    }

    private fun streamFile(dir: File, stream: StreamPlan): File =
        File(dir, "stream_${DownloadNaming.sanitize(stream.formatId, maxChars = 40)}.${stream.ext}")

    private fun log(level: String, message: String) {
        if (level == "error") Log.w(TAG, "yt-dlp: $message") else Log.i(TAG, "yt-dlp: $message")
    }

    /** Combines per-stream progress into one figure for the notification. */
    private class ProgressSum(count: Int, private val sink: (Long, Long) -> Unit) {
        private val done = LongArray(count)
        private val total = LongArray(count)

        @Synchronized
        fun update(index: Int, d: Long, t: Long) {
            done[index] = d
            total[index] = t
            sink(done.sum(), total.sum())
        }
    }

    companion object {
        private const val TAG = "DownloadExecutor"
        private const val MEDIA3 = "androidx.media3 Mp4Muxer/OggMuxer"
        private const val TRANSFORMER = "androidx.media3 Transformer"
        private const val STREAMS_DIR = "streams"
        private const val ORIGINALS_DIR = "originals"
        private const val OUTPUT_BASENAME = "final"
        const val NATIVE = "native"
        const val YTDLP = "yt-dlp"

        /** Any HDR source may need mastering/CLL boxes added; reserve room for them. */
        private val HDR_PLACEHOLDER = Mp4MoovEditor.HdrStaticInfo(IntArray(8), 0, 0, 0, 0)
    }
}
