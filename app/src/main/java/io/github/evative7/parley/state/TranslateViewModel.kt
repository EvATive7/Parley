package io.github.evative7.parley.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.evative7.parley.asr.CompressedAudioSession
import io.github.evative7.parley.asr.RecognitionSession
import io.github.evative7.parley.asr.SharedAudioSession
import io.github.evative7.parley.asr.SpeechRecognizer
import io.github.evative7.parley.asr.Transcript
import io.github.evative7.parley.asr.TranscriptDivergence
import io.github.evative7.parley.asr.TranscriptSegment
import io.github.evative7.parley.asr.appendSpeechPart
import io.github.evative7.parley.audio.AudioSource
import io.github.evative7.parley.audio.OggOpusCapture
import io.github.evative7.parley.audio.OpusCaptureFactory
import io.github.evative7.parley.audio.PcmBuffer
import io.github.evative7.parley.audio.VolumeMeter
import io.github.evative7.parley.data.ServiceSettings
import io.github.evative7.parley.data.ServiceSettingsSource
import io.github.evative7.parley.debug.AppLog
import io.github.evative7.parley.model.Lang
import io.github.evative7.parley.model.LanguageDetector
import io.github.evative7.parley.network.ServiceException
import io.github.evative7.parley.network.ServiceFailure
import io.github.evative7.parley.translate.Translator
import io.github.evative7.parley.tts.PlaybackState
import io.github.evative7.parley.tts.SpeechCache
import io.github.evative7.parley.tts.SpeechKey
import io.github.evative7.parley.tts.TextToSpeaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

@OptIn(FlowPreview::class)
@HiltViewModel
class TranslateViewModel @Inject constructor(
    private val recorder: AudioSource,
    private val recognizer: SpeechRecognizer,
    private val translator: Translator,
    private val detector: LanguageDetector,
    private val clock: MonotonicClock,
    private val langStore: LangPairStore,
    private val conversationStore: ConversationStore,
    private val speaker: TextToSpeaker,
    private val speechCache: SpeechCache,
    private val settings: ServiceSettingsSource,
    private val opusCaptureFactory: OpusCaptureFactory,
) : ViewModel() {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Set once the user picks a language, so a slow load can't overwrite the pick. */
    private var langsPicked = false

    // High-frequency values live outside UiState so only the button recomposes.
    private val _volume = MutableStateFlow(0f)
    val volume: StateFlow<Float> = _volume.asStateFlow()
    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    private val meter = VolumeMeter()
    private var session: RecognitionSession? = null
    private var activeOpusCapture: OggOpusCapture? = null
    private var recordJob: Job? = null
    private var pipelineJob: Job? = null
    private var hintJob: Job? = null
    private var speechJob: Job? = null
    private var activeSpeech: Pair<Long, Lang>? = null
    /** Speech being synthesized ahead of a tap; a tap on it waits rather than synthesizing twice. */
    private val generating = mutableMapOf<SpeechKey, Job>()
    private var foreground = false
    private var faceToFace = false
    private var activeId = -1L
    private var nextId = 0L
    private var pressedAt = 0L
    // Debug-mode timings for the current press.
    private var releasedAt = 0L
    private var frameCount = 0
    private val conversationSaveMutex = Mutex()

    init {
        // The bundled language model loads on first use; do that now rather than after the first sentence.
        viewModelScope.launch { runCatching { detector.detect("warm up") } }
        viewModelScope.launch {
            val saved = langStore.load() ?: return@launch
            if (!langsPicked) _state.update { it.copy(langs = saved) }
        }
        viewModelScope.launch {
            val restored = conversationStore.load().orEmpty().map { it.copy(id = nextId++) }
            if (restored.isNotEmpty()) {
                // Cards made while disk/keystore I/O was in progress are newer, so they stay first.
                _state.update { it.copy(cards = it.cards + restored) }
            }
            state.map { value -> value.cards.filter { it.isPersistable() } }
                .distinctUntilChanged()
                .drop(1)
                .debounce(500)
                .collect { cards -> conversationSaveMutex.withLock { conversationStore.save(cards) } }
        }
    }

    fun onPress() {
        stopSpeech()
        dispatch(PttEvent.Press)
    }
    fun onDrag(armed: Boolean) = dispatch(PttEvent.Drag(armed))
    fun onRelease() = dispatch(PttEvent.Release(clock.nowMs() - pressedAt))
    fun onAbort() = dispatch(PttEvent.Abort)

    /** The screen is visible: connect ahead of the next press so the handshake is not after it. */
    fun onForeground() {
        foreground = true
        AppLog.d(TAG) { "foreground: prepare ASR and translation connections" }
        recognizer.prepare()
        translator.prepare()
    }

    /** Going to the background (or an incoming call) ends the recording without sending it. */
    fun onBackground() {
        foreground = false
        stopSpeech()
        AppLog.d(TAG) { "background: abort and release ASR" }
        onAbort()
        recognizer.release()
    }

    fun setFaceToFace(enabled: Boolean) {
        faceToFace = enabled
    }

    fun onRetry(id: Long) {
        if (_state.value.phase in BUSY_PHASES) return
        val card = _state.value.cards.firstOrNull {
            it.id == id && it.stage == CardStage.Error && it.canRetry
        } ?: return
        activeId = card.id
        AppLog.i(TAG) { "#${card.id} retry translation" }
        dispatch(PttEvent.Retry)
    }

    fun setLang(slot: Int, lang: Lang) = pickLangs { it.with(slot, lang) }
    fun swapLangs() = pickLangs { it.swapped() }

    private fun pickLangs(f: (LangPair) -> LangPair) {
        langsPicked = true
        val langs = f(_state.value.langs)
        _state.update { it.copy(langs = langs) }
        viewModelScope.launch { langStore.save(langs) }
    }

    /** A user tap starts or interrupts one settled translation. */
    fun toggleSpeech(id: Long, lang: Lang) {
        val card = _state.value.cards.firstOrNull { it.id == id && it.stage == CardStage.Done } ?: return
        val translation = card.translations.firstOrNull { it.to == lang && it.text.isNotBlank() } ?: return
        if (activeSpeech == (id to lang) && speechJob?.isActive == true) {
            stopSpeech(id)
            return
        }
        val saved = settings.current ?: return
        val choice = saved.speechChoice(id, lang, translation.text)
        if (choice == null) {
            updateCard(id) {
                copy(translations = translations.map {
                    if (it.to == lang && it.text == translation.text) {
                        it.copy(playback = PlaybackState.Failed(noVoice = true))
                    } else it
                })
            }
            return
        }
        playSpeech(choice.key, translation)
    }

    private fun playSpeech(key: SpeechKey, translation: CardTranslation) {
        stopSpeech()
        activeSpeech = key.cardId to key.lang
        speechJob = viewModelScope.launch {
            generating[key]?.let { pending ->
                setPlayback(key, PlaybackState.Preparing)
                pending.join()
            }
            speaker.speak(key, translation.text, translation.to).collect { playback ->
                setPlayback(key, playback)
                if (playback == PlaybackState.Done || playback is PlaybackState.Failed) {
                    activeSpeech = null
                }
            }
        }
    }

    private fun setPlayback(key: SpeechKey, playback: PlaybackState) = updateCard(key.cardId) {
        copy(translations = translations.map {
            if (it.to == key.lang && it.text == key.text) it.copy(playback = playback) else it
        })
    }

    private fun stopSpeech(cardId: Long? = null) {
        val active = activeSpeech ?: return
        if (cardId != null && active.first != cardId) return
        speechJob?.cancel()
        speechJob = null
        speaker.stop()
        activeSpeech = null
        updateCard(active.first) {
            copy(translations = translations.map {
                if (it.to == active.second) it.copy(playback = null) else it
            })
        }
    }

    /** With auto-generation on, plays a settled card's translation when the layout's switch allows, else readies it. */
    private fun autoGenerate(card: CardState) {
        val saved = settings.current ?: return
        if (!saved.ttsAutoGenerate || card.stage != CardStage.Done) return
        autoPlayTranslation(card, saved, foreground, faceToFace)?.let { translation ->
            saved.speechChoice(card.id, translation.to, translation.text)?.let { playSpeech(it.key, translation) }
            return
        }
        for (translation in card.translations) {
            if (translation.text.isBlank()) continue
            val key = saved.speechChoice(card.id, translation.to, translation.text)?.key ?: continue
            if (key in generating) continue
            val job = viewModelScope.launch { speaker.prepare(key, translation.text, translation.to) }
            generating[key] = job
            job.invokeOnCompletion { if (generating[key] === job) generating.remove(key) }
        }
    }

    private fun cancelGenerating(cardId: Long? = null) {
        generating.filterKeys { cardId == null || it.cardId == cardId }.forEach { (key, job) ->
            job.cancel()
            generating.remove(key)
        }
    }

    /**
     * Replaces a settled card's recognized text with [text] and translates it again, as a retry would.
     * The language is detected anew: the edit may have changed it. The edit is what was said, so the other
     * services' transcripts no longer matter.
     */
    fun editSource(id: Long, text: String) {
        val edited = text.trim()
        if (edited.isEmpty() || _state.value.phase in BUSY_PHASES) return
        val card = _state.value.cards.firstOrNull { it.id == id } ?: return
        if (card.stage != CardStage.Done && card.stage != CardStage.Error) return
        stopSpeech(id)
        cancelGenerating(id)
        speechCache.removeCard(id)
        AppLog.i(TAG) { "#$id source edited (${edited.length} chars)" }
        viewModelScope.launch {
            val sourceLang = detect(edited) ?: card.sourceLang
            // A new recording may have started while detecting; it owns the pipeline now.
            if (_state.value.phase in BUSY_PHASES) return@launch
            if (_state.value.cards.none { it.id == id }) return@launch
            retranslate(id, edited, sourceLang)
        }
    }

    /** Adds a card for typed [text] and translates it, as if it had been heard. */
    fun submitText(text: String) {
        val typed = text.trim()
        if (typed.isEmpty() || _state.value.phase in BUSY_PHASES) return
        val id = nextId++
        AppLog.i(TAG) { "#$id typed (${typed.length} chars)" }
        _state.update { s ->
            s.copy(hint = null, cards = listOf(CardState(id, s.langs, CardStage.Recognizing, source = typed)) + s.cards)
        }
        viewModelScope.launch {
            val sourceLang = detect(typed)
            if (_state.value.cards.none { it.id == id }) return@launch
            if (_state.value.phase in BUSY_PHASES) {
                // A recording started while detecting and owns the pipeline; the text waits for a retry.
                updateCard(id) {
                    copy(
                        sourceLang = sourceLang,
                        translations = langs.targetsFor(sourceLang).map(::CardTranslation),
                        stage = CardStage.Error,
                        error = ErrorKind.Unknown,
                        canRetry = true,
                    )
                }
                return@launch
            }
            retranslate(id, typed, sourceLang)
        }
    }

    /** Sets card [id]'s text and language and translates it as a retry would. Call when not busy. */
    private fun retranslate(id: Long, text: String, sourceLang: Lang?) {
        updateCard(id) {
            copy(
                source = text,
                sourceLang = sourceLang,
                sourceService = null,
                alternatives = emptyList(),
                translations = langs.targetsFor(sourceLang).map(::CardTranslation),
                stage = CardStage.Error,
                canRetry = true,
            )
        }
        activeId = id
        dispatch(PttEvent.Retry)
    }

    /** The language of [text], or null when it can't be told quickly. */
    private suspend fun detect(text: String): Lang? = withTimeoutOrNull(1_500) {
        try {
            detector.detect(text)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // Short or ambiguous text may not have a reliable language ID.
        }
    }

    fun delete(id: Long) {
        if (id == activeId && _state.value.phase in BUSY_PHASES) return
        stopSpeech(id)
        cancelGenerating(id)
        speechCache.removeCard(id)
        if (id == activeId) activeId = -1
        _state.update { s -> s.copy(cards = s.cards.filterNot { it.id == id }) }
    }

    fun clearConversation() {
        if (_state.value.phase in BUSY_PHASES) return
        stopSpeech()
        cancelGenerating()
        speechCache.clear()
        activeId = -1
        _state.update { it.copy(cards = emptyList()) }
        viewModelScope.launch {
            conversationSaveMutex.withLock { conversationStore.save(emptyList()) }
        }
    }

    fun showHint(hint: Hint) {
        hintJob?.cancel()
        _state.update { it.copy(hint = hint) }
        hintJob = viewModelScope.launch {
            delay(2_000)
            _state.update { it.copy(hint = null) }
        }
    }

    private fun dispatch(event: PttEvent) {
        val from = _state.value.phase
        val transition = PttStateMachine.reduce(from, event)
        _state.update { it.copy(phase = transition.phase) }
        if (transition.phase != from || transition.effects.isNotEmpty()) {
            AppLog.d("State") { "$from → ${transition.phase} on $event" }
        }
        transition.effects.forEach(::perform)
    }

    private fun perform(effect: PttEffect) {
        when (effect) {
            PttEffect.StartRecording -> startRecording()
            PttEffect.Submit -> submit()
            PttEffect.Resubmit -> _state.value.cards.firstOrNull { it.id == activeId }
                ?.takeIf { it.canRetry }
                ?.let { card ->
                    releasedAt = clock.nowMs()
                    updateCard(card.id) {
                        copy(stage = CardStage.Translating, translations = translations.map { it.copy(text = "") }, error = null)
                    }
                    pipelineJob = viewModelScope.launch { translate(card.id, card.source, card.sourceLang) }
                }
            is PttEffect.Discard -> discard()
            PttEffect.InterruptTranslation -> {
                AppLog.i(TAG) { "#$activeId translation interrupted by a new press" }
                pipelineJob?.cancel()
                updateCard(activeId) { copy(stage = CardStage.Done, canRetry = false) }
            }
        }
    }

    private fun startRecording() {
        pressedAt = clock.nowMs()
        frameCount = 0
        meter.reset()
        _elapsedMs.value = 0
        val id = nextId++
        activeId = id
        _state.update { s ->
            s.copy(hint = null, cards = listOf(CardState(id, s.langs, CardStage.Listening)) + s.cards)
        }
        AppLog.i(TAG) { "#$id press: open ASR session (streaming=${recognizer.isStreaming})" }
        val currentSession = try {
            recognizer.open(lang = null)
        } catch (e: Exception) {
            fail(id, e.errorKind(), e)
            return
        }
        AppLog.d(TAG) { "#$id ASR session opened +${sincePress()} ms" }
        session = currentSession
        val sharedAudio = (currentSession as? SharedAudioSession)
            ?.takeIf { it.needsSharedAudio }
            ?.let { consumer -> PcmBuffer().also(consumer::attach) }
        val opusCapture = (currentSession as? CompressedAudioSession)
            ?.takeIf { it.needsCompressedAudio }
            ?.let { consumer ->
                runCatching {
                    opusCaptureFactory.create().let { capture ->
                        try {
                            consumer.attachCompressedAudio(capture)
                            capture
                        } catch (e: Throwable) {
                            capture.discard()
                            throw e
                        }
                    }
                }
                    .onFailure { AppLog.w(TAG, it) { "#$id OggOpus startup failed; WAV fallback" } }
                    .getOrNull()
            }
        activeOpusCapture = opusCapture
        recordJob = viewModelScope.launch {
            launch {
                var first = true
                currentSession.partials.collect { text ->
                    if (first && text.isNotEmpty()) {
                        first = false
                        AppLog.d(TAG) { "#$id first partial +${sincePress()} ms (${text.length} chars)" }
                    }
                    updateCard(id) { copy(source = text) }
                }
            }
            launch {
                while (true) {
                    _elapsedMs.value = clock.nowMs() - pressedAt
                    delay(50)
                }
            }
            try {
                recorder.frames().catch { throw MicrophoneFailure(it) }.collect { pcm ->
                    if (frameCount++ == 0) AppLog.d(TAG) { "#$id first mic frame +${sincePress()} ms" }
                    _volume.value = meter.process(pcm)
                    sharedAudio?.append(pcm)
                    opusCapture?.append(pcm)
                    currentSession.feed(pcm)
                }
                // A microphone stream ending before release is also a recording failure.
                fail(id, ErrorKind.Microphone, IllegalStateException("microphone stream ended"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(id, e.errorKind(), e)
            }
        }
    }

    private fun stopRecording(): Job? {
        val job = recordJob
        recordJob = null
        job?.cancel()
        _volume.value = 0f
        return job
    }

    private fun submit() {
        val currentSession = session ?: return
        val id = activeId
        val stopped = stopRecording()
        val opusCapture = activeOpusCapture
        activeOpusCapture = null
        releasedAt = clock.nowMs()
        AppLog.i(TAG) {
            "#$id release: recorded ${releasedAt - pressedAt} ms, $frameCount frames; waiting for final transcript"
        }
        updateCard(id) { copy(stage = CardStage.Recognizing) }
        pipelineJob = viewModelScope.launch {
            var finished = false
            var finishStart = releasedAt
            var segmentCount = 0
            var segmentLang: Lang? = null
            var segmentTask: Deferred<Exception?>? = null
            val transcript = try {
                // Wait for the last feed and AudioRecord release before committing the session.
                stopped?.join()
                val stopMs = sinceRelease()
                finishStart = clock.nowMs()
                AppLog.d(TAG) { "#$id mic stopped +$stopMs ms after release" }
                segmentTask = async {
                    try {
                        currentSession.segments.collect { segment ->
                            if (segment.text.isNotBlank()) {
                                segmentLang = consumeSegment(id, segment, segmentLang)
                                segmentCount++
                            }
                        }
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e
                    }
                }
                awaitWithStallWatchdog(
                    merge(currentSession.progress, currentSession.partials.drop(1).map { Unit }),
                    STALL_TIMEOUT_MS,
                ) { currentSession.finish() }.also { finished = true }
            } catch (e: CancellationException) {
                segmentTask?.cancel()
                if (e is TimeoutCancellationException) { fail(id, ErrorKind.Timeout, e); return@launch }
                throw e
            } catch (e: Exception) {
                segmentTask?.cancel()
                fail(id, e.errorKind(), e)
                return@launch
            } finally {
                // A finished multi-session may still be hearing from slower services; collecting late ends it.
                if (!finished) {
                    currentSession.cancel()
                    opusCapture?.discard()
                }
                if (session === currentSession) session = null
                recognizer.prepare()
            }
            val segmentError = if (segmentCount == 0) {
                segmentTask.cancel()
                null
            } else {
                segmentTask.await()
            }
            segmentError?.let {
                fail(id, it.errorKind(), it)
                return@launch
            }
            val primary = transcript.text.trim()
            val finishMs = clock.nowMs() - finishStart
            AppLog.i(TAG) {
                "#$id final transcript +${sinceRelease()} ms after release " +
                    "(finish=$finishMs ms, ${primary.length} chars): \"$primary\""
            }
            if (primary.isBlank()) {
                fail(id, ErrorKind.NoSpeech)
                return@launch
            }
            if (segmentCount > 0) {
                updateCard(id) {
                    copy(
                        source = primary,
                        sourceLang = transcript.lang ?: sourceLang ?: segmentLang,
                        sourceService = transcript.service,
                        alternatives = transcript.alternatives,
                    )
                }
                collectLate(id, primary, transcript, currentSession)
                completeTranslation(id)
                return@launch
            }

            val detectStart = clock.nowMs()
            val sourceLang = transcript.lang ?: detect(primary)
            AppLog.d(TAG) {
                if (transcript.lang != null) "#$id language ${transcript.lang.tag} from ASR"
                else "#$id language detected: ${sourceLang?.tag ?: "unknown"} in ${clock.nowMs() - detectStart} ms"
            }
            updateCard(id) {
                copy(
                    source = primary,
                    sourceLang = sourceLang,
                    sourceService = transcript.service,
                    alternatives = transcript.alternatives,
                    translations = langs.targetsFor(sourceLang).map(::CardTranslation),
                    stage = CardStage.Translating,
                    canRetry = true,
                )
            }
            dispatch(PttEvent.Recognized)
            collectLate(id, primary, transcript, currentSession)
            translate(id, primary, sourceLang)
        }
    }

    /** Translates one finalized provider chunk immediately, while later chunks are still being recognized. */
    private suspend fun consumeSegment(id: Long, segment: TranscriptSegment, knownLang: Lang?): Lang? {
        AppLog.d(TAG) { "#$id segment#${segment.index} (${segment.text.length} chars): \"${segment.text}\"" }
        val card = _state.value.cards.firstOrNull { it.id == id } ?: return knownLang
        val sourceLang = knownLang ?: segment.lang ?: detect(segment.text)
        val first = card.translations.isEmpty()
        updateCard(id) {
            copy(
                source = appendSpeechPart(source, segment.text),
                sourceLang = sourceLang,
                translations = translations.ifEmpty { langs.targetsFor(sourceLang).map(::CardTranslation) },
                stage = CardStage.Translating,
                canRetry = true,
            )
        }
        if (first) dispatch(PttEvent.Recognized)
        streamTranslations(id, segment.text, sourceLang, references = emptyList(), append = true)
        return sourceLang
    }

    /**
     * Adds a slower service's transcript to the card and starts a correction only for a substantive difference.
     * Formatting-equivalent alternatives remain visible in the details but consume no translation request.
     */
    private fun collectLate(id: Long, primary: String, transcript: Transcript, session: RecognitionSession) {
        viewModelScope.launch {
            try {
                transcript.late.collect { alternative ->
                    var accepted = false
                    updateCard(id) {
                        if (source == primary && alternative !in alternatives) {
                            accepted = true
                            copy(alternatives = alternatives + alternative)
                        } else this
                    }
                    val correct = settings.current?.asrLateCorrection ?: true
                    if (accepted && correct && TranscriptDivergence.isSubstantive(primary, alternative.text)) {
                        correctTranslation(id, primary)
                    }
                }
            } finally {
                session.cancel()
            }
        }
    }

    private suspend fun correctTranslation(id: Long, source: String) {
        val card = _state.value.cards.firstOrNull { it.id == id && it.source == source } ?: return
        val references = card.alternatives.map { it.text }.filterNot { TranscriptDivergence.equivalent(it, source) }.distinct()
        if (references.isEmpty()) return

        val referenceSummary = references.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
        val hasVisibleText = card.translations.any { it.text.isNotBlank() }
        if (!hasVisibleText && card.stage == CardStage.Translating && id == activeId) {
            AppLog.i(TAG) {
                "#$id substantive ASR alternative before TTFT; restarting translation references=$referenceSummary"
            }
            pipelineJob?.cancel()
            updateCard(id) { copy(translations = translations.map { it.copy(text = "", playback = null) }) }
            pipelineJob = viewModelScope.launch { translate(id, source, card.sourceLang, references) }
            return
        }

        AppLog.i(TAG) {
            "#$id substantive late ASR alternative; translating correction in background " +
                "primary=\"$source\" references=$referenceSummary"
        }
        val corrected = try {
            collectTranslations(card, source, references)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, e) { "#$id correction failed; keeping visible translation" }
            return
        }
        val current = _state.value.cards.firstOrNull { it.id == id && it.source == source } ?: return
        corrected.forEach { (to, raw) ->
            val text = raw.trim()
            val changed = current.translations.firstOrNull { it.to == to }?.text?.trim() != text
            AppLog.i(TAG) { "#$id correction [${to.tag}] (changed=$changed): \"$text\"" }
        }
        if (current.translations.all { corrected[it.to]?.trim() == it.text.trim() }) return

        val replacesActiveStream = current.stage == CardStage.Translating && id == activeId
        if (replacesActiveStream) pipelineJob?.cancel()
        stopSpeech(id)
        cancelGenerating(id)
        speechCache.removeCard(id)
        updateCard(id) {
            copy(
                translations = translations.map { translation ->
                    corrected[translation.to]?.trim()?.let { text ->
                        translation.copy(text = text, revision = translation.revision + 1, playback = null)
                    } ?: translation
                },
                stage = CardStage.Done,
                canRetry = false,
            )
        }
        if (replacesActiveStream) dispatch(PttEvent.Translated)
        _state.value.cards.firstOrNull { it.id == id }?.let(::autoGenerate)
    }

    /** Translates into each of the card's targets at once; the first failure stops them all. */
    private suspend fun translate(id: Long, text: String, from: Lang?, referenceOverride: List<String>? = null) {
        val card = _state.value.cards.firstOrNull { it.id == id } ?: return
        val references = referenceOverride ?: card.alternatives.map { it.text }
            .filterNot { TranscriptDivergence.equivalent(it, text) }.distinct()
        val start = clock.nowMs()
        AppLog.i(TAG) {
            val referenceSummary = references.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
            "#$id translate ${from?.tag ?: "auto"} (${text.length} chars, " +
                "${references.size} reference(s)): $referenceSummary"
        }
        val stats = try {
            streamTranslations(id, text, from, references, append = false)
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) { fail(id, ErrorKind.Timeout, e); return }
            throw e
        } catch (e: Exception) {
            fail(id, e.errorKind(), e)
            return
        }
        AppLog.i(TAG) {
            "#$id translation done in ${clock.nowMs() - start} ms (${stats.chars} chars, ${stats.chunks} chunks); " +
                "release → done ${sinceRelease()} ms"
        }
        completeTranslation(id)
    }

    private suspend fun streamTranslations(
        id: Long,
        text: String,
        from: Lang?,
        references: List<String>,
        append: Boolean,
    ): TranslationStats {
        val card = _state.value.cards.firstOrNull { it.id == id } ?: return TranslationStats()
        val targets = card.translations.map { it.to }.ifEmpty { card.langs.targetsFor(from) }
        return coroutineScope {
            targets.map { to -> async {
                val targetStart = clock.nowMs()
                var targetChunks = 0
                var targetChars = 0
                val output = StringBuilder()
                var first = true
                translator.translate(text, from, to, references).collectWithStallWatchdog { fragment ->
                    if (targetChunks == 0) {
                        AppLog.d(TAG) { "#$id [${to.tag}] first translated text +${clock.nowMs() - targetStart} ms" }
                    }
                    targetChunks++
                    targetChars += fragment.length
                    output.append(fragment)
                    updateCard(id) {
                        copy(translations = translations.map { translation ->
                            if (translation.to != to) translation else {
                                val next = if (append && first) appendSpeechPart(translation.text, fragment)
                                else translation.text + fragment
                                translation.copy(text = next)
                            }
                        })
                    }
                    first = false
                }
                AppLog.d(TAG) {
                    "#$id [${to.tag}] translated in ${clock.nowMs() - targetStart} ms " +
                        "($targetChars chars, $targetChunks chunks): \"${output.toString().trim()}\""
                }
                TranslationStats(targetChars, targetChunks)
            } }.map { it.await() }.fold(TranslationStats()) { total, target -> total + target }
        }
    }

    private suspend fun collectTranslations(
        card: CardState,
        text: String,
        references: List<String>,
    ): Map<Lang, String> = coroutineScope {
        card.translations.associate { translation ->
            translation.to to async {
                val result = StringBuilder()
                translator.translate(text, card.sourceLang, translation.to, references)
                    .collectWithStallWatchdog { result.append(it) }
                result.toString()
            }
        }.mapValues { it.value.await() }
    }

    /** Collects a streaming response with a fresh stall window after every fragment. */
    private suspend fun Flow<String>.collectWithStallWatchdog(action: (String) -> Unit) = coroutineScope {
        val events = Channel<StreamEvent>(Channel.UNLIMITED)
        val producer = launch {
            try {
                collect { events.send(StreamEvent.Fragment(it)) }
                events.send(StreamEvent.Done)
            } catch (e: Throwable) {
                events.trySend(StreamEvent.Failure(e))
            }
        }
        try {
            while (true) {
                when (val event = withTimeout(STALL_TIMEOUT_MS) { events.receive() }) {
                    is StreamEvent.Fragment -> action(event.text)
                    StreamEvent.Done -> return@coroutineScope
                    is StreamEvent.Failure -> throw event.error
                }
            }
        } finally {
            producer.cancel()
            events.close()
        }
    }

    private data class TranslationStats(val chars: Int = 0, val chunks: Int = 0) {
        operator fun plus(other: TranslationStats) = TranslationStats(chars + other.chars, chunks + other.chunks)
    }

    private sealed interface StreamEvent {
        data class Fragment(val text: String) : StreamEvent
        data object Done : StreamEvent
        data class Failure(val error: Throwable) : StreamEvent
    }

    private fun completeTranslation(id: Long) {
        updateCard(id) {
            copy(
                translations = translations.map { it.copy(text = it.text.trim()) },
                stage = CardStage.Done,
                canRetry = false,
            )
        }
        if (id == activeId) dispatch(PttEvent.Translated)
        _state.value.cards.firstOrNull { it.id == id }?.let(::autoGenerate)
    }

    private fun discard() {
        AppLog.i(TAG) { "#$activeId discarded after ${sincePress()} ms" }
        stopRecording()
        activeOpusCapture?.discard()
        activeOpusCapture = null
        session?.cancel()
        session = null
        recognizer.prepare()
        _state.update { s -> s.copy(cards = s.cards.filterNot { it.id == activeId }) }
    }

    private fun fail(id: Long, kind: ErrorKind, cause: Throwable? = null) {
        if (id != activeId) return
        AppLog.e(TAG, cause) { "#$id failed: $kind" }
        stopRecording()
        activeOpusCapture?.discard()
        activeOpusCapture = null
        session?.cancel()
        session = null
        updateCard(id) { copy(stage = CardStage.Error, error = kind) }
        dispatch(PttEvent.Failed)
    }

    override fun onCleared() {
        stopSpeech()
        stopRecording()
        activeOpusCapture?.discard()
        activeOpusCapture = null
        session?.cancel()
        session = null
        recognizer.release()
    }

    private inline fun updateCard(id: Long, crossinline f: CardState.() -> CardState) =
        _state.update { s -> s.copy(cards = s.cards.map { if (it.id == id) it.f() else it }) }

    private fun Exception.errorKind() = when (this) {
        is MicrophoneFailure -> ErrorKind.Microphone
        is ServiceException -> when (failure) {
            ServiceFailure.Configuration -> ErrorKind.Configuration
            ServiceFailure.Authentication -> ErrorKind.Authentication
            ServiceFailure.Permission -> ErrorKind.Permission
            ServiceFailure.RateLimit -> ErrorKind.RateLimit
            ServiceFailure.Timeout -> ErrorKind.Timeout
            ServiceFailure.Network -> ErrorKind.Network
            ServiceFailure.Response -> ErrorKind.Service
        }
        else -> ErrorKind.Unknown
    }

    private class MicrophoneFailure(cause: Throwable) : Exception(cause.message, cause)

    private fun sincePress() = clock.nowMs() - pressedAt
    private fun sinceRelease() = clock.nowMs() - releasedAt

    private fun CardState.isPersistable(): Boolean = when (stage) {
        CardStage.Done -> true
        CardStage.Error -> source.isNotEmpty() || translations.isNotEmpty()
        else -> false
    }

    private companion object {
        const val TAG = "Flow"
        const val STALL_TIMEOUT_MS = 20_000L
        val BUSY_PHASES = setOf(PttPhase.Recording, PttPhase.CancelArmed, PttPhase.Recognizing, PttPhase.Translating)
    }
}

/** The one translation eligible for automatic playback, or null when playback must remain tap-only. */
internal fun autoPlayTranslation(
    card: CardState,
    settings: ServiceSettings,
    foreground: Boolean,
    faceToFace: Boolean,
): CardTranslation? = card.translations.singleOrNull()?.takeIf {
    card.stage == CardStage.Done &&
        it.text.isNotBlank() &&
        settings.ttsService != null &&
        settings.ttsAutoGenerate &&
        foreground &&
        (if (faceToFace) settings.ttsAutoPlayFaceToFace else settings.ttsAutoPlayPortrait)
}
