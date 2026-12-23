package io.legado.app.data.repository

import org.json.JSONArray
import org.json.JSONObject

/** 同一分类同时驱动探测结果、持久化与三态 UI，避免音频/文本各自误判。 */
object AiModelTestCategory {
    const val PASS = "pass"
    const val QUOTA = "quota"
    const val RATE_LIMIT = "rate_limit"
    const val AUTH = "auth"
    const val BAD_MODEL = "bad_model"
    const val NETWORK = "network"
    const val OTHER = "other"

    fun classify(code: Int, detail: String): String {
        val text = detail.lowercase()
        fun contains(vararg words: String) = words.any { it in text }
        return when {
            code == 401 || contains("invalid_api_key", "authentication_error", "unauthorized", "key 无效", "未填写 api key") -> AUTH
            code == 402 || contains("insufficient", "quota", "余额", "额度不足", "balance", "credit") -> QUOTA
            code == 429 || contains("rate_limit", "too many requests", "限流", "频率") -> RATE_LIMIT
            code == 404 || contains("model_not_found", "not found", "is image", "is video", "image 模型", "video 模型", "embeddings") -> BAD_MODEL
            code in 200..299 -> PASS
            else -> OTHER
        }
    }

    fun label(category: String): String = when (category) {
        PASS -> "已通过"
        QUOTA -> "Key 有效 · 余额不足"
        RATE_LIMIT -> "Key 有效 · 限流"
        AUTH -> "Key 无效"
        BAD_MODEL -> "模型不可用"
        NETWORK -> "网络/超时"
        else -> "其他错误"
    }

    fun isWarning(category: String) = category == QUOTA || category == RATE_LIMIT

    fun response(code: Int, body: String, latencyMs: Long): TestResult {
        val bounded = body.take(4096)
        val obj = runCatching { JSONObject(body) }.getOrNull()
        if (code in 200..299) {
            // 成功正文绝不做关键词匹配；仅显式非空 error 且无正常载荷的中转站伪 200 才进入失败分类。
            val err = if (obj != null && obj.has("error") && !obj.isNull("error")) obj.opt("error") else null
            val hasError = when (err) {
                null -> false
                is JSONObject -> err.length() > 0
                is JSONArray -> err.length() > 0
                is Boolean -> err
                else -> err.toString().let { it.isNotBlank() && !it.trim().equals("null", ignoreCase = true) }
            }
            val hasPayload = obj != null && listOf("choices", "candidates", "content").any { obj.has(it) && !obj.isNull(it) }
            if (!hasError || hasPayload) return TestResult(true, latencyMs, "", PASS)
        }
        val detail = obj?.optJSONObject("error")?.optNonNullString("message")?.takeIf { it.isNotBlank() }
            ?: listOf("message", "error", "detail").firstNotNullOfOrNull { key ->
                obj?.optNonNullString(key)?.takeIf { it.isNotBlank() }
            } ?: bounded
        val category = classify(code, "$detail\n$bounded").let { if (it == PASS) OTHER else it }
        val raw = if (detail != bounded && bounded.isNotBlank()) "\n原始响应：$bounded" else ""
        return TestResult(false, latencyMs, "[${label(category)}] HTTP $code：$detail$raw", category)
    }
}

/** JSON null 与历史字面 null 都不具有文本语义。 */
internal fun JSONObject.optNonNullString(key: String): String =
    if (!has(key) || isNull(key)) "" else optString(key, "").orEmpty()
        .takeUnless { it.trim().equals("null", ignoreCase = true) }.orEmpty()

data class FetchedModel(val modelId: String, val modalityHint: String = "")

object AiModelModalityClassifier {
    private val video = listOf("video", "sora", "veo", "kling", "vidu", "wan-", "wan2", "t2v", "i2v", "runway")
    private val image = listOf("image", "imagen", "dall-e", "dalle", "flux", "sdxl", "stable-diffusion", "midjourney", "kolors", "cogview", "jimeng", "seedream", "recraft", "ideogram",
        "wanx", "nano-banana", "nanobanana", "sd3", "kontext", "hidream", "omnigen", "irag", "pixart",
        "kandinsky", "bagel", "hunyuan-image", "qwen-image")
    private val audio = listOf("audio", "tts", "whisper", "music", "sfx", "sound", "speech", "cosyvoice", "eleven_", "realtime")
    private val embedding = listOf("embed", "bge-", "rerank", "moderation", "text-similarity")

    fun classify(modelId: String, modalityHint: String = "", providerKind: String = "chat"): String {
        explicit(modalityHint)?.let { return it }
        val id = modelId.lowercase()
        return when {
            video.any { it in id } -> "video"
            image.any { it in id } -> "image"
            embedding.any { it in id } -> "embedding"
            "omni" in id -> "chat"
            audio.any { it in id } -> "audio"
            providerKind == "audio" && AudioSynthPlatforms.TEMPLATES.any { t -> t.models.any { it.modelId == id } } -> "audio"
            else -> "chat"
        }
    }

    private fun explicit(raw: String): String? {
        val hint = raw.lowercase()
        if (hint.isBlank()) return null
        return when {
            "video" in hint -> "video"
            "image" in hint -> "image"
            "embedding" in hint || "rerank" in hint || "moderation" in hint -> "embedding"
            "audio" in hint || "speech" in hint || "tts" in hint -> "audio"
            "chat" in hint || "text" in hint || "generatecontent" in hint -> "chat"
            hint.trim() == "other" -> "other"
            else -> null
        }
    }

    /** 输出模态优先于通用 type；布尔 capability=false 绝不能被当作支持。 */
    fun serverHint(model: JSONObject): String {
        fun tokens(value: Any?): String = when (value) {
            null, JSONObject.NULL -> ""
            is JSONArray -> (0 until value.length()).joinToString(" ") { tokens(value.opt(it)) }
            is JSONObject -> value.keys().asSequence().filter { !value.isNull(it) && value.opt(it) != false }
                .joinToString(" ") { "$it ${tokens(value.opt(it))}" }
            else -> value.toString()
        }
        val architecture = model.optJSONObject("architecture")
        val candidates = listOf(architecture?.opt("output_modalities"), model.opt("modality"), model.opt("type"),
            model.opt("capabilities"), model.opt("supportedGenerationMethods"))
        return candidates.firstNotNullOfOrNull { explicit(tokens(it)) }.orEmpty()
    }

    fun matches(model: AiModelEntry, provider: AiProvider): Boolean =
        if (VoiceSynthPlatforms.isVoice(provider.kind)) {
            classify(model.modelId, model.modality, provider.kind) == "audio" ||
                VoiceSynthPlatforms.templates(provider.kind).any { it.id == provider.platform && model.modelId in it.models } ||
                model.modelId.contains("voice", ignoreCase = true)
        } else classify(model.modelId, model.modality, provider.kind) == provider.kind
}
