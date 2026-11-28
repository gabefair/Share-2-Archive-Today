package org.gnosco.share2archivetoday.ytdlp

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Mp4MoovEditorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val mdatPayload = ByteArray(4096) { (it * 31).toByte() }
    private val udta = box("udta", box("meta", ByteArray(4) + box("ilst", ByteArray(0))))

    @Test
    fun trailingMoovIsRewrittenInPlaceWithoutMovingMdat() {
        val file = write(ftyp() + box("mdat", mdatPayload) + moov(videoTrak("avc1")))
        val mdatOffset = offsetOf(file, "mdat")

        val outcome = Mp4MoovEditor.apply(file, Mp4MoovEditor.Edits(udta = udta))

        assertTrue(outcome is Mp4MoovEditor.Outcome.Written)
        assertEquals(mdatOffset, offsetOf(file, "mdat"))
        assertArrayEquals(mdatPayload, payload(file, "mdat"))
        assertTrue(contains(payload(file, "moov"), "udta"))
    }

    @Test
    fun leadingMoovGrowsIntoReservedPadding() {
        val file = write(ftyp() + Mp4MoovEditor.freeBox(2048) + moov(videoTrak("avc1")) + box("mdat", mdatPayload))
        val mdatOffset = offsetOf(file, "mdat")
        val length = file.length()

        val outcome = Mp4MoovEditor.apply(file, Mp4MoovEditor.Edits(udta = udta))

        assertTrue(outcome is Mp4MoovEditor.Outcome.Written)
        assertEquals("mdat must not move", mdatOffset, offsetOf(file, "mdat"))
        assertEquals(length, file.length())
        assertArrayEquals(mdatPayload, payload(file, "mdat"))
        assertEquals(listOf("ftyp", "moov", "free", "mdat"), topLevel(file))
    }

    @Test
    fun leadingMoovWithoutPaddingIsLeftUntouched() {
        val original = ftyp() + moov(videoTrak("avc1")) + box("mdat", mdatPayload)
        val file = write(original)

        val outcome = Mp4MoovEditor.apply(file, Mp4MoovEditor.Edits(udta = udta))

        assertTrue(outcome is Mp4MoovEditor.Outcome.Skipped)
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun vp9GetsSmDmAndCoLL() {
        val file = write(ftyp() + box("mdat", mdatPayload) + moov(videoTrak("vp09")))
        val outcome = Mp4MoovEditor.apply(file, Mp4MoovEditor.Edits(hdr = hdr()))
        assertEquals(listOf("SmDm", "CoLL"), (outcome as Mp4MoovEditor.Outcome.Written).applied)
        val moov = payload(file, "moov")
        assertTrue(contains(moov, "SmDm"))
        assertTrue(contains(moov, "CoLL"))
    }

    @Test
    fun av1GetsMdcvInSeiOrder() {
        val file = write(ftyp() + box("mdat", mdatPayload) + moov(videoTrak("av01")))
        Mp4MoovEditor.apply(file, Mp4MoovEditor.Edits(hdr = hdr()))
        val moov = payload(file, "moov")
        val at = indexOf(moov, "mdcv") + 4
        val v = ByteBuffer.wrap(moov, at, 24)
        // green, blue, red, white (BT.2020: G 8500/39850, B 6550/2300, R 35400/14600).
        assertEquals(listOf(8500, 39850, 6550, 2300, 35400, 14600, 15635, 16450), List(8) { v.short.toInt() and 0xFFFF })
        assertEquals(1000 * 10_000, v.int)
        assertEquals(50, v.int)
        assertTrue(contains(moov, "clli"))
    }

    @Test
    fun extraAudioTracksBecomeAlternatives() {
        val file = write(ftyp() + box("mdat", mdatPayload) + moov(videoTrak("avc1"), audioTrak(), audioTrak()))
        Mp4MoovEditor.apply(file, Mp4MoovEditor.Edits(groupAudioTracks = true))
        val tkhds = allPayloads(payload(file, "moov"), "tkhd")
        // video untouched; both audio tracks in group 1; only the first enabled.
        assertEquals(0, u16(tkhds[0], 34))
        assertEquals(1, u16(tkhds[1], 34))
        assertEquals(1, u16(tkhds[2], 34))
        assertEquals(7, tkhds[1][3].toInt())
        assertEquals(6, tkhds[2][3].toInt())
    }

    @Test
    fun androidHdrStaticInfoIsParsed() {
        assertNotNull(Mp4MoovEditor.HdrStaticInfo.fromAndroid(androidHdr()))
        assertNull(Mp4MoovEditor.HdrStaticInfo.fromAndroid(ByteArray(25)))
        assertNull(Mp4MoovEditor.HdrStaticInfo.fromAndroid(null))
    }

    @Test
    fun chaptersAreWrittenAsNeroChpl() {
        val info = tmp.newFile("v.info.json").apply {
            writeText(
                """{"title":"T","chapters":[{"start_time":0,"title":"Intro"},{"start_time":90.5,"title":"Main"}]}""",
            )
        }
        val tags = ArchiveMediaEmbedder.prepare(listOf(DownloadSidecar(info.absolutePath, "infojson")))!!
        assertTrue("chapters" in tags.embedded)
        val at = indexOf(tags.udta, "chpl") + 4
        val chpl = ByteBuffer.wrap(tags.udta, at, tags.udta.size - at)
        assertEquals(1, chpl.get().toInt()) // version
        chpl.position(chpl.position() + 3 + 4)
        assertEquals(2, chpl.get().toInt())
        assertEquals(0L, chpl.long)
        assertEquals("Intro", String(ByteArray(chpl.get().toInt()).also { chpl.get(it) }))
        assertEquals(905_000_000L, chpl.long)
    }

    // region fixtures

    private fun hdr() = Mp4MoovEditor.HdrStaticInfo.fromAndroid(androidHdr())!!

    /** BT.2020 primaries, D65 white, 1000 cd/m² max, 0.005 cd/m² min, MaxCLL 1000, MaxFALL 400. */
    private fun androidHdr(): ByteArray = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(0)
        intArrayOf(35400, 14600, 8500, 39850, 6550, 2300, 15635, 16450, 1000, 50, 1000, 400)
            .forEach { putShort(it.toShort()) }
    }.array()

    private fun ftyp() = box("ftyp", "isom".ascii() + byteArrayOf(0, 0, 2, 0) + "isomiso2mp41".ascii())

    private fun moov(vararg traks: ByteArray) = box("moov", box("mvhd", ByteArray(100)) + traks.fold(ByteArray(0)) { a, b -> a + b })

    private fun tkhd(): ByteArray = box("tkhd", ByteArray(84).also { it[3] = 7 })

    private fun hdlr(type: String) = box("hdlr", ByteArray(8) + type.ascii() + ByteArray(13))

    private fun stsd(entry: ByteArray) = box("stsd", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1) + entry)

    private fun videoTrak(fourcc: String): ByteArray {
        val config = when (fourcc) {
            "vp09" -> box("vpcC", ByteArray(12))
            "av01" -> box("av1C", ByteArray(4))
            else -> box("avcC", ByteArray(8))
        }
        val entry = box(fourcc, ByteArray(78) + config)
        return box("trak", tkhd() + box("mdia", hdlr("vide") + box("minf", box("stbl", stsd(entry)))))
    }

    private fun audioTrak(): ByteArray {
        val entry = box("mp4a", ByteArray(28) + box("esds", ByteArray(20)))
        return box("trak", tkhd() + box("mdia", hdlr("soun") + box("minf", box("stbl", stsd(entry)))))
    }

    private fun box(type: String, content: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + content.size).putInt(8 + content.size).put(type.ascii()).put(content).array()

    private fun String.ascii() = toByteArray(StandardCharsets.ISO_8859_1)

    private fun write(bytes: ByteArray): File = tmp.newFile().apply { writeBytes(bytes) }

    private fun topLevel(file: File): List<String> =
        java.io.RandomAccessFile(file, "r").use { Mp4MoovEditor.readTopLevel(it).map { b -> b.type } }

    private fun offsetOf(file: File, type: String): Long =
        java.io.RandomAccessFile(file, "r").use { raf -> Mp4MoovEditor.readTopLevel(raf).first { it.type == type }.offset }

    private fun payload(file: File, type: String): ByteArray {
        val box = java.io.RandomAccessFile(file, "r").use { raf -> Mp4MoovEditor.readTopLevel(raf).first { it.type == type } }
        return file.readBytes().copyOfRange((box.offset + 8).toInt(), (box.offset + box.size).toInt())
    }

    private fun indexOf(haystack: ByteArray, type: String): Int {
        val needle = type.ascii()
        return (0..haystack.size - 4).first { i -> (0 until 4).all { haystack[i + it] == needle[it] } }
    }

    private fun contains(haystack: ByteArray, type: String) = runCatching { indexOf(haystack, type) }.isSuccess

    private fun allPayloads(haystack: ByteArray, type: String): List<ByteArray> {
        val needle = type.ascii()
        return (4..haystack.size - 4).filter { i -> (0 until 4).all { haystack[i + it] == needle[it] } }.map { i ->
            val size = ByteBuffer.wrap(haystack, i - 4, 4).int
            haystack.copyOfRange(i + 4, i - 4 + size)
        }
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    // endregion
}
