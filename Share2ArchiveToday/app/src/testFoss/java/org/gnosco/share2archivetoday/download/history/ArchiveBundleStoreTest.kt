package org.gnosco.share2archivetoday.download.history

import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ArchiveBundleStoreTest {

    private lateinit var context: Context
    private lateinit var store: ArchiveBundleStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = ArchiveBundleStore(context)
        store.clearAll()
    }

    @Test
    fun putAndList() {
        val id = "abc123"
        val source = File(context.cacheDir, "probe.txt").apply { writeText("hello") }
        store.putFile(id, source, "Clip.description")
        assertTrue(store.exists(id))
        val artifacts = store.listArtifacts(id)
        assertEquals(1, artifacts.size)
        assertEquals("description", artifacts[0].kind)
        assertEquals("hello", artifacts[0].file.readText())
    }

    @Test
    fun deleteRemovesBundle() {
        val id = "del"
        store.writeText(id, "Clip.manifest.json", "{}")
        assertTrue(store.exists(id))
        store.delete(id)
        assertFalse(store.exists(id))
    }
}
