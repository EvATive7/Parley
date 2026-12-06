package io.github.evative7.parley.audio

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.element.android.opusencoder.OggOpusEncoder
import io.element.android.opusencoder.configuration.SampleRate
import io.github.evative7.parley.debug.AppLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/** Thin seam around the JNI encoder. JVM tests provide a fake and never load libopuscodec. */
interface OpusFileEncoder : AutoCloseable {
    fun encode(pcm: ShortArray)
}

fun interface OpusEncoderFactory {
    fun create(output: File): OpusFileEncoder
}

fun interface OpusCaptureFactory {
    fun create(): OggOpusCapture
}

/** Holds [gate] from encoder creation through close; unlike ReentrantLock, release may occur on another IO thread. */
internal class ExclusiveOpusEncoderFactory(
    private val delegate: OpusEncoderFactory,
    private val gate: Semaphore,
) : OpusEncoderFactory {
    override fun create(output: File): OpusFileEncoder {
        try {
            gate.acquire()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
        val encoder = try {
            delegate.create(output)
        } catch (t: Throwable) {
            gate.release()
            throw t
        }
        return object : OpusFileEncoder {
            private val closed = AtomicBoolean(false)

            override fun encode(pcm: ShortArray) {
                check(!closed.get())
                encoder.encode(pcm)
            }

            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    try {
                        encoder.close()
                    } finally {
                        gate.release()
                    }
                }
            }
        }
    }
}

class NativeOpusEncoderFactory @Inject constructor() : OpusEncoderFactory {
    override fun create(output: File): OpusFileEncoder = processExclusive.create(output)

    private companion object {
        val processExclusive = ExclusiveOpusEncoderFactory(
            delegate = RawNativeOpusEncoderFactory,
            gate = Semaphore(1, true),
        )
    }
}

private object RawNativeOpusEncoderFactory : OpusEncoderFactory {
    override fun create(output: File): OpusFileEncoder {
        val native = OggOpusEncoder.create()
        val initCode = native.init(output.absolutePath, SampleRate.Rate16kHz)
        if (initCode != OPE_OK) {
            error("OggOpus init failed ($initCode)")
        }
        val bitrateCode = try {
            native.setBitrate(BITRATE_BPS)
        } catch (t: Throwable) {
            runCatching { native.release() }
            throw t
        }
        if (bitrateCode != OPE_OK) {
            runCatching { native.release() }
            error("OggOpus bitrate failed ($bitrateCode)")
        }
        return object : OpusFileEncoder {
            override fun encode(pcm: ShortArray) {
                val code = native.encode(pcm, pcm.size)
                check(code == OPE_OK) { "OggOpus encode failed ($code)" }
            }

            override fun close() {
                native.release()
            }
        }
    }

    private const val OPE_OK = 0
    private const val BITRATE_BPS = 24_000
}

class AndroidOpusCaptureFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val encoderFactory: OpusEncoderFactory,
) : OpusCaptureFactory {
    override fun create(): OggOpusCapture = OggOpusCapture(
        output = File.createTempFile("parley-speech-", ".ogg", context.cacheDir),
        encoderFactory = encoderFactory,
    )
}

data class OggOpusAudio(val file: File, val sampleCount: Int) {
    val byteCount: Long get() = file.length()
}

/**
 * One recording-wide encoder. Frames queue during JNI cold start, then a single IO worker catches up and keeps
 * encoding while recording continues. Provider leases keep the finalized file alive through concurrent uploads.
 */
class OggOpusCapture(
    private val output: File,
    encoderFactory: OpusEncoderFactory,
    private val compressionThresholdSamples: Int = DEFAULT_COMPRESSION_THRESHOLD_SAMPLES,
) {
    private val lock = Any()
    private val input = Channel<ShortArray>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val completed = CompletableDeferred<OggOpusAudio?>()
    private var samples = 0
    private var leases = 0
    private var inputClosed = false
    private var finalized = false
    private var discarded = false

    init {
        scope.launch {
            var encoder: OpusFileEncoder? = null
            var failure: Throwable? = null
            try {
                encoder = if (synchronized(lock) { discarded }) null else try {
                    encoderFactory.create(output)
                } catch (t: Throwable) {
                    failure = t
                    AppLog.w(TAG, t) { "OggOpus unavailable; WAV fallback" }
                    null
                }
                for (frame in input) {
                    if (synchronized(lock) { discarded }) continue
                    val active = encoder ?: continue
                    try {
                        active.encode(frame)
                    } catch (t: Throwable) {
                        failure = t
                        AppLog.w(TAG, t) { "OggOpus encode failed; WAV fallback" }
                        runCatching { active.close() }
                        encoder = null
                    }
                }
            } finally {
                val finalizeStart = System.nanoTime()
                encoder?.let { active ->
                    try {
                        active.close()
                    } catch (t: Throwable) {
                        failure = t
                        AppLog.w(TAG, t) { "OggOpus finalize failed; WAV fallback" }
                    }
                }
                val finalizedMs = (System.nanoTime() - finalizeStart) / 1_000_000
                val result = synchronized(lock) {
                    finalized = true
                    val useOgg = !discarded && samples > compressionThresholdSamples &&
                        failure == null && output.isFile && output.length() > 0L
                    if (useOgg) OggOpusAudio(output, samples) else null
                }
                if (result != null) {
                    val pcmBytes = result.sampleCount * 2L
                    val ratio = if (pcmBytes == 0L) 0.0 else result.byteCount.toDouble() / pcmBytes
                    AppLog.i(TAG) {
                        "OggOpus finalized: pcm=$pcmBytes B, ogg=${result.byteCount} B, " +
                            "ratio=${"%.3f".format(java.util.Locale.US, ratio)}, finalize=$finalizedMs ms"
                    }
                } else {
                    AppLog.d(TAG) {
                        if (discarded) "OggOpus discarded"
                        else "OggOpus not used: samples=$samples, threshold=$compressionThresholdSamples"
                    }
                }
                completed.complete(result)
                deleteIfUnowned(force = result == null)
            }
        }
    }

    fun acquire(): Lease = synchronized(lock) {
        check(!discarded && !finalized) { "OggOpus capture is closed" }
        leases++
        Lease(this)
    }

    fun append(pcm: ShortArray) {
        synchronized(lock) {
            if (inputClosed || discarded) return
            samples += pcm.size
        }
        if (!input.trySend(pcm.copyOf()).isSuccess) {
            AppLog.w(TAG) { "OggOpus frame queue closed; WAV fallback remains available" }
        }
    }

    fun discard() {
        synchronized(lock) {
            discarded = true
            closeInputLocked()
        }
        deleteIfUnowned(force = true)
    }

    private suspend fun finish(): OggOpusAudio? {
        val useWavImmediately = synchronized(lock) {
            if (samples <= compressionThresholdSamples) discarded = true
            closeInputLocked()
            discarded
        }
        return if (useWavImmediately) null else completed.await()
    }

    private fun release() {
        synchronized(lock) {
            if (leases > 0) leases--
        }
        deleteIfUnowned(force = false)
    }

    private fun closeInputLocked() {
        if (!inputClosed) {
            inputClosed = true
            input.close()
        }
    }

    private fun deleteIfUnowned(force: Boolean) {
        val delete = synchronized(lock) { finalized && (force || discarded || leases == 0) }
        if (delete && output.exists() && !output.delete()) {
            AppLog.w(TAG) { "could not delete temporary OggOpus file" }
        }
    }

    class Lease internal constructor(private val owner: OggOpusCapture) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        suspend fun finish(): OggOpusAudio? {
            check(!closed.get())
            return owner.finish()
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) owner.release()
        }
    }

    companion object {
        const val DEFAULT_COMPRESSION_THRESHOLD_SAMPLES = 0
        private const val TAG = "OggOpus"
    }
}
