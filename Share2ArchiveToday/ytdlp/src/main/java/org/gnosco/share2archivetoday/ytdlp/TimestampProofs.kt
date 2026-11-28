package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Independent proof that a manifest existed at capture time.
 *
 * Only the SHA-256 of the manifest leaves the device. Two kinds of proof are requested:
 *
 *  - RFC 3161: a Time-Stamp Authority signs (hash, time). Verify later with
 *    `openssl ts -verify -data <manifest> -in <manifest>.tsr -CAfile <tsa-ca.pem>`.
 *  - OpenTimestamps: calendar servers commit the hash into Bitcoin. The proof is "pending"
 *    until a block confirms it (a few hours); `ots upgrade <file>.ots` then completes it, and
 *    `ots verify` checks it without trusting anyone.
 *
 * The manifest itself lists the SHA-256 of every published file, so proving the manifest
 * proves the media.
 */
object TimestampProofs {

    data class Proof(
        val kind: String,
        val service: String,
        val file: File,
        /** RFC 3161 genTime (UTC, ISO 8601) or null for a pending OpenTimestamps proof. */
        val time: String?,
        val detail: String,
    )

    val TSA_URLS = listOf("https://freetsa.org/tsr", "http://timestamp.digicert.com")
    val OTS_CALENDARS = listOf(
        "https://a.pool.opentimestamps.org",
        "https://b.pool.opentimestamps.org",
        "https://a.pool.eternitywall.com",
    )

    /** Requests both proofs for [manifest]; writes `<manifest>.tsr` / `.ots` beside it. */
    fun stamp(context: Context, manifest: File): List<Proof> {
        val digest = Hashing.sha256(manifest.readBytes())
        val proofs = mutableListOf<Proof>()
        val engine = SharedHttpEngine.get(context)
        fun post(url: String, body: ByteArray, contentType: String, accept: String): ByteArray {
            val conn = engine.openConnection(URL(url)) as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.setRequestProperty("Content-Type", contentType)
                conn.setRequestProperty("Accept", accept)
                conn.outputStream.use { it.write(body) }
                if (conn.responseCode !in 200..299) throw HttpStatusException(conn.responseCode, url)
                return conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }

        for (tsa in TSA_URLS) {
            val result = runCatching {
                val nonce = BigInteger(63, SecureRandom())
                val response = post(tsa, Rfc3161.request(digest, nonce), "application/timestamp-query", "application/timestamp-reply")
                val token = Rfc3161.parseResponse(response, digest, nonce)
                val file = File(manifest.path + ".tsr").apply { writeBytes(response) }
                Proof(
                    kind = "rfc3161",
                    service = tsa,
                    file = file,
                    time = token.genTime,
                    detail = buildString {
                        append("serial ${token.serial.toString(16)}")
                        token.signer?.let { append("; signed by $it") }
                        append(if (token.signatureVerified) "; CMS signature verified" else "; CMS signature NOT verified")
                    },
                )
            }.onFailure { Log.w(TAG, "RFC 3161 stamp from $tsa failed", it) }.getOrNull()
            if (result != null) {
                proofs += result
                break
            }
        }

        val commitments = mutableListOf<Pair<ByteArray, ByteArray>>()
        val services = mutableListOf<String>()
        for (calendar in OTS_CALENDARS) {
            if (commitments.size >= 2) break
            runCatching {
                val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
                val submitted = Hashing.sha256(digest + nonce)
                val response = post("$calendar/digest", submitted, "application/x-www-form-urlencoded", "application/vnd.opentimestamps.v1")
                require(response.isNotEmpty()) { "empty calendar response" }
                commitments += nonce to response
                services += calendar
            }.onFailure { Log.w(TAG, "OpenTimestamps submit to $calendar failed", it) }
        }
        if (commitments.isNotEmpty()) {
            val file = File(manifest.path + ".ots").apply { writeBytes(OpenTimestamps.detached(digest, commitments)) }
            proofs += Proof(
                kind = "opentimestamps",
                service = services.joinToString(", "),
                file = file,
                time = null,
                detail = "pending Bitcoin confirmation; run `ots upgrade` after a few hours",
            )
        }
        return proofs
    }

    private const val TAG = "TimestampProofs"
    private const val TIMEOUT_MS = 30_000
}

/** RFC 3161 Time-Stamp Protocol: request encoding and response checking. */
internal object Rfc3161 {

    const val OID_SHA256 = "2.16.840.1.101.3.4.2.1"
    private const val OID_SIGNED_DATA = "1.2.840.113549.1.7.2"
    private const val OID_TST_INFO = "1.2.840.113549.1.9.16.1.4"
    private const val OID_MESSAGE_DIGEST = "1.2.840.113549.1.9.4"
    private const val CONTEXT_0_CONSTRUCTED = 0xA0

    private val DIGESTS = mapOf(
        "1.3.14.3.2.26" to "SHA-1",
        OID_SHA256 to "SHA-256",
        "2.16.840.1.101.3.4.2.2" to "SHA-384",
        "2.16.840.1.101.3.4.2.3" to "SHA-512",
    )

    class Token(
        val genTime: String,
        val serial: BigInteger,
        val policy: String,
        val signer: String?,
        val signatureVerified: Boolean,
    )

    class TimestampException(message: String) : Exception(message)

    /** TimeStampReq v1 for a SHA-256 [digest], asking the TSA to include its certificate. */
    fun request(digest: ByteArray, nonce: BigInteger): ByteArray = Der.sequence(
        Der.integer(1),
        Der.sequence(Der.sequence(Der.oid(OID_SHA256), Der.nullValue()), Der.octetString(digest)),
        Der.integer(nonce),
        Der.bool(true),
    )

    fun parseResponse(response: ByteArray, digest: ByteArray, nonce: BigInteger?): Token {
        val resp = Der.parse(response).children()
        val status = resp.getOrNull(0)?.children()?.firstOrNull()?.integer()?.toInt()
            ?: throw TimestampException("No PKIStatus")
        // 0 = granted, 1 = grantedWithMods
        if (status !in 0..1) throw TimestampException("TSA refused the request (status $status)")
        val contentInfo = resp.getOrNull(1)?.children() ?: throw TimestampException("No time-stamp token")
        if (contentInfo[0].oid() != OID_SIGNED_DATA) throw TimestampException("Token is not CMS SignedData")
        val signedData = contentInfo[1].child(0).children()
        val encap = signedData[2].children()
        if (encap[0].oid() != OID_TST_INFO) throw TimestampException("Token does not carry TSTInfo")
        val tstInfoBytes = encap[1].child(0).octets()
        val tst = Der.parse(tstInfoBytes).children()

        val imprint = tst[2].children()
        if (imprint[0].child(0).oid() != OID_SHA256 || !imprint[1].octets().contentEquals(digest)) {
            throw TimestampException("Token is for a different hash")
        }
        val tokenNonce = tst.drop(5).firstOrNull { it.tag == Der.INTEGER }?.integer()
        if (nonce != null && tokenNonce != nonce) throw TimestampException("Nonce mismatch")

        val (verified, signer) = verifySignature(signedData, tstInfoBytes)
        return Token(
            genTime = generalizedTimeToIso(tst[4].string()),
            serial = tst[3].integer(),
            policy = tst[1].oid(),
            signer = signer,
            signatureVerified = verified,
        )
    }

    /**
     * Checks the CMS signature against the certificate the TSA embedded: the signed
     * messageDigest attribute must equal the hash of TSTInfo, and the signature over the
     * signed attributes must verify with that certificate's key. The certificate chain is
     * not validated here; that needs the TSA's root (openssl ts -verify -CAfile).
     */
    private fun verifySignature(signedData: List<Der.Node>, tstInfo: ByteArray): Pair<Boolean, String?> = runCatching {
        val certs = signedData.firstOrNull { it.tag == CONTEXT_0_CONSTRUCTED }?.children().orEmpty()
            .mapNotNull { node ->
                runCatching {
                    CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(node.raw)) as X509Certificate
                }.getOrNull()
            }
        val signerInfo = signedData.last().children().first().children()
        val digestAlg = DIGESTS[signerInfo[2].child(0).oid()] ?: return false to null
        // sid may itself be a primitive [0] (subjectKeyIdentifier); signedAttrs is constructed.
        val signedAttrs = signerInfo.firstOrNull { it.tag == CONTEXT_0_CONSTRUCTED } ?: return false to null
        val messageDigest = signedAttrs.children()
            .firstOrNull { it.child(0).oid() == OID_MESSAGE_DIGEST }
            ?.child(1)?.child(0)?.octets() ?: return false to null
        if (!MessageDigest.getInstance(digestAlg).digest(tstInfo).contentEquals(messageDigest)) {
            return false to null
        }
        // The signature covers the attributes re-tagged as a universal SET.
        val toVerify = signedAttrs.raw.copyOf().also { it[0] = Der.SET.toByte() }
        val sigIndex = signerInfo.indexOfLast { it.tag == Der.OCTET_STRING }
        val signature = signerInfo[sigIndex].content
        val sigAlgOid = signerInfo[sigIndex - 1].child(0).oid()
        val hashName = digestAlg.replace("-", "")
        val algorithm = when {
            sigAlgOid.startsWith("1.2.840.10045") -> "${hashName}withECDSA"
            else -> "${hashName}withRSA"
        }
        for (cert in certs) {
            val ok = runCatching {
                Signature.getInstance(algorithm).run {
                    initVerify(cert.publicKey)
                    update(toVerify)
                    verify(signature)
                }
            }.getOrDefault(false)
            if (ok) return true to cert.subjectX500Principal.name
        }
        false to certs.firstOrNull()?.subjectX500Principal?.name
    }.getOrDefault(false to null)

    /** "20261128203011Z" or with fractional seconds → "2026-11-28T20:30:11Z". */
    fun generalizedTimeToIso(raw: String): String {
        val main = raw.substringBefore('.').removeSuffix("Z")
        val fraction = raw.substringAfter('.', "").removeSuffix("Z")
        val parsed = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(main) ?: return raw
        val out = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return out.format(parsed) + (if (fraction.isNotEmpty()) ".$fraction" else "") + "Z"
    }
}

/**
 * OpenTimestamps detached proof (`.ots`) for a SHA-256 file digest.
 *
 * Each calendar gets its own random nonce: the proof records `append(nonce) → sha256 →
 * <calendar's timestamp>`, so a calendar never learns the manifest hash, and the separate
 * branches combine at the root without parsing the calendars' responses.
 */
internal object OpenTimestamps {

    val HEADER_MAGIC = byteArrayOf(
        0x00, 'O'.code.toByte(), 'p'.code.toByte(), 'e'.code.toByte(), 'n'.code.toByte(),
        'T'.code.toByte(), 'i'.code.toByte(), 'm'.code.toByte(), 'e'.code.toByte(), 's'.code.toByte(),
        't'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 's'.code.toByte(),
        0x00, 0x00, 'P'.code.toByte(), 'r'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(),
        'f'.code.toByte(), 0x00, 0xbf.toByte(), 0x89.toByte(), 0xe2.toByte(), 0xe8.toByte(),
        0x84.toByte(), 0xe8.toByte(), 0x92.toByte(), 0x94.toByte(),
    )
    private const val MAJOR_VERSION = 1
    private const val OP_SHA256 = 0x08
    private const val OP_APPEND = 0xf0
    private const val FORK = 0xff

    /** @param commitments (nonce, calendar response) per calendar, in submission order. */
    fun detached(digest: ByteArray, commitments: List<Pair<ByteArray, ByteArray>>): ByteArray {
        require(digest.size == 32 && commitments.isNotEmpty())
        val out = ByteArrayOutputStream()
        out.write(HEADER_MAGIC)
        writeVarUInt(out, MAJOR_VERSION.toLong())
        out.write(OP_SHA256)
        out.write(digest)
        commitments.forEachIndexed { i, (nonce, calendarTimestamp) ->
            if (i < commitments.lastIndex) out.write(FORK)
            out.write(OP_APPEND)
            writeVarUInt(out, nonce.size.toLong())
            out.write(nonce)
            out.write(OP_SHA256)
            out.write(calendarTimestamp)
        }
        return out.toByteArray()
    }

    private fun writeVarUInt(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(b)
                return
            }
            out.write(b or 0x80)
        }
    }
}
