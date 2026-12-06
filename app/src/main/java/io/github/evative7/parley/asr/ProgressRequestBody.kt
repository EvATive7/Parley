package io.github.evative7.parley.asr

import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer

/** Emits lightweight byte-count heartbeats while OkHttp is actively writing a potentially large upload. */
internal class ProgressRequestBody(
    private val delegate: RequestBody,
    private val heartbeatBytes: Long = DEFAULT_HEARTBEAT_BYTES,
    private val onProgress: (Long) -> Unit,
) : RequestBody() {
    init {
        require(heartbeatBytes > 0)
    }

    override fun contentType(): MediaType? = delegate.contentType()
    override fun contentLength(): Long = delegate.contentLength()
    override fun isDuplex(): Boolean = delegate.isDuplex()
    override fun isOneShot(): Boolean = delegate.isOneShot()

    override fun writeTo(sink: BufferedSink) {
        var written = 0L
        var bytesSinceHeartbeat = 0L
        var lastReported = 0L
        val progressSink = object : ForwardingSink(sink) {
            override fun write(source: okio.Buffer, byteCount: Long) {
                var remaining = byteCount
                while (remaining > 0) {
                    val count = minOf(remaining, heartbeatBytes - bytesSinceHeartbeat)
                    super.write(source, count)
                    written += count
                    bytesSinceHeartbeat += count
                    remaining -= count
                    if (bytesSinceHeartbeat == heartbeatBytes) {
                        report(written)
                        bytesSinceHeartbeat = 0
                    }
                }
            }

            private fun report(bytes: Long) {
                lastReported = bytes
                runCatching { onProgress(bytes) }
            }
        }.buffer()
        delegate.writeTo(progressSink)
        progressSink.flush()
        if (written > lastReported) runCatching { onProgress(written) }
    }

    private companion object {
        const val DEFAULT_HEARTBEAT_BYTES = 64L * 1024
    }
}
