package org.gnosco.share2archivetoday.download.service

import org.gnosco.share2archivetoday.ytdlp.Preset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadRequestTest {

    @Test
    fun newOptionsSurviveTheJobExtrasRoundTrip() {
        val request = DownloadRequest(
            downloadId = "id",
            url = "https://example.test/v",
            originalUrl = "https://example.test/v?share=1",
            title = "T",
            preset = Preset.ARCHIVE,
            formatIds = listOf("v", "a-en", "a-es"),
            includeComments = true,
            keepOriginalStreams = true,
            timestampProof = true,
        )
        assertEquals(request, DownloadRequest.fromJson(JSONObject(request.toJson().toString())))
    }

    @Test
    fun shareCompatAndTranscodeRoundTrip() {
        val request = DownloadRequest("id", "u", "u", "T", Preset.SHARE_COMPAT, listOf("18"), transcode = true)
        assertEquals(request, DownloadRequest.fromJson(JSONObject(request.toJson().toString())))
    }

    @Test
    fun rowsFromBeforeTheNewOptionsDefaultToOff() {
        val legacy = JSONObject()
            .put("downloadId", "id")
            .put("url", "https://example.test/v")
            .put("preset", "archive")
            .put("formatIds", org.json.JSONArray(listOf("137", "140")))
        val request = DownloadRequest.fromJson(legacy)
        assertFalse(request.transcode)
        assertFalse(request.keepOriginalStreams)
        assertFalse(request.timestampProof)
    }
}
