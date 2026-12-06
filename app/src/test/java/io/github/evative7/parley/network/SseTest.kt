package io.github.evative7.parley.network

import io.github.evative7.parley.debug.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class SseTest {
    @Test fun `comments CRLF multiline data and incomplete EOF`() {
        val source = Buffer().writeUtf8(": heartbeat\r\nevent: message\r\ndata: first\r\ndata: second\r\n\r\ndata: final\n\ndata: incomplete")
        val events = mutableListOf<String>()
        readSse(source) { events.add(it); true }
        assertEquals(listOf("first\nsecond", "final"), events)
    }

    @Test fun `actively cancelled SSE logs debug without warning stack`() = runBlocking {
        val server = MockWebServer()
        val client = OkHttpClient()
        val logs = java.util.Collections.synchronizedList(mutableListOf<Pair<AppLog.Level, String>>())
        AppLog.observeForTest { level, _, message, _ -> logs += level to message }
        try {
            server.start()
            server.enqueue(
                MockResponse()
                    .setHeadersDelay(5, TimeUnit.SECONDS)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: never\n\n"),
            )
            val call = client.newCall(Request.Builder().url(server.url("/stream")).build())
            val collecting = launch(Dispatchers.IO) { call.sseEvents("SSE-Test").collect() }
            assertTrue(server.takeRequest(2, TimeUnit.SECONDS) != null)
            collecting.cancelAndJoin()
            repeat(100) {
                if (logs.any { it.second.startsWith("request cancelled") }) return@repeat
                delay(10)
            }

            assertTrue(logs.any { it.first == AppLog.Level.Debug && it.second.startsWith("request cancelled") })
            assertFalse(logs.any { it.first == AppLog.Level.Warn })
        } finally {
            AppLog.observeForTest(null)
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            runCatching { server.shutdown() }
        }
    }

    @Test fun `consumer can terminate without reading the remaining stream`() {
        val events = mutableListOf<String>()
        readSse(Buffer().writeUtf8("data: [DONE]\n\ndata: ignored\n\n")) {
            events += it
            false
        }
        assertEquals(listOf("[DONE]"), events)
    }
}
