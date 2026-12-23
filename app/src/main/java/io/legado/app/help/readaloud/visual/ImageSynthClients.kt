package io.legado.app.help.readaloud.visual

import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelTestCategory
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.ImageSynthPlatforms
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
)

data class ImageGenResult(val bytes: ByteArray, val mimeType: String, val latencyMs: Long, val routeUsed: String, val refsUsed: Int = 0)

/** 外部响应、下载链接、请求头和异常 cause 均不带出网络层。 */
class ImageSynthException(
    val category: String, val code: Int = 0, val needsImageSize: Boolean = false,
) : IOException(AiModelTestCategory.label(category) + if (code > 0) " (HTTP $code)" else "")

fun interface ImageSynthClient {
    suspend fun synthesize(provider: AiProvider, model: AiModelEntry, input: ImageGenRequest): ImageGenResult
}

class ImageSynthClients : ImageSynthClient {
    private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(0, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS).build().apply { dispatcher.maxRequestsPerHost = 8 }
    private val downloads = http.newBuilder().followRedirects(true).build()
    private val learned = ConcurrentHashMap<Triple<String, String, Boolean>, String>()
    private val jpeg = "image/jpeg".toMediaType()
    private val json = "application/json; charset=utf-8".toMediaType()
    private val dataUri = Regex("data:(image/[A-Za-z0-9.+-]+);base64,([A-Za-z0-9+/=_-]+)")
    private val link = Regex("https?://[^\\s)\\]<>\"]+")

    override suspend fun synthesize(provider: AiProvider, model: AiModelEntry, input: ImageGenRequest): ImageGenResult =
        withContext(Dispatchers.IO) {
            if (provider.apiKey.isBlank()) throw ImageSynthException(AiModelTestCategory.AUTH)
            val start = System.nanoTime()
            try {
                val session = Session(provider, model.modelId, input)
                val result = if (model.timeoutMs == 0L) session.generate()
                else withTimeoutOrNull(model.timeoutMs) { session.generate() }
                    ?: throw ImageSynthException(AiModelTestCategory.NETWORK)
                result.copy(latencyMs = (System.nanoTime() - start) / 1_000_000)
            } catch (e: CancellationException) { throw e }
            catch (e: ImageSynthException) { throw e }
            catch (_: IOException) { throw ImageSynthException(AiModelTestCategory.NETWORK) }
            catch (_: Exception) { throw ImageSynthException(AiModelTestCategory.OTHER) }
        }

    private inner class Session(val provider: AiProvider, val model: String, val input: ImageGenRequest) {
        val base = provider.baseUrl.trim().trimEnd('/')
        val platform = ImageSynthPlatforms.effectivePlatform(provider)
        val refs = input.referenceImages.take(2).filter { (provider.supportsImg2Img || platform == "volc_seedream" || platform == "sensenova_image") && platform != "dashscope_wanx" }
        val encoded by lazy { refs.map { Base64.getEncoder().encodeToString(it) } }
        val images by lazy { JsonArray(encoded.map { JsonPrimitive("data:image/jpeg;base64,$it") }) }
        val aspect = input.aspect
        val size = when (aspect) { "16:9" -> "1312x736"; "9:16" -> "736x1312"; else -> "1024x1024" }
        val imageSize = when (aspect) { "16:9" -> "1280x720"; "9:16" -> "720x1280"; else -> "1024x1024" }
        fun prompt(reference: Boolean): String = if (!reference && input.referenceImages.isNotEmpty())
            input.prompt + "。严格按上述外貌档案固定五官与发色，保持同一人物。" else input.prompt

        fun builder(path: String) = Request.Builder().url("$base/$path").apply {
            if (platform == "gemini_image") header("x-goog-api-key", provider.apiKey)
            else header("Authorization", "Bearer ${provider.apiKey}")
        }

        suspend fun request(builder: Request.Builder, body: JsonObject? = null): JsonObject {
            if (body != null) builder.post(body.toString().toRequestBody(json))
            val raw = read(builder.build()).decodeToString()
            val obj = Json.parseToJsonElement(raw).jsonObject
            val error=obj["error"]
            if(error!=null&&error!=JsonNull&&error !is JsonObject||error is JsonObject&&error.isNotEmpty()) {
                val detail=error.toString().replace(provider.apiKey,"***").take(2048)
                throw ImageSynthException(AiModelTestCategory.classify(0,detail))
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
                    if (e.category in setOf(AiModelTestCategory.QUOTA, AiModelTestCategory.RATE_LIMIT, AiModelTestCategory.AUTH) ||
                        e.code !in setOf(400, 404, 405, 415, 422, 501)) throw e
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
            val usesRef = refs.isNotEmpty() && route !in setOf("openai_gen", "openai_size", "openai_chat")
            val prompt = prompt(usesRef)
            val result = when (route) {
                "openai_edits_json_objs", "openai_edits_json_strs" -> request(builder("images/edits"), buildJsonObject {
                    put("model", model); put("prompt", prompt); put("size", size)
                    if (route == "openai_edits_json_objs") {
                        put("n", 1); put("watermark", false); put("response_format", "url")
                        putJsonArray("images") { images.forEach { uri -> addJsonObject { put("image_url", uri) } } }
                    } else put("image", images)
                })
                "openai_edits", "openai_edits_array" -> {
                    val field = if (route == "openai_edits_array") "image[]" else "image"
                    val form = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("model", model)
                        .addFormDataPart("prompt", prompt).addFormDataPart("size", size)
                    refs.forEachIndexed { i, bytes -> form.addFormDataPart(field, "ref$i.jpg", bytes.toRequestBody(jpeg)) }
                    request(builder("images/edits").post(form.build()))
                }
                "openai_chat", "openai_chat_ref" -> request(builder("chat/completions"), buildJsonObject {
                    put("model", model)
                    putJsonArray("messages") { addJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            addJsonObject { put("type", "text"); put("text", prompt) }
                            if (usesRef) images.forEach { uri -> addJsonObject {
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
                                if (usesRef) put("image", images)
                            }
                        }
                        "siliconflow_image" -> {
                            put("image_size", imageSize); put("negative_prompt", input.negativePrompt)
                            if (usesRef) put("image", images.first())
                        }
                        "openai_init_image" -> {
                            put("size", size); put("image_url", images.first()); put("init_image", images.first())
                        }
                        "openai_size" -> put("image_size", imageSize)
                        else -> {
                            put("size", size)
                            if (platform == "sensenova_image") {
                                put("watermark", false); put("response_format", "url")
                            }
                            if (usesRef && route == "openai_extra") putJsonObject("extra_body") { put("image", images) }
                            else if (usesRef || route=="volc_seedream"&&refs.isNotEmpty()) put("image", images)
                        }
                    }
                })
            }
            val count = when {
                !usesRef -> 0
                route == "siliconflow_image" || route == "openai_init_image" -> 1
                else -> refs.size
            }
            return extract(result, route).copy(refsUsed = count)
        }

        suspend fun gemini(): ImageGenResult {
            val id = URLEncoder.encode(model.removePrefix("models/"), "UTF-8").replace("+", "%20")
            val result = request(builder("models/$id:generateContent"), buildJsonObject {
                putJsonArray("contents") { addJsonObject { putJsonArray("parts") {
                    encoded.forEachIndexed { index, data ->
                        val label = input.referenceLabels.getOrNull(index).orEmpty().ifBlank { "参考图${index + 1}：" }
                        addJsonObject { put("text", label) }
                        addJsonObject { putJsonObject("inlineData") {
                            put("mimeType", "image/jpeg"); put("data", data)
                        } }
                    }
                    addJsonObject { put("text", prompt(refs.isNotEmpty())) }
                } } }
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add("IMAGE"); add("TEXT") }
                    putJsonObject("imageConfig") { put("aspectRatio", aspect) }
                }
            })
            return extract(result, "gemini_native").copy(refsUsed = refs.size)
        }

        suspend fun wanx(): ImageGenResult {
            val submit = builder("services/aigc/text2image/image-synthesis").header("X-DashScope-Async", "enable")
            val id = request(submit, buildJsonObject {
                put("model", model)
                putJsonObject("input") { put("prompt", prompt(false)); put("negative_prompt", input.negativePrompt) }
                putJsonObject("parameters") { put("size", imageSize.replace('x', '*')); put("n", 1) }
            })["output"]?.jsonObject?.get("task_id")?.jsonPrimitive?.content.orEmpty()
            require(id.matches(Regex("[A-Za-z0-9_-]+")))
            while (true) {
                delay(3000)
                val output = request(builder("tasks/$id").get()).getValue("output").jsonObject
                when (output["task_status"]?.jsonPrimitive?.content) {
                    "SUCCEEDED" -> return extract(output, "dashscope_wanx")
                    "PENDING", "RUNNING" -> Unit
                    else -> throw ImageSynthException(AiModelTestCategory.classify(0, output.toString()))
                }
            }
        }
    }

    private suspend fun extract(obj: JsonObject, route: String): ImageGenResult {
        fun JsonObject.firstObject(name: String) = (get(name) as? JsonArray)?.firstOrNull() as? JsonObject
        fun encoded(data: String, mime: String = "image/png"): ImageGenResult {
            val bytes = Base64.getDecoder().decode(data.substringAfter("base64,").filterNot(Char::isWhitespace))
            require(bytes.isNotEmpty())
            return ImageGenResult(bytes, mime, 0, route)
        }
        suspend fun media(text: String): ImageGenResult? {
            dataUri.find(text)?.let { return encoded(it.groupValues[2], it.groupValues[1]) }
            val url = link.find(text)?.value ?: return null
            // 下载新建匿名请求，凭据不跟随跨域 URL。
            val bytes = read(Request.Builder().url(url).build(), download = true)
            require(bytes.isNotEmpty())
            val mime = when (bytes[0].toInt() and 255) { 255 -> "image/jpeg"; 82 -> "image/webp"; else -> "image/png" }
            return ImageGenResult(bytes, mime, 0, route)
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

    private suspend fun read(req: Request, download: Boolean = false): ByteArray = suspendCancellableCoroutine { cont ->
        val call = (if (download) downloads else http).newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                try {
                    val bytes = response.use {
                        if (!it.isSuccessful) {
                            val detail = it.peekBody(4096).string()
                            throw ImageSynthException(AiModelTestCategory.classify(it.code, detail),
                                if (download) 0 else it.code, detail.contains("image_size", true))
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
