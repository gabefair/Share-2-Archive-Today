package org.gnosco.share2archivetoday.ytdlp

import androidx.media3.common.MimeTypes
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONArray
import org.json.JSONObject

class SmallPartsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun onlyLegacyCodecsAreWorthReEncoding() {
        assertTrue(VideoTranscoder.isLegacyCodec("avc1.640028"))
        assertTrue(VideoTranscoder.isLegacyCodec("vp8"))
        assertFalse(VideoTranscoder.isLegacyCodec("av01.0.08M.08"))
        assertFalse(VideoTranscoder.isLegacyCodec("vp09.00.40.08"))
        assertFalse(VideoTranscoder.isLegacyCodec("hev1.1.6.L120"))
        assertFalse(VideoTranscoder.isLegacyCodec(null))
    }

    @Test
    fun transcodeTargetNeverExceedsSixtyPercentOfTheSource() {
        assertEquals(750_000, VideoTranscoder.targetBitrate(MimeTypes.VIDEO_H265, 480, null))
        assertEquals(562_500, VideoTranscoder.targetBitrate(MimeTypes.VIDEO_AV1, 480, null))
        assertEquals(600_000, VideoTranscoder.targetBitrate(MimeTypes.VIDEO_H265, 1080, 1_000_000))
        assertEquals(150_000, VideoTranscoder.targetBitrate(MimeTypes.VIDEO_H265, 360, 100_000))
    }

    @Test
    fun netscapeCookiesRoundTripAndReplaceByKey() {
        val file = tmp.newFile("cookies.txt")
        val jar = NetscapeCookies.Jar()
        jar.put(NetscapeCookies.Cookie(".example.com", "/", true, 2_000_000_000, "cf_clearance", "a"))
        jar.put(NetscapeCookies.Cookie(".example.com", "/", true, 2_000_000_000, "cf_clearance", "b"))
        jar.put(NetscapeCookies.Cookie(".youtube.com", "/", true, 2_000_000_000, "SID", "x=y"))
        NetscapeCookies.save(file, jar)

        assertTrue(file.readText().startsWith("# Netscape HTTP Cookie File"))
        val loaded = NetscapeCookies.load(file).cookies.values.toList()
        assertEquals(2, loaded.size)
        assertEquals("b", loaded.first { it.name == "cf_clearance" }.value)
        assertEquals("x=y", loaded.first { it.name == "SID" }.value)
    }

    @Test
    fun httpOnlyLinesAreRead() {
        val file = tmp.newFile("c.txt").apply {
            writeText("# Netscape HTTP Cookie File\n#HttpOnly_.example.com\tTRUE\t/\tTRUE\t0\tsid\tv\n# comment\n")
        }
        assertEquals("v", NetscapeCookies.load(file).cookies.values.single().value)
    }

    @Test
    fun botGuardChallengeIsDescrambled() {
        val inner = JSONArray().put("msg").put(JSONArray().put("js()")).put(JSONArray())
            .put("hash").put("program").put("globalName").put(JSONObject.NULL).put("blob")
        val shifted = inner.toString().toByteArray().map { (it - 97).toByte() }.toByteArray()
        val raw = JSONArray().put(JSONObject.NULL).put(Base64.getUrlEncoder().encodeToString(shifted)).toString()

        val challenge = PoTokenMinter.Challenge.parse(raw)
        assertEquals("js()", challenge.interpreterJs)
        assertNull(challenge.interpreterUrl)
        assertEquals("program", challenge.program)
        assertEquals("globalName", challenge.globalName)
    }

    @Test
    fun responseFactsRoundTrip() {
        val facts = ResponseFacts("https://cdn.test/v", 206, mapOf("ETag" to "\"abc\"", "Date" to "Sat, 28 Nov 2026 20:00:00 GMT"))
        assertEquals(facts, ResponseFacts.parse(JSONObject(facts.toJson().toString())))
    }
}
