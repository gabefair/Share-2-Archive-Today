package org.gnosco.share2archivetoday.ytdlp

import java.net.URI

/** Byte range within a resource; [offset] is inclusive, [length] in bytes. */
data class ByteRangeSpec(val offset: Long, val length: Long) {
    val last: Long get() = offset + length - 1
    fun header(): String = "bytes=$offset-$last"
}

data class HlsKey(val method: String, val uri: String?, val iv: ByteArray?) {
    override fun equals(other: Any?): Boolean =
        other is HlsKey && method == other.method && uri == other.uri && iv.contentEquals(other.iv)

    override fun hashCode(): Int =
        31 * (31 * method.hashCode() + (uri?.hashCode() ?: 0)) + iv.contentHashCode()
}

data class HlsInit(val uri: String, val byteRange: ByteRangeSpec?)

data class HlsSegment(
    val uri: String,
    val byteRange: ByteRangeSpec?,
    val key: HlsKey?,
    /** Media sequence number, the implicit AES-128 IV when the key has none. */
    val sequence: Long,
    val init: HlsInit?,
)

data class HlsMediaPlaylist(
    val segments: List<HlsSegment>,
    val endList: Boolean,
    val isMaster: Boolean,
)

/**
 * The subset of RFC 8216 media playlists that VOD sites use: segments, AES-128 keys,
 * EXT-X-MAP init sections and byte ranges. Anything else (SAMPLE-AES, live playlists,
 * changing init sections) is rejected by [NativeTransfer] and handed to yt-dlp.
 */
object HlsPlaylist {

    private val ATTRIBUTE = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    fun parse(text: String, baseUrl: String): HlsMediaPlaylist {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.firstOrNull()?.startsWith("#EXTM3U") == true) { "Not an M3U8 playlist" }

        val segments = mutableListOf<HlsSegment>()
        var sequence = 0L
        var key: HlsKey? = null
        var init: HlsInit? = null
        var pendingRange: String? = null
        var endList = false
        var isMaster = false
        var expectUri = false
        // EXT-X-BYTERANGE without an offset continues where the previous range of the same
        // resource ended.
        val nextOffset = mutableMapOf<String, Long>()

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF") ->
                    isMaster = true
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    val method = attrs["METHOD"] ?: "NONE"
                    key = if (method == "NONE") {
                        null
                    } else {
                        HlsKey(
                            method = method,
                            uri = attrs["URI"]?.let { resolve(baseUrl, it) },
                            iv = attrs["IV"]?.let(::parseIv),
                        )
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    val uri = resolve(baseUrl, attrs["URI"] ?: error("EXT-X-MAP without URI"))
                    init = HlsInit(uri, attrs["BYTERANGE"]?.let { parseRange(it, uri, nextOffset) })
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> pendingRange = line.substringAfter(':').trim()
                line.startsWith("#EXTINF") -> expectUri = true
                line.startsWith("#EXT-X-ENDLIST") -> endList = true
                line.startsWith("#") -> Unit
                expectUri -> {
                    val uri = resolve(baseUrl, line)
                    segments += HlsSegment(
                        uri = uri,
                        byteRange = pendingRange?.let { parseRange(it, uri, nextOffset) },
                        key = key,
                        sequence = sequence,
                        init = init,
                    )
                    sequence++
                    pendingRange = null
                    expectUri = false
                }
            }
        }
        return HlsMediaPlaylist(segments, endList, isMaster)
    }

    internal fun attributes(list: String): Map<String, String> =
        ATTRIBUTE.findAll(list).associate { m ->
            m.groupValues[1] to m.groupValues[2].removeSurrounding("\"")
        }

    /** The IV is a 128-bit big-endian value written as 0x-prefixed hex. */
    internal fun parseIv(raw: String): ByteArray {
        val hex = raw.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
        return ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /** IV for a key without one: the segment's media sequence number, big-endian. */
    fun sequenceIv(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        for (i in 0 until 8) iv[15 - i] = (sequence ushr (8 * i)).toByte()
        return iv
    }

    private fun parseRange(raw: String, uri: String, nextOffset: MutableMap<String, Long>): ByteRangeSpec {
        val length = raw.substringBefore('@').trim().toLong()
        val offset = if ('@' in raw) raw.substringAfter('@').trim().toLong() else nextOffset[uri] ?: 0L
        nextOffset[uri] = offset + length
        return ByteRangeSpec(offset, length)
    }

    internal fun resolve(base: String, ref: String): String =
        runCatching { URI(base).resolve(ref.replace(" ", "%20")).toString() }.getOrDefault(ref)
}
