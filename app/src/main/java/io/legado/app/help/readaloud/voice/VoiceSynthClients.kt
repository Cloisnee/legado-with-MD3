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
        val moss = io.legado.app.data.repository.VoiceSynthPlatforms.resolve(p)?.id == "moss_vd"
        val bucket = if (moss) "moss:single" else p.id
        val n = if (moss) 1 else p.maxConcurrency.coerceIn(1, 8)
        val sem = slots.compute(bucket) { _, old ->
            if (old == null || (old.first != n && old.second.availablePermits == old.first)) n to Semaphore(n) else old
        }!!.second
        return sem.withPermit { block() }
    }
}

class VoiceSynthClients(private val cloud: CloudVoiceDeletes? = null) {
    private val limiter = VoiceSynthLimiter()
    suspend fun synthesize(ref: ModelRef, text: String, emotion: String, instruction: String,
        audio: ByteArray?, transcript: String, cloudId: String, timeout: Long): ByteArray = limiter.limited(ref.provider) {
        ref.operation("人声合成") { target, endpoint ->
            val model = ref.model.modelId
            val directive = instruction.trim().ifBlank { if (emotion.isBlank() || emotion == "平静") "" else "语气呈现${emotion}情绪" }
            val custom = target.user?.takeIf { it.version == 2 }
            val clip = if (target.cloud && cloudId.isNotBlank() && custom != null) {
                VoiceTemplateClient(endpoint, model, timeout).synthesize(text, emotion, instruction, cloudId)
            } else if (target.id == "moss_vd" && cloudId.isNotBlank()) {
                val speechModel = if (model.startsWith("moss-voice-design")) "moss-tts-2.0-flash-preview" else model
                val payload = json("model" to speechModel, "input" to text, "voice_id" to cloudId,
                    "language" to "Chinese", "response_format" to "mp3", "delivery_method" to "audio")
                VoiceHttp.fetch(endpoint.request("/audio/speech").jsonPost(payload), timeout).raw()
            } else if (target.id == "dashscope_vd" && cloudId.isNotBlank()) {
                val input = json("voice" to cloudId, "text" to text, "format" to "mp3", "sample_rate" to 24000)
                if (directive.isNotBlank()) input.put("instruction", boundedInstruction(directive))
                val result = VoiceHttp.fetch(endpoint.request("/services/audio/tts/SpeechSynthesizer")
                    .jsonPost(json("model" to model, "input" to input)), timeout)
                VoiceHttp.unpack(result,"auto",listOf("/output/audio/data", "/output/audio/url"),timeout,text)
            } else {
                if (endpoint.kind != "voice_clone" || cloudId.isNotBlank() || audio == null ||
                    (transcript.isBlank() && custom == null))
                    throw VoiceFailure("没有可用的参考音与逐字稿，或克隆协议不匹配")
                val sample = VoiceHttp.checked(audio)
                when (target.id) {
                    "fish_vc" -> {
                        val payload = MinimalMsgpackEncoder.encode(mapOf("text" to fishLine(text, directive),
                            "references" to listOf(mapOf("audio" to audio, "text" to transcript)), "format" to "mp3"))
                        VoiceHttp.fetch(endpoint.request("/tts").header("model",model).header("Accept","audio/mpeg")
                            .post(payload.toRequestBody("application/msgpack".toMediaType())),timeout).raw()
                    }
                    "fish_compat" -> {
                        val sampleRef = json("audio" to java.util.Base64.getEncoder().encodeToString(audio), "text" to transcript)
                        val options = json("fish-audio" to json("references" to org.json.JSONArray().put(sampleRef)))
                        val body = json("model" to model, "input" to fishLine(text, directive), "response_format" to "mp3", "provider" to json("options" to options))
                        VoiceHttp.fetch(endpoint.request("/audio/speech").jsonPost(body), timeout).raw()
                    }
                    "mimo_vc" -> VoiceHttp.mimo(endpoint,model,text,directive,sample,timeout,EchoPolicy.LINE_ECHO)
                    else -> if (custom == null) {
                        VoiceHttp.execute(requireNotNull(target.user),endpoint,model,text,instruction,emotion,sample,transcript,timeout)
                    } else {
                        val client = VoiceTemplateClient(endpoint, model, timeout)
                        if (custom.enrolls) {
                            requireNotNull(cloud).clones.use(endpoint, model, audio, { client.enroll(sample, transcript) }) { id ->
                                client.synthesize(text, emotion, instruction, id)
                            }
                        } else client.synthesize(text, emotion, instruction, sample = sample, transcript = transcript)
                    }
                }
            }
            if (clip.ext != "mp3") throw VoiceFailure("逐句需 MP3，请检查平台返回格式", invalid = true)
            clip.bytes
        }
    }
}

internal fun boundedInstruction(value: String): String = buildString {
    var units = 0
    var at = 0
    while (at < value.length) {
        val cp = value.codePointAt(at)
        units += if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) 2 else 1
        if (units > 100) break
        appendCodePoint(cp)
        at += Character.charCount(cp)
    }
}

internal fun fishLine(text: String, instruction: String): String {
    val clean = instruction.filterNot { it in "[]［］【】<>" || it.isISOControl() }.trim()
    return if (clean.isEmpty()) text else "[$clean] $text"
}
