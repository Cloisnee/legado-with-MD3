package io.legado.app.data.repository

import io.legado.app.help.readaloud.voice.*
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class VoiceDesignCapability { LOCAL_REF, CLOUD_ID }

object VoiceSynthPlatforms {
    val kinds = listOf("chat", "voice_design", "voice_clone", "audio", "image")
    data class Template(val id: String, val name: String, val baseUrl: String, val models: List<String>,
        val capability: VoiceDesignCapability = VoiceDesignCapability.LOCAL_REF)
    private const val MIMO = "https://api.xiaomimimo.com/v1"
    private const val FISH = "https://api.fish.audio/v1"
    private val fish = listOf("s3-pro-free", "s3-pro", "s2.1-pro-free", "s2.1-pro")
    val DESIGN_TEMPLATES = listOf(
        Template("mimo_vd", "小米 MiMo · 声音设计", MIMO, listOf("mimo-v2.5-tts-voicedesign")),
        Template("moss_vd", "MOSSLAND · 设计与云端复用", "https://api.moss.cn/v1", listOf("moss-voice-design-2.0")),
        Template("dashscope_vd", "阿里云百炼 · 设计与云端复用", "https://dashscope.aliyuncs.com/api/v1",
            listOf("cosyvoice-v3.5-plus", "cosyvoice-v3.5-flash"), VoiceDesignCapability.CLOUD_ID),
        Template("fish_vd", "Fish Audio · 原生设计", FISH, listOf("voice-design-1")),
        Template("custom", "自定义声音设计平台", "", emptyList()),
    )
    val CLONE_TEMPLATES = listOf(
        Template("mimo_vc", "小米 MiMo · 声音克隆", MIMO, listOf("mimo-v2.5-tts-voiceclone")),
        Template("fish_vc", "Fish Audio · 原生克隆", FISH, fish),
        Template("fish_compat", "Fish Audio · 兼容克隆", "https://api.fish.audio/compat/v1", fish.map { "fish-audio/$it" }),
        Template("custom", "自定义声音克隆平台", "", emptyList()),
    )
    fun templates(kind: String) = when (kind) {
        "voice_design" -> DESIGN_TEMPLATES
        "voice_clone" -> CLONE_TEMPLATES
        else -> emptyList()
    }
    fun isVoice(kind: String) = templates(kind).isNotEmpty()
    data class Target(val id: String, val label: String, val base: String, val user: VoiceTemplate? = null,
        val isRelay: Boolean = false) {
        val cloud get() = id == "dashscope_vd" || id == "moss_vd" || user?.supportsCloudSynth == true
        val supportsCloudDelete get() = id == "dashscope_vd" || user?.supportsCloudDelete == true
    }
    private val dashHost = Regex("dashscope(?:-intl|-us)?\\.aliyuncs\\.com|[a-z0-9-]+\\.(?:cn-beijing|ap-southeast-1|us-east-1|cn-shanghai)\\.maas\\.aliyuncs\\.com")
    fun resolve(p: AiProvider, model: String? = null): Target? {
        val url = p.baseUrl.trim().toHttpUrlOrNull() ?: return null
        if (!isVoice(p.kind) || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
        if (model != null && (model.isBlank() || model.any { it.code !in 33..126 })) return null
        val base = url.toString().trimEnd('/')
        val path = url.encodedPath.trimEnd('/')
        val design = p.kind == "voice_design"
        val manual = p.voiceProtocol.takeIf { it != "auto" } ?: p.platform.takeUnless { it.isBlank() || it == "custom" }
        if (manual?.startsWith("user.") == true) {
            val t = p.voiceTemplate?.takeIf { it.supportsKind(p.kind) && it.id == manual } ?: return null
            return Target(t.id, t.name, base, t)
        }
        val family = when (url.host) {
            "api.fish.audio" -> if ("/compat/" in "$path/") "fish_compat" else if (design) "fish_vd" else "fish_vc"
            "api.mosi.cn", "api.moss.cn" -> "moss_vd"
            "api.xiaomimimo.com" -> if (design) "mimo_vd" else "mimo_vc"
            else -> if (url.host.matches(dashHost)) "dashscope_vd" else null
        }
        val id = manual ?: family ?: return null
        if (manual == null && (!url.isHttps || url.port != 443)) return null
        if (family != null && family != id) return null
        val protocol = templates(p.kind).firstOrNull { it.id == id && it.id != "custom" } ?: return null
        val relay = manual != null && family == null
        if (!relay && model != null && model !in protocol.models &&
            !(id == "moss_vd" && model.matches(Regex("moss-voice-design-2[.]0-[0-9]{4}-[0-9]{2}-[0-9]{2}")))) return null
        val suffix = when (id) {
            "fish_compat" -> "/compat/v1"
            "dashscope_vd" -> "/api/v1"
            else -> "/v1"
        }
        val operation = when (id) {
            "fish_compat" -> "/audio/speech"
            "fish_vc" -> "/tts"
            "fish_vd" -> "/voice-design"
            "moss_vd" -> "/audio/voice/generations"
            "dashscope_vd" -> CUSTOMIZE
            else -> "/chat/completions"
        }
        val root = base.removeSuffix(operation)
        val end = root.substringAfter(url.host).substringAfter('/', "")
        if (family != null && end.isNotEmpty() && "/$end" != suffix) return null
        if (root.endsWith("/compat/v1") && id != "fish_compat") return null
        val canonical = when {
            root.endsWith(suffix) -> root
            relay && id == "fish_compat" && root.endsWith("/v1") -> root
            root.endsWith("/v1") -> return null
            else -> root + suffix
        }
        return Target(id, protocol.name, canonical, isRelay = relay)
    }
    fun ready(p: AiProvider, model: String) = resolve(p, model)?.let { it.user?.auth == "none" || p.apiKey.isNotBlank() } == true
    internal fun AiProvider.officialProbe(id: String) = when (id) {
        "fish_vd", "fish_vc", "fish_compat" -> copy(baseUrl = baseUrl.removeSuffix("/compat/v1").removeSuffix("/v1")).request("/apikey/self")
        "dashscope_vd" -> enroll(json("action" to "list_voice", "page_index" to 0, "page_size" to 1))
        else -> request("/models")
    }
    suspend fun probeProvider(p: AiProvider, model: String? = null, timeout: Long = 0): TestResult {
        val t = resolve(p, model) ?: return TestResult(false, 0, "请选择匹配协议与模型，或导入 JSON")
        if (p.apiKey.isBlank() && t.user?.auth != "none") return TestResult(false, 0, "未填写 API Key", AiModelTestCategory.AUTH)
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime()-start)/1_000_000
        return try {
            val endpoint = p.copy(baseUrl = t.base)
            val note = when {
                t.user != null -> if (t.user.probe == null) "协议已选" else {
                    VoiceTemplateClient(endpoint, model.orEmpty(), timeout).probe()
                    "连接成功"
                }
                t.isRelay -> {
                    VoiceHttp.fetch(endpoint.request("/models"), timeout).parsed()
                    "中转连接成功"
                }
                else -> {
                    val result = VoiceHttp.fetch(endpoint.officialProbe(t.id), timeout)
                    if (t.id.startsWith("fish_") || t.id == "dashscope_vd") {
                        result.document()
                        "凭据已验证"
                    } else { result.parsed(); "连接成功" }
                }
            }
            TestResult(true, elapsed(), "${t.label} · $note · 未验证合成")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val status = (e as? VoiceFailure)?.status ?: 0
            if (t.isRelay && (status == 404 || status == 405)) return TestResult(true, elapsed(),
                "${t.label}（中转） · 连通可达，中转站未提供模型查询端点 · 未验证合成")
            TestResult(false, elapsed(), "${t.label} · ${e.voiceReason()}", if (status == 401 || status == 403) AiModelTestCategory.AUTH else AiModelTestCategory.classify(status, e.voiceReason()))
        }
    }
}

/** Never accept a remote account epoch. Stale test callbacks cannot re-arm a replaced route. */
internal fun AiModelsConfig.reconcileVoices(old: AiModelsConfig?): AiModelsConfig {
    val invalid = invalidVoiceStages.toMutableSet()
    val changed = mutableSetOf<String>()
    require(voiceTemplates.distinctBy { it.id }.size == voiceTemplates.size)
    val bound = providers.map { p ->
        val before = old?.providers?.find { it.id == p.id }
        if (!VoiceSynthPlatforms.isVoice(p.kind) && !VoiceSynthPlatforms.isVoice(before?.kind.orEmpty())) return@map p
        val template = voiceTemplates.find { it.id == p.voiceProtocol }
        val next = p.copy(voiceTemplate = template)
        val same = before != null && before.copy(name = p.name, maxConcurrency = p.maxConcurrency,
            voiceEpoch = p.voiceEpoch, enabled = p.enabled) == next
        if (!same && before != null) changed.add(p.id)
        next.copy(voiceEpoch = if (same) before.voiceEpoch else java.util.UUID.randomUUID().toString())
    }
    val reset = models.map { m ->
        val prev = old?.models?.find { it.id == m.id }
        if (m.providerId in changed || (prev != null && bound.any { it.id == m.providerId && VoiceSynthPlatforms.isVoice(it.kind) } &&
                (prev.modelId != m.modelId || prev.providerId != m.providerId))) {
            m.copy(testOk = null, testCategory = null, testLatencyMs = null, testAt = 0, testMessage = null, detectedThinkingParam = "")
        } else m
    }
    fun queue(stage: String): List<String> {
        val ids = stages.queue(stage)
        if (old?.stages?.queue(stage).orEmpty().any { id ->
                val prev = old?.models?.find { it.id == id }
                prev == null || prev.providerId in changed || reset.none { it.id == id && it.providerId == prev.providerId && it.modelId == prev.modelId }
            } || ids.any { id -> reset.none { m -> m.id == id && bound.any { p -> p.id == m.providerId && p.kind == AiStageAssignments.kindFor(stage) && VoiceSynthPlatforms.ready(p, m.modelId) } } }) {
            invalid.add(stage); return emptyList()
        }
        return ids
    }
    val assigned = stages.copy(synthVoiceClone = queue("synthVoiceClone"), synthVoiceDesign = queue("synthVoiceDesign"))
    return copy(providers = bound, models = reset, stages = assigned, invalidVoiceStages = invalid)
}
