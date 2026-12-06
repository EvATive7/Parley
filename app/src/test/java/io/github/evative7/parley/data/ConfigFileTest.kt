package io.github.evative7.parley.data

import io.github.evative7.parley.asr.AsrService
import io.github.evative7.parley.asr.DashScopeRegion
import io.github.evative7.parley.mock.MockAsrFault
import io.github.evative7.parley.mock.MockSpeed
import io.github.evative7.parley.mock.MockTranslationFault
import io.github.evative7.parley.mock.MockTtsFault
import io.github.evative7.parley.tts.MiniMaxRegion
import io.github.evative7.parley.tts.TtsService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ConfigFileTest {
    private val real = TranslationPreset("a", "Work", "https://api.example.com/v1", "gpt-4o-mini", "sk-1")
    private val mock = TranslationPreset(
        "b", "Simulated", "", "", "", mock = true,
        mockSpeed = MockSpeed.Slow, mockFault = MockTranslationFault.RateLimit,
    )
    private val settings = ServiceSettings(
        asrServices = listOf(AsrService.DoubaoSeedAsr20Stream, AsrService.FunAsrRealtimeNonStream),
        asrGraceMs = 2_500,
        asrLateCorrection = false,
        dashScopeRegion = DashScopeRegion.Singapore,
        dashScopeKey = "ds",
        openAiKey = "oa",
        volcengineAppId = "app",
        volcengineAccessToken = "token",
        miniMaxRegion = MiniMaxRegion.International,
        miniMaxKey = "mini",
        mockAsrSpeed = MockSpeed.Fast,
        mockAsrFault = MockAsrFault.NoSpeech,
        ttsService = TtsService.MiniMaxSpeech28Hd,
        ttsAutoGenerate = true,
        ttsAutoPlayPortrait = true,
        ttsAutoPlayFaceToFace = true,
        ttsVoices = mapOf(TtsService.MiniMaxSpeech28Hd.id to mapOf("en" to "voice-id", "zh-CN" to "中文音色")),
        mockTtsSpeed = MockSpeed.Slow,
        mockTtsFault = MockTtsFault.Timeout,
    ).putTranslationPreset(real).putTranslationPreset(mock).selectTranslation(real)

    @Test fun `round trip keeps every setting and the selected service`() {
        assertEquals(settings, ConfigFile.decode(ConfigFile.encode(settings, "1.0")))
    }

    @Test fun `a newer format is refused rather than guessed`() {
        val newer = ConfigFile.encode(settings, "1.0")
            .replace("\"version\": ${ConfigFile.VERSION}", "\"version\": ${ConfigFile.VERSION + 1}")
        val e = assertThrows(ConfigFileException::class.java) { ConfigFile.decode(newer) }
        assertEquals(ConfigFileException.Reason.TooNew, e.reason)
    }

    @Test fun `other files are not configurations`() {
        for (text in listOf("", "not json", "[]", """{"format":"other","version":1}""", """{"format":"parley-config"}""")) {
            val e = assertThrows(ConfigFileException::class.java) { ConfigFile.decode(text) }
            assertEquals(text, ConfigFileException.Reason.NotAConfig, e.reason)
        }
    }

    @Test fun `missing selection falls back to the first service`() {
        val text = """{"format":"parley-config","version":1,"translation":{"services":[
            {"id":"x","name":"X","type":"openai-compatible","url":"https://x.example/v1","model":"m","key":"k"}]}}"""
        val decoded = ConfigFile.decode(text)
        assertEquals("x", decoded.translationPresetId)
        assertEquals("https://x.example/v1", decoded.translationUrl)
        assertEquals(listOf(AsrService.Default), decoded.asrServices)
    }

    @Test fun `a version 1 file's single service becomes the list`() {
        val text = """{"format":"parley-config","version":1,"asr":{"service":"gpt-4o-transcribe-non-stream-input",
            "openai":{"key":"oa"}}}"""
        val decoded = ConfigFile.decode(text)
        assertEquals(listOf(AsrService.Gpt4oTranscribeNonStream), decoded.asrServices)
        assertEquals("oa", decoded.openAiKey)
    }

    @Test fun `a version 2 file moves credentials to providers and adds TTS defaults`() {
        val text = """{"format":"parley-config","version":2,"asr":{
            "services":["gpt-4o-transcribe-non-stream-input"],"grace_ms":2500,
            "dashscope":{"region":"Singapore","key":"ds"},
            "openai":{"key":"oa"},
            "volcengine":{"app_id":"app","access_token":"token"},
            "mock":{"speed":"Fast","fault":"NoSpeech"}}}"""
        val decoded = ConfigFile.decode(text)
        assertEquals(listOf(AsrService.Gpt4oTranscribeNonStream), decoded.asrServices)
        assertEquals(2_500L, decoded.asrGraceMs)
        assertEquals(DashScopeRegion.Singapore, decoded.dashScopeRegion)
        assertEquals("ds", decoded.dashScopeKey)
        assertEquals("oa", decoded.openAiKey)
        assertEquals("app", decoded.volcengineAppId)
        assertEquals("token", decoded.volcengineAccessToken)
        assertEquals(TtsService.Default, decoded.ttsService)
        assertFalse(decoded.ttsAutoGenerate)
        assertFalse(decoded.ttsAutoPlayPortrait)
        assertFalse(decoded.ttsAutoPlayFaceToFace)
        assertTrue(decoded.ttsVoices.isEmpty())
    }

    @Test fun `a version 3 file's auto play becomes generating plus playing in each layout`() {
        fun decode(tts: String) = ConfigFile.decode("""{"format":"parley-config","version":3,"tts":$tts}""")
        val both = decode("""{"service":"mock","auto_play":true,"auto_play_face_to_face":true}""")
        assertTrue(both.ttsAutoGenerate)
        assertTrue(both.ttsAutoPlayPortrait)
        assertTrue(both.ttsAutoPlayFaceToFace)
        val portraitOnly = decode("""{"auto_play":true,"auto_play_face_to_face":false}""")
        assertTrue(portraitOnly.ttsAutoGenerate)
        assertTrue(portraitOnly.ttsAutoPlayPortrait)
        assertFalse(portraitOnly.ttsAutoPlayFaceToFace)
        // Face to face used to need the main switch too.
        val off = decode("""{"auto_play":false,"auto_play_face_to_face":true}""")
        assertFalse(off.ttsAutoGenerate)
        assertFalse(off.ttsAutoPlayPortrait)
        assertFalse(off.ttsAutoPlayFaceToFace)
    }

    @Test fun `a version 4 service voice is copied to every language that version offered`() {
        val text = """{"format":"parley-config","version":4,"tts":{"voices":{"cosyvoice-v3-flash":"custom"}}}"""
        val voices = ConfigFile.decode(text).ttsVoices.getValue(TtsService.CosyVoiceV3Flash.id)
        assertEquals(15, voices.size)
        assertTrue(voices.values.all { it == "custom" })
        assertEquals("custom", voices["zh-CN"])
        assertEquals("custom", voices["en"])
    }

    @Test fun `system and unknown TTS services use the current default while null stays off`() {
        fun decode(service: String) = ConfigFile.decode(
            """{"format":"parley-config","version":3,"tts":{"service":$service}}""",
        ).ttsService
        assertEquals(TtsService.Default, decode("\"system\""))
        assertEquals(TtsService.Default, decode("\"removed-service\""))
        assertEquals(null, decode("null"))
    }

    @Test fun `unknown and repeated services are dropped, and none left means the default`() {
        val text = """{"format":"parley-config","version":2,"asr":{"services":
            ["removed-service","doubao-seed-asr-2-0-stream-input","doubao-seed-asr-2-0-stream-input"]}}"""
        assertEquals(listOf(AsrService.DoubaoSeedAsr20Stream), ConfigFile.decode(text).asrServices)
        val none = """{"format":"parley-config","version":2,"asr":{"services":["removed-service"]}}"""
        assertEquals(listOf(AsrService.Default), ConfigFile.decode(none).asrServices)
    }

    @Test fun `the grace period defaults when missing and is kept within bounds`() {
        val missing = """{"format":"parley-config","version":2,"asr":{"services":["mock-stream"]}}"""
        assertEquals(ServiceSettings.DEFAULT_ASR_GRACE_MS, ConfigFile.decode(missing).asrGraceMs)
        val huge = """{"format":"parley-config","version":2,"asr":{"grace_ms":999999}}"""
        assertEquals(ServiceSettings.MAX_ASR_GRACE_MS, ConfigFile.decode(huge).asrGraceMs)
    }

    @Test fun `a version 5 file migrates with late correction enabled by default`() {
        val v5 = """{"format":"parley-config","version":5,"asr":{"services":["fun-asr-realtime-non-stream-input"],"grace_ms":0}}"""
        val decoded = ConfigFile.decode(v5)
        assertEquals(0L, decoded.asrGraceMs)
        assertTrue(decoded.asrLateCorrection)
    }

    @Test fun `a version 0 file is not a configuration`() {
        val e = assertThrows(ConfigFileException::class.java) {
            ConfigFile.decode("""{"format":"parley-config","version":0}""")
        }
        assertEquals(ConfigFileException.Reason.NotAConfig, e.reason)
    }

    @Test fun `the current version writes shared providers and ASR services as a list`() {
        val text = ConfigFile.encode(settings, "1.0")
        assertTrue(text.contains("\"providers\""))
        assertTrue(text.contains("\"services\""))
        assertFalse(text.contains("\"asr\": {\n        \"service\""))
    }
}
