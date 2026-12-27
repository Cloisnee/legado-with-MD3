package io.legado.app.help.readaloud.analysis

import io.legado.app.data.repository.AiModelEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.IOException

internal enum class FailureKind { RESPONSE, VALIDATION, TERMINAL }

/** One ledger per executing model. A failed attempt debits exactly one counter. */
internal class ModelAttempts(private val responses: Int, private val validations: Int) {
    constructor(model: AiModelEntry) : this(model.requestAttempts, model.validateRetries)
    var respFails = 0; private set
    var validFails = 0; private set
    var repeats = 0; private set
    fun retry(kind: FailureKind): Boolean = when (kind) {
        FailureKind.RESPONSE -> ++respFails < responses.coerceIn(1,5)
        FailureKind.VALIDATION -> ++validFails <= validations.coerceIn(0,5)
        FailureKind.TERMINAL -> false
    }
    fun summary() = "响应失败 $respFails、校验失败 $validFails、重试 $repeats 次"
    suspend fun <T> run(classify: (Exception) -> FailureKind = ::failureKind, action: suspend () -> T): T {
        while (true) {
            currentCoroutineContext().ensureActive()
            try { return action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (!retry(classify(e))) throw e
                delay(500L * (repeats + 1))
                repeats++
            }
        }
    }
}

internal open class ModelFailure(message: String, val kind: FailureKind, val statusCode: Int = 0) : IOException(message)
/** An asynchronous creation may have been accepted. Switching provider is not a safe retry. */
internal class UnconfirmedMediaTask : ModelFailure("任务创建结果未确认，已停止以免重复扣费", FailureKind.TERMINAL)

internal fun failureKind(e: Exception) = when (e) {
    is ModelFailure -> e.kind
    is IOException -> FailureKind.RESPONSE
    else -> FailureKind.TERMINAL
}

/** Never interpolate a vendor body, URL or echoed prompt. Only stable codes and known categories leave this boundary. */
internal object ModelErrors {
    private val quota = Regex("insufficient|quota|balance|credit|arrear|overdue|billing|欠费|余额|额度|配额|资源包耗尽", RegexOption.IGNORE_CASE)
    fun exhausted(text: String) = quota.containsMatchIn(text)
    fun businessFailure(obj: JSONObject): Boolean {
        val error = obj.opt("error")
        val failed = error != null && error !== JSONObject.NULL && error != false && error.toString() !in setOf("", "{}", "[]")
        val badCode = !obj.isNull("code") && obj.optString("code").uppercase() !in setOf("", "0", "200", "SUCCESS", "OK")
        return failed || badCode || obj.opt("success") == false ||
            obj.optString("status").uppercase() in setOf("FAILED", "ERROR", "DENIED", "REJECTED", "CANCELED", "CANCELLED")
    }
    fun businessKind(text: String): FailureKind {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return FailureKind.TERMINAL
        val error = root.optJSONObject("error") ?: root
        val code = error.optString("code").ifBlank { error.optString("status") }.ifBlank { error.optString("type") }
        val message = error.optString("message") + root.optString("error")
        if (code in setOf("401", "402", "403") || exhausted("$code $message")) return FailureKind.TERMINAL
        if (Regex("resource_exhausted|rate.?limit|too many requests|临时限流|服务繁忙|overloaded", RegexOption.IGNORE_CASE).containsMatchIn("$code $message"))
            return FailureKind.RESPONSE
        return kind(code.toIntOrNull() ?: 200, message)
    }
    fun kind(status: Int, text: String) = when {
        status in setOf(401,402,403) || exhausted(text) -> FailureKind.TERMINAL
        status == 408 || status == 429 || status in 500..599 -> FailureKind.RESPONSE
        else -> FailureKind.TERMINAL
    }
    fun describe(step: String, status: Int, body: String): String {
        val obj = runCatching { JSONObject(body.trimStart('\uFEFF',' ','\n','\t','\r')) }.getOrNull()
        val error = obj?.optJSONObject("error") ?: obj
        fun safe(value: String?) = value?.takeIf { it.matches(Regex("[a-zA-Z0-9_.-]{1,64}")) &&
            !it.startsWith("sk-", true) && !it.contains("cosyvoice", true) && it != "null" }
        val code = safe(error?.optString("code"))
        val request = safe(obj?.optString("request_id")?.ifBlank { obj.optString("requestId") })
            ?: safe(error?.optString("request_id"))
        val category = when {
            status == 401 || status == 403 -> "鉴权或权限不足"
            status == 402 || exhausted(body) -> "额度不足或欠费"
            status == 429 -> "请求限流"
            status in 500..599 -> "服务暂不可用"
            status in 400..499 -> "请求参数或路径被拒绝"
            else -> "平台返回业务错误"
        }
        return listOfNotNull(step, "HTTP $status", code?.let { "code=$it" }, "message=$category",
            request?.let { "request_id=$it" }).joinToString(" · ")
    }
}
