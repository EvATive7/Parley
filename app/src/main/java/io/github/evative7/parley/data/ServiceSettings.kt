package io.github.evative7.parley.data

import io.github.evative7.parley.asr.AsrProvider
import io.github.evative7.parley.asr.AsrService
import io.github.evative7.parley.asr.DashScopeRegion
import io.github.evative7.parley.mock.MockAsrFault
import io.github.evative7.parley.mock.MockSpeed
import io.github.evative7.parley.mock.MockTtsFault
import io.github.evative7.parley.tts.MiniMaxRegion
import io.github.evative7.parley.tts.SpeechKey
import io.github.evative7.parley.tts.TtsService
import io.github.evative7.parley.model.Lang
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Keys are plaintext only in memory; persistence is handled by KeyVault. */
data class ServiceSettings(
    /**
     * Every recognizer that hears each press, all at once. The fastest answer goes on the card; the others
     * help the translator. The first streaming one shows the words while the user speaks.
     */
    val asrServices: List<AsrService> = listOf(AsrService.Default),
    /**
     * With several services, how long the others may still answer once the first has, for the translator to
     * compare before the first translation starts.
     */
    val asrGraceMs: Long = DEFAULT_ASR_GRACE_MS,
    /**
     * Whether slower recognizers arriving after the wait window may refine or re-translate the card when they
     * diverge substantively from the primary transcript.
     */
    val asrLateCorrection: Boolean = true,
    // Provider credentials are shared by every service from that provider.
    val dashScopeRegion: DashScopeRegion = DashScopeRegion.Beijing,
    val dashScopeKey: String = "",
    val openAiKey: String = "",
    val volcengineAppId: String = "",
    val volcengineAccessToken: String = "",
    val miniMaxRegion: MiniMaxRegion = MiniMaxRegion.China,
    val miniMaxKey: String = "",
    /** Used by the mock recognizer only. */
    val mockAsrSpeed: MockSpeed = MockSpeed.Normal,
    val mockAsrFault: MockAsrFault = MockAsrFault.None,
    val ttsService: TtsService? = TtsService.Default,
    /** Synthesize each finished translation's speech ahead of a tap; required by both auto-play switches. */
    val ttsAutoGenerate: Boolean = false,
    /** Play the generated speech by itself in the normal, portrait layout. */
    val ttsAutoPlayPortrait: Boolean = false,
    /** Play the generated speech by itself in face-to-face mode. */
    val ttsAutoPlayFaceToFace: Boolean = false,
    /** Custom voice IDs, first by TTS service ID and then by the exact BCP 47 language tag. */
    val ttsVoices: Map<String, Map<String, String>> = emptyMap(),
    /** Used by the mock speech synthesizer only. */
    val mockTtsSpeed: MockSpeed = MockSpeed.Normal,
    val mockTtsFault: MockTtsFault = MockTtsFault.None,
    // The active translation service, copied from the selected preset. The translator reads only these.
    val translationUrl: String = "https://api.openai.com/v1",
    val translationModel: String = "gpt-4o-mini",
    val translationKey: String = "",
    /** Saved translation services, in the order they were added. */
    val translationPresets: List<TranslationPreset> = emptyList(),
    val translationPresetId: String? = null,
    val storageError: Boolean = false,
) {
    val isReady: Boolean get() = !storageError && validationError() == null

    val selectedTranslation: TranslationPreset?
        get() = translationPresets.firstOrNull { it.id == translationPresetId }

    /** Makes [preset] the active translation service; `null` leaves none active. */
    fun selectTranslation(preset: TranslationPreset?) = copy(
        translationPresetId = preset?.id,
        translationUrl = preset?.url ?: ServiceSettings().translationUrl,
        translationModel = preset?.model ?: "",
        translationKey = preset?.key ?: "",
    )

    /** Adds [preset] or replaces the one with its id. A new one, or an edit of the active one, becomes active. */
    fun putTranslationPreset(preset: TranslationPreset): ServiceSettings {
        val exists = translationPresets.any { it.id == preset.id }
        val next = copy(
            translationPresets = if (exists) {
                translationPresets.map { if (it.id == preset.id) preset else it }
            } else translationPresets + preset,
        )
        return if (!exists || preset.id == translationPresetId) next.selectTranslation(preset) else next
    }

    /** Removing the active service activates the first remaining one, if any. */
    fun removeTranslationPreset(id: String): ServiceSettings {
        val next = copy(translationPresets = translationPresets.filterNot { it.id == id })
        return if (id == translationPresetId) next.selectTranslation(next.translationPresets.firstOrNull()) else next
    }

    /** The providers of [asrServices], each once, in the order they are listed in settings. */
    val asrProviders: List<AsrProvider>
        get() = AsrProvider.entries.filter { p -> asrServices.any { it.provider == p } }

    /** Providers used by either recognition or speech, each once in settings order. */
    val usedProviders: List<AsrProvider>
        get() = AsrProvider.entries.filter { provider ->
            asrServices.any { it.provider == provider } || ttsService?.provider == provider
        }

    /** Every invalid field, in screen order. Only providers used by ASR or TTS are required. */
    fun validationErrors(): List<SettingsError> = buildList {
        if (asrServices.isEmpty()) add(SettingsError.AsrNone)
        for (provider in usedProviders) addAll(providerErrors(provider))
        // The mock translator needs no endpoint.
        if (selectedTranslation?.mock == true) return@buildList
        if (!secureUrl(translationUrl)) add(SettingsError.TranslationUrl)
        if (translationModel.isBlank()) add(SettingsError.TranslationModel)
        if (!validSecret(translationKey)) add(SettingsError.TranslationKey)
    }

    fun validationError(): SettingsError? = validationErrors().firstOrNull()

    /** The invalid credentials of one ASR provider, in screen order. */
    fun asrErrors(provider: AsrProvider): List<SettingsError> =
        if (asrServices.any { it.provider == provider }) providerErrors(provider) else emptyList()

    /** Enabled recognition and speech services that cannot handle [lang]. */
    fun unsupportedServices(lang: Lang): UnsupportedServices {
        val unsupportedAsr = asrServices.filterNot { it.supports(lang) }
        val selectedTts = ttsService
        val customVoice = selectedTts?.let { customVoice(it, lang) }.orEmpty()
        val unsupportedTts = selectedTts?.takeIf {
            customVoice.isEmpty() && !it.supports(lang, dashScopeRegion)
        }
        return UnsupportedServices(unsupportedAsr, unsupportedTts)
    }

    /** Resolves a configured service and voice, or null when no built-in or custom voice can read [lang]. */
    fun speechChoice(cardId: Long, lang: Lang, text: String): SpeechChoice? {
        val selected = ttsService ?: return null
        val custom = customVoice(selected, lang)
        val voice = custom.ifEmpty { selected.defaultVoice(lang, dashScopeRegion).orEmpty() }
        return voice.takeIf(String::isNotEmpty)?.let {
            SpeechChoice(SpeechKey(cardId, lang, selected, it, text))
        }
    }

    private fun customVoice(service: TtsService, lang: Lang): String =
        ttsVoices[service.id]?.get(lang.tag)?.trim().orEmpty()

    /** Sets the custom voice of [service] for [lang]; a blank [voice] goes back to the built-in one. */
    fun withTtsVoice(service: TtsService, lang: Lang, voice: String): ServiceSettings {
        val serviceVoices = ttsVoices[service.id].orEmpty()
        val changed = if (voice.isBlank()) serviceVoices - lang.tag else serviceVoices + (lang.tag to voice.trim())
        return copy(ttsVoices = if (changed.isEmpty()) ttsVoices - service.id else ttsVoices + (service.id to changed))
    }

    /** The invalid credentials of one provider, in screen order. */
    fun providerErrors(provider: AsrProvider): List<SettingsError> = buildList {
        when (provider) {
            AsrProvider.DashScope -> if (!validSecret(dashScopeKey)) add(SettingsError.AsrKey)
            AsrProvider.OpenAi -> if (!validSecret(openAiKey)) add(SettingsError.AsrKey)
            AsrProvider.Volcengine -> {
                if (!validValue(volcengineAppId)) add(SettingsError.AsrAppId)
                if (!validSecret(volcengineAccessToken)) add(SettingsError.AsrKey)
            }
            AsrProvider.MiniMax -> if (!validSecret(miniMaxKey)) add(SettingsError.AsrKey)
            AsrProvider.Mock -> Unit
        }
    }

    private fun validValue(value: String) = value.isNotBlank() && value.none { it.isISOControl() }
    private fun validSecret(value: String) = validValue(value)

    // Avoid leaking credentials if a settings object is accidentally logged.
    override fun toString() = "ServiceSettings(asrServices=${asrServices.joinToString { it.id }}, dashScopeRegion=$dashScopeRegion, credentials=<redacted>)"

    companion object {
        const val DEFAULT_ASR_GRACE_MS = 0L
        const val MAX_ASR_GRACE_MS = 5_000L

        internal fun secureUrl(value: String): Boolean {
            if (!value.startsWith("https://")) return false
            val url = value.toHttpUrlOrNull() ?: return false
            return url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null
        }
    }
}

data class SpeechChoice(val key: SpeechKey)

data class UnsupportedServices(
    val asr: List<AsrService>,
    val tts: TtsService?,
) {
    val isEmpty: Boolean get() = asr.isEmpty() && tts == null
}

enum class SettingsError { AsrNone, AsrKey, AsrAppId, TranslationUrl, TranslationModel, TranslationKey, PresetName }

interface ServiceSettingsSource {
    val current: ServiceSettings?
}
