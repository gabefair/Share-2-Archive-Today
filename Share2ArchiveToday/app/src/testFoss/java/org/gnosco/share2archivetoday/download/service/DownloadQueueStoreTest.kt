package org.gnosco.share2archivetoday.download.service

import org.gnosco.share2archivetoday.ytdlp.Preset
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadQueueStoreTest {

    private lateinit var store: DownloadQueueStore

    @Before
    fun setUp() {
        store = DownloadQueueStore.get(RuntimeEnvironment.getApplication())
        store.clear()
    }

    private fun req(id: String) = DownloadRequest(
        downloadId = id,
        url = "https://example.test/$id",
        originalUrl = "https://example.test/$id",
        title = id,
        preset = Preset.HD,
        formatIds = listOf("0"),
    )

    @Test
    fun fifoOrderSurvivesReload() {
        store.add(req("a"), replace = false)
        store.add(req("b"), replace = false)
        val reloaded = DownloadQueueStore.get(RuntimeEnvironment.getApplication())
        assertEquals(listOf("a", "b"), reloaded.all().map { it.downloadId })
    }

    @Test
    fun duplicateWithoutReplaceIsIgnored() {
        assertTrue(store.add(req("a"), replace = false))
        assertFalse(store.add(req("a"), replace = false))
        assertEquals(1, store.all().size)
    }

    @Test
    fun replaceUpdatesExistingEntry() {
        store.add(req("a"), replace = false)
        store.add(req("a").copy(title = "new title", wifiOnly = true), replace = true)
        assertEquals("new title", store.all().single().title)
        assertTrue(store.all().single().wifiOnly)
    }

    @Test
    fun removeDropsOneItem() {
        store.add(req("a"), replace = false)
        store.add(req("b"), replace = false)
        assertTrue(store.remove("a"))
        assertEquals(listOf("b"), store.all().map { it.downloadId })
    }
}