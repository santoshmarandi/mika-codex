package com.wangzan101.mika.voice.model

import com.wangzan101.mika.calls.OpenAiCallProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetiredVoiceModelsTest {
    private val openAi = RetiredVoiceModels.OPENAI_HOST

    @Test
    fun `retired OpenAI ids map to their replacement and everything else stays`() {
        for (old in listOf("gpt-4o-transcribe", "gpt-4o-mini-transcribe", "whisper-1")) {
            assertEquals("gpt-transcribe", RetiredVoiceModels.current(openAi, VoiceCapability.STT, old))
        }
        assertEquals("gpt-realtime-2.1", RetiredVoiceModels.current(openAi, VoiceCapability.REALTIME, "gpt-realtime"))
        assertEquals("gpt-realtime-2.1-mini", RetiredVoiceModels.current(openAi, VoiceCapability.REALTIME, "gpt-realtime-mini"))
        // 不认识的 id、别家主机、没有同接口替代的朗读模型:原样
        assertEquals("my-asr", RetiredVoiceModels.current(openAi, VoiceCapability.STT, "my-asr"))
        assertEquals("whisper-1", RetiredVoiceModels.current("localhost", VoiceCapability.STT, "whisper-1"))
        assertNull(RetiredVoiceModels.replacement(openAi, VoiceCapability.TTS, "gpt-4o-mini-tts"))
        assertNull(RetiredVoiceModels.replacement(openAi, VoiceCapability.TTS, "tts-1"))
    }

    @Test
    fun `realtime url swaps a retired model only on the OpenAI host`() {
        assertEquals("https://api.openai.com/v1/realtime?model=gpt-realtime-2.1",
            OpenAiCallProtocol.url(OpenAiCallProtocol.ENDPOINT, "gpt-realtime").toString())
        assertEquals("https://relay.example.com/v1/realtime?model=gpt-realtime",
            OpenAiCallProtocol.url("wss://relay.example.com/v1/realtime", "gpt-realtime").toString())
    }

    @Test
    fun `catalog load renames retired OpenAI models with their selections and keeps the rest`() {
        val backend = object : VoiceCatalogBackend {
            var value: String? = null
            override fun read() = value
            override fun write(value: String): Boolean { this.value = value; return true }
        }
        val store = VoiceCatalogStore(backend)
        val preset = VoiceService("openai", "OpenAI", VoiceAccount.VoiceOwned("preset:openai"))
        val account = VoiceService("provider:p1", "OpenAI chat", VoiceAccount.ExistingProvider("p1"))
        val relay = VoiceService("provider:p2", "Relay", VoiceAccount.ExistingProvider("p2"))
        listOf(preset, account, relay).forEach(store::upsertService)
        val stt = SttBinding(SttProtocol.AudioTranscriptions, endpoint = "https://api.openai.com/v1")
        store.upsertModel(VoiceModel("openai", "whisper-1", "whisper-1", stt = stt))
        store.upsertModel(VoiceModel("openai", "gpt-4o-mini-transcribe", "gpt-4o-mini-transcribe", stt = stt))
        store.upsertModel(VoiceModel("openai", "gpt-4o-mini-tts", "gpt-4o-mini-tts", tts = TtsBinding(TtsProtocol.OpenAiSpeech)))
        store.upsertModel(VoiceModel("provider:p1", "gpt-4o-transcribe", "My listen", stt = SttBinding(SttProtocol.AudioTranscriptions)))
        store.upsertModel(VoiceModel("provider:p1", "gpt-realtime", "gpt-realtime", realtime = RealtimeBinding(RealtimeProtocol.OpenAiRealtime)))
        store.upsertModel(VoiceModel("provider:p2", "whisper-1", "whisper-1", stt = SttBinding(SttProtocol.AudioTranscriptions)))
        val oldStt = VoiceModelRef("provider:p1", "gpt-4o-transcribe", VoiceCapability.STT)
        val oldRt = VoiceModelRef("provider:p1", "gpt-realtime", VoiceCapability.REALTIME)
        store.setSttSelection(SttSelection.Model(oldStt))
        store.setFallback(VoiceCapability.STT, 0, VoiceModelRef("openai", "whisper-1", VoiceCapability.STT))
        store.setRealtimeSelection(oldRt)
        store.markVerification(oldRt, VoiceVerification.Verified)

        val bases = mapOf("p1" to "https://api.openai.com/v1", "p2" to "https://relay.example.com/v1")
        store.retireModels(bases::get)

        val ids = store.state.value.models.map { it.serviceId to it.id }
        assertEquals(listOf(
            "openai" to "gpt-transcribe", "openai" to "gpt-4o-mini-tts",
            "provider:p1" to "gpt-transcribe", "provider:p1" to "gpt-realtime-2.1",
            "provider:p2" to "whisper-1",
        ), ids)
        assertEquals("My listen", store.state.value.models[2].displayName)
        assertEquals("gpt-transcribe", store.state.value.models[0].displayName)
        val newRt = oldRt.copy(modelId = "gpt-realtime-2.1")
        val s = store.state.value.selections
        assertEquals(SttSelection.Model(oldStt.copy(modelId = "gpt-transcribe")), s.stt)
        assertEquals(listOf(VoiceModelRef("openai", "gpt-transcribe", VoiceCapability.STT)), s.sttFallbacks)
        assertEquals(newRt, s.realtime)
        assertEquals(VoiceVerification.Verified, store.verification(newRt))
        // 存下来了:重新打开还是新 id
        assertEquals(ids, VoiceCatalogStore(backend).state.value.models.map { it.serviceId to it.id })
    }
}
