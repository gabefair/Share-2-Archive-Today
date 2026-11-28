package org.gnosco.share2archivetoday.ytdlp

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tiny real encoded streams for remux tests, produced with the device's own encoders so no
 * binary fixtures live in the repo.
 */
object MediaFixtures {

    data class Encoded(val format: MediaFormat, val samples: List<Pair<ByteArray, MediaCodec.BufferInfo>>)

    fun hasEncoder(mime: String): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }

    fun encodeVideo(mime: String, frames: Int = 15, width: Int = 320, height: Int = 240): Encoded {
        val fps = 15
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 250_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val frame = ByteArray(width * height * 3 / 2)
        return encode(mime, format, frames, { frame }, { i -> i * 1_000_000L / fps })
    }

    fun encodeAac(frames: Int = 24, sampleRate: Int = 44_100): Encoded {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val pcm = ByteArray(1024 * 2)
        return encode(MediaFormat.MIMETYPE_AUDIO_AAC, format, frames, { pcm }, { i -> i * 1024L * 1_000_000L / sampleRate })
    }

    fun encodeOpus(frames: Int = 25): Encoded {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val pcm = ByteArray(960 * 2) // 20 ms at 48 kHz
        return encode(MediaFormat.MIMETYPE_AUDIO_OPUS, format, frames, { pcm }, { i -> i * 20_000L })
    }

    /** Writes [tracks] with the platform muxer; each track keeps its encoder output format. */
    fun mux(file: File, outputFormat: Int, vararg tracks: Encoded) {
        val muxer = MediaMuxer(file.absolutePath, outputFormat)
        val ids = tracks.map { muxer.addTrack(it.format) }
        muxer.start()
        tracks.forEachIndexed { t, enc ->
            for ((bytes, info) in enc.samples) {
                muxer.writeSampleData(ids[t], ByteBuffer.wrap(bytes), info)
            }
        }
        muxer.stop()
        muxer.release()
    }

    private fun encode(
        mime: String,
        format: MediaFormat,
        frames: Int,
        input: (Int) -> ByteArray,
        ptsUs: (Int) -> Long,
    ): Encoded {
        val codec = MediaCodec.createEncoderByType(mime)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val samples = mutableListOf<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outputFormat: MediaFormat? = null
        var index = 0
        var inputDone = false
        val info = MediaCodec.BufferInfo()
        while (true) {
            if (!inputDone) {
                val inIx = codec.dequeueInputBuffer(10_000)
                if (inIx >= 0) {
                    val buf = codec.getInputBuffer(inIx)!!
                    buf.clear()
                    if (index >= frames) {
                        codec.queueInputBuffer(inIx, 0, 0, ptsUs(index), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val data = input(index)
                        buf.put(data, 0, minOf(data.size, buf.remaining()))
                        codec.queueInputBuffer(inIx, 0, minOf(data.size, buf.capacity()), ptsUs(index), 0)
                        index++
                    }
                }
            }
            val outIx = codec.dequeueOutputBuffer(info, 10_000)
            when {
                outIx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outputFormat = codec.outputFormat
                outIx >= 0 -> {
                    val buf = codec.getOutputBuffer(outIx)!!
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && !isConfig) {
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(bytes)
                        val copy = MediaCodec.BufferInfo().apply {
                            set(0, info.size, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv())
                        }
                        samples += bytes to copy
                    }
                    codec.releaseOutputBuffer(outIx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
        codec.stop()
        codec.release()
        return Encoded(outputFormat ?: error("$mime encoder produced no format"), samples)
    }

    // region MPEG-TS

    /**
     * Minimal MPEG-TS (PAT, PMT, one ADTS AAC elementary stream) — what concatenated HLS
     * segments look like before the remuxer turns them into MP4.
     */
    fun writeAdtsTs(file: File, aac: Encoded, sampleRate: Int = 44_100) {
        val out = ByteArrayOutputStream()
        val cc = IntArray(0x2000)
        fun packets(pid: Int, payload: ByteArray, startUnit: Boolean) {
            var offset = 0
            var first = true
            while (offset < payload.size) {
                val pkt = ByteArray(188)
                val room = 184
                val take = minOf(room, payload.size - offset)
                pkt[0] = 0x47
                pkt[1] = (((if (first && startUnit) 0x40 else 0) or (pid shr 8 and 0x1F))).toByte()
                pkt[2] = (pid and 0xFF).toByte()
                var at = 4
                if (take < room) {
                    // Adaptation field used purely as stuffing for the final short packet.
                    pkt[3] = (0x30 or (cc[pid] and 0x0F)).toByte()
                    val afLen = room - take - 1
                    pkt[4] = afLen.toByte()
                    if (afLen > 0) {
                        pkt[5] = 0
                        for (i in 6 until 5 + afLen) pkt[i] = 0xFF.toByte()
                    }
                    at = 5 + afLen
                } else {
                    pkt[3] = (0x10 or (cc[pid] and 0x0F)).toByte()
                }
                System.arraycopy(payload, offset, pkt, at, take)
                cc[pid]++
                offset += take
                first = false
                out.write(pkt)
            }
        }
        val pmtPid = 0x1000
        val audioPid = 0x100
        packets(0, byteArrayOf(0) + section(byteArrayOf(0x00, 0x01, 0xC1.toByte(), 0, 0, 0x00, 0x01, (0xE0 or (pmtPid shr 8)).toByte(), (pmtPid and 0xFF).toByte()), 0x00), true)
        packets(
            pmtPid,
            byteArrayOf(0) + section(
                byteArrayOf(
                    0x00, 0x01, 0xC1.toByte(), 0, 0,
                    (0xE0 or (audioPid shr 8)).toByte(), (audioPid and 0xFF).toByte(), // PCR PID
                    0xF0.toByte(), 0x00, // program info length
                    0x0F, (0xE0 or (audioPid shr 8)).toByte(), (audioPid and 0xFF).toByte(), 0xF0.toByte(), 0x00,
                ),
                0x02,
            ),
            true,
        )
        for ((frame, info) in aac.samples) {
            val pts = info.presentationTimeUs * 9 / 100 + 90_000 // 90 kHz, offset from zero
            packets(audioPid, pes(adts(frame, sampleRate), pts), true)
        }
        file.writeBytes(out.toByteArray())
    }

    private fun section(body: ByteArray, tableId: Int): ByteArray {
        val length = body.size + 4
        val head = byteArrayOf(tableId.toByte(), (0xB0 or (length shr 8 and 0x0F)).toByte(), (length and 0xFF).toByte())
        val withoutCrc = head + body
        val crc = crc32Mpeg(withoutCrc)
        return withoutCrc + ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array()
    }

    private fun crc32Mpeg(data: ByteArray): Int {
        var crc = -1
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc
    }

    private fun adts(frame: ByteArray, sampleRate: Int): ByteArray {
        val freqIndex = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000).indexOf(sampleRate)
        val len = frame.size + 7
        val header = byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(),
            ((1 shl 6) or (freqIndex shl 2)).toByte(), // AAC LC, mono (channel bits split below)
            ((1 shl 6) or (len shr 11)).toByte(),
            (len shr 3 and 0xFF).toByte(),
            ((len and 7) shl 5 or 0x1F).toByte(),
            0xFC.toByte(),
        )
        return header + frame
    }

    private fun pes(payload: ByteArray, pts: Long): ByteArray {
        val header = byteArrayOf(
            0, 0, 1, 0xC0.toByte(),
            ((payload.size + 8) shr 8).toByte(), ((payload.size + 8) and 0xFF).toByte(),
            0x80.toByte(), 0x80.toByte(), 5,
            (0x21 or ((pts shr 29).toInt() and 0x0E)).toByte(),
            (pts shr 22 and 0xFF).toByte(),
            ((pts shr 14).toInt() and 0xFE or 1).toByte(),
            (pts shr 7 and 0xFF).toByte(),
            ((pts shl 1).toInt() and 0xFE or 1).toByte(),
        )
        return header + payload
    }

    // endregion
}
