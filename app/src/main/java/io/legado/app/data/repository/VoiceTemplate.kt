package io.legado.app.data.repository

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** Immutable, validated JSON tree. No URI, credential, script, or second substitution pass. */
@ConsistentCopyVisibility
data class VoiceTemplate private constructor(val source: String, private val root: JsonObject) {
    val id = root.text("id")
    val name = root.text("name").trim()
    val kind = root.text("kind")
    val version = root.getValue("version").jsonPrimitive.int
    val auth = (root["auth"] as? JsonPrimitive)?.content ?: "header"
    internal val authHeader = when (auth) {
        "none" -> null
        "bearer" -> "Authorization"
        "header" -> root.getValue("auth").jsonObject.text("header")
        else -> auth
    }
    internal val authPrefix = if (auth == "bearer") "Bearer " else
        (root["auth"] as? JsonObject)?.get("prefix")?.jsonPrimitive?.content.orEmpty()
    internal val design = root["design"]?.jsonObject
    internal val clone = root["clone"]?.jsonObject
    internal val synthCloud = root["synthCloud"]?.jsonObject
    internal val deleteVoice = root["deleteVoice"]?.jsonObject
    internal val models = root["models"]?.jsonObject
    internal val probeStep = root["probe"]?.jsonObject
    val probe = probeStep?.text("path")
    private val request = (root["request"] ?: design?.get("create") ?: requireNotNull(clone)["request"])!!.jsonObject
    val method = request.text("method")
    val path = request.text("path")
    private val response = (root["response"] ?: request["response"])?.jsonObject
    val mode = response?.text("mode") ?: "auto"
    val paths = response?.get("paths")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    fun supportsKind(kind: String) = this.kind == kind || this.kind == "voice_dual" && kind in setOf("voice_design", "voice_clone")
    val supportsCloudSynth = synthCloud != null && listOf("create", "save").any { key ->
        design?.get(key)?.jsonObject?.hasResult("voiceIdPath") == true
    }
    internal val enrolls = clone?.get("mode") == JsonPrimitive("enroll")
    val supportsCloudDelete get() = deleteVoice != null
    val capabilities get() = buildList {
        design?.let { add(if ("save" in it) "设计(2步保存)" else "设计(1步)") }
        clone?.let {
            val wire = it.getValue("request").jsonObject["bodyType"]?.jsonPrimitive?.content ?: "json"
            add("克隆($wire · ${if (it.text("mode") == "enroll") "注册" else "内联"})")
        }
        if (synthCloud != null) add("云端复用")
        if (supportsCloudDelete) add("支持清槽")
        if (models != null) add("拉模型")
    }.joinToString(" · ")
    val revision = MessageDigest.getInstance("SHA-256").digest(source.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    fun headers(model: String) = request.getValue("headers").jsonObject.mapValues { (_, v) ->
        if (v is JsonObject) model else v.jsonPrimitive.content
    }
    fun body(values: Map<String, String>): String {
        fun bind(e: JsonElement): JsonElement = when (e) {
            is JsonObject -> if (VAR in e) JsonPrimitive(values.getValue(e.text(VAR))) else JsonObject(e.mapValues { bind(it.value) })
            is JsonArray -> JsonArray(e.map(::bind))
            else -> e
        }
        return bind(request.getValue("body")).toString()
    }
    companion object {
        const val MAX_BYTES = 256 * 1024
        private const val VAR = "\$var"
        private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
        private fun literal(value: String) = "\${" !in value && "{{" !in value && !value.contains("javascript:", true)
        private fun String.validPath() = length <= 256 && matches(Regex("/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*"))
        fun parse(bytes: ByteArray): VoiceTemplate {
            require(bytes.size <= MAX_BYTES) { "$：模板超过 256 KiB" }
            var location = "$"
            try {
                val input = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
                val reader = JsonReader(input.reader()).apply { strictness = Strictness.STRICT }
                var nodes = 0
                fun read(depth: Int): JsonElement {
                    location = reader.path
                    require(depth <= 16 && ++nodes <= 4096)
                    return when (reader.peek()) {
                        JsonToken.BEGIN_OBJECT -> {
                            reader.beginObject()
                            val fields = sortedMapOf<String,JsonElement>()
                            while (reader.hasNext()) {
                                val k = reader.nextName(); location = reader.path
                                require(k !in fields)
                                fields[k] = read(depth+1)
                            }
                            reader.endObject(); JsonObject(fields)
                        }
                        JsonToken.BEGIN_ARRAY -> {
                            reader.beginArray()
                            val items = buildList { while (reader.hasNext()) add(read(depth+1)) }
                            reader.endArray(); JsonArray(items)
                        }
                        JsonToken.STRING -> JsonPrimitive(reader.nextString().also { require(literal(it)) })
                        JsonToken.NUMBER -> Json.parseToJsonElement(reader.nextString().also { require(it.toDouble().isFinite()) })
                        JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
                        JsonToken.NULL -> { reader.nextNull(); JsonNull }
                        else -> error("JSON")
                    }
                }
                val obj = read(0).jsonObject
                location = "$"
                require(reader.peek() == JsonToken.END_DOCUMENT)
                fun JsonObject.fields(vararg names: String) = require(keys == names.toSet())
                fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.also { require(it.isString) }.content
                val canonical = obj.toString()
                require(canonical.encodeToByteArray().size <= MAX_BYTES)
                require(obj.str("id").matches(Regex("user\\.[a-z][a-z0-9_.-]{0,53}")))
                require(obj.str("name").let { it.isNotBlank() && it.length <= 60 && it.none(Char::isISOControl) })
                if (obj["version"].toString() == "2") {
                    VoiceTemplateRules.validate(obj) { location = it }
                    return VoiceTemplate(canonical, obj)
                }
                obj.fields("version", "id", "name", "kind", "auth", "request", "response", *if ("probe" in obj) arrayOf("probe") else emptyArray())
                require(obj["version"].toString() == "1")
                val kind = obj.str("kind")
                require(kind in setOf("voice_design", "voice_clone") && obj.str("auth") in setOf("none", "bearer", "x-api-key"))
                val vars = mutableSetOf<String>()
                fun validate(e: JsonElement, at: String) {
                    location = at
                    if (e is JsonObject) {
                        if (VAR in e) { e.fields(VAR); vars.add(e.str(VAR)); return }
                        e.forEach { (key, v) ->
                            location = "$at.$key"
                            require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_.-]{0,63}")) && VoiceTemplateRules.safeKey(key))
                            if (key.equals("stream", true)) require(v == JsonPrimitive(false))
                            validate(v, location)
                        }
                    } else if (e is JsonArray) e.forEachIndexed { i,v -> validate(v,"$at[$i]") }
                }
                location = "$.request"
                val req = obj.getValue("request").jsonObject
                req.fields("method", "path", "headers", "body")
                require(req.str("method") in setOf("POST", "PUT") && req.str("path").validPath())
                val headers = req.getValue("headers").jsonObject
                require(headers.size <= 16 && headers.keys.map { it.lowercase() }.distinct().size == headers.size)
                headers.forEach { (k, v) ->
                    location = "$.request.headers.$k"
                    require(k.length <= 64 && k.matches(Regex("Accept|Content-Type|model|X-[A-Za-z0-9_-]+")) && VoiceTemplateRules.safeKey(k))
                    if (k == "Content-Type") require(headers.str(k).matches(Regex("(?i)application/json(?:; *charset=utf-8)?")))
                    if (v is JsonObject) { require(v.str(VAR) == "model"); validate(v, location) }
                    else require(headers.str(k).let { it.isNotBlank() && it.length <= 256 && it.all { c -> c.code in 32..126 } })
                }
                location = "$.request.body"
                val body = req.getValue("body").jsonObject
                require(VAR !in body); validate(body, location)
                location = "$.request.body"
                val common = setOf("model", "text", "instruction")
                if (kind == "voice_design") require(vars == common) else {
                    require(vars.containsAll(setOf("model", "text", "refTranscript")) && ("refBase64" in vars || "refDataUrl" in vars))
                    require((common + setOf("emotion", "refBase64", "refDataUrl", "refMime", "refTranscript")).containsAll(vars))
                }
                location = "$.response"
                val res = obj.getValue("response").jsonObject
                res.fields("mode", "paths")
                val mode = res.str("mode")
                require(mode in setOf("raw", "base64", "data_url", "audio_url", "auto"))
                val paths = res.getValue("paths").jsonArray
                require(paths.size <= 8 && paths.distinct().size == paths.size)
                require(mode == "auto" || (mode == "raw") == paths.isEmpty())
                paths.forEach { v ->
                    require(v is JsonPrimitive && v.isString && v.content.length <= 300 && v.content.matches(Regex("(?:/(?:[^~/]|~[01])*)*")))
                    require(v.content.none { it == '*' || it.isISOControl() })
                }
                location = "$.probe"
                obj["probe"]?.jsonObject?.run { fields("method", "path"); require(str("method") == "GET" && str("path").validPath()) }
                return VoiceTemplate(canonical, obj)
            } catch (_: Exception) { throw IllegalArgumentException("$location：模板格式、字段或变量不合法") }
        }
    }
}
