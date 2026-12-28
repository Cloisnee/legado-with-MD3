package io.legado.app.data.repository

import kotlinx.serialization.json.*

internal fun JsonObject.hasResult(key: String): Boolean =
    get("response")?.jsonObject?.containsKey(key) == true ||
        get("poll")?.jsonObject?.get("response")?.jsonObject?.containsKey(key) == true

/** Validate the complete declaration before it can become a provider, including unused branches. */
internal object VoiceTemplateRules {
    private const val VAR = "\$var"
    private const val OMIT = "\$omitIfEmpty"
    private val split = Regex("[_\\-.]+|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val forbidden = setOf("auth", "authorization", "credential", "credentials", "passwd", "password", "apikey",
        "bearer", "cookie", "cookies", "token", "secret", "secrets", "proxy", "forward", "forwarded", "host", "origin",
        "redirect", "script", "scripts", "javascript", "eval", "function", "webhook", "callback", "realip", "clientip",
        "rewriteurl", "methodoverride")
    private val compound = Regex("apikey|realip|clientip|rewriteurl|methodoverride|javascript|authorization|credential|passwd|password|webhook|callback")
    private val keyPattern = Regex("[A-Za-z_][A-Za-z0-9_.-]{0,63}")
    private val headerPattern = Regex("[A-Za-z][A-Za-z0-9-]{0,63}")
    private val reserved = setOf("host", "origin", "cookie", "set-cookie", "forwarded", "content-length", "connection",
        "upgrade", "expect", "te", "transfer-encoding", "trailer", "referer", "x-real-ip", "x-client-ip", "via")
    // Android ICU rejects an unescaped closing brace even when the JVM accepts it.
    private val pathPattern = Regex("/[A-Za-z0-9_.-]+(?:/(?:[A-Za-z0-9_.-]+|\\{(?:voiceId|previewId|taskId|model)\\}))*")
    private val pointer = Regex("(?:/(?:[^~/]|~[01])*)*")
    private val refs = setOf("refFile", "refBase64", "refDataUrl")
    private val enroll = refs + setOf("model", "language", "refExt", "refMime", "refTranscript", "voiceName")
    private val delivery = setOf("text", "model", "language", "instruction", "emotion")

    fun safeKey(name: String): Boolean {
        val tokens = name.split(split).map { it.lowercase() }
        return tokens.none { it in forbidden } && !compound.containsMatchIn(tokens.joinToString(""))
    }

    private fun JsonObject.only(vararg keys: String) = require(keys.toSet().containsAll(this.keys))
    private fun JsonElement.string() = jsonPrimitive.also { require(it.isString) }.content
    private fun JsonObject.str(key: String) = getValue(key).string()
    private fun JsonObject.number(key: String, range: IntRange) {
        this[key]?.jsonPrimitive?.let { require(!it.isString && it.int in range) }
    }
    private fun String.ascii() = all { it.code in 32..126 }
    private fun String.checkPointer(empty: Boolean = false) {
        require((empty || isNotEmpty()) && length <= 300 && matches(pointer) && none { it == '*' || it.isISOControl() })
    }
    private fun header(name: String) {
        val key = name.lowercase()
        require(name.matches(headerPattern) && key !in reserved && !key.startsWith("x-forwarded") &&
            !key.startsWith("proxy-") && !key.contains("method-override") && !key.contains("rewrite-url"))
    }
    private fun auth(node: JsonElement): String? {
        if (node !is JsonObject) return when (val label = node.string()) {
            "none" -> null
            "bearer" -> "authorization"
            "xi-api-key", "x-api-key" -> label
            else -> error("auth")
        }
        node.only("type", "header", "prefix")
        require(node.str("type") == "header")
        header(node.str("header"))
        val name = node.str("header").lowercase()
        require(name !in setOf("content-type", "accept-encoding", "user-agent", "accept", "range"))
        node["prefix"]?.string()?.let { require(it.length <= 32 && it.ascii()) }
        return name
    }
    private fun response(r: JsonObject) {
        r.only("mode", "paths", "voiceIdPath", "previewIdPath", "taskIdPath")
        val paths = r["paths"]?.jsonArray.orEmpty().map { it.string() }
        require(paths.size <= 8 && paths.distinct().size == paths.size)
        paths.forEach { it.checkPointer(true) }
        when (r.str("mode")) {
            "base64", "audio_url", "data_url" -> require(paths.isNotEmpty())
            "empty", "raw" -> require(paths.isEmpty() && r.keys.none { it.endsWith("IdPath") })
            "auto", "json" -> Unit
            else -> error("response")
        }
        for (key in listOf("voiceIdPath", "previewIdPath", "taskIdPath")) r[key]?.string()?.checkPointer()
    }

    private class Step(val node: JsonObject, val authHeader: String?) {
        val used = mutableSetOf<String>()
        private fun variable(o: JsonObject, file: Boolean = false) {
            o.only(VAR, OMIT)
            o[OMIT]?.let { require(it == JsonPrimitive(true) || it == JsonPrimitive(false)) }
            val v = o.str(VAR)
            require((v == "refFile") == file)
            used += v
        }
        private fun field(key: String) = require(key.matches(keyPattern) && safeKey(key))
        private fun body(value: JsonElement) {
            when (value) {
                is JsonObject -> if (VAR in value) variable(value) else value.forEach { (k, v) ->
                    field(k)
                    if (k.equals("stream", true)) require(v == JsonPrimitive(false))
                    body(v)
                }
                is JsonArray -> value.forEach(::body)
                else -> Unit
            }
        }
        private fun parts() {
            val parts = node.getValue("parts").jsonArray
            require(parts.size in 1..16)
            for (p in parts.map { it.jsonObject }) {
                p.only("name", "kind", "value", "filename", "contentType")
                field(p.str("name"))
                val v = p.getValue("value")
                if (p.str("name").equals("stream", true)) require(v == JsonPrimitive("false"))
                when (p.str("kind")) {
                    "file" -> {
                        variable(v.jsonObject, file = true)
                        p["filename"]?.string()?.let { name ->
                            require(name.length in 1..128 && name.replace("{refExt}", "mp3").matches(Regex("[A-Za-z0-9_.-]+")))
                            if ("{refExt}" in name) used += "refExt"
                        }
                        p["contentType"]?.let {
                            if (it is JsonObject) { require(it.str(VAR) == "refMime"); variable(it) }
                            else require(it.string().matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+")) && it.string().length <= 128)
                        }
                    }
                    "text" -> {
                        require("filename" !in p && "contentType" !in p)
                        if (v is JsonObject) variable(v) else require(v.string().length <= 512)
                    }
                    else -> error("part")
                }
            }
        }
        fun route() {
            val path = node.str("path")
            require(path.length <= 256 && path.matches(pathPattern))
            for (segment in path.split('/')) {
                require(segment != "." && segment != "..")
                if (segment.startsWith('{')) used += segment.drop(1).dropLast(1)
            }
            for (name in listOf("headers", "query")) {
                val headers = name == "headers"
                val map = node[name]?.jsonObject ?: continue
                require(map.size <= 16 && (!headers || map.keys.map { it.lowercase() }.distinct().size == map.size))
                for ((k, v) in map) {
                    field(k)
                    if (headers) { header(k); require(k.lowercase() != authHeader) }
                    if (k.equals("stream", true)) require(v == JsonPrimitive("false"))
                    if (v is JsonObject) variable(v) else require(v.string().let { it.length <= 256 && (!headers || it.isNotBlank() && it.ascii()) })
                }
            }
        }
        fun validate(allowed: Set<String>) {
            node.only("method", "path", "query", "headers", "bodyType", "body", "parts", "response", "poll")
            route()
            val method = node.str("method")
            require(method in setOf("GET", "POST", "PUT", "DELETE"))
            val type = node["bodyType"]?.string() ?: if (method == "GET" || method == "DELETE") "none" else "json"
            require(method != "GET" || type == "none")
            when (type) {
                "none" -> require("body" !in node && "parts" !in node)
                "json" -> { require("parts" !in node && VAR !in node.getValue("body").jsonObject); body(node.getValue("body")) }
                "multipart" -> { require("body" !in node); parts() }
                else -> error("bodyType")
            }
            require(allowed.containsAll(used))
            node["response"]?.jsonObject?.let(::response)
            require(("poll" in node) == (node["response"]?.jsonObject?.containsKey("taskIdPath") == true))
            node["poll"]?.jsonObject?.let { p ->
                p.only("method", "path", "query", "headers", "statusPath", "doneValues", "failValues", "intervalMs", "maxAttempts", "response")
                require((p["method"]?.string() ?: "GET") in setOf("GET", "POST"))
                val poll = Step(p, authHeader).apply { route() }
                require("{taskId}" in p.str("path") && (allowed + "taskId" - "refFile").containsAll(poll.used))
                p.str("statusPath").checkPointer()
                fun values(k: String) = p.getValue(k).jsonArray.map { it.string() }.also { v -> require(v.size in 1..8 && v.none(String::isBlank)) }
                require(values("doneValues").intersect(values("failValues").toSet()).isEmpty())
                p.number("intervalMs", 500..10000); p.number("maxAttempts", 1..60)
                response(p.getValue("response").jsonObject)
                require(!p.hasResult("taskIdPath"))
            }
        }
    }

    fun validate(root: JsonObject, at: (String) -> Unit) {
        root.only("version", "id", "name", "kind", "auth", "probe", "models", "design", "clone", "synthCloud", "deleteVoice")
        val kind = root.str("kind")
        require(kind in setOf("voice_design", "voice_clone", "voice_dual"))
        require(("design" in root) == (kind != "voice_clone") && ("clone" in root) == (kind != "voice_design"))
        at("$.auth")
        val header = auth(root.getValue("auth"))
        fun step(parent: JsonObject, key: String, label: String, allowed: Set<String>, vararg required: String): Step {
            at("$.$label")
            val s = Step(parent.getValue(key).jsonObject, header)
            s.validate(allowed)
            require(s.used.containsAll(required.toList()))
            return s
        }
        root["models"]?.jsonObject?.let { m ->
            at("$.models")
            m.only("method", "path", "headers", "query", "itemsPath", "idField")
            require(m.str("method") in setOf("GET", "POST"))
            require(Step(m, header).apply { route() }.used.isEmpty())
            m["itemsPath"]?.string()?.checkPointer(true)
            m["idField"]?.string()?.let { require(it.length in 1..64 && it.none(Char::isISOControl)) }
        }
        if ("probe" in root) step(root, "probe", "probe", setOf("model"))
        val names = setOf("model", "language", "voiceName")
        root["design"]?.jsonObject?.let { d ->
            d.only("sampleLimit", "promptLimit", "create", "save", "fetchAudio")
            d.number("sampleLimit", 20..2000); d.number("promptLimit", 50..4000)
            val create = step(d, "create", "design.create", names + setOf("text", "instruction"), "instruction").node
            val save = if ("save" in d) {
                require(create.hasResult("previewIdPath"))
                step(d, "save", "design.save", names + setOf("previewId", "instruction"), "previewId").node
            } else null
            if ("fetchAudio" in d) {
                val ids = setOf("voiceId", "previewId")
                val fetch = step(d, "fetchAudio", "design.fetchAudio", ids + "model")
                require(fetch.used.any(ids::contains))
                for (id in ids.intersect(fetch.used)) require(create.hasResult("${id}Path") || save?.hasResult("${id}Path") == true)
            }
        }
        root["clone"]?.jsonObject?.let { c ->
            c.only("mode", "request", "save")
            val mode = c.str("mode")
            require(mode == "inline" || mode == "enroll")
            val req = step(c, "request", "clone.request", if (mode == "inline") enroll + delivery else enroll)
            require(req.used.any(refs::contains))
            if (mode == "inline") require("text" in req.used && "save" !in c) else {
                require("synthCloud" in root)
                if ("save" in c) {
                    require(req.node.hasResult("previewIdPath"))
                    require(step(c, "save", "clone.save", names + "previewId", "previewId").node.hasResult("voiceIdPath"))
                } else require(req.node.hasResult("voiceIdPath"))
            }
        }
        if ("synthCloud" in root) step(root, "synthCloud", "synthCloud", delivery + "voiceId", "voiceId", "text")
        if ("deleteVoice" in root) step(root, "deleteVoice", "deleteVoice", setOf("voiceId", "model"), "voiceId")
    }
}
