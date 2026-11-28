package org.gnosco.share2archivetoday.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChunkStateTest {

    @Test
    fun chunksCoverTheFileExactlyWithAShortTail() {
        val mib = 1024L * 1024
        val state = ChunkState.create(total = 25 * mib + 3, chunkHint = 10 * mib)
        assertEquals(3, state.count)
        assertEquals(ByteRangeSpec(0, 10 * mib), state.range(0))
        assertEquals(ByteRangeSpec(20 * mib, 5 * mib + 3), state.range(2))
        assertEquals(25 * mib + 3, (0 until state.count).sumOf { state.range(it).length })
    }

    @Test
    fun chunkHintIsClampedToSaneBounds() {
        assertEquals(ChunkState.MIN_CHUNK, ChunkState.create(100L shl 20, 1).chunkSize)
        assertEquals(ChunkState.MAX_CHUNK, ChunkState.create(100L shl 20, 1L shl 40).chunkSize)
        assertEquals(ChunkState.DEFAULT_CHUNK, ChunkState.create(100L shl 20, null).chunkSize)
    }

    @Test
    fun completedChunksSurviveARoundTrip() {
        val state = ChunkState.create(total = 30L shl 20, chunkHint = 10L shl 20)
        state.markDone(0)
        state.markDone(2)
        val restored = ChunkState.parse(state.toJson())!!
        assertEquals(listOf(1), restored.pendingChunks())
        assertEquals(20L shl 20, restored.completedBytes())
    }

    @Test
    fun corruptStateIsIgnored() {
        assertNull(ChunkState.parse("{not json"))
    }
}
