package io.github.evative7.parley.tts

import io.github.evative7.parley.debug.AppLog
import io.github.evative7.parley.model.Lang
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import java.io.ByteArrayOutputStream

/** Connects a streaming network synthesizer to playback and the replay cache. */
class CloudTextToSpeaker(
    private val synthesizer: SpeechSynthesizer,
    private val player: PcmPlayer,
    private val cache: SpeechCache,
) : TextToSpeaker {
    override fun speak(key: SpeechKey, text: String, lang: Lang): Flow<PlaybackState> = channelFlow {
        // A channel, not a plain flow: the player reports the first audio from its own thread.
        send(PlaybackState.Preparing)
        val started = System.nanoTime()
        val cached = cache.get(key)
        val pcm = ByteArrayOutputStream()
        try {
            val audio = if (cached != null) {
                AppLog.d(TAG) { "#${key.cardId} [${lang.tag}] TTS cache hit (${cached.size} B)" }
                flowOf(cached)
            } else {
                val session = synthesizer.open(lang, key.voice)
                session.append(text)
                session.finish()
                session.audio.onEach(pcm::write)
            }
            var first = true
            val whole = player.play(audio) {
                if (first) {
                    first = false
                    val firstMs = (System.nanoTime() - started) / 1_000_000
                    AppLog.d(TAG) {
                        "#${key.cardId} [${lang.tag}] TTS ${text.length} chars; first audio ${firstMs} ms (cached=${cached != null})"
                    }
                    send(PlaybackState.Playing)
                }
            }
            // A clip cut short is not kept, or a replay would stop at the same place.
            if (cached == null && whole) cache.put(key, pcm.toByteArray())
            if (cached == null) {
                val totalMs = (System.nanoTime() - started) / 1_000_000
                AppLog.d(TAG) { "#${key.cardId} [${lang.tag}] TTS total ${totalMs} ms (${pcm.size()} B, completed=$whole)" }
            }
            send(PlaybackState.Done)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "#${key.cardId} [${lang.tag}] TTS failed" }
            send(PlaybackState.Failed(e.message))
        }
    }

    override suspend fun prepare(key: SpeechKey, text: String, lang: Lang) {
        if (cache.get(key) != null) return
        val started = System.nanoTime()
        try {
            val session = synthesizer.open(lang, key.voice)
            session.append(text)
            session.finish()
            val pcm = ByteArrayOutputStream()
            session.audio.collect(pcm::write)
            cache.put(key, pcm.toByteArray())
            val ms = (System.nanoTime() - started) / 1_000_000
            AppLog.d(TAG) { "#${key.cardId} [${lang.tag}] TTS ${text.length} chars generated ahead in ${ms} ms (${pcm.size()} B)" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A tap synthesizes again and reports the failure where it can be seen.
            AppLog.w(TAG, e) { "#${key.cardId} [${lang.tag}] TTS generation failed" }
        }
    }

    override fun stop() = player.stop()

    private companion object {
        const val TAG = "TTS"
    }
}
