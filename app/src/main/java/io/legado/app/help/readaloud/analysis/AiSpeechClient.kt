package io.legado.app.help.readaloud.analysis

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.AiThinkingMode
import io.legado.app.data.repository.AiThinkingProbe
import io.legado.app.data.repository.CLAUDE_REQUIRED_MAX_TOKENS
import io.legado.app.data.repository.streamClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Shared service-provider scheduling, ordinary JSON streaming and physical request cancellation. */
class AiSpeechClient(
    private val aiModels: AiModelRepository,
    private val scheduler: AiRequestScheduler,
) {

    data class ModelRef(val model: AiModelEntry, val provider: AiProvider)

    /** 单次调用结果：raw=null 时 failReason 为可读失败原因（供阶段日志一行输出） */
    private data class CallOutcome(
        val raw: String?,
        val failReason: String = "",
        val rateLimited: Boolean = false,
        val authFailed: Boolean = false,
        val paramRejected: Boolean = false,
    )

    private class RateLimitedException(message: String) : Exception(message)
    private class AuthFailedException(message: String) : Exception(message)
    private class ParamRejectedException(message: String) : Exception(message)

    private class ThinkingOnly(finish: String) : IOException("模型仅输出思考过程、正文为空（finish=$finish）")

    internal fun streamClient(idleTimeoutMs: Long): OkHttpClient = aiModels.http().streamClient(idleTimeoutMs)

    /**
     * 统一预算账本（03 §2）：
     *  - 401/403：立即切下一模型，不重试不拆批；
     *  - 临时 429 占用响应预算，通道退避由调度器处理；
     *  - 响应类失败：每模型 requestAttempts（R）次；
     *  - 结构硬拒：每模型 validateRetries（V）次，失败原因仅同模型顺延、绝不泄给下一模型；
     *  - R/V 独立计数不连乘，不叠加整次请求时限。
     */
    suspend fun <T> completeValidated(
        refs: List<ModelRef>,
        system: String,
        promptFactory: (failHint: String) -> String,
        logTag: String,
        logSuccess: Boolean = true,
        context: AiSchedulerContext? = null,
        onModelUsed: ((String) -> Unit)? = null,
        onProgress: ((String) -> Unit)? = null,
        /** 返回 true 立即中止本次调用（多章溢出交给上层拆批，不消耗 R/V）。 */
        onFailure: ((String) -> Boolean)? = null,
        onExhausted: ((String) -> Unit)? = null,
        validate: (String) -> ValidateOutcome<T>,
    ): T? = withContext(Dispatchers.IO) {
        val summaries = ArrayList<String>()
        for (original in refs) {
            var ref = original
            var probed = false
            var calls = 0
            val respMax = ref.model.requestAttempts.coerceIn(1, 5)
            val validMax = ref.model.validateRetries.coerceIn(0, 5)
            var respFails = 0
            var validFails = 0
            var failHint = ""
            var rateLimits = 0
            var lastReason = ""
            while (true) {
                calls++
                val call = callOnce(
                    ref = ref,
                    system = system,
                    user = promptFactory(failHint),
                    context = context,
                    rateLimitAttempt = rateLimits + 1,
                    onProgress = onProgress,
                )
                val raw = call.raw
                if (raw == null) {
                    val reason = if (call.rateLimited) "429 限流" else call.failReason.ifBlank { "未知原因" }
                    if (call.authFailed) {
                        lastReason = reason
                        onFailure?.invoke(reason)
                        break
                    }
                    // 一次探测、一次立即重发；不跨模型，不消耗结构校验预算，仍受许可和会话取消约束。
                    if (call.paramRejected && !probed && AiThinkingProbe.supported(ref.provider, ref.model)) {
                        probed = true
                        val detection = try {
                            aiModels.probeThinking(ref.model, ref.provider) { request ->
                                executeCall(ref, request, context, rateLimits + 1, probe = true, read = AiThinkingProbe::read)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            context?.fence?.reason?.let { throw CancellationException(it) }
                            lastReason = "$reason；探测失败：${e.localizedMessage}"
                            null
                        }
                        if (detection != null && detection.test.ok) {
                            ref = ref.copy(model = ref.model.copy(detectedThinkingParam = detection.param))
                            continue
                        }
                        if (detection != null) lastReason = "$reason；探测失败：${detection.test.message}"
                        onFailure?.invoke(lastReason)
                        break
                    }
                    if (onFailure?.invoke(reason) == true) return@withContext null
                    lastReason = reason
                    if (call.paramRejected) break
                    if (call.rateLimited) rateLimits++
                    respFails++
                    if (respFails >= respMax) break
                    if (!call.rateLimited) delay(2000L * respFails)
                    continue
                }
                // 先记录实际产出响应的模型：流式闭合槽在 validate/返回前就会提交，不能等成功回调。
                onModelUsed?.invoke(ref.model.name)
                val outcome = runCatching { validate(raw) }.getOrElse {
                    ValidateOutcome(null, "解析异常：${it.localizedMessage ?: it.javaClass.simpleName}")
                }
                if (outcome.data == null && onFailure?.invoke(outcome.failReason) == true) {
                    return@withContext null
                }
                if (outcome.data != null) {
                    summaries.add("${ref.model.name} 通过（响应重试 $respFails、校验重试 $validFails、限流 $rateLimits）")
                    if (logSuccess && context?.kind != AiTaskKind.DIRECTOR) AppLog.putAnalysis("【$logTag】${summaries.joinToString(" → ")}")
                    return@withContext outcome.data
                }
                validFails++
                lastReason = outcome.failReason
                if (validFails > validMax) break
                failHint = outcome.failReason
                delay(1000)
            }
            val safeReason = lastReason.replace(ref.provider.apiKey.ifBlank { "\u0000" }, "***").replace('\n', ' ')
            summaries.add("${ref.model.name} 失败（尝试 $calls、响应失败 $respFails、校验失败 $validFails、限流 $rateLimits）：$safeReason")
        }
        val summary = "${summaries.joinToString(" → ")}，队列耗尽"
        onExhausted?.invoke(summary)
        if (context?.kind != AiTaskKind.DIRECTOR) AppLog.putAnalysis("【$logTag】$summary")
        null
    }

    /** 单次调用：默认 stream=true（SSE 优先，普通 JSON 回退）。 */
    private suspend fun callOnce(
        ref: ModelRef,
        system: String,
        user: String,
        context: AiSchedulerContext?,
        rateLimitAttempt: Int,
        onProgress: ((String) -> Unit)? = null,
    ): CallOutcome {
        return try {
            val base = ref.provider.baseUrl.trim().trimEnd('/')
            require(base.isNotBlank()) { "BaseUrl 为空" }
            if (ref.provider.apiKey.isBlank()) throw AuthFailedException("鉴权失败（API Key 为空）")
            val protocol = ref.provider.protocol.lowercase()
            val jsonType = "application/json; charset=utf-8".toMediaType()
            val request = when (protocol) {
                "google" -> Request.Builder()
                    .url(
                        "$base/models/${ref.model.modelId}:streamGenerateContent?alt=sse&key=${ref.provider.apiKey}",
                    )
                    .post(
                        JSONObject().apply {
                            put(
                                "contents",
                                JSONArray().put(
                                    JSONObject().put(
                                        "parts",
                                        JSONArray().put(JSONObject().put("text", "$system\n\n$user")),
                                    ),
                                ),
                            )
                            put(
                                "generationConfig",
                                JSONObject().apply {
                                    put("temperature", 0)
                                    if (ref.model.effectiveThinkingMode == AiThinkingMode.AUTO) {
                                        put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                                    }
                                },
                            )
                        }.toString().toRequestBody(jsonType),
                    )
                    .build()

                "claude" -> Request.Builder()
                    .url("$base/messages")
                    .header("x-api-key", ref.provider.apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .post(
                        JSONObject().apply {
                            put("model", ref.model.modelId)
                            put("max_tokens", CLAUDE_REQUIRED_MAX_TOKENS)
                            put("temperature", 0)
                            put("system", system)
                            put("stream", true)
                            if (ref.model.effectiveThinkingMode == AiThinkingMode.AUTO) {
                                put("thinking", JSONObject().put("type", "disabled"))
                            }
                            put(
                                "messages",
                                JSONArray().put(
                                    JSONObject().put("role", "user").put("content", user),
                                ),
                            )
                        }.toString().toRequestBody(jsonType),
                    )
                    .build()

                else -> openAiRequest(ref, base, system, user)
            }
            val text = executeCall(ref, request, context, rateLimitAttempt) { response ->
                readStreamBody(protocol, response, onProgress)?.takeIf(String::isNotBlank) ?: error("空响应")
            }
            CallOutcome(text)
        } catch (e: RateLimitedException) {
            CallOutcome(null, e.message ?: "HTTP 429", rateLimited = true)
        } catch (e: AuthFailedException) {
            CallOutcome(null, e.message ?: "HTTP 401 鉴权失败", authFailed = true)
        } catch (e: ThinkingOnly) {
            CallOutcome(null, e.message.orEmpty(), paramRejected = true)
        } catch (e: ParamRejectedException) {
            CallOutcome(null, e.message ?: "HTTP 400 参数被拒", paramRejected = true)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            // 协程取消时 OkHttp 抛出 IOException("Canceled")：转成取消，不当作失败。
            currentCoroutineContext().ensureActive()
            context?.fence?.reason?.let { throw CancellationException(it) }
            val reason = if (e.isTimeoutError()) "模型连接或读写超时（空闲设置：${ref.model.timeoutLabel}）"
            else (e.localizedMessage ?: e.javaClass.simpleName)
            CallOutcome(null, reason)
        }
    }

    private fun openAiRequest(
        ref: ModelRef,
        base: String,
        system: String,
        user: String,
    ): Request {
        val body = JSONObject()
            .put("model", ref.model.modelId)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
            .put("temperature", 0)
            .put("stream", true)
        AiThinkingProbe.applyOpenAiThinking(body, ref.model)
        return Request.Builder().url("$base/chat/completions")
            .header("Authorization", "Bearer ${ref.provider.apiKey}")
            .header("Connection", "keep-alive")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }

    /** 许可 + 取消联动 + 读取；真正的网络出口。 */
    private suspend fun <T> executeCall(
        ref: ModelRef,
        request: Request,
        context: AiSchedulerContext?,
        rateLimitAttempt: Int,
        probe: Boolean = false,
        read: (Response) -> T,
    ): T {
        val client = streamClient(ref.model.timeoutMs)
        val call = client.newCall(request)
        val scheduled = context ?: AiSchedulerContext(AiTaskKind.STAGE2, AiPriority.P0_CURRENT, "", emptyList(), false)
        return scheduler.withPermit(ref, scheduled) {
            val readerExited = CompletableDeferred<Unit>()
            try {
                suspendCancellableCoroutine { cont ->
                    val thread = Thread({
                        try {
                            if (!cont.isActive) return@Thread
                            if (scheduled.canDispatch?.invoke() == false) throw CancellationException("分析会话已停止")
                            val close = call::cancel
                            val gate = scheduled.fence
                            if (gate?.register(close) == false) throw CancellationException(gate.reason)
                            val result = try {
                                if (!cont.isActive || call.isCanceled()) throw CancellationException(gate?.reason)
                                call.execute().use { response ->
                                    if (probe) return@use read(response)
                                    if (response.code == 429) {
                                        if (ModelErrors.exhausted(response.peekBody(4096).string())) throw AuthFailedException("HTTP 429 额度不足或欠费")
                                        throw RateLimitedException("HTTP 429")
                                    }
                                    if (response.code == 401 || response.code == 403) {
                                        throw AuthFailedException("HTTP ${response.code} 鉴权失败")
                                    }
                                    if (response.code == 400 || response.code == 422) {
                                        throw ParamRejectedException("HTTP ${response.code}")
                                    }
                                    if (!response.isSuccessful) {
                                        if (response.code in 400..499) throw AuthFailedException("HTTP ${response.code} 请求被拒绝")
                                        error("HTTP ${response.code}")
                                    }
                                    read(response)
                                }
                            } finally {
                                gate?.unregister(close)
                            }
                            if (cont.isActive) cont.resume(result)
                        } catch (e: Throwable) {
                            if (cont.isActive) cont.resumeWithException(e)
                        } finally {
                            readerExited.complete(Unit)
                        }
                    }, "ai-http-${ref.provider.id}")
                    cont.invokeOnCancellation { call.cancel() }
                    try {
                        thread.start()
                    } catch (error: Throwable) {
                        readerExited.complete(Unit)
                        if (cont.isActive) cont.resumeWithException(error)
                    }
                }
            } catch (e: RateLimitedException) {
                scheduler.reportRateLimited(ref.provider.id, rateLimitAttempt)
                throw e
            } finally {
                // Release the provider slot after OkHttp has closed the response.
                withContext(NonCancellable) { readerExited.await() }
            }
        }
    }

    private fun Throwable.isTimeoutError(): Boolean =
        this is java.io.InterruptedIOException ||
            this is java.net.SocketTimeoutException ||
            this is java.util.concurrent.TimeoutException

    /**
     * 逐行读取响应体（复刻原脚本 readChatStream）：
     *  - SSE：`data:` 分片逐行解析（openai=choices.delta.content；claude=content_block_delta；
     *    google=候选 parts 文本），分片持续到达即不断读（超时按片重置）；
     *  - 服务端忽略 stream 返回普通 JSON：整段文本走 [extractContent] 解析。
     */
    private fun readStreamBody(
        protocol: String,
        resp: Response,
        onProgress: ((String) -> Unit)? = null,
    ): String? {
        val source = resp.body.source()
        var reasoning = false
        var mode = -1 // -1 未知 / 0 普通JSON / 1 SSE
        val plain = StringBuilder()
        val sse = StringBuilder()
        var errMsg: String? = null
        var finishReason = ""
        var normalEnd = false
        var abnormalFinish = false
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (line.isBlank()) continue
            when {
                line.startsWith("data:") -> {
                    if (mode == -1) mode = 1
                    if (mode != 1) continue
                    val payload = line.substring(5).trim()
                    if (payload == "[DONE]") {
                        if (!abnormalFinish) normalEnd = true
                        break
                    }
                    if (payload.isEmpty()) continue
                    val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                    chunk.optJSONArray("choices")?.optJSONObject(0)
                        ?.optNonNullString("finish_reason").orEmpty().takeIf { it.isNotEmpty() }?.let {
                            finishReason = it
                            if (isNormalFinish(it) && !abnormalFinish) normalEnd = true
                            else { abnormalFinish = true; normalEnd = false }
                        }
                    chunk.optJSONObject("delta")?.optNonNullString("stop_reason").orEmpty()
                        .takeIf { it.isNotEmpty() }?.let {
                            finishReason = it
                            if (isNormalFinish(it) && !abnormalFinish) normalEnd = true
                            else { abnormalFinish = true; normalEnd = false }
                        }
                    chunk.optJSONArray("candidates")?.optJSONObject(0)
                        ?.optNonNullString("finishReason").orEmpty().takeIf { it.isNotEmpty() }?.let {
                            finishReason = it
                            if (isNormalFinish(it) && !abnormalFinish) normalEnd = true
                            else { abnormalFinish = true; normalEnd = false }
                        }
                    if (chunk.optNonNullString("type") == "message_stop" && !abnormalFinish) normalEnd = true
                    if (chunk.has("error") && !chunk.isNull("error")) {
                        val detail = chunk.optJSONObject("error")
                        val errorCode = listOf(detail?.optNonNullString("code"), detail?.optNonNullString("type"),
                            detail?.optNonNullString("status"), detail?.optNonNullString("message")).joinToString(" ").lowercase()
                        if (ModelErrors.exhausted(errorCode)) throw AuthFailedException("平台额度不足")
                        if (detail?.optInt("code") == 429 || detail?.optInt("status") == 429 ||
                            listOf("rate_limit", "rate limit", "resource_exhausted", "too many requests").any { it in errorCode }
                        ) throw RateLimitedException("流式限流")
                        errMsg = chunk.optJSONObject("error")?.optNonNullString("message")
                            ?.takeIf { it.isNotBlank() } ?: chunk.opt("error")?.toString().orEmpty()
                        continue
                    }
                    reasoning = reasoning || hasThought(protocol, chunk)
                    when (protocol) {
                        "google" -> {
                            appendGoogleChunk(sse, chunk)
                        }
                        "claude" -> {
                            when (chunk.optNonNullString("type")) {
                                "content_block_delta" -> {
                                    val t = chunk.optJSONObject("delta")?.optNonNullString("text").orEmpty()
                                    sse.append(t)
                                }
                                "error" -> errMsg = chunk.optJSONObject("error")?.optNonNullString("message")
                                    ?.takeIf { it.isNotBlank() } ?: "stream error"
                            }
                        }
                        else -> {
                            appendOpenAiChunk(sse, chunk)
                        }
                    }
                    onProgress?.let { progress -> runCatching { progress(sse.toString()) } }
                }
                line.startsWith(":") || line.startsWith("id:") || line.startsWith("retry:") || line.startsWith("event:") -> Unit // SSE 事件名行；类型以 data JSON 内字段为准
                else -> {
                    if (mode == -1) mode = 0
                    if (mode == 0) plain.append(line).append('\n')
                }
            }
        }
        if (mode == 1 && errMsg == null && sse.isBlank() && reasoning) throw ThinkingOnly(finishReason)
        if (mode == 1 && finishReason.lowercase() in setOf("length", "max_tokens")) {
            throw java.io.IOException("流达到长度上限（$finishReason）")
        }
        return if (mode == 1) {
            if (errMsg != null) {
                throw AuthFailedException("流式业务请求被拒绝")
            }
            // 02 §1：流式成功必须见到协议正常终止（stop/end_turn/[DONE] 等），
            // 裸 EOF 不能当成正常完成，否则末槽/单章会被抢先提交。
            if (abnormalFinish || !normalEnd) throw java.io.IOException("流式响应异常终止：${finishReason.ifBlank { "缺少正常终止标记" }}")
            sse.toString().takeIf { it.isNotBlank() }
        } else {
            extractContent(protocol, plain.toString())
        }
    }

    /** Android JSONObject.NULL 的 optString 是字面 "null"，不能作为正文或终态。 */
    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "").orEmpty()

    private fun isNormalFinish(reason: String): Boolean =
        reason.trim().lowercase() in setOf("stop", "end_turn", "stop_sequence", "complete", "completed")

    /** openai 风格分片：choices[0].delta.content 累加；个别网关发整段 message.content 时替换 */
    private fun appendOpenAiChunk(acc: StringBuilder, chunk: JSONObject) {
        val ch0 = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return
        val msgContent = ch0.optJSONObject("message")?.optNonNullString("content").orEmpty()
        if (msgContent.isNotEmpty()) {
            acc.setLength(0)
            acc.append(msgContent)
        }
        val delta = ch0.optJSONObject("delta")?.optNonNullString("content").orEmpty()
        if (delta.isNotEmpty()) {
            acc.append(delta)
        }
    }

    /** google 流式分片：candidates[0].content.parts[].text 逐段拼接 */
    private fun appendGoogleChunk(acc: StringBuilder, chunk: JSONObject) {
        val parts = chunk.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought", false)) continue
            acc.append(part.optNonNullString("text"))
        }
    }

    private fun hasThought(protocol: String, root: JSONObject): Boolean = when (protocol) {
        "google" -> root.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
            ?.optJSONArray("parts")?.objects()?.any { it.optBoolean("thought") } == true
        "claude" -> root.optJSONObject("delta")?.optNonNullString("thinking").orEmpty().isNotEmpty() ||
            root.optJSONObject("content_block")?.optNonNullString("type") == "thinking" ||
            root.optJSONArray("content")?.objects()?.any { it.optNonNullString("type") == "thinking" } == true
        else -> AiThinkingProbe.thinking(root.optJSONArray("choices")?.optJSONObject(0))
    }

    /** 普通 JSON 与流式只取可见文本，不能将思考块当正文。 */
    private fun extractContent(protocol: String, body: String): String? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val error = root.opt("error")?.toString().orEmpty()
        if (error !in setOf("", "false", "null", "{}", "[]") || root.opt("success") == false) {
            if (!ModelErrors.exhausted(error) && ("429" in error || "rate_limit" in error)) throw RateLimitedException("HTTP 429")
            throw AuthFailedException(ModelErrors.describe("文本", 200, body))
        }
        val text = StringBuilder()
        val finish = when (protocol) {
            "google" -> {
                appendGoogleChunk(text, root)
                root.optJSONArray("candidates")?.optJSONObject(0)?.optNonNullString("finishReason")
            }
            "claude" -> {
                root.optJSONArray("content")?.objects()?.forEach {
                    if (it.optNonNullString("type") != "thinking") text.append(it.optNonNullString("text"))
                }
                root.optNonNullString("stop_reason")
            }
            else -> {
                appendOpenAiChunk(text, root)
                root.optJSONArray("choices")?.optJSONObject(0)?.optNonNullString("finish_reason")
            }
        }
        if (text.isBlank() && hasThought(protocol, root)) throw ThinkingOnly(finish.orEmpty())
        return text.toString().takeIf { it.isNotBlank() }
    }
}

/** 两级重试的校验结果：data=null 表示校验失败，failReason 会顺延给下一次尝试（复刻脚本 failHint） */
class ValidateOutcome<T>(val data: T?, val failReason: String = "")

/** 阶段队列 → 模型引用（队列顺序，过滤禁用模型/服务商） */
suspend fun AiModelRepository.queueRefs(key: String): List<AiSpeechClient.ModelRef> {
    return load().queueRefs(key)
}

fun io.legado.app.data.repository.AiModelsConfig.queueRefs(key: String): List<AiSpeechClient.ModelRef> {
    val cfg = this
    val ids = cfg.stages.queue(key)
    val kind = io.legado.app.data.repository.AiStageAssignments.kindFor(key)
    return ids.mapNotNull { id -> cfg.models.firstOrNull { it.id == id && (it.enabled || it.testOk == true) && it.testOk != false } }
        .mapNotNull { m ->
            val p = cfg.providers.firstOrNull { it.id == m.providerId && it.enabled && it.kind == kind }
            if (p == null || key in cfg.invalidVoiceStages ||
                (io.legado.app.data.repository.VoiceSynthPlatforms.isVoice(kind) &&
                    !io.legado.app.data.repository.VoiceSynthPlatforms.ready(p, m.modelId))) null
            else AiSpeechClient.ModelRef(m, p)
        }
}

/** 宽松 JSON 数组解析兜底 */
internal fun JSONArray.objects(): List<JSONObject> = buildList {
    for (i in 0 until length()) optJSONObject(i)?.let { add(it) }
}
