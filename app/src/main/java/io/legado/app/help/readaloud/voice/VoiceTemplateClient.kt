package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.hasResult
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.UUID

private fun JsonObject.string(key: String, default: String = "") = get(key)?.jsonPrimitive?.content ?: default
private fun JsonElement.pointer(path: String): JsonElement? {
    var current = this
    for (part in path.split('/').drop(1)) {
        val key = part.replace("~1", "/").replace("~0", "~")
        current = when (val node = current) {
            is JsonObject -> node[key]
            is JsonArray -> key.toIntOrNull()?.takeIf { it.toString() == key && it >= 0 }?.let(node::getOrNull)
            else -> null
        } ?: return null
    }
    return current
}

/** One immutable protocol/account per operation. Only validated slots can issue a request. */
internal class VoiceTemplateClient(private val p: AiProvider, private val model: String, private val timeout: Long) {
    private val t = requireNotNull(p.voiceTemplate)
    private val defaults = mapOf("model" to model, "language" to "zh", "voiceName" to "ra_" + UUID.randomUUID().toString().take(8))

    private fun bind(node: JsonElement, values: Map<String, String>): JsonElement? = when (node) {
        is JsonObject -> if ("\$var" in node) {
            val key = node.string("\$var")
            val value = values[key].orEmpty()
            if (value.isEmpty() && node["\$omitIfEmpty"] == JsonPrimitive(true)) null else {
                if (key == "refTranscript" && value.isBlank()) throw VoiceFailure("此克隆模板需要参考音逐字稿")
                JsonPrimitive(value)
            }
        } else buildJsonObject { node.forEach { (key, child) -> bind(child, values)?.let { put(key, it) } } }
        is JsonArray -> JsonArray(node.mapNotNull { bind(it, values) })
        else -> node
    }

    private fun request(step: JsonObject, values: Map<String, String>, audio: VoiceRefAudioProcessor.Clip?): Request.Builder {
        fun value(node: JsonElement) = bind(node, values)?.jsonPrimitive?.content
        val path = step.string("path")
        val base = p.baseUrl.trimEnd('/').toHttpUrl()
        val segments = path.drop(1).split('/')
        // Do not double a /v1 already supplied in the provider's base URL.
        val skip = if (segments.first().matches(Regex("v[0-9]+")) && base.pathSegments.last() == segments.first()) 1 else 0
        val url = base.newBuilder()
        segments.drop(skip).forEach { part ->
            val segment = if (part.startsWith('{')) values.getValue(part.drop(1).dropLast(1)) else part
            require(segment.isNotBlank() && segment != "." && segment != ".." && segment.none(Char::isISOControl))
            url.addPathSegment(segment)
        }
        step["query"]?.jsonObject?.forEach { (key, item) -> value(item)?.let { url.addQueryParameter(key, it) } }
        val req = Request.Builder().url(url.build())
        step["headers"]?.jsonObject?.forEach { (key, item) -> value(item)?.let {
            require(it.length in 1..256 && it.all { c -> c.code in 32..126 })
            req.header(key, it)
        } }
        t.authHeader?.let { header ->
            require(p.apiKey.isNotBlank() && p.apiKey.all { it.code in 32..126 })
            req.header(header, t.authPrefix + p.apiKey)
        }
        val method = step.string("method", "GET")
        val body = when (step.string("bodyType", if ("body" in step) "json" else "none")) {
            "json" -> requireNotNull(bind(step.getValue("body"), values)).toString().toRequestBody("application/json".toMediaType())
            "multipart" -> MultipartBody.Builder().setType(MultipartBody.FORM).apply {
                for (part in step.getValue("parts").jsonArray.map { it.jsonObject }) {
                    val key = part.string("name")
                    if (part.string("kind") == "file") {
                        val clip = requireNotNull(audio)
                        val filename = part.string("filename", "ref.{refExt}").replace("{refExt}", clip.ext)
                        val mime = part["contentType"]?.let(::value) ?: clip.mime
                        addFormDataPart(key, filename, clip.bytes.toRequestBody(mime.toMediaType()))
                    } else value(part.getValue("value"))?.let { addFormDataPart(key, it) }
                }
            }.build()
            else -> if (method == "POST" || method == "PUT") ByteArray(0).toRequestBody() else null
        }
        return req.method(method, body)
    }

    private data class Result(val reply: VoiceHttp.Reply, val spec: JsonObject, val ids: Map<String, String>) {
        val mode = spec.string("mode", "auto")
        val paths = spec["paths"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        val hasAudio get() = mode !in setOf("empty", "json") || paths.isNotEmpty()
        fun id(key: String) = ids[key] ?: throw VoiceFailure("未返回 $key，无法继续")
        suspend fun audio(timeout: Long, text: String, echo: EchoPolicy = EchoPolicy.STRICT) =
            VoiceHttp.unpack(reply, if (mode == "json") "auto" else mode, paths, timeout, text, echo = echo)
    }

    private suspend fun execute(step: JsonObject, vars: Map<String, String> = emptyMap(),
        audio: VoiceRefAudioProcessor.Clip? = null, label: String): Result {
        val values = defaults + vars
        val ids = mutableMapOf<String, String>()
        fun collect(root: JsonElement, spec: JsonObject) {
            for (key in listOf("previewId", "voiceId", "taskId")) {
                val path = spec["${key}Path"]?.jsonPrimitive?.content ?: continue
                val leaf = root.pointer(path) as? JsonPrimitive
                val id = leaf?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
                    ?: throw VoiceFailure("$label 未返回有效 $key")
                if (ids.put(key, id)?.let { it != id } == true) throw VoiceFailure("$label 声线回执不一致")
            }
        }
        suspend fun fetch(spec: JsonObject) = VoiceHttp.fetch(request(spec, values + ids, audio), timeout,
            stepName = "$label ${spec.string("method", "GET")}")
        val initial = fetch(step)
        val spec = step["response"]?.jsonObject ?: JsonObject(emptyMap())
        val poll = step["poll"]?.jsonObject
        if (poll == null) {
            if (step === t.deleteVoice && initial.bytes.isEmpty() && "voiceIdPath" !in spec) return Result(initial, spec, ids)
            if (spec.string("mode") == "json" || spec.keys.any { it.endsWith("IdPath") }) collect(initial.parsed(), spec)
            if (spec.string("mode") == "empty" && initial.bytes.isNotEmpty()) initial.parsed()
            return Result(initial, spec, ids)
        }
        collect(initial.parsed(polling = true), spec)
        val final = poll.getValue("response").jsonObject
        repeat(poll["maxAttempts"]?.jsonPrimitive?.int ?: 30) {
            delay(poll["intervalMs"]?.jsonPrimitive?.long ?: 1000L)
            val reply = fetch(poll)
            val root = reply.parsed(polling = true)
            val status = root.pointer(poll.string("statusPath")) ?: throw VoiceFailure("$label 无轮询状态")
            if (status in poll.getValue("failValues").jsonArray) throw VoiceFailure("$label 远端任务失败")
            if (status in poll.getValue("doneValues").jsonArray) {
                collect(root, final)
                return Result(reply, final, ids)
            }
        }
        throw VoiceFailure("$label 轮询次数已用尽，未重复提交")
    }

    suspend fun models(): List<String> {
        val spec = requireNotNull(t.models) { "当前自定义模板未配置 models 拉取端点，请手动填写模型 ID" }
        val root = execute(spec, label = "拉模型").reply.parsed()
        val items = root.pointer(spec.string("itemsPath", "/data")) as? JsonArray ?: throw VoiceFailure("模型列表路径不匹配")
        val field = spec.string("idField", "id")
        return items.mapNotNull { ((it as? JsonObject)?.get(field) as? JsonPrimitive)?.takeIf { v -> v.isString }
            ?.content?.trim()?.takeIf(String::isNotBlank) }.distinct()
    }
    suspend fun probe() {
        val result = execute(requireNotNull(t.probeStep), label = "探测")
        if (t.version == 1) result.reply.document()
        else if (result.mode !in setOf("json", "empty") && result.reply.bytes.isNotEmpty()) result.reply.parsed()
    }
    suspend fun delete(id: String) {
        val result = execute(requireNotNull(t.deleteVoice), mapOf("voiceId" to id), label = "清槽")
        if (result.reply.bytes.isEmpty()) return
        val receipt = result.reply.parsed() as? JsonObject ?: throw VoiceFailure("平台未确认删除")
        if (receipt["status"]?.jsonPrimitive?.content?.uppercase() in setOf("DENIED", "REJECTED", "CANCELED", "CANCELLED"))
            throw VoiceFailure("平台未确认删除")
        if (receipt["voice_id"]?.let { it != JsonPrimitive(id) } == true || receipt["deleted"] == JsonPrimitive(false) ||
            result.ids["voiceId"]?.let { it != id } == true) throw VoiceFailure("清槽回执不匹配")
    }
    suspend fun design(prompt: String, text: String, existing: String?, saveToCloud: Boolean,
        beforeCreate: suspend () -> Unit, created: suspend (String) -> Unit,
        onPreview: suspend (String, ByteArray) -> Unit): VoiceDesignResult {
        val d = requireNotNull(t.design)
        require(prompt.codePointCount(0, prompt.length) <= (d["promptLimit"]?.jsonPrimitive?.int ?: 4000))
        val create = d.getValue("create").jsonObject
        val save = d["save"]?.jsonObject
        val fetch = d["fetchAudio"]?.jsonObject
        val vars = mutableMapOf("instruction" to prompt, "text" to text)
        var id = existing.orEmpty()
        var sample: VoiceRefAudioProcessor.Clip? = null
        suspend fun record(result: Result) {
            vars.putAll(result.ids)
            result.ids["voiceId"]?.let { slot ->
                if (id.isNotBlank() && id != slot) throw VoiceFailure("云端声线回执不一致")
                id = slot
                created(slot)
            }
        }
        if (existing == null) {
            if (create.hasResult("voiceIdPath")) beforeCreate()
            val preview = execute(create, vars, label = "设计")
            record(preview)
            if (preview.hasAudio) sample = preview.audio(timeout, text)
            if (save != null && (saveToCloud || sample == null && (fetch == null || "{voiceId}" in fetch.string("path")))) {
                if (save.hasResult("voiceIdPath")) beforeCreate()
                val saved = execute(save, vars, label = "保存")
                record(saved)
                if (sample == null && saved.hasAudio) sample = saved.audio(timeout, text)
            }
        } else vars["voiceId"] = existing
        if (sample == null && fetch != null && (existing == null || "{previewId}" !in fetch.string("path"))) {
            sample = execute(fetch, vars, label = "下载试听").audio(timeout, text)
        }
        if (saveToCloud && id.isBlank()) throw VoiceFailure("未返回云端声线编号")
        val bytes = sample?.bytes ?: byteArrayOf()
        if (id.isNotBlank() && bytes.isNotEmpty()) onPreview(id, bytes)
        return VoiceDesignResult(bytes, id, text)
    }

    private fun reference(clip: VoiceRefAudioProcessor.Clip, transcript: String, step: JsonObject): Map<String, String> = buildMap {
        put("refMime", clip.mime); put("refExt", clip.ext); put("refTranscript", transcript)
        if (step.uses("refBase64") || step.uses("refDataUrl")) {
            val encoded = Base64.getEncoder().encodeToString(clip.bytes)
            put("refBase64", encoded); put("refDataUrl", "data:${clip.mime};base64,$encoded")
        }
    }
    suspend fun enroll(clip: VoiceRefAudioProcessor.Clip, transcript: String): String {
        val c = requireNotNull(t.clone)
        val req = c.getValue("request").jsonObject
        val preview = execute(req, reference(clip, transcript, req), clip, "注册")
        val result = c["save"]?.let {
            try { execute(it.jsonObject, preview.ids, label = "保存克隆") }
            catch (e: VoiceFailure) { throw VoiceFailure("已上传参考音，${e.voiceReason()}，已阻止重复注册") }
        } ?: preview
        return result.id("voiceId")
    }
    suspend fun synthesize(text: String, emotion: String, instruction: String, id: String = "",
        sample: VoiceRefAudioProcessor.Clip? = null, transcript: String = ""): VoiceRefAudioProcessor.Clip {
        val step = if (id.isNotBlank()) requireNotNull(t.synthCloud) else requireNotNull(t.clone).getValue("request").jsonObject
        val vars = mapOf("text" to text, "instruction" to instruction, "emotion" to emotion, "voiceId" to id) +
            (sample?.let { reference(it, transcript, step) } ?: emptyMap())
        return execute(step, vars, sample, "逐句").audio(timeout, text, EchoPolicy.LINE_ECHO)
    }
}

internal fun JsonElement.uses(variable: String): Boolean = when (this) {
    is JsonObject -> this["\$var"] == JsonPrimitive(variable) || values.any { it.uses(variable) }
    is JsonArray -> any { it.uses(variable) }
    else -> false
}
