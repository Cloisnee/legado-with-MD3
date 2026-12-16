package io.legado.app.help.readaloud.audio

import androidx.room.withTransaction
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.RaDirectionDao
import io.legado.app.data.entities.readaloud.RaDirectionAudioEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.RaBuildGenerationGate
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.visual.VisualStyleStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

/** 只消费已发布的有序剧本。调用方无须等待模型、文件或数据库。 */
class SoundscapeDirectorService(
    private val direction: RaDirectionDao,
    private val models: AiModelRepository,
    private val ai: AiSpeechClient,
    private val config: AnalysisConfigStore,
    private val catalog: ReadAloudCatalogRepository,
    private val builds: RaBuildGateway,
    private val db: AppDatabase,
    private val gate: RaBuildGenerationGate,
    private val visual: RaVisualRepository,
    private val styles: VisualStyleStore,
    private val visualGeneration: io.legado.app.help.readaloud.visual.StoryboardVisualService? = null,
) {
    companion object { const val MODULE = "PLAYBACK_BASE" }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class DeferredAudio(val bookKey: String, val fence: AnalysisDispatchFence?, val job: Job)
    data class PlanningChapter(val book: String, val source: String, val index: Int)
    private val activePlans = MutableStateFlow<Map<String, PlanningChapter>>(emptyMap())
    val planning = activePlans.asStateFlow()
    private val deferredJobs = ConcurrentHashMap<String, DeferredAudio>()
    private data class Chapter(val url: String, val book: String, val source: String, val index: Int,
        val hash: String, val id: String, val segments: List<RaSegmentEntity>, val generation: Long)

    fun schedule(bookUrl: String, bookKey: String, sourceKey: String, chapterIndex: Int, contentHash: String,
        analysisId: String, segments: List<RaSegmentEntity>, generation: Long, aiContext: AiSchedulerContext? = null) {
        val chapter = Chapter(bookUrl, bookKey, sourceKey, chapterIndex, contentHash, analysisId, segments, generation)
        if (segments.isNotEmpty()) enqueue(chapter, aiContext, manual = false)
    }

    suspend fun rerun(bookUrl: String, bookKey: String, sourceKey: String, chapterIndex: Int): String {
        if (models.queueRefs("audioDirector").isEmpty()) return "请先分配视听规划模型"
        val generation = builds.generation()
        val build = db.raBuildDao.getBuild(bookKey, sourceKey, chapterIndex)
        val id = build?.analysisId?.takeIf { build.state == "SCRIPT_READY" } ?: return "本章剧本尚未就绪"
        val segments = db.raBuildDao.segments(id)
        if (segments.isEmpty() || bookUrl.isBlank()) return "缺少剧本或书籍地址"
        val chapter = Chapter(bookUrl, bookKey, sourceKey, chapterIndex, build.contentHash, id, segments, generation)
        return if (enqueue(chapter, null, manual = true)) "已开始规划，完成后自动刷新" else "本章正在规划"
    }

    private fun enqueue(c: Chapter, parent: AiSchedulerContext?, manual: Boolean): Boolean {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (!current(c, parent)) return@launch
            var label = "第${c.index + 1}章"
            try {
                label = catalog.visualChapterLabel(c.book, c.index, c.url)
                run(c, parent, manual, label)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.putAudioVisual("【视听·规划·$label】失败：${e.message.orEmpty().take(200)}")
            }
        }
        val entry = DeferredAudio(c.book, parent?.fence, job)
        val existing = deferredJobs.putIfAbsent(c.id, entry)
        if (existing != null) {
            job.cancel()
            return false
        }
        activePlans.update { it + (c.id to PlanningChapter(c.book, c.source, c.index)) }
        val cancel = { job.cancel() }
        if (entry.fence?.register(cancel) == false) job.cancel()
        job.invokeOnCompletion {
            entry.fence?.unregister(cancel)
            activePlans.update { it - c.id }
            deferredJobs.remove(c.id, entry)
        }
        return job.start()
    }

    fun cancelDeferredAudio(bookKey: String, fence: Any?) {
        deferredJobs.values.filter { it.bookKey == bookKey && it.fence === fence }.forEach { it.job.cancel() }
    }

    fun cancelBook(bookKey: String) {
        deferredJobs.values.filter { it.bookKey == bookKey }.forEach { it.job.cancel() }
    }

    private fun current(c: Chapter, parent: AiSchedulerContext?) =
        builds.canUseGeneration(c.book, c.index, c.generation) && parent?.canDispatch?.invoke() != false && parent?.fence?.reason == null

    private suspend fun stillPublished(c: Chapter): Boolean {
        val row = db.raBuildDao.getBuild(c.book, c.source, c.index)
        return row?.state == "SCRIPT_READY" && row.analysisId == c.id && row.contentHash == c.hash &&
            db.raBuildDao.segments(c.id) == c.segments
    }

    private suspend fun run(c: Chapter, parent: AiSchedulerContext?, manual: Boolean, label: String) {
        if (!stillPublished(c)) return
        val prior = direction.plan(c.id, MODULE)
        if (!manual && prior?.status == "READY" && db.raVisualDao.shots(prior.id).isNotEmpty()) {
            gate.withPublication(c.book, c.generation) {
                if (!stillPublished(c) || !current(c, parent)) return@withPublication
                val cached = AudioPlanStore.load(c.book, c.url, c.index)
                if (cached?.analysisId == c.id && cached.scriptHash == c.hash && cached.directorRevision == prior.directorRevision) return@withPublication
                val items = visual.cues(c.id).audio.groupBy { it.type }
                val plan = AudioPlan(scriptHash = c.hash, analysisId = c.id, directorRevision = prior.directorRevision,
                    ambience = items[AudioTagCodec.TYPE_AMB].orEmpty(), bgm = items[AudioTagCodec.TYPE_BGM].orEmpty(),
                    sfx = items[AudioTagCodec.TYPE_SFX].orEmpty())
                AudioPlanStore.saveIfCurrent(c.book, c.url, c.index, plan) { current(c, parent) }
            }
            return
        }
        val refs = models.queueRefs("audioDirector")
        if (refs.isEmpty()) return
        val cfg = config.load()
        val catalogSnapshot = styles.load()
        val style = visual.effectiveStyleForChapter(c.book, c.index, catalogSnapshot)
        val characterNames = mutableSetOf<String>()
        val ids = builds.chapterCardIds(c.book, c.source, c.index) + c.segments.mapNotNull { it.characterId }
        val cards = ids.mapNotNull { id -> db.characterCardDao.cardByInternalId(id)?.takeIf { it.bookKey == c.book } }
        val mapping = cards.associate { it.cardId to it.internalId }
        val official = cards.associate { it.internalId to it.cardId }
        val eligible = mutableSetOf<String>()
        val portraits = visual.assetsOfBook(c.book).filter { it.kind == "portrait_base" && it.status == "READY" && it.effectiveChapter <= c.index }
        val characters = cards.map { card ->
            val version = visual.cardVersion(c.book, card.internalId, c.index)
            val name = version?.displayName ?: card.displayName
            characterNames += name
            characterNames += name.substringBefore('（').substringBefore('(').trim()
            val doc = RaJsonCodec.decode<CardDocument>(version?.cardDocumentJson ?: card.cardDocumentJson)
            val role = version?.roleType ?: card.roleType
            if (role == "核心" || role == "特殊") eligible.add(card.cardId)
            buildJsonObject {
                put("id", card.cardId)
                put("name", name)
                put("roleType", role)
                put("gender", version?.gender ?: card.gender)
                put("age", version?.ageBand ?: card.ageBand)
                put("appearance", doc.details.appearance.joinToString("、") { it.value })
                put("identity", doc.details.identity.joinToString("、") { it.value })
                put("hasBasePortrait", card.portraitPath.isNotBlank() || portraits.any { it.internalCardId == card.internalId })
            }
        }
        val lines = direction.plan(c.id, "LINE_PERFORMANCE")?.let { direction.lines(it.id) }.orEmpty().associateBy { it.segmentId }
        val title = catalog.chapterFullTitle(c.url, c.index)
        val input = buildJsonObject {
            put("chapter", title)
            put("lineCount", c.segments.size)
            put("currentStyle", style.row?.let { row -> buildJsonObject {
                put("styleCardId", style.card.id)
                put("eraNote", row.eraNote)
                put("customArtSuffix", row.customArtSuffix)
            } } ?: JsonNull)
            put("styleLocked", style.locked)
            put("preferredAspect", style.preferredAspect)
            putJsonArray("styleCatalog") {
                catalogSnapshot.cards.forEach { card -> addJsonObject {
                    put("id", card.id)
                    put("name", card.name)
                    put("desc", card.desc)
                } }
            }
            put("characters", JsonArray(characters))
            putJsonArray("script") {
                c.segments.forEachIndexed { index, line ->
                    val hints = AudioNetStore.suggest(line.text).map { AudioLaneScan.Suggestion(it.lane, it.name, it.ratio) }
                    addJsonArray {
                        add("[${index + 1}]")
                        add(official[line.characterId] ?: "旁白")
                        add(lines[line.id]?.emotionTag.orEmpty())
                        add(line.text + AudioPrefill.markersFor(hints))
                    }
                }
            }
        }.toString()
        val context = AiSchedulerContext(AiTaskKind.DIRECTOR, AiPriority.P4_DIRECTOR, c.book,
            listOf(c.index), preemptible = true, sourceKey = c.source, canDispatch = parent?.canDispatch,
            cancelReason = parent?.cancelReason, fence = parent?.fence)
        var reason = "请求超时"
        val result = withTimeoutOrNull(cfg.audioDirectorJoinTimeoutMs) {
            ai.completeValidated(refs, cfg.audioDirectorPrompt.ifBlank { AudioDirectorPrompt.DEFAULT },
                { hint -> if (hint.isEmpty()) input else "$input\n\n【上次结构错误】$hint" },
                logTag = "$label·视听规划", logSuccess = false, context = context,
                onFailure = { reason = it; false }) { raw ->
                AudioVisualDirectorContract.validate(raw, c.segments.size, catalogSnapshot.cards.map { it.id }.toSet(),
                    mapping, eligible, style.locked, style.preferredAspect, characterNames)
            }
        } ?: error(reason)
        gate.withPublication(c.book, c.generation) {
            val plan = db.withTransaction {
                if (!current(c, parent) || !stillPublished(c)) return@withTransaction null
                val active = visual.effectiveStyleForChapter(c.book, c.index, catalogSnapshot)
                check(style == active) { "画风或画幅已变更，请重跑" }
                val revision = maxOf(prior?.directorRevision ?: 0L,
                    direction.plan(c.id, "LINE_PERFORMANCE")?.directorRevision ?: 0L) + 1
                val planId = "dp_${c.id}_$MODULE"
                val audio = result.audio.snapAnchors(c.segments.map { it.text }).copy(analysisId = c.id, scriptHash = c.hash, directorRevision = revision)
                val rows = (audio.ambience + audio.bgm + audio.sfx).mapIndexed { index, item ->
                    RaDirectionAudioEntity(planId, index, item.type, para = item.para, posRatio = item.posRatio,
                        tag = item.tag, desc = item.desc, delayMs = item.delayMs.toInt(), hold = item.hold,
                        theme = item.theme, scene = item.scene, mood = item.mood, speed = item.speed, anchor = item.anchor)
                }
                direction.savePlan(RaDirectionPlanEntity(planId, c.id, c.book, c.index, MODULE, "READY", revision,
                    origin = if (manual) "MANUAL" else "FOREGROUND"), emptyList(), rows, emptyList())
                result.styleUpdate?.let { visual.saveAiStyleUpdate(c.book, c.index, it.styleCardId, it.eraNote, it.customArtSuffix, it.reason) }
                val card = result.styleUpdate?.styleCardId ?: style.card.id
                visual.saveStoryboard(planId, result.storyboard.map { shot ->
                    RaStoryboardShotEntity("shot_${planId}_${shot.shotNo}", planId, c.id, c.book, c.index, shot.shotNo,
                        shot.startLine, shot.endLine, c.segments[shot.startLine - 1].sliceNoStart, c.segments[shot.endLine - 1].sliceNoEnd,
                        shot.shotType, shot.aspect, shot.sceneName, shot.camera, shot.transition, shot.moodColor,
                        RaJsonCodec.encode(shot.presentCharacters), shot.imagePrompt, card)
                })
                visual.replaceAppearanceSignals(c.book, c.index, card, result.characterVisualUpdates)
                audio
            } ?: return@withPublication
            // 订阅者收到更新时，三张表和声音轨都必须已经可读。
            if (AudioPlanStore.saveIfCurrent(c.book, c.url, c.index, plan) { current(c, parent) }) {
                val name = catalogSnapshot.cards.find { it.id == result.styleUpdate?.styleCardId }?.name ?: style.card.name
                AppLog.putAudioVisual("【视听·规划·$label】完成：画风 $name、镜头 ${result.storyboard.size} 镜、${plan.countsText()}")
                visualGeneration?.let { service -> scope.launch {
                    runCatching {
                        val emotions=c.segments.mapNotNull { segment->segment.characterId?.let { id -> id to lines[segment.id]?.emotionTag.orEmpty() } }
                            .groupBy({it.first},{it.second})
                        service.scheduleChapterVisuals(c.book,c.source,c.index,c.segments.mapNotNull { it.characterId }.distinct(),emotions)
                    }
                } }
            }
        }
    }
}

/** 仅唯一命中才移动；不拿模型给的行号去索引切片。 */
internal fun AudioPlan.snapAnchors(lines: List<String>): AudioPlan {
    fun snap(items: List<AudioPlanItem>) = items.map { item ->
        val core = item.anchor.trim { it.isWhitespace() || it in "“”‘’「」『』\"'" }.take(6)
        if (core.length < 4 || core in lines.getOrNull(item.para - 1).orEmpty()) return@map item
        val range = maxOf(1, item.para - 3)..minOf(lines.size, item.para + 3)
        range.singleOrNull { core in lines[it - 1] }?.let { item.copy(para = it) } ?: item
    }.sortedBy { it.para }.distinctBy { it.para }
    return copy(ambience = snap(ambience), sfx = snap(sfx))
}
