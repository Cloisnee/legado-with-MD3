package io.legado.app.data.repository

import kotlinx.coroutines.ensureActive
import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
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
 *  models   ：[{id,providerId,name,modelId,enabled,requestAttempts,validateRetries,timeoutMs,thinkingMode,detectedThinkingParam}]
 *  stages   ：{stage1:[...], stage2:[...], stage3:[...], audioDirector:[...]}
 *   - requestAttempts：响应尝试次数（超时/HTTP错/非JSON → 算一次），1=只试一次
 *   - validateRetries：内容校验重试次数（JSON合法但字段不符 → 算一次）
 *   - thinkingMode：关闭思考发送方式（auto/none）
 */
data class AiProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val protocol: String = "openai",
    val enabled: Boolean = true,
    /** 模型分区见 VoiceSynthPlatforms.kinds */
    val kind: String = "chat",
    /** 各合成分区的协议模板 ID */
    val platform: String = "",
    /** 该服务商的最大并发请求数（1..8；AiRequestScheduler 按此控制许可池） */
    val maxConcurrency: Int = 1,
    val supportsImg2Img: Boolean = true,
    val voiceProtocol: String = "auto",
    val voiceEpoch: String = "",
    val voiceTemplate: VoiceTemplate? = null,
)

object AiThinkingMode {
    const val AUTO = "auto"
    const val NONE = "none"
    fun normalize(value: String?) = if (value?.trim() == NONE) NONE else AUTO
}

private fun Long.modelTimeout() = if (this == 0L) 0L else coerceIn(5_000L, 3_600_000L)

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
    val detectedThinkingParam: String = "",
) {
    val effectiveTestCategory: String
        get() = testCategory ?: when (testOk) {
            true -> AiModelTestCategory.PASS
            false -> AiModelTestCategory.classify(0, testMessage.orEmpty())
            null -> ""
        }

    val timeoutLabel: String get() = if (timeoutMs == 0L) "不限时" else "${timeoutMs / 1000}s"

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
    val synthVoiceDesign: List<String> = emptyList(),
    val synthVoiceClone: List<String> = emptyList(),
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
        "synthVoiceDesign" -> synthVoiceDesign
        "synthVoiceClone" -> synthVoiceClone
        "synthSfx" -> synthSfx
        "synthBgm" -> synthBgm
        "synthAmb" -> synthAmb
        "synthPortrait" -> synthPortrait
        "synthStoryboard" -> synthStoryboard
        else -> emptyList()
    }

    companion object {
        fun kindFor(key: String) = when (key) {
            "synthVoiceDesign" -> "voice_design"
            "synthVoiceClone" -> "voice_clone"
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
    val voiceTemplates: List<VoiceTemplate> = emptyList(),
    val invalidVoiceStages: Set<String> = emptySet(),
    val configRevision: String = "",
)

class AiModelRepository(private val app: Application) {

    companion object {
        private val fileLock = Any()
        private val _changes = MutableStateFlow(0L)
        internal val changes = _changes.asStateFlow()
        private val _cardRevision = MutableStateFlow(0L)
        internal val cardRevision = _cardRevision.asStateFlow()
    }

    private fun file(): File =
        File(TtsDirProvider.baseDir(app), "_store/ai_models.json")

    suspend fun load(): AiModelsConfig = withContext(Dispatchers.IO) { synchronized(fileLock) { readConfig() } }

    private fun readConfig(): AiModelsConfig =
        runCatching {
            val f = file()
            if (!f.exists()) {
                val seeded = seedAudioProviders(AiModelsConfig())
                writeConfig(seeded)
                return@runCatching seeded
            }
            val obj = JSONObject(f.readText().removePrefix("\uFEFF"))
            if (!obj.optBoolean("audioSeeded", false)) {
                // B33：首次升级 —— 播种内置音频合成平台（阶跃/SenseAudio/ElevenLabs）
                val seeded = seedAudioProviders(parse(obj))
                writeConfig(seeded)
                seeded
            } else {
                parse(obj)
            }
        }.getOrDefault(AiModelsConfig())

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
            val ok = synchronized(fileLock) { writeConfig(cfg, importing = true) }
            if (ok) {
                true to "已导入：服务商 ${cfg.providers.size} · 模型 ${cfg.models.size}"
            } else {
                false to "写入失败"
            }
        }.getOrElse { false to "导入失败：${it.localizedMessage ?: it.javaClass.simpleName}" }
    }

    private fun parse(o: JSONObject): AiModelsConfig {
        val templates = o.optJSONArray("voiceTemplates")?.let { a ->
            List(a.length()) { VoiceTemplate.parse(a.getString(it).encodeToByteArray()) }
        }.orEmpty()
        require(templates.distinctBy { it.id }.size == templates.size)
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
                        voiceProtocol = p.optNonNullString("voiceProtocol").ifBlank { "auto" },
                        voiceEpoch = p.optNonNullString("voiceEpoch"),
                        voiceTemplate = templates.find { it.id == p.optNonNullString("voiceProtocol") },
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
                        timeoutMs = m.optLong("timeoutMs", 120_000L).modelTimeout(),
                        thinkingMode = AiThinkingMode.normalize(m.optNonNullString("thinkingMode")),
                        detectedThinkingParam = m.optNonNullString("detectedThinkingParam")
                            .takeIf { it in AiThinkingProbe.candidates }.orEmpty(),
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
            configRevision = o.optNonNullString("configRevision"),
            voiceTemplates = templates,
            invalidVoiceStages = o.optJSONArray("invalidVoiceStages")?.let { a -> List(a.length()) { a.getString(it) }.toSet() }.orEmpty(),
            models = models,
            stages = AiStageAssignments(
                stage1 = ids("stage1"),
                stage2 = ids("stage2"),
                stage3 = ids("stage3"),
                audioDirector = ids("audioDirector"),
                synthVoiceDesign = ids("synthVoiceDesign"),
                synthVoiceClone = ids("synthVoiceClone"),
                synthSfx = ids("synthSfx"),
                synthBgm = ids("synthBgm"),
                synthAmb = ids("synthAmb"),
                synthPortrait = ids("synthPortrait"),
                synthStoryboard = ids("synthStoryboard"),
            ),
        )
    }

    suspend fun save(cfg: AiModelsConfig): Boolean = withContext(Dispatchers.IO) {
        synchronized(fileLock) { writeConfig(cfg) }
    }

    private fun writeConfig(input: AiModelsConfig, importing: Boolean = false): Boolean =
        runCatching {
            val f = file()
            val previous = if (f.isFile) parse(JSONObject(f.readText().removePrefix("\uFEFF"))) else null
            if (!importing && input.configRevision.isNotEmpty()) require(input.configRevision == previous?.configRevision)
            val cfg = input.reconcileVoices(previous)
            val o = JSONObject()
            o.put("configRevision", java.util.UUID.randomUUID().toString())
            o.put("voiceTemplates", JSONArray(cfg.voiceTemplates.map { it.source }))
            o.put("invalidVoiceStages", JSONArray(cfg.invalidVoiceStages.toList()))
            val pArr = JSONArray()
            cfg.providers.forEach { p ->
                pArr.put(JSONObject().apply {
                    put("id", p.id); put("name", p.name); put("baseUrl", p.baseUrl)
                    put("apiKey", p.apiKey); put("protocol", p.protocol); put("enabled", p.enabled)
                    put("kind", p.kind); put("platform", p.platform)
                    put("voiceProtocol", p.voiceProtocol); put("voiceEpoch", p.voiceEpoch)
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
                    put("timeoutMs", m.timeoutMs.modelTimeout())
                    put("detectedThinkingParam", m.detectedThinkingParam)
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
                put("synthVoiceDesign", JSONArray(cfg.stages.synthVoiceDesign))
                put("synthVoiceClone", JSONArray(cfg.stages.synthVoiceClone))
                put("synthSfx", JSONArray(cfg.stages.synthSfx))
                put("synthBgm", JSONArray(cfg.stages.synthBgm))
                put("synthAmb", JSONArray(cfg.stages.synthAmb))
                put("synthPortrait", JSONArray(cfg.stages.synthPortrait))
                put("synthStoryboard", JSONArray(cfg.stages.synthStoryboard))
            })
            o.put("audioSeeded", true)
            val parent = requireNotNull(f.parentFile)
            parent.mkdirs()
            val tmp = File.createTempFile(".models-", ".tmp", parent)
            try {
                tmp.outputStream().use { it.write(o.toString().encodeToByteArray()); it.fd.sync() }
                check(tmp.renameTo(f))
            } finally { tmp.delete() }
            if (previous?.cardConfiguration() != cfg.cardConfiguration()) {
                _cardRevision.update { it + 1 }
            }
            if (previous != cfg) _changes.update { it + 1 }
            true
        }.getOrDefault(false)

    private fun AiModelsConfig.cardConfiguration(): Triple<List<AiProvider>, List<AiModelEntry>, AiStageAssignments> {
        val ids = (stages.stage1 + stages.stage2 + stages.stage3).toSet()
        val active = models.filter { it.id in ids }.map {
            it.copy(testOk = null, testLatencyMs = null, testMessage = null, testAt = 0, testCategory = null, detectedThinkingParam = "")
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
        list.sortedBy { VoiceSynthPlatforms.kinds.indexOf(it.kind).coerceAtLeast(0) }

    // ---------------- provider / model 增删改 ----------------

    suspend fun upsertProvider(p: AiProvider): String? {
        val cfg = load()
        val id = p.id.ifBlank { "p_${System.currentTimeMillis()}" }
        val newP = p.copy(id = id)
        val list = cfg.providers.toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        val old = list.getOrNull(idx)
        if (idx >= 0) list[idx] = newP else list.add(newP)
        val changed = old?.baseUrl != newP.baseUrl || old.protocol != newP.protocol
        val models = if (!changed) cfg.models else cfg.models.map {
            if (it.providerId == id) it.copy(detectedThinkingParam = "") else it
        }
        return if (save(cfg.copy(providers = normalizeProviderOrder(list), models = models))) id else null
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
                    synthVoiceDesign = cfg.stages.synthVoiceDesign.filterNot { it in modelIds },
                    synthVoiceClone = cfg.stages.synthVoiceClone.filterNot { it in modelIds },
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
        if (idx < 0) list.add(newM) else {
            val old = list[idx]
            list[idx] = if (old.providerId != newM.providerId || old.modelId != newM.modelId)
                newM.copy(detectedThinkingParam = "") else newM
        }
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
                    synthVoiceDesign = cfg.stages.synthVoiceDesign.filterNot { it == id },
                    synthVoiceClone = cfg.stages.synthVoiceClone.filterNot { it == id },
                    synthSfx = cfg.stages.synthSfx.filterNot { it == id },
                    synthBgm = cfg.stages.synthBgm.filterNot { it == id },
                    synthAmb = cfg.stages.synthAmb.filterNot { it == id },
                    synthPortrait = cfg.stages.synthPortrait.filterNot { it == id },
                    synthStoryboard = cfg.stages.synthStoryboard.filterNot { it == id },
                ),
            )
        )
    }

    suspend fun readVoiceTemplate(uri: android.net.Uri, kind: String): VoiceTemplate = withContext(Dispatchers.IO) {
        val bytes = requireNotNull(app.contentResolver.openInputStream(uri)).use { stream ->
            val result = java.io.ByteArrayOutputStream()
            val block = ByteArray(8192)
            while (true) {
                val n = stream.read(block)
                if (n < 0) break
                require(result.size()+n <= VoiceTemplate.MAX_BYTES) { "$：文件超过 256 KiB" }
                result.write(block, 0, n)
            }
            result.toByteArray()
        }
        VoiceTemplate.parse(bytes).also { require(it.supportsKind(kind)) { "$.kind：模板类别不匹配" } }
    }

    suspend fun commitTemplate(snapshot: AiModelsConfig, template: VoiceTemplate, delete: Boolean): Boolean {
        val old = snapshot.voiceTemplates.find { it.id == template.id }
        if (old != null && !template.supportsKind(old.kind) || delete && old != template) return false
        if (!delete && old == template) return true
        return save(snapshot.copy(voiceTemplates = snapshot.voiceTemplates.filterNot { it.id == template.id } +
            if (delete) emptyList() else listOf(template)))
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
            "synthVoiceDesign" -> s.copy(synthVoiceDesign = ids)
            "synthVoiceClone" -> s.copy(synthVoiceClone = ids)
            "synthSfx" -> s.copy(synthSfx = ids)
            "synthBgm" -> s.copy(synthBgm = ids)
            "synthAmb" -> s.copy(synthAmb = ids)
            "synthPortrait" -> s.copy(synthPortrait = ids)
            "synthStoryboard" -> s.copy(synthStoryboard = ids)
            else -> return false
        }
        return save(cfg.copy(stages = newStages, invalidVoiceStages = cfg.invalidVoiceStages - stageKey))
    }

    // ---------------- 厂商模型拉取 / 测试 / 批量与排序 ----------------

    /** 拉取厂商模型列表（openai: GET /models Bearer；google: GET /models?key=；claude: GET /models x-api-key） */
    suspend fun fetchProviderModels(p: AiProvider): Result<List<FetchedModel>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = p.baseUrl.trim().trimEnd('/')
                require(base.isNotBlank()) { "BaseUrl 为空" }
                val target = VoiceSynthPlatforms.resolve(p)
                if (VoiceSynthPlatforms.isVoice(p.kind)) {
                    requireNotNull(target) { "请先选择协议，或手动填写模型 ID" }
                    val endpoint = p.copy(baseUrl = target.base)
                    val ids = when {
                        target.user != null -> io.legado.app.help.readaloud.voice.VoiceTemplateClient(endpoint, "", 0).models()
                        target.isRelay || target.id == "fish_compat" -> io.legado.app.help.readaloud.voice.VoiceHttp.catalog(endpoint)
                        else -> null
                    }
                    if (ids != null) return@runCatching ids.distinct().filter { VoiceSynthPlatforms.resolve(p, it) != null }
                        .map { FetchedModel(it, "audio") }
                }
                val template = VoiceSynthPlatforms.templates(p.kind).find { it.id == target?.id }
                if (template != null && template.models.isNotEmpty()) return@runCatching template.models.map { FetchedModel(it, "audio") }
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
                    val body = resp.body.string()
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

    /** 只更新同一端点的同一模型；不覆盖探测期间用户的编辑，也不改变在途建卡的配置版本。 */
    internal suspend fun probeThinking(
        m: AiModelEntry, p: AiProvider, send: suspend (Request) -> AiThinkingProbe.Reply,
    ): AiThinkingProbe.Detection = withContext(Dispatchers.IO) {
        val detection = AiThinkingProbe.run(m, p, send)
        if (detection.param.isNotEmpty()) synchronized(fileLock) {
            val cfg = readConfig()
            val index = cfg.models.indexOfFirst { it.id == m.id && it.providerId == p.id && it.modelId == m.modelId &&
                it.effectiveThinkingMode == AiThinkingMode.AUTO }
            if (index >= 0 && cfg.providers.any { it.id == p.id && it.baseUrl == p.baseUrl && it.protocol == p.protocol }) {
                val models = cfg.models.toMutableList()
                models[index] = models[index].copy(detectedThinkingParam = detection.param)
                check(writeConfig(cfg.copy(models = models))) { "探测结果保存失败" }
            }
        }
        val secret = p.apiKey.ifBlank { "\u0000" }
        detection.copy(test = detection.test.copy(message = detection.test.message.replace(secret, "<redacted>")))
    }

    suspend fun testModel(m: AiModelEntry, p: AiProvider): TestResult = withContext(Dispatchers.IO) {
        if (VoiceSynthPlatforms.isVoice(p.kind)) return@withContext VoiceSynthPlatforms.probeProvider(p, m.modelId, m.timeoutMs)
        if (p.kind == "image") return@withContext ImageSynthPlatforms.probeProvider(p)
        val start = System.currentTimeMillis()
        try {
            val client = http().streamClient(m.timeoutMs)
            probeThinking(m, p) { request -> client.newCall(request).readCancellable(AiThinkingProbe::read) }.test
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TestResult(false, System.currentTimeMillis() - start,
                "[网络/超时] " + (e.localizedMessage ?: e.javaClass.simpleName)
                    .replace(p.apiKey.ifBlank { "\u0000" }, "<redacted>"), AiModelTestCategory.NETWORK)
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
    internal suspend fun refreshCatalogs(providers: List<AiProvider>, progress: (Int, Int) -> Unit): CatalogResult =
        refreshCatalogsInOrder(providers, progress) { provider ->
            val rows = fetchProviderModels(provider).getOrThrow()
            addModelsFromProvider(provider.id, rows, provider)
        }

    suspend fun addModelsFromProvider(providerId: String, names: List<FetchedModel>, expected: AiProvider? = null): Int =
        withContext(Dispatchers.IO) {
            synchronized(fileLock) { appendModels(providerId, names, expected) }
        }

    private fun appendModels(providerId: String, names: List<FetchedModel>, expected: AiProvider?): Int {
        val cfg = readConfig()
        if (expected != null) check(cfg.providers.singleOrNull { it.id == providerId } == expected) { "厂商已更改" }
        val existing =
            cfg.models.filter { it.providerId == providerId }.map { it.modelId }.toSet()
        val toAdd = names.distinctBy { it.modelId }.filterNot { it.modelId in existing }
        if (toAdd.isEmpty()) return 0
        val batch = java.util.UUID.randomUUID()
        val list = cfg.models + toAdd.mapIndexed { i, name ->
            AiModelEntry(
                id = "m_${batch}_$i",
                providerId = providerId,
                name = name.modelId,
                modelId = name.modelId,
                modality = name.modalityHint,
                enabled = cfg.providers.any { it.id == providerId && VoiceSynthPlatforms.isVoice(it.kind) },
            )
        }
        check(writeConfig(cfg.copy(models = list))) { "写入模型列表失败" }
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
        expected: Pair<AiModelEntry, AiProvider>? = null,
    ): Boolean {
        val cfg = load()
        if (expected != null && (expected.first !in cfg.models || expected.second !in cfg.providers)) return false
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
        .build()
}

data class TestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val category: String = if (ok) AiModelTestCategory.PASS else AiModelTestCategory.OTHER,
)

internal data class CatalogResult(val added: Int, val failures: List<String>)

internal suspend fun refreshCatalogsInOrder(
    providers: List<AiProvider>, progress: (Int, Int) -> Unit, fetch: suspend (AiProvider) -> Int,
): CatalogResult {
    val queue = providers.distinctBy { it.id }
    val failed = mutableListOf<String>()
    var added = 0
    for ((index, provider) in queue.withIndex()) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        progress(index + 1, queue.size)
        try {
            added += fetch(provider)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (error: Exception) {
            val reason = error.message.orEmpty().let { if (provider.apiKey.isEmpty()) it else it.replace(provider.apiKey, "***") }
            failed += "${provider.name}：${reason.ifBlank { error.javaClass.simpleName }.take(160)}"
        }
    }
    return CatalogResult(added, failed)
}
