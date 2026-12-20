package io.legado.app.data.repository

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 只有协议必填的 Anthropic Messages 使用输出上限。 */
internal const val CLAUDE_REQUIRED_MAX_TOKENS = 32768

internal fun OkHttpClient.streamClient(idleTimeoutMs: Long): OkHttpClient = newBuilder()
    .retryOnConnectionFailure(false)
    .connectTimeout(minOf(idleTimeoutMs, 60_000L), TimeUnit.MILLISECONDS)
    .readTimeout(idleTimeoutMs, TimeUnit.MILLISECONDS)
    .writeTimeout(idleTimeoutMs, TimeUnit.MILLISECONDS)
    .callTimeout(0, TimeUnit.MILLISECONDS)
    .pingInterval(20, TimeUnit.SECONDS)
    .build()

/** 保持取消钩子直到读完正文；0 超时的慢流也能被用户停止。 */
internal suspend fun <T> Call.readCancellable(read: (Response) -> T): T = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) {
            val result = try { response.use(read) } catch (e: Exception) {
                cont.resumeWithException(e)
                return
            }
            cont.resume(result)
        }
    })
}

/** 缓存值与 UI 模式分离；测通与实际请求共用序列化。 */
internal object AiThinkingProbe {
    private const val ENABLE = "enable_thinking_false"
    private const val EFFORT = "reasoning_effort_none"
    private const val DISABLED = "thinking_disabled"
    private const val TEMPLATE = "chat_template_kwargs"
    private const val BUDGET = "thinking_budget_zero"
    val candidates = listOf(ENABLE, EFFORT, DISABLED, TEMPLATE, BUDGET, AiThinkingMode.NONE)

    fun supported(provider: AiProvider, model: AiModelEntry) = provider.kind == "chat" &&
        provider.protocol.lowercase() !in setOf("google", "claude") && model.effectiveThinkingMode == AiThinkingMode.AUTO

    fun applyOpenAiThinking(body: JSONObject, model: AiModelEntry) {
        if (model.effectiveThinkingMode == AiThinkingMode.NONE) return
        when (model.detectedThinkingParam) {
            AiThinkingMode.NONE -> return
            EFFORT -> body.put("reasoning_effort", "none")
            DISABLED -> body.put("thinking", JSONObject().put("type", "disabled"))
            TEMPLATE -> body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            BUDGET -> body.put("thinking_budget", 0)
            else -> body.put("enable_thinking", false)
        }
    }

    private fun request(p: AiProvider, m: AiModelEntry): Request {
        val base = p.baseUrl.trim().trimEnd('/')
        val builder = Request.Builder()
        val auto = m.effectiveThinkingMode == AiThinkingMode.AUTO
        val input = "只回复1"
        val body = JSONObject().apply {
            if (p.protocol.equals("google", true)) {
                builder.url("$base/models/${m.modelId}:generateContent?key=${p.apiKey}")
                put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", input)))))
                if (auto) put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingBudget", 0)))
            } else {
                put("model", m.modelId)
                put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", input)))
                put("temperature", 0)
                if (p.protocol.equals("claude", true)) {
                    builder.url("$base/messages").header("x-api-key", p.apiKey).header("anthropic-version", "2023-06-01")
                    put("max_tokens", CLAUDE_REQUIRED_MAX_TOKENS)
                    if (auto) put("thinking", JSONObject().put("type", "disabled"))
                } else {
                    builder.url("$base/chat/completions").header("Authorization", "Bearer ${p.apiKey}")
                    put("stream", true)
                    applyOpenAiThinking(this, m)
                }
            }
        }
        return builder.post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }

    fun thinking(choice: JSONObject?) = listOf("delta", "message").any {
        choice?.optJSONObject(it)?.optNonNullString("reasoning_content").orEmpty().isNotEmpty()
    }

    data class Reply(val code: Int, val text: String)
    fun read(response: Response): Reply {
        val text = buildString {
            val src = response.body.source()
            while (true) {
                val line = src.readUtf8Line() ?: break
                if (line.startsWith("data:") && line.substring(5).trim() == "[DONE]") break
                appendLine(line)
            }
        }
        return Reply(response.code, text.trim())
    }

    data class Detection(val test: TestResult, val param: String = "")

    suspend fun run(m: AiModelEntry, p: AiProvider, send: suspend (Request) -> Reply): Detection {
        val start = System.nanoTime()
        val detect = supported(p, m)
        val openAi = p.protocol.lowercase() !in setOf("claude", "google")
        val options = if (detect) candidates else listOf(AiThinkingMode.NONE)
        for (param in options) {
            val (code, text) = send(request(p, m.copy(detectedThinkingParam = param)))
            val latency = (System.nanoTime() - start) / 1_000_000
            val last = param == AiThinkingMode.NONE
            val status = AiModelTestCategory.response(code, text, latency)
            if (code != 200 || !status.ok) {
                if (!last && code in setOf(400, 422) && status.category !in setOf(AiModelTestCategory.AUTH,
                        AiModelTestCategory.RATE_LIMIT, AiModelTestCategory.QUOTA)) continue
                return Detection(if (status.ok) TestResult(false, latency, "HTTP $code") else status)
            }
            if (!openAi) return Detection(status)
            var reasoning = false
            var visible = false
            val streams = text.lineSequence().filter { it.startsWith("data:") }.map { it.substring(5).trim() }
            for (part in streams.ifEmpty { sequenceOf(text) }) {
                val chunk = runCatching { JSONObject(part) }.getOrNull() ?: continue
                if (!chunk.isNull("error")) {
                    val error = AiModelTestCategory.response(code, part, latency)
                    if (!error.ok) return Detection(error)
                }
                val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: continue
                reasoning = reasoning || thinking(choice)
                visible = visible || listOf("delta", "message").any {
                    choice.optJSONObject(it)?.optNonNullString("content").orEmpty().isNotBlank()
                }
            }
            if (visible && (!reasoning || last)) return Detection(status, if (detect) param else "")
            if (last) return Detection(TestResult(false, latency,
                if (reasoning) "模型仅输出思考过程、正文为空" else "模型正文为空"))
        }
        error("缺少无参数测通项")
    }
}
