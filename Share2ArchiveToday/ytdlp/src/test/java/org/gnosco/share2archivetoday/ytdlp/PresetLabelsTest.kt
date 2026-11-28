package org.gnosco.share2archivetoday.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PresetLabelsTest {

    private fun choice(
        height: Int? = 1080,
        fps: Double? = 30.0,
        vcodec: String? = "av01.0.08M.08",
        acodec: String? = "opus",
        bytes: Long? = 300L * 1024 * 1024,
    ) = PresetChoice(listOf("v", "a"), height, fps, vcodec, acodec, bytes, listOf("https"))

    @Test
    fun codecNamesAreHumanReadable() {
        assertEquals("AV1", PresetLabels.videoCodec("av01.0.08M.08"))
        assertEquals("VP9", PresetLabels.videoCodec("vp09.00.40.08"))
        assertEquals("VP9", PresetLabels.videoCodec("vp9"))
        assertEquals("H.264", PresetLabels.videoCodec("avc1.640028"))
        assertEquals("HEVC", PresetLabels.videoCodec("hvc1.1.6.L120.90"))
        assertEquals("Opus", PresetLabels.audioCodec("opus"))
        assertEquals("AAC", PresetLabels.audioCodec("mp4a.40.2"))
        assertNull(PresetLabels.videoCodec("none"))
        assertNull(PresetLabels.audioCodec(null))
    }

    @Test
    fun detailCombinesResolutionCodecsAndSize() {
        assertEquals("1080p · AV1 + Opus · 300 MB", PresetLabels.detail(choice()))
        assertEquals("1080p60 · AV1 + Opus · 300 MB", PresetLabels.detail(choice(fps = 60.0)))
    }

    @Test
    fun unknownPartsAreLeftOut() {
        assertEquals("480p · VP9", PresetLabels.detail(choice(height = 480, vcodec = "vp9", acodec = null, bytes = null)))
        assertEquals("", PresetLabels.detail(choice(height = null, vcodec = null, acodec = null, bytes = null)))
    }

    @Test
    fun audioOnlyOmitsVideoFields() {
        assertEquals("Opus · 4 MB", PresetLabels.detail(choice(bytes = 4L * 1024 * 1024), audioOnly = true))
    }

    @Test
    fun largeSizesSwitchToGigabytes() {
        assertEquals("2.50 GB", PresetLabels.size((2.5 * 1024 * 1024 * 1024).toLong()))
        assertNull(PresetLabels.size(0))
    }
}
