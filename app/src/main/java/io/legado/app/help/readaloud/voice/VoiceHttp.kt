package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import kotlinx.coroutines.CancellationException
import io.legado.app.help.readaloud.analysis.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit

internal const val CUSTOMIZE = "/services/audio/tts/customization"
internal fun json(vararg items: Pair<String, Any>) = JSONObject().apply { items.forEach { (k,v) -> put(k,v) } }
internal fun AiProvider.request(path: String, auth: String = "bearer") = Request.Builder().url(baseUrl.trimEnd('/') + path).apply {
    if (auth != "none") {
        require(apiKey.isNotBlank()) { "未填写 API Key" }
        if (auth == "bearer") header("Authorization", "Bearer $apiKey") else header("x-api-key", apiKey)
    }
}
internal fun Request.Builder.jsonPost(payload: JSONObject) = post(payload.toString().toRequestBody("application/json".toMediaType()))
internal fun AiProvider.enroll(input: JSONObject) = request(CUSTOMIZE).jsonPost(json("model" to "voice-enrollment", "input" to input))
internal class VoiceFailure(message: String, val status: Int = 0, val retry: Boolean = false, val invalid: Boolean = false,
    val deploymentFailed: Boolean = false) :
    ModelFailure(message, when { retry -> FailureKind.RESPONSE; invalid -> FailureKind.VALIDATION; else -> FailureKind.TERMINAL }, status)
internal enum class EchoPolicy { STRICT, LINE_ECHO }
private val numericToken = Regex("""[+-]?\d+(?:\.\d+)?""")
private val punctuation = Regex("""[\p{P}\p{Z}\s]""")
internal fun matchesLineEcho(text: String, echo: String): Boolean {
    if (echo.isBlank() || echo == text) return true
    fun numbers(s: String) = numericToken.findAll(s).map { it.value }.toList()
    val content = punctuation.replace(echo, "")
    return content.isNotBlank() && numbers(text) == numbers(echo) && content == punctuation.replace(text, "")
}
internal fun Throwable.voiceReason(): String = when (this) {
    is VoiceFailure -> message.orEmpty()
    is java.io.IOException -> "网络不可用或读取超时，请检查连接"
    else -> "响应字段、音频或配置无效，请检查模型协议"
}
internal suspend fun <T> ModelRef.operation(name: String, block: suspend (VoiceSynthPlatforms.Target, AiProvider) -> T): T {
    val target = VoiceSynthPlatforms.resolve(provider, model.modelId) ?: throw VoiceFailure("$name：协议或模型不匹配，请重新选择")
    try {
        return block(target, provider.copy(baseUrl = target.base))
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        throw VoiceFailure("${target.label} · $name · ${model.modelId}：${e.voiceReason()}",
            (e as? VoiceFailure)?.status ?: 0, if (e is VoiceFailure) e.retry else e is java.io.IOException,
            (e as? VoiceFailure)?.invalid == true || e is org.json.JSONException || e is IllegalArgumentException,
            (e as? VoiceFailure)?.deploymentFailed == true)
    }
}

internal object VoiceHttp {
    private val client by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(0,TimeUnit.MILLISECONDS).build() }
    data class Reply(val bytes: ByteArray, val type: String, val step: String = "响应") {
        fun parsed(polling: Boolean = false): JsonElement {
            val root = try { Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true).trimStart('\uFEFF',' ','\r','\t','\n')) }
                catch (_: Exception) { throw VoiceFailure("响应不是完整 JSON", invalid = true) }
            if (root is JsonObject) {
                val err = root["error"]
                val code = root["code"]?.jsonPrimitive?.contentOrNull
                if (err != null && err != JsonNull && err != JsonPrimitive(false) && err != JsonPrimitive("") &&
                    err != JsonObject(emptyMap()) && err != JsonArray(emptyList()) || root["success"] == JsonPrimitive(false) ||
                    (code != null && code !in setOf("", "Success", "success", "OK", "200", "0")) ||
                    !polling && root["status"]?.jsonPrimitive?.content?.lowercase() in setOf("failed", "error", "pending", "processing")) {
                    throw VoiceFailure(ModelErrors.describe(step, 200, root.toString()), 200, ModelErrors.businessKind(root.toString()) == FailureKind.RESPONSE)
                }
            }
            return root
        }
        fun document() = JSONObject(parsed().jsonObject.toString())
        fun raw(): VoiceRefAudioProcessor.Clip {
            if (type.contains("json") || bytes.decodeToString(0, minOf(64, bytes.size)).trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith('{')) parsed()
            return checked(bytes, type)
        }
    }
    fun checked(bytes: ByteArray, type: String = ""): VoiceRefAudioProcessor.Clip {
        val clip = try { VoiceRefAudioProcessor.normalize(bytes) } catch (_: Exception) { throw VoiceFailure("音频为空、损坏或格式不支持", invalid = true) }
        if (type !in listOf("", "application/octet-stream", clip.mime) &&
            !(clip.ext == "wav" && type in setOf("audio/wave","audio/x-wav")) && !(clip.ext == "mp3" && type == "audio/mp3"))
            throw VoiceFailure("音频 MIME 与容器不匹配", invalid = true)
        return clip
    }
    internal class Offline : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<Offline>
        val calls = java.util.concurrent.atomic.AtomicInteger()
    }

    suspend fun fetch(req: Request.Builder, timeout: Long, download: Boolean = false, deleteId: String? = null, stepName: String = ""): Reply {
        kotlin.coroutines.coroutineContext[Offline]?.let {
            it.calls.incrementAndGet()
            error("离线验证禁止发送请求")
        }
        val builder = client.newBuilder().readTimeout(timeout, TimeUnit.MILLISECONDS)
            .connectTimeout(0, TimeUnit.MILLISECONDS).writeTimeout(0, TimeUnit.MILLISECONDS)
        if (download) builder.proxy(Proxy.NO_PROXY).connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).also {
                if (it.isEmpty() || !it.all(::publicAddress)) throw java.net.UnknownHostException("不允许的下载地址")
            }
        })
        val request = req.build()
        if (download) {
            require(request.method == "GET" && request.headers.size == 0)
            downloadUrl(request.url.toString())
        }
        val step = if (download) "下载 GET" else stepName.ifBlank { "逐句 ${request.method}" }
        return builder.build().newCall(request).readCancellable { res ->
            if (res.code !in 200..299 || res.code == 206) {
                if (deleteId != null && res.code == 404 && runCatching {
                        val body = JSONObject(res.peekBody(8192).string())
                        val out = body.optJSONObject("output")
                        body.optString("code") in setOf("VoiceNotFound", "VoiceNotExist") &&
                            (!body.has("output") || out != null) && listOfNotNull(body, out).all {
                                !it.has("voice_id") || it.opt("voice_id") == deleteId
                            }
                    }.getOrDefault(false)) return@readCancellable Reply("{\"success\":true}".encodeToByteArray(),"application/json")
                val detail = res.peekBody(8192).string()
                throw VoiceFailure(ModelErrors.describe(step, res.code, detail), res.code,
                    ModelErrors.kind(res.code, detail) == FailureKind.RESPONSE)
            }
            if (!res.header("Fish-Ignored-Provider-Options").isNullOrBlank()) throw VoiceFailure("平台未采用参考音，未写入缓存")
            val type = res.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
            if (type in setOf("text/event-stream", "text/html")) throw VoiceFailure("未收到完整音频", invalid = true)
            val bytes = if (!download) res.body.bytes() else {
                checkSize(res.body.contentLength())
                readDownload(res.body.byteStream())
            }
            Reply(bytes, type, step)
        }
    }
    internal fun publicAddress(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
        val b = a.address.map { it.toInt() and 255 }
        if (b.size == 16) return b[0] in 32..63 && !(b[0] == 32 && (b[1] == 2 || b[1] == 1 && (b[2] <= 1 || b[2] == 13 && b[3] == 184)))
        return b[0] in 1..223 && !(b[0] == 100 && b[1] in 64..127 || b[0] == 192 && b[1] in setOf(0,88) ||
            b[0] == 198 && b[1] in setOf(18,19,51) || b[0] == 203 && b[1] == 0 && b[2] == 113)
    }
    private const val MAX_AUDIO = 20L * 1024 * 1024
    private fun checkSize(size: Long) {
        if (size > MAX_AUDIO) throw VoiceFailure("下载音频超过 20 MiB", invalid = true)
    }
    internal fun readDownload(stream: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            checkSize(out.size().toLong() + count)
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
    internal fun downloadUrl(value: String): HttpUrl {
        val u = value.toHttpUrlOrNull() ?: throw VoiceFailure("音频下载地址无效")
        val host = u.host.trimEnd('.')
        // OkHttp may bypass Dns.lookup for numeric addresses. Validate those here too.
        val numeric = ':' in host || host.all { it.isDigit() || it == '.' }
        if (!value.startsWith("https://", true) || !u.isHttps || value.any { it.isISOControl() || it == '\\' } ||
            '@' in value.substringAfter("://").substringBefore('/').substringBefore('?') ||
            u.username.isNotEmpty() || u.password.isNotEmpty() || u.fragment != null ||
            host == "localhost" || host.endsWith(".localhost") || host.endsWith(".invalid") ||
            numeric && !runCatching { publicAddress(InetAddress.getByName(host)) }.getOrDefault(false))
            throw VoiceFailure("不允许的音频下载地址")
        return u
    }
    suspend fun download(request: Request, idle: Long) = fetch(request.newBuilder(), idle, download = true)
    fun decode(data: String): ByteArray {
        if (data.isEmpty() || data.length % 4 != 0) throw VoiceFailure("无效的 Base64 音频", invalid = true)
        val audio = Base64.getDecoder().decode(data)
        if (Base64.getEncoder().encodeToString(audio) != data) throw VoiceFailure("无效的 Base64 音频", invalid = true)
        return audio
    }
    suspend fun unpack(reply: Reply, mode: String, paths: List<String>, timeout: Long,
        sample: String, echo: EchoPolicy = EchoPolicy.STRICT,
        download: suspend (Request, Long) -> Reply = ::download,
    ): VoiceRefAudioProcessor.Clip {
        if (mode == "raw" || mode == "auto" && runCatching { VoiceRefAudioProcessor.normalize(reply.bytes) }.isSuccess) return reply.raw()
        val root = reply.parsed()
        fun verify(node: JsonElement?, location: String) {
            val echoed = (node as? JsonObject)?.get("transcript") ?: return
            if (echo == EchoPolicy.LINE_ECHO) {
                if (echoed != JsonNull && (echoed !is JsonPrimitive || !echoed.isString || !matchesLineEcho(sample, echoed.content)))
                    throw VoiceFailure("逐句合成回显与台词不一致（$location/transcript）", invalid = true)
            } else if (echoed != JsonPrimitive(sample)) throw VoiceFailure("返回的逐字稿与样文不一致", invalid = true)
        }
        verify(root, "")
        for (path in paths) {
            var location = ""
            var node: JsonElement? = root
            for (part in path.split('/').drop(1)) {
                val k = part.replace("~1", "/").replace("~0", "~")
                node = when (val parent = node) {
                    is JsonObject -> parent[k]
                    is JsonArray -> k.toIntOrNull()?.takeIf { it >= 0 && it.toString() == k }?.let(parent::getOrNull)
                    else -> null
                }
                location += "/$part"
                verify(node, location)
            }
            val leaf = node ?: continue
            if (leaf == JsonNull || leaf == JsonPrimitive("")) continue
            if (leaf !is JsonPrimitive || !leaf.isString) throw VoiceFailure("音频字段类型不匹配", invalid = true)
            val raw = leaf.content
            val detected = when { raw.startsWith("data:") -> "data_url"; raw.startsWith("https://") -> "audio_url"; else -> "base64" }
            if (mode != "auto" && detected != mode) throw VoiceFailure("响应包装不匹配", invalid = true)
            return when (detected) {
                "audio_url" -> {
                    // A brand-new GET: never clone the business POST or its credentials.
                    val request = Request.Builder().url(downloadUrl(raw)).get().build()
                    download(request, timeout).also { checkSize(it.bytes.size.toLong()) }.raw()
                }
                "data_url" -> {
                    val mime = raw.substringBefore(";base64,").removePrefix("data:")
                    require(mime in setOf("audio/mpeg", "audio/wav", "audio/x-wav", "audio/mp3"))
                    checked(decode(raw.substringAfter(";base64,")), mime)
                }
                else -> checked(decode(raw))
            }
        }
        throw VoiceFailure("缺少音频字段，请核对响应路径", invalid = true)
    }
    suspend fun catalog(p: AiProvider): List<String> {
        val a = fetch(p.request("/models"),0).document().getJSONArray("data")
        return List(a.length()) { a.getJSONObject(it).getString("id") }
    }
    suspend fun execute(t: VoiceTemplate, p: AiProvider, model: String, text: String, instruction: String,
        emotion: String, clip: VoiceRefAudioProcessor.Clip?, transcript: String, timeout: Long): VoiceRefAudioProcessor.Clip {
        val values = mutableMapOf("model" to model, "text" to text, "instruction" to instruction, "emotion" to emotion)
        if (clip != null) {
            val b64 = Base64.getEncoder().encodeToString(clip.bytes)
            values += mapOf("refBase64" to b64, "refTranscript" to transcript, "refMime" to clip.mime,
                "refDataUrl" to "data:${clip.mime};base64,$b64")
        }
        val req = p.request(t.path, t.auth)
        t.headers(model).forEach { (k,v) -> req.header(k,v) }
        req.method(t.method,t.body(values).toRequestBody("application/json".toMediaType()))
        return unpack(fetch(req,timeout,stepName = if (clip == null) "设计 POST" else "逐句 POST"), t.mode,t.paths,timeout,text)
    }
    suspend fun mimo(p: AiProvider, model: String, text: String, directive: String, audio: VoiceRefAudioProcessor.Clip?, timeout: Long, echo: EchoPolicy): VoiceRefAudioProcessor.Clip {
        val messages = JSONArray()
        if (directive.isNotBlank()) messages.put(json("role" to "user", "content" to directive))
        messages.put(json("role" to "assistant", "content" to text))
        val options = json("format" to "mp3")
        if (audio != null) options.put("voice", "data:${audio.mime};base64," + Base64.getEncoder().encodeToString(audio.bytes))
        val body = json("model" to model, "messages" to messages, "stream" to false, "audio" to options)
        return unpack(fetch(p.request("/chat/completions").jsonPost(body), timeout, stepName = if (audio == null) "设计 POST" else "逐句 POST"), "base64", listOf("/choices/0/message/audio/data"), timeout,text,echo=echo)
    }
}
