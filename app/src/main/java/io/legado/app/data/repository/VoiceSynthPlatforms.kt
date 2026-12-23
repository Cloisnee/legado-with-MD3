package io.legado.app.data.repository

import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

enum class VoiceDesignCapability { LOCAL_REF, CLOUD_ID }

object VoiceSynthPlatforms {
    val kinds = listOf("chat", "voice_design", "voice_clone", "audio", "image")
    data class Template(val id: String, val name: String, val baseUrl: String, val models: List<String>,
        val capability: VoiceDesignCapability = VoiceDesignCapability.LOCAL_REF)
    private const val MIMO = "https://api.xiaomimimo.com/v1"
    private const val FISH = "https://api.fish.audio/v1"
    val DESIGN_TEMPLATES = listOf(
        Template("mimo_vd", "小米 MiMo · 声音设计", MIMO, listOf("mimo-v2.5-tts-voicedesign")),
        Template("dashscope_vd", "阿里云百炼 · Qwen 声音设计", "https://dashscope.aliyuncs.com/api/v1",
            listOf("qwen3-tts-vd-realtime-2025-12-16"), VoiceDesignCapability.CLOUD_ID),
        Template("fish_vd", "Fish Audio · VoiceDesign", FISH, listOf("voice-design-1")),
        Template("custom", "自定义声音设计平台", "", emptyList()),
    )
    val CLONE_TEMPLATES = listOf(
        Template("mimo_vc", "小米 MiMo · 声音克隆", MIMO, listOf("mimo-v2.5-tts-voiceclone")),
        Template("fish_vc", "Fish Audio · 声音克隆", FISH, listOf("s3-pro-free", "s1")),
        Template("custom", "自定义声音克隆平台", "", emptyList()),
    )
    fun templates(kind: String) = when (kind) {
        "voice_design" -> DESIGN_TEMPLATES
        "voice_clone" -> CLONE_TEMPLATES
        else -> emptyList()
    }
    fun isVoice(kind: String) = templates(kind).isNotEmpty()
    fun cloud(p: AiProvider) = DESIGN_TEMPLATES.any { it.id == p.platform && it.capability == VoiceDesignCapability.CLOUD_ID }

    private val probe by lazy { OkHttpClient.Builder().followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build() }
    suspend fun probeProvider(p: AiProvider): TestResult {
        if (p.apiKey.isBlank()) return TestResult(false, 0, "未填写 API Key", AiModelTestCategory.AUTH)
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        return try {
            val base = p.baseUrl.trim().trimEnd('/')
            val req = Request.Builder().header("Authorization", "Bearer ${p.apiKey}")
            when (p.platform) {
                "fish_vc", "fish_vd" -> req.url("$base/model?self=true&page_size=1")
                "dashscope_vd" -> req.url("$base/services/audio/tts/customization").post(
                    """{"model":"qwen-voice-enrollment","input":{"action":"list","page_size":1,"page_index":0}}"""
                        .toRequestBody("application/json".toMediaType()))
                else -> req.url("$base/models")
            }
            probe.newCall(req.build()).readCancellable { res ->
                val content = res.peekBody(65536).string().replace(p.apiKey, "***")
                when (res.code) {
                    401, 403 -> TestResult(false, elapsed(), "鉴权失败", AiModelTestCategory.AUTH)
                    429 -> TestResult(false, elapsed(), "请求限流", AiModelTestCategory.RATE_LIMIT)
                    else -> AiModelTestCategory.response(res.code, content, elapsed())
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { TestResult(false, elapsed(), "人声平台连接失败，请检查地址与凭据", AiModelTestCategory.NETWORK) }
    }
}
