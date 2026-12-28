package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.VoiceSynthPlatforms
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import io.legado.app.help.readaloud.analysis.FailureKind
import io.legado.app.help.readaloud.analysis.ModelErrors
import kotlinx.coroutines.delay
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val SAMPLE = "清晨的风吹过窗前，远处的街道渐渐热闹起来。等你准备好了，我们就一起出发吧。"
internal const val SHORT_SAMPLE = "雨已经停了，窗外的树叶还挂着水珠。我们沿着这条小路慢慢走回去吧。"
internal fun sampleFor(limit: Int) = listOf(SAMPLE, SHORT_SAMPLE).firstOrNull { it.length <= limit }
    ?: throw VoiceFailure("样文超过平台限制，请更换模型")

data class VoiceDesignResult(val audioBytes: ByteArray, val cloudVoiceId: String, val refTranscript: String)

class VoiceDesignClients {
    private fun JSONObject.verifyOwner(expected: String) {
        if (has("voice_id") && opt("voice_id") != expected) throw VoiceFailure("云端声线回执与请求不符")
    }

    private fun JSONObject.checkResult(step: String, receipt: JSONObject) {
        if (!isNull("error") && opt("error") != false && optString("error") !in setOf("", "{}", "[]") ||
            has("success") && opt("success") != true ||
            has("code") && optString("code").uppercase() !in setOf("0", "200", "OK", "SUCCESS")) {
            val detail = JSONObject(toString())
            if (detail.isNull("request_id")) detail.put("request_id", receipt.opt("request_id") ?: receipt.opt("requestId"))
            val body = detail.toString()
            throw VoiceFailure(ModelErrors.describe(step, 200, body), 200, ModelErrors.businessKind(body) == FailureKind.RESPONSE)
        }
    }

    internal suspend fun design(ref: ModelRef, prompt: String, existing: String? = null,
        saveToCloud: Boolean = false, download: suspend (okhttp3.Request, Long) -> VoiceHttp.Reply = VoiceHttp::download,
        beforeCreate: suspend () -> Unit = {}, onPreview: suspend (String, ByteArray) -> Unit = { _, _ -> },
        created: suspend (String) -> Unit = {}): VoiceDesignResult = ref.operation("声音设计") { target,p ->
        if (p.kind != "voice_design" || prompt.isBlank()) throw VoiceFailure("未填写声音设计词或类别不匹配")
        val timeout = ref.model.timeoutMs
        val model = ref.model.modelId
        val limit = target.user?.design?.get("sampleLimit")?.jsonPrimitive?.int
        val text = sampleFor(limit ?: when (target.id) { "fish_vd" -> 150; "moss_vd" -> 300; else -> 200 })
        if (target.user?.version == 2) return@operation VoiceTemplateClient(p, model, timeout)
            .design(prompt, text, existing, saveToCloud, beforeCreate, created, onPreview)
        val bytes = when (target.id) {
            "dashscope_vd" -> {
                if (prompt.codePointCount(0,prompt.length) > 500) throw VoiceFailure("百炼设计词超过 500 字")
                var audio = byteArrayOf()
                val id = existing ?: run {
                    val input = json("action" to "create_voice", "target_model" to model, "voice_prompt" to prompt,
                        "preview_text" to text, "prefix" to "ra" + UUID.randomUUID().toString().take(8), "language_hints" to JSONArray().put("zh"))
                    val body = json("model" to "voice-enrollment", "input" to input,
                        "parameters" to json("sample_rate" to 24000, "response_format" to "mp3"))
                    beforeCreate()
                    val receipt = VoiceHttp.fetch(p.request(CUSTOMIZE).jsonPost(body), timeout, stepName = "创建 POST").document()
                    val out = receipt.getJSONObject("output")
                    val slot = (out.opt("voice_id") as? String)?.takeIf { it.isNotBlank() } ?: throw VoiceFailure("未返回云端声线编号")
                    receipt.verifyOwner(slot)
                    created(slot)
                    out.checkResult("创建 POST", receipt)
                    out.optJSONObject("preview_audio")?.let { item ->
                        item.verifyOwner(slot)
                        if (item.has("transcript") && item.optString("transcript") != text) throw VoiceFailure("逐字稿不一致")
                        val data = item.optString("data").orEmpty()
                        if (data.isNotBlank()) {
                            audio = VoiceHttp.checked(VoiceHttp.decode(data)).bytes
                            onPreview(slot, audio)
                        }
                    }
                    slot
                }
                var wait = 500L
                while (true) {
                    val receipt = VoiceHttp.fetch(p.enroll(json("action" to "query_voice", "voice_id" to id)), timeout,
                        stepName = "查询 POST").document()
                    receipt.verifyOwner(id)
                    val out = receipt.getJSONObject("output")
                    out.verifyOwner(id)
                    // Only a definite deployment result for this slot can retire it. An
                    // HTTP or business refusal of the query is not a deployment result.
                    if (out.optString("status").uppercase() in setOf("FAILED", "CANCELED", "CANCELLED", "DEPLOY_FAILED")) {
                        throw VoiceFailure("查询 POST · HTTP 200 · 声线部署失败", 200, deploymentFailed = true)
                    }
                    out.checkResult("查询 POST", receipt)
                    out.optJSONObject("preview_audio")?.verifyOwner(id)
                    when (out.optString("status")) {
                        "OK" -> {
                            val item = out.optJSONObject("preview_audio")
                            if (audio.isEmpty() && item != null && item.optString("data").isNotBlank()) {
                                if (item.has("transcript") && item.optString("transcript") != text) throw VoiceFailure("逐字稿不一致", invalid = true)
                                audio = VoiceHttp.checked(VoiceHttp.decode(item.getString("data"))).bytes
                                onPreview(id, audio)
                            }
                            break
                        }
                        "DEPLOYING" -> { delay(wait); wait = (wait*2).coerceAtMost(8000) }
                        else -> throw VoiceFailure("声线未部署，请检查平台状态")
                    }
                }
                return@operation VoiceDesignResult(audio,id,if (audio.isEmpty()) "" else text)
            }
            "moss_vd" -> {
                if (existing != null) return@operation VoiceDesignResult(byteArrayOf(), existing, text)
                val payload = json("model" to model, "input" to text, "instruction" to prompt,
                    "delivery_method" to if (saveToCloud) "url" else "audio", "response_format" to "mp3", "sample_rate" to 48000)
                if (saveToCloud) { payload.put("create_voice", true); beforeCreate() }
                val reply = VoiceHttp.fetch(p.request("/audio/voice/generations").jsonPost(payload),timeout,stepName = "设计 POST")
                if (saveToCloud) {
                    val body = reply.document()
                    val slot = ((body.opt("voice_id") ?: body.optJSONObject("data")?.opt("voice_id")) as? String)
                        ?.takeIf(String::isNotBlank) ?: throw VoiceFailure("未返回云端声线编号")
                    body.optJSONObject("data")?.verifyOwner(slot)
                    created(slot)
                    val clip = VoiceHttp.unpack(reply, "audio_url", listOf("/url", "/data/url", "/audio_url"), timeout, text, download = download)
                    require(clip.ext == "mp3")
                    onPreview(slot, clip.bytes)
                    return@operation VoiceDesignResult(clip.bytes, slot, text)
                }
                val clip = reply.raw()
                require(clip.ext == "mp3"); clip.bytes
            }
            "fish_vd" -> {
                require(prompt.codePointCount(0,prompt.length) <= 2000)
                val body = json("instruction" to prompt,"reference_text" to text,"language" to "zh","n" to 1)
                val response = VoiceHttp.fetch(p.request("/voice-design").header("model",model).jsonPost(body),timeout,stepName = "设计 POST").document()
                val a = response.getJSONArray("candidates")
                (0 until a.length()).mapNotNull { i ->
                    val item = a.optJSONObject(i) ?: return@mapNotNull null
                    if (listOf("transcript","reference_text").any { item.has(it) && item.optString(it) != text }) return@mapNotNull null
                    runCatching { VoiceHttp.checked(VoiceHttp.decode(item.getString("audio_base64")),"audio/wav") }.getOrNull()
                }.minByOrNull { maxOf(8-it.seconds, it.seconds-10,0.0) }?.bytes ?: throw VoiceFailure("没有与样文匹配的 WAV 候选", invalid = true)
            }
            "mimo_vd" -> VoiceHttp.mimo(p,model,text,prompt,null,timeout,EchoPolicy.STRICT).bytes
            else -> VoiceHttp.execute(requireNotNull(target.user),p,model,text,prompt,"",null,"",timeout).bytes
        }
        VoiceDesignResult(bytes,"",text)
    }
    suspend fun delete(p: AiProvider, id: String, model: String = "") {
        val t = VoiceSynthPlatforms.resolve(p)?.takeIf { it.supportsCloudDelete } ?: throw VoiceFailure("原云端平台不可用")
        if (t.user != null) return VoiceTemplateClient(p.copy(baseUrl = t.base), model, 0).delete(id)
        val request = p.copy(baseUrl = t.base).enroll(json("action" to "delete_voice", "voice_id" to id))
        val response = VoiceHttp.fetch(request, 0, deleteId = id, stepName = "删除 POST").document()
        val output = response.optJSONObject("output")
        if (response.has("output") && output == null) throw VoiceFailure("平台未确认删除")
        val replies = listOfNotNull(response, output)
        for (part in replies) {
            part.verifyOwner(id)
            part.checkResult("删除 POST", response)
            if (part.has("status") && part.optString("status").uppercase() !in setOf("OK", "SUCCESS", "SUCCEEDED", "DELETED"))
                throw VoiceFailure("平台未确认删除")
        }
        if (replies.none { it.opt("success") == true || it.optString("status").equals("DELETED", true) })
            throw VoiceFailure("平台未确认删除")
    }
}
