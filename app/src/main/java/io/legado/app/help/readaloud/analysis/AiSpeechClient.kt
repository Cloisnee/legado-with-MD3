package io.legado.app.help.readaloud.analysis

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.AiThinkingMode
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
import java.util.concurrent.TimeUnit
import java.io.IOException

/** Service-provider scheduling and cancellation shared by strict cards and the legacy analysis tasks. */
class AiSpeechClient(
    private val aiModels: AiModelRepository,
    private val analysisConfig: AnalysisConfigStore,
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

    /** 路由级一次性降级记录（stream/thinking 等可选参数被 400/422 拒时，同路由最多降级 1 次为最简非流式）。 */
    private val downgradedRoutes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun routeKey(ref: ModelRef): String =
        "${ref.provider.baseUrl.trim().trimEnd('/')}|${ref.provider.protocol.lowercase()}|${ref.model.modelId}|${ref.model.effectiveThinkingMode}"

    private companion object {
        /** Anthropic Messages API 规范强制必填 max_tokens（缺失直接 400），仅 Claude 分支保留。 */
        const val CLAUDE_REQUIRED_MAX_TOKENS = 8192
    }

    /** 统一分析超时（毫秒）：AI 分析设置 timeoutSec（30..600，默认 120） */
    private suspend fun unifiedTimeoutMs(): Long =
        runCatching { analysisConfig.load().timeoutSec }
            .getOrDefault(120)
            .coerceIn(30, 600) * 1000L

    /** 流式客户端：read/write 按「每次读写」计；callTimeout 按「整次请求」计（总超时）；禁隐式重连。 */
    private fun streamClient(timeoutMs: Long, totalTimeoutMs: Long = timeoutMs): OkHttpClient =
        aiModels.http().newBuilder()
            .retryOnConnectionFailure(false)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(totalTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    /**
     * 统一预算账本（03 §2）：
     *  - 401/403：立即切下一模型，不重试不拆批；
     *  - 429：前 2 次同模型退避重发，第 3 次直接切下一模型（不扣 R/V）；
     *  - 响应类失败：每模型 requestAttempts（R）次；
     *  - 结构硬拒：每模型 validateRetries（V）次，失败原因仅同模型顺延、绝不泄给下一模型；
     *  - R/V 独立计数不连乘；合批总超时 = min(t * 章数, 1800s)。
     */
    suspend fun <T> completeValidated(
        refs: List<ModelRef>,
        system: String,
        promptFactory: (failHint: String) -> String,
        logTag: String,
        context: AiSchedulerContext? = null,
        onModelUsed: ((String) -> Unit)? = null,
        onProgress: ((String) -> Unit)? = null,
        /** 返回 true 立即中止本次调用（多章溢出交给上层拆批，不消耗 R/V）。 */
        onFailure: ((String) -> Boolean)? = null,
        validate: (String) -> ValidateOutcome<T>,
    ): T? = withContext(Dispatchers.IO) {
        val globalTimeoutMs = unifiedTimeoutMs()
        val chapterCount = (context?.chapters?.size ?: 1).coerceAtLeast(1)
        val summaries = ArrayList<String>()
        for (ref in refs) {
            // 模型设置里的「超时」与全局「统一超时」取更短者；合批按章数乘算且封顶 1800s。
            val timeoutMs = minOf(
                ref.model.timeoutMs.coerceIn(5_000L, 600_000L),
                globalTimeoutMs,
            )
            val totalTimeoutMs = minOf(timeoutMs * chapterCount, 1_800_000L)
            val respMax = ref.model.requestAttempts.coerceIn(1, 5)
            val validMax = ref.model.validateRetries.coerceIn(0, 5)
            val rKey = routeKey(ref)
            var respFails = 0
            var validFails = 0
            var failHint = ""
            var consecutive429 = 0
            var rateLimits = 0
            var lastReason = ""
            while (true) {
                val plainFallback = rKey in downgradedRoutes
                val call = callOnce(
                    ref = ref,
                    system = system,
                    user = promptFactory(failHint),
                    timeoutMs = timeoutMs,
                    totalTimeoutMs = totalTimeoutMs,
                    context = context,
                    rateLimitAttempt = consecutive429 + 1,
                    plainFallback = plainFallback,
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
                    if (onFailure?.invoke(reason) == true) return@withContext null
                    // 03 §1：可选参数（stream/thinking）被 400/422 拒时，同路由至多降级 1 次为最简非流式纯文本。
                    if (call.paramRejected && !plainFallback && downgradedRoutes.add(rKey)) {
                        AppLog.putAnalysis("【AI·$logTag】${ref.model.name} 可选参数被拒，本路由降级 1 次为非流式纯文本")
                        continue
                    }
                    if (call.rateLimited) {
                        consecutive429++
                        rateLimits++
                        lastReason = "429 限流"
                        // 前两次原模型退避重试；第 3 次直接切下一模型（不扣 R/V）。
                        if (consecutive429 < 3) continue
                        break
                    }
                    consecutive429 = 0
                    respFails++
                    lastReason = call.failReason.ifBlank { "未知原因" }
                    if (respFails >= respMax) break
                    delay(2000L * respFails)
                    continue
                }
                consecutive429 = 0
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
                    AppLog.putAnalysis("【AI·$logTag】${summaries.joinToString(" → ")}")
                    return@withContext outcome.data
                }
                validFails++
                lastReason = outcome.failReason
                if (validFails > validMax) break
                failHint = outcome.failReason
                delay(1000)
            }
            summaries.add("${ref.model.name} 失败（响应 $respFails、校验 $validFails、限流 $rateLimits）：${lastReason.take(160)}")
        }
        AppLog.putAnalysis("【AI·$logTag】${summaries.joinToString(" → ")}，队列耗尽")
        null
    }

    /** 单次调用：默认 stream=true（SSE 优先，普通 JSON 回退）；降级路由走最简非流式纯文本请求。 */
    private suspend fun callOnce(
        ref: ModelRef,
        system: String,
        user: String,
        timeoutMs: Long,
        totalTimeoutMs: Long,
        context: AiSchedulerContext?,
        rateLimitAttempt: Int,
        plainFallback: Boolean = false,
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
                        if (plainFallback) "$base/models/${ref.model.modelId}:generateContent?key=${ref.provider.apiKey}"
                        else "$base/models/${ref.model.modelId}:streamGenerateContent?alt=sse&key=${ref.provider.apiKey}",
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
                                    if (!plainFallback && ref.model.effectiveThinkingMode != AiThinkingMode.NONE) {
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
                            if (!plainFallback) {
                                put("stream", true)
                                if (ref.model.effectiveThinkingMode != AiThinkingMode.NONE) {
                                    put("thinking", JSONObject().put("type", "disabled"))
                                }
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

                else -> openAiRequest(ref, base, system, user, plainFallback = plainFallback)
            }
            val text = executeCall(ref, request, timeoutMs, totalTimeoutMs, context, rateLimitAttempt) { response ->
                readStreamBody(protocol, response, totalTimeoutMs, onProgress)?.takeIf(String::isNotBlank) ?: error("空响应")
            }
            CallOutcome(text)
        } catch (e: RateLimitedException) {
            CallOutcome(null, e.message ?: "HTTP 429", rateLimited = true)
        } catch (e: AuthFailedException) {
            CallOutcome(null, e.message ?: "HTTP 401 鉴权失败", authFailed = true)
        } catch (e: ParamRejectedException) {
            CallOutcome(null, e.message ?: "HTTP 400 参数被拒", paramRejected = true)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            // 协程取消时 OkHttp 抛出 IOException("Canceled")：转成取消，不当作失败。
            currentCoroutineContext().ensureActive()
            context?.fence?.reason?.let { throw CancellationException(it) }
            val reason = if (e.isTimeoutError()) "超时 ${totalTimeoutMs / 1000}s"
            else (e.localizedMessage ?: e.javaClass.simpleName)
            CallOutcome(null, reason)
        }
    }

    private fun openAiRequest(
        ref: ModelRef,
        base: String,
        system: String,
        user: String,
        plainFallback: Boolean = false,
    ): Request {
        val body = JSONObject()
            .put("model", ref.model.modelId)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
            .put("temperature", 0)
        if (!plainFallback) {
            body.put("stream", true)
            applyOpenAiThinking(body, ref.model)
        }
        return Request.Builder().url("$base/chat/completions")
            .header("Authorization", "Bearer ${ref.provider.apiKey}")
            .header("Connection", "keep-alive")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }

    /** 许可 + 取消联动 + 读取；真正的网络出口。 */
    private suspend fun <T> executeCall(
        ref: ModelRef,
        request: Request,
        timeoutMs: Long,
        totalTimeoutMs: Long,
        context: AiSchedulerContext?,
        rateLimitAttempt: Int,
        onStart: () -> Unit = {},
        read: (Response) -> T,
    ): T {
        val client = streamClient(timeoutMs, totalTimeoutMs)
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
                                onStart()
                                call.execute().use { response ->
                                    if (response.code == 429) throw RateLimitedException("HTTP 429")
                                    if (response.code == 401 || response.code == 403) {
                                        throw AuthFailedException("HTTP ${response.code} 鉴权失败")
                                    }
                                    if (response.code == 400 || response.code == 422) {
                                        throw ParamRejectedException("HTTP ${response.code}")
                                    }
                                    if (!response.isSuccessful) error("HTTP ${response.code}")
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

    /** OpenAI 兼容协议的关闭思考字段：按模型设置发送，避免固定发 thinking 被新网关 400。 */
    private fun applyOpenAiThinking(body: JSONObject, model: AiModelEntry) {
        when (model.effectiveThinkingMode) {
            AiThinkingMode.AUTO -> body.put("enable_thinking", false)
            AiThinkingMode.REASONING_EFFORT_NONE -> body.put("reasoning_effort", "none")
            AiThinkingMode.REASONING_EFFORT_MINIMAL -> body.put("reasoning_effort", "minimal")
            AiThinkingMode.REASONING_OBJECT_NONE ->
                body.put("reasoning", JSONObject().put("effort", "none"))
            AiThinkingMode.ENABLE_THINKING_FALSE -> body.put("enable_thinking", false)
            AiThinkingMode.THINKING_DISABLED ->
                body.put("thinking", JSONObject().put("type", "disabled"))
            AiThinkingMode.CHAT_TEMPLATE_KWARGS ->
                body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            AiThinkingMode.THINKING_BUDGET_ZERO -> body.put("thinking_budget", 0)
            AiThinkingMode.NONE -> Unit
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
        totalTimeoutMs: Long,
        onProgress: ((String) -> Unit)? = null,
    ): String? {
        val source = resp.body.source()
        val deadline = System.currentTimeMillis() + totalTimeoutMs
        var mode = -1 // -1 未知 / 0 普通JSON / 1 SSE
        val plain = StringBuilder()
        val sse = StringBuilder()
        var errMsg: String? = null
        var finishReason = ""
        var normalEnd = false
        var abnormalFinish = false
        while (true) {
            // callTimeout 之外的兜底：SSE keep-alive 持续来行时也要有总时限。
            if (System.currentTimeMillis() > deadline) {
                throw java.io.InterruptedIOException("timeout")
            }
            val line = source.readUtf8Line() ?: break
            if (line.isBlank()) continue
            when {
                line.startsWith("data:") -> {
                    if (mode == -1) mode = 1
                    if (mode != 1) continue
                    val payload = line.substring(5).trim()
                    if (payload == "[DONE]") {
                        if (!abnormalFinish) normalEnd = true
                        continue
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
                        if (detail?.optInt("code") == 429 || detail?.optInt("status") == 429 ||
                            listOf("rate_limit", "rate limit", "resource_exhausted", "too many requests").any { it in errorCode }
                        ) throw RateLimitedException("流式限流: ${errorCode.take(160)}")
                        errMsg = chunk.optJSONObject("error")?.optNonNullString("message")
                            ?.takeIf { it.isNotBlank() } ?: chunk.opt("error")?.toString().orEmpty()
                        continue
                    }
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
                line.startsWith("event:") -> Unit // SSE 事件名行；类型以 data JSON 内字段为准
                else -> {
                    if (mode == -1) mode = 0
                    if (mode == 0) plain.append(line).append('\n')
                }
            }
        }
        if (mode == 1 && finishReason.lowercase() in setOf("length", "max_tokens")) {
            throw java.io.IOException("流达到长度上限（$finishReason）")
        }
        return if (mode == 1) {
            if (errMsg != null) {
                error("流式错误: ${errMsg.take(120)}")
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

    /** 普通（非流式）响应解析：兜底路径共用 */
    private fun extractContent(protocol: String, body: String): String? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val text = when (protocol) {
            "google" -> buildString {
                val parts = root.optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts") ?: return@buildString
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (!part.optBoolean("thought", false)) append(part.optNonNullString("text"))
                }
            }
            "claude" -> root.optJSONArray("content")?.optJSONObject(0)?.optNonNullString("text")
            // 03 §1：严禁把思考字段 reasoning_content 混入正文，只取可见正文 content。
            else -> root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?.optNonNullString("content")
        }
        return text?.takeIf { it.isNotBlank() }
    }

    /** 提取模型输出中的 JSON（剥 ```json 围栏 → 首{ 末}） */
    fun extractJson(raw: String): JSONObject? {
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.removePrefix("```json").removePrefix("```")
            val fenceEnd = s.lastIndexOf("```")
            if (fenceEnd >= 0) s = s.substring(0, fenceEnd)
            s = s.trim()
        }
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(s.substring(start, end + 1)) }.getOrNull()
    }
}

/** 两级重试的校验结果：data=null 表示校验失败，failReason 会顺延给下一次尝试（复刻脚本 failHint） */
class ValidateOutcome<T>(val data: T?, val failReason: String = "")

/** 阶段队列 → 模型引用（队列顺序，过滤禁用模型/服务商） */
suspend fun AiModelRepository.queueRefs(key: String): List<AiSpeechClient.ModelRef> {
    val cfg = load()
    val ids = when (key) {
        "stage1" -> cfg.stages.stage1
        "stage2" -> cfg.stages.stage2
        "resolve" -> cfg.stages.resolve
        "archive" -> cfg.stages.archive
        "audioDirector" -> cfg.stages.audioDirector
        "synthSfx" -> cfg.stages.synthSfx
        "synthBgm" -> cfg.stages.synthBgm
        "synthAmb" -> cfg.stages.synthAmb
        else -> emptyList()
    }
    return ids.mapNotNull { id -> cfg.models.firstOrNull { it.id == id && (it.enabled || it.testOk == true) && it.testOk != false } }
        .mapNotNull { m ->
            val p = cfg.providers.firstOrNull { it.id == m.providerId && it.enabled }
            if (p == null) null else AiSpeechClient.ModelRef(m, p)
        }
}

/** 宽松 JSON 数组解析兜底 */
internal fun JSONArray.objects(): List<JSONObject> = buildList {
    for (i in 0 until length()) optJSONObject(i)?.let { add(it) }
}
