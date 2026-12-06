package io.github.evative7.parley.di

import android.os.SystemClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.evative7.parley.asr.RoutingRecognizer
import io.github.evative7.parley.asr.SpeechRecognizer
import io.github.evative7.parley.audio.AndroidOpusCaptureFactory
import io.github.evative7.parley.audio.AudioRecorder
import io.github.evative7.parley.audio.AudioSource
import io.github.evative7.parley.audio.NativeOpusEncoderFactory
import io.github.evative7.parley.audio.OpusCaptureFactory
import io.github.evative7.parley.audio.OpusEncoderFactory
import io.github.evative7.parley.data.ConversationRepository
import io.github.evative7.parley.data.LanguageRepository
import io.github.evative7.parley.data.ServiceSettingsSource
import io.github.evative7.parley.data.SettingsRepository
import io.github.evative7.parley.model.LanguageDetector
import io.github.evative7.parley.model.OfflineLanguageDetector
import io.github.evative7.parley.state.ConversationStore
import io.github.evative7.parley.state.LangPairStore
import io.github.evative7.parley.state.MonotonicClock
import io.github.evative7.parley.translate.RoutingTranslator
import io.github.evative7.parley.translate.Translator
import io.github.evative7.parley.tts.RoutingTextToSpeaker
import io.github.evative7.parley.tts.TextToSpeaker
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AppModule {
    @Binds @Singleton abstract fun recognizer(impl: RoutingRecognizer): SpeechRecognizer
    @Binds @Singleton abstract fun translator(impl: RoutingTranslator): Translator
    @Binds @Singleton abstract fun speaker(impl: RoutingTextToSpeaker): TextToSpeaker
    @Binds @Singleton abstract fun settings(impl: SettingsRepository): ServiceSettingsSource
    @Binds @Singleton abstract fun detector(impl: OfflineLanguageDetector): LanguageDetector
    @Binds @Singleton abstract fun languages(impl: LanguageRepository): LangPairStore
    @Binds @Singleton abstract fun conversation(impl: ConversationRepository): ConversationStore
    @Binds abstract fun recorder(impl: AudioRecorder): AudioSource
    @Binds @Singleton abstract fun opusEncoderFactory(impl: NativeOpusEncoderFactory): OpusEncoderFactory
    @Binds abstract fun opusCaptureFactory(impl: AndroidOpusCaptureFactory): OpusCaptureFactory
}

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    @Provides @Singleton
    fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // DashScope tasks do not require client heartbeats. A 5 s ping watchdog can
        // abort an otherwise active speech task when the provider does not send a pong.
        // Recording queues and the caller's finalization deadline bound liveness instead.
        .pingInterval(0, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        // No request/response logger: Authorization, speech and translations are private.
        .build()

    @Provides fun clock(): MonotonicClock = MonotonicClock { SystemClock.elapsedRealtime() }
}
