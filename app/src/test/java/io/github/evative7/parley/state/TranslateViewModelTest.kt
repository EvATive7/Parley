package io.github.evative7.parley.state

import androidx.lifecycle.ViewModelStore
import io.github.evative7.parley.asr.AsrAlternative
import io.github.evative7.parley.asr.AsrService
import io.github.evative7.parley.asr.CompressedAudioSession
import io.github.evative7.parley.asr.RecognitionSession
import io.github.evative7.parley.asr.SpeechRecognizer
import io.github.evative7.parley.asr.Transcript
import io.github.evative7.parley.audio.AudioSource
import io.github.evative7.parley.audio.OggOpusCapture
import io.github.evative7.parley.audio.OpusCaptureFactory
import io.github.evative7.parley.audio.OpusEncoderFactory
import io.github.evative7.parley.audio.OpusFileEncoder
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class TranslateViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val frames = Channel<ShortArray>(Channel.UNLIMITED)
    private var now = 0L
    private var recorderStopped = false
    private var recorderOpened = false
    private val sessions = mutableListOf<Session>()
    private var openError: ServiceException? = null
    private var nextTranscript = Transcript("你好", Lang("zh"))
    private var finishBlock: (suspend Session.() -> Transcript)? = null
    private var feedError: ServiceException? = null
    private var translation: (String) -> Flow<String> = { flowOf("Hello") }
    private val translatedSources = mutableListOf<String>()
    private val references = mutableListOf<List<String>>()
    private val targets = mutableListOf<Lang>()
    private var detected: Lang? = Lang("en")
    private var microphoneFails = false
    private lateinit var conversationStore: FakeConversationStore
    private var speechCalls = 0
    private val prepared = mutableListOf<SpeechKey>()
    private var speechSettings = ServiceSettings(ttsService = null)
    private var compressionEnabled = false
    private var captureFactory: OpusCaptureFactory = OpusCaptureFactory { error("No compressed provider in this test") }

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        conversationStore = FakeConversationStore()
    }
    @After fun teardown() {
        store.clear()
        frames.close()
        Dispatchers.resetMain()
    }

    private inner class Session : RecognitionSession, CompressedAudioSession {
        override val needsCompressedAudio get() = compressionEnabled
        private var compressionLease: OggOpusCapture.Lease? = null
        override val partials = MutableStateFlow("")
        val segmentEvents = Channel<io.github.evative7.parley.asr.TranscriptSegment>(Channel.UNLIMITED)
        override val segments = segmentEvents.receiveAsFlow()
        override val progress = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        val transcript = nextTranscript
        var cancelled = false
        var finished = false
        override fun attachCompressedAudio(capture: OggOpusCapture) {
            compressionLease = capture.acquire()
        }
        override fun feed(pcm: ShortArray) { feedError?.let { throw it } }
        override suspend fun finish(): Transcript {
            finished = true
            assertTrue("Microphone must be released before finish", recorderStopped)
            return try {
                finishBlock?.invoke(this) ?: transcript
            } finally {
                segmentEvents.close()
            }
        }
        override fun cancel() {
            cancelled = true
            compressionLease?.close()
            compressionLease = null
            segmentEvents.close()
        }
    }

    private fun vm(): TranslateViewModel {
        val recorder = AudioSource {
            recorderOpened = true
            if (microphoneFails) flow { throw SecurityException("permission") } else
                frames.receiveAsFlow().onCompletion { recorderStopped = true }
        }
        val recognizer = object : SpeechRecognizer {
            override val isStreaming = true
            override fun open(lang: String?): RecognitionSession {
                openError?.let { throw it }
                return Session().also { sessions += it }
            }
        }
        val translator = object : Translator {
            override fun translate(text: String, from: Lang?, to: Lang, references: List<String>): Flow<String> {
                translatedSources += text
                this@TranslateViewModelTest.references += references
                targets += to
                return translation(text)
            }
        }
        return TranslateViewModel(recorder, recognizer, translator, LanguageDetector { detected }, MonotonicClock { now },
            object : LangPairStore {
                override suspend fun load(): LangPair? = null
                override suspend fun save(langs: LangPair) {}
            }, conversationStore,
            object : TextToSpeaker {
                override fun speak(key: SpeechKey, text: String, lang: Lang): Flow<PlaybackState> {
                    speechCalls++
                    return flowOf(PlaybackState.Preparing, PlaybackState.Playing, PlaybackState.Done)
                }
                override suspend fun prepare(key: SpeechKey, text: String, lang: Lang) {
                    prepared += key
                }
                override fun stop() {}
            },
            SpeechCache(),
            object : ServiceSettingsSource { override val current get() = speechSettings },
            captureFactory,
        )
            .also { store.put("vm", it) }
    }

    @Test fun `unsupported speech fails without calling the speaker`() = runTest {
        speechSettings = ServiceSettings(
            ttsService = io.github.evative7.parley.tts.TtsService.CosyVoiceV3Flash,
            dashScopeKey = "key",
        )
        val vm = vm()
        vm.setLang(0, Lang("en"))
        vm.setLang(1, Lang("fr"))
        vm.submitText("hello")
        runCurrent()
        val card = vm.state.value.cards.single()
        vm.toggleSpeech(card.id, Lang("fr"))
        val translation = vm.state.value.cards.single().translations.single()
        assertTrue(translation.playback is PlaybackState.Failed)
        assertEquals(0, speechCalls)
    }

    @Test fun `generated speech plays only where its layout allows, and is readied otherwise`() = runTest {
        speechSettings = ServiceSettings(
            ttsService = io.github.evative7.parley.tts.TtsService.Mock,
            ttsAutoGenerate = true,
            ttsAutoPlayFaceToFace = true,
        )
        val vm = vm()
        vm.onForeground()
        vm.submitText("hello")
        runCurrent()
        // Portrait playback is off: the speech is generated but not played.
        assertEquals(0, speechCalls)
        assertEquals(listOf("Hello"), prepared.map { it.text })

        vm.setFaceToFace(true)
        vm.submitText("again")
        runCurrent()
        assertEquals(1, speechCalls)
        assertEquals(1, prepared.size)

        speechSettings = speechSettings.copy(ttsAutoGenerate = false)
        vm.submitText("once more")
        runCurrent()
        assertEquals(1, speechCalls)
        assertEquals(1, prepared.size)
    }

    private fun release(vm: TranslateViewModel) {
        now += 1000
        vm.onRelease()
    }

    @Test fun `permission failure is actionable and never offered as a translation retry`() = runTest {
        feedError = ServiceException(ServiceFailure.Permission)
        val vm = vm()
        vm.onPress()
        runCurrent()
        frames.send(shortArrayOf(1))
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals(CardStage.Error, card.stage)
        assertEquals(ErrorKind.Permission, card.error)
        assertFalse(card.canRetry)
        assertTrue(recorderStopped)
        assertTrue(sessions.single().cancelled)
        assertTrue(translatedSources.isEmpty())
    }

    @Test fun `success uses recorded language pair and stops microphone before finish`() = runTest {
        nextTranscript = Transcript("Hello", null)
        val vm = vm()
        vm.setLang(0, Lang("zh-CN"))
        vm.setLang(1, Lang("en"))
        vm.onPress()
        runCurrent()
        val original = vm.state.value.cards.single().langs
        vm.setLang(0, Lang("ja"))
        vm.setLang(1, Lang("ko"))
        release(vm)
        runCurrent()
        assertEquals(PttPhase.Result, vm.state.value.phase)
        assertEquals(original.first, targets.single())
        assertEquals("Hello", vm.state.value.cards.single().translations.single().text)
        assertTrue(sessions.single().cancelled)
    }

    @Test fun `mis-tap and background cancel discard without finishing`() = runTest {
        val vm = vm()
        vm.onPress()
        runCurrent()
        now = 100
        vm.onRelease()
        runCurrent()
        assertTrue(vm.state.value.cards.isEmpty())
        assertTrue(sessions[0].cancelled)
        assertFalse(sessions[0].finished)
        vm.onPress()
        runCurrent()
        vm.onAbort()
        runCurrent()
        assertEquals(PttPhase.Idle, vm.state.value.phase)
        assertTrue(vm.state.value.cards.isEmpty())
        assertTrue(sessions[1].cancelled)
        assertFalse(sessions[1].finished)
    }

    @Test fun `press starts shared Opus capture and discard cleans its temporary file`() = runTest {
        compressionEnabled = true
        val dir = Files.createTempDirectory("vm-opus").toFile()
        val file = dir.resolve("speech.ogg")
        val encoded = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        captureFactory = OpusCaptureFactory {
            OggOpusCapture(file, OpusEncoderFactory { output ->
                output.writeBytes("OggS".toByteArray())
                object : OpusFileEncoder {
                    override fun encode(pcm: ShortArray) {
                        encoded.complete(Unit)
                        output.appendBytes(byteArrayOf(1))
                    }
                    override fun close() {
                        closed.complete(Unit)
                    }
                }
            }, compressionThresholdSamples = 1)
        }
        val vm = vm()
        vm.onPress()
        runCurrent()
        frames.send(ShortArray(320) { 1 })
        runCurrent()
        withTimeout(2_000) { encoded.await() }

        now = 100
        vm.onRelease()
        runCurrent()
        withTimeout(2_000) { closed.await() }
        assertTrue(sessions.single().cancelled)
        assertFalse(file.exists())
        dir.deleteRecursively()
    }

    @Test fun `open failure is surfaced before microphone starts`() = runTest {
        openError = ServiceException(ServiceFailure.Configuration)
        val vm = vm()
        vm.onPress()
        runCurrent()
        assertEquals(PttPhase.Error, vm.state.value.phase)
        assertEquals(ErrorKind.Configuration, vm.state.value.cards.single().error)
        assertFalse(recorderOpened)
        assertFalse(vm.state.value.cards.single().canRetry)
    }

    @Test fun `network error while feeding is not mislabeled as microphone error`() = runTest {
        feedError = ServiceException(ServiceFailure.RateLimit)
        val vm = vm()
        vm.onPress()
        runCurrent()
        frames.send(ShortArray(320))
        runCurrent()
        assertEquals(ErrorKind.RateLimit, vm.state.value.cards.single().error)
        assertTrue(recorderStopped)
        assertTrue(sessions.single().cancelled)
    }

    @Test fun `microphone failure closes recognition session`() = runTest {
        microphoneFails = true
        val vm = vm()
        vm.onPress()
        runCurrent()
        assertEquals(ErrorKind.Microphone, vm.state.value.cards.single().error)
        assertTrue(sessions.single().cancelled)
    }

    @Test fun `ASR timeout cancels socket and partial text is not retryable`() = runTest {
        finishBlock = { awaitCancellation() }
        val vm = vm()
        vm.onPress()
        runCurrent()
        sessions.single().partials.value = "unfinished"
        runCurrent()
        release(vm)
        runCurrent()
        advanceTimeBy(20_001)
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals(ErrorKind.Timeout, card.error)
        assertFalse(card.canRetry)
        assertTrue(sessions.single().cancelled)
        vm.onRetry(card.id)
        assertEquals(PttPhase.Error, vm.state.value.phase)
        assertTrue(translatedSources.isEmpty())
    }

    @Test fun `ASR progress heartbeats allow total work beyond stall timeout`() = runTest {
        finishBlock = {
            delay(15_000)
            progress.emit(Unit)
            delay(15_000)
            transcript
        }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()

        advanceTimeBy(25_000)
        runCurrent()
        assertEquals(PttPhase.Recognizing, vm.state.value.phase)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(PttPhase.Result, vm.state.value.phase)
    }

    @Test fun `translation fragments reset stall timeout beyond ten seconds total`() = runTest {
        translation = { flow {
            emit("A")
            delay(15_000)
            emit("B")
            delay(15_000)
            emit("C")
        } }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertEquals("A", vm.state.value.cards.single().translations.single().text)

        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("ABC", vm.state.value.cards.single().translations.single().text)
        assertEquals(PttPhase.Result, vm.state.value.phase)
    }

    @Test fun `first recognized chunk translates before later chunks finish`() = runTest {
        val secondChunk = CompletableDeferred<Unit>()
        finishBlock = {
            segmentEvents.send(io.github.evative7.parley.asr.TranscriptSegment(0, "hello", Lang("en")))
            secondChunk.await()
            segmentEvents.send(io.github.evative7.parley.asr.TranscriptSegment(1, "world", Lang("en")))
            Transcript("hello world", Lang("en"))
        }
        translation = { text -> flowOf("[$text]") }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()

        assertEquals(listOf("hello"), translatedSources)
        assertEquals("hello", vm.state.value.cards.single().source)
        assertEquals("[hello]", vm.state.value.cards.single().translations.single().text)
        assertEquals(PttPhase.Translating, vm.state.value.phase)

        secondChunk.complete(Unit)
        runCurrent()
        assertEquals(listOf("hello", "world"), translatedSources)
        assertEquals("hello world", vm.state.value.cards.single().source)
        assertEquals("[hello] [world]", vm.state.value.cards.single().translations.single().text)
        assertEquals(PttPhase.Result, vm.state.value.phase)
    }

    @Test fun `equivalent late transcript does not translate twice`() = runTest {
        val late = MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript("明天下午开会", Lang("zh"), late = flow { emit(late.first()) })
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()

        late.emit(AsrAlternative(AsrService.MockNonStream, "明天 下午 开会。"))
        runCurrent()
        assertEquals(listOf("明天下午开会"), translatedSources)
        assertEquals(0, vm.state.value.cards.single().translations.single().revision)
    }

    @Test fun `trimmed primary still accepts substantive late correction`() = runTest {
        val late = MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript("  我去  ", Lang("zh"), late = flow { emit(late.first()) })
        translation = { if (references.lastOrNull().orEmpty().isEmpty()) flowOf("draft") else flowOf("fixed") }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertEquals("我去", vm.state.value.cards.single().source)

        late.emit(AsrAlternative(AsrService.MockNonStream, "我不去"))
        runCurrent()
        val corrected = vm.state.value.cards.single().translations.single()
        assertEquals("fixed", corrected.text)
        assertEquals(1, corrected.revision)
    }

    @Test fun `diagnostic log includes completed ASR segment and chunk translation`() = runTest {
        val entries = mutableListOf<String>()
        AppLog.observeForTest { _, _, message, _ -> entries += message }
        try {
            finishBlock = {
                segmentEvents.send(io.github.evative7.parley.asr.TranscriptSegment(0, "segment source", Lang("en")))
                Transcript("segment source", Lang("en"))
            }
            translation = { flowOf("segment translation") }
            val vm = vm()
            vm.onPress()
            runCurrent()
            release(vm)
            runCurrent()

            val logged = entries.joinToString("\n")
            assertTrue(logged.contains("segment#0") && logged.contains("\"segment source\""))
            assertTrue(logged.contains("translated in") && logged.contains("\"segment translation\""))
        } finally {
            AppLog.observeForTest(null)
        }
    }

    @Test fun `diagnostic log includes final translation references and correction without keys`() = runTest {
        val entries = mutableListOf<String>()
        AppLog.observeForTest { _, _, message, _ -> entries += message }
        try {
            speechSettings = ServiceSettings(translationKey = "never-log-translation-key")
            val late = MutableSharedFlow<AsrAlternative>()
            nextTranscript = Transcript("原文内容", Lang("zh"), late = flow { emit(late.first()) })
            translation = { if (references.lastOrNull().orEmpty().isEmpty()) flowOf("initial result") else flowOf("corrected result") }
            val vm = vm()
            vm.onPress()
            runCurrent()
            release(vm)
            runCurrent()
            late.emit(AsrAlternative(AsrService.MockNonStream, "修正原文"))
            runCurrent()

            val logged = entries.joinToString("\n")
            assertTrue(logged.contains("final transcript") && logged.contains("\"原文内容\""))
            assertTrue(logged.contains("translated in") && logged.contains("\"initial result\""))
            assertTrue(logged.contains("references=[\"修正原文\"]"))
            assertTrue(logged.contains("correction") && logged.contains("changed=true") && logged.contains("\"corrected result\""))
            assertFalse(logged.contains("never-log-translation-key"))
        } finally {
            AppLog.observeForTest(null)
        }
    }

    @Test fun `substantive late transcript before TTFT cancels and restarts once`() = runTest {
        val late = MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript("我买了一只猫", Lang("zh"), late = flow { emit(late.first()) })
        var calls = 0
        translation = { flow {
            calls++
            if (calls == 1) awaitCancellation() else emit("corrected")
        } }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertTrue(vm.state.value.cards.single().translations.single().text.isEmpty())

        late.emit(AsrAlternative(AsrService.MockNonStream, "我买了一支笔"))
        runCurrent()
        assertEquals(2, calls)
        assertEquals("corrected", vm.state.value.cards.single().translations.single().text)
        assertEquals(PttPhase.Result, vm.state.value.phase)
    }

    @Test fun `late correction cancels a visible translation still streaming`() = runTest {
        val late = MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript("转15元", Lang("zh"), late = flow { emit(late.first()) })
        var calls = 0
        translation = { flow {
            calls++
            if (calls == 1) {
                emit("draft")
                awaitCancellation()
            } else {
                emit("fixed")
            }
        } }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertEquals("draft", vm.state.value.cards.single().translations.single().text)
        assertEquals(PttPhase.Translating, vm.state.value.phase)

        late.emit(AsrAlternative(AsrService.MockNonStream, "转50元"))
        runCurrent()
        val corrected = vm.state.value.cards.single().translations.single()
        assertEquals("fixed", corrected.text)
        assertEquals(1, corrected.revision)
        assertEquals(PttPhase.Result, vm.state.value.phase)
    }

    @Test fun `substantive late transcript replaces completed translation with one revision`() = runTest {
        val late = MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript("转15元", Lang("zh"), late = flow { emit(late.first()) })
        translation = { if (references.lastOrNull().orEmpty().isEmpty()) flowOf("draft") else flowOf("fixed") }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()

        late.emit(AsrAlternative(AsrService.MockNonStream, "转50元"))
        runCurrent()
        val corrected = vm.state.value.cards.single().translations.single()
        assertEquals("fixed", corrected.text)
        assertEquals(1, corrected.revision)
    }

    @Test fun `late transcript is saved without re-translating when late correction is disabled`() = runTest {
        speechSettings = speechSettings.copy(asrLateCorrection = false)
        val late = MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript("转15元", Lang("zh"), late = flow { emit(late.first()) })
        translation = { flowOf("draft") }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()

        late.emit(AsrAlternative(AsrService.MockNonStream, "转50元"))
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals(listOf(AsrAlternative(AsrService.MockNonStream, "转50元")), card.alternatives)
        assertEquals("draft", card.translations.single().text)
        assertEquals(0, card.translations.single().revision)
        assertEquals(1, translatedSources.size)
    }

    @Test fun `correction equal to visible translation does not bump revision`() = runTest {
        val late = MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript("我去", Lang("zh"), late = flow { emit(late.first()) })
        translation = { flowOf("same") }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()

        late.emit(AsrAlternative(AsrService.MockNonStream, "我不去"))
        runCurrent()
        val unchanged = vm.state.value.cards.single().translations.single()
        assertEquals("same", unchanged.text)
        assertEquals(0, unchanged.revision)
        assertEquals(2, translatedSources.size)
    }

    @Test fun `retry targets selected old card and clears its partial translation`() = runTest {
        var failed = false
        translation = { text -> flow {
            if (text == "你好" && !failed) {
                failed = true
                emit("partial")
                throw ServiceException(ServiceFailure.Network)
            }
            emit("done:" + text)
        } }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        val old = vm.state.value.cards.single()
        assertTrue(old.canRetry)
        assertEquals("partial", old.translations.single().text)
        nextTranscript = Transcript("第二句", Lang("zh"))
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertEquals(PttPhase.Result, vm.state.value.phase)
        vm.onRetry(old.id)
        runCurrent()
        assertEquals(listOf("你好", "第二句", "你好"), translatedSources)
        assertEquals("done:你好", vm.state.value.cards.first { it.id == old.id }.translations.single().text)
        assertEquals("done:第二句", vm.state.value.cards.first().translations.single().text)
    }

    @Test fun `press interrupts translation without turning old card into an error`() = runTest {
        var interrupted = false
        translation = { flow {
            try { emit("partial"); awaitCancellation() } finally { interrupted = true }
        } }
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertEquals(PttPhase.Translating, vm.state.value.phase)
        vm.onPress()
        runCurrent()
        assertTrue(interrupted)
        assertEquals(PttPhase.Recording, vm.state.value.phase)
        assertEquals(CardStage.Done, vm.state.value.cards.last().stage)
        assertEquals("partial", vm.state.value.cards.last().translations.single().text)
        vm.onAbort()
        runCurrent()
    }

    @Test fun `empty recognition is not sent to translation`() = runTest {
        nextTranscript = Transcript("  ", null)
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertEquals(ErrorKind.NoSpeech, vm.state.value.cards.single().error)
        assertTrue(translatedSources.isEmpty())
    }

    @Test fun `recording continues beyond sixty seconds until release`() = runTest {
        val vm = vm()
        vm.onPress()
        runCurrent()
        now = 120_000
        advanceTimeBy(50)
        runCurrent()
        assertEquals(PttPhase.Recording, vm.state.value.phase)
        assertFalse(sessions.single().finished)
        assertFalse(recorderStopped)

        vm.onRelease()
        runCurrent()
        assertEquals(PttPhase.Result, vm.state.value.phase)
        assertTrue(sessions.single().finished)
        assertTrue(recorderStopped)
    }

    @Test fun `clearing view model closes live session`() = runTest {
        val vm = vm()
        vm.onPress()
        runCurrent()
        store.clear()
        runCurrent()
        assertTrue(recorderStopped)
        assertTrue(sessions.single().cancelled)
    }

    @Test fun `unknown detected language is translated into both conversation languages`() = runTest {
        nextTranscript = Transcript("ambiguous", null)
        detected = null
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals(listOf(card.langs.first, card.langs.second), targets)
        assertEquals(listOf("Hello", "Hello"), card.translations.map { it.text })
        assertEquals(CardStage.Done, card.stage)
    }

    @Test fun `a third language is translated into both, and one failure fails the card`() = runTest {
        nextTranscript = Transcript("Bonjour", Lang("fr"))
        translation = { flow { emit("x"); throw ServiceException(ServiceFailure.Network) } }
        val vm = vm()
        vm.setLang(0, Lang("zh-CN"))
        vm.setLang(1, Lang("en"))
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals(listOf(Lang("zh-CN"), Lang("en")), card.translations.map { it.to })
        assertEquals(CardStage.Error, card.stage)
        assertEquals(ErrorKind.Network, card.error)
        assertTrue(card.canRetry)
    }

    @Test fun `other services' transcripts go on the card and to the translator`() = runTest {
        val other = AsrAlternative(AsrService.MockNonStream, "你好呀")
        nextTranscript = Transcript("你好", Lang("zh"), alternatives = listOf(other))
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals(listOf(other), card.alternatives)
        assertEquals(listOf(listOf("你好呀")), references)
    }

    @Test fun `an edit drops the other transcripts`() = runTest {
        nextTranscript = Transcript("你好", Lang("zh"), alternatives = listOf(AsrAlternative(AsrService.MockNonStream, "你好呀")))
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        vm.editSource(vm.state.value.cards.single().id, "你好呀")
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals("你好呀", card.source)
        assertTrue(card.alternatives.isEmpty())
        assertEquals(emptyList<String>(), references.last())
    }

    @Test fun `typed text becomes a translated card without touching the microphone`() = runTest {
        detected = Lang("en")
        val vm = vm()
        vm.submitText("  Good morning  ")
        runCurrent()
        val card = vm.state.value.cards.single()
        assertEquals("Good morning", card.source)
        assertEquals(Lang("en"), card.sourceLang)
        assertEquals(CardStage.Done, card.stage)
        assertEquals(listOf("Good morning"), translatedSources)
        assertFalse(recorderOpened)
        assertTrue(sessions.isEmpty())
    }

    @Test fun `blank typed text is ignored`() = runTest {
        val vm = vm()
        vm.submitText("   ")
        runCurrent()
        assertTrue(vm.state.value.cards.isEmpty())
    }

    @Test fun `late transcripts trigger correction only for substantive differences`() = runTest {
        val late = kotlinx.coroutines.flow.MutableSharedFlow<AsrAlternative>()
        nextTranscript = Transcript(
            "你好", Lang("zh"),
            alternatives = listOf(AsrAlternative(AsrService.MockNonStream, "你好")),
            late = kotlinx.coroutines.flow.flow { emit(late.first()) },
        )
        val vm = vm()
        vm.onPress()
        runCurrent()
        release(vm)
        runCurrent()
        assertEquals(listOf(emptyList<String>()), references)
        late.emit(AsrAlternative(AsrService.MockStream, "尼好"))
        runCurrent()
        assertEquals(listOf("你好", "尼好"), vm.state.value.cards.single().alternatives.map { it.text })
        assertEquals(2, references.size)
        assertEquals(listOf("尼好"), references.last())
    }

    @Test fun `saved cards are restored after cards made while loading and receive fresh ids`() = runTest {
        val gate = CompletableDeferred<List<CardState>?>()
        conversationStore.loadBlock = { gate.await() }
        val saved = CardState(
            id = 999,
            langs = LangPair(Lang("zh-CN"), Lang("en")),
            stage = CardStage.Done,
            source = "saved",
        )
        val vm = vm()
        runCurrent()

        vm.submitText("new")
        runCurrent()
        gate.complete(listOf(saved))
        runCurrent()

        assertEquals(listOf("new", "saved"), vm.state.value.cards.map { it.source })
        assertEquals(2, vm.state.value.cards.map { it.id }.distinct().size)
        assertFalse(vm.state.value.cards.any { it.id == 999L })
    }

    @Test fun `only settled cards are saved after the conversation load`() = runTest {
        val vm = vm()
        runCurrent()
        vm.submitText("settled")
        runCurrent()
        advanceTimeBy(501)
        runCurrent()

        assertEquals(listOf("settled"), conversationStore.saved.single().map { it.source })

        vm.onPress()
        runCurrent()
        advanceTimeBy(501)
        runCurrent()
        assertEquals(1, conversationStore.saved.size)
        assertEquals(CardStage.Listening, vm.state.value.cards.first().stage)
        vm.onAbort()
        runCurrent()
    }

    @Test fun `clear conversation empties and saves immediately but is refused while busy`() = runTest {
        conversationStore.cards = listOf(
            CardState(7, LangPair(Lang("zh-CN"), Lang("en")), CardStage.Done, source = "saved"),
        )
        val vm = vm()
        runCurrent()

        vm.clearConversation()
        runCurrent()
        assertTrue(vm.state.value.cards.isEmpty())
        assertEquals(emptyList<CardState>(), conversationStore.saved.last())

        vm.onPress()
        runCurrent()
        val liveCards = vm.state.value.cards
        val saves = conversationStore.saved.size
        vm.clearConversation()
        runCurrent()
        assertEquals(liveCards, vm.state.value.cards)
        assertEquals(saves, conversationStore.saved.size)
        vm.onAbort()
        runCurrent()
    }

    private class FakeConversationStore : ConversationStore {
        var cards: List<CardState>? = null
        var loadBlock: (suspend () -> List<CardState>?)? = null
        val saved = mutableListOf<List<CardState>>()

        override suspend fun load(): List<CardState>? = loadBlock?.invoke() ?: cards

        override suspend fun save(cards: List<CardState>) {
            saved += cards
        }
    }
}
