package io.legado.app.help.readaloud.visual

import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelTestCategory
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.ImageSynthPlatforms
import io.legado.app.help.readaloud.analysis.FailureKind
import io.legado.app.help.readaloud.analysis.ModelFailure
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
)

data class ImageGenResult(val bytes: ByteArray, val mimeType: String, val latencyMs: Long, val routeUsed: String,
    val refsUsed: Int = 0, val referenceLimit: String = "未知",
    /** Provider-side adoption is normally not exposed by the API; never infer it from our request. */
    val serverReferenceCount: String = "未知")

/** 外部响应、下载链接、请求头和异常 cause 均不带出网络层。 */
internal class ImageSynthException(
    val category: String, val code: Int = 0, val needsImageSize: Boolean = false,
    kind: FailureKind = when {
        code > 0 -> io.legado.app.help.readaloud.analysis.ModelErrors.kind(code, category)
        category == AiModelTestCategory.NETWORK || category == AiModelTestCategory.RATE_LIMIT -> FailureKind.RESPONSE
        category == AiModelTestCategory.OTHER -> FailureKind.VALIDATION
        else -> FailureKind.TERMINAL
    },
) : ModelFailure(AiModelTestCategory.label(category) + if (code > 0) " (HTTP $code)" else "", kind)

fun interface ImageSynthClient {
    suspend fun synthesize(provider: AiProvider, model: AiModelEntry, input: ImageGenRequest): ImageGenResult
}

class ImageSynthClients : ImageSynthClient {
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
            catch (e: ImageSynthException) { throw e }
            catch (_: IOException) { throw ImageSynthException(AiModelTestCategory.NETWORK) }
            catch (_: Exception) { throw ImageSynthException(AiModelTestCategory.OTHER) }
        }

    private inner class Session(val provider: AiProvider, val model: String, val input: ImageGenRequest, val timeoutMs: Long) {
        val base = provider.baseUrl.trim().trimEnd('/')
        val platform = ImageSynthPlatforms.effectivePlatform(provider)
        private val knownSiliconFlowEditModel = model.trim().lowercase() in setOf(
            "sensenova/sensenova-u1.6-8b-mot", "qwen/qwen-image-edit-2509",
            "qwen/qwen-image-edit", "kwai-kolors/kolors",
        )
        val refs = input.referenceImages.filter {
            (provider.supportsImg2Img || platform in setOf("volc_seedream", "sensenova_image", "gemini_image") ||
                platform == "siliconflow_image" && knownSiliconFlowEditModel) && platform != "dashscope_wanx"
        }
        private val asyncKey = Triple(provider.id, model, input.taskLabel.ifBlank { input.prompt.hashCode().toString() })
        val encoded by lazy { refs.map { Base64.getEncoder().encodeToString(it) } }
        val images by lazy { JsonArray(encoded.map { JsonPrimitive("data:image/jpeg;base64,$it") }) }
        val aspect = input.aspect
        val size = when (aspect) { "16:9" -> "1312x736"; "9:16" -> "736x1312"; else -> "1024x1024" }
        val imageSize = when (aspect) { "16:9" -> "1280x720"; "9:16" -> "720x1280"; else -> "1024x1024" }
        private fun knownReferenceLimit(route: String): Int? = when (route) {
            "openai_init_image" -> 1
            "siliconflow_image" -> when {
                !knownSiliconFlowEditModel -> null
                model.trim().equals("sensenova/sensenova-u1.6-8b-mot", ignoreCase = true) -> 4
                model.trim().equals("qwen/qwen-image-edit-2509", ignoreCase = true) -> 3
                else -> 1
            }
            else -> null
        }

        fun acceptedCount(route: String): Int {
            val usesRef = refs.isNotEmpty() && route !in setOf("openai_gen", "openai_size", "openai_chat", "wanx_native")
            if (!usesRef) return 0
            return knownReferenceLimit(route)?.let { minOf(it, refs.size) } ?: refs.size
        }

        fun prompt(accepted: Int): String {
            val out = StringBuilder(input.prompt)
            val names = input.referenceBindings.take(accepted)
            val kinds = input.referenceKinds.take(accepted)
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
                addAll(input.unreferencedDescriptions)
                if (accepted < input.referenceBindings.size) addAll(input.referenceBindings.drop(accepted))
            }.distinct()
            if (omitted.isNotEmpty()) out.append("无参考图角色：").append(omitted.joinToString("；")).append("。")
            if (accepted == 0 && input.referenceImages.isNotEmpty())
                out.append("严格按上述外貌档案固定五官与发色，保持同一人物。")
            return out.toString()
        }

        fun builder(path: String) = Request.Builder().url("$base/$path").apply {
            if (platform == "gemini_image") header("x-goog-api-key", provider.apiKey)
            else header("Authorization", "Bearer ${provider.apiKey}")
        }

        suspend fun request(builder: Request.Builder, body: JsonObject? = null): JsonObject {
            if (body != null) builder.post(body.toString().toRequestBody(json))
            val raw = read(builder.build(), timeoutMs = timeoutMs).decodeToString()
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
            val accepted = acceptedCount(route)
            val usesRef = accepted > 0
            val prompt = prompt(accepted)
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
                    refs.take(accepted).forEachIndexed { i, bytes -> form.addFormDataPart(field, "ref$i.jpg", bytes.toRequestBody(jpeg)) }
                    request(builder("images/edits").post(form.build()))
                }
                "openai_chat", "openai_chat_ref" -> request(builder("chat/completions"), buildJsonObject {
                    put("model", model)
                    putJsonArray("messages") { addJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            addJsonObject { put("type", "text"); put("text", prompt) }
                            if (usesRef) images.take(accepted).forEach { uri -> addJsonObject {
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
                            if (usesRef) putJsonArray("images") {
                                images.take(accepted).forEach { uri -> addJsonObject { put("url", uri) } }
                            }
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
                            if (usesRef && route == "openai_extra") putJsonObject("extra_body") {
                                putJsonArray("image") { images.take(accepted).forEach { add(it) } }
                            } else if (usesRef || route=="volc_seedream"&&refs.isNotEmpty())
                                putJsonArray("image") { images.take(accepted).forEach { add(it) } }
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
            val id = URLEncoder.encode(model.removePrefix("models/"), "UTF-8").replace("+", "%20")
            val result = request(builder("models/$id:generateContent"), buildJsonObject {
                putJsonArray("contents") { addJsonObject { putJsonArray("parts") {
                    encoded.forEachIndexed { index, data ->
                        val actor = input.referenceBindings.getOrNull(index).orEmpty()
                        val label = if (actor.isNotBlank()) "参考图${index + 1} = $actor" else
                            input.referenceLabels.getOrNull(index).orEmpty().ifBlank { "参考图${index + 1}：" }
                        addJsonObject { put("text", label) }
                        addJsonObject { putJsonObject("inlineData") {
                            put("mimeType", "image/jpeg"); put("data", data)
                        } }
                    }
                    addJsonObject { put("text", prompt(refs.size)) }
                } } }
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add("IMAGE"); add("TEXT") }
                    putJsonObject("imageConfig") { put("aspectRatio", aspect) }
                }
            })
            return extract(result, "gemini_native", timeoutMs).copy(refsUsed = refs.size)
        }

        suspend fun wanx(): ImageGenResult {
            val submit = builder("services/aigc/text2image/image-synthesis").header("X-DashScope-Async", "enable")
            var id = asyncIds[asyncKey]
            if (id == null) {
                val response = try {
                    request(submit, buildJsonObject {
                        put("model", model)
                        putJsonObject("input") { put("prompt", prompt(0)); put("negative_prompt", input.negativePrompt) }
                        putJsonObject("parameters") { put("size", imageSize.replace('x', '*')); put("n", 1) }
                    })
                } catch (e: ImageSynthException) {
                    if (e.code in 500..599 || e.code == 0) throw ModelFailure("图像任务创建结果不确定，已停止以免重复提交", FailureKind.TERMINAL)
                    throw e
                }
                id = response["output"]?.jsonObject?.get("task_id")?.jsonPrimitive?.contentOrNull
                if (id.isNullOrBlank() || !id.matches(Regex("[A-Za-z0-9_-]+")))
                    throw ModelFailure("图像任务创建结果不确定，未取得任务编号", FailureKind.TERMINAL)
                asyncIds[asyncKey] = id
            }
            while (true) {
                delay(3000)
                val output = request(builder("tasks/$id").get()).getValue("output").jsonObject
                when (output["task_status"]?.jsonPrimitive?.content) {
                    "SUCCEEDED" -> { asyncIds.remove(asyncKey); return extract(output, "dashscope_wanx", timeoutMs) }
                    "PENDING", "RUNNING" -> Unit
                    else -> { asyncIds.remove(asyncKey); throw ImageSynthException(AiModelTestCategory.classify(0, output.toString())) }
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
