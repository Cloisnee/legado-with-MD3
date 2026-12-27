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
import io.legado.app.help.readaloud.cardfirst.CardContractJson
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
        val job = enqueue(chapter, null, manual = true) ?: return "本章正在规划"
        job.join()
        return "已结束本章规划，请查看视听日志"
    }

    private fun enqueue(c: Chapter, parent: AiSchedulerContext?, manual: Boolean): Job? {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (!current(c, parent)) return@launch
            var label = "第${c.index + 1}章"
            try {
                label = catalog.visualChapterLabel(c.book, c.index, c.url)
                run(c, parent, manual, label)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.putAudioVisual("【视听·规划·$label】失败：${e.message.orEmpty()}")
            }
        }
        val entry = DeferredAudio(c.book, parent?.fence, job)
        val existing = deferredJobs.putIfAbsent(c.id, entry)
        if (existing != null) {
            job.cancel()
            return null
        }
        activePlans.update { it + (c.id to PlanningChapter(c.book, c.source, c.index)) }
        val cancel = { job.cancel() }
        if (entry.fence?.register(cancel) == false) job.cancel()
        job.invokeOnCompletion {
            entry.fence?.unregister(cancel)
            activePlans.update { it - c.id }
            deferredJobs.remove(c.id, entry)
        }
        return job.takeIf { it.start() }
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
        suspend fun notifyPublished() {
            if (!current(c,parent) || !stillPublished(c)) return
            val published = AudioPlanStore.load(c.book, c.url, c.index) ?: return
            if (published.analysisId != c.id || published.scriptHash != c.hash ||
                published.directorRevision != direction.plan(c.id, MODULE)?.directorRevision) return
            visualGeneration?.let { service -> scope.launch {
                try {
                    if (current(c,parent) && stillPublished(c)) service.onPlanPublished(c.book,c.source,c.index,c.generation)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { AppLog.putAudioVisual("【视听·生图·$label】未提交：${e.message.orEmpty().take(120)}") }
            } }
        }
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
            notifyPublished()
            return
        }
        val refs = models.queueRefs("audioDirector")
        if (refs.isEmpty()) return
        val cfg = config.load()
        val catalogSnapshot = styles.load()
        val style = visual.effectiveStyleForChapter(c.book, c.index, catalogSnapshot)
        val ids = builds.chapterCardIds(c.book, c.source, c.index) + c.segments.mapNotNull { it.characterId }
        val cards = ids.distinct().mapNotNull { id -> db.characterCardDao.cardByInternalId(id)?.takeIf { it.bookKey == c.book } }
        val mapping = cards.associate { it.cardId to it.internalId }
        val official = cards.associate { it.internalId to it.cardId }
        val portraits = visual.assetsOfBook(c.book).filter { it.kind == "portrait_base" && it.appearanceVersion == 0 }
        val roster = mutableListOf<Pair<String, String>>()
        val characters = cards.map { card ->
            val version = visual.cardVersion(c.book, card.internalId, c.index)
            val name = version?.displayName ?: card.displayName
            val doc = RaJsonCodec.decode<CardDocument>(version?.cardDocumentJson ?: card.cardDocumentJson)
            roster += name to card.cardId
            val role = version?.roleType ?: card.roleType
            buildJsonObject {
                put("id", card.cardId)
                put("name", name)
                put("roleType", role)
                put("gender", version?.gender ?: card.gender)
                put("age", version?.ageBand ?: card.ageBand)
                put("appearance", doc.details.appearance.joinToString("、") { it.value })
                put("identity", doc.details.identity.joinToString("、") { it.value })
                val base = portraits.firstOrNull { it.internalCardId == card.internalId }
                put("hasBasePortrait", if (base == null) card.userEdited && card.portraitPath.isNotBlank()
                    else base.status == "READY" && (base.source == "user" || base.effectiveChapter <= c.index))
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
        var reason = "视听规划队列耗尽"
        val result = ai.completeValidated(refs, cfg.audioDirectorPrompt.ifBlank { AudioDirectorPrompt.DEFAULT },
            { hint -> if (hint.isEmpty()) input else "$input\n\n【上次结构错误】$hint" },
            logTag = "$label·视听规划", logSuccess = false, context = context,
            onExhausted = { reason = it }) { raw ->
            AudioVisualDirectorContract.validate(raw, c.segments.size, catalogSnapshot.cards.map { it.id }.toSet(),
                mapping, style.locked, style.preferredAspect, CardContractJson.uniqueNames(roster))
        } ?: error(reason)
        var saved = false
        gate.withPublication(c.book, c.generation) {
            val plan = db.withTransaction {
                if (!current(c, parent) || !stillPublished(c)) return@withTransaction null
                val active = visual.effectiveStyleForChapter(c.book, c.index, catalogSnapshot)
                check(style == active) { "画风或画幅已变更，请重跑" }
                val revision = maxOf(prior?.directorRevision ?: 0L,
                    direction.plan(c.id, "LINE_PERFORMANCE")?.directorRevision ?: 0L) + 1
                val planId = "dp_${c.id}_$MODULE"
                val audio = result.audio.snapAnchors(c.segments.map { it.text }, result.storyboard.map { it.startLine..it.endLine }).copy(analysisId = c.id, scriptHash = c.hash, directorRevision = revision)
                val rows = (audio.ambience + audio.bgm + audio.sfx).mapIndexed { index, item ->
                    RaDirectionAudioEntity(planId, index, item.type, para = item.para, posRatio = item.posRatio,
                        tag = item.tag, desc = item.desc, delayMs = item.delayMs.toInt(), hold = item.hold,
                        theme = item.theme, scene = item.scene, mood = item.mood, speed = item.speed, anchor = item.anchor)
                }
                direction.savePlan(RaDirectionPlanEntity(planId, c.id, c.book, c.index, MODULE, "READY", revision,
                    origin = if (manual) "MANUAL" else "FOREGROUND"), emptyList(), rows)
                result.styleUpdate?.let { visual.saveAiStyleUpdate(c.book, c.index, it.styleCardId, it.eraNote, reason = it.reason) }
                val card = result.styleUpdate?.styleCardId ?: style.card.id
                visual.saveStoryboard(planId, result.storyboard.map { shot ->
                    RaStoryboardShotEntity("shot_${planId}_${shot.shotNo}", planId, c.id, c.book, c.index, shot.shotNo,
                        shot.startLine, shot.endLine, c.segments[shot.startLine - 1].sliceNoStart, c.segments[shot.endLine - 1].sliceNoEnd,
                        shot.shotType, shot.aspect, shot.sceneName, shot.camera, shot.transition, shot.moodColor,
                        RaJsonCodec.encode(shot.presentCharacters), shot.imagePrompt, card)
                })
                audio
            } ?: return@withPublication
            // 订阅者收到更新时，三张表和声音轨都必须已经可读。
            if (AudioPlanStore.saveIfCurrent(c.book, c.url, c.index, plan) { current(c, parent) }) {
                val name = catalogSnapshot.cards.find { it.id == result.styleUpdate?.styleCardId }?.name ?: style.card.name
                AppLog.putAudioVisual("【视听·规划·$label】完成：画风 $name、镜头 ${result.storyboard.size} 镜、${plan.countsText()}")
                saved = true
            }
        }
        if (saved) notifyPublished()
    }
}

/** 仅唯一命中才移动；不拿模型给的行号去索引切片。 */
internal fun AudioPlan.snapAnchors(lines: List<String>, shots: List<IntRange> = listOf(1..lines.size)): AudioPlan {
    data class Move(val ordinal: Int, val from: Int, val to: Int)
    fun normalizedAnchor(raw: String): String {
        val value = raw.trim()
        if (value.length < 2) return value
        val pairs = mapOf('“' to '”', '‘' to '’', '「' to '」', '『' to '』', '"' to '"', '\'' to '\'')
        return if (pairs[value.first()] == value.last()) value.substring(1, value.lastIndex).trim() else value
    }
    val originals = sfx.mapIndexed { index, item -> item to index }
    // Co-located effects have no independent temporal ordering. Splitting a tie can reverse
    // either the original order or its reverse. Retain the whole group at its source line.
    val occupancy = sfx.groupingBy { it.para }.eachCount()
    val proposals = originals.mapNotNull { (item, ordinal) ->
        if (occupancy.getValue(item.para) > 1) return@mapNotNull null
        val anchor = normalizedAnchor(item.anchor)
        if (anchor.isBlank() || item.para !in 1..lines.size || anchor in lines[item.para - 1]) return@mapNotNull null
        var occurrences = 0
        var target = -1
        lines.forEachIndexed { index, line ->
            var at = 0
            while (true) {
                val found = line.indexOf(anchor, at)
                if (found < 0) break
                occurrences++
                target = index + 1
                at = found + 1
            }
        }
        val sourceShot = shots.indexOfFirst { item.para in it }
        val targetShot = shots.indexOfFirst { target in it }
        if (occurrences != 1 || kotlin.math.abs(target - item.para) != 1 || sourceShot < 0 || targetShot < 0) null
        else Move(ordinal, item.para, target)
    }
    val active = proposals.associate { it.ordinal to it }.toMutableMap()
    var changed: Boolean
    do {
        changed = false
        val byTarget = active.values.groupBy { it.to }
        val duplicateTargets = byTarget.values.filter { it.size > 1 }.flatten().mapTo(mutableSetOf()) { it.ordinal }
        if (duplicateTargets.isNotEmpty()) { duplicateTargets.forEach(active::remove); changed = true }
        val movingOut = active.values.groupBy { it.from }.mapValues { (_, moves) -> moves.mapTo(mutableSetOf()) { it.ordinal } }
        val blocked = active.values.filter { move ->
            val occupants = originals.filter { it.first.para == move.to }
            occupants.any { (_, ordinal) -> ordinal !in movingOut[move.to].orEmpty() }
        }.map { it.ordinal }
        if (blocked.isNotEmpty()) { blocked.forEach(active::remove); changed = true }
        val finalPositions = originals.map { (item, ordinal) -> item.para to (active[ordinal]?.to ?: item.para) }
        val inversions = mutableSetOf<Int>()
        for (left in finalPositions.indices) for (right in left + 1 until finalPositions.size) {
            if (finalPositions[left].first.compareTo(finalPositions[right].first) *
                finalPositions[left].second.compareTo(finalPositions[right].second) < 0) {
                active[left]?.let { inversions += left }; active[right]?.let { inversions += right }
            }
        }
        if (inversions.isNotEmpty()) { inversions.forEach(active::remove); changed = true }
    } while (changed)
    val moved = originals.map { (item, ordinal) -> item.copy(para = active[ordinal]?.to ?: item.para) }
    check(moved.size == sfx.size && moved.map { it.copy(para = 0) } == sfx.map { it.copy(para = 0) })
    return copy(sfx = moved.sortedBy { it.para })
}
