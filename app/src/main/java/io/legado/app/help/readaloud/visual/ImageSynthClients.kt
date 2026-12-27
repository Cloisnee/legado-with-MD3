package io.legado.app.help.readaloud.visual

import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelTestCategory
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.ImageSynthPlatforms
import io.legado.app.help.readaloud.analysis.FailureKind
import io.legado.app.help.readaloud.analysis.ModelFailure
import io.legado.app.help.readaloud.analysis.ModelErrors
import io.legado.app.help.readaloud.analysis.UnconfirmedMediaTask
import org.json.JSONObject
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ImageGenRequest(
    val prompt: String,
    val negativePrompt: String = "",
    val aspect: String = "1:1",
    /** JPEG，已由 VisualAssetStorage 校正、压缩到 768px。 */
    val referenceImages: List<ByteArray> = emptyList(),
    val referenceRole: String = "character_anchor",
    val referenceLabels: List<String> = emptyList(),
    /** Local diagnostics only; never serialized to a provider request. */
    val promptSource: String = "",
    val requestedReferenceCount: Int = referenceImages.size,
    val taskLabel: String = "",
    /** Ordered people represented by the reference candidates (without generated image numbers). */
    val referenceBindings: List<String> = emptyList(),
    /** People with no eligible image at scheduling time. */
    val unreferencedDescriptions: List<String> = emptyList(),
    /** parallel to referenceBindings; "nonhuman" or "human" for prompt rules. */
    val referenceKinds: List<String> = emptyList(),
    /** Book-scoped scheduler identity; the human-readable label is not unique. Never sent. */
    val taskKey: String = "",
)

/** The same capability gate applies to scheduling, retries and the final wire request. */
internal fun AiProvider.canSendImageReferences(): Boolean = when (ImageSynthPlatforms.effectivePlatform(this)) {
    "dashscope_wanx" -> false
    "volc_seedream", "sensenova_image", "gemini_image", "siliconflow_image" -> true
    else -> supportsImg2Img
}

internal fun ImageGenRequest.renderPrompt(accepted: Int): String {
    val out = StringBuilder(prompt)
    val names = referenceBindings.take(accepted)
    val kinds = referenceKinds.take(accepted)
    if (accepted > 0 && names.isNotEmpty()) {
        out.append("。【参考图绑定】")
        names.forEachIndexed { index, value ->
            if (index > 0) out.append("；")
            out.append("参考图").append(index + 1).append(" = ").append(value)
        }
        out.append("。")
        if (kinds.any { it == "nonhuman" }) out.append("主体形态与外观材质严格保持对应参考图一致。")
        if (kinds.any { it == "human" }) out.append("人物五官、脸型与发色严格保持对应参考图一致。")
    }
    val omitted = buildList {
        addAll(unreferencedDescriptions)
        if (accepted < referenceBindings.size) addAll(referenceBindings.drop(accepted))
    }.distinct()
    if (omitted.isNotEmpty()) out.append("无参考图角色：").append(omitted.joinToString("；")).append("。")
    if (accepted == 0 && referenceImages.isNotEmpty())
        out.append("严格按上述外貌档案固定五官与发色，保持同一人物。")
    return out.toString()
}

data class ImageGenResult(val bytes: ByteArray, val mimeType: String, val latencyMs: Long, val routeUsed: String,
    val refsUsed: Int = 0, val referenceLimit: String = "未知",
    /** Provider-side adoption is normally not exposed by the API; never infer it from our request. */
    val serverReferenceCount: String = "未知")

/** 外部响应、下载链接、请求头和异常 cause 均不带出网络层。 */
internal class ImageSynthException(
    val category: String, val code: Int = 0, val needsImageSize: Boolean = false,
    val protocolMismatch: Boolean = false,
    kind: FailureKind = when {
        code > 0 -> io.legado.app.help.readaloud.analysis.ModelErrors.kind(code, category)
        category == AiModelTestCategory.NETWORK || category == AiModelTestCategory.RATE_LIMIT -> FailureKind.RESPONSE
        category == AiModelTestCategory.OTHER -> FailureKind.VALIDATION
        else -> FailureKind.TERMINAL
    },
    safeReason: String = AiModelTestCategory.label(category) + if (code > 0) " (HTTP $code)" else "",
) : ModelFailure(safeReason, kind, code)

fun interface ImageSynthClient {
    suspend fun synthesize(provider: AiProvider, model: AiModelEntry, input: ImageGenRequest): ImageGenResult
}

/** Optional model metadata can narrow an array route, never exceed its protocol limit. */
class ImageSynthClients internal constructor(
    private val modelLimit: (route: String, model: String) -> Int?,
) : ImageSynthClient {
    constructor() : this({ _, _ -> null })

    private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(0, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build().apply { dispatcher.maxRequestsPerHost = 8 }
    private val downloads = http.newBuilder().followRedirects(true).build()
    private val learned = ConcurrentHashMap<Triple<String, String, Boolean>, String>()
    private val asyncIds = ConcurrentHashMap<Triple<String, String, String>, String>()
    private val jpeg = "image/jpeg".toMediaType()
    private val json = "application/json; charset=utf-8".toMediaType()
    private val dataUri = Regex("data:(image/[A-Za-z0-9.+-]+);base64,([A-Za-z0-9+/=_-]+)")
    private val link = Regex("https?://[^\\s)\\]<>\"]+")

    override suspend fun synthesize(provider: AiProvider, model: AiModelEntry, input: ImageGenRequest): ImageGenResult =
        withContext(Dispatchers.IO) {
            if (provider.apiKey.isBlank()) throw ImageSynthException(AiModelTestCategory.AUTH)
            val start = System.nanoTime()
            try {
                val session = Session(provider, model.modelId, input, model.timeoutMs)
                val result = session.generate()
                result.copy(latencyMs = (System.nanoTime() - start) / 1_000_000)
            } catch (e: CancellationException) { throw e }
            catch (e: ModelFailure) { throw e }
            catch (_: IOException) { throw ImageSynthException(AiModelTestCategory.NETWORK) }
            catch (_: Exception) { throw ImageSynthException(AiModelTestCategory.OTHER) }
        }

    private inner class Session(val provider: AiProvider, val model: String, val input: ImageGenRequest, val timeoutMs: Long) {
        val base = provider.baseUrl.trim().trimEnd('/')
        val platform = ImageSynthPlatforms.effectivePlatform(provider)
        val refs = if (provider.canSendImageReferences()) input.referenceImages else emptyList()
        private val asyncKey by lazy {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val fields = listOf(base, provider.apiKey, input.taskKey, input.taskLabel, input.aspect,
                input.renderPrompt(0), input.negativePrompt)
            Triple(provider.id, model, digest.digest(JsonArray(fields.map(::JsonPrimitive)).toString().encodeToByteArray()).toHexString())
        }
        val encoded by lazy { refs.map { Base64.getEncoder().encodeToString(it) } }
        val images by lazy { JsonArray(encoded.map { JsonPrimitive("data:image/jpeg;base64,$it") }) }
        val aspect = input.aspect
        val size = when (aspect) { "16:9" -> "1312x736"; "9:16" -> "736x1312"; else -> "1024x1024" }
        val imageSize = when (aspect) { "16:9" -> "1280x720"; "9:16" -> "720x1280"; else -> "1024x1024" }
        private fun knownReferenceLimit(route: String): Int? {
            val cap = modelLimit(route, model)?.coerceAtLeast(0)
            val documented = documentedLimit(route) ?: return cap
            return minOf(documented, cap ?: documented)
        }

        private fun documentedLimit(route: String): Int? = when (route) {
            "openai_init_image" -> 1
            "siliconflow_image" -> when (model.trim().lowercase()) {
                "sensenova/sensenova-u1.6-8b-mot" -> 4
                "qwen/qwen-image-edit-2509" -> 3
                "qwen/qwen-image-edit", "kwai-kolors/kolors" -> 1
                else -> null // The array protocol is known, but the model's limit isn't.
            }
            else -> null
        }

        fun acceptedCount(route: String): Int {
            val usesRef = refs.isNotEmpty() && route !in setOf("openai_gen", "openai_size", "openai_chat", "wanx_native")
            if (!usesRef) return 0
            return knownReferenceLimit(route)?.let { minOf(it, refs.size) } ?: refs.size
        }

        fun builder(path: String) = Request.Builder().url("$base/$path").apply {
            if (platform == "gemini_image") header("x-goog-api-key", provider.apiKey)
            else header("Authorization", "Bearer ${provider.apiKey}")
        }

        suspend fun request(builder: Request.Builder, body: JsonObject? = null): JsonObject {
            if (body != null) builder.post(body.toString().toRequestBody(json))
            val raw = read(builder.build(), timeoutMs = timeoutMs).decodeToString()
            val obj = Json.parseToJsonElement(raw).jsonObject
            for (part in listOfNotNull(obj, obj["output"] as? JsonObject)) {
                if (part.keys.none { it in setOf("error", "success", "status", "code") }) continue
                val text = part.toString()
                if (ModelErrors.businessFailure(JSONObject(text))) {
                    throw ModelFailure(ModelErrors.describe("生图 ${builder.build().method}", 200, text), ModelErrors.businessKind(text), 200)
                }
            }
            return obj
        }

        suspend fun generate(): ImageGenResult = when (platform) {
            "agnes_image" -> attempt("agnes_gen")
            "volc_seedream" -> attempt("volc_seedream")
            "siliconflow_image" -> attempt("siliconflow_image")
            "gemini_image" -> gemini()
            "dashscope_wanx" -> wanx()
            else -> negotiate()
        }

        /** 原始 400 的字段提示只在适配器内部使用。鉴权、额度、限流与网络错误直接交调度器。 */
        suspend fun negotiate(): ImageGenResult {
            val key = Triple(provider.id, model, refs.isNotEmpty())
            val tried = mutableSetOf<String>()
            suspend fun test(route: String): ImageGenResult? {
                if (!tried.add(route)) return null
                try {
                    return attempt(route).also { learned[key] = route }
                } catch (e: ImageSynthException) {
                    if (!e.protocolMismatch) throw e
                    learned.remove(key, route)
                    if (route == "openai_gen" && e.code == 400) {
                        if (!e.needsImageSize) throw e
                        return test("openai_size")
                    }
                    return null
                }
            }
            learned[key]?.let { test(it)?.let { result -> return result } }
            if (refs.isNotEmpty()) {
                for (route in listOf(
                    "openai_edits_json_objs", "openai_edits", "openai_edits_array", "openai_edits_json_strs",
                    "openai_top", "openai_extra", "openai_init_image", "openai_chat_ref",
                )) {
                    test(route)?.let { return it }
                }
            }
            return test("openai_gen") ?: test("openai_chat") ?: throw ImageSynthException(AiModelTestCategory.BAD_MODEL)
        }

        suspend fun attempt(route: String): ImageGenResult {
            val accepted = acceptedCount(route)
            val usesRef = accepted > 0
            val selected = JsonArray(images.take(accepted))
            val prompt = input.renderPrompt(accepted)
            val result = when (route) {
                "openai_edits_json_objs", "openai_edits_json_strs" -> request(builder("images/edits"), buildJsonObject {
                    put("model", model); put("prompt", prompt); put("size", size)
                    if (route == "openai_edits_json_objs") {
                        put("n", 1); put("watermark", false); put("response_format", "url")
                        putJsonArray("images") { selected.forEach { uri -> addJsonObject { put("image_url", uri) } } }
                    } else put("image", selected)
                })
                "openai_edits", "openai_edits_array" -> {
                    val field = if (route == "openai_edits_array") "image[]" else "image"
                    val form = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("model", model)
                        .addFormDataPart("prompt", prompt).addFormDataPart("size", size)
                    refs.take(accepted).forEachIndexed { i, bytes -> form.addFormDataPart(field, "ref$i.jpg", bytes.toRequestBody(jpeg)) }
                    request(builder("images/edits").post(form.build()))
                }
                "openai_chat", "openai_chat_ref" -> request(builder("chat/completions"), buildJsonObject {
                    put("model", model)
                    putJsonArray("messages") { addJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            addJsonObject { put("type", "text"); put("text", prompt) }
                            if (usesRef) selected.forEach { uri -> addJsonObject {
                                put("type", "image_url"); putJsonObject("image_url") { put("url", uri) }
                            } }
                        }
                    } }
                })
                else -> request(builder("images/generations"), buildJsonObject {
                    put("model", model); put("prompt", prompt)
                    when (route) {
                        "agnes_gen" -> {
                            put("size", "1K"); put("ratio", aspect)
                            putJsonObject("extra_body") {
                                put("response_format", "url")
                                if (usesRef) put("image", selected)
                            }
                        }
                        "siliconflow_image" -> {
                            put("image_size", imageSize); put("negative_prompt", input.negativePrompt)
                            if (usesRef) putJsonArray("images") {
                                selected.forEach { uri -> addJsonObject { put("url", uri) } }
                            }
                        }
                        "openai_init_image" -> {
                            put("size", size)
                            if (usesRef) { put("image_url", selected.first()); put("init_image", selected.first()) }
                        }
                        "openai_size" -> put("image_size", imageSize)
                        else -> {
                            put("size", size)
                            if (platform == "sensenova_image") {
                                put("watermark", false); put("response_format", "url")
                            }
                            if (usesRef && route == "openai_extra") putJsonObject("extra_body") {
                                put("image", selected)
                            } else if (usesRef) put("image", selected)
                        }
                    }
                })
            }
            val limit = when {
                !usesRef -> "0"
                else -> knownReferenceLimit(route)?.toString() ?: "未知"
            }
            return extract(result, route, timeoutMs).copy(refsUsed = accepted, referenceLimit = limit)
        }

        suspend fun gemini(): ImageGenResult {
            val accepted = acceptedCount("gemini_native")
            val id = URLEncoder.encode(model.removePrefix("models/"), "UTF-8").replace("+", "%20")
            val result = request(builder("models/$id:generateContent"), buildJsonObject {
                putJsonArray("contents") { addJsonObject { putJsonArray("parts") {
                    encoded.take(accepted).forEachIndexed { index, data ->
                        val actor = input.referenceBindings.getOrNull(index).orEmpty()
                        val label = if (actor.isNotBlank()) "参考图${index + 1} = $actor" else
                            input.referenceLabels.getOrNull(index).orEmpty().ifBlank { "参考图${index + 1}：" }
                        addJsonObject { put("text", label) }
                        addJsonObject { putJsonObject("inlineData") {
                            put("mimeType", "image/jpeg"); put("data", data)
                        } }
                    }
                    addJsonObject { put("text", input.renderPrompt(accepted)) }
                } } }
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add("IMAGE"); add("TEXT") }
                    putJsonObject("imageConfig") { put("aspectRatio", aspect) }
                }
            })
            return extract(result, "gemini_native", timeoutMs).copy(refsUsed = accepted,
                referenceLimit = if (accepted == 0) "0" else knownReferenceLimit("gemini_native")?.toString() ?: "未知")
        }

        suspend fun wanx(): ImageGenResult {
            val submit = builder("services/aigc/text2image/image-synthesis").header("X-DashScope-Async", "enable")
            var id = asyncIds[asyncKey]
            if (id == null) {
                val response = try {
                    request(submit, buildJsonObject {
                        put("model", model)
                        putJsonObject("input") { put("prompt", input.renderPrompt(0)); put("negative_prompt", input.negativePrompt) }
                        putJsonObject("parameters") { put("size", imageSize.replace('x', '*')); put("n", 1) }
                    })
                } catch (e: CancellationException) { throw e }
                catch (e: ModelFailure) {
                    val status = e.statusCode
                    if (status == 200 || status in 400..499 && status != 408) throw e
                    throw UnconfirmedMediaTask()
                } catch (_: Exception) { throw UnconfirmedMediaTask() }
                id = ((response["output"] as? JsonObject)?.get("task_id") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }
                    ?: throw UnconfirmedMediaTask()
                asyncIds[asyncKey] = id
            }
            while (true) {
                delay(3000)
                val output = request(builder("tasks/$id").get()).getValue("output").jsonObject
                if (output.containsKey("task_id") && (output["task_id"] as? JsonPrimitive)?.contentOrNull != id)
                    throw ModelFailure("图像查询返回了不同的任务编号", FailureKind.TERMINAL)
                when ((output["task_status"] as? JsonPrimitive)?.contentOrNull) {
                    "SUCCEEDED" -> {
                        val image = extract(output, "dashscope_wanx", timeoutMs).copy(referenceLimit = "0")
                        asyncIds.remove(asyncKey, id)
                        return image
                    }
                    "PENDING", "RUNNING" -> Unit
                    "CANCELED", "CANCELLED", "FAILED" -> {
                        asyncIds.remove(asyncKey, id)
                        throw ModelFailure("图像任务执行失败", FailureKind.TERMINAL)
                    }
                    else -> throw ModelFailure("图像查询未返回可识别的状态", FailureKind.VALIDATION)
                }
            }
        }
    }

    private suspend fun extract(obj: JsonObject, route: String, timeoutMs: Long): ImageGenResult {
        fun JsonObject.firstObject(name: String) = (get(name) as? JsonArray)?.firstOrNull() as? JsonObject
        fun encoded(data: String, mime: String = "image/png"): ImageGenResult {
            val bytes = Base64.getDecoder().decode(data.substringAfter("base64,").filterNot(Char::isWhitespace))
            require(bytes.isNotEmpty())
            return validateImage(bytes, mime, route)
        }
        suspend fun media(text: String): ImageGenResult? {
            dataUri.find(text)?.let { return encoded(it.groupValues[2], it.groupValues[1]) }
            val url = link.find(text)?.value ?: return null
            // 下载新建匿名请求，凭据不跟随跨域 URL。
            val bytes = read(Request.Builder().url(url).build(), download = true, timeoutMs = timeoutMs)
            require(bytes.isNotEmpty())
            if (bytes.copyOfRange(0, minOf(64, bytes.size)).decodeToString().trimStart().startsWith('{')) {
                val body = bytes.decodeToString()
                if (ModelErrors.businessFailure(JSONObject(body)))
                    throw ModelFailure(ModelErrors.describe("图片下载 GET", 200, body), ModelErrors.businessKind(body), 200)
            }
            val mime = when {
                bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
                bytes.size >= 12 && bytes.copyOfRange(0, 4).decodeToString() == "RIFF" && bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
                else -> "image/png"
            }
            return validateImage(bytes, mime, route)
        }
        for (key in listOf("data", "images", "results")) {
            val row = obj.firstObject(key) ?: continue
            row["b64_json"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return encoded(it) }
            media(row["url"]?.jsonPrimitive?.contentOrNull.orEmpty())?.let { return it }
        }
        val parts = obj.firstObject("candidates")?.get("content")?.jsonObject?.get("parts") as? JsonArray
        for (part in parts.orEmpty()) {
            val inline = part.jsonObject["inlineData"]?.jsonObject ?: continue
            inline["data"]?.jsonPrimitive?.contentOrNull?.let {
                return encoded(it, inline["mimeType"]?.jsonPrimitive?.contentOrNull ?: "image/png")
            }
        }
        val message = obj.firstObject("choices")?.get("message")?.jsonObject
        val content = message?.get("content")
        if (content is JsonPrimitive) media(content.content)?.let { return it }
        for (item in (content as? JsonArray).orEmpty() + (message?.get("images") as? JsonArray).orEmpty()) {
            val row = item as? JsonObject ?: continue
            val uri = row["image_url"]
            media(if (uri is JsonObject) uri["url"]?.jsonPrimitive?.content.orEmpty()
                else (uri ?: row["text"])?.jsonPrimitive?.content.orEmpty())?.let { return it }
        }
        throw ImageSynthException(AiModelTestCategory.OTHER)
    }

    private fun validateImage(bytes: ByteArray, mime: String, route: String): ImageGenResult {
        val validMagic = when (mime.lowercase()) {
            "image/jpeg" -> bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
            "image/webp" -> bytes.size >= 12 && bytes.copyOfRange(0, 4).decodeToString() == "RIFF" && bytes.copyOfRange(8, 12).decodeToString() == "WEBP"
            "image/png" -> bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(137.toByte(),80,78,71,13,10,26,10))
            else -> false
        }
        if (!validMagic) throw ImageSynthException(AiModelTestCategory.OTHER, kind = FailureKind.VALIDATION)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth.toLong() * bounds.outHeight > 40_000_000L)
            throw ImageSynthException(AiModelTestCategory.OTHER, kind = FailureKind.VALIDATION)
        val sample = generateSequence(1) { it * 2 }
            .takeWhile { maxOf(bounds.outWidth, bounds.outHeight) / it > 2048 }.lastOrNull() ?: 1
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw ImageSynthException(AiModelTestCategory.OTHER, kind = FailureKind.VALIDATION)
        bitmap.recycle()
        return ImageGenResult(bytes, mime.lowercase(), 0, route)
    }

    private fun protocolMismatch(status: Int, detail: String): Boolean {
        if (status !in setOf(400, 404, 405, 415, 422, 501) || ModelErrors.exhausted(detail)) return false
        val text = detail.lowercase()
        if (listOf("permission", "denied", "forbidden", "unauthor", "api_key", "authenticat", "rate_limit", "policy",
                "safety", "moderation", "content_filter", "model_not_found", "model not found", "权限", "鉴权", "违规", "敏感", "限流").any(text::contains)) return false
        return status in setOf(404, 405, 415, 501) || listOf("unknown field", "unknown parameter", "unrecognized request argument",
            "unsupported parameter", "unsupported media type", "unexpected field", "field required", "extra_forbidden",
            "image_size", "multipart/form-data", "不支持的字段", "未知参数").any(text::contains)
    }

    private suspend fun read(req: Request, download: Boolean = false, timeoutMs: Long = 0L): ByteArray = suspendCancellableCoroutine { cont ->
        val client = (if (download) downloads else http).newBuilder()
            .connectTimeout(0, TimeUnit.MILLISECONDS).writeTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS).callTimeout(0, TimeUnit.MILLISECONDS).build()
        val call = client.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                try {
                    val bytes = response.use {
                        if (!it.isSuccessful) {
                            val detail = it.peekBody(4096).string()
                            val category = AiModelTestCategory.classify(it.code, detail)
                            val mismatch = !download && protocolMismatch(it.code, detail)
                            throw ImageSynthException(category, it.code, detail.contains("image_size", true), mismatch,
                                kind = ModelErrors.kind(it.code, detail),
                                safeReason = ModelErrors.describe(if (download) "图片下载 GET" else "生图 ${req.method}", it.code, detail))
                        }
                        val limit = 128L shl 20
                        val source = requireNotNull(it.body).source()
                        val buffer = Buffer()
                        var total = 0L
                        while (total <= limit && !source.exhausted()) {
                            val read = source.read(buffer, minOf(8192L, limit + 1 - total))
                            if (read <= 0L) break
                            total += read
                        }
                        require(total <= limit)
                        buffer.readByteArray()
                    }
                    cont.resume(bytes)
                } catch (e: Exception) { cont.resumeWithException(e) }
            }
        })
    }
}
