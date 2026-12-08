package org.gnosco.share2archivetoday.ytdlp

import java.util.concurrent.ExecutionException
import org.junit.Assert.assertEquals
import org.junit.Test

class YtDlpFailureClassifierTest {

    @Test
    fun unsupportedUrl() {
        val t = ExecutionException(
            RuntimeException("DownloadError: ERROR: Unsupported URL: https://www.xnxx.com/todays-selection"),
        )
        assertEquals(YtDlpFailureClassifier.Kind.UNSUPPORTED_URL, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun http403() {
        val t = RuntimeException("ERROR: unable to download video data: HTTP Error 403: Forbidden")
        assertEquals(YtDlpFailureClassifier.Kind.HTTP_FORBIDDEN, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun youtubeBotCheckIsNotReportedAsPrivate() {
        val t = RuntimeException(
            "DownloadError: ERROR: [youtube] dQw4w9WgXcQ: Sign in to confirm you're not a bot. " +
                "Use --cookies-from-browser or --cookies for the authentication.",
        )
        assertEquals(YtDlpFailureClassifier.Kind.BOT_CHECK, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun cloudflareChallengeIsBotCheck() {
        val t = RuntimeException("ERROR: [generic] Unable to download webpage: HTTP Error 403: Forbidden (cf-mitigated: challenge)")
        assertEquals(YtDlpFailureClassifier.Kind.BOT_CHECK, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun privateVideoStaysPrivate() {
        val t = RuntimeException("ERROR: [youtube] abc: Private video. Sign in if you've been granted access to this video")
        assertEquals(YtDlpFailureClassifier.Kind.PRIVATE_OR_LOGIN, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun networkTimeout() {
        val t = RuntimeException("ERROR: [youtube] Unable to download webpage: timed out")
        assertEquals(YtDlpFailureClassifier.Kind.NETWORK, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun nativeEngineErrorsAreClassifiedByType() {
        val k = YtDlpFailureClassifier::classify
        assertEquals(YtDlpFailureClassifier.Kind.CANCELLED, k(ExecutionException(TransferCancelled())))
        assertEquals(
            YtDlpFailureClassifier.Kind.INCOMPLETE_FRAGMENTS,
            k(IncompleteTransferException("Chunk 3 incomplete: 10 of 20 bytes")),
        )
        assertEquals(YtDlpFailureClassifier.Kind.HTTP_FORBIDDEN, k(UrlExpiredException(403, "https://x/v")))
        assertEquals(YtDlpFailureClassifier.Kind.HTTP_NOT_FOUND, k(HttpStatusException(404, "https://x/v")))
        assertEquals(YtDlpFailureClassifier.Kind.MUX_FAILED, k(UnsupportedRemuxException("audio/mpeg cannot be stored in m4a")))
    }

    @Test
    fun cronetNetworkErrorsAreNetwork() {
        val t = java.io.IOException("Exception in CronetUrlRequest: net::ERR_INTERNET_DISCONNECTED")
        assertEquals(YtDlpFailureClassifier.Kind.NETWORK, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun crashedSiteExtractorIsExtractorBroken() {
        val t = ExecutionException(
            RuntimeException(
                "PyException: DownloadError: ERROR: An extractor error has occurred. (caused by KeyError('title')); " +
                    "please report this issue on  https://github.com/yt-dlp/yt-dlp/issues?q= , filling out the " +
                    "appropriate issue template. Confirm you are on the latest version using  yt-dlp -U",
            ),
        )
        assertEquals(YtDlpFailureClassifier.Kind.EXTRACTOR_BROKEN, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun pageWithoutVideoIsUnsupported() {
        val t = RuntimeException("RuntimeError: No playable video found on this page (Npr)")
        assertEquals(YtDlpFailureClassifier.Kind.UNSUPPORTED_URL, YtDlpFailureClassifier.classify(t))
    }

    @Test
    fun rootMessageStripsPrefixes() {
        val t = ExecutionException(RuntimeException("DownloadError: ERROR: Unsupported URL: https://x.test/a"))
        assertEquals(
            "Unsupported URL: https://x.test/a",
            YtDlpFailureClassifier.rootMessage(t),
        )
    }
}
