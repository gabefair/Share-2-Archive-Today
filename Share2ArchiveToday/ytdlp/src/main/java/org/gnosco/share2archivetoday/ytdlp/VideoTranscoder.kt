package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Re-encodes an H.264-class video into AV1 or HEVC to save space, for the Share and 1080p
 * presets only.
 *
 * Most large sites already serve AV1/VP9 made by slow offline encoders; a phone's real-time
 * encoder would lose quality for little or no saving there, so only legacy codecs (H.264,
 * VP8, MPEG-4) are touched, and only on a hardware encoder: AV1 where the SoC has one,
 * otherwise HEVC. Audio is passed through. If the result is not meaningfully smaller, the
 * original is kept. Archive captures are never re-encoded.
 */
@OptIn(UnstableApi::class)
class VideoTranscoder(
    private val context: Context,
    private val cancelled: () -> Boolean,
    private val onProgress: (percent: Int) -> Unit = {},
) {

    data class Result(
        val file: File,
        val targetMime: String,
        val encoder: String,
        val targetBitrate: Int,
        val sourceBytes: Long,
        val outputBytes: Long,
    )

    /** @return the re-encoded file, or null when it would not have been worth keeping. */
    fun transcode(input: File, outDir: File, height: Int?, sourceVideoBitrate: Long?): Result? {
        val (mime, encoder) = hardwareEncoder() ?: return null
        val bitrate = targetBitrate(mime, height, sourceVideoBitrate)
        val output = File(outDir, "transcoded.mp4").apply { delete() }

        val thread = HandlerThread("s2a-transcoder").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        var failure: ExportException? = null
        var transformer: Transformer? = null
        try {
            handler.post {
                val encoders = DefaultEncoderFactory.Builder(context)
                    .setVideoEncoderSelector(EncoderSelector { requested ->
                        ImmutableList.copyOf(
                            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
                                it.isEncoder && it.isHardwareAccelerated &&
                                    it.supportedTypes.any { t -> t.equals(requested, ignoreCase = true) }
                            },
                        )
                    })
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder()
                            .setBitrate(bitrate)
                            .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                            .build(),
                    )
                    .setEnableFallback(true)
                    .build()
                transformer = Transformer.Builder(context)
                    .setLooper(thread.looper)
                    .setVideoMimeType(mime)
                    .setEncoderFactory(encoders)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            done.countDown()
                        }

                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            failure = exportException
                            done.countDown()
                        }
                    })
                    .build()
                    .also {
                        it.start(EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input))).build(), output.absolutePath)
                    }
            }
            val progress = ProgressHolder()
            while (!done.await(1, TimeUnit.SECONDS)) {
                if (cancelled()) {
                    handler.post { transformer?.cancel() }
                    throw TransferCancelled()
                }
                handler.post {
                    val t = transformer ?: return@post
                    if (t.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(progress.progress)
                }
            }
        } finally {
            thread.quitSafely()
        }
        failure?.let { throw it }
        if (!output.isFile || output.length() == 0L || output.length() > input.length() * KEEP_IF_BELOW) {
            output.delete()
            return null
        }
        return Result(output, mime, encoder, bitrate, input.length(), output.length())
    }

    companion object {
        /** Keep the re-encode only if it is at least 15% smaller. */
        private const val KEEP_IF_BELOW = 0.85

        /** Codecs worth re-encoding: H.264, VP8, MPEG-4 Part 2, H.263. */
        fun isLegacyCodec(vcodec: String?): Boolean {
            val c = vcodec?.lowercase() ?: return false
            return c.startsWith("avc") || c.startsWith("h264") || c.startsWith("vp8") || c.startsWith("vp08") ||
                c.startsWith("mp4v") || c.startsWith("h263")
        }

        /** AV1 if the device has a hardware AV1 encoder, else HEVC, else nothing. */
        fun hardwareEncoder(): Pair<String, String>? {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (mime in listOf(MimeTypes.VIDEO_AV1, MimeTypes.VIDEO_H265)) {
                val info = infos.firstOrNull {
                    it.isEncoder && it.isHardwareAccelerated && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) }
                }
                if (info != null) return mime to info.name
            }
            return null
        }

        fun isAvailable(): Boolean = runCatching { hardwareEncoder() != null }.getOrDefault(false)

        /**
         * A conservative VBR target per resolution, at most 60% of the source's bitrate
         * (re-encoding at the same bitrate only loses quality).
         */
        internal fun targetBitrate(mime: String, height: Int?, sourceVideoBitrate: Long?): Int {
            val hevc = when {
                height == null -> 2_000_000
                height <= 360 -> 450_000
                height <= 480 -> 750_000
                height <= 720 -> 1_500_000
                height <= 1080 -> 3_000_000
                else -> 7_000_000
            }
            val table = if (mime == MimeTypes.VIDEO_AV1) hevc * 3 / 4 else hevc
            val cap = sourceVideoBitrate?.takeIf { it > 0 }?.let { (it * 0.6).toInt() } ?: Int.MAX_VALUE
            return minOf(table, cap).coerceAtLeast(150_000)
        }
    }
}
