package org.gnosco.share2archivetoday.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Fixtures: the 2026.08.19 release's SHA2-256SUMS and .sig, and yt-dlp's public.key. */
class OpenPgpVerifierTest {

    private fun resource(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("openpgp/$name")!!.use { it.readBytes() }

    private val key = resource("yt-dlp-public.key")
    private val sums = resource("SHA2-256SUMS")
    private val signature = resource("SHA2-256SUMS.sig")

    @Test
    fun verifiesARealYtDlpReleaseSignature() {
        assertEquals(
            "ac0cbbe6848d6a873464af4e57cf65933b5a7581",
            OpenPgpVerifier.verifyDetached(sums, signature, key),
        )
    }

    @Test(expected = OpenPgpVerifier.VerificationException::class)
    fun rejectsATamperedChecksumFile() {
        val tampered = sums.copyOf().also { it[0] = if (it[0] == '0'.code.toByte()) '1'.code.toByte() else '0'.code.toByte() }
        OpenPgpVerifier.verifyDetached(tampered, signature, key)
    }

    @Test(expected = OpenPgpVerifier.VerificationException::class)
    fun rejectsASignatureByAnotherKey() {
        // A syntactically valid but unrelated armored block yields no matching key.
        val otherKey = "-----BEGIN PGP PUBLIC KEY BLOCK-----\n\nxsBNBGP78C4BCAC=\n-----END PGP PUBLIC KEY BLOCK-----\n"
        OpenPgpVerifier.verifyDetached(sums, signature, otherKey.toByteArray())
    }

    @Test
    fun picksTheZipappChecksumFromTheSignedFile() {
        assertEquals(
            "1fa6733c37ea6fb51c99ad8fe785e7b7e5f3246c9b980230329d4fb72ed8d4d6",
            YtDlpUpdater.expectedSha256(sums.decodeToString(), "yt-dlp"),
        )
        assertNull(YtDlpUpdater.expectedSha256(sums.decodeToString(), "no-such-asset"))
    }

    @Test
    fun releaseVersionsCompareNumerically() {
        assertEquals(-1, YtDlpUpdater.compareVersions("2026.08.19", "2026.08.19.1").coerceIn(-1, 1))
        assertEquals(1, YtDlpUpdater.compareVersions("2026.10.02", "2026.08.19").coerceIn(-1, 1))
        assertEquals(0, YtDlpUpdater.compareVersions("2026.08.19", "2026.08.19"))
    }
}
