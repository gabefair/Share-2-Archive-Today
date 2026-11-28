package org.gnosco.share2archivetoday.ytdlp

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsPlaylistTest {

    private val base = "https://cdn.example.test/v/720/index.m3u8"

    @Test
    fun parsesSegmentsAgainstThePlaylistUrl() {
        val pl = HlsPlaylist.parse(
            """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:7
            #EXTINF:6.0,
            seg7.ts
            #EXTINF:6.0,
            /abs/seg8.ts
            #EXTINF:4.0,
            https://other.test/seg9.ts
            #EXT-X-ENDLIST
            """.trimIndent(),
            base,
        )
        assertTrue(pl.endList)
        assertFalse(pl.isMaster)
        assertEquals(
            listOf(
                "https://cdn.example.test/v/720/seg7.ts",
                "https://cdn.example.test/abs/seg8.ts",
                "https://other.test/seg9.ts",
            ),
            pl.segments.map { it.uri },
        )
        assertEquals(listOf(7L, 8L, 9L), pl.segments.map { it.sequence })
        assertTrue(pl.segments.all { it.key == null && it.init == null })
    }

    @Test
    fun aes128KeysCarryUriAndExplicitIv() {
        val pl = HlsPlaylist.parse(
            """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k1.bin",IV=0x000102030405060708090A0B0C0D0E0F
            #EXTINF:4,
            a.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:4,
            b.ts
            #EXT-X-ENDLIST
            """.trimIndent(),
            base,
        )
        val key = pl.segments[0].key!!
        assertEquals("AES-128", key.method)
        assertEquals("https://cdn.example.test/v/720/keys/k1.bin", key.uri)
        assertArrayEquals(ByteArray(16) { it.toByte() }, key.iv)
        assertNull("METHOD=NONE clears the key", pl.segments[1].key)
    }

    @Test
    fun implicitIvIsTheMediaSequenceNumber() {
        val iv = HlsPlaylist.sequenceIv(0x0102L)
        assertArrayEquals(ByteArray(14) + byteArrayOf(0x01, 0x02), iv)
    }

    @Test
    fun byteRangesContinueWithinTheSameResource() {
        val pl = HlsPlaylist.parse(
            """
            #EXTM3U
            #EXT-X-MAP:URI="main.mp4",BYTERANGE="720@0"
            #EXT-X-BYTERANGE:1000@720
            #EXTINF:4,
            main.mp4
            #EXT-X-BYTERANGE:500
            #EXTINF:4,
            main.mp4
            #EXT-X-ENDLIST
            """.trimIndent(),
            base,
        )
        val init = pl.segments[0].init!!
        assertEquals(ByteRangeSpec(0, 720), init.byteRange)
        assertEquals(ByteRangeSpec(720, 1000), pl.segments[0].byteRange)
        // No offset: continues where the previous range of main.mp4 ended.
        assertEquals(ByteRangeSpec(1720, 500), pl.segments[1].byteRange)
        assertEquals("bytes=1720-2219", pl.segments[1].byteRange!!.header())
        assertEquals(init, pl.segments[1].init)
    }

    @Test
    fun livePlaylistHasNoEndList() {
        val pl = HlsPlaylist.parse("#EXTM3U\n#EXTINF:2,\nlive1.ts\n", base)
        assertFalse(pl.endList)
    }

    @Test
    fun quotedAttributesMayContainCommas() {
        val attrs = HlsPlaylist.attributes("""METHOD=AES-128,URI="k?a=1,b=2",KEYFORMAT="identity"""")
        assertEquals("k?a=1,b=2", attrs["URI"])
        assertEquals("identity", attrs["KEYFORMAT"])
    }

    /** yt-dlp's own fixtures are master playlists; the native engine must hand those back. */
    @Test
    fun upstreamMasterPlaylistsAreRecognised() {
        val dir = File("../third_party/yt-dlp/test/testdata/m3u8")
        val fixtures = dir.listFiles { f -> f.extension == "m3u8" }.orEmpty()
        assertTrue("upstream fixtures missing at ${dir.absolutePath}", fixtures.isNotEmpty())
        for (f in fixtures) {
            assertTrue("${f.name} should parse as a master playlist", HlsPlaylist.parse(f.readText(), base).isMaster)
        }
    }
}
