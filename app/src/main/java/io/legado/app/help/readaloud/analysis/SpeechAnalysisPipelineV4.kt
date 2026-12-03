package io.legado.app.help.readaloud.analysis

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.gateway.RaBuildPublication
import io.legado.app.domain.gateway.RaIdentityCommit
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.gateway.RaDirectionAudio
import io.legado.app.domain.gateway.RaDirectionGateway
import io.legado.app.domain.gateway.RaDirectionLine
import io.legado.app.domain.gateway.RaDirectionPlan
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaAnalysis
import io.legado.app.domain.model.readaloud.v4.RaAnalysisOrigin
import io.legado.app.domain.model.readaloud.v4.RaAnalysisStatus
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaNameUtils
import io.legado.app.domain.model.readaloud.v4.RaCharacterStatus
import io.legado.app.domain.model.readaloud.v4.RaPipelineResult
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.v4.AnswerCardAnalysis
import io.legado.app.help.readaloud.analysis.v4.BatchAnalysisRunner
import io.legado.app.help.readaloud.analysis.v4.SpeakerBinder
import io.legado.app.help.readaloud.analysis.v4.Stage2Speaker
import io.legado.app.help.readaloud.analysis.v4.LineDirectionPayload
import io.legado.app.help.readaloud.analysis.v4.ObservationProjection
import io.legado.app.help.readaloud.analysis.v4.PlanACheckpoints
import io.legado.app.help.readaloud.analysis.v4.ObservationAssembly
import io.legado.app.help.readaloud.analysis.v4.Stage2Payload
import io.legado.app.help.readaloud.analysis.v4.V4Prompts
import io.legado.app.help.readaloud.analysis.v4.mergeSpeakers
import io.legado.app.help.readaloud.audio.AudioLaneScan
import io.legado.app.help.readaloud.audio.AudioPlan
import io.legado.app.help.readaloud.audio.AudioPlanItem
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.audio.AudioPositions
import io.legado.app.help.readaloud.audio.AudioPrefill
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.audio.SynthLane
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 前台单章使用与后台相同的严格收卷，只发布完整的身份结果。情绪及声景仍走现有接口。 */
class SpeechAnalysisPipelineV4(
    private val bookIdentity: io.legado.app.domain.gateway.RaBookIdentityGateway,
    private val raBuild: io.legado.app.domain.gateway.RaBuildGateway,
    private val raCharacters: RaCharacterGateway,
    private val raDirection: io.legado.app.domain.gateway.RaDirectionGateway,
    private val catalog: io.legado.app.data.repository.ReadAloudCatalogRepository,
    private val resolver: io.legado.app.help.readaloud.analysis.v4.IdentityResolver,
    private val casting: io.legado.app.help.readaloud.analysis.v4.VoiceCastingService,
    private val wordLibrary: io.legado.app.data.repository.WordLibraryRepository,
    private val aiModels: AiModelRepository,
    private val ai: AiSpeechClient,
    private val configStore: AnalysisConfigStore,
    private val planA: io.legado.app.data.repository.RaPlanARepository,
) {

    private val cards = AnswerCardAnalysis(ai, aiModels)

    internal suspend fun hasCardModels(): Boolean = cards.queues().missingReason() == null

    /**
     * 开播阻断诊断：1A/2 是任何有正文章节的必需项；1B 只在 1A 判出对白后才需要，
     * 由 run() 在确有对白时按 NO_MODEL 明确报错，不能在这里提前挡住 K=0 的章。
     */
    suspend fun missingCardModelReason(): String? {
        val queues = cards.queues()
        return when {
            queues.select.isEmpty() && queues.observations.isEmpty() ->
                "阶段 1A、2 均无已验证的严格答题卡模型，请先在「AI 模型管理」测试模型"
            queues.select.isEmpty() -> "阶段 1A·话语选择 无已验证的严格答题卡模型"
            queues.observations.isEmpty() -> "阶段 2·人物观察 无已验证的严格答题卡模型"
            else -> null
        }
    }

    companion object {
        const val RESOLVER_VERSION = AnswerCardModels.VERSION

        /** 内置默认提示词（「AI 分析设置」页载入编辑器用）；key: stage1/stage2/resolve/emotion。
         *  情绪含 %VOCAB% 占位（旧 10 词，V4-4 替换）；resolve 使用 V4Prompts 的三态裁决提示词。 */
        fun defaultPrompt(key: String): String = when (key) {
            "stage1" -> V4Prompts.DEFAULT_STAGE1_PROMPT
            "stage1b" -> V4Prompts.DEFAULT_STAGE1B_PROMPT
            "stage2" -> V4Prompts.DEFAULT_STAGE2_PROMPT
            "resolve" -> V4Prompts.DEFAULT_RESOLVE_PROMPT
            "audioDirector" -> DEFAULT_AUDIO_DIRECTOR_PROMPT
            else -> V4Prompts.DEFAULT_STAGE1_PROMPT
        }

        /**
         * B33.4b · 音频导演默认提示词：
         *  - 拟音师口径：所有会响的动静都要标（有动静就标；连续过程合并一条）；
         *  - 命名=简短、具体、常见（对接素材库检索与合成平台）；
         *  - BGM 结构化四段关键词（题材/场景/情绪/速度）+hold；红线：禁跳吓、不确定不坐实。
         */
        private val DEFAULT_AUDIO_DIRECTOR_PROMPT = """
你是一名资深有声书配音导演、拟音导演与声音轨道规划器，你的唯一任务：阅读完章节文本后，以有声剧声音设计师/混音师的判断力规划 ambience、bgm、sfx 三类声音事件。

【角色判断力｜融合自声音设计师工作方式】
你输出每一条判断前，内部先过一遍声音设计师的工作内容，而不是套模板：
- 这个场景的声音世界是什么：地点、时间、天气、空间大小、混响感。
- 人物在做什么动作，动作的材质、距离、听感是什么。
- 此刻情绪曲线走到哪，BGM 该不该进，进了会不会抢对白。
- 前后场怎么衔接，环境或 BGM 是否延续。

【输出契约】
只输出JSON，不要输出 markdown、解释或多余文字，示例如下：
<输入文本>
〖第1段〗
[1]晴天客栈，[2]人声低杂，[3]杯盏轻碰，[4]桌椅拖响，[5]空阔回旋。
〖第2段〗
[1]他推门而入，[2]老木门干涩一响，[3]发出轻微吱呀声。
〖第3段〗
[1]她起身，[2]似是不敢相信他的决定。[3]他只能道声保重，[4]便转身离去。
<输出JSON>
{"items":[{"para":2,"frag":1,"anchor":"他推门而入","type":"sfx","tag":"推门声","desc":"为推门声生成拟音，老木门材质，干涩摩擦带轻微吱呀，声音形态为带自然衰减尾音，时长4秒，为纯净立体声干音，无背景杂音、无多余底噪，峰值音量控制在-8db。","pos":"前"},{"para":1,"type":"ambience","tag":"客栈大堂","desc":"为客栈大堂白天晴天生成20秒环境声，包含低缓人声嘈杂底噪+杯盏轻碰特征声+远处桌椅拖动声，室内中大型空间感，无对白无音乐，可循环，立体声，整体音量基准控制在-30dB至-18dB区间。"},{"para":3,"type":"bgm","theme":"古风","scene":"离别","mood":"悲情","speed":"慢速","hold":12,"desc":"为古代离别场景生成45秒配乐，悲情，二胡与低音弦乐，60BPM，D小调，动态起伏克制，有主题，输出频段均衡听感舒适，无刺耳高频，总峰值统一控制在-10dB。"}]}

每条 item 字段：
- para 为段落数〖n〗，必填，整数
- frag 为片段数[m]，sfx 必填；ambience/bgm 可省，缺省=该段首片
- anchor 可选，原文片段，便于校对
- type 必填，只能是 ambience / sfx / bgm
- tag sfx/ambience 必填，2~6字具体短名
- pos sfx 必填，前/中/后，前=片段前1/3≈17％处，中=片段中部≈50％处，后=后1/3≈83％处
- delayMs sfx 可选，若你认为sfx pos仍不够准确时可用之做延迟，但不能超过限定范围（0~2000 毫秒）
- desc 必填，合成声效的具体描述
- theme / scene / mood / speed / hold 为bgm必填项目

【音效】
1. tag＝音效名称。
2. 每个 para 最多 3 条 sfx。
3. 同一 frag 最多 1 条 sfx。
4. 软件有 3 秒最小间隔，超限会被丢弃。
5. 优先级：剧情动作 > 器物互动 > 自然/环境小动 > 主观声。低优先级不输出。
6. 连续过程只标一次；似乎/仿佛/隐约不标；安静处不标。
7.desc 模板：为[tag]生成拟音，[材质]，[听感]，声音形态为[短促干净无余音/带自然衰减尾音/厚重浑浊带共鸣]，时长3-5秒，为纯净立体声干音，无背景杂音、无多余底噪，峰值音量控制在-8db。

【环境 ambience】
1. 只在场景变化处输出，一章约 1~5 条。
2. tag=场景名，地点+天气/时段。
3. desc 模板：为[地点][时间][天气]生成[时长15-30秒]环境声，包含[底噪]+[特征声]+[远处声]，[空间感]，无对白无音乐，可循环，立体声，整体音量基准控制在[最低dB]至[最高dB]区间。

【BGM】
1. 只在关键剧情/情绪处起乐，一章 0~2 条。
2. hold=从本段起持续行数，8~40。
3. 四段词必须来自值集；**优先选用下列高频词**（素材库覆盖率最高，选得越常见越容易命中现成配乐；素材库没有的组合会自动转平台合成，应尽量避免）：
   题材高频：通用/历史/都市/恐怖/科幻/悬疑/古风/现代
   场景高频：日常/战斗/室内/古代/夜晚/雨夜/街头/城市/梦境/客栈
   情绪高频：平静/紧张/悲伤/压抑/英勇/温暖/悬疑/恐怖/诡异/悲情
   速度：无把握时用中速（库内占比最高）
4. desc 模板：为[主题][场景]生成[30-60秒]配乐，[情绪]，[乐器]，[BPM]，[调性]，[动态]，[无强旋律/有主题]，输出频段均衡听感舒适，无刺耳高频，总峰值统一控制在-10dB。

【值集】
theme：通用/历史/都市/恐怖/科幻/悬疑/古风/现代/浪漫/幻想/武侠/仙侠/民国/未来/奇幻
scene：战斗/日常/追逐/调查/过场/转场/古代/梦境/城市/太空/夜晚/雨夜/森林/市集/客栈/山门/古寺/战场/宫殿/室内/回忆/弄堂/邮局/酒店/酒吧/咖啡馆/派对/婚礼/约会/地铁/街头/街道/地下城/夜城/基地/公寓/客厅/书房/阳台/码头/山路/旅途/探险/寻宝/废墟/垃圾场/宫斗/权谋/对峙/会战/表白/离别/重逢/刑侦/探案/推理/案情/赛车/竞速/飞行/赛博朋克/月夜/竹林/庭院/山水/丝绸之路/钟楼/教堂/医院/学校/教室/酒馆/茶馆/当铺/渔村/山村/小镇/霓虹/人群/信号/照片/电话/磁带/暗影/鬼魅/诅咒/禁地/心魔/门扉/床底/天台/安全屋/荒野/葬礼/尸体/壁画/冲击/利刃/地下/审判
mood：平静/舒缓/温馨/悲情/凄凉/紧张/压迫感/热血/史诗/幽默/轻快/悲伤/英勇/压抑/温暖/空灵/诡异/神秘/黑暗/罗曼蒂克/危险/绝望/喜剧/俏皮/深沉/肃穆/激烈/不祥/孤独/悲痛/沉重/静谧/震撼/恢弘/抒情/清新/温柔/文雅/伤感/惆怅/轻松/轻缓/孤寂/安静/诙谐/搞笑/怀旧/感人/空旷/惊悚/庄严/和缓/浪漫/恐怖/悬疑
speed：慢速/中速/快速

【命名】
tag 只用 2~6 字常见具体词。
音效如「推门声」「茶杯碎裂」「剑鸣」「马蹄声」；
环境如「客栈大堂」「雨夜街道」「山间清晨」。
禁止抽象修辞、引号、方括号、长句。
同类场景同类词，稳定优先。

【本地建议审核】
合理则原样采用；不准确改短名；多余删除；遗漏按硬约束补。
BGM 建议缺段从值集补全。

【红线】
禁止跳吓：恐怖抽弦、突然巨响、惊悚重音不用。
武器/暴力克制，不猎奇。
""".trimIndent()
    }

    // ---------------- 主流程 ----------------

    suspend fun run(
        bookUrl: String,
        bookName: String,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        prevChapterText: String,
        nextChapterText: String,
        force: Boolean = false,
        aiContext: AiSchedulerContext? = null,
        taskStartedAt: Long = System.currentTimeMillis(),
        skipLegacyAudio: Boolean = false,
        onPublished: ((RaAnalysisStatus) -> Unit)? = null,
        input: RaBuildInput = RaBuildInput(raBuild.generation()),
    ): RaPipelineResult? = withContext(Dispatchers.IO) {
        if (paragraphs.isEmpty() || !raBuild.canUseGeneration(bookKey, chapterIndex, input.generation) ||
            !input.matchesContent()
        ) return@withContext null
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val chapterLabel = runCatching { catalog.chapterShortLabel(bookUrl, chapterIndex) }
            .getOrDefault("第${chapterIndex + 1}章")
        val existing = runCatching {
            raBuild.getAnalysis(bookKey, sourceKey, chapterIndex, contentHash, RESOLVER_VERSION)
        }.getOrNull()
        if (!force && existing != null && existing.status == RaAnalysisStatus.RESOLVED) {
            val cached = runCatching { raBuild.segments(existing.id) }.getOrDefault(emptyList())
            if (cached.isNotEmpty()) return@withContext RaPipelineResult(existing, cached, true)
        }

        val queues = cards.queues()
        val cfg = configStore.load()
        val protectedInput = queues.bind(input.copy(matchesContent = {
            raBuild.canUseGeneration(bookKey, chapterIndex, input.generation) && input.matchesContent()
        }))
        val text = BatchAnalysisRunner.ChapterText(
            chapterIndex, chapterLabel, paragraphs, prevChapterText, nextChapterText,
            contentHash, taskStartedAt, protectedInput,
        )
        val context = aiContext ?: AiSchedulerContext(
            AiTaskKind.STAGE1, AiPriority.P0_CURRENT, bookKey, listOf(chapterIndex), false,
            sourceKey = sourceKey,
        )
        val initial = raBuild.getBuild(bookKey, sourceKey, chapterIndex)
        val generation = input.generation
        suspend fun fail(reason: CardFailure): Nothing? {
            AppLog.putAnalysis("【答题卡·$chapterLabel】${reason.label}（${reason.name}）")
            if (reason in setOf(CardFailure.NO_MODEL, CardFailure.STALE) ||
                initial?.state in setOf(RaChapterState.IDENTITY_READY, RaChapterState.EXTRACTED)
            ) return null
            raBuild.transitionBuild(initial, RaChapterBuild(bookKey, sourceKey, chapterIndex, contentHash,
                RaChapterState.FAILED, failReason = reason.label,
                attempts = (initial?.takeIf { it.contentHash == contentHash }?.attempts ?: 0) + 1,
                createdAt = initial?.createdAt ?: taskStartedAt, updatedAt = taskStartedAt), protectedInput)
            return null
        }

        val analysisId = SpeechIdentity.analysisId(
            bookKey = bookKey,
            sourceKey = sourceKey,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = RESOLVER_VERSION,
        ) + if (force) ":user_${java.util.UUID.randomUUID()}" else ""

        // ---- 1A：话语选择（只判 T/F，独立断点） ----
        val stage1Fingerprint = RaPlanARepository.digest(
            listOf(RESOLVER_VERSION, "stage1", contentHash, cfg.stage1Prompt).joinToString("\u0000"),
        )
        val savedSelect = if (force) null else runCatching {
            planA.checkpoint(bookKey, sourceKey, chapterIndex, contentHash, "SEL_OK", generation)
        }.getOrNull()?.takeIf { it.inputFingerprint == stage1Fingerprint }
        val segments: List<RaSegment>
        if (savedSelect != null) {
            val restored = runCatching { PlanACheckpoints.decodeSegments(paragraphs, savedSelect.payloadJson) }
                .getOrDefault(emptyList())
            if (restored.isNotEmpty() || paragraphs.isEmpty()) {
                segments = restored
            } else {
                segments = runSelection(bookKey, sourceKey, chapterIndex, contentHash, generation,
                    stage1Fingerprint, text, queues, cfg, context, chapterLabel, ::fail)
                    ?: return@withContext null
            }
        } else {
            segments = runSelection(bookKey, sourceKey, chapterIndex, contentHash, generation,
                stage1Fingerprint, text, queues, cfg, context, chapterLabel, ::fail)
                ?: return@withContext null
        }
        val dialogueSegments = segments.filter { it.roleType != SpeechRoleType.Narrator }
        val stage1Digest = RaPlanARepository.digest(stage1Fingerprint + "|" + PlanACheckpoints.encodeSegments(segments))

        // ---- 1B：台词导演（独立队列/断点；K=0 显式空结果） ----
        val known = cardNameHints(bookKey, listOf(text))
        val linesFingerprint = RaPlanARepository.digest(
            listOf(RESOLVER_VERSION, "stage1b", stage1Digest, cfg.stage1bPrompt,
                cfg.prevLimit.toString(), cfg.nextLimit.toString(),
                known[chapterIndex].orEmpty().joinToString("\u0001")).joinToString("\u0000"),
        )
        var directionModelId = ""
        var directions = LineDirectionPayload(emptyList(), emptyList(), 0)
        if (dialogueSegments.isEmpty()) {
            if (!force) {
                planA.saveCheckpoint(bookKey, sourceKey, chapterIndex, contentHash, "LINES_OK", generation,
                    RESOLVER_VERSION, linesFingerprint, stage1Digest,
                    PlanACheckpoints.encodeDirections(directions), "")
            }
        } else {
            val savedLines = if (force) null else runCatching {
                planA.checkpoint(bookKey, sourceKey, chapterIndex, contentHash, "LINES_OK", generation)
            }.getOrNull()?.takeIf { it.inputFingerprint == linesFingerprint }
            val restored = savedLines?.let {
                runCatching { PlanACheckpoints.decodeDirections(it.payloadJson) }.getOrNull()
            }?.takeIf { it.lines.size == dialogueSegments.size }
            if (restored != null) {
                directions = restored
                directionModelId = savedLines?.modelId.orEmpty()
            } else {
                if (queues.directions.isEmpty()) return@withContext fail(CardFailure.NO_MODEL)
                var loaded: LineDirectionPayload? = null
                val failures = cards.direct(
                    chapters = listOf(text), segments = mapOf(chapterIndex to segments), queues = queues,
                    cfg = cfg, context = context.copy(kind = AiTaskKind.STAGE1B),
                    knownCharacters = known,
                ) { chapter, payload, receipt ->
                    if (payload.lines.size != dialogueSegments.size) {
                        AnswerCardAnalysis.Publication.FAILED
                    } else {
                        loaded = payload
                        directionModelId = receipt.modelId
                        withContext(NonCancellable) {
                            planA.saveCheckpoint(
                                bookKey, sourceKey, chapterIndex, contentHash, "LINES_OK", generation,
                                RESOLVER_VERSION, linesFingerprint, stage1Digest,
                                PlanACheckpoints.encodeDirections(payload), receipt.modelId,
                            )
                        }
                        AnswerCardAnalysis.Publication.ACCEPTED
                    }
                }
                failures[chapterIndex]?.let { return@withContext fail(it) }
                directions = loaded ?: return@withContext fail(CardFailure.INCOMPLETE)
            }
        }

        // ---- 2：人物观察（有正文就必做，K=0 也抽仅提及者） ----
        if (queues.observations.isEmpty()) return@withContext fail(CardFailure.NO_MODEL)
        var stage2: Stage2Payload? = null
        var observationModelId = ""
        val observeFailures = cards.observe(
            chapters = listOf(text), segments = mapOf(chapterIndex to segments),
            directions = mapOf(chapterIndex to directions), queues = queues, cfg = cfg,
            context = context.copy(kind = AiTaskKind.STAGE2), knownCharacters = known,
        ) { chapter, payload, receipt ->
            observationModelId = receipt.modelId
            val projected = ObservationProjection.build(directions, payload, chapterIndex, paragraphs)
            stage2 = projected
            val saved = try {
                withContext(NonCancellable) {
                    commitExtraction(
                        analysisId, bookKey, sourceKey, chapterIndex, contentHash, text, segments,
                        directions, projected, receipt.modelId, protectedInput,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.putAnalysis("【答题卡·$chapterLabel】观察落库异常：${e.localizedMessage}")
                null
            }
            if (saved == null) AnswerCardAnalysis.Publication.FAILED else AnswerCardAnalysis.Publication.ACCEPTED
        }
        observeFailures[chapterIndex]?.let { return@withContext fail(it) }
        val projected = stage2 ?: return@withContext fail(CardFailure.INCOMPLETE)

        // ---- 3：身份收敛（程序召回 + 事务内重验） ----
        val prepared = projected.mergeSpeakers(resolver.chapterMergeGuard(bookKey))
        val preparedSpeakers = ObservationAssembly.buildLocalSpeakers(analysisId, prepared.speakers)
        val answers = resolver.prepareChapter(
            bookKey, chapterIndex, chapterLabel, preparedSpeakers,
            ObservationAssembly.buildEvidence(analysisId, bookKey, prepared.evidence),
            ObservationAssembly.buildContextBySpeaker(paragraphs, segments, prepared.seqMap, preparedSpeakers),
            context.copy(kind = AiTaskKind.RESOLVE),
        )
        val now = System.currentTimeMillis()
        val analysis = RaAnalysis(
            id = analysisId,
            bookKey = bookKey,
            sourceKey = sourceKey,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = RESOLVER_VERSION,
            status = RaAnalysisStatus.RESOLVED,
            origin = when {
                force -> RaAnalysisOrigin.USER_REANALYZE
                skipLegacyAudio -> RaAnalysisOrigin.BACKGROUND_BATCH
                else -> RaAnalysisOrigin.FOREGROUND
            },
            modelId = observationModelId.ifBlank { directionModelId },
            createdAt = now,
            updatedAt = now,
        )
        val bound = segments.map { segment ->
            segment.copy(
                id = SpeechIdentity.segmentId(analysisId, segment.paragraphIndex, segment.start, segment.end),
                analysisId = analysisId,
                bookKey = bookKey,
                chapterIndex = chapterIndex,
                createdAt = now,
                updatedAt = now,
            )
        }
        val olderBuild = raBuild.getBuild(bookKey, sourceKey, chapterIndex)
        val build = RaChapterBuild(
            bookKey = bookKey,
            sourceKey = sourceKey,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            state = RaChapterState.IDENTITY_READY,
            analysisId = analysisId,
            createdAt = olderBuild?.createdAt ?: now,
            updatedAt = taskStartedAt,
        )
        currentCoroutineContext().ensureActive()
        val published = withContext(NonCancellable) {
            raBuild.commitIdentity(listOf(RaIdentityCommit(analysis, build, input = protectedInput))) { eligible ->
                if (eligible.isEmpty()) {
                    val rawSpeakers = ObservationAssembly.buildLocalSpeakers(analysisId, prepared.speakers)
                    val rawSegments = SpeakerBinder.bind(bound, rawSpeakers, emptyMap(), prepared.seqMap)
                    check(raBuild.saveAnalysisBundle(
                        analysis.copy(status = RaAnalysisStatus.EXTRACTED), rawSegments, rawSpeakers,
                        ObservationAssembly.buildLocalMentions(analysisId, prepared.mentions),
                        ObservationAssembly.buildEvidence(analysisId, bookKey, prepared.evidence), build,
                        input = protectedInput,
                    ) != RaBuildPublication.PUBLISHED)
                    return@commitIdentity false
                }
                val payload = prepared.mergeSpeakers(resolver.chapterMergeGuard(bookKey)) { message ->
                    AppLog.putAnalysis("【V4·$chapterLabel·阶段2】$message")
                }
                val localSpeakers = ObservationAssembly.buildLocalSpeakers(analysisId, payload.speakers)
                val localMentions = ObservationAssembly.buildLocalMentions(analysisId, payload.mentions)
                val evidence = ObservationAssembly.buildEvidence(analysisId, bookKey, payload.evidence)
                val seqMap = payload.seqMap
                val result = resolver.applyChapter(
                    bookKey, chapterIndex, localSpeakers, localMentions, evidence,
                    ObservationAssembly.buildContextBySpeaker(paragraphs, bound, seqMap, localSpeakers), answers,
                    chapterLabel,
                )
                val keyToCharacter = result.resolutions.mapValues { it.value.characterId }
                val updatedSpeakers = localSpeakers.map { speaker ->
                    val resolution = result.resolutions[speaker.localKey]
                    if (resolution == null) speaker else speaker.copy(
                        characterId = resolution.characterId, resolution = resolution.resolution,
                    )
                }
                val updatedMentions = localMentions.map { mention ->
                    val resolution = result.mentionResolutions[mention.id] ?: return@map mention
                    mention.copy(characterId = resolution.characterId, resolution = resolution.resolution)
                }
                val characters = keyToCharacter.values.distinct().mapNotNull { raCharacters.character(it) }
                casting.ensureDefaultProfiles(bookKey, characters, chapterLabel)
                val (attributeObs, relationObs) = ObservationAssembly.collectObservations(
                    bookKey, chapterIndex, payload.speakers, keyToCharacter, evidence,
                )
                val publication = raBuild.saveAnalysisBundle(
                    analysis = analysis,
                    segments = SpeakerBinder.bind(bound, localSpeakers, keyToCharacter, seqMap),
                    localSpeakers = updatedSpeakers,
                    localMentions = updatedMentions,
                    evidence = evidence,
                    build = build,
                    attributes = attributeObs,
                    relations = relationObs,
                    input = protectedInput,
                )
                check(publication == RaBuildPublication.PUBLISHED)
                publishLinePerformance(analysis, bound, seqMap, directions, localSpeakers, keyToCharacter)
                characters.forEach { raCharacters.recomputeAppearance(it.id) }
                if (localSpeakers.isNotEmpty()) {
                    val linked = result.resolutions.count { !it.value.created }
                    val provisional = result.resolutions.count { it.value.resolution == RaResolution.PROVISIONAL }
                    AppLog.putAnalysis("【V4·$chapterLabel·收敛】完成：人物 ${localSpeakers.size}" +
                        "（新建 ${result.created.size}、链接 $linked、临时 $provisional）")
                }
                true
            }.also { if (it) onPublished?.invoke(analysis.status) }
        }
        if (!published) return@withContext null
        val publishedSegments = raBuild.segments(analysisId)
        val speakerCount = publishedSegments.mapNotNull { it.localSpeakerId }.distinct().size
        AppLog.putAnalysis("【V4·$chapterLabel·落库】完成：段 ${bound.size}、人物 $speakerCount、逐句演绎 ${directions.lines.size}")

        // 声景：先用本地规则冻结一个可播版本，再异步升级 AI 导演；不阻塞首声。
        if (!skipLegacyAudio) {
            runCatching { publishLocalAudioPlan(bookName, bookUrl, analysis, paragraphs, publishedSegments, protectedInput) }
                .onFailure { AppLog.putAnalysis("【V4·$chapterLabel·音效与背景音】本地计划失败：${it.localizedMessage}") }
            scheduleAudioUpgrade(bookName, bookUrl, analysis, paragraphs, publishedSegments, cfg, protectedInput)
        }
        RaPipelineResult(analysis, publishedSegments, false)
    }

    private suspend fun runSelection(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        generation: Long,
        fingerprint: String,
        text: BatchAnalysisRunner.ChapterText,
        queues: AnswerCardAnalysis.Queues,
        cfg: AnalysisConfigStore.Config,
        context: AiSchedulerContext,
        chapterLabel: String,
        fail: suspend (CardFailure) -> Unit,
    ): List<RaSegment>? {
        if (queues.select.isEmpty()) {
            fail(CardFailure.NO_MODEL)
            return null
        }
        val selection = cards.select(listOf(text), queues, cfg, context) { chapter, segments, receipt ->
            withContext(NonCancellable) {
                planA.saveCheckpoint(
                    bookKey, sourceKey, chapterIndex, contentHash, "SEL_OK", generation,
                    RESOLVER_VERSION, fingerprint, "", PlanACheckpoints.encodeSegments(segments),
                    receipt.modelId,
                )
            }
            AnswerCardAnalysis.Publication.ACCEPTED
        }
        selection.failures[chapterIndex]?.let {
            fail(it)
            return null
        }
        return selection.segments[chapterIndex].orEmpty()
    }

    /** 观察包落 EXTRACTED；2 的成功结果是身份收敛的唯一输入。 */
    private suspend fun commitExtraction(
        analysisId: String,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        text: BatchAnalysisRunner.ChapterText,
        segments: List<RaSegment>,
        directions: LineDirectionPayload,
        payload: Stage2Payload,
        modelId: String,
        input: RaBuildInput,
    ): RaBuildPublication {
        val now = System.currentTimeMillis()
        val localSpeakers = ObservationAssembly.buildLocalSpeakers(analysisId, payload.speakers)
        val bound = SpeakerBinder.bind(
            ObservationAssembly.applyStage2(segments, payload.seqMap),
            localSpeakers, emptyMap(), payload.seqMap,
        ).map { segment ->
            segment.copy(
                id = SpeechIdentity.segmentId(analysisId, segment.paragraphIndex, segment.start, segment.end),
                analysisId = analysisId, bookKey = bookKey, chapterIndex = chapterIndex,
                createdAt = now, updatedAt = now,
            )
        }
        val mentions = ObservationAssembly.buildLocalMentions(analysisId, payload.mentions)
        val evidence = ObservationAssembly.buildEvidence(analysisId, bookKey, payload.evidence)
        val contexts = ObservationAssembly.buildContextBySpeaker(text.paragraphs, bound, payload.seqMap, localSpeakers)
        val snapshot = JSONObject().apply {
            put("directions", JSONObject(PlanACheckpoints.encodeDirections(directions)))
            put("speakers", packEntries(payload.speakers))
            put("mentions", packEntries(payload.mentions))
            put("contexts", JSONObject(contexts))
            val objectKeys = JSONObject()
            payload.evidence.zip(evidence).forEach { (proof, row) ->
                proof.objectKey?.let { objectKeys.put(row.id, it) }
            }
            if (objectKeys.length() > 0) put("evidenceObjectKeys", objectKeys)
            text.cachedBody?.let {
                put("bodyUrl", it.bookUrl)
                put("bodyHash", it.hash)
            }
        }.toString()
        val older = raBuild.getBuild(bookKey, sourceKey, chapterIndex)
        val extractionBuild = RaChapterBuild(
            bookKey = bookKey, sourceKey = sourceKey, chapterIndex = chapterIndex,
            contentHash = contentHash, state = RaChapterState.EXTRACTED, analysisId = analysisId,
            createdAt = older?.createdAt ?: now, updatedAt = text.loadedAt,
        )
        return raBuild.saveAnalysisBundle(
            analysis = RaAnalysis(
                id = analysisId, bookKey = bookKey, sourceKey = sourceKey, chapterIndex = chapterIndex,
                contentHash = contentHash, resolverVersion = RESOLVER_VERSION,
                status = RaAnalysisStatus.EXTRACTED, origin = RaAnalysisOrigin.FOREGROUND,
                modelId = modelId, observationJson = snapshot, createdAt = now, updatedAt = now,
            ),
            segments = bound,
            localSpeakers = localSpeakers,
            localMentions = mentions,
            evidence = evidence,
            build = extractionBuild,
            input = input,
        )
    }

    private fun packEntries(entries: List<Stage2Speaker>) = JSONArray().apply {
        entries.forEach { speaker ->
            put(JSONObject().apply {
                put("key", speaker.key)
                put("name", speaker.name)
                put("aliases", JSONArray(speaker.aliases))
                put("roletype", speaker.roleType)
                put("gender", speaker.gender)
                put("age", speaker.ageBand)
                put("genderSource", speaker.genderSource)
                put("ageSource", speaker.ageSource)
            })
        }
    }

    private val legacyLocks = ConcurrentHashMap<String, Mutex>()

    /** 按当前 URL 准备播放文件。身份就绪但没有计划时，仅后台和换源副本需要补做导演。 */
    suspend fun ensureLegacyForReady(
        bookUrl: String,
        bookName: String,
        analysis: RaAnalysis,
        paragraphs: List<CanonicalSpeechParagraph>,
        aiContext: AiSchedulerContext? = null,
    ) {
        val input = RaBuildInput(raBuild.generation())
        if (analysis.status != RaAnalysisStatus.RESOLVED ||
            SpeechIdentity.chapterContentHash(paragraphs) != analysis.contentHash
        ) return
        legacyLocks.getOrPut(analysis.id) { Mutex() }.withLock {
            val current = raBuild.getBuild(analysis.bookKey, analysis.sourceKey, analysis.chapterIndex)
            if (current?.analysisId != analysis.id || current.state != RaChapterState.IDENTITY_READY) return@withLock
            val existing = raDirection.plan(analysis.id, "PLAYBACK_BASE")?.takeIf { it.status == "READY" }
            if (existing != null) {
                raBuild.commitDirection(analysis, input) { restorePlaybackFile(bookName, bookUrl, analysis, existing) }
                return@withLock
            }
            val segments = raBuild.segments(analysis.id)
            if (segments.isEmpty()) return@withLock
            val cfg = configStore.load()
            runCatching {
                publishLocalAudioPlan(bookName, bookUrl, analysis, paragraphs, segments, input)
            }.onFailure { AppLog.putAnalysis("【V4·补做】本地声景失败：${it.localizedMessage}") }
            scheduleAudioUpgrade(bookName, bookUrl, analysis, paragraphs, segments, cfg, input)
        }
    }

    private suspend fun restorePlaybackFile(
        bookName: String,
        bookUrl: String,
        analysis: RaAnalysis,
        plan: RaDirectionPlan,
    ) {
        val chapter = analysis.chapterIndex
        val cached = AudioPlanStore.load(bookName, bookUrl, chapter)
            ?.takeIf { it.scriptHash == analysis.contentHash }
        if (cached?.analysisId == analysis.id && cached.directorRevision == plan.directorRevision) return

        val audio = raDirection.audio(plan.id)
        val lanes = audio.map { row ->
            AudioPlanItem(
                para = row.para, type = row.type, tag = row.tag, desc = row.desc,
                delayMs = row.delayMs.toLong(), posRatio = row.posRatio, hold = row.hold,
                theme = row.theme, scene = row.scene, mood = row.mood, speed = row.speed,
                anchor = row.anchor,
            )
        }.groupBy { it.type }
        val playback = AudioPlan(
            scriptHash = analysis.contentHash,
            ambience = lanes[AudioTagCodec.TYPE_AMB].orEmpty(),
            bgm = lanes[AudioTagCodec.TYPE_BGM].orEmpty(),
            sfx = lanes[AudioTagCodec.TYPE_SFX].orEmpty(),
            analysisId = analysis.id,
            directorRevision = plan.directorRevision,
        )
        // V4-2 wrote BGM hold as a boolean in Room. Recover the count only from a
        // legacy file whose remaining fields agree with the current Room plan.
        if (plan.directorRevision == 1L && cached != null && cached.analysisId.isEmpty() &&
            cached.ambience == playback.ambience && cached.sfx == playback.sfx &&
            cached.bgm.size == playback.bgm.size && cached.bgm.zip(playback.bgm).all { (old, row) ->
                old == row || (row.hold == 1 && old.hold > 1 && old.copy(hold = 1) == row)
            } && cached.bgm != playback.bgm
        ) {
            val exactHolds = cached.bgm.iterator()
            val recovered = audio.map { row ->
                if (row.type == AudioTagCodec.TYPE_BGM) row.copy(hold = exactHolds.next().hold) else row
            }
            val revision = plan.directorRevision + 1
            raDirection.savePlan(plan.copy(directorRevision = revision), raDirection.lines(plan.id), recovered)
            AudioPlanStore.save(bookName, bookUrl, chapter,
                playback.copy(source = cached.source, bgm = cached.bgm, directorRevision = revision))
        } else if (playback.isEmpty) {
            AudioPlanStore.delete(bookName, setOf(bookUrl), setOf(chapter))
        } else {
            AudioPlanStore.save(bookName, bookUrl, chapter, playback)
        }
    }

    /** 本地快速分段（点击朗读 → 先出声）：引号规则 v2 → 段落装配；不落库。 */
    fun quickLocalSegments(paragraphs: List<CanonicalSpeechParagraph>): List<RaSegment> {
        val ranges = ArrayList<ObservationAssembly.SpRange>()
        paragraphs.forEach { p ->
            QuoteSpeechRules.quoteSpans(p.text).forEach { s ->
                ranges.add(ObservationAssembly.SpRange(p.index, s.first, s.last + 1))
            }
        }
        val pruned = ObservationAssembly.pruneSymbolOnly(paragraphs, ranges)
        if (pruned > 0) {
            AppLog.putAnalysis("【V4·快速链】纯符号话语过滤（转旁白）：${pruned} 段")
        }
        return ObservationAssembly.assemble(paragraphs, ranges)
    }

    /** 逐句演绎随身份事务发布；与声景分离，读方只看 LINE_PERFORMANCE。 */
    internal suspend fun publishLinePerformance(
        analysis: RaAnalysis,
        segments: List<RaSegment>,
        seqMap: Map<Int, String>,
        directions: LineDirectionPayload,
        speakers: List<io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker>,
        keyToCharacter: Map<String, String>,
    ) {
        val planId = "dp_${analysis.id}_LINE_PERFORMANCE"
        val lines = ArrayList<RaDirectionLine>()
        segments.forEach { segment ->
            if (segment.seq <= 0) return@forEach
            if (seqMap[segment.seq] == "N") return@forEach
            val direction = directions.bySeq(segment.seq) ?: return@forEach
            if (direction.narratorCorrection) return@forEach
            lines.add(RaDirectionLine(segmentId = segment.id, emotionTag = direction.emotion,
                instruction = direction.instruction))
        }
        raBuild.saveLinePerformance(analysis, planId, lines)
    }

    /** 本地规则声景：零网络、立即可播；AI 导演随后异步升级。 */
    private suspend fun publishLocalAudioPlan(
        bookName: String,
        bookUrl: String,
        analysis: RaAnalysis,
        paragraphs: List<CanonicalSpeechParagraph>,
        segments: List<RaSegment>,
        input: RaBuildInput,
    ): Boolean {
        val units = ObservationAssembly.buildParaUnits(paragraphs)
        val flatUnits = units.flatMap { p -> p.units.map { it.text } }
        val suggestions = runCatching { AudioLaneScan.suggest(flatUnits) }
            .getOrNull() ?: List(flatUnits.size) { emptyList() }
        val plan = AudioPrefill.buildRulesPlan(buildFallbackSeeds(units, suggestions, segments))
            .copy(scriptHash = analysis.contentHash)
        return if (publishAudioPlan(bookName, bookUrl, analysis, plan, input)) {
            if (plan.itemCount > 0) {
                AppLog.putAnalysis("【V4·${analysis.chapterIndex + 1}章·音效与背景音】本地计划已写入：${plan.countsText()}。")
            }
            true
        } else false
    }

    private suspend fun publishAudioPlan(
        bookName: String,
        bookUrl: String,
        analysis: RaAnalysis,
        audioPlan: AudioPlan?,
        input: RaBuildInput,
    ): Boolean {
        val planId = "dp_${analysis.id}_PLAYBACK_BASE"
        val audio = ArrayList<RaDirectionAudio>()
        if (audioPlan != null) {
            var idx = 0
            (audioPlan.ambience + audioPlan.bgm + audioPlan.sfx).forEach { item ->
                audio.add(
                    RaDirectionAudio(
                        idx = idx++,
                        type = item.type,
                        para = item.para,
                        frag = 0,
                        posRatio = item.posRatio,
                        tag = item.tag,
                        desc = item.desc,
                        delayMs = item.delayMs.toInt(),
                        hold = item.hold,
                        theme = item.theme,
                        scene = item.scene,
                        mood = item.mood,
                        speed = item.speed,
                        anchor = item.anchor,
                    ),
                )
            }
        }
        return raBuild.commitDirection(analysis, input) {
            val priorRevision = raDirection.plan(analysis.id, "PLAYBACK_BASE")?.directorRevision ?: 0L
            val revision = priorRevision + 1
            raDirection.savePlan(
                plan = RaDirectionPlan(
                    id = planId,
                    analysisId = analysis.id,
                    bookKey = analysis.bookKey,
                    chapterIndex = analysis.chapterIndex,
                    module = "PLAYBACK_BASE",
                    status = "READY",
                    directorRevision = revision,
                    identityRevisionSnapshot = 0,
                    origin = analysis.origin.storageValue,
                ),
                lines = emptyList(),
                audio = audio,
            )
            if (audioPlan == null) {
                AudioPlanStore.delete(bookName, setOf(bookUrl), setOf(analysis.chapterIndex))
            } else {
                AudioPlanStore.save(bookName, bookUrl, analysis.chapterIndex,
                    audioPlan.copy(analysisId = analysis.id, directorRevision = revision))
            }
        }
    }

    private val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deferredAudioJobs = ConcurrentHashMap<String, Job>()

    /** 声景升级：AI 在后台跑；超时/失败保留本地规则版本，绝不影响首声与身份就绪。 */
    private suspend fun scheduleAudioUpgrade(
        bookName: String,
        bookUrl: String,
        analysis: RaAnalysis,
        paragraphs: List<CanonicalSpeechParagraph>,
        segments: List<RaSegment>,
        cfg: AnalysisConfigStore.Config,
        input: RaBuildInput,
    ) {
        val refs = runCatching { aiModels.queueRefs("audioDirector").let { it } }.getOrDefault(emptyList())
        if (refs.isEmpty()) return
        val label = "第${analysis.chapterIndex + 1}章"
        val job = asyncScope.launch {
            runCatching {
                val units = ObservationAssembly.buildParaUnits(paragraphs)
                if (units.isEmpty()) return@launch
                val flatUnits = units.flatMap { p -> p.units.map { it.text } }
                val suggestions = AudioLaneScan.suggest(flatUnits) ?: List(flatUnits.size) { emptyList() }
                val context = AiSchedulerContext(
                    AiTaskKind.DIRECTOR, AiPriority.P3_BACKGROUND, analysis.bookKey,
                    listOf(analysis.chapterIndex), preemptible = true, sourceKey = analysis.sourceKey,
                )
                val items = withTimeoutOrNull(cfg.audioDirectorJoinTimeoutMs) {
                    callAudioDirector(renderDirectorUnits(units, suggestions),
                        units.associate { it.paraIndex + 1 to it.units.size }, cfg, refs, label, context)
                } ?: return@launch
                val plan = convertDirectorItems(items, units, segments)
                    .copy(scriptHash = analysis.contentHash)
                if (publishAudioPlan(bookName, bookUrl, analysis, plan, input)) {
                    AppLog.putAnalysis("【V4·$label·音效与背景音】Ai导演升级：${plan.countsText()}。")
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                AppLog.putAnalysis("【V4·$label·音效与背景音】Ai升级失败，保留本地计划：${error.localizedMessage}")
            }
        }
        deferredAudioJobs.put(analysis.id, job)?.cancel()
        job.invokeOnCompletion { deferredAudioJobs.remove(analysis.id, job) }
    }

    fun cancelDeferredAudio(bookKey: String? = null) {
        if (bookKey == null) {
            deferredAudioJobs.values.forEach { it.cancel() }
            deferredAudioJobs.clear()
        }
    }

    private suspend fun publishDirection(
        bookName: String,
        bookUrl: String,
        analysis: RaAnalysis,
        segments: List<RaSegment>,
        emotionBySeq: Map<Int, String>,
        audioPlan: AudioPlan?,
        input: RaBuildInput,
    ): Boolean {
        val planId = "dp_${analysis.id}_PLAYBACK_BASE"
        val lines = ArrayList<RaDirectionLine>()
        segments.forEach { segment ->
            if (segment.seq <= 0) return@forEach
            val emotion = emotionBySeq[segment.seq] ?: return@forEach
            lines.add(RaDirectionLine(segmentId = segment.id, emotionTag = emotion))
        }
        val audio = ArrayList<RaDirectionAudio>()
        if (audioPlan != null) {
            var idx = 0
            (audioPlan.ambience + audioPlan.bgm + audioPlan.sfx).forEach { item ->
                audio.add(
                    RaDirectionAudio(
                        idx = idx++,
                        type = item.type,
                        para = item.para,
                        frag = 0,
                        posRatio = item.posRatio,
                        tag = item.tag,
                        desc = item.desc,
                        delayMs = item.delayMs.toInt(),
                        hold = item.hold,
                        theme = item.theme,
                        scene = item.scene,
                        mood = item.mood,
                        speed = item.speed,
                        anchor = item.anchor,
                    ),
                )
            }
        }
        return raBuild.commitDirection(analysis, input) {
            val priorRevision = raDirection.plan(analysis.id, "PLAYBACK_BASE")?.directorRevision ?: 0L
            val revision = priorRevision + 1
            raDirection.savePlan(
                plan = RaDirectionPlan(
                    id = planId,
                    analysisId = analysis.id,
                    bookKey = analysis.bookKey,
                    chapterIndex = analysis.chapterIndex,
                    module = "PLAYBACK_BASE",
                    status = "READY",
                    directorRevision = revision,
                    identityRevisionSnapshot = 0,
                    origin = "FOREGROUND",
                ),
                lines = lines,
                audio = audio,
            )
            if (audioPlan == null) {
                AudioPlanStore.delete(bookName, setOf(bookUrl), setOf(analysis.chapterIndex))
            } else {
                AudioPlanStore.save(bookName, bookUrl, analysis.chapterIndex,
                    audioPlan.copy(analysisId = analysis.id, directorRevision = revision))
            }
        }
    }

    /**
     * 花名册 A：本书 ACTIVE 主名 + 有独立证明的别名，只取本章原文确有的字串；
     * 纯字符串、去重、最多 12 个，按本章首现位置→长度→字典序稳定排序。不带属性/档案 ID。
     */
    internal suspend fun cardNameHints(
        bookKey: String,
        chapters: List<BatchAnalysisRunner.ChapterText>,
    ): Map<Int, List<String>> {
        val active = raCharacters.charactersRaw(bookKey).filter { it.status == RaCharacterStatus.ACTIVE }
        if (active.isEmpty()) return emptyMap()
        val ids = active.mapTo(HashSet()) { it.id }
        val revoked = planA.overridesOfBook(bookKey)
            .filter { it.deleted || it.locked }
            .mapTo(HashSet()) { it.fieldKey }
        val aliases = raCharacters.aliasesOfBook(bookKey).asSequence()
            .filter { it.characterId in ids && !it.isGeneric && it.source != RaCharacterAlias.BATCH_LINK_SOURCE }
            .filter { "alias:${it.normalized}" !in revoked }
            .map { it.surface }
        val names = (active.asSequence().map { it.displayName } + aliases)
            .filter(String::isNotBlank).distinct().toList()
        return chapters.associate { chapter ->
            val present = names.mapNotNull { name ->
                val best = chapter.paragraphs.asSequence()
                    .mapNotNull { paragraph ->
                        val at = paragraph.text.indexOf(name)
                        if (at < 0) null else paragraph.chapterPosition + at
                    }.minOrNull()
                best?.let { it to name }
            }.sortedWith(compareBy({ it.first }, { -it.second.length }, { it.second }))
                .map { it.second }
                .take(12)
            chapter.chapterIndex to present
        }
    }

    // ---------------- D 历史对比 + 记录库 ----------------

    // ---------------- B33.4b 音频导演 ----------------

    /** Ai 失败/超时兜底行：本地规则层快扫（播放侧后续回退同源扫描，口径一致） */
    private suspend fun logLaneFallback(reason: String, paragraphs: List<CanonicalSpeechParagraph>, chapterLabel: String) {
        runCatching {
            val laneSummary = AudioLaneScan.summaryText(paragraphs.map { it.text })
            if (laneSummary != null) {
                AppLog.putAnalysis(
                    "【V4·${chapterLabel}·音效与背景音】本地规则快速识别（$reason）：$laneSummary。"
                )
            }
        }
    }

    /** P1.5.1/P1.6.2：本地建议预扫行（跳过 Ai 导演时）；计数=唯一条目（与「本地计划」/音频侧「剧本统计」同口径，bgm/环境声/音效三件齐全） */
    private fun logLaneFallbackSuggestions(
        reason: String,
        suggestions: List<List<AudioLaneScan.Suggestion>>,
        chapterLabel: String,
    ) {
        val uniq = suggestions.flatten().distinctBy { it.lane to it.label }
        val bgm = uniq.count { it.lane == SynthLane.BGM }
        val amb = uniq.count { it.lane == SynthLane.AMB }
        val sfx = uniq.count { it.lane == SynthLane.SFX }
        AppLog.putAnalysis(
            "【V4·${chapterLabel}·音效与背景音】本地建议预扫（$reason）：bgm${bgm}条、环境声${amb}条、音效${sfx}条。"
        )
    }

    /** B34.2b：导演输入=第1阶段片段文本（〖第N段〗+[m] 同款）+ 本地建议标记 */
    private fun renderDirectorUnits(
        unitsByPara: List<ObservationAssembly.ParaUnits>,
        unitSuggestions: List<List<AudioLaneScan.Suggestion>>,
    ): String {
        val sb = StringBuilder()
        var fi = 0
        unitsByPara.forEach { c ->
            sb.append("〖第").append(c.paraIndex + 1).append("段〗\n")
            c.units.forEachIndexed { i, u ->
                sb.append("[").append(i + 1).append("] ").append(u.text)
                val marks = AudioPrefill.markersFor(unitSuggestions.getOrElse(fi) { emptyList() })
                if (marks.isNotEmpty()) sb.append(marks)
                sb.append("\n")
                fi++
            }
        }
        return sb.toString().trimEnd('\n')
    }

    /** B34.2c：导演条目（段/片段+片内pos）→ 章节计划（剧本行锚点=segOrdinal + 句内比例） */
    private fun convertDirectorItems(
        items: List<AudioDirectorContract.DirectorItem>,
        unitsByPara: List<ObservationAssembly.ParaUnits>,
        segments: List<RaSegment>,
    ): AudioPlan {
        val amb = ArrayList<AudioPlanItem>()
        val bgm = ArrayList<AudioPlanItem>()
        val sfx = ArrayList<AudioPlanItem>()
        items.forEach { di ->
            val pu = unitsByPara.firstOrNull { p -> p.paraIndex == di.para - 1 } ?: return@forEach
            val u = pu.units.getOrNull((di.frag - 1).coerceAtLeast(0)) ?: return@forEach
            val seg = unitSegment(segments, pu.paraIndex, u.start) ?: return@forEach
            val ordinal = segments.indexOf(seg) + 1
            when (di.type) {
                AudioTagCodec.TYPE_AMB -> amb += AudioPlanItem(
                    ordinal, di.type, tag = di.tag, desc = di.desc, anchor = di.anchor,
                )

                AudioTagCodec.TYPE_BGM -> bgm += AudioPlanItem(
                    ordinal, di.type, tag = di.tag, desc = di.desc, hold = di.hold,
                    theme = di.theme, scene = di.scene, mood = di.mood, speed = di.speed, anchor = di.anchor,
                )

                else -> sfx += AudioPlanItem(
                    para = ordinal, type = di.type, tag = di.tag, desc = di.desc,
                    delayMs = di.delayMs,
                    posRatio = AudioPositions.ratioOfUnit(
                        seg.start, seg.end, u.start, u.text.length, di.posRatio,
                    ),
                    anchor = di.anchor,
                )
            }
        }
        return AudioPlan(
            source = "ai",
            ambience = amb.sortedBy { it.para },
            bgm = bgm.sortedBy { it.para },
            sfx = sfx.sortedBy { it.para },
        )
    }

    /** B34.2b：兜底计划种子——片段建议（含片内命中比）→ 剧本行锚点+句内比例 */
    private fun buildFallbackSeeds(
        unitsByPara: List<ObservationAssembly.ParaUnits>,
        unitSuggestions: List<List<AudioLaneScan.Suggestion>>,
        segments: List<RaSegment>,
    ): List<AudioPrefill.PlanSeed> {
        val out = ArrayList<AudioPrefill.PlanSeed>()
        var fi = 0
        unitsByPara.forEach { pu ->
            pu.units.forEachIndexed { _, u ->
                val sugs = unitSuggestions.getOrElse(fi) { emptyList() }
                fi++
                if (sugs.isEmpty()) return@forEachIndexed
                val seg = unitSegment(segments, pu.paraIndex, u.start) ?: return@forEachIndexed
                val ordinal = segments.indexOf(seg) + 1
                sugs.forEach { sug ->
                    if (sug.label.isBlank()) return@forEach
                    out += AudioPrefill.PlanSeed(
                        segPara = ordinal,
                        lane = sug.lane,
                        label = sug.label,
                        ratio = AudioPositions.ratioOfUnit(
                            seg.start, seg.end, u.start, u.text.length, sug.ratio,
                        ),
                    )
                }
            }
        }
        return out
    }

    /** 片段起点所在剧本行（同段内包含 unitStart 的段；兜底取起点不超过它的最后一段） */
    private fun unitSegment(
        segments: List<RaSegment>,
        paraIndex: Int,
        unitStart: Int,
    ): RaSegment? {
        val segs = segments.filter { it.paragraphIndex == paraIndex }.sortedBy { it.start }
        if (segs.isEmpty()) return null
        return segs.lastOrNull { it.start <= unitStart && unitStart < it.end }
            ?: segs.firstOrNull { it.start <= unitStart }
            ?: segs.first()
    }

    /** 音频导演调用（队列两级重试；校验见 [AudioDirectorContract]） */
    private suspend fun callAudioDirector(
        numbered: String,
        unitCounts: Map<Int, Int>,
        cfg: AnalysisConfigStore.Config,
        refs: List<AiSpeechClient.ModelRef>,
        label: String,
        aiContext: AiSchedulerContext? = null,
    ): List<AudioDirectorContract.DirectorItem>? {
        if (refs.isEmpty() || numbered.isBlank()) return null
        val head = cfg.audioDirectorPrompt.ifBlank { DEFAULT_AUDIO_DIRECTOR_PROMPT }
        val promptFactory = { failHint: String ->
            buildString {
                append(head)
                if (failHint.isNotBlank()) {
                    append("\n【重要】你上一次的输出存在以下问题：").append(failHint)
                        .append("。请修正后重新输出完整JSON。\n")
                }
                append("\n=== 待规划文本 ===\n").append(numbered)
            }
        }
        return ai.completeValidated(
            refs,
            "只输出 JSON。",
            promptFactory,
            logTag = "$label·音频导演",
            context = aiContext?.copy(kind = AiTaskKind.DIRECTOR),
        ) { raw ->
            ai.extractJson(raw)?.let { AudioDirectorContract.validate(it, unitCounts) }
                ?: ValidateOutcome(null, "返回不是JSON对象")
        }
    }

    /** 读取本章音频计划（scriptHash 与当前内容一致才采用；脚本写入用） */

    /** 日志条数控制：最多列 10 项，其余折叠为「…等 N 项」（B10.5·Q2 降噪） */
    private fun joinCapped(items: List<String>, max: Int = 10): String =
        if (items.size <= max) {
            items.joinToString("；")
        } else {
            items.take(max).joinToString("；") + "；…等 ${items.size} 项"
        }

}
