package io.legado.app.help.readaloud.audio

import io.legado.app.constant.AppLog
import io.legado.app.data.dao.readaloud.RaDirectionDao
import io.legado.app.data.entities.readaloud.RaDirectionAudioEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AiTaskKind
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.AudioDirectorContract
import io.legado.app.help.readaloud.analysis.ValidateOutcome
import androidx.room.withTransaction
import io.legado.app.help.readaloud.cardfirst.CardParagraphUnits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * 从旧四阶段管线完整抽离的声景导演：
 * publishLocalAudioPlan / scheduleAudioUpgrade / callAudioDirector /
 * ensureLegacyForReady / cancelDeferredAudio。
 *
 * 前台剧本 SCRIPT_READY 后异步补声景，不阻塞首声；AI 失败保留本地规则版本。
 */
class SoundscapeDirectorService(
    private val directionDao: RaDirectionDao,
    private val aiModels: AiModelRepository,
    private val ai: AiSpeechClient,
    private val config: AnalysisConfigStore,
    private val catalog: ReadAloudCatalogRepository,
    private val raBuild: RaBuildGateway,
    private val database: io.legado.app.data.AppDatabase,
    private val generationGate: io.legado.app.data.repository.RaBuildGenerationGate,
) {

    private val locks = ConcurrentHashMap<String, Mutex>()
    private val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class DeferredAudio(val bookKey: String, val fence: Any?, val job: Job)
    private val deferredJobs = ConcurrentHashMap<String, DeferredAudio>()

    suspend fun ensureLegacyForReady(
        bookUrl: String,
        bookName: String,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        analysisId: String,
        paragraphs: List<CanonicalSpeechParagraph>,
        segments: List<RaSegmentEntity>,
        generation: Long,
        aiContext: AiSchedulerContext? = null,
    ) {
        if (!raBuild.canUseGeneration(bookKey, chapterIndex, generation)) return
        if (segments.isEmpty() || paragraphs.isEmpty()) return
        locks.getOrPut(analysisId) { Mutex() }.withLock {
            if (!raBuild.canUseGeneration(bookKey, chapterIndex, generation)) return@withLock
            val existing = directionDao.plan(analysisId, MODULE)?.takeIf { it.status == "READY" }
            if (existing != null) {
                restorePlaybackFile(bookUrl, bookKey, chapterIndex, contentHash, analysisId, existing, generation)
                return@withLock
            }
            val cfg = config.load()
            runCatching {
                publishLocalAudioPlan(
                    bookUrl, bookKey, chapterIndex, contentHash, analysisId, paragraphs, segments, generation,
                )
            }.onFailure { AppLog.putAnalysis("【音效与背景音】本地声景失败：${it.localizedMessage}") }
            scheduleAudioUpgrade(
                bookUrl, bookName, bookKey, sourceKey, chapterIndex, contentHash, analysisId,
                paragraphs, segments, cfg, generation, aiContext,
            )
        }
    }

    fun cancelDeferredAudio(bookKey: String, fence: Any?) {
        deferredJobs.forEach { (id, entry) ->
            if (entry.bookKey == bookKey && entry.fence === fence &&
                deferredJobs.remove(id, entry)
            ) {
                entry.job.cancel()
            }
        }
    }

    fun cancelBook(bookKey: String) {
        deferredJobs.forEach { (id, entry) ->
            if (entry.bookKey == bookKey && deferredJobs.remove(id, entry)) entry.job.cancel()
        }
    }

    // ---------------- 本地规则声景 ----------------

    private suspend fun publishLocalAudioPlan(
        bookUrl: String,
        bookKey: String,
        chapterIndex: Int,
        contentHash: String,
        analysisId: String,
        paragraphs: List<CanonicalSpeechParagraph>,
        segments: List<RaSegmentEntity>,
        generation: Long,
    ): Boolean {
        val units = CardParagraphUnits.build(paragraphs)
        val flatUnits = units.flatMap { p -> p.units.map { it.text } }
        val suggestions = runCatching { AudioLaneScan.suggest(flatUnits) }
            .getOrNull() ?: List(flatUnits.size) { emptyList() }
        val plan = AudioPrefill.buildRulesPlan(buildFallbackSeeds(units, suggestions, segments))
            .copy(scriptHash = contentHash)
        val ok = publishAudioPlan(
            bookUrl, bookKey, chapterIndex, contentHash, analysisId, plan, generation,
        )
        if (ok && plan.itemCount > 0) {
            val label = runCatching { catalog.chapterShortLabel(bookUrl, chapterIndex) }
                .getOrDefault("第${chapterIndex + 1}章")
            AppLog.putAnalysis("【音效与背景音·$label】本地计划已写入：${plan.countsText()}。")
        }
        return ok
    }

    private suspend fun publishAudioPlan(
        bookUrl: String,
        bookKey: String,
        chapterIndex: Int,
        contentHash: String,
        analysisId: String,
        audioPlan: AudioPlan?,
        generation: Long,
    ): Boolean {
        if (!raBuild.canUseGeneration(bookKey, chapterIndex, generation)) return false
        val planId = "dp_${analysisId}_$MODULE"
        val audio = ArrayList<RaDirectionAudioEntity>()
        if (audioPlan != null) {
            var index = 0
            (audioPlan.ambience + audioPlan.bgm + audioPlan.sfx).forEach { item ->
                audio.add(
                    RaDirectionAudioEntity(
                        planId = planId,
                        idx = index++,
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
        return generationGate.withPublication(bookKey, generation) {
            database.withTransaction {
                if (!generationGate.isCurrent(bookKey, generation)) return@withTransaction false
        val priorRevision = directionDao.plan(analysisId, MODULE)?.directorRevision ?: 0L
        val revision = priorRevision + 1
        directionDao.savePlan(
            RaDirectionPlanEntity(
                id = planId,
                analysisId = analysisId,
                bookKey = bookKey,
                chapterIndex = chapterIndex,
                module = MODULE,
                status = "READY",
                directorRevision = revision,
                identityRevisionSnapshot = 0L,
                origin = "FOREGROUND",
            ),
            emptyList(),
            audio,
            emptyList(),
        )
        if (audioPlan == null) {
            AudioPlanStore.delete(bookKey, setOf(bookUrl), setOf(chapterIndex))
        } else {
            val saved = AudioPlanStore.saveIfCurrent(
                bookKey, bookUrl, chapterIndex,
                audioPlan.copy(analysisId = analysisId, directorRevision = revision),
            ) { raBuild.canUseGeneration(bookKey, chapterIndex, generation) }
            if (!saved) return@withTransaction false
        }
        true
            }
        } ?: false
    }

    private suspend fun restorePlaybackFile(
        bookUrl: String,
        bookKey: String,
        chapterIndex: Int,
        contentHash: String,
        analysisId: String,
        plan: RaDirectionPlanEntity,
        generation: Long,
    ) {
        val cached = AudioPlanStore.load(bookKey, bookUrl, chapterIndex)
            ?.takeIf { it.scriptHash == contentHash }
        if (cached?.analysisId == analysisId && cached.directorRevision == plan.directorRevision) return
        val audio = directionDao.audio(plan.id)
        val lanes = audio.map { row ->
            AudioPlanItem(
                para = row.para, type = row.type, tag = row.tag, desc = row.desc,
                delayMs = row.delayMs.toLong(), posRatio = row.posRatio, hold = row.hold,
                theme = row.theme, scene = row.scene, mood = row.mood, speed = row.speed,
                anchor = row.anchor,
            )
        }.groupBy { it.type }
        val playback = AudioPlan(
            scriptHash = contentHash,
            ambience = lanes[AudioTagCodec.TYPE_AMB].orEmpty(),
            bgm = lanes[AudioTagCodec.TYPE_BGM].orEmpty(),
            sfx = lanes[AudioTagCodec.TYPE_SFX].orEmpty(),
            analysisId = analysisId,
            directorRevision = plan.directorRevision,
        )
        if (playback.isEmpty) {
            AudioPlanStore.delete(bookKey, setOf(bookUrl), setOf(chapterIndex))
        } else {
            AudioPlanStore.saveIfCurrent(bookKey, bookUrl, chapterIndex, playback) {
                raBuild.canUseGeneration(bookKey, chapterIndex, generation)
            }
        }
    }

    // ---------------- AI 升级 ----------------

    private suspend fun scheduleAudioUpgrade(
        bookUrl: String,
        bookName: String,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        analysisId: String,
        paragraphs: List<CanonicalSpeechParagraph>,
        segments: List<RaSegmentEntity>,
        cfg: AnalysisConfigStore.Config,
        generation: Long,
        parentContext: AiSchedulerContext?,
    ) {
        val refs = aiModels.queueRefs("audioDirector")
        if (refs.isEmpty()) return
        val label = runCatching { catalog.chapterShortLabel(bookUrl, chapterIndex) }
            .getOrDefault("第${chapterIndex + 1}章")
        val job = asyncScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (parentContext?.canDispatch?.invoke() == false) return@launch
            runCatching {
                val units = CardParagraphUnits.build(paragraphs)
                if (units.isEmpty()) return@launch
                val flatUnits = units.flatMap { p -> p.units.map { it.text } }
                val suggestions = AudioLaneScan.suggest(flatUnits) ?: List(flatUnits.size) { emptyList() }
                val context = AiSchedulerContext(
                    AiTaskKind.DIRECTOR, AiPriority.P4_DIRECTOR, bookKey,
                    listOf(chapterIndex), preemptible = true, sourceKey = sourceKey,
                    canDispatch = parentContext?.canDispatch, cancelReason = parentContext?.cancelReason,
                    fence = parentContext?.fence,
                )
                val items = withTimeoutOrNull(cfg.audioDirectorJoinTimeoutMs) {
                    callAudioDirector(
                        renderDirectorUnits(units, suggestions),
                        units.associate { it.paraIndex + 1 to it.units.size },
                        cfg, refs, label, context,
                    )
                } ?: return@launch
                val plan = convertDirectorItems(items, units, segments).copy(scriptHash = contentHash)
                if (publishAudioPlan(bookUrl, bookKey, chapterIndex, contentHash, analysisId, plan, generation)) {
                    AppLog.putAnalysis("【音效与背景音·$label】Ai导演升级：${plan.countsText()}。")
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                AppLog.putAnalysis("【音效与背景音·$label】Ai升级失败，保留本地计划：${error.localizedMessage}")
            }
        }
        val entry = DeferredAudio(bookKey, parentContext?.fence, job)
        deferredJobs.put(analysisId, entry)?.job?.cancel()
        job.invokeOnCompletion { deferredJobs.remove(analysisId, entry) }
        job.start()
    }

    private suspend fun callAudioDirector(
        numbered: String,
        unitCounts: Map<Int, Int>,
        cfg: AnalysisConfigStore.Config,
        refs: List<AiSpeechClient.ModelRef>,
        label: String,
        aiContext: AiSchedulerContext?,
    ): List<AudioDirectorContract.DirectorItem>? {
        if (refs.isEmpty() || numbered.isBlank()) return null
        val head = cfg.audioDirectorPrompt.ifBlank { AudioDirectorPrompt.DEFAULT }
        return ai.completeValidated(
            refs,
            "只输出 JSON。",
            { failHint ->
                buildString {
                    append(head)
                    if (failHint.isNotBlank()) {
                        append("\n【重要】你上一次的输出存在以下问题：").append(failHint)
                            .append("。请修正后重新输出完整JSON。\n")
                    }
                    append("\n=== 待规划文本 ===\n").append(numbered)
                }
            },
            logTag = "$label·音频导演",
            context = aiContext?.copy(kind = AiTaskKind.DIRECTOR),
        ) { raw ->
            ai.extractJson(raw)?.let { AudioDirectorContract.validate(it, unitCounts) }
                ?: ValidateOutcome(null, "返回不是JSON对象")
        }
    }

    // ---------------- 导演条目换算 ----------------

    private fun renderDirectorUnits(
        unitsByPara: List<CardParagraphUnits.ParaUnits>,
        unitSuggestions: List<List<AudioLaneScan.Suggestion>>,
    ): String {
        val builder = StringBuilder()
        var flatIndex = 0
        unitsByPara.forEach { paragraph ->
            builder.append("〖第").append(paragraph.paraIndex + 1).append("段〗\n")
            paragraph.units.forEachIndexed { index, unit ->
                builder.append("[").append(index + 1).append("] ").append(unit.text)
                val marks = AudioPrefill.markersFor(unitSuggestions.getOrElse(flatIndex) { emptyList() })
                if (marks.isNotEmpty()) builder.append(marks)
                builder.append("\n")
                flatIndex++
            }
        }
        return builder.toString().trimEnd('\n')
    }

    private fun convertDirectorItems(
        items: List<AudioDirectorContract.DirectorItem>,
        unitsByPara: List<CardParagraphUnits.ParaUnits>,
        segments: List<RaSegmentEntity>,
    ): AudioPlan {
        val ambience = ArrayList<AudioPlanItem>()
        val bgm = ArrayList<AudioPlanItem>()
        val sfx = ArrayList<AudioPlanItem>()
        items.forEach { item ->
            val paragraph = unitsByPara.firstOrNull { it.paraIndex == item.para - 1 } ?: return@forEach
            val unit = paragraph.units.getOrNull((item.frag - 1).coerceAtLeast(0)) ?: return@forEach
            val segment = unitSegment(segments, paragraph.paraIndex, unit.start) ?: return@forEach
            val ordinal = segments.indexOf(segment) + 1
            when (item.type) {
                AudioTagCodec.TYPE_AMB -> ambience += AudioPlanItem(
                    ordinal, item.type, tag = item.tag, desc = item.desc, anchor = item.anchor,
                )
                AudioTagCodec.TYPE_BGM -> bgm += AudioPlanItem(
                    ordinal, item.type, tag = item.tag, desc = item.desc, hold = item.hold,
                    theme = item.theme, scene = item.scene, mood = item.mood, speed = item.speed,
                    anchor = item.anchor,
                )
                else -> sfx += AudioPlanItem(
                    para = ordinal, type = item.type, tag = item.tag, desc = item.desc,
                    delayMs = item.delayMs,
                    posRatio = AudioPositions.ratioOfUnit(
                        segment.start, segment.end, unit.start, unit.text.length, item.posRatio,
                    ),
                    anchor = item.anchor,
                )
            }
        }
        return AudioPlan(
            source = "ai",
            ambience = ambience.sortedBy { it.para },
            bgm = bgm.sortedBy { it.para },
            sfx = sfx.sortedBy { it.para },
        )
    }

    private fun buildFallbackSeeds(
        unitsByPara: List<CardParagraphUnits.ParaUnits>,
        unitSuggestions: List<List<AudioLaneScan.Suggestion>>,
        segments: List<RaSegmentEntity>,
    ): List<AudioPrefill.PlanSeed> {
        val out = ArrayList<AudioPrefill.PlanSeed>()
        var flatIndex = 0
        unitsByPara.forEach { paragraph ->
            paragraph.units.forEach { unit ->
                val suggestions = unitSuggestions.getOrElse(flatIndex) { emptyList() }
                flatIndex++
                if (suggestions.isEmpty()) return@forEach
                val segment = unitSegment(segments, paragraph.paraIndex, unit.start) ?: return@forEach
                val ordinal = segments.indexOf(segment) + 1
                suggestions.forEach { suggestion ->
                    if (suggestion.label.isBlank()) return@forEach
                    out += AudioPrefill.PlanSeed(
                        segPara = ordinal,
                        lane = suggestion.lane,
                        label = suggestion.label,
                        ratio = AudioPositions.ratioOfUnit(
                            segment.start, segment.end, unit.start, unit.text.length, suggestion.ratio,
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun unitSegment(
        segments: List<RaSegmentEntity>,
        paraIndex: Int,
        unitStart: Int,
    ): RaSegmentEntity? {
        val candidates = segments.filter { it.paragraphIndex == paraIndex }.sortedBy { it.start }
        if (candidates.isEmpty()) return null
        return candidates.lastOrNull { it.start <= unitStart && unitStart < it.end }
            ?: candidates.firstOrNull { it.start <= unitStart }
            ?: candidates.first()
    }

    companion object {
        const val MODULE = "PLAYBACK_BASE"
    }
}
