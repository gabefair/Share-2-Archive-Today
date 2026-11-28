package org.gnosco.share2archivetoday.ytdlp

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/**
 * Verifies a detached OpenPGP v4 RSA signature (RFC 4880) against a bundled public key.
 *
 * Just enough OpenPGP for the in-app yt-dlp updater: yt-dlp signs SHA2-256SUMS with an
 * RSA-4096 key whose public half ships in the pinned submodule (public.key). The platform's
 * java.security does the RSA; no PGP library is bundled.
 */
object OpenPgpVerifier {

    class VerificationException(message: String) : Exception(message)

    /** A public key or subkey that can make signatures. */
    internal class PublicKey(val fingerprint: ByteArray, val modulus: BigInteger, val exponent: BigInteger) {
        val keyId: ByteArray get() = fingerprint.copyOfRange(fingerprint.size - 8, fingerprint.size)
    }

    /** @return the hex fingerprint of the key that made [signature] over [data]. */
    fun verifyDetached(data: ByteArray, signature: ByteArray, publicKey: ByteArray): String {
        val keys = parsePublicKeys(dearmor(publicKey))
        if (keys.isEmpty()) throw VerificationException("No RSA key in the bundled public key")
        val packets = packets(dearmor(signature)).filter { it.first == TAG_SIGNATURE }
        if (packets.isEmpty()) throw VerificationException("No signature packet")
        var lastError = "no signature matched the bundled key"
        for ((_, body) in packets) {
            try {
                return verifyOne(data, body, keys)
            } catch (e: VerificationException) {
                lastError = e.message ?: lastError
            }
        }
        throw VerificationException(lastError)
    }

    private fun verifyOne(data: ByteArray, sig: ByteArray, keys: List<PublicKey>): String {
        if (sig[0].toInt() != 4) throw VerificationException("Unsupported signature version ${sig[0]}")
        val sigType = sig[1].toInt() and 0xFF
        val pubAlgo = sig[2].toInt() and 0xFF
        val hashAlgo = sig[3].toInt() and 0xFF
        if (pubAlgo !in RSA_ALGOS) throw VerificationException("Signature is not RSA (algorithm $pubAlgo)")
        val hashName = HASHES[hashAlgo] ?: throw VerificationException("Unsupported hash algorithm $hashAlgo")
        val hashedLen = u16(sig, 4)
        val hashedEnd = 6 + hashedLen
        val hashedSub = sig.copyOfRange(6, hashedEnd)
        val unhashedLen = u16(sig, hashedEnd)
        val unhashedSub = sig.copyOfRange(hashedEnd + 2, hashedEnd + 2 + unhashedLen)
        var at = hashedEnd + 2 + unhashedLen
        val left16 = sig.copyOfRange(at, at + 2)
        at += 2
        val (sigValue, _) = mpi(sig, at)

        val issuers = issuerIds(hashedSub) + issuerIds(unhashedSub)
        val candidates = keys.filter { key ->
            issuers.isEmpty() || issuers.any { it.contentEquals(key.fingerprint) || it.contentEquals(key.keyId) }
        }
        if (candidates.isEmpty()) throw VerificationException("Signature was made by a key other than the bundled one")

        val signed = when (sigType) {
            0x00 -> data
            0x01 -> canonicalText(data)
            else -> throw VerificationException("Unsupported signature type 0x${sigType.toString(16)}")
        }
        val trailer = ByteArrayOutputStream().apply {
            write(sig, 0, hashedEnd)
            write(0x04)
            write(0xFF)
            write(hashedEnd ushr 24)
            write(hashedEnd ushr 16)
            write(hashedEnd ushr 8)
            write(hashedEnd)
        }.toByteArray()

        val digest = MessageDigest.getInstance(hashName).run {
            update(signed)
            update(trailer)
            digest()
        }
        if (!digest.copyOf(2).contentEquals(left16)) throw VerificationException("Digest prefix mismatch")

        for (key in candidates) {
            val modulusBytes = (key.modulus.bitLength() + 7) / 8
            val raw = sigValue.toByteArray().dropWhile { it.toInt() == 0 }.toByteArray()
            if (raw.size > modulusBytes) continue
            val padded = ByteArray(modulusBytes - raw.size) + raw
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(key.modulus, key.exponent))
            val ok = Signature.getInstance("${hashName.replace("-", "")}withRSA").run {
                initVerify(publicKey)
                update(signed)
                update(trailer)
                verify(padded)
            }
            if (ok) return key.fingerprint.toHex()
        }
        throw VerificationException("Bad signature")
    }

    internal fun parsePublicKeys(bytes: ByteArray): List<PublicKey> =
        packets(bytes).filter { it.first == TAG_PUBLIC_KEY || it.first == TAG_PUBLIC_SUBKEY }.mapNotNull { (_, body) ->
            if (body[0].toInt() != 4 || (body[5].toInt() and 0xFF) !in RSA_ALGOS) return@mapNotNull null
            val (n, afterN) = mpi(body, 6)
            val (e, _) = mpi(body, afterN)
            val fingerprint = MessageDigest.getInstance("SHA-1").run {
                update(0x99.toByte())
                update((body.size ushr 8).toByte())
                update(body.size.toByte())
                update(body)
                digest()
            }
            PublicKey(fingerprint, n, e)
        }

    /** Issuer key IDs (subpacket 16) and v4 fingerprints (subpacket 33). */
    private fun issuerIds(subpackets: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var at = 0
        while (at < subpackets.size) {
            val first = subpackets[at].toInt() and 0xFF
            val (length, header) = when {
                first < 192 -> first to 1
                first < 255 -> (((first - 192) shl 8) + (subpackets[at + 1].toInt() and 0xFF) + 192) to 2
                else -> u32(subpackets, at + 1) to 5
            }
            val type = subpackets[at + header].toInt() and 0x7F
            val body = subpackets.copyOfRange(at + header + 1, at + header + length)
            when (type) {
                16 -> out += body
                33 -> if (body.isNotEmpty() && body[0].toInt() == 4) out += body.copyOfRange(1, body.size)
            }
            at += header + length
        }
        return out
    }

    /** (tag, body) for every packet, old or new header format. */
    internal fun packets(bytes: ByteArray): List<Pair<Int, ByteArray>> {
        val out = mutableListOf<Pair<Int, ByteArray>>()
        var at = 0
        while (at < bytes.size) {
            val ctb = bytes[at].toInt() and 0xFF
            if (ctb and 0x80 == 0) throw VerificationException("Malformed OpenPGP packet")
            val tag: Int
            val length: Int
            if (ctb and 0x40 != 0) {
                tag = ctb and 0x3F
                val o1 = bytes[at + 1].toInt() and 0xFF
                when {
                    o1 < 192 -> { length = o1; at += 2 }
                    o1 < 224 -> { length = ((o1 - 192) shl 8) + (bytes[at + 2].toInt() and 0xFF) + 192; at += 3 }
                    o1 == 255 -> { length = u32(bytes, at + 2); at += 6 }
                    else -> throw VerificationException("Partial-length packets are not supported")
                }
            } else {
                tag = (ctb shr 2) and 0x0F
                when (ctb and 0x03) {
                    0 -> { length = bytes[at + 1].toInt() and 0xFF; at += 2 }
                    1 -> { length = u16(bytes, at + 1); at += 3 }
                    2 -> { length = u32(bytes, at + 1); at += 5 }
                    else -> { length = bytes.size - at - 1; at += 1 }
                }
            }
            if (length < 0 || at + length > bytes.size) throw VerificationException("Truncated OpenPGP packet")
            out += tag to bytes.copyOfRange(at, at + length)
            at += length
        }
        return out
    }

    /** Accepts binary or ASCII-armored input. */
    internal fun dearmor(input: ByteArray): ByteArray {
        val text = runCatching { String(input, Charsets.US_ASCII) }.getOrNull() ?: return input
        if (!text.trimStart().startsWith("-----BEGIN PGP")) return input
        val lines = text.lines().map { it.trim() }
        val start = lines.indexOfFirst { it.startsWith("-----BEGIN PGP") }
        var bodyStart = start + 1
        // Armor headers ("Comment: …") end at the first blank line.
        while (bodyStart < lines.size && lines[bodyStart].contains(':') && lines[bodyStart].isNotEmpty()) bodyStart++
        val body = lines.drop(bodyStart)
            .takeWhile { !it.startsWith("-----END PGP") }
            .filter { it.isNotEmpty() && !it.startsWith("=") }
            .joinToString("")
        return Base64.getDecoder().decode(body)
    }

    /** Text signatures hash lines with CRLF endings and trailing whitespace trimmed. */
    private fun canonicalText(data: ByteArray): ByteArray =
        String(data, Charsets.UTF_8).lines().joinToString("\r\n") { it.trimEnd(' ', '\t', '\r') }
            .toByteArray(Charsets.UTF_8)

    private fun mpi(bytes: ByteArray, at: Int): Pair<BigInteger, Int> {
        val bits = u16(bytes, at)
        val len = (bits + 7) / 8
        return BigInteger(1, bytes.copyOfRange(at + 2, at + 2 + len)) to at + 2 + len
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    private fun u32(b: ByteArray, at: Int) =
        ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)

    private const val TAG_SIGNATURE = 2
    private const val TAG_PUBLIC_KEY = 6
    private const val TAG_PUBLIC_SUBKEY = 14
    private val RSA_ALGOS = setOf(1, 3)
    private val HASHES = mapOf(2 to "SHA-1", 8 to "SHA-256", 9 to "SHA-384", 10 to "SHA-512", 11 to "SHA-224")
}
