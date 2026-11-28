package org.gnosco.share2archivetoday.ytdlp

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Edits the `moov` box of an MP4 in place, without moving `mdat`.
 *
 * Every chunk offset (stco/co64) points into mdat, so the edited moov must land where it
 * cannot shift mdat: either moov is the last box (overwrite it and truncate), or it sits
 * before mdat inside a run of `free` padding big enough to absorb the growth. StreamRemuxer
 * reserves that padding up front, sized from the edits it already knows are coming, so a
 * fast-start file can still be tagged afterwards. Only the moov region is rewritten; a
 * multi-gigabyte capture is never copied.
 */
object Mp4MoovEditor {

    /** HDR10 static metadata as Android reports it (MediaFormat.KEY_HDR_STATIC_INFO). */
    class HdrStaticInfo(
        /** R, G, B, white point x/y in 0.00002 units. */
        val primaries: IntArray,
        val maxLuminanceCdm2: Int,
        /** 0.0001 cd/m² units. */
        val minLuminance: Int,
        val maxCll: Int,
        val maxFall: Int,
    ) {
        companion object {
            /** CTA-861.3 Static Metadata Descriptor Type 1: type byte 0, then 12 LE uint16. */
            fun fromAndroid(raw: ByteArray?): HdrStaticInfo? {
                if (raw == null || raw.size < 25 || raw[0].toInt() != 0) return null
                val b = ByteBuffer.wrap(raw, 1, 24).order(ByteOrder.LITTLE_ENDIAN)
                val v = IntArray(12) { b.short.toInt() and 0xFFFF }
                if (v.all { it == 0 }) return null
                return HdrStaticInfo(v.copyOfRange(0, 8), v[8], v[9], v[10], v[11])
            }
        }
    }

    data class Edits(
        /** A complete `udta` box replacing any existing one, or null to leave it. */
        val udta: ByteArray? = null,
        val hdr: HdrStaticInfo? = null,
        /** Put every audio track in one alternate group; only the first stays enabled. */
        val groupAudioTracks: Boolean = false,
    ) {
        val isEmpty: Boolean get() = udta == null && hdr == null && !groupAudioTracks
    }

    sealed class Outcome {
        data class Written(val applied: List<String>) : Outcome()
        data class Skipped(val reason: String) : Outcome()
    }

    /** Bytes the edits can add to moov; StreamRemuxer reserves this much padding. */
    fun growthBound(edits: Edits): Int =
        (edits.udta?.size ?: 0) + (if (edits.hdr != null) HDR_BOXES_BYTES else 0) + SLACK_BYTES

    fun apply(file: File, edits: Edits): Outcome {
        if (edits.isEmpty) return Outcome.Skipped("nothing to change")
        return RandomAccessFile(file, "rw").use { raf ->
            val top = readTopLevel(raf)
            val moovIndex = top.indexOfFirst { it.type == "moov" }
            if (moovIndex < 0) return Outcome.Skipped("no moov box")
            val moov = top[moovIndex]
            if (moov.size > Int.MAX_VALUE) return Outcome.Skipped("moov too large")
            val original = ByteArray(moov.size.toInt()).also {
                raf.seek(moov.offset)
                raf.readFully(it)
            }
            val tree = Box.parse(original, 0, original.size).single()
            val applied = edit(tree, edits)
            if (applied.isEmpty()) return Outcome.Skipped("no applicable change")
            val updated = tree.serialize()

            val lastMdat = top.indexOfLast { it.type == "mdat" }
            val firstMdat = top.indexOfFirst { it.type == "mdat" }
            val onlyPaddingAfter = top.drop(moovIndex + 1).all { it.type in PADDING }
            when {
                lastMdat < moovIndex && onlyPaddingAfter -> {
                    raf.seek(moov.offset)
                    raf.write(updated)
                    raf.setLength(moov.offset + updated.size)
                }
                firstMdat > moovIndex -> {
                    var start = moovIndex
                    while (start > 0 && top[start - 1].type in PADDING) start--
                    var end = moovIndex
                    while (end + 1 < top.size && top[end + 1].type in PADDING) end++
                    val regionStart = top[start].offset
                    val regionSize = top[end].offset + top[end].size - regionStart
                    val leftover = regionSize - updated.size
                    if (leftover != 0L && leftover < 8) {
                        return Outcome.Skipped("not enough padding before mdat for the edited moov")
                    }
                    raf.seek(regionStart)
                    raf.write(updated)
                    if (leftover > 0) raf.write(freeBox(leftover))
                }
                else -> return Outcome.Skipped("moov sits between media data boxes")
            }
            raf.fd.sync()
            Outcome.Written(applied)
        }
    }

    private fun edit(moov: Box, edits: Edits): List<String> {
        val applied = mutableListOf<String>()
        edits.udta?.let { udta ->
            val parsed = Box.parse(udta, 0, udta.size).single()
            val children = moov.children ?: return@let
            val at = children.indexOfFirst { it.type == "udta" }
            if (at >= 0) children[at] = parsed else children += parsed
            applied += "udta"
        }
        val traks = moov.children.orEmpty().filter { it.type == "trak" }
        edits.hdr?.let { hdr ->
            val entry = traks.firstOrNull { handler(it) == "vide" }?.let(::sampleEntry) ?: return@let
            val children = entry.children ?: return@let
            val vp9 = entry.type == "vp09"
            val (mastering, light) = if (vp9) "SmDm" to "CoLL" else "mdcv" to "clli"
            if (children.none { it.type == mastering }) {
                children += Box.leaf(mastering, if (vp9) smdm(hdr) else mdcv(hdr))
                applied += mastering
            }
            if (children.none { it.type == light }) {
                children += Box.leaf(light, if (vp9) coll(hdr) else clli(hdr))
                applied += light
            }
        }
        if (edits.groupAudioTracks) {
            val audio = traks.filter { handler(it) == "soun" }
            if (audio.size > 1) {
                audio.forEachIndexed { i, trak ->
                    val tkhd = trak.child("tkhd") ?: return@forEachIndexed
                    setAlternateGroup(tkhd, group = 1, enabled = i == 0)
                }
                applied += "audio alternate group"
            }
        }
        return applied
    }

    private fun handler(trak: Box): String? {
        val hdlr = trak.child("mdia")?.child("hdlr")?.raw ?: return null
        if (hdlr.size < 12) return null
        return String(hdlr, 8, 4, StandardCharsets.US_ASCII)
    }

    private fun sampleEntry(trak: Box): Box? =
        trak.child("mdia")?.child("minf")?.child("stbl")?.child("stsd")?.children?.firstOrNull()

    /** tkhd: version(1) flags(3) … layer(2) alternate_group(2); offsets differ by version. */
    private fun setAlternateGroup(tkhd: Box, group: Int, enabled: Boolean) {
        val raw = tkhd.raw ?: return
        val version = raw[0].toInt()
        val groupAt = if (version == 1) 46 else 34
        if (raw.size < groupAt + 2) return
        raw[groupAt] = (group shr 8).toByte()
        raw[groupAt + 1] = group.toByte()
        // flags: 1 = enabled, 2 = in movie, 4 = in preview.
        raw[3] = (if (enabled) 0x07 else 0x06).toByte()
    }

    // region HDR boxes (ISO/IEC 14496-12 mdcv/clli; VP codec ISOBMFF binding SmDm/CoLL)

    private fun mdcv(h: HdrStaticInfo): ByteArray = ByteBuffer.allocate(24).apply {
        // SEI order: green, blue, red, then the white point; chroma in 0.00002 units.
        intArrayOf(2, 3, 4, 5, 0, 1, 6, 7).forEach { putShort(h.primaries[it].toShort()) }
        putInt(h.maxLuminanceCdm2 * 10_000)
        putInt(h.minLuminance)
    }.array()

    private fun clli(h: HdrStaticInfo): ByteArray = ByteBuffer.allocate(4).apply {
        putShort(h.maxCll.toShort())
        putShort(h.maxFall.toShort())
    }.array()

    private fun smdm(h: HdrStaticInfo): ByteArray = ByteBuffer.allocate(4 + 24).apply {
        putInt(0) // version 0, flags 0
        // R, G, B, white; chroma as 0.16 fixed point.
        for (i in 0 until 8) putShort(Math.round(h.primaries[i] * 0.00002 * 65_536).toInt().toShort())
        putInt(h.maxLuminanceCdm2 * 256) // 24.8 fixed point
        putInt(Math.round(h.minLuminance * 0.0001 * 16_384).toInt()) // 18.14 fixed point
    }.array()

    private fun coll(h: HdrStaticInfo): ByteArray = ByteBuffer.allocate(4 + 4).apply {
        putInt(0)
        putShort(h.maxCll.toShort())
        putShort(h.maxFall.toShort())
    }.array()

    // endregion

    internal data class TopBox(val type: String, val offset: Long, val size: Long)

    internal fun readTopLevel(raf: RandomAccessFile): List<TopBox> {
        val out = mutableListOf<TopBox>()
        var offset = 0L
        val length = raf.length()
        while (offset + 8 <= length) {
            raf.seek(offset)
            val size32 = raf.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also { raf.readFully(it) }.toString(StandardCharsets.US_ASCII)
            val size = when (size32) {
                1L -> raf.readLong()
                0L -> length - offset
                else -> size32
            }
            if (size < 8 || offset + size > length) break
            out += TopBox(type, offset, size)
            offset += size
        }
        return out
    }

    internal fun freeBox(size: Long): ByteArray {
        require(size in 8..Int.MAX_VALUE)
        return ByteBuffer.allocate(size.toInt()).apply {
            putInt(size.toInt())
            put("free".toByteArray(StandardCharsets.US_ASCII))
        }.array()
    }

    private val PADDING = setOf("free", "skip")
    private const val HDR_BOXES_BYTES = 8 + 28 + 8 + 8
    private const val SLACK_BYTES = 4 * 1024

    /**
     * A moov-subtree node. Containers keep parsed [children] after a fixed [prefix] (stsd's
     * version/count, a visual sample entry's 78 bytes of fields); everything else is [raw].
     */
    internal class Box private constructor(
        val type: String,
        val prefix: ByteArray,
        val children: MutableList<Box>?,
        val raw: ByteArray?,
    ) {
        fun child(type: String): Box? = children?.firstOrNull { it.type == type }

        fun serialize(): ByteArray {
            val body = ByteArrayOutputStream()
            if (children != null) {
                body.write(prefix)
                children.forEach { body.write(it.serialize()) }
            } else {
                body.write(raw!!)
            }
            val size = 8 + body.size()
            return ByteBuffer.allocate(size).apply {
                putInt(size)
                put(type.toByteArray(StandardCharsets.ISO_8859_1))
                put(body.toByteArray())
            }.array()
        }

        companion object {
            private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "dinf", "edts", "mvex")
            private val VISUAL_ENTRIES = setOf(
                "avc1", "avc3", "hvc1", "hev1", "vp08", "vp09", "av01", "dvh1", "dvhe", "dvav", "dva1", "mp4v",
            )

            fun leaf(type: String, payload: ByteArray) = Box(type, ByteArray(0), null, payload)

            fun parse(data: ByteArray, from: Int, until: Int): List<Box> {
                val out = mutableListOf<Box>()
                var at = from
                while (at + 8 <= until) {
                    val buf = ByteBuffer.wrap(data, at, until - at)
                    var size = buf.int.toLong() and 0xffffffffL
                    val type = String(data, at + 4, 4, StandardCharsets.ISO_8859_1)
                    var header = 8
                    if (size == 1L) {
                        size = buf.long
                        header = 16
                    } else if (size == 0L) {
                        size = (until - at).toLong()
                    }
                    require(size >= header && at + size <= until) { "Malformed $type box" }
                    val start = at + header
                    val end = (at + size).toInt()
                    out += build(type, data, start, end)
                    at = end
                }
                require(at == until) { "Trailing bytes in box list" }
                return out
            }

            private fun build(type: String, data: ByteArray, start: Int, end: Int): Box {
                val prefixLength = when (type) {
                    in CONTAINERS -> 0
                    "stsd" -> 8
                    in VISUAL_ENTRIES -> 78
                    else -> return leaf(type, data.copyOfRange(start, end))
                }
                if (end - start < prefixLength) return leaf(type, data.copyOfRange(start, end))
                val children = runCatching { parse(data, start + prefixLength, end) }.getOrNull()
                    ?: return leaf(type, data.copyOfRange(start, end))
                return Box(type, data.copyOfRange(start, start + prefixLength), children.toMutableList(), null)
            }
        }
    }
}
