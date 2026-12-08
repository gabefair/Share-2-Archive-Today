package org.gnosco.share2archivetoday.download.service

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadSlotsTest {

    private val slots = DownloadSlots()

    @Test
    fun secondDownloadWaitsForTheFirstOnMobileData() = runBlocking {
        val positions = mutableListOf<Int>()
        assertTrue(slots.acquire("a", { 1 }, { false }) { })
        val b = async(start = CoroutineStart.UNDISPATCHED) { slots.acquire("b", { 1 }, { false }) { positions += it } }
        yield()
        assertFalse(b.isCompleted)
        assertEquals(listOf(1), positions)
        assertTrue(slots.isFull(1))

        slots.release()
        assertTrue(withTimeout(1_000) { b.await() })
        assertEquals(1, slots.runningCount)
        assertEquals(0, slots.queuedCount)
    }

    @Test
    fun queueIsFirstInFirstOut() = runBlocking {
        assertTrue(slots.acquire("a", { 1 }, { false }) { })
        val b = async(start = CoroutineStart.UNDISPATCHED) { slots.acquire("b", { 1 }, { false }) { } }
        val cPositions = mutableListOf<Int>()
        val c = async(start = CoroutineStart.UNDISPATCHED) { slots.acquire("c", { 1 }, { false }) { cPositions += it } }
        yield()
        assertEquals(listOf(2), cPositions)

        slots.release()
        assertTrue(withTimeout(1_000) { b.await() })
        yield()
        assertFalse(c.isCompleted)
        assertEquals(listOf(2, 1), cPositions)
        slots.release()
        assertTrue(withTimeout(1_000) { c.await() })
    }

    @Test
    fun joiningWifiOpensASecondSlot() = runBlocking {
        var limit = 1
        assertTrue(slots.acquire("a", { limit }, { false }) { })
        val b = async(start = CoroutineStart.UNDISPATCHED) { slots.acquire("b", { limit }, { false }) { } }
        yield()
        assertFalse(b.isCompleted)

        limit = 2
        slots.poke()
        assertTrue(withTimeout(1_000) { b.await() })
        assertEquals(2, slots.runningCount)
    }

    @Test
    fun cancellingAQueuedDownloadLeavesTheQueue() = runBlocking {
        val cancelled = AtomicBoolean(false)
        assertTrue(slots.acquire("a", { 1 }, { false }) { })
        val b = async(start = CoroutineStart.UNDISPATCHED) { slots.acquire("b", { 1 }, { cancelled.get() }) { } }
        yield()

        cancelled.set(true)
        slots.poke()
        assertFalse(withTimeout(1_000) { b.await() })
        assertEquals(0, slots.queuedCount)
        assertEquals(1, slots.runningCount)
    }
}
