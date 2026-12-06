package io.github.evative7.parley.asr

import io.github.evative7.parley.data.ServiceSettings
import io.github.evative7.parley.data.ServiceSettingsSource
import io.github.evative7.parley.audio.OggOpusCapture
import io.github.evative7.parley.audio.PcmBuffer
import io.github.evative7.parley.debug.AppLog
import io.github.evative7.parley.mock.MockRecognizer
import io.github.evative7.parley.network.ServiceException
import io.github.evative7.parley.network.ServiceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext
import javax.inject.Singleton

/** Sends each press to every selected service at once; see [MultiSession] for how their answers combine. */
@Singleton
class RoutingRecognizer internal constructor(
    private val settings: ServiceSettingsSource,
    private val context: CoroutineContext,
    private val resolver: (AsrService) -> ServiceRecognizer,
) : SpeechRecognizer {
    @Inject constructor(
        settings: ServiceSettingsSource,
        dashScope: DashScopeRecognizer,
        openAiRealtime: OpenAiRealtimeRecognizer,
        openAiTranscription: OpenAiTranscriptionRecognizer,
        volcengineSauc: VolcengineSaucRecognizer,
        volcengineAuc: VolcengineAucRecognizer,
        mock: MockRecognizer,
    ) : this(settings, Dispatchers.IO, { service ->
        when (service) {
            AsrService.FunAsrRealtimeStream,
            AsrService.FunAsrRealtimeNonStream -> dashScope
            AsrService.GptRealtimeWhisper -> openAiRealtime
            AsrService.Gpt4oTranscribeNonStream,
            AsrService.Gpt4oMiniTranscribeNonStream -> openAiTranscription
            AsrService.DoubaoSeedAsr20Stream -> volcengineSauc
            AsrService.DoubaoSeedAsr20NonStream,
            AsrService.DoubaoSeedAsr20NonStreamTurbo -> volcengineAuc
            AsrService.MockStream,
            AsrService.MockNonStream -> mock
        }
    })

    // Guarded by `this`. Released once none of their services is selected any more.
    private var prepared: Set<ServiceRecognizer> = emptySet()

    private val selected: List<AsrService>?
        get() = settings.current?.takeIf { it.isReady }?.asrServices

    override val isStreaming: Boolean
        get() = (settings.current?.asrServices ?: listOf(AsrService.Default)).any { it.streaming }

    override fun prepare() {
        synchronized(this) {
            val services = selected
            if (services == null) {
                AppLog.d(TAG) { "prepare skipped: settings not ready" }
                adopt(emptyList())
                return
            }
            adopt(services)
            for (service in services) {
                AppLog.d(TAG) { "prepare ${service.id}" }
                resolver(service).prepare(service)
            }
        }
    }

    override fun release() = synchronized(this) { adopt(emptyList()) }

    override fun open(lang: String?): RecognitionSession {
        val services = selected ?: throw ServiceException(ServiceFailure.Configuration)
        synchronized(this) { adopt(services) }
        val sessions = mutableListOf<Pair<AsrService, RecognitionSession>>()
        var failure: Exception? = null
        for (service in services) {
            try {
                sessions += service to resolver(service).open(service, lang)
                AppLog.d(TAG) { "open ${service.id}" }
            } catch (e: Exception) {
                AppLog.w(TAG, e) { "open ${service.id} failed" }
                if (failure == null) failure = e
            }
        }
        if (sessions.isEmpty()) throw failure!!
        val graceMs = settings.current?.asrGraceMs ?: ServiceSettings.DEFAULT_ASR_GRACE_MS
        return sessions.singleOrNull()?.second ?: MultiSession(sessions, graceMs, LATE_MS, context)
    }

    /** Makes the recognizers of [services] the prepared ones, releasing the rest. Call holding `this`. */
    private fun adopt(services: List<AsrService>) {
        val next = services.map(resolver).toSet()
        (prepared - next).forEach { it.release() }
        prepared = next
    }

    private companion object {
        const val TAG = "ASR"

        /** How long after the grace period ([ServiceSettings.asrGraceMs]) the other answers may still correct the translation. */
        const val LATE_MS = 10_000L
    }
}

/**
 * Several services hearing the same speech. Audio goes to all of them; the first streaming one shows its words
 * while the user speaks. The first non-empty transcript wins; the others get [graceMs] more to arrive as
 * [Transcript.alternatives], which the translator weighs. Slower ones still arrive, for [lateMs] more, as
 * [Transcript.late]: shown and considered for a speculative correction. One service failing is not the press
 * failing: only all of them failing is.
 */
internal class MultiSession(
    private val sessions: List<Pair<AsrService, RecognitionSession>>,
    private val graceMs: Long,
    private val lateMs: Long,
    context: CoroutineContext,
) : RecognitionSession, SharedAudioSession, CompressedAudioSession {
    // Guarded by `this`. The first provider to finalize a chunk owns the incremental stream.
    private var segmentService: AsrService? = null
    private val completedSegmentServices = mutableSetOf<AsrService>()
    private val segmentsDone = CompletableDeferred<Unit>()
    // Guarded by `this`. Failed while recording, in the order they failed.
    private val failed = LinkedHashMap<AsrService, Exception>()

    // The services' finishes run here, so the slow ones can outlive [finish].
    private val scope = CoroutineScope(SupervisorJob() + context)
    private val results = Channel<Triple<AsrService, Result<Transcript>, Long>>(Channel.UNLIMITED)

    override val partials: Flow<String> =
        sessions.firstOrNull { it.first.streaming }?.second?.partials ?: emptyFlow()

    override val segments: Flow<TranscriptSegment> = channelFlow {
        launch {
            segmentsDone.await()
            close()
        }
        for ((service, session) in sessions) launch {
            try {
                session.segments.collect { segment ->
                    if (selectPrimary(service)) send(segment)
                }
            } finally {
                markSegmentsComplete(service)
            }
        }
    }

    override val progress: Flow<Unit> = merge(*sessions.map { it.second.progress }.toTypedArray())
    override val needsSharedAudio: Boolean = sessions.any { (_, session) ->
        (session as? SharedAudioSession)?.needsSharedAudio == true
    }

    override fun attach(audio: PcmBuffer) {
        sessions.forEach { (_, session) -> (session as? SharedAudioSession)?.attach(audio) }
    }

    override val needsCompressedAudio: Boolean = sessions.any { (_, session) ->
        (session as? CompressedAudioSession)?.needsCompressedAudio == true
    }

    override fun attachCompressedAudio(capture: OggOpusCapture) {
        sessions.forEach { (_, session) ->
            (session as? CompressedAudioSession)?.takeIf { it.needsCompressedAudio }?.attachCompressedAudio(capture)
        }
    }

    override fun feed(pcm: ShortArray) {
        for ((service, session) in sessions) {
            if (synchronized(this) { service in failed }) continue
            try {
                session.feed(pcm)
            } catch (e: Exception) {
                AppLog.w(TAG, e) { "${service.id} failed while recording" }
                session.cancel()
                synchronized(this) { failed[service] = e }
            }
        }
        synchronized(this) { if (failed.size == sessions.size) throw failed.values.first() }
    }

    override suspend fun finish(): Transcript {
        val finishStartedNs = System.nanoTime()
        val live = synchronized(this) { sessions.filter { it.first !in failed } }
        var error: Throwable? = synchronized(this) { failed.values.firstOrNull() }
        for ((service, session) in live) {
            scope.launch {
                val startedNs = System.nanoTime()
                val result = try {
                    Result.success(session.finish())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
                val ms = (System.nanoTime() - startedNs) / 1_000_000
                results.send(Triple(service, result, ms))
            }
        }
        // In order of arrival; the first non-empty segment or final answer owns the primary transcript.
        val heard = LinkedHashMap<AsrService, Transcript>()
        var primaryAnswered = false
        var answered = false
        var remaining = live.size
        suspend fun receive() {
            val (service, result, ms) = results.receive()
            remaining--
            result.onSuccess {
                answered = true
                AppLog.d(TAG) { "${service.id} final: ${it.text.length} chars in $ms ms | \"${it.text}\"" }
                if (it.text.isNotBlank()) {
                    heard[service] = it
                    val selected = selectPrimary(service)
                    primaryAnswered = primaryAnswered || selected
                }
            }.onFailure {
                AppLog.w(TAG, it) { "${service.id} failed in $ms ms" }
                if (error == null) error = it
            }
        }
        try {
            while (remaining > 0 && !primaryAnswered) receive()
            if (primaryAnswered && remaining > 0) {
                withTimeoutOrNull(graceMs) { while (remaining > 0) receive() }
            }
        } catch (e: CancellationException) {
            cancel()
            throw e
        }

        val winner = heard.entries.firstOrNull { it.key == synchronized(this) { segmentService } }
            ?: heard.entries.firstOrNull() ?: run {
            cancel()
            // Nobody heard anything: an empty answer is no speech; no answer at all is the first failure.
            if (answered) return Transcript("", null)
            throw error ?: ServiceException(ServiceFailure.Response)
        }
        val alternatives = heard.entries
            .filter { it.key != winner.key }
            .map { AsrAlternative(it.key, it.value.text.trim()) }
        AppLog.i(TAG) {
            "${winner.key.id} first (${(System.nanoTime() - finishStartedNs) / 1_000_000} ms); " +
                "${alternatives.size} other(s) in grace period, $remaining still out"
        }
        val late = if (remaining == 0) {
            cancel()
            emptyFlow()
        } else flow {
            try {
                withTimeoutOrNull(lateMs) {
                    while (remaining > 0) {
                        val (service, result, ms) = results.receive()
                        remaining--
                        val text = result.getOrNull()?.text?.trim()
                        AppLog.d(TAG) {
                            "${service.id} late in $ms ms: " +
                                (text?.let { "${it.length} chars | \"$it\"" } ?: "failed")
                        }
                        if (!text.isNullOrEmpty()) emit(AsrAlternative(service, text))
                    }
                }
            } finally {
                cancel()
            }
        }
        return winner.value.copy(service = winner.key, alternatives = alternatives, late = late)
    }

    private fun selectPrimary(service: AsrService): Boolean {
        val (selected, alreadyComplete) = synchronized(this) {
            if (segmentService == null) segmentService = service
            (segmentService == service) to (service in completedSegmentServices)
        }
        if (selected && alreadyComplete) segmentsDone.complete(Unit)
        return selected
    }

    private fun markSegmentsComplete(service: AsrService) {
        val selected = synchronized(this) {
            completedSegmentServices += service
            segmentService == service
        }
        if (selected) segmentsDone.complete(Unit)
    }

    override fun cancel() {
        scope.cancel()
        sessions.forEach { it.second.cancel() }
    }

    private companion object { const val TAG = "ASR" }
}
