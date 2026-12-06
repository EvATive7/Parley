package io.github.evative7.parley.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceChunkerTest {
    @Test fun `short audio stays on the direct path`() {
        val audio = PcmBuffer().apply { append(ShortArray(999) { 10 }) }
        assertEquals(listOf(SampleRange(0, 999)), SilenceChunker.split(audio, 1_000))
    }

    @Test fun `long audio cuts in the lowest energy search window`() {
        val samples = ShortArray(1_800) { 10_000 }
        for (index in 800 until 1_000) samples[index] = 0
        val audio = PcmBuffer().apply { append(samples) }

        val ranges = SilenceChunker.split(audio, 1_000)

        assertTrue(ranges.size > 1)
        assertTrue("first cut was ${ranges.first().end}", ranges.first().end in 800..1_000)
        assertEquals(1_800, ranges.last().end)
        assertEquals(ranges.zipWithNext().all { (left, right) -> left.end == right.start }, true)
    }

    @Test fun `paged ranges preserve all samples once`() {
        val audio = PcmBuffer().apply {
            append(shortArrayOf(1, 2, 3))
            append(shortArrayOf(4, 5))
        }
        assertEquals(listOf<Short>(2, 3, 4), audio.copyOfRange(1, 4).toList())
    }
}
