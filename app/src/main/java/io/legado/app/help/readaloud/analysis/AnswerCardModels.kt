package io.legado.app.help.readaloud.analysis

import io.legado.app.data.repository.AiThinkingMode
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.security.MessageDigest

/** Exact endpoint/model/thinking profiles from the interface trials. No provider is provisioned here. */
internal object AnswerCardModels {
    const val VERSION = "v4.3-card1"
    private const val SCHEMA_REVISION = "conditional-answers-fixed-probe-2"
    const val INPUT_CAP = 24_576
    private data class Profile(val mode: String, val tokens: Int)
    private val profiles = mapOf(
        ("https://api.agnes-ai.cn/v1" to "agnes-2.5-flash") to Profile(AiThinkingMode.NONE, 2304),
        ("https://api.agnes-ai.cn/v1" to "agnes-3.0-flash") to Profile(AiThinkingMode.NONE, 4096),
        ("https://apihub.agnes-ai.com/v1" to "agnes-3.0-flash") to Profile(AiThinkingMode.NONE, 2304),
        ("https://apihub.agnes-ai.com/v1" to "agnes-2.5-flash") to Profile(AiThinkingMode.CHAT_TEMPLATE_KWARGS, 4096),
        ("https://discovery-api.intern-ai.org.cn/v1" to "qwen3.8-27b") to Profile(AiThinkingMode.CHAT_TEMPLATE_KWARGS, 4096),
        ("https://discovery-api.intern-ai.org.cn/v1" to "deepseek-v4.1-flash-1017") to Profile(AiThinkingMode.THINKING_DISABLED, 4096),
        ("https://api-inference.modelscope.cn/v1" to "Qwen/Qwen3.8-Flash-Next") to Profile(AiThinkingMode.ENABLE_THINKING_FALSE, 4096),
        ("https://api-inference.modelscope.cn/v1" to "deepseek-ai/DeepSeek-V4.1-Flash-1017") to Profile(AiThinkingMode.THINKING_DISABLED, 4096),
    )
    private val negative = setOf(
        "https://api-inference.modelscope.cn/v1" to "Qwen/Qwen3.8-27B",
        "https://maas-api.unisound.com/v1" to "u2-flash",
    )

    data class Route(val base: String, val key: String, val maxTokens: Int)

    fun route(ref: AiSpeechClient.ModelRef, forProbe: Boolean = false): Route? {
        val p = ref.provider
        val m = ref.model
        // 显式测试入口可以验证尚未启用的模型；路由键不含 enabled，验证结果与启用后共享。
        if ((!forProbe && (!p.enabled || !m.enabled)) || p.kind != "chat" || !p.protocol.equals("openai", ignoreCase = true) ||
            p.apiKey.isBlank() || m.modelId.isBlank()
        ) return null
        val url = p.baseUrl.trim().toHttpUrlOrNull() ?: return null
        if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty() || url.query != null || url.fragment != null) {
            return null
        }
        val base = url.toString().trimEnd('/')
        val combination = base to m.modelId
        if (combination in negative) return null
        val mode = m.effectiveThinkingMode.let { if (it == AiThinkingMode.AUTO) AiThinkingMode.ENABLE_THINKING_FALSE else it }
        val maxTokens = profiles[combination]?.takeIf { it.mode == mode }?.tokens ?: 4096
        val config = listOf(VERSION, SCHEMA_REVISION, base, "openai", m.modelId, mode, maxTokens.toString(), p.apiKey)
        val key = MessageDigest.getInstance("SHA-256").digest(
            config.joinToString("") { "${it.length}:$it" }.toByteArray(),
        ).joinToString("") { "%02x".format(it.toInt() and 255) }
        return Route(base, key, maxTokens)
    }
}

/** Local account-scoped results. Capability proofs are neither exported nor written to logs. */
internal class AnswerCardQualifications(private val file: File, private val onChange: () -> Unit) {
    private val approved = runCatching { file.readLines().filter { it.matches(KEY) }.toMutableSet() }
        .getOrDefault(mutableSetOf())
    private val violations = HashMap<String, Int>()

    @Synchronized fun accepts(route: AnswerCardModels.Route): Boolean = route.key in approved

    @Synchronized fun verify(route: AnswerCardModels.Route, ok: Boolean) {
        if (ok) {
            violations.remove(route.key)
            approved.add(route.key)
        } else approved.remove(route.key)
        store()
    }

    @Synchronized fun report(route: AnswerCardModels.Route, failure: CardFailure?) {
        if (failure == null) {
            violations.remove(route.key)
        } else if (failure.violation && route.key in approved) {
            val count = (violations[route.key] ?: 0) + 1
            violations[route.key] = count
            if (count >= 2) {
                approved.remove(route.key)
                store()
            }
        }
    }

    private fun store() {
        runCatching { file.writeText(approved.sorted().joinToString("\n")) }
        onChange()
    }

    private companion object {
        val KEY = Regex("[a-f0-9]{64}")
    }
}
