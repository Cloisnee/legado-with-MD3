package io.legado.app.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** 仅列模型验证凭据，不提交图像任务。 */
object ImageSynthPlatforms {
    data class Template(val id: String, val name: String, val baseUrl: String,
        val protocol: String = "openai", val img2Img: Boolean = true)

    val templates = listOf(
        Template("openai_image", "OpenAI 兼容", "https://api.openai.com/v1"),
        Template("sensenova_image", "商汤 SenseNova", "https://token.sensenova.cn/v1", img2Img = true),
        Template("agnes_image", "Agnes AI（国际 / 国内站）", "https://api.agnes-ai.cn/v1"),
        Template("gemini_image", "Gemini 原生多模态生图", "https://generativelanguage.googleapis.com/v1beta", "google"),
        Template("volc_seedream", "火山即梦 Seedream", "https://ark.cn-beijing.volces.com/api/v3"),
        Template("siliconflow_image", "硅基流动 Flux / Kolors", "https://api.siliconflow.cn/v1", img2Img = false),
        Template("dashscope_wanx", "通义万相", "https://dashscope.aliyuncs.com/api/v1"),
        Template("custom", "自定义图像平台", ""),
    )
    fun effectivePlatform(provider: AiProvider): String {
        val url = runCatching { java.net.URI(provider.baseUrl.trim()) }.getOrNull()
        val host = url?.host.orEmpty().lowercase()
        fun domain(name: String) = host == name || host.endsWith(".$name")
        return when {
            domain("sensenova.cn") -> "sensenova_image"
            domain("agnes-ai.cn") || domain("agnes-ai.com") -> "agnes_image"
            provider.protocol == "google" || domain("generativelanguage.googleapis.com") -> "gemini_image"
            domain("volces.com") -> "volc_seedream"
            domain("siliconflow.cn") -> "siliconflow_image"
            "compatible-mode" in url?.path.orEmpty() -> "openai_image"
            domain("dashscope.aliyuncs.com") -> "dashscope_wanx"
            else -> templates.firstOrNull { it.id == provider.platform && it.id != "custom" }?.id ?: "openai_image"
        }
    }

    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build()
    }

    suspend fun probeProvider(provider: AiProvider): TestResult = withContext(Dispatchers.IO) {
        if (provider.apiKey.isBlank()) return@withContext TestResult(false, 0, "未填写 API Key", AiModelTestCategory.AUTH)
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        try {
            val request = Request.Builder().url(provider.baseUrl.trim().trimEnd('/') + "/models").apply {
                when (if (effectivePlatform(provider) == "gemini_image") "google" else provider.protocol) {
                    "google" -> header("x-goog-api-key", provider.apiKey)
                    "claude" -> header("x-api-key", provider.apiKey).header("anthropic-version", "2023-06-01")
                    else -> header("Authorization", "Bearer ${provider.apiKey}")
                }
            }.get().build()
            client.newCall(request).execute().use { response ->
                val body = response.peekBody(65536).string()
                val clean = if (provider.apiKey.isEmpty()) body else body.replace(provider.apiKey, "***")
                AiModelTestCategory.response(response.code, clean, elapsed())
            }
        } catch (e: java.io.IOException) {
            TestResult(false, elapsed(), "图像平台连接失败", AiModelTestCategory.NETWORK)
        } catch (e: IllegalArgumentException) {
            TestResult(false, elapsed(), "请检查平台地址与 Key 格式")
        }
    }
}
