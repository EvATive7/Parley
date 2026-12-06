package io.github.evative7.parley.audio

import kotlin.math.sqrt

/**
 * One paged copy of a recording shared by every whole-file recognizer.
 *
 * Pages avoid repeatedly growing one contiguous array while recording. Consumers copy only the range they
 * are about to encode or upload; streaming recognizers continue to consume microphone frames directly.
 */
class PcmBuffer {
    private val lock = Any()
    private val pages = mutableListOf<ShortArray>()
    private var size = 0

    val sampleCount: Int get() = synchronized(lock) { size }

    fun append(samples: ShortArray) {
        if (samples.isEmpty()) return
        synchronized(lock) {
            pages += samples.copyOf()
            size += samples.size
        }
    }

    /** Returns an independent contiguous range for an encoder or request body. */
    fun copyOfRange(startSample: Int = 0, endSample: Int = sampleCount): ShortArray = synchronized(lock) {
        require(startSample in 0..endSample && endSample <= size)
        val result = ShortArray(endSample - startSample)
        var pageStart = 0
        var destination = 0
        for (page in pages) {
            val pageEnd = pageStart + page.size
            if (pageEnd > startSample && pageStart < endSample) {
                val from = maxOf(startSample, pageStart) - pageStart
                val to = minOf(endSample, pageEnd) - pageStart
                page.copyInto(result, destination, from, to)
                destination += to - from
            }
            pageStart = pageEnd
            if (pageStart >= endSample) break
        }
        result
    }

    /** Root-mean-square energy of `[startSample, endSample)`, used by silence-aware chunking. */
    fun rms(startSample: Int, endSample: Int): Double {
        require(startSample in 0..endSample && endSample <= sampleCount)
        if (startSample == endSample) return 0.0
        var sum = 0.0
        var count = 0
        forEachRange(startSample, endSample) { page, from, to ->
            for (index in from until to) {
                val value = page[index].toDouble()
                sum += value * value
                count++
            }
        }
        return sqrt(sum / count)
    }

    /** Visits the requested range without making a second full-recording copy. */
    fun forEachRange(startSample: Int = 0, endSample: Int = sampleCount, block: (ShortArray, Int, Int) -> Unit) {
        synchronized(lock) {
            require(startSample in 0..endSample && endSample <= size)
            var pageStart = 0
            for (page in pages) {
                val pageEnd = pageStart + page.size
                if (pageEnd > startSample && pageStart < endSample) {
                    block(
                        page,
                        maxOf(startSample, pageStart) - pageStart,
                        minOf(endSample, pageEnd) - pageStart,
                    )
                }
                pageStart = pageEnd
                if (pageStart >= endSample) break
            }
        }
    }

    fun clear() = synchronized(lock) {
        pages.clear()
        size = 0
    }
}

data class SampleRange(val start: Int, val end: Int) {
    val size: Int get() = end - start
}

/** Pure silence-valley chunking for providers with a maximum safe upload size. */
object SilenceChunker {
    private const val SEARCH_START_RATIO = 0.8
    private const val ENERGY_WINDOW_SAMPLES = AUDIO_SAMPLE_RATE / 50 // 20 ms

    /**
     * Keeps the fast path as one exact range. Longer audio is cut at the lowest-energy short window in the
     * final 20% of each provider-sized chunk. If there is no silence, that minimum is still the least harmful
     * available boundary.
     */
    fun split(audio: PcmBuffer, maxChunkSamples: Int): List<SampleRange> {
        require(maxChunkSamples > 0)
        val total = audio.sampleCount
        if (total <= maxChunkSamples) return listOf(SampleRange(0, total))

        val ranges = mutableListOf<SampleRange>()
        var start = 0
        while (total - start > maxChunkSamples) {
            val searchStart = start + (maxChunkSamples * SEARCH_START_RATIO).toInt()
            val searchEnd = minOf(start + maxChunkSamples, total)
            var bestStart = searchStart
            var bestEnergy = Double.POSITIVE_INFINITY
            var cursor = searchStart
            while (cursor < searchEnd) {
                val windowEnd = minOf(cursor + ENERGY_WINDOW_SAMPLES, searchEnd)
                val energy = audio.rms(cursor, windowEnd)
                if (energy < bestEnergy) {
                    bestEnergy = energy
                    bestStart = cursor
                }
                cursor += ENERGY_WINDOW_SAMPLES
            }
            val cut = (bestStart + ENERGY_WINDOW_SAMPLES / 2).coerceIn(start + 1, searchEnd)
            ranges += SampleRange(start, cut)
            start = cut
        }
        ranges += SampleRange(start, total)
        return ranges
    }
}
