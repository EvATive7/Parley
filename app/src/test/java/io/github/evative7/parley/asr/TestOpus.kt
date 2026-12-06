package io.github.evative7.parley.asr

import io.github.evative7.parley.audio.OggOpusCapture
import io.github.evative7.parley.audio.OpusEncoderFactory
import io.github.evative7.parley.audio.OpusFileEncoder
import java.io.File
import java.io.RandomAccessFile

internal fun fakeOpusCapture(
    file: File,
    thresholdSamples: Int,
    fail: Boolean = false,
    finalSize: Long? = null,
): OggOpusCapture = OggOpusCapture(
    output = file,
    encoderFactory = OpusEncoderFactory { output ->
        if (fail) error("fake encoder failure")
        output.writeBytes("OggS".toByteArray())
        object : OpusFileEncoder {
            override fun encode(pcm: ShortArray) {
                output.appendBytes(ByteArray((pcm.size / 2).coerceAtLeast(1)) { 1 })
            }

            override fun close() {
                output.appendBytes("opus-end".toByteArray())
                finalSize?.let { size -> RandomAccessFile(output, "rw").use { it.setLength(size) } }
            }
        }
    },
    compressionThresholdSamples = thresholdSamples,
)
