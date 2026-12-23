package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.readCancellable
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val SAMPLE = "山雨欲来，风过竹林，石阶上落满枯叶。此事既已定下，便不必多言，且静观其变，看看他们究竟想做什么。"
internal const val CUSTOMIZE = "/services/audio/tts/customization"
internal fun json(vararg items: Pair<String, Any>) = JSONObject().apply { items.forEach { (k,v) -> put(k,v) } }
internal fun AiProvider.request(path: String) = Request.Builder().url(baseUrl.trim().trimEnd('/') + path)
    .header("Authorization", "Bearer $apiKey")
internal fun Request.Builder.jsonPost(payload: JSONObject) = post(payload.toString().toRequestBody("application/json".toMediaType()))
internal object VoiceHttp {
    private val client by lazy { OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build() }
    suspend fun fetch(req: Request.Builder, timeout: Long, deleting: Boolean = false): ByteArray =
        client.newBuilder().readTimeout(timeout, TimeUnit.MILLISECONDS).build().newCall(req.build()).readCancellable { res ->
            if (deleting && res.code == 404) return@readCancellable byteArrayOf()
            check(res.isSuccessful) { "人声平台 HTTP ${res.code}" }
            res.body.bytes()
        }
    suspend fun mimo(ref: ModelRef, text: String, directive: String, audio: ByteArray?, timeout: Long): ByteArray {
        val messages = JSONArray()
        if (directive.isNotBlank()) messages.put(json("role" to "user", "content" to directive))
        messages.put(json("role" to "assistant", "content" to text))
        val options = json("format" to "mp3")
        if (audio != null) options.put("voice", "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(audio))
        val body = json("model" to ref.model.modelId, "messages" to messages, "stream" to false, "audio" to options)
        val raw = fetch(ref.provider.request("/chat/completions").jsonPost(body), timeout)
        return decode(JSONObject(raw.decodeToString()).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getJSONObject("audio").getString("data"))
    }
    fun decode(data: String) = Base64.getDecoder().decode(data.substringAfter("base64,"))
}

data class VoiceDesignResult(val audioBytes: ByteArray, val cloudVoiceId: String = "", val refTranscript: String = SAMPLE)

class VoiceDesignClients {
    suspend fun design(ref: ModelRef, prompt: String): VoiceDesignResult {
        val p = ref.provider
        val timeout = ref.model.timeoutMs
        return when (p.platform) {
            "dashscope_vd" -> {
                val input = json("action" to "create", "target_model" to ref.model.modelId, "voice_prompt" to prompt,
                    "preview_text" to SAMPLE, "preferred_name" to "ra" + UUID.randomUUID().toString().take(8), "language" to "zh")
                val body = json("model" to "qwen-voice-design", "input" to input,
                    "parameters" to json("sample_rate" to 24000, "response_format" to "mp3"))
                val raw = VoiceHttp.fetch(p.request(CUSTOMIZE).jsonPost(body), timeout)
                val out = JSONObject(raw.decodeToString()).getJSONObject("output")
                val audio = out.optJSONObject("preview_audio")?.optString("data").orEmpty()
                VoiceDesignResult(runCatching { VoiceHttp.decode(audio) }.getOrDefault(byteArrayOf()), out.getString("voice"))
            }
            "fish_vd" -> {
                val body = json("model" to ref.model.modelId, "prompt" to prompt, "text" to SAMPLE, "format" to "mp3")
                val raw = VoiceHttp.fetch(p.request("/voice-design").jsonPost(body), timeout)
                if (raw.firstOrNull() == '{'.code.toByte()) {
                    val obj = JSONObject(raw.decodeToString())
                    val audio = obj.optJSONObject("audio")?.optString("data") ?: obj.optString("audio")
                    VoiceDesignResult(VoiceHttp.decode(audio), obj.optString("reference_id"))
                } else VoiceDesignResult(raw)
            }
            else -> VoiceDesignResult(VoiceHttp.mimo(ref, SAMPLE, prompt, null, timeout))
        }
    }
    suspend fun delete(p: AiProvider, id: String) {
        val request = when (p.platform) {
            "dashscope_vd" -> p.request(CUSTOMIZE).jsonPost(json("model" to "qwen-voice-design",
                "input" to json("action" to "delete", "voice" to id)))
            "fish_vd" -> {
                require(id.matches(Regex("[A-Za-z0-9_-]+")))
                p.request("/model/$id").delete()
            }
            else -> error("无法识别的云端音色平台")
        }
        val raw = VoiceHttp.fetch(request, 15000, deleting = true)
        if (raw.isNotEmpty()) {
            val out = JSONObject(raw.decodeToString())
            check(!out.has("error") && out.optString("code") in listOf("", "200", "Success", "0"))
        }
    }
}
