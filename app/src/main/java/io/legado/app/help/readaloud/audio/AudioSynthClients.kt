package io.legado.app.help.readaloud.audio

import java.util.Base64
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.AudioSynthPlatforms
import io.legado.app.data.repository.readCancellable
import io.legado.app.help.readaloud.analysis.UnconfirmedMediaTask
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import io.legado.app.help.readaloud.analysis.FailureKind
import io.legado.app.help.readaloud.analysis.ModelErrors
import io.legado.app.help.readaloud.analysis.ModelFailure
import io.legado.app.help.readaloud.analysis.ModelAttempts
import io.legado.app.help.readaloud.voice.VoiceRefAudioProcessor

/**
 * B33.3c · 音频合成平台生成适配器（缺失补缺用）。
 *
 * 契约（工作区实测 + 官方文档，见《B33 施工方案》§8.7/§8.8）：
 *  - 阶跃 Gen  ：`POST /v1/audio/generate`（同步直出 mp3；sample_rate=48000；`return_url` 模式为 JSON `data.url`）
 *  - 阶跃 Music：`POST /v1/audio/music/submit` + `POST /v1/audio/music/query` 轮询（SUCCESS 的 `audio` 为 base64 mp3）
 *  - SenseAudio SFX  ：`POST /v1/sound-effects/generations`（同步 1~4 变体 → `items[0].audio_url`）
 *  - SenseAudio A1   ：`POST /v1/audio/generate`（`prompt` 编排出片 → 顶层 `audio_url`）
 *  - SenseAudio Music：`POST /v2/music/song/create` + `GET /v1/music/song/pending/{task_id}` 轮询（SUCCESS → `response.data[0].audio_url`）
 *  - ElevenLabs：`POST /v1/sound-generation`（直出音频字节）
 *  - 端点统一经 [AudioSynthPlatforms.endpoint] 归一：BaseUrl 带/不带 `/v1` 均可，防 `v1/v1` 双段 404。
 *
 * 先耗用实际模型预算；异步创建未确认时 [AudioSynthQueue] 停止，不再跨模型重建。
 */
object AudioSynthClients {

    data class GenResult(val bytes: ByteArray, val detail: String)

    private const val MUSIC_POLL_MS = 6_000L

    private val JSON_TYPE = "application/json".toMediaType()
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).build()
    private val musicTaskIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun clientFor(model: AiModelEntry): OkHttpClient {
        val ms = model.timeoutMs
        return http.newBuilder()
            .connectTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(ms, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun validAudio(bytes: ByteArray, detail: String): GenResult {
        try {
            val clip = VoiceRefAudioProcessor.normalize(bytes)
            if (clip.ext != "mp3") throw ModelFailure("音效或音乐容器不是 MP3", FailureKind.VALIDATION)
            return GenResult(bytes, detail)
        } catch (e: ModelFailure) { throw e }
        catch (_: Exception) { throw ModelFailure("音效或音乐音频无效、截断或无法解码", FailureKind.VALIDATION) }
    }

    /** 完整读取由取消钩子保护，避免收到响应头后无限挂起。 */
    private data class AudioResponse(val code: Int, val contentType: String, val bytes: ByteArray) {
        val isSuccessful get() = code in 200..299
        val text get() = bytes.decodeToString()
        val isJson get() = contentType.contains("json", true) ||
            bytes.decodeToString(endIndex = minOf(bytes.size, 64)).trimStart('\uFEFF', ' ', '\n', '\r', '\t').startsWith('{')
    }

    private fun AudioResponse.json(): JSONObject = try {
        JSONObject(text.trimStart('\uFEFF', ' ', '\n', '\r', '\t'))
    } catch (_: Exception) { throw ModelFailure("音频响应不是完整 JSON", FailureKind.VALIDATION) }

    private suspend fun OkHttpClient.fetch(request: Request) = newCall(request).readCancellable {
        AudioResponse(it.code, it.header("Content-Type").orEmpty(), it.body.bytes())
    }.also { response ->
        val step = "音频 ${request.method}"
        if (!response.isSuccessful) throw ModelFailure(ModelErrors.describe(step, response.code, response.text),
            ModelErrors.kind(response.code, response.text), response.code)
        // A 200 can carry a business refusal even if its content type claims to be audio.
        if (response.isJson) {
            val root = response.json()
            for (obj in listOfNotNull(root, root.optJSONObject("data"), root.optJSONObject("response"), root.optJSONObject("output"))) {
                if (ModelErrors.businessFailure(obj)) {
                    val body = obj.toString()
                    throw ModelFailure(ModelErrors.describe(step, response.code, body), ModelErrors.businessKind(body), response.code)
                }
            }
        }
    }

    /** 按平台生成一条音频；成功返回 mp3 字节。desc=Ai 导演生成描述（提示词 desc 优先，见 [AudioPrompts]） */
    suspend fun generate(
        provider: AiProvider,
        model: AiModelEntry,
        lane: SynthLane,
        keyword: String,
        desc: String = "",
    ): Result<GenResult> = withContext(Dispatchers.IO) {
        runCatching {
            val platform = AudioSynthPlatforms.effectivePlatform(provider)
            val base = provider.baseUrl.trim().trimEnd('/').ifBlank {
                AudioSynthPlatforms.templateOf(platform)?.baseUrl.orEmpty()
            }
            require(base.isNotBlank()) { "BaseUrl 为空" }
            require(provider.apiKey.isNotBlank()) { "未填写 API Key" }
            val prompt = AudioPrompts.of(lane, keyword, desc)
            val client = clientFor(model)
            val attempts = ModelAttempts(model)
            val result = try { attempts.run {
                try {
                    when (platform) {
                        AudioSynthPlatforms.PLATFORM_STEPFUN ->
                            if (isMusicModel(model.modelId)) {
                                music(base, provider, model, prompt, client, stepfun = true)
                            } else {
                                stepfunGen(base, provider.apiKey, model, prompt, client)
                            }

                        AudioSynthPlatforms.PLATFORM_SENSEAUDIO -> when {
                            isMusicModel(model.modelId) ->
                                music(base, provider, model, prompt, client, stepfun = false)

                            isAudioGenModel(model.modelId) ->
                                senseAudioGenerate(base, provider.apiKey, model, prompt, client)

                            else -> senseSfx(base, provider.apiKey, model, lane, keyword, client, desc)
                        }

                        AudioSynthPlatforms.PLATFORM_ELEVENLABS ->
                            elevenLabsSfx(base, provider.apiKey, model, prompt, client)

                        else -> error("自定义平台暂不支持自动生成")
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: ModelFailure) { throw e }
                catch (_: IOException) { throw ModelFailure("音频请求中断或读取超时", FailureKind.RESPONSE) }
                catch (_: Exception) { throw ModelFailure("音频响应或下载地址无效", FailureKind.VALIDATION) }
            } } catch (e: UnconfirmedMediaTask) { throw e }
            catch (e: ModelFailure) { throw ModelFailure("${e.message} · ${attempts.summary()}", e.kind, e.statusCode) }
            result.copy(detail = "${result.detail} · ${attempts.summary()}")
        }.recoverCatching { e ->
            if (e is CancellationException || e is ModelFailure) throw e
            throw ModelFailure("音频配置不可用，请检查平台和模型", FailureKind.TERMINAL)
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun isMusicModel(modelId: String): Boolean =
        modelId.contains("music", ignoreCase = true)

    private fun isAudioGenModel(modelId: String): Boolean =
        modelId.trim().lowercase().startsWith("senseaudio-a1")

    // ------------------------------------------------------------ 阶跃

    private suspend fun stepfunGen(
        base: String,
        key: String,
        model: AiModelEntry,
        prompt: String,
        client: OkHttpClient,
    ): GenResult {
        val body = JSONObject().apply {
            put("model", model.modelId)
            put("task", "text_to_audio")
            put("scripts", JSONArray().put(JSONObject().put("text", prompt)))
            put("response_format", "mp3")
            put("sample_rate", 48000)
        }.toString()
        val req = Request.Builder()
            .url(AudioSynthPlatforms.endpoint(base, "/v1/audio/generate"))
            .addHeader("Authorization", "Bearer $key")
            .post(body.toRequestBody(JSON_TYPE))
            .build()
        val resp = client.fetch(req)
        if (resp.isJson) return extractAudioFromJson(resp.json(), client)
        return validAudio(resp.bytes, "mp3 ${resp.bytes.size / 1024}KB")
    }

    /** Both async protocols share one creation fence. Validation retries re-query the same ID. */
    private suspend fun music(
        base: String, provider: AiProvider, model: AiModelEntry, prompt: String, client: OkHttpClient, stepfun: Boolean,
    ): GenResult {
        val identity = JSONArray(listOf(stepfun, base, provider.id, provider.apiKey, model.modelId, prompt)).toString()
        val taskKey = java.security.MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray()).toHexString()
        fun request(path: String) = Request.Builder().url(AudioSynthPlatforms.endpoint(base, path))
            .addHeader("Authorization", "Bearer ${provider.apiKey}")
        val taskId = musicTaskIds[taskKey] ?: run {
            val body = if (stepfun) JSONObject().put("task", "text_to_music").put("model_id", model.modelId)
                .put("caption", prompt).put("instrumental", true).put("response_format", "mp3")
            else JSONObject().put("model", model.modelId).put("prompt", prompt).put("mode", "instrumental")
                .put("audio_settings", JSONObject().put("format", "mp3"))
            val req = request(if (stepfun) "/v1/audio/music/submit" else "/v2/music/song/create")
                .post(body.toString().toRequestBody(JSON_TYPE)).build()
            val receipt = try { client.fetch(req).json() }
            catch (e: CancellationException) { throw e }
            catch (e: ModelFailure) {
                if (e.statusCode == 200 || e.statusCode in 400..499 && e.statusCode != 408) throw e
                throw UnconfirmedMediaTask()
            } catch (_: Exception) { throw UnconfirmedMediaTask() }
            val id = (receipt.opt("task_id") as? String) ?: (receipt.optJSONObject("data")?.opt("task_id") as? String)
            if (id == null || !id.matches(Regex("[A-Za-z0-9_-]+"))) throw UnconfirmedMediaTask()
            musicTaskIds[taskKey] = id
            id
        }
        while (true) {
            delay(MUSIC_POLL_MS)
            val query = if (stepfun) request("/v1/audio/music/query")
                .post(JSONObject().put("task_id", taskId).toString().toRequestBody(JSON_TYPE))
            else request("/v1/music/song/pending/$taskId").get()
            val root = try { client.fetch(query.build()).json() } catch (e: ModelFailure) {
                // An explicit rejection ends this job. Network and validation failures keep its ID.
                if (e.kind == FailureKind.TERMINAL && e.statusCode == 200) musicTaskIds.remove(taskKey, taskId)
                throw e
            }
            val nested = root.optJSONObject("data") ?: root.optJSONObject("response")
            for (obj in listOfNotNull(root, nested)) {
                if (obj.has("task_id") && obj.opt("task_id") != taskId)
                    throw ModelFailure("音乐查询返回了不同的任务编号", FailureKind.TERMINAL)
            }
            val status = root.optString("status").ifBlank { nested?.optString("status").orEmpty() }.uppercase()
            if (status in setOf("PENDING", "RUNNING", "PROCESSING", "QUEUED", "IN_PROGRESS", "SUBMITTED", "WAITING")) continue
            if (status !in setOf("", "SUCCESS", "SUCCEEDED", "COMPLETED", "DONE", "OK"))
                throw ModelFailure("音乐任务未返回可识别的状态", FailureKind.VALIDATION)
            val result = extractAudioFromJson(root, client)
            musicTaskIds.remove(taskKey, taskId)
            return result
        }
    }

    // ------------------------------------------------------------ SenseAudio / ElevenLabs

    /** SenseAudio 音效（/v1/sound-effects/generations）：同步出 1~4 条变体，取第一条可用 audio_url 下载 */
    private suspend fun senseSfx(
        base: String,
        key: String,
        model: AiModelEntry,
        lane: SynthLane,
        keyword: String,
        client: OkHttpClient,
        desc: String = "",
    ): GenResult {
        val body = JSONObject().apply {
            put("model", model.modelId)
            put("text", AudioPrompts.senseText(lane, keyword, desc))
            if (lane == SynthLane.SFX) {
                // 音效＝短频快：固定 5 秒（1~10s；智能时长会到 ~11s 偏长）
                put("smart_duration", false)
                put("duration_seconds", 5)
            }
        }.toString()
        val req = Request.Builder()
            .url(AudioSynthPlatforms.endpoint(base, "/v1/sound-effects/generations"))
            .addHeader("Authorization", "Bearer $key")
            .post(body.toRequestBody(JSON_TYPE))
            .build()
        val resp = client.fetch(req)
        if (!resp.isJson && resp.contentType.contains("audio", true)) return validAudio(resp.bytes, "mp3 ${resp.bytes.size / 1024}KB")
        return extractAudioFromJson(resp.json(), client)
    }

    /** SenseAudio A1（/v1/audio/generate）：prompt 全轨编排，强制 mp3 输出；计费 ≈0.017 元/秒 */
    private suspend fun senseAudioGenerate(
        base: String,
        key: String,
        model: AiModelEntry,
        prompt: String,
        client: OkHttpClient,
    ): GenResult {
        val body = JSONObject().apply {
            put("model", model.modelId)
            put("prompt", prompt)
            put("references", JSONArray())
            put("audio_config", JSONObject().apply { put("format", "mp3") })
        }.toString()
        val req = Request.Builder()
            .url(AudioSynthPlatforms.endpoint(base, "/v1/audio/generate"))
            .addHeader("Authorization", "Bearer $key")
            .post(body.toRequestBody(JSON_TYPE))
            .build()
        val resp = client.fetch(req)
        return extractAudioFromJson(resp.json(), client)
    }

    private suspend fun elevenLabsSfx(
        base: String,
        key: String,
        model: AiModelEntry,
        prompt: String,
        client: OkHttpClient,
    ): GenResult {
        val body = JSONObject().apply {
            put("text", prompt)
            put("model_id", model.modelId.ifBlank { "eleven_text_to_sound_v2" })
        }.toString()
        val req = Request.Builder()
            .url(AudioSynthPlatforms.endpoint(base, "/v1/sound-generation"))
            .addHeader("xi-api-key", key)
            .post(body.toRequestBody(JSON_TYPE))
            .build()
        val resp = client.fetch(req)
        return validAudio(resp.bytes, "mp3 ${resp.bytes.size / 1024}KB")
    }

    // ------------------------------------------------------------ 工具

    /** 兜底解析：从 JSON 响应中尽量提取音频（base64 字段 / 下载 URL；兼容 items[]、response.data[] 等结构） */
    private suspend fun extractAudioFromJson(root: JSONObject, client: OkHttpClient): GenResult {
        val data = root.optJSONObject("data")
        val candidates = listOfNotNull(
            root,
            data,
            root.optJSONArray("items")?.firstAudioItem(),
            data?.optJSONArray("items")?.firstAudioItem(),
            root.optJSONObject("response")?.optJSONArray("data")?.optJSONObject(0),
            root.optJSONObject("response")?.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("derived_audio"),
            data?.optJSONArray("audios")?.optJSONObject(0),
            root.optJSONArray("data")?.optJSONObject(0),
        )
        val b64 = candidates.firstNotNullOfOrNull { obj ->
            listOf("audio", "audio_base64", "audioBase64", "base64").firstNotNullOfOrNull { field ->
                (obj.opt(field) as? String)?.takeIf { it.isNotBlank() }
            }
        }
        if (!b64.isNullOrBlank()) {
            return validAudio(decodeBase64Audio(b64), "base64 解码")
        }
        val url = candidates.firstNotNullOfOrNull { obj ->
            listOf("url", "audio_url", "audioUrl", "mp3").firstNotNullOfOrNull { field ->
                (obj.opt(field) as? String)?.takeIf { it.isNotBlank() }
            }
        }
        if (!url.isNullOrBlank()) {
            return downloadAudio(url, client)
        }
        throw ModelFailure("音频响应缺少音频数据或下载地址", FailureKind.VALIDATION)
    }

    /** items[] 中挑第一条可用对象（优先带 audio_url/url 的变体，否则取第一条） */
    private fun JSONArray.firstAudioItem(): JSONObject? {
        for (i in 0 until length()) {
            val o = optJSONObject(i) ?: continue
            if (o.optString("audio_url").isNotBlank() || o.optString("url").isNotBlank()) return o
        }
        return optJSONObject(0)
    }

    private suspend fun downloadAudio(url: String, client: OkHttpClient): GenResult {
        val resp = client.newBuilder().followRedirects(true).build().fetch(Request.Builder().url(url).build())
        val bytes = resp.bytes
        return validAudio(bytes, "url 下载 ${bytes.size / 1024}KB")
    }

    private fun decodeBase64Audio(b64: String): ByteArray {
        val raw = b64.substringAfter(',', b64).trim()
        val bytes = Base64.getDecoder().decode(raw.filterNot(Char::isWhitespace))
        require(bytes.isNotEmpty()) { "audio 解码为空" }
        return bytes
    }
}
