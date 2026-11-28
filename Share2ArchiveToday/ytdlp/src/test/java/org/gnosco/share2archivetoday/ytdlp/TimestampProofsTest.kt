package org.gnosco.share2archivetoday.ytdlp

import java.math.BigInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixtures: freetsa.tsr is a real freetsa.org reply to the request [Rfc3161.request] builds
 * for SHA-256(manifest.txt) with nonce 0x0123456789abcdef. The OpenTimestamps calendar
 * replies are real responses from the a/b pool calendars; expected-single.ots was written by
 * the reference python-opentimestamps library for the same inputs.
 */
class TimestampProofsTest {

    private fun resource(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("timestamp/$name")!!.use { it.readBytes() }

    private val digest = Hashing.sha256(resource("manifest.txt"))
    private val nonce = BigInteger("0123456789abcdef", 16)

    @Test
    fun requestIsTheDerTheTsaAnswered() {
        val expected = "30430201013031300d060960864801650304020105000420" +
            digest.toHex() + "02080123456789abcdef0101ff"
        assertEquals(expected, Rfc3161.request(digest, nonce).toHex())
    }

    @Test
    fun parsesAndVerifiesARealToken() {
        val token = Rfc3161.parseResponse(resource("freetsa.tsr"), digest, nonce)
        assertTrue(token.genTime, token.genTime.matches(Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d+)?Z""")))
        assertTrue("CMS signature must verify against the embedded TSA certificate", token.signatureVerified)
        assertTrue(token.signer.orEmpty().contains("Free TSA", ignoreCase = true))
    }

    @Test(expected = Rfc3161.TimestampException::class)
    fun rejectsATokenForAnotherHash() {
        Rfc3161.parseResponse(resource("freetsa.tsr"), Hashing.sha256("other".toByteArray()), nonce)
    }

    @Test(expected = Rfc3161.TimestampException::class)
    fun rejectsAReplayedNonce() {
        Rfc3161.parseResponse(resource("freetsa.tsr"), digest, BigInteger.TEN)
    }

    @Test(expected = Rfc3161.TimestampException::class)
    fun rejectsARefusal() {
        // TimeStampResp { status { rejection(2) } }
        val refusal = Der.sequence(Der.sequence(Der.integer(2)))
        Rfc3161.parseResponse(refusal, digest, nonce)
    }

    @Test
    fun generalizedTimeBecomesIso() {
        assertEquals("2026-11-28T20:59:01Z", Rfc3161.generalizedTimeToIso("20261128205901Z"))
        assertEquals("2026-11-28T20:59:01.25Z", Rfc3161.generalizedTimeToIso("20261128205901.25Z"))
    }

    @Test
    fun otsMatchesTheReferenceImplementation() {
        val nonceA = ByteArray(16) { it.toByte() }
        val ots = OpenTimestamps.detached(digest, listOf(nonceA to resource("ots-calendar-a.bin")))
        assertArrayEquals(resource("expected-single.ots"), ots)
    }

    @Test
    fun otsForksOneBranchPerCalendar() {
        val nonceA = ByteArray(16) { it.toByte() }
        val nonceB = ByteArray(16) { (it + 16).toByte() }
        val a = resource("ots-calendar-a.bin")
        val b = resource("ots-calendar-b.bin")
        val ots = OpenTimestamps.detached(digest, listOf(nonceA to a, nonceB to b))
        val header = OpenTimestamps.HEADER_MAGIC.size + 1 + 1 + 32
        assertArrayEquals(OpenTimestamps.HEADER_MAGIC, ots.copyOf(OpenTimestamps.HEADER_MAGIC.size))
        assertEquals(0xff, ots[header].toInt() and 0xff)
        assertEquals(header + 1 + (2 + 16 + 1 + a.size) + (2 + 16 + 1 + b.size), ots.size)
    }

    @Test
    fun derOidsRoundTrip() {
        for (oid in listOf(Rfc3161.OID_SHA256, "1.2.840.113549.1.9.16.1.4", "2.5.4.3")) {
            assertEquals(oid, Der.parse(Der.oid(oid)).oid())
        }
    }
}
