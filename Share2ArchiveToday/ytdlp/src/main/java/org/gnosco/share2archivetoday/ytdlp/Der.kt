package org.gnosco.share2archivetoday.ytdlp

import java.io.ByteArrayOutputStream
import java.math.BigInteger

/** Minimal ASN.1 DER reader/writer: enough for RFC 3161 requests, tokens and CMS. */
internal object Der {

    const val INTEGER = 0x02
    const val BIT_STRING = 0x03
    const val OCTET_STRING = 0x04
    const val NULL = 0x05
    const val OID = 0x06
    const val UTF8_STRING = 0x0C
    const val PRINTABLE_STRING = 0x13
    const val IA5_STRING = 0x16
    const val GENERALIZED_TIME = 0x18
    const val SEQUENCE = 0x30
    const val SET = 0x31
    const val BOOLEAN = 0x01

    /** One TLV. [raw] is the complete encoding, needed when a signature covers it. */
    class Node(val tag: Int, val content: ByteArray, val raw: ByteArray) {
        val constructed: Boolean get() = tag and 0x20 != 0
        val tagNumber: Int get() = tag and 0x1F
        val isContextSpecific: Boolean get() = tag and 0xC0 == 0x80

        fun children(): List<Node> = if (constructed) parseAll(content) else emptyList()

        fun child(index: Int): Node = children()[index]

        fun integer(): BigInteger = BigInteger(content)

        fun oid(): String {
            require(tag == OID) { "not an OID" }
            val parts = mutableListOf<Long>()
            var value = 0L
            for (b in content) {
                value = (value shl 7) or (b.toLong() and 0x7F)
                if (b.toInt() and 0x80 == 0) {
                    if (parts.isEmpty()) {
                        val first = if (value < 80) value / 40 else 2
                        parts += first
                        parts += value - first * 40
                    } else {
                        parts += value
                    }
                    value = 0
                }
            }
            return parts.joinToString(".")
        }

        /** OCTET STRING content, joining BER constructed segments if a TSA used them. */
        fun octets(): ByteArray =
            if (!constructed) content else children().fold(ByteArray(0)) { acc, n -> acc + n.octets() }

        fun string(): String = String(content, Charsets.UTF_8)
    }

    fun parse(data: ByteArray): Node = parseAll(data).first()

    fun parseAll(data: ByteArray): List<Node> {
        val out = mutableListOf<Node>()
        var at = 0
        while (at < data.size) {
            val start = at
            val tag = data[at++].toInt() and 0xFF
            require(tag and 0x1F != 0x1F) { "multi-byte tags are not supported" }
            var length = data[at++].toInt() and 0xFF
            if (length and 0x80 != 0) {
                val count = length and 0x7F
                require(count in 1..4) { "unsupported DER length" }
                length = 0
                repeat(count) { length = (length shl 8) or (data[at++].toInt() and 0xFF) }
            }
            require(length >= 0 && at + length <= data.size) { "DER length overruns the buffer" }
            out += Node(tag, data.copyOfRange(at, at + length), data.copyOfRange(start, at + length))
            at += length
        }
        return out
    }

    // region writer

    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = content.size
        when {
            n < 0x80 -> out.write(n)
            n <= 0xFF -> { out.write(0x81); out.write(n) }
            n <= 0xFFFF -> { out.write(0x82); out.write(n shr 8); out.write(n) }
            else -> { out.write(0x83); out.write(n shr 16); out.write(n shr 8); out.write(n) }
        }
        out.write(content)
        return out.toByteArray()
    }

    fun sequence(vararg items: ByteArray): ByteArray = tlv(SEQUENCE, items.fold(ByteArray(0)) { a, b -> a + b })

    fun integer(value: BigInteger): ByteArray = tlv(INTEGER, value.toByteArray())

    fun integer(value: Long): ByteArray = integer(BigInteger.valueOf(value))

    fun octetString(value: ByteArray): ByteArray = tlv(OCTET_STRING, value)

    fun nullValue(): ByteArray = byteArrayOf(NULL.toByte(), 0)

    fun bool(value: Boolean): ByteArray = tlv(BOOLEAN, byteArrayOf(if (value) 0xFF.toByte() else 0))

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        fun base128(v: Long) {
            val stack = ArrayDeque<Int>()
            var x = v
            stack.addFirst((x and 0x7F).toInt())
            x = x shr 7
            while (x > 0) {
                stack.addFirst(((x and 0x7F) or 0x80).toInt())
                x = x shr 7
            }
            stack.forEach(out::write)
        }
        base128(parts[0] * 40 + parts[1])
        parts.drop(2).forEach(::base128)
        return tlv(OID, out.toByteArray())
    }

    // endregion
}
