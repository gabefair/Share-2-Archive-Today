package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** NativeTransfer over the platform HttpEngine against an in-process server. */
@RunWith(AndroidJUnit4::class)
class NativeTransferInstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: LocalHttpServer
    private lateinit var dir: File

    @Before
    fun setUp() {
        server = LocalHttpServer()
        dir = File(context.cacheDir, "transfer-test").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() = server.close()

    private fun plan(
        path: String,
        protocol: String,
        filesize: Long? = null,
        chunk: Long? = null,
        fragments: List<Fragment> = emptyList(),
        fragmentBase: String? = null,
    ) = StreamPlan(
        formatId = "f", protocol = protocol, url = server.base + path, manifestUrl = null,
        fragmentBaseUrl = fragmentBase, fragments = fragments, headers = mapOf("User-Agent" to "test"),
        cookie = null, filesize = filesize, httpChunkSize = chunk, ext = "bin",
        vcodec = "avc1", acodec = null, height = 360, native = true,
    )

    private fun transfer(cancelled: () -> Boolean = { false }) =
        NativeTransfer(context, cancelled) { _, _ -> }

    @Test
    fun progressiveDownloadsInParallelChunks() {
        val body = Random(1).nextBytes(5 * 1024 * 1024 + 123)
        server.serve("/v.bin", body)

        val out = transfer().download(plan("/v.bin", "https", body.size.toLong(), chunk = 1L shl 20), File(dir, "v.bin"))

        assertArrayEquals(body, out.readBytes())
        assertEquals(6, server.requests.count { it.startsWith("/v.bin bytes=") && !it.endsWith("=0-0") })
    }

    @Test
    fun progressiveResumesOnlyMissingChunks() {
        val mib = 1 shl 20
        val body = Random(2).nextBytes(3 * mib)
        server.serve("/r.bin", body)
        val dest = File(dir, "r.bin")
        // A previous attempt finished chunk 0 only.
        File(dest.path + ".part").writeBytes(body.copyOf(mib) + ByteArray(2 * mib))
        val state = ChunkState.create(body.size.toLong(), mib.toLong()).apply { markDone(0) }
        File(dest.path + ".state").writeText(state.toJson())

        transfer().download(plan("/r.bin", "https", body.size.toLong(), chunk = mib.toLong()), dest)

        assertArrayEquals(body, dest.readBytes())
        assertFalse(server.requests.any { it == "/r.bin bytes=0-${mib - 1}" })
    }

    @Test
    fun hlsDecryptsAes128WithExplicitAndSequenceIvs() {
        val key = Random(3).nextBytes(16)
        val explicitIv = Random(4).nextBytes(16)
        val plain = List(3) { Random(10 + it).nextBytes(4000 + it) }
        fun enc(data: ByteArray, iv: ByteArray): ByteArray =
            Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            }.doFinal(data)
        server.serve("/hls/key.bin", key)
        server.serve("/hls/s0.ts", enc(plain[0], explicitIv))
        server.serve("/hls/s1.ts", enc(plain[1], HlsPlaylist.sequenceIv(41)))
        server.serve("/hls/s2.ts", plain[2])
        val hex = explicitIv.joinToString("") { "%02x".format(it) }
        server.serve(
            "/hls/index.m3u8",
            """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:40
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x$hex
            #EXTINF:2,
            s0.ts
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:2,
            s1.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:2,
            s2.ts
            #EXT-X-ENDLIST
            """.trimIndent().toByteArray(),
        )

        val out = transfer().download(plan("/hls/index.m3u8", "m3u8_native"), File(dir, "hls.ts"))

        assertArrayEquals(plain[0] + plain[1] + plain[2], out.readBytes())
        assertEquals("the key is fetched once", 1, server.requests.count { it.startsWith("/hls/key.bin") })
    }

    @Test(expected = IncompleteTransferException::class)
    fun hlsMissingSegmentFails() {
        server.serve("/m/a.ts", ByteArray(100))
        server.serve("/m/index.m3u8", "#EXTM3U\n#EXTINF:2,\na.ts\n#EXTINF:2,\ngone.ts\n#EXT-X-ENDLIST\n".toByteArray())
        transfer().download(plan("/m/index.m3u8", "m3u8_native"), File(dir, "m.ts"))
    }

    @Test(expected = NativeUnsupportedException::class)
    fun hlsMasterPlaylistIsHandedBack() {
        server.serve("/master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n".toByteArray())
        transfer().download(plan("/master.m3u8", "m3u8_native"), File(dir, "x.ts"))
    }

    @Test(expected = NativeUnsupportedException::class)
    fun liveHlsIsHandedBack() {
        server.serve("/live.m3u8", "#EXTM3U\n#EXTINF:2,\na.ts\n".toByteArray())
        transfer().download(plan("/live.m3u8", "m3u8_native"), File(dir, "x.ts"))
    }

    @Test
    fun dashFragmentsAreConcatenatedInOrder() {
        val parts = List(4) { Random(20 + it).nextBytes(2000) }
        parts.forEachIndexed { i, p -> server.serve("/dash/seg$i.m4s", p) }

        val fragments = parts.indices.map { Fragment(url = null, path = "seg$it.m4s", range = null) }
        val out = transfer().download(
            plan("/dash/manifest.mpd", "http_dash_segments", fragments = fragments, fragmentBase = server.base + "/dash/"),
            File(dir, "d.mp4"),
        )

        assertArrayEquals(parts.reduce(ByteArray::plus), out.readBytes())
    }

    @Test(expected = UrlExpiredException::class)
    fun forbiddenMeansTheUrlExpired() {
        server.status("/expired.bin", 403)
        transfer().download(plan("/expired.bin", "https", filesize = 10), File(dir, "e.bin"))
    }

    @Test(expected = TransferCancelled::class)
    fun cancelStopsBeforeAnyRequest() {
        server.serve("/c.bin", ByteArray(10))
        transfer(cancelled = { true }).download(plan("/c.bin", "https", filesize = 10), File(dir, "c.bin"))
    }
}
