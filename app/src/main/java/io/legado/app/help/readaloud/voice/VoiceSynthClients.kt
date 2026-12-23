package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.AiProvider
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** 设计和合成各持一个限流器。不同服务商互不占用许可。 */
internal class VoiceSynthLimiter {
    private val slots = ConcurrentHashMap<String, Pair<Int, Semaphore>>()
    suspend fun <T> limited(p: AiProvider, block: suspend () -> T): T {
        val n = p.maxConcurrency.coerceIn(1, 8)
        val sem = slots.compute(p.id) { _, old ->
            if (old == null || (old.first != n && old.second.availablePermits == old.first)) n to Semaphore(n) else old
        }!!.second
        return sem.withPermit { block() }
    }
}

class VoiceSynthClients {
    private val limiter = VoiceSynthLimiter()
    suspend fun synthesize(ref: ModelRef, text: String, emotion: String, instruction: String,
        audio: ByteArray?, transcript: String, cloudId: String, timeout: Long): ByteArray = limiter.limited(ref.provider) {
        val directive = instruction.trim().ifBlank { if (emotion.isBlank() || emotion == "平静") "" else "语气呈现${emotion}情绪" }
        val p = ref.provider
        val result = when {
            cloudId.isNotBlank() -> {
                require(p.platform == "dashscope_vd")
                val input = json("voice" to cloudId, "text" to text)
                if (directive.isNotBlank()) input.put("instructions", directive)
                val body = json("model" to ref.model.modelId, "input" to input, "parameters" to json("format" to "mp3"))
                val raw = VoiceHttp.fetch(p.request("/services/aigc/multimodal-generation/generation").jsonPost(body), timeout)
                if (raw.firstOrNull() != '{'.code.toByte()) raw else {
                    val out = JSONObject(raw.decodeToString()).getJSONObject("output").getJSONObject("audio")
                    if (out.optString("data").isNotBlank()) VoiceHttp.decode(out.getString("data")) else {
                        val download = Request.Builder().url(out.getString("url"))
                        require(download.build().url.isHttps)
                        VoiceHttp.fetch(download, timeout) // 临时 URL 不携带平台凭据
                    }
                }
            }
            p.platform == "fish_vc" -> {
                val final = if (directive.isBlank()) text else "[$directive] $text"
                val payload = MinimalMsgpackEncoder.encode(mapOf("text" to final,
                    "references" to listOf(mapOf("audio" to requireNotNull(audio), "text" to transcript)),
                    "format" to "mp3", "latency" to "balanced"))
                VoiceHttp.fetch(p.request("/tts").header("model", ref.model.modelId).header("Accept", "audio/mpeg")
                    .post(payload.toRequestBody("application/msgpack".toMediaType())), timeout)
            }
            else -> VoiceHttp.mimo(ref, text, directive, requireNotNull(audio), timeout)
        }
        require(result.isNotEmpty()) { "平台返回空音频" }
        result
    }
}
