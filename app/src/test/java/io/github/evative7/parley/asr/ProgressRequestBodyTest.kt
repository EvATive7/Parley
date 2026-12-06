package io.github.evative7.parley.asr

import io.github.evative7.parley.state.awaitWithStallWatchdog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ProgressRequestBodyTest {
    @Test fun `continuous slow upload heartbeats outlive one stall window`() = runBlocking {
        val chunk = ByteArray(64 * 1024)
        val delegate = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength() = chunk.size * 6L
            override fun writeTo(sink: BufferedSink) {
                repeat(6) {
                    sink.write(chunk)
                    sink.flush()
                    Thread.sleep(30)
                }
            }
        }
        val progress = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val heartbeats = AtomicInteger()
        val body = ProgressRequestBody(delegate) {
            heartbeats.incrementAndGet()
            progress.tryEmit(Unit)
        }
        val started = System.nanoTime()

        awaitWithStallWatchdog(progress, stallTimeoutMs = 120) {
            withContext(Dispatchers.IO) { body.writeTo(Buffer()) }
        }

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("upload completed in only $elapsedMs ms", elapsedMs >= 150)
        assertEquals(6, heartbeats.get())
    }
}
