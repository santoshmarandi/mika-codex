package com.wangzan101.mika.voice.model

import java.net.URI

/**
 * 服务商已宣布下线的语音模型:旧 id → 同一接口上的官方替代 id,按请求的主机和能力分开。
 *
 * 用在两处:语音目录加载时把存着的旧 id 一次换掉([VoiceCatalogStore.retireModels]);发请求前再按这张表换一遍
 * (转写、实时通话),兜住还没进目录的旧配置。以后再有模型下线往 [table] 里续加。
 * 没有同接口替代的不进表(OpenAI 的 /v1/audio/speech 朗读模型 gpt-4o-mini-tts、tts-1、tts-1-hd:
 * 官方替代 gpt-realtime-2.1-mini 不走这个接口)。
 */
object RetiredVoiceModels {
    data class Retirement(val host: String, val capability: VoiceCapability, val from: String, val to: String)

    const val OPENAI_HOST = "api.openai.com"

    /** 来源:https://platform.openai.com/docs/deprecations */
    val table: List<Retirement> = buildList {
        // 2027-02-26 下线;gpt-live-transcribe 是独立的实时转写会话,Mika 的整段上传走 gpt-transcribe
        listOf("gpt-4o-transcribe", "gpt-4o-mini-transcribe", "gpt-4o-mini-transcribe-2025-12-15", "whisper-1").forEach {
            add(Retirement(OPENAI_HOST, VoiceCapability.STT, it, "gpt-transcribe"))
        }
        // 2027-01-20 下线
        listOf("gpt-realtime", "gpt-realtime-2025-08-28").forEach {
            add(Retirement(OPENAI_HOST, VoiceCapability.REALTIME, it, "gpt-realtime-2.1"))
        }
        listOf("gpt-realtime-mini", "gpt-realtime-mini-2025-12-15", "gpt-realtime-mini-2025-10-06").forEach {
            add(Retirement(OPENAI_HOST, VoiceCapability.REALTIME, it, "gpt-realtime-2.1-mini"))
        }
    }

    /** [id] 在 [host] 上做 [capability] 已下线时的替代 id;不在表里返回 null。 */
    fun replacement(host: String?, capability: VoiceCapability, id: String): String? {
        if (host == null) return null
        return table.firstOrNull { it.capability == capability && it.from == id && it.host.equals(host, ignoreCase = true) }?.to
    }

    /** 表里有没有这个 id(不看主机);用来省掉不相干模型的主机查询。 */
    fun listed(capability: VoiceCapability, id: String): Boolean = table.any { it.capability == capability && it.from == id }

    /** 下线了换成替代 id,否则原样。 */
    fun current(host: String?, capability: VoiceCapability, id: String): String = replacement(host, capability, id) ?: id

    /** 接口地址(https / wss 都行)的主机;解析不了返回 null。 */
    fun hostOf(url: String): String? = runCatching { URI(url.trim()).host }.getOrNull()
}
