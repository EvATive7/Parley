package io.github.evative7.parley.asr

import io.github.evative7.parley.audio.OggOpusAudio
import io.github.evative7.parley.audio.OggOpusCapture
import io.github.evative7.parley.audio.PcmBuffer
import io.github.evative7.parley.audio.SampleRange
import io.github.evative7.parley.audio.SilenceChunker
import io.github.evative7.parley.audio.pcm16Wav
import io.github.evative7.parley.data.ServiceSettingsSource
import io.github.evative7.parley.debug.AppLog
import io.github.evative7.parley.network.ConnectionWarmer
import io.github.evative7.parley.network.ServiceException
import io.github.evative7.parley.network.ServiceFailure
import io.github.evative7.parley.network.httpFailure
import io.github.evative7.parley.network.networkFailure
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class VolcengineAucRecognizer @Inject constructor(
    client: OkHttpClient,
    private val settings: ServiceSettingsSource,
) : ServiceRecognizer {
    private val client = client.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val warmer = ConnectionWarmer(this.client, "Volcengine")

    /** The audio is uploaded after release; have the TLS connection ready by then. */
    override fun prepare(service: AsrService) {
        if (settings.current?.isReady == true && service in SUPPORTED_SERVICES) warmer.warm(VolcAucEndpoints.Default.submit)
    }

    override fun open(service: AsrService, lang: String?): RecognitionSession {
        val config = settings.current?.takeIf {
            it.isReady && service in SUPPORTED_SERVICES
        } ?: throw ServiceException(ServiceFailure.Configuration)
        val mode = when (service) {
            AsrService.DoubaoSeedAsr20NonStream -> VolcAucMode.Standard
            AsrService.DoubaoSeedAsr20NonStreamTurbo -> VolcAucMode.Turbo
            else -> error("Unsupported Volcengine AUC service")
        }
        return VolcengineAucSession(
            client, VolcAucEndpoints.Default, mode, config.volcengineAppId, config.volcengineAccessToken,
        )
    }

    private companion object {
        val SUPPORTED_SERVICES = setOf(
            AsrService.DoubaoSeedAsr20NonStream,
            AsrService.DoubaoSeedAsr20NonStreamTurbo,
        )
    }
}

internal enum class VolcAucMode(val resourceId: String) {
    Standard("volc.seedasr.auc"),
    Turbo("volc.bigasr.auc_turbo"),
}

internal data class VolcAucEndpoints(val submit: String, val query: String, val turbo: String) {
    companion object {
        val Default = VolcAucEndpoints(
            "https://openspeech.bytedance.com/api/v3/auc/bigmodel/submit",
            "https://openspeech.bytedance.com/api/v3/auc/bigmodel/query",
            "https://openspeech.bytedance.com/api/v3/auc/bigmodel/recognize/flash",
        )
    }
}

internal class VolcengineAucSession(
    private val client: OkHttpClient,
    private val endpoints: VolcAucEndpoints,
    private val mode: VolcAucMode,
    private val appId: String,
    private val accessToken: String,
    private val pollIntervalMs: Long = 1_000,
    /** Null in production: successful pending polls are heartbeats, so the outer stall watchdog owns liveness. */
    private val maxPolls: Int? = null,
    private val maxChunkSamples: Int = DEFAULT_MAX_CHUNK_SAMPLES,
    private val maxConcurrentChunks: Int = MAX_CONCURRENT_CHUNKS,
) : RecognitionSession, SharedAudioSession, CompressedAudioSession {
    private val lock = Any()
    private val localAudio = PcmBuffer()
    private var sharedAudio: PcmBuffer? = null
    private var compressedAudio: OggOpusCapture.Lease? = null
    private val calls = mutableSetOf<Call>()
    private var closed = false
    private val segmentChannel = Channel<TranscriptSegment>(Channel.UNLIMITED)
    private val progressEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val partials = MutableStateFlow("")
    override val segments = segmentChannel.receiveAsFlow()
    override val progress = progressEvents

    override fun attach(audio: PcmBuffer) = synchronized(lock) {
        check(!closed && localAudio.sampleCount == 0)
        sharedAudio = audio
    }

    override fun attachCompressedAudio(capture: OggOpusCapture) = synchronized(lock) {
        check(!closed && compressedAudio == null)
        compressedAudio = capture.acquire()
    }

    override fun feed(pcm: ShortArray) = synchronized(lock) {
        check(!closed) { "Session is no longer recording" }
        if (sharedAudio == null) localAudio.append(pcm)
    }

    override suspend fun finish(): Transcript {
        val compression = synchronized(lock) {
            check(!closed)
            closed = true
            compressedAudio
        }
        val audio = synchronized(lock) { sharedAudio ?: localAudio }
        return try {
            val ogg = compression?.finish()
            if (ogg != null && ogg.byteCount < MAX_UPLOAD_BYTES) {
                return Transcript(recognizeOgg(ogg), null)
            }
            if (ogg != null) {
                AppLog.w(TAG) { "format=ogg ${ogg.byteCount} B exceeds safe upload limit; falling back to WAV chunks" }
            }
            val ranges = SilenceChunker.split(audio, maxChunkSamples)
            val chunked = ranges.size > 1
            val parts = coroutineScope {
                val permits = Semaphore(maxConcurrentChunks)
                val pending = ranges.map { range -> async { permits.withPermit { recognize(audio, range) } } }
                buildList {
                    pending.forEachIndexed { index, result ->
                        val text = result.await()
                        add(text)
                        progressEvents.tryEmit(Unit)
                        if (chunked) segmentChannel.send(TranscriptSegment(index, text))
                    }
                }
            }
            Transcript(joinSpeechParts(parts), null)
        } finally {
            compression?.close()
            synchronized(lock) { compressedAudio = null }
            segmentChannel.close()
        }
    }

    private suspend fun recognizeOgg(audio: OggOpusAudio): String = recognizePayload(
        bytes = audio.file.readBytes(),
        format = "ogg",
        durationMs = audio.sampleCount / 16,
    )

    private suspend fun recognize(audio: PcmBuffer, range: SampleRange): String {
        val samples = audio.copyOfRange(range.start, range.end)
        return recognizePayload(pcm16Wav(samples), "wav", samples.size / 16)
    }

    private suspend fun recognizePayload(bytes: ByteArray, format: String, durationMs: Int): String {
        val startNs = System.nanoTime()
        val body = buildJsonObject {
            put("user", buildJsonObject { put("uid", UUID.randomUUID().toString()) })
            put("audio", buildJsonObject {
                put("data", bytes.toByteString().base64())
                put("format", format)
            })
            put("request", buildJsonObject {
                put("model_name", "bigmodel")
                put("enable_itn", true)
                put("enable_punc", true)
                put("enable_ddc", true)
            })
        }
        progressEvents.tryEmit(Unit)
        val response = when (mode) {
            VolcAucMode.Turbo -> post(endpoints.turbo, body, UUID.randomUUID().toString()).requireComplete()
            VolcAucMode.Standard -> recognizeStandard(body)
        }
        AppLog.d(TAG) {
            "${mode.name.lowercase()} format=$format audio=${bytes.size} B ($durationMs ms) " +
                "total=${(System.nanoTime() - startNs) / 1_000_000} ms"
        }
        val text = extractText(response.body).trim()
        if (text.isBlank()) throw ServiceException(ServiceFailure.Response)
        return text
    }

    private suspend fun recognizeStandard(body: JsonObject): VolcResponse {
        val requestId = UUID.randomUUID().toString()
        post(endpoints.submit, body, requestId).requireComplete()
        var polls = 0
        while (maxPolls == null || polls < maxPolls) {
            polls++
            val queried = post(endpoints.query, buildJsonObject {}, requestId)
            when (queried.statusCode) {
                "20000000" -> return queried
                "20000001", "20000002" -> {
                    progressEvents.tryEmit(Unit)
                    delay(pollIntervalMs)
                }
                else -> throw ServiceException(ServiceFailure.Response)
            }
        }
        throw ServiceException(ServiceFailure.Timeout)
    }

    private suspend fun post(url: String, body: JsonObject, requestId: String): VolcResponse {
        val requestBody = body.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(url)
            .header("X-Api-App-Key", appId)
            .header("X-Api-Access-Key", accessToken)
            .header("X-Api-Resource-Id", mode.resourceId)
            .header("X-Api-Request-Id", requestId)
            .header("X-Api-Sequence", "-1")
            .post(ProgressRequestBody(requestBody) { progressEvents.tryEmit(Unit) })
            .build()
        val response = execute(request)
        response.use {
            if (!it.isSuccessful) throw httpFailure(it.code)
            val raw = it.body?.string().orEmpty()
            val json = if (raw.isBlank()) buildJsonObject {} else try {
                Json.parseToJsonElement(raw).jsonObject
            } catch (_: Exception) {
                throw ServiceException(ServiceFailure.Response)
            }
            return VolcResponse(it.header("X-Api-Status-Code").orEmpty(), json)
        }
    }

    private fun VolcResponse.requireComplete(): VolcResponse {
        if (statusCode != "20000000") throw ServiceException(ServiceFailure.Response)
        return this
    }

    private fun extractText(root: JsonObject): String {
        val result = root["result"]?.jsonObject ?: return ""
        val utterances = result["utterances"]?.jsonArray
        if (utterances != null) {
            val parts = utterances.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
            if (parts.isNotEmpty()) return parts.joinToString("")
        }
        return result["text"]?.jsonPrimitive?.content.orEmpty()
    }

    private suspend fun execute(request: Request): Response = suspendCancellableCoroutine { continuation ->
        val next = client.newCall(request)
        synchronized(lock) { calls += next }
        continuation.invokeOnCancellation { next.cancel() }
        next.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                synchronized(lock) { calls -= call }
                if (call.isCanceled()) AppLog.d(TAG) { "request cancelled" }
                else AppLog.w(TAG, e) { "request failed" }
                if (continuation.isActive) continuation.resumeWithException(networkFailure(e))
            }
            override fun onResponse(call: Call, response: Response) {
                synchronized(lock) { calls -= call }
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }

    override fun cancel() {
        synchronized(lock) {
            closed = true
            localAudio.clear()
            compressedAudio?.close()
            compressedAudio = null
            calls.forEach(Call::cancel)
            calls.clear()
            segmentChannel.close()
        }
    }

    private data class VolcResponse(val statusCode: String, val body: JsonObject)

    private companion object {
        const val TAG = "Volc-AUC"
        const val MAX_CONCURRENT_CHUNKS = 3
        const val MAX_UPLOAD_BYTES = 15L * 1024 * 1024
        const val DEFAULT_MAX_CHUNK_SAMPLES = ((MAX_UPLOAD_BYTES - 44) / 2).toInt()
    }
}
