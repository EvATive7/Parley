package io.github.evative7.parley.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OggOpusCaptureTest {
    @Test fun `frames encode before release and long recording keeps file through lease`() = runBlocking {
        val dir = Files.createTempDirectory("opus-long").toFile()
        val file = File(dir, "speech.ogg")
        val encoded = CompletableDeferred<Unit>()
        val frames = mutableListOf<ShortArray>()
        val capture = OggOpusCapture(file, fakeEncoder(frames, encoded), compressionThresholdSamples = 3)
        val lease = capture.acquire()

        capture.append(shortArrayOf(1, 2))
        withTimeout(2_000) { encoded.await() }
        assertEquals(1, frames.size)
        capture.append(shortArrayOf(3, 4))

        val result = lease.finish()
        assertSame(file, result!!.file)
        assertEquals(4, result.sampleCount)
        assertTrue(file.exists())
        lease.close()
        assertFalse(file.exists())
        dir.deleteRecursively()
        Unit
    }

    @Test fun `short recording is encoded speculatively then discarded at threshold`() = runBlocking {
        val dir = Files.createTempDirectory("opus-short").toFile()
        val file = File(dir, "speech.ogg")
        val frames = mutableListOf<ShortArray>()
        val capture = OggOpusCapture(file, fakeEncoder(frames), compressionThresholdSamples = 4)
        val lease = capture.acquire()
        capture.append(shortArrayOf(1, 2, 3, 4))

        assertNull(lease.finish())
        lease.close()
        awaitDeleted(file)
        dir.deleteRecursively()
        Unit
    }

    @Test fun `shared factory waits for slow close before next capture enters create`() = runBlocking {
        val dir = Files.createTempDirectory("opus-exclusive").toFile()
        val firstFile = File(dir, "first.ogg")
        val secondFile = File(dir, "second.ogg")
        val active = AtomicInteger()
        val creates = AtomicInteger()
        val overlap = AtomicBoolean()
        val firstEncoded = CompletableDeferred<Unit>()
        val firstCloseStarted = CompletableDeferred<Unit>()
        val allowFirstClose = CountDownLatch(1)
        val delegate = OpusEncoderFactory { file ->
            val number = creates.incrementAndGet()
            if (active.incrementAndGet() != 1) overlap.set(true)
            file.writeBytes("OggS".toByteArray())
            object : OpusFileEncoder {
                override fun encode(pcm: ShortArray) {
                    file.appendBytes(byteArrayOf(1))
                    if (number == 1) firstEncoded.complete(Unit)
                }

                override fun close() {
                    if (number == 1) {
                        firstCloseStarted.complete(Unit)
                        check(allowFirstClose.await(2, TimeUnit.SECONDS))
                    }
                    active.decrementAndGet()
                    file.appendBytes("end".toByteArray())
                }
            }
        }
        val exclusive = ExclusiveOpusEncoderFactory(delegate, Semaphore(1, true))
        val first = OggOpusCapture(firstFile, exclusive, compressionThresholdSamples = 10)
        val firstLease = first.acquire()
        first.append(shortArrayOf(1))
        withTimeout(2_000) { firstEncoded.await() }
        assertNull(firstLease.finish())
        firstLease.close()
        withTimeout(2_000) { firstCloseStarted.await() }

        val second = OggOpusCapture(secondFile, exclusive, compressionThresholdSamples = 0)
        val secondLease = second.acquire()
        second.append(shortArrayOf(2))
        val secondResult = async { secondLease.finish() }
        delay(100)
        assertEquals(1, creates.get())
        assertFalse(overlap.get())

        allowFirstClose.countDown()
        assertSame(secondFile, withTimeout(2_000) { secondResult.await() }!!.file)
        secondLease.close()
        awaitDeleted(firstFile)
        awaitDeleted(secondFile)
        assertEquals(2, creates.get())
        assertEquals(0, active.get())
        assertFalse(overlap.get())
        dir.deleteRecursively()
        Unit
    }

    @Test fun `exclusive factory releases gate after create failure and close is idempotent`() {
        val gate = Semaphore(1, true)
        val attempts = AtomicInteger()
        val closes = AtomicInteger()
        val exclusive = ExclusiveOpusEncoderFactory(OpusEncoderFactory {
            if (attempts.getAndIncrement() == 0) error("first create fails")
            object : OpusFileEncoder {
                override fun encode(pcm: ShortArray) = Unit
                override fun close() { closes.incrementAndGet() }
            }
        }, gate)
        assertTrue(runCatching { exclusive.create(File("first")) }.isFailure)
        val encoder = exclusive.create(File("second"))
        encoder.close()
        encoder.close()
        assertEquals(1, closes.get())
        assertEquals(1, gate.availablePermits())
    }

    @Test fun `encoder failure falls back and discard closes and deletes`() = runBlocking {
        val dir = Files.createTempDirectory("opus-failure").toFile()
        val failedFile = File(dir, "failed.ogg")
        val failed = OggOpusCapture(failedFile, OpusEncoderFactory { throw UnsatisfiedLinkError("test") }, 1)
        val failedLease = failed.acquire()
        failed.append(shortArrayOf(1, 2))
        assertNull(failedLease.finish())
        failedLease.close()
        awaitDeleted(failedFile)

        val discardedFile = File(dir, "discarded.ogg")
        val closes = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val discarded = OggOpusCapture(
            discardedFile,
            fakeEncoder(mutableListOf(), encoded = started, closes = closes),
            1,
        )
        val discardedLease = discarded.acquire()
        discarded.append(shortArrayOf(1, 2))
        withTimeout(2_000) { started.await() }
        discarded.discard()
        assertNull(discardedLease.finish())
        discardedLease.close()
        withTimeout(2_000) {
            while (closes.get() != 1) delay(10)
        }
        assertEquals(1, closes.get())
        awaitDeleted(discardedFile)
        dir.deleteRecursively()
        Unit
    }

    private suspend fun awaitDeleted(file: File) = withTimeout(2_000) {
        while (file.exists()) delay(10)
    }

    private fun fakeEncoder(
        frames: MutableList<ShortArray>,
        encoded: CompletableDeferred<Unit>? = null,
        closes: AtomicInteger = AtomicInteger(),
    ) = OpusEncoderFactory { file ->
        file.writeBytes("OggS".toByteArray())
        object : OpusFileEncoder {
            override fun encode(pcm: ShortArray) {
                synchronized(frames) { frames += pcm.copyOf() }
                file.appendBytes(byteArrayOf(1))
                encoded?.complete(Unit)
            }

            override fun close() {
                closes.incrementAndGet()
                file.appendBytes("done".toByteArray())
            }
        }
    }
}
