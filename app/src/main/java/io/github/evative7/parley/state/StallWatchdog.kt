package io.github.evative7.parley.state

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Waits without a total deadline while [progress] keeps arriving inside each [stallTimeoutMs] window. */
internal suspend fun <T> awaitWithStallWatchdog(
    progress: Flow<Unit>,
    stallTimeoutMs: Long,
    block: suspend () -> T,
): T = coroutineScope {
    val events = Channel<StallEvent>(Channel.UNLIMITED)
    val work = launch {
        try {
            events.send(StallEvent.Success(block()))
        } catch (e: Throwable) {
            events.trySend(StallEvent.Failure(e))
        }
    }
    val heartbeat = launch { progress.collect { events.send(StallEvent.Progress) } }
    try {
        while (true) {
            when (val event = withTimeout(stallTimeoutMs) { events.receive() }) {
                StallEvent.Progress -> Unit
                is StallEvent.Success -> @Suppress("UNCHECKED_CAST")
                    return@coroutineScope event.value as T
                is StallEvent.Failure -> throw event.error
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("watchdog loop ended")
    } finally {
        work.cancel()
        heartbeat.cancel()
        events.close()
    }
}

private sealed interface StallEvent {
    data object Progress : StallEvent
    data class Success(val value: Any?) : StallEvent
    data class Failure(val error: Throwable) : StallEvent
}
