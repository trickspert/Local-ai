package app.nebula.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkPlanTest {
    private val c = ChunkPlan.CHUNK

    @Test fun countsChunks() {
        assertEquals(1, ChunkPlan.count(1))
        assertEquals(1, ChunkPlan.count(c))
        assertEquals(2, ChunkPlan.count(c + 1))
        // real file: gemma-4-E2B-it.litertlm (2,588,147,712 bytes, from the HF API)
        assertEquals(155, ChunkPlan.count(2_588_147_712L))
    }

    @Test fun rangesCoverTheFileExactlyOnce() {
        val total = 3 * c + 12345
        var next = 0L
        for (i in 0 until ChunkPlan.count(total)) {
            val r = ChunkPlan.range(i, total)
            assertEquals(next, r.first); next = r.last + 1
        }
        assertEquals(total, next)
        assertEquals(12345L, ChunkPlan.range(3, total).let { it.last - it.first + 1 })
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsChunkPastEnd() { ChunkPlan.range(2, c + 1) }

    @Test fun bytesDoneHandlesShortLastChunk() {
        val total = 2 * c + 10
        assertEquals(c + 10, ChunkPlan.bytesDone(setOf(0, 2), total))
        assertEquals(0L, ChunkPlan.bytesDone(emptySet(), total))
    }

    @Test fun parsesContentRange() {
        assertEquals(2_588_147_712L, ChunkPlan.totalFromContentRange("bytes 0-0/2588147712"))
        assertEquals(5L, ChunkPlan.totalFromContentRange("Bytes 0-4/5"))
        assertNull(ChunkPlan.totalFromContentRange("bytes 0-0/*"))
        assertNull(ChunkPlan.totalFromContentRange(null))
        assertNull(ChunkPlan.totalFromContentRange("garbage"))
    }

    @Test fun tokenOnlyGoesToHuggingFace() {
        assertTrue(ChunkPlan.mayCarryAuth("huggingface.co"))
        assertTrue(ChunkPlan.mayCarryAuth("HF.co"))
        assertFalse(ChunkPlan.mayCarryAuth("us.aws.cdn.hf.co"))
        assertFalse(ChunkPlan.mayCarryAuth("cdn-lfs.huggingface.co.evil.com"))
        assertFalse(ChunkPlan.mayCarryAuth(null))
    }

    @Test fun resumeSetRoundTrips() {
        val s = setOf(5, 1, 99, 0)
        assertEquals(s, ChunkPlan.decode(ChunkPlan.encode(s)))
        assertEquals(emptySet<Int>(), ChunkPlan.decode(""))
        assertEquals(setOf(1, 3), ChunkPlan.decode("1,x,3,"))
    }
}
