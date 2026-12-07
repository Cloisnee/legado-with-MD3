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
    )

    private class RateLimitedException(message: String) : Exception(message)

    private companion object {
        /** Anthropic Messages API 规范强制必填 max_tokens（缺失直接 400），仅 Claude 分支保留。 */
        const val CLAUDE_REQUIRED_MAX_TOKENS = 8192
    }

    /** 统一分析超时（毫秒）：AI 分析设置 timeoutSec（30..600，默认 120） */
    private suspend fun unifiedTimeoutMs(): Long =
        runCatching { analysisConfig.load().timeoutSec }
            .getOrDefault(120)
            .coerceIn(30, 600) * 1000L

    /** 流式客户端：read/write 按「每次读写」计；callTimeout 按「整次请求」计（总超时） */
    private fun streamClient(timeoutMs: Long, totalTimeoutMs: Long = timeoutMs): OkHttpClient =
        aiModels.http().newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(totalTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    /**
     * 两级重试（复刻脚本 callAIValidated）：
     *  - 第一级「响应问题」：超时/HTTP错/非JSON → 每模型 requestAttempts 次；
     *  - 第二级「内容校验」：JSON 合法但字段不符 → 每模型 validateRetries 次，失败原因作为 failHint 顺延进下一次提示词；
     *  - 两计数器独立；全部耗尽 → 换下一模型；队列耗尽返回 null（调用方走兜底）。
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
        val summaries = ArrayList<String>()
        for (ref in refs) {
            // 模型设置里的「超时」与全局「统一超时」取更短者：模型级真正生效，全局仍作硬上限。
            val timeoutMs = minOf(
                ref.model.timeoutMs.coerceIn(5_000L, 600_000L),
                globalTimeoutMs,
            )
            val respMax = ref.model.requestAttempts.coerceIn(1, 5)
            val validMax = ref.model.validateRetries.coerceIn(0, 5)
            var respFails = 0
            var validFails = 0
            var failHint = ""
            var consecutive429 = 0
            var rateLimits = 0
            var lastReason = ""
            while (true) {
                val call = callOnce(
                    ref = ref,
                    system = system,
                    user = promptFactory(failHint),
                    timeoutMs = timeoutMs,
                    totalTimeoutMs = timeoutMs,
                    context = context,
                    rateLimitAttempt = consecutive429 + 1,
                    onProgress = onProgress,
                )
                val raw = call.raw
                if (raw == null) {
                    val reason = if (call.rateLimited) "429 限流" else call.failReason.ifBlank { "未知原因" }
                    if (onFailure?.invoke(reason) == true) return@withContext null
                    if (call.rateLimited) {
                        consecutive429++
                        rateLimits++
                        lastReason = "429 限流"
                        // 前两次原模型重试（服务商暂停期内排队等待）；第三次按响应失败处理
                        if (consecutive429 < 3) continue
                        respFails++
                        consecutive429 = 0
                        if (respFails >= respMax) break
                        continue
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

    /** 单次调用：stream=true 请求 + 逐行读取（SSE 优先，普通 JSON 回退） */
    private suspend fun callOnce(
        ref: ModelRef,
        system: String,
        user: String,
        timeoutMs: Long,
        totalTimeoutMs: Long,
        context: AiSchedulerContext?,
        rateLimitAttempt: Int,
        onProgress: ((String) -> Unit)? = null,
    ): CallOutcome {
        return try {
            val base = ref.provider.baseUrl.trim().trimEnd('/')
            require(base.isNotBlank()) { "BaseUrl 为空" }
            val protocol = ref.provider.protocol.lowercase()
            val jsonType = "application/json; charset=utf-8".toMediaType()
            val request = when (protocol) {
                "google" -> Request.Builder()
                    .url("$base/models/${ref.model.modelId}:streamGenerateContent?alt=sse&key=${ref.provider.apiKey}")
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
                                    if (ref.model.effectiveThinkingMode != AiThinkingMode.NONE) {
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
                            if (ref.model.effectiveThinkingMode != AiThinkingMode.NONE) {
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
            val text = executeCall(ref, request, timeoutMs, totalTimeoutMs, context, rateLimitAttempt) { response ->
                readStreamBody(protocol, response, totalTimeoutMs, onProgress)?.takeIf(String::isNotBlank) ?: error("空响应")
            }
            CallOutcome(text)
        } catch (e: RateLimitedException) {
            CallOutcome(null, e.message ?: "HTTP 429", rateLimited = true)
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
        ref: ModelRef, base: String, system: String, user: String, schema: JSONObject? = null,
    ): Request {
        val body = JSONObject()
            .put("model", ref.model.modelId)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
            .put("stream", true).put("temperature", 0)
        applyOpenAiThinking(body, ref.model)
        if (schema != null) {
            body.put("response_format", JSONObject().put("type", "json_schema").put("json_schema",
                JSONObject().put("name", "readaloud_card").put("strict", true).put("schema", schema)))
        }
        return Request.Builder().url("$base/chat/completions")
            .header("Authorization", "Bearer ${ref.provider.apiKey}")
            .header("Connection", "keep-alive")
            .apply { if (schema != null) header("Accept", "text/event-stream") }
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }

    internal data class CardModel(val ref: ModelRef, val route: AnswerCardModels.Route)

    internal fun cardModels(refs: List<ModelRef>): List<CardModel> = refs.mapNotNull { ref ->
        // v1.1：导入有效模型配置即可直接开播，不再依赖本机「严格答题卡验证」文件。
        AnswerCardModels.route(ref)?.let { CardModel(ref, it) }
    }.distinctBy { it.route.key }

    internal fun accepts(model: CardModel): Boolean = aiModels.answerCards.accepts(model.route)

    internal data class CardCall(
        val failure: CardFailure?,
        val httpCode: Int?,
        val streamErrorCode: Int?,
        val contentSeen: Boolean,
        val finish: String,
        val fields: Int,
        val chapters: Int,
        val inputTokens: Int?,
        val outputTokens: Int?,
        val sent: Boolean,
        val issue: String,
        val rejectedChapter: String? = null,
    )

    internal suspend fun sendCard(
        model: CardModel, system: String, prompt: String, schema: JSONObject,
        shapes: Map<String, CardShape.Fields>,
        context: AiSchedulerContext, rateLimitAttempt: Int = 1, validConfig: () -> Boolean = { true },
        onStart: (timeoutMs: Long, callTimeoutMs: Long) -> Unit = { _, _ -> },
        onChapter: (String, JSONObject) -> Unit,
    ): CardCall {
        val timeout = minOf(model.ref.model.timeoutMs.coerceIn(5000L, 600_000L), unifiedTimeoutMs())
        val reader = AnswerCardStream(shapes)
        var stream: CardSseBody? = null
        var httpCode: Int? = null
        var sent = false
        var issue = ""
        val failure = try {
            val request = openAiRequest(model.ref, model.route.base, system, prompt, schema)
            val total = (timeout * shapes.size.coerceAtLeast(1)).coerceAtMost(1_800_000L)
            executeCall(model.ref, request, timeout, total, context, rateLimitAttempt,
                strict = true, onStart = {
                    requireCard(validConfig(), CardFailure.STALE)
                    onStart(timeout, total)
                    sent = true
                }) { response ->
                httpCode = response.code
                if (response.code == 429) throw RateLimitedException("HTTP 429")
                if (!response.isSuccessful) throw CardRejected(when (response.code) {
                    401, 403 -> CardFailure.AUTH
                    400, 422 -> if (isUnsupportedSchema(response.peekBody(4096).string())) {
                        CardFailure.UNSUPPORTED_SCHEMA
                    } else CardFailure.HTTP
                    else -> CardFailure.HTTP
                })
                val body = CardSseBody(response)
                stream = body
                try {
                    reader.read(body, onChapter)
                } catch (e: CardRejected) {
                    if (e.reason == CardFailure.RATE_LIMIT) throw RateLimitedException("SSE 429")
                    throw e
                }
            }
            null
        } catch (e: RateLimitedException) {
            CardFailure.RATE_LIMIT
        } catch (e: CardRejected) {
            currentCoroutineContext().ensureActive()
            issue = e.issue
            e.reason
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            context.fence?.reason?.let { throw CancellationException(it) }
            if (e.isTimeoutError()) CardFailure.TIMEOUT else CardFailure.NETWORK
        }
        return CardCall(failure, httpCode, stream?.errorStatus, stream?.contentSeen == true, stream?.finish.orEmpty(),
            reader.fieldsRead, reader.chaptersRead, stream?.inputTokens, stream?.outputTokens, sent, issue, reader.rejectedChapter)
    }

    internal fun recordCardProtocol(model: CardModel, failure: CardFailure?) {
        if (failure == CardFailure.UNSUPPORTED_SCHEMA) aiModels.answerCards.verify(model.route, false)
        else aiModels.answerCards.report(model.route, failure)
    }

    /** Invoked only by the explicit model test. The random answers never appear in the prompt. */
    suspend fun verifyAnswerCards(ref: ModelRef): String = withContext(Dispatchers.IO) {
        val route = AnswerCardModels.route(ref, forProbe = true) ?: return@withContext "严格答题卡不可用"
        val model = CardModel(ref, route)
        val text = v4ProbeChapter()
        val selection = CardShape.Fields(mapOf("p1u1" to CardShape.Shared("flag", CardShape.Text(listOf("T", "F")))))
        val director = io.legado.app.help.readaloud.analysis.v4.LineDirectorCard(text.first, text.second, 0, 0, emptyList())
        val observation = io.legado.app.help.readaloud.analysis.v4.ObservationCard(text.first,
            io.legado.app.help.readaloud.analysis.v4.LineDirectionPayload(emptyList(), emptyList(), 0),
            text.second, emptyList())
        // Each of the real wire shapes must work, including shared references and structured observation items.
        val probes = listOf(
            Probe(AiTaskKind.STAGE1, "c1", selection, "判定这句直接台词，按卡填 T。") { it.getString("p1u1") == "T" },
            Probe(AiTaskKind.STAGE1B, "c1", director.shape(), director.prompt + "\n林砚的 s1 情绪填冷笑，读法填压低声音。") {
                director.decode(it).lines.singleOrNull()?.let { line -> line.emotion == "冷笑" && line.localKey == "s1" } == true
            },
            Probe(AiTaskKind.STAGE2, "c1", observation.shape(), observation.prompt +
                "\n列出仅被提及的白医生 M1，并以本章原句简记职业医生（sub=M1，kind=OCCUPATION）。") {
                val decoded = observation.decode(it)
                decoded.mentions.any { person -> person.surface == "白医生" } && decoded.facts.any { fact -> fact.kind == "OCCUPATION" }
            },
        )
        for (probe in probes) {
            val shape = mapOf(probe.key to probe.shape)
            val context = AiSchedulerContext(probe.kind, AiPriority.P4_ENRICH, "", emptyList(), false)
            var checked = false
            val positive = sendCard(model, "按 JSON Schema 和题面示例输出。", probe.prompt,
                CardShape.schema(shape), shape, context) { _, row -> checked = runCatching { probe.check(row) }.getOrDefault(false) }
            if (positive.failure != null || !checked) {
                if (positive.failure?.violation == true || positive.failure == CardFailure.UNSUPPORTED_SCHEMA) {
                    aiModels.answerCards.verify(route, false)
                }
                return@withContext "严格答题卡暂未验证（${probe.kind}：${positive.failure?.label ?: "示例答卷不符"}）"
            }
        }
        val shapes = mapOf("c1" to director.shape())
        val schema = CardShape.schema(shapes)
        val context = AiSchedulerContext(AiTaskKind.STAGE1B, AiPriority.P4_ENRICH, "", emptyList(), false)
        val prompt = "严格 JSON Schema 接口的负对照。"
        val negativeSchema = JSONObject(schema.toString()).put("type", "invalid_json_schema_test_type")
        val negative = sendCard(model, "只输出 JSON。", prompt, negativeSchema, shapes, context) { _, _ -> }
        val rejected = !negative.contentSeen &&
            (negative.httpCode.isSchemaRejection() || negative.streamErrorCode.isSchemaRejection())
        val transient = negative.failure in setOf(CardFailure.AUTH, CardFailure.RATE_LIMIT, CardFailure.TIMEOUT, CardFailure.NETWORK) ||
            (negative.httpCode ?: 0) >= 500 || (negative.streamErrorCode ?: 0) >= 500
        if (!transient) aiModels.answerCards.verify(route, rejected)
        if (rejected) "严格答题卡已验证" else "严格答题卡暂未验证（无效 Schema 对照）"
    }

    private data class Probe(val kind: AiTaskKind, val key: String, val shape: CardShape.Fields,
        val prompt: String, val check: (JSONObject) -> Boolean)

    private fun v4ProbeChapter(): Pair<io.legado.app.help.readaloud.analysis.v4.BatchAnalysisRunner.ChapterText,
        List<io.legado.app.domain.model.readaloud.v4.RaSegment>> {
        val body = "林砚嗤了一声，说：“让开。”名单上另有白医生。"
        val paragraph = io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph(0, body, 0)
        val span = body.indexOf('“')..body.indexOf('”')
        val segment = io.legado.app.domain.model.readaloud.v4.RaSegment("", "", "", 0, 0,
            span.first, span.last + 1, span.first, body.substring(span), io.legado.app.domain.model.readaloud.SpeechRoleType.Character)
        return io.legado.app.help.readaloud.analysis.v4.BatchAnalysisRunner.ChapterText(
            0, "接口测试", listOf(paragraph), "", "", "probe",
        ) to listOf(segment)
    }

    private fun Int?.isSchemaRejection() = this == 400 || this == 422

    /** 许可 + 取消联动 + 读取；真正的网络出口。 */
    private suspend fun <T> executeCall(
        ref: ModelRef,
        request: Request,
        timeoutMs: Long,
        totalTimeoutMs: Long,
        context: AiSchedulerContext?,
        rateLimitAttempt: Int,
        strict: Boolean = false,
        onStart: () -> Unit = {},
        read: (Response) -> T,
    ): T {
        val client = streamClient(timeoutMs, totalTimeoutMs).let {
            if (strict) it.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
                .followSslRedirects(false).build() else it
        }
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
                                    if (!strict && response.code == 429) throw RateLimitedException("HTTP 429")
                                    if (!strict && !response.isSuccessful) error("HTTP ${response.code}")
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
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                    chunk.optJSONArray("choices")?.optJSONObject(0)
                        ?.optString("finish_reason").orEmpty().takeIf { it.isNotEmpty() }?.let { finishReason = it }
                    chunk.optJSONObject("delta")?.optString("stop_reason").orEmpty()
                        .takeIf { it.isNotEmpty() }?.let { finishReason = it }
                    chunk.optJSONArray("candidates")?.optJSONObject(0)
                        ?.optString("finishReason").orEmpty().takeIf { it.isNotEmpty() }?.let { finishReason = it }
                    if (chunk.has("error")) {
                        val detail = chunk.optJSONObject("error")
                        val errorCode = listOf(detail?.optString("code"), detail?.optString("type"),
                            detail?.optString("status"), detail?.optString("message")).joinToString(" ").lowercase()
                        if (detail?.optInt("code") == 429 || detail?.optInt("status") == 429 ||
                            listOf("rate_limit", "rate limit", "resource_exhausted", "too many requests").any { it in errorCode }
                        ) throw RateLimitedException("流式限流: ${errorCode.take(160)}")
                        errMsg = chunk.optJSONObject("error")?.optString("message")
                            ?.takeIf { it.isNotBlank() } ?: chunk.opt("error")?.toString().orEmpty()
                        continue
                    }
                    when (protocol) {
                        "google" -> {
                            appendGoogleChunk(sse, chunk)
                        }
                        "claude" -> {
                            when (chunk.optString("type")) {
                                "content_block_delta" -> {
                                    val t = chunk.optJSONObject("delta")?.optString("text").orEmpty()
                                    sse.append(t)
                                }
                                "error" -> errMsg = chunk.optJSONObject("error")?.optString("message")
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
            sse.toString().takeIf { it.isNotBlank() }
        } else {
            extractContent(protocol, plain.toString())
        }
    }

    /** openai 风格分片：choices[0].delta.content 累加；个别网关发整段 message.content 时替换 */
    private fun appendOpenAiChunk(acc: StringBuilder, chunk: JSONObject) {
        val ch0 = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return
        val msgContent = ch0.optJSONObject("message")?.optString("content").orEmpty()
        if (msgContent.isNotEmpty()) {
            acc.setLength(0)
            acc.append(msgContent)
        }
        val delta = ch0.optJSONObject("delta")?.optString("content").orEmpty()
        if (delta.isNotEmpty()) {
            acc.append(delta)
        }
    }

    /** google 流式分片：candidates[0].content.parts[].text 逐段拼接 */
    private fun appendGoogleChunk(acc: StringBuilder, chunk: JSONObject) {
        val parts = chunk.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val t = parts.optJSONObject(i)?.optString("text").orEmpty()
            acc.append(t)
        }
    }

    /** 普通（非流式）响应解析：兜底路径共用 */
    private fun extractContent(protocol: String, body: String): String? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val text = when (protocol) {
            "google" -> root.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                ?.optString("text")
            "claude" -> root.optJSONArray("content")?.optJSONObject(0)?.optString("text")
            else -> root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?.let { msg ->
                    val content = msg.optString("content").orEmpty()
                    if (content.isBlank()) msg.optString("reasoning_content").orEmpty() else content
                }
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
        "stage1b" -> cfg.stages.stage1b
        "stage2" -> cfg.stages.stage2
        "resolve" -> cfg.stages.resolve
        "archive" -> cfg.stages.archive
        "audioDirector" -> cfg.stages.audioDirector
        "synthSfx" -> cfg.stages.synthSfx
        "synthBgm" -> cfg.stages.synthBgm
        "synthAmb" -> cfg.stages.synthAmb
        else -> emptyList()
    }
    return ids.mapNotNull { id -> cfg.models.firstOrNull { it.id == id && it.enabled } }
        .mapNotNull { m ->
            val p = cfg.providers.firstOrNull { it.id == m.providerId && it.enabled }
            if (p == null) null else AiSpeechClient.ModelRef(m, p)
        }
}

/** 宽松 JSON 数组解析兜底 */
internal fun JSONArray.objects(): List<JSONObject> = buildList {
    for (i in 0 until length()) optJSONObject(i)?.let { add(it) }
}
