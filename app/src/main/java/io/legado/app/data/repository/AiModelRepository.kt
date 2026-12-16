package io.legado.app.data.repository

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 朗读分析 · AI 模型管理（复刻自研插件「厂商模式模型管理」的存储层）。
 *
 * 结构（_store/ai_models.json）：
 *  providers：[{id,name,baseUrl,apiKey,protocol,enabled}]
 *  models   ：[{id,providerId,name,modelId,enabled,requestAttempts,validateRetries,timeoutMs,thinkingMode}]
 *  stages   ：{stage1:[...], stage2:[...], stage3:[...], audioDirector:[...]}
 *   - requestAttempts：响应尝试次数（超时/HTTP错/非JSON → 算一次），1=只试一次
 *   - validateRetries：内容校验重试次数（JSON合法但字段不符 → 算一次）
 *   - thinkingMode：关闭思考发送方式（auto/reasoning_effort…/none）
 */
data class AiProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val protocol: String = "openai",
    val enabled: Boolean = true,
    /** 类型：chat=分析模型（文本/音频分析）；audio=音频合成平台；image=图像合成平台 */
    val kind: String = "chat",
    /** 音频平台类型：stepfun / senseaudio / elevenlabs / custom（kind=audio 时有值） */
    val platform: String = "",
    /** 该服务商的最大并发请求数（1..8；AiRequestScheduler 按此控制许可池） */
    val maxConcurrency: Int = 1,
    val supportsImg2Img: Boolean = true,
)

/**
 * 「关闭思考」发送方式。不同 OpenAI 兼容网关支持的字段不同，固定发某一种会 400：
 *  - auto：按协议；OpenAI 兼容发 enable_thinking=false（不再附带 thinking，避免新版网关拒绝）
 *  - reasoning_effort_none/minimal：OpenAI 新版 reasoning_effort 字段
 *  - reasoning_object_none：部分网关的 reasoning:{effort:"none"}
 *  - enable_thinking_false / thinking_disabled / chat_template_kwargs / thinking_budget_zero：各厂商兼容写法
 *  - none：不发送任何关闭字段（不干预）
 */
object AiThinkingMode {
    const val AUTO = "auto"
    const val NONE = "none"
    const val REASONING_EFFORT_NONE = "reasoning_effort_none"
    const val REASONING_EFFORT_MINIMAL = "reasoning_effort_minimal"
    const val REASONING_OBJECT_NONE = "reasoning_object_none"
    const val ENABLE_THINKING_FALSE = "enable_thinking_false"
    const val THINKING_DISABLED = "thinking_disabled"
    const val CHAT_TEMPLATE_KWARGS = "chat_template_kwargs"
    const val THINKING_BUDGET_ZERO = "thinking_budget_zero"

    val ALL = listOf(
        AUTO,
        REASONING_EFFORT_NONE,
        REASONING_EFFORT_MINIMAL,
        REASONING_OBJECT_NONE,
        ENABLE_THINKING_FALSE,
        THINKING_DISABLED,
        CHAT_TEMPLATE_KWARGS,
        THINKING_BUDGET_ZERO,
        NONE,
    )

    fun normalize(value: String?): String =
        value?.trim().orEmpty().takeIf { it in ALL } ?: AUTO
}

data class AiModelEntry(
    val id: String,
    val providerId: String,
    val name: String,
    val modelId: String,
    val enabled: Boolean = true,
    val requestAttempts: Int = 2,
    val validateRetries: Int = 2,
    val timeoutMs: Long = 120_000L,
    /** 关闭思考发送方式（见 [AiThinkingMode]） */
    val thinkingMode: String = AiThinkingMode.AUTO,
    val testOk: Boolean? = null,
    val testLatencyMs: Long? = null,
    val testMessage: String? = null,
    val testAt: Long = 0L,
    val testCategory: String? = null,
    val modality: String = "",
) {
    val effectiveTestCategory: String
        get() = testCategory ?: when (testOk) {
            true -> AiModelTestCategory.PASS
            false -> AiModelTestCategory.classify(0, testMessage.orEmpty())
            null -> ""
        }

    /** 规范化后的关闭思考方式 */
    val effectiveThinkingMode: String
        get() = AiThinkingMode.normalize(thinkingMode)
}

data class AiStageAssignments(
    val stage1: List<String> = emptyList(),
    val stage2: List<String> = emptyList(),
    /** 三阶段：S3 闭集话语归属剧本。 */
    val stage3: List<String> = emptyList(),
    // ---- B33 背景音乐与音效（2026-09-30）----
    /** 视听规划分析模型队列（chat 模型，可多选轮换） */
    val audioDirector: List<String> = emptyList(),
    /** 合成 · 音效 模型队列（audio 平台模型，可多选轮换） */
    val synthSfx: List<String> = emptyList(),
    /** 合成 · BGM 模型队列 */
    val synthBgm: List<String> = emptyList(),
    /** 合成 · 环境声 模型队列 */
    val synthAmb: List<String> = emptyList(),
    val synthPortrait: List<String> = emptyList(),
    val synthStoryboard: List<String> = emptyList(),
) {
    fun queue(key: String): List<String> = when (key) {
        "stage1" -> stage1
        "stage2" -> stage2
        "stage3" -> stage3
        "audioDirector" -> audioDirector
        "synthSfx" -> synthSfx
        "synthBgm" -> synthBgm
        "synthAmb" -> synthAmb
        "synthPortrait" -> synthPortrait
        "synthStoryboard" -> synthStoryboard
        else -> emptyList()
    }

    companion object {
        fun kindFor(key: String) = when (key) {
            "synthSfx", "synthBgm", "synthAmb" -> "audio"
            "synthPortrait", "synthStoryboard" -> "image"
            else -> "chat"
        }
    }
}

data class AiModelsConfig(
    val providers: List<AiProvider> = emptyList(),
    val models: List<AiModelEntry> = emptyList(),
    val stages: AiStageAssignments = AiStageAssignments(),
)

class AiModelRepository(private val app: Application) {

    companion object {
        private val _changes = MutableStateFlow(0L)
        internal val changes = _changes.asStateFlow()
        private val _cardRevision = MutableStateFlow(0L)
        internal val cardRevision = _cardRevision.asStateFlow()
    }

    private fun file(): File =
        File(TtsDirProvider.baseDir(app), "_store/ai_models.json")

    suspend fun load(): AiModelsConfig = withContext(Dispatchers.IO) {
        runCatching {
            val f = file()
            if (!f.exists()) {
                val seeded = seedAudioProviders(AiModelsConfig())
                save(seeded)
                return@runCatching seeded
            }
            val obj = JSONObject(f.readText().removePrefix("\uFEFF"))
            if (!obj.optBoolean("audioSeeded", false)) {
                // B33：首次升级 —— 播种内置音频合成平台（阶跃/SenseAudio/ElevenLabs）
                val seeded = seedAudioProviders(parse(obj))
                save(seeded)
                seeded
            } else {
                parse(obj)
            }
        }.getOrDefault(AiModelsConfig())
    }

    /** 播种内置音频合成平台（幂等：已存在同 id 平台则跳过） */
    private fun seedAudioProviders(cfg: AiModelsConfig): AiModelsConfig {
        val providers = cfg.providers.toMutableList()
        val models = cfg.models.toMutableList()
        val now = System.currentTimeMillis()
        AudioSynthPlatforms.TEMPLATES.forEachIndexed { ti, t ->
            val pid = "audio_${t.platform}"
            if (providers.any { it.id == pid }) return@forEachIndexed
            providers.add(
                AiProvider(
                    id = pid,
                    name = t.name,
                    baseUrl = t.baseUrl,
                    apiKey = "",
                    protocol = "openai",
                    enabled = true,
                    kind = "audio",
                    platform = t.platform,
                )
            )
            t.models.forEachIndexed { mi, tm ->
                models.add(
                    AiModelEntry(
                        id = "m_audio_${t.platform}_${mi}_$ti$now",
                        providerId = pid,
                        name = tm.name,
                        modelId = tm.modelId,
                        modality = "audio",
                        enabled = false,
                    )
                )
            }
        }
        return cfg.copy(providers = providers, models = models)
    }

    /** B10.4.2·U9：导出原始配置 JSON（模型 + 分配；文件缺失时返回空对象） */
    suspend fun exportJson(): String = withContext(Dispatchers.IO) {
        val f = file()
        if (f.exists()) f.readText().removePrefix("\uFEFF") else "{}"
    }

    /** B10.4.2·U9：导入配置 JSON（校验后归一化覆盖写入） */
    suspend fun importJson(text: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        runCatching {
            val o = JSONObject(text.removePrefix("\uFEFF").trim())
            require(o.has("providers") || o.has("models") || o.has("stages")) { "不是有效的模型配置" }
            val cfg = parse(o)
            val ok = save(cfg)
            if (ok) {
                true to "已导入：服务商 ${cfg.providers.size} · 模型 ${cfg.models.size}"
            } else {
                false to "写入失败"
            }
        }.getOrElse { false to "导入失败：${it.localizedMessage ?: it.javaClass.simpleName}" }
    }

    private fun parse(o: JSONObject): AiModelsConfig {
        val providers = buildList {
            val arr = o.optJSONArray("providers") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                add(
                    AiProvider(
                        id = p.optNonNullString("id"),
                        name = p.optNonNullString("name"),
                        baseUrl = p.optNonNullString("baseUrl"),
                        apiKey = p.optNonNullString("apiKey"),
                        protocol = p.optNonNullString("protocol").ifBlank { "openai" },
                        enabled = p.optBoolean("enabled", true),
                        kind = p.optNonNullString("kind").ifBlank { "chat" },
                        platform = p.optNonNullString("platform"),
                        supportsImg2Img = p.optBoolean("supportsImg2Img", true),
                        maxConcurrency = p.optInt("maxConcurrency", 1).coerceIn(1, 8),
                    )
                )
            }
        }
        val models = buildList {
            val arr = o.optJSONArray("models") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                add(
                    AiModelEntry(
                        id = m.optNonNullString("id"),
                        providerId = m.optNonNullString("providerId"),
                        name = m.optNonNullString("name"),
                        modelId = m.optNonNullString("modelId"),
                        enabled = m.optBoolean("enabled", true),
                        requestAttempts = m.optInt("requestAttempts", 2).coerceIn(1, 5),
                        validateRetries = m.optInt("validateRetries", 2).coerceIn(0, 5),
                        timeoutMs = m.optLong("timeoutMs", 120_000L).coerceIn(5_000L, 600_000L),
                        thinkingMode = m.optNonNullString("thinkingMode")
                            .trim().ifBlank { AiThinkingMode.AUTO },
                        testOk = if (m.has("testOk") && !m.isNull("testOk")) {
                            m.optBoolean("testOk")
                        } else {
                            null
                        },
                        testLatencyMs = if (m.has("testLatencyMs") && !m.isNull("testLatencyMs")) {
                            m.optLong("testLatencyMs")
                        } else {
                            null
                        },
                        testMessage = m.optNonNullString("testMessage").takeIf { it.isNotBlank() },
                        testAt = m.optLong("testAt", 0L),
                        testCategory = m.optNonNullString("testCategory").takeIf { it.isNotBlank() },
                        modality = m.optNonNullString("modality"),
                    )
                )
            }
        }
        val stagesObj = o.optJSONObject("stages") ?: JSONObject()
        fun ids(key: String): List<String> {
            val arr = stagesObj.optJSONArray(key) ?: return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i)
                    if (v.isNotBlank()) add(v)
                }
            }
        }
        return AiModelsConfig(
            // 历史配置里 chat/audio 可能交错存放（旧版只做追加），读取时统一归位，
            // 使分组标题稳定且不重复；下次写入会持久化为有序形态。
            providers = normalizeProviderOrder(providers),
            models = models,
            stages = AiStageAssignments(
                stage1 = ids("stage1"),
                stage2 = ids("stage2"),
                stage3 = ids("stage3"),
                audioDirector = ids("audioDirector"),
                synthSfx = ids("synthSfx"),
                synthBgm = ids("synthBgm"),
                synthAmb = ids("synthAmb"),
                synthPortrait = ids("synthPortrait"),
                synthStoryboard = ids("synthStoryboard"),
            ),
        )
    }

    suspend fun save(cfg: AiModelsConfig): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val o = JSONObject()
            val pArr = JSONArray()
            cfg.providers.forEach { p ->
                pArr.put(JSONObject().apply {
                    put("id", p.id); put("name", p.name); put("baseUrl", p.baseUrl)
                    put("apiKey", p.apiKey); put("protocol", p.protocol); put("enabled", p.enabled)
                    put("kind", p.kind); put("platform", p.platform)
                    put("supportsImg2Img", p.supportsImg2Img)
                    put("maxConcurrency", p.maxConcurrency.coerceIn(1, 8))
                })
            }
            o.put("providers", pArr)
            val mArr = JSONArray()
            cfg.models.forEach { m ->
                mArr.put(JSONObject().apply {
                    put("id", m.id); put("providerId", m.providerId); put("name", m.name)
                    put("modelId", m.modelId); put("enabled", m.enabled)
                    put("requestAttempts", m.requestAttempts)
                    put("validateRetries", m.validateRetries)
                    put("timeoutMs", m.timeoutMs)
                    put("thinkingMode", m.effectiveThinkingMode)
                    put("testOk", m.testOk ?: JSONObject.NULL)
                    put("testLatencyMs", m.testLatencyMs ?: JSONObject.NULL)
                    put("testMessage", m.testMessage ?: JSONObject.NULL)
                    put("testAt", m.testAt)
                    put("testCategory", m.testCategory ?: JSONObject.NULL)
                    put("modality", m.modality)
                })
            }
            o.put("models", mArr)
            o.put("stages", JSONObject().apply {
                put("stage1", JSONArray(cfg.stages.stage1))
                put("stage2", JSONArray(cfg.stages.stage2))
                put("stage3", JSONArray(cfg.stages.stage3))
                put("audioDirector", JSONArray(cfg.stages.audioDirector))
                put("synthSfx", JSONArray(cfg.stages.synthSfx))
                put("synthBgm", JSONArray(cfg.stages.synthBgm))
                put("synthAmb", JSONArray(cfg.stages.synthAmb))
                put("synthPortrait", JSONArray(cfg.stages.synthPortrait))
                put("synthStoryboard", JSONArray(cfg.stages.synthStoryboard))
            })
            o.put("audioSeeded", true)
            val f = file()
            f.parentFile?.mkdirs()
            val text = o.toString()
            val previous = if (f.exists()) runCatching { parse(JSONObject(f.readText().removePrefix("\uFEFF"))) }.getOrNull() else null
            f.writeText(text)
            if (previous?.cardConfiguration() != cfg.cardConfiguration()) {
                _cardRevision.update { it + 1 }
            }
            if (previous != cfg) _changes.update { it + 1 }
            true
        }.getOrDefault(false)
    }

    private fun AiModelsConfig.cardConfiguration(): Triple<List<AiProvider>, List<AiModelEntry>, AiStageAssignments> {
        val ids = (stages.stage1 + stages.stage2 + stages.stage3).toSet()
        val active = models.filter { it.id in ids }.map {
            it.copy(testOk = null, testLatencyMs = null, testMessage = null, testAt = 0, testCategory = null)
        }
        val providerIds = active.mapTo(HashSet()) { it.providerId }
        return Triple(providers.filter { it.id in providerIds }, active,
            AiStageAssignments(stage1 = stages.stage1, stage2 = stages.stage2, stage3 = stages.stage3))
    }

    /**
     * 服务商按栏目归一排序：分析模型（chat）在前，音频合成平台（audio）在后。
     *
     * 模型管理页按 providers 的物理顺序渲染分组标题，而 [upsertProvider] 只做追加，
     * 新增的 chat 服务商会落到 audio 之后，导致同一栏目被拆成两段、标题重复出现。
     * 这里用稳定排序保持同栏目内的相对顺序（用户调整过的次序不被破坏）。
     */
    private fun normalizeProviderOrder(list: List<AiProvider>): List<AiProvider> =
        list.sortedBy { when (it.kind) { "image" -> 2; "audio" -> 1; else -> 0 } }

    // ---------------- provider / model 增删改 ----------------

    suspend fun upsertProvider(p: AiProvider): String? {
        val cfg = load()
        val id = p.id.ifBlank { "p_${System.currentTimeMillis()}" }
        val newP = p.copy(id = id)
        val list = cfg.providers.toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) list[idx] = newP else list.add(newP)
        return if (save(cfg.copy(providers = normalizeProviderOrder(list)))) id else null
    }

    suspend fun deleteProvider(id: String): Boolean {
        val cfg = load()
        val modelIds = cfg.models.filter { it.providerId == id }.map { it.id }.toSet()
        return save(
            cfg.copy(
                providers = cfg.providers.filterNot { it.id == id },
                models = cfg.models.filterNot { it.providerId == id },
                stages = cfg.stages.copy(
                    stage1 = cfg.stages.stage1.filterNot { it in modelIds },
                    stage2 = cfg.stages.stage2.filterNot { it in modelIds },
                    stage3 = cfg.stages.stage3.filterNot { it in modelIds },
                    audioDirector = cfg.stages.audioDirector.filterNot { it in modelIds },
                    synthSfx = cfg.stages.synthSfx.filterNot { it in modelIds },
                    synthBgm = cfg.stages.synthBgm.filterNot { it in modelIds },
                    synthAmb = cfg.stages.synthAmb.filterNot { it in modelIds },
                    synthPortrait = cfg.stages.synthPortrait.filterNot { it in modelIds },
                    synthStoryboard = cfg.stages.synthStoryboard.filterNot { it in modelIds },
                ),
            )
        )
    }

    suspend fun upsertModel(m: AiModelEntry): Boolean {
        val cfg = load()
        val id = m.id.ifBlank { "m_${System.currentTimeMillis()}" }
        val newM = m.copy(id = id)
        val list = cfg.models.toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) list[idx] = newM else list.add(newM)
        return save(cfg.copy(models = list))
    }

    suspend fun deleteModel(id: String): Boolean {
        val cfg = load()
        return save(
            cfg.copy(
                models = cfg.models.filterNot { it.id == id },
                stages = cfg.stages.copy(
                    stage1 = cfg.stages.stage1.filterNot { it == id },
                    stage2 = cfg.stages.stage2.filterNot { it == id },
                    stage3 = cfg.stages.stage3.filterNot { it == id },
                    audioDirector = cfg.stages.audioDirector.filterNot { it == id },
                    synthSfx = cfg.stages.synthSfx.filterNot { it == id },
                    synthBgm = cfg.stages.synthBgm.filterNot { it == id },
                    synthAmb = cfg.stages.synthAmb.filterNot { it == id },
                    synthPortrait = cfg.stages.synthPortrait.filterNot { it == id },
                    synthStoryboard = cfg.stages.synthStoryboard.filterNot { it == id },
                ),
            )
        )
    }

    // ---------------- 阶段分配 ----------------

    suspend fun updateStage(stageKey: String, ids: List<String>): Boolean {
        val cfg = load()
        val s = cfg.stages
        if (ids.distinct().size != ids.size || ids.any { id ->
            val model = cfg.models.find { it.id == id }
            val provider = cfg.providers.find { it.id == model?.providerId }
            model == null || provider == null || provider.kind != AiStageAssignments.kindFor(stageKey) ||
                !AiModelModalityClassifier.matches(model, provider)
        }) return false
        val newStages = when (stageKey) {
            "stage1" -> s.copy(stage1 = ids)
            "stage2" -> s.copy(stage2 = ids)
            "stage3" -> s.copy(stage3 = ids)
            "audioDirector" -> s.copy(audioDirector = ids)
            "synthSfx" -> s.copy(synthSfx = ids)
            "synthBgm" -> s.copy(synthBgm = ids)
            "synthAmb" -> s.copy(synthAmb = ids)
            "synthPortrait" -> s.copy(synthPortrait = ids)
            "synthStoryboard" -> s.copy(synthStoryboard = ids)
            else -> return false
        }
        return save(cfg.copy(stages = newStages))
    }

    // ---------------- 厂商模型拉取 / 测试 / 批量与排序 ----------------

    /** 拉取厂商模型列表（openai: GET /models Bearer；google: GET /models?key=；claude: GET /models x-api-key） */
    suspend fun fetchProviderModels(p: AiProvider): Result<List<FetchedModel>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = p.baseUrl.trim().trimEnd('/')
                require(base.isNotBlank()) { "BaseUrl 为空" }
                val client = http()
                val request = when (p.protocol.lowercase()) {
                    "google" -> Request.Builder()
                        .url("$base/models?key=${p.apiKey}")
                        .get()
                        .build()

                    "claude" -> Request.Builder()
                        .url("$base/models")
                        .header("x-api-key", p.apiKey)
                        .header("anthropic-version", "2023-06-01")
                        .get()
                        .build()

                    else -> Request.Builder()
                        .url("$base/models")
                        .header("Authorization", "Bearer ${p.apiKey}")
                        .get()
                        .build()
                }
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    require(resp.isSuccessful) { AiModelTestCategory.response(resp.code, body, 0).message }
                    val root = JSONObject(body)
                    val arr = when {
                        root.has("data") -> root.optJSONArray("data")
                        root.has("models") -> root.optJSONArray("models")
                        else -> null
                    } ?: JSONArray()
                    buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val id = o.optNonNullString("id").ifBlank {
                                o.optNonNullString("name").removePrefix("models/")
                            }
                            if (id.isNotBlank()) add(FetchedModel(id, AiModelModalityClassifier.serverHint(o)))
                        }
                    }
                }
            }
        }

    /** 单模型连通性测试（最小请求；返回延迟与错误信息） */
    suspend fun testModel(m: AiModelEntry, p: AiProvider): TestResult =
        withContext(Dispatchers.IO) {
            if (p.kind == "image") return@withContext ImageSynthPlatforms.probeProvider(p)
            val start = System.currentTimeMillis()
            try {
                val base = p.baseUrl.trim().trimEnd('/')
                require(base.isNotBlank()) { "BaseUrl 为空" }
                val client = http()
                val jsonType = "application/json; charset=utf-8".toMediaType()
                val request = when (p.protocol.lowercase()) {
                    "google" -> Request.Builder()
                        .url("$base/models/${m.modelId}:generateContent?key=${p.apiKey}")
                        .post(
                            """{"contents":[{"parts":[{"text":"ping"}]}]}"""
                                .toRequestBody(jsonType)
                        )
                        .build()

                    "claude" -> Request.Builder()
                        .url("$base/messages")
                        .header("x-api-key", p.apiKey)
                        .header("anthropic-version", "2023-06-01")
                        .post(
                            """{"model":"${m.modelId}","max_tokens":1,"messages":[{"role":"user","content":"ping"}]}"""
                                .toRequestBody(jsonType)
                        )
                        .build()

                    else -> Request.Builder()
                        .url("$base/chat/completions")
                        .header("Authorization", "Bearer ${p.apiKey}")
                        .post(
                            """{"model":"${m.modelId}","messages":[{"role":"user","content":"ping"}],"max_tokens":1}"""
                                .toRequestBody(jsonType)
                        )
                        .build()
                }
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    val latency = System.currentTimeMillis() - start
                    AiModelTestCategory.response(resp.code, body, latency)
                        .let { result -> result.copy(message = result.message.replace(p.apiKey.takeIf { it.isNotBlank() } ?: "\u0000", "<redacted>")) }
                }
            } catch (e: Exception) {
                TestResult(
                    ok = false,
                    latencyMs = System.currentTimeMillis() - start,
                    message = "[网络/超时] " + (e.localizedMessage ?: e.javaClass.simpleName)
                        .replace(p.apiKey.takeIf { it.isNotBlank() } ?: "\u0000", "<redacted>"),
                    category = AiModelTestCategory.NETWORK,
                )
            }
        }

    /** 手填是显式模态确认；自动拉取不能反向覆盖此选择。 */
    suspend fun confirmImageModel(providerId: String, modelId: String): Boolean {
        val cfg = load()
        if (cfg.providers.none { it.id == providerId && it.kind == "image" } || modelId.isBlank()) return false
        val old = cfg.models.find { it.providerId == providerId && it.modelId == modelId }
            ?: return addModelsFromProvider(providerId, listOf(FetchedModel(modelId, "image"))) == 1
        return save(cfg.copy(models = cfg.models.map { if (it.id == old.id) it.copy(modality = "image") else it }))
    }

    /** 批量写入厂商模型（已存在则跳过），返回新增数量 */
    suspend fun addModelsFromProvider(providerId: String, names: List<FetchedModel>): Int {
        val cfg = load()
        val existing =
            cfg.models.filter { it.providerId == providerId }.map { it.modelId }.toSet()
        val toAdd = names.distinctBy { it.modelId }.filterNot { it.modelId in existing }
        if (toAdd.isEmpty()) return 0
        val now = System.currentTimeMillis()
        val list = cfg.models + toAdd.mapIndexed { i, name ->
            AiModelEntry(
                id = "m_${now}_$i",
                providerId = providerId,
                name = name.modelId,
                modelId = name.modelId,
                modality = name.modalityHint,
                enabled = false,
            )
        }
        save(cfg.copy(models = list))
        return toAdd.size
    }

    /** 厂商置顶/置底 */
    suspend fun moveProvider(id: String, toTop: Boolean): Boolean {
        val cfg = load()
        val list = cfg.providers.toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val item = list.removeAt(idx)
        if (toTop) list.add(0, item) else list.add(item)
        return save(cfg.copy(providers = list))
    }

    /** 模型在其厂商内 置顶/置底 */
    suspend fun moveModel(id: String, toTop: Boolean): Boolean {
        val cfg = load()
        val target = cfg.models.firstOrNull { it.id == id } ?: return false
        val others = cfg.models.toMutableList()
        val idx = others.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val item = others.removeAt(idx)
        if (toTop) {
            val firstIdx = others.indexOfFirst { it.providerId == target.providerId }
            if (firstIdx >= 0) others.add(firstIdx, item) else others.add(item)
        } else {
            val lastIdx = others.indexOfLast { it.providerId == target.providerId }
            if (lastIdx >= 0) others.add(lastIdx + 1, item) else others.add(item)
        }
        return save(cfg.copy(models = others))
    }

    /** 持久化单模型测试结果（标签/延迟数据跨界面留存） */
    suspend fun updateModelTest(
        id: String,
        ok: Boolean,
        latencyMs: Long,
        message: String,
        category: String = if (ok) AiModelTestCategory.PASS else AiModelTestCategory.classify(0, message),
    ): Boolean {
        val cfg = load()
        return save(
            cfg.copy(
                models = cfg.models.map {
                    if (it.id == id) {
                        it.copy(
                            enabled = ok,
                            testOk = ok,
                            testLatencyMs = latencyMs,
                            testCategory = category,
                            testMessage = message.trim().takeIf { it.isNotBlank() && !it.equals("null", true) },
                            testAt = System.currentTimeMillis(),
                        )
                    } else {
                        it
                    }
                }
            )
        )
    }

    internal fun http(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
}

data class TestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val category: String = if (ok) AiModelTestCategory.PASS else AiModelTestCategory.OTHER,
)
