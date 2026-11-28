package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * StreamRemuxer on real encoded streams. Covers the codecs the presets prefer (AV1, VP9,
 * Opus), the AVC/AAC baseline, and concatenated-HLS MPEG-TS, which used to be published
 * as TS bytes under an .mp4 name.
 */
@RunWith(AndroidJUnit4::class)
class StreamRemuxerInstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(context.cacheDir, "remux-test").apply { deleteRecursively(); mkdirs() }
    }

    private fun mimes(file: File): List<String> {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            return (0 until ex.trackCount).map { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!! }
        } finally {
            ex.release()
        }
    }

    private fun sampleCount(file: File): Int {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            (0 until ex.trackCount).forEach(ex::selectTrack)
            var n = 0
            while (ex.sampleTime >= 0) {
                n++
                ex.advance()
            }
            return n
        } finally {
            ex.release()
        }
    }

    @Test
    fun mergesAvcAndAacIntoMp4() {
        val video = File(dir, "v.mp4").also { MediaFixtures.mux(it, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, MediaFixtures.encodeVideo(MediaFormat.MIMETYPE_VIDEO_AVC)) }
        val audio = File(dir, "a.m4a").also { MediaFixtures.mux(it, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, MediaFixtures.encodeAac()) }

        val out = StreamRemuxer().remux(listOf(video, audio), dir, "merged", audioOnly = false, streamable = true)

        assertEquals(StreamRemuxer.Container.MP4, out.container)
        assertEquals(setOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_AUDIO_AAC), mimes(out.file).toSet())
        assertEquals(sampleCount(video) + sampleCount(audio), sampleCount(out.file))
    }

    @Test
    fun mergesVp9AndOpusFromWebmIntoMp4() {
        assumeTrue(MediaFixtures.hasEncoder(MediaFormat.MIMETYPE_VIDEO_VP9))
        assumeTrue(MediaFixtures.hasEncoder(MediaFormat.MIMETYPE_AUDIO_OPUS))
        val video = File(dir, "v.webm").also { MediaFixtures.mux(it, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, MediaFixtures.encodeVideo(MediaFormat.MIMETYPE_VIDEO_VP9)) }
        val audio = File(dir, "a.webm").also { MediaFixtures.mux(it, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, MediaFixtures.encodeOpus()) }

        val out = StreamRemuxer().remux(listOf(video, audio), dir, "merged", audioOnly = false, streamable = true)

        assertEquals("mp4", out.file.extension)
        assertEquals(setOf(MediaFormat.MIMETYPE_VIDEO_VP9, MediaFormat.MIMETYPE_AUDIO_OPUS), mimes(out.file).toSet())
    }

    @Test
    fun mergesAv1AndOpusIntoMp4() {
        assumeTrue(MediaFixtures.hasEncoder(MediaFormat.MIMETYPE_VIDEO_AV1))
        assumeTrue(MediaFixtures.hasEncoder(MediaFormat.MIMETYPE_AUDIO_OPUS))
        val video = File(dir, "v.mp4")
        // The fixture comes from the platform MediaMuxer, whose AV1 support varies by image.
        assumeTrue(
            "platform MediaMuxer cannot write the AV1 fixture",
            runCatching {
                MediaFixtures.mux(video, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, MediaFixtures.encodeVideo(MediaFormat.MIMETYPE_VIDEO_AV1))
            }.isSuccess,
        )
        val audio = File(dir, "a.webm").also { MediaFixtures.mux(it, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, MediaFixtures.encodeOpus()) }

        val out = StreamRemuxer().remux(listOf(video, audio), dir, "merged", audioOnly = false, streamable = false)

        assertEquals(setOf(MediaFormat.MIMETYPE_VIDEO_AV1, MediaFormat.MIMETYPE_AUDIO_OPUS), mimes(out.file).toSet())
        assertTrue("archive output keeps moov last", ArchiveMediaEmbedder.moovFollowsMdat(out.file))
    }

    @Test
    fun opusAudioOnlyBecomesOgg() {
        assumeTrue(MediaFixtures.hasEncoder(MediaFormat.MIMETYPE_AUDIO_OPUS))
        val audio = File(dir, "a.webm").also { MediaFixtures.mux(it, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, MediaFixtures.encodeOpus()) }

        val out = StreamRemuxer().remux(listOf(audio), dir, "audio", audioOnly = true, streamable = true)

        assertEquals(StreamRemuxer.Container.OPUS, out.container)
        assertEquals(listOf(MediaFormat.MIMETYPE_AUDIO_OPUS), mimes(out.file))
    }

    @Test
    fun audioOnlyDropsTheVideoTrack() {
        val av = File(dir, "av.mp4").also {
            MediaFixtures.mux(
                it, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                MediaFixtures.encodeVideo(MediaFormat.MIMETYPE_VIDEO_AVC), MediaFixtures.encodeAac(),
            )
        }

        val out = StreamRemuxer().remux(listOf(av), dir, "audio", audioOnly = true, streamable = true)

        assertEquals(StreamRemuxer.Container.M4A, out.container)
        assertEquals(listOf(MediaFormat.MIMETYPE_AUDIO_AAC), mimes(out.file))
    }

    @Test
    fun mpegTsBecomesARealMp4Container() {
        val aac = MediaFixtures.encodeAac(frames = 40)
        val ts = File(dir, "hls.ts").also { MediaFixtures.writeAdtsTs(it, aac) }
        assertEquals("fixture must parse as TS", listOf(MediaFormat.MIMETYPE_AUDIO_AAC), mimes(ts))

        val out = StreamRemuxer().remux(listOf(ts), dir, "fixed", audioOnly = false, streamable = true)

        assertEquals(StreamRemuxer.Container.M4A, out.container)
        val head = out.file.inputStream().use { it.readNBytes(8) }
        assertEquals("ftyp", String(head, 4, 4, Charsets.US_ASCII))
        assertEquals(listOf(MediaFormat.MIMETYPE_AUDIO_AAC), mimes(out.file))
    }

    @Test(expected = TransferCancelled::class)
    fun honoursCancel() {
        val audio = File(dir, "a.m4a").also { MediaFixtures.mux(it, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, MediaFixtures.encodeAac()) }
        StreamRemuxer(cancelled = { true }).remux(listOf(audio), dir, "x", audioOnly = true, streamable = true)
    }
}
