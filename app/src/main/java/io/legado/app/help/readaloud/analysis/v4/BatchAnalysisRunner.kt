package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.gateway.RaBuildPublication
import io.legado.app.domain.gateway.RaIdentityCommit
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaAnalysis
import io.legado.app.domain.model.readaloud.v4.RaAnalysisOrigin
import io.legado.app.domain.model.readaloud.v4.RaAnalysisStatus
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaLocalMention
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.observationKind
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.AiRequestControl
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AiTaskKind
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.AnalysisDispatchFence
import io.legado.app.help.readaloud.analysis.nonChapterFailures
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
import io.legado.app.help.readaloud.analysis.SpeechAnalysisPipelineV4
import io.legado.app.utils.ChapterLabels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** Only cached chapters reach this runner. Complete speaker cards publish observations before identity convergence. */
class BatchAnalysisRunner(
    private val raBuild: RaBuildGateway,
    private val raCharacters: RaCharacterGateway,
    private val resolver: IdentityResolver,
    private val casting: VoiceCastingService,
    aiModels: AiModelRepository,
    ai: AiSpeechClient,
    private val configStore: AnalysisConfigStore,
    private val wordLibrary: WordLibraryRepository,
    private val pipeline: SpeechAnalysisPipelineV4,
    private val catalog: ReadAloudCatalogRepository,
    private val planA: io.legado.app.data.repository.RaPlanARepository,
) {

    private val cards = AnswerCardAnalysis(ai, aiModels)

    data class ChapterText(
        val chapterIndex: Int,
        val chapterLabel: String,
        val paragraphs: List<CanonicalSpeechParagraph>,
        val prevText: String,
        val nextText: String,
        val contentHash: String,
        val loadedAt: Long = System.currentTimeMillis(),
        val input: RaBuildInput? = null,
        val cachedBody: ChapterTextProvider.CachedBody? = null,
    )

    data class Outcome(
        val ready: List<Int> = emptyList(),
        val failed: List<Int> = emptyList(),
        val extracted: List<Int> = emptyList(),
        val failureReasons: Map<Int, String> = emptyMap(),
        val deferred: Set<Int> = emptySet(),
        val waitingForModels: Boolean = false,
    )

    private data class Convergence(
        val ready: List<Int> = emptyList(),
        val extracted: List<Int> = emptyList(),
    )

    private data class Extracted(
        val text: ChapterText,
        val analysisId: String,
        val payload: Stage2Payload,
        val mentions: List<RaLocalMention>,
        val evidence: List<RaEvidence>,
        val contextBySpeaker: Map<String, String> = emptyMap(),
        val batchId: String? = null,
        val build: RaChapterBuild,
        val directions: LineDirectionPayload = LineDirectionPayload(emptyList(), emptyList(), 0),
    )

    internal suspend fun canStartCards(bookKey: String, sourceKey: String, chapters: List<ChapterText>): Boolean {
        val queues = cards.queues()
        if (queues.missingReason() == null) return true
        if (queues.observations.isEmpty()) return false
        val cfg = configStore.load()
        return chapters.all { chapter ->
            pipeline.missingCardModelReason(bookKey, sourceKey, chapter, cfg, queues) == null
        }
    }

    suspend fun run(
        bookKey: String,
        sourceKey: String,
        chapters: List<ChapterText>,
        batchId: String,
        priority: AiPriority = AiPriority.P3_BACKGROUND,
        onChapterReady: (suspend (chapterIndex: Int, identityReady: Boolean) -> Unit)? = null,
        control: AiRequestControl? = null,
        fence: AnalysisDispatchFence? = null,
    ): Outcome {
        val current = eligibleChapters(bookKey, chapters).sortedBy { it.chapterIndex }
        if (current.isEmpty()) return Outcome()
        val queues = cards.queues()
        val cfg = configStore.load()
        val active = current.map { it.copy(input = queues.bind(requireNotNull(it.input))) }
        val context = AiSchedulerContext(
            AiTaskKind.STAGE1, priority, bookKey, active.map { it.chapterIndex },
            preemptible = !priority.foreground, control = control, sourceKey = sourceKey, batchId = batchId, fence = fence,
        )
        val failed = linkedMapOf<Int, CardFailure>()

        // ---- 1A：独立断点，恢复的章不再发请求 ----
        val restored = HashMap<Int, List<RaSegment>>()
        val toSelect = ArrayList<ChapterText>()
        for (text in active) {
            val fingerprint = PlanACheckpoints.stage1Fingerprint(
                SpeechAnalysisPipelineV4.RESOLVER_VERSION, text.contentHash, cfg.stage1Prompt,
            )
            val cp = runCatching {
                planA.checkpoint(bookKey, sourceKey, text.chapterIndex, text.contentHash, "SEL_OK",
                    text.input?.generation ?: 0L)
            }.getOrNull()?.takeIf { it.inputFingerprint == fingerprint }
            val decoded = cp?.let {
                runCatching { PlanACheckpoints.decodeSegments(text.paragraphs, it.payloadJson) }.getOrNull()
            }
            if (decoded != null && (decoded.isNotEmpty() || text.paragraphs.isEmpty())) {
                restored[text.chapterIndex] = decoded
            } else toSelect.add(text)
        }
        if (toSelect.isNotEmpty() && queues.missingReason() != null) return Outcome(waitingForModels = true)
        // 2 是任何有正文章节的必需项；1B 只在 1A 判出对白后由下方按章检查，
        // 已有有效 SEL_OK(K=0) 的章节不得因为 1B 队列空而整体拒绝运行。
        if (queues.observations.isEmpty()) return Outcome(waitingForModels = true)
        val selection = cards.select(toSelect, queues, cfg, context) { chapter, segments, receipt ->
            withContext(NonCancellable) {
                planA.saveCheckpoint(
                    bookKey, sourceKey, chapter.chapterIndex, chapter.contentHash, "SEL_OK",
                    chapter.input?.generation ?: 0L, SpeechAnalysisPipelineV4.RESOLVER_VERSION,
                    PlanACheckpoints.stage1Fingerprint(
                        SpeechAnalysisPipelineV4.RESOLVER_VERSION, chapter.contentHash, cfg.stage1Prompt,
                    ),
                    "", PlanACheckpoints.encodeSegments(segments), receipt.modelId,
                )
            }
            AnswerCardAnalysis.Publication.ACCEPTED
        }
        failed.putAll(selection.failures)
        val segmentsByChapter = HashMap<Int, List<RaSegment>>()
        active.forEach { text ->
            val segs = restored[text.chapterIndex] ?: selection.segments[text.chapterIndex]
            if (segs != null) segmentsByChapter[text.chapterIndex] = segs
        }

        // ---- 1B：独立断点；K=0 写显式空结果 ----
        val directions = HashMap<Int, LineDirectionPayload>()
        val toDirect = ArrayList<ChapterText>()
        val known = pipeline.cardNameHints(bookKey, active.filter { it.chapterIndex in segmentsByChapter })
        val fingerprints = HashMap<Int, Pair<String, String>>()
        val overrides = active.associate { it.chapterIndex to raBuild.overrides(bookKey, it.chapterIndex) }
        for (text in active) {
            if (text.chapterIndex in failed) continue
            val segs = segmentsByChapter[text.chapterIndex] ?: run {
                failed[text.chapterIndex] = CardFailure.INCOMPLETE
                continue
            }
            val dialogue = segs.count { it.roleType != SpeechRoleType.Narrator }
            val stage1Digest = PlanACheckpoints.digestOfSegments(segs)
            val fingerprint = PlanACheckpoints.lineFingerprint(
                SpeechAnalysisPipelineV4.RESOLVER_VERSION,
                PlanACheckpoints.stage1Fingerprint(SpeechAnalysisPipelineV4.RESOLVER_VERSION, text.contentHash, cfg.stage1Prompt),
                stage1Digest, text, cfg, overrides.getValue(text.chapterIndex),
            )
            fingerprints[text.chapterIndex] = fingerprint to stage1Digest
            val cp = runCatching {
                planA.checkpoint(bookKey, sourceKey, text.chapterIndex, text.contentHash, "LINES_OK",
                    text.input?.generation ?: 0L)
            }.getOrNull()?.takeIf { it.inputFingerprint == fingerprint && it.parentDigest == stage1Digest }
            val decoded = cp?.let { runCatching { PlanACheckpoints.decodeDirections(it.payloadJson) }.getOrNull() }
            if (decoded != null && decoded.lines.size == dialogue) {
                directions[text.chapterIndex] = decoded
            } else if (dialogue == 0) {
                val empty = LineDirectionPayload(emptyList(), emptyList(), 0)
                directions[text.chapterIndex] = empty
                withContext(NonCancellable) {
                    planA.saveCheckpoint(
                        bookKey, sourceKey, text.chapterIndex, text.contentHash, "LINES_OK",
                        text.input?.generation ?: 0L, SpeechAnalysisPipelineV4.RESOLVER_VERSION,
                        fingerprint, stage1Digest, PlanACheckpoints.encodeDirections(empty), "",
                    )
                }
            } else {
                toDirect.add(text)
            }
        }
        if (toDirect.isNotEmpty()) {
            if (queues.directions.isEmpty()) {
                toDirect.forEach { failed[it.chapterIndex] = CardFailure.NO_MODEL }
            } else {
                failed.putAll(cards.direct(
                    chapters = toDirect, segments = segmentsByChapter, queues = queues, cfg = cfg,
                    context = context.copy(kind = AiTaskKind.STAGE1B), knownCharacters = known, overrides = overrides,
                ) { chapter, payload, receipt ->
                    val dialogue = segmentsByChapter.getValue(chapter.chapterIndex)
                        .count { it.roleType != SpeechRoleType.Narrator }
                    if (payload.lines.size != dialogue) {
                        AnswerCardAnalysis.Publication.FAILED
                    } else {
                        directions[chapter.chapterIndex] = payload
                        withContext(NonCancellable) {
                            val (fingerprint, stage1Digest) = fingerprints.getValue(chapter.chapterIndex)
                            planA.saveCheckpoint(
                                bookKey, sourceKey, chapter.chapterIndex, chapter.contentHash, "LINES_OK",
                                chapter.input?.generation ?: 0L, SpeechAnalysisPipelineV4.RESOLVER_VERSION,
                                fingerprint,
                                stage1Digest, PlanACheckpoints.encodeDirections(payload), receipt.modelId,
                            )
                        }
                        AnswerCardAnalysis.Publication.ACCEPTED
                    }
                })
            }
        }

        // ---- 2：人物观察（所有有正文的章，含 K=0 的仅提及者） ----
        val observable = active.filter {
            it.chapterIndex !in failed && segmentsByChapter.containsKey(it.chapterIndex) &&
                directions.containsKey(it.chapterIndex)
        }
        val extracted = ArrayList<Extracted>()
        if (observable.isNotEmpty()) {
            if (queues.observations.isEmpty()) {
                observable.forEach { failed[it.chapterIndex] = CardFailure.NO_MODEL }
            } else {
                val bareWords = wordLibrary.bareWords()
                val specialWords = wordLibrary.specialWords()
                failed.putAll(cards.observe(
                    chapters = observable, segments = segmentsByChapter, directions = directions,
                    queues = queues, cfg = cfg, context = context.copy(kind = AiTaskKind.STAGE2),
                    knownCharacters = known,
                ) { chapter, observation, receipt ->
                    val direction = directions.getValue(chapter.chapterIndex)
                    val projected = ObservationProjection.build(
                        direction, observation, chapter.chapterIndex, chapter.paragraphs,
                        segmentsByChapter.getValue(chapter.chapterIndex), bareWords, specialWords,
                    )
                    val saved = try {
                        withContext(NonCancellable) {
                            commitChapter(
                                bookKey, sourceKey, chapter, segmentsByChapter.getValue(chapter.chapterIndex),
                                direction, projected, receipt.scope, receipt.modelId, observation.quality,
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (saved == null) AnswerCardAnalysis.Publication.SUPERSEDED else {
                        extracted.add(saved)
                        onChapterReady?.invoke(chapter.chapterIndex, false)
                        AnswerCardAnalysis.Publication.ACCEPTED
                    }
                })
            }
        }

        val converged = converge(bookKey, extracted, priority, onChapterReady, control, fence)
        val terminal = failed.filterValues { it !in nonChapterFailures }
        return Outcome(
            ready = converged.ready.distinct().sorted(),
            failed = terminal.keys.sorted(),
            extracted = converged.extracted,
            failureReasons = terminal.mapValues { it.value.label },
            waitingForModels = failed.values.any { it in nonChapterFailures && it != CardFailure.STALE },
        )
    }

    suspend fun convergeExisting(
        bookKey: String,
        sourceKey: String,
        chapters: List<ChapterText>,
        priority: AiPriority = AiPriority.P3_BACKGROUND,
        onChapterReady: (suspend (Int, Boolean) -> Unit)? = null,
        control: AiRequestControl? = null,
        fence: AnalysisDispatchFence? = null,
    ): Outcome {
        val items = eligibleChapters(bookKey, chapters).mapNotNull { text ->
            val build = raBuild.getBuild(bookKey, sourceKey, text.chapterIndex)
                ?: return@mapNotNull null
            if (build.state != RaChapterState.EXTRACTED) return@mapNotNull null
            val analysis = build.analysisId?.let { raBuild.analysisById(it) }
            if (analysis == null || analysis.status != RaAnalysisStatus.EXTRACTED ||
                build.contentHash != text.contentHash || analysis.contentHash != text.contentHash ||
                analysis.resolverVersion != SpeechAnalysisPipelineV4.RESOLVER_VERSION ||
                analysis.observationJson.isBlank()
            ) {
                raBuild.transitionBuild(build, build.copy(state = RaChapterState.STALE,
                    failReason = "正文或解析版本已变化", updatedAt = text.loadedAt), input = text.input)
                return@mapNotNull null
            }
            val analysisId = analysis.id
            val speakers = raBuild.localSpeakers(analysisId)
            val mentions = raBuild.localMentions(analysisId)
            val evidence = raBuild.evidence(analysisId)
            val segments = raBuild.segments(analysisId)
            val seqMap = segments.mapNotNull { segment ->
                if (segment.seq <= 0 || segment.localSpeakerId == null) return@mapNotNull null
                val localKey = speakers.firstOrNull { it.id == segment.localSpeakerId }?.localKey
                    ?: return@mapNotNull null
                segment.seq to localKey
            }.toMap()
            val restored = runCatching {
                val snapshot = JSONObject(analysis.observationJson)
                val payload = Stage2Payload(seqMap, restoredEntries(snapshot, "speakers"),
                    restoredEntries(snapshot, "mentions"), restoredEvidence(evidence))
                val savedContexts = snapshot.getJSONObject("contexts")
                val contexts = savedContexts.keys().asSequence().associateWith(savedContexts::getString)
                val directions = snapshot.optJSONObject("directions")?.let { directions ->
                    PlanACheckpoints.decodeDirections(directions.toString())
                } ?: LineDirectionPayload(emptyList(), emptyList(), 0)
                Triple(payload, contexts, directions)
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                raBuild.transitionBuild(build, build.copy(state = RaChapterState.STALE,
                    failReason = "观察包无法恢复", updatedAt = text.loadedAt), input = text.input)
                return@mapNotNull null
            }
            val (payload, contexts, directions) = restored
            Extracted(
                text = text,
                analysisId = analysisId,
                payload = payload,
                mentions = mentions,
                evidence = evidence,
                contextBySpeaker = contexts,
                batchId = analysis.batchId,
                build = build,
                directions = directions,
            )
        }
        if (items.isEmpty()) return Outcome()
        val result = converge(bookKey, items, priority, onChapterReady, control, fence)
        return Outcome(ready = result.ready, extracted = result.extracted)
    }

    private fun restoredEntries(snapshot: JSONObject, key: String): List<Stage2Speaker> {
        val entries = snapshot.getJSONArray(key)
        return (0 until entries.length()).map { index ->
            val entry = entries.getJSONObject(index)
            val aliases = entry.getJSONArray("aliases")
            Stage2Speaker(
                key = entry.getString("key"), name = entry.getString("name"),
                aliases = (0 until aliases.length()).map(aliases::getString),
                roleType = entry.getString("roletype"), gender = entry.getString("gender"),
                ageBand = entry.getString("age"), genderSource = entry.getString("genderSource"),
                ageSource = entry.getString("ageSource"),
            )
        }
    }

    private fun eligibleChapters(bookKey: String, chapters: List<ChapterText>): List<ChapterText> {
        val fallback = RaBuildInput(raBuild.generation())
        return chapters.mapNotNull { text ->
            val input = text.input ?: fallback
            if (raBuild.canUseGeneration(bookKey, text.chapterIndex, input.generation) && input.matchesContent()) {
                text.copy(input = input.copy(matchesContent = {
                    raBuild.canUseGeneration(bookKey, text.chapterIndex, input.generation) && input.matchesContent()
                }))
            } else null
        }
    }

    private suspend fun commitChapter(
        bookKey: String,
        sourceKey: String,
        text: ChapterText,
        segments: List<RaSegment>,
        directions: LineDirectionPayload,
        payload: Stage2Payload,
        batchId: String,
        modelId: String,
        quality: String,
    ): Extracted? {
        val analysisId = SpeechIdentity.analysisId(bookKey, sourceKey, text.chapterIndex, text.contentHash,
            SpeechAnalysisPipelineV4.RESOLVER_VERSION)
        val speakers = ObservationAssembly.buildLocalSpeakers(
            analysisId, payload.speakers,
        )
        val bound = SpeakerBinder.bind(
            ObservationAssembly.applyStage2(segments, payload.seqMap, directions),
            speakers,
            emptyMap(),
            payload.seqMap,
        )
        val mentions = ObservationAssembly.buildLocalMentions(
            analysisId, payload.mentions,
        )
        val evidence = ObservationAssembly.buildEvidence(analysisId, bookKey, payload.evidence)
        val contexts = ObservationAssembly.buildContextBySpeaker(text.paragraphs, bound, payload.seqMap, speakers)
        val snapshot = JSONObject().apply {
            put("quality", quality)
            put("directions", JSONObject(PlanACheckpoints.encodeDirections(directions)))
            put("speakers", packEntries(payload.speakers))
            put("mentions", packEntries(payload.mentions))
            put("contexts", JSONObject(contexts))
            text.cachedBody?.let {
                put("bodyUrl", it.bookUrl)
                put("bodyHash", it.hash)
            }
        }.toString()
        val now = System.currentTimeMillis()
        val older = raBuild.getBuild(bookKey, sourceKey, text.chapterIndex)
        val extractionBuild = RaChapterBuild(
            bookKey = bookKey,
            sourceKey = sourceKey,
            chapterIndex = text.chapterIndex,
            contentHash = text.contentHash,
            state = RaChapterState.EXTRACTED,
            analysisId = analysisId,
            failReason = "",
            createdAt = older?.createdAt ?: now,
            updatedAt = text.loadedAt,
        )
        val publication = raBuild.saveAnalysisBundle(
            analysis = RaAnalysis(
                id = analysisId,
                bookKey = bookKey,
                sourceKey = sourceKey,
                chapterIndex = text.chapterIndex,
                contentHash = text.contentHash,
                resolverVersion = SpeechAnalysisPipelineV4.RESOLVER_VERSION,
                status = RaAnalysisStatus.EXTRACTED,
                origin = RaAnalysisOrigin.BACKGROUND_BATCH,
                batchId = batchId,
                modelId = modelId,
                observationJson = snapshot,
                createdAt = now,
                updatedAt = now,
            ),
            segments = bound.map { segment ->
                segment.copy(
                    id = SpeechIdentity.segmentId(
                        analysisId,
                        segment.paragraphIndex,
                        segment.start,
                        segment.end,
                    ),
                    analysisId = analysisId,
                    bookKey = bookKey,
                    chapterIndex = text.chapterIndex,
                    createdAt = now,
                    updatedAt = now,
                )
            },
            localSpeakers = speakers,
            localMentions = mentions,
            evidence = evidence,
            build = extractionBuild,
            input = text.input,
        )
        if (publication != RaBuildPublication.PUBLISHED) return null
        return Extracted(text, analysisId, payload, mentions, evidence, contexts, batchId, extractionBuild, directions)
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

    private fun restoredEvidence(evidence: List<RaEvidence>): List<Stage2Evidence> {
        return evidence.map { row ->
            val parts = when (row.type) {
                RaEvidenceType.RELATION -> row.objectText.split('|', limit = 3)
                RaEvidenceType.VOICE_STATE -> listOf(row.objectText.substringBeforeLast('|'), row.objectText.substringAfterLast('|'))
                else -> emptyList()
            }
            Stage2Evidence(
                type = row.type,
                subjectKey = row.subjectLocalId.removePrefix("${row.analysisId}#"),
                objectKey = row.objectLocalId.substringAfterLast('#').takeIf { it.isNotEmpty() }
                    ,
                objectText = parts.firstOrNull() ?: row.objectText,
                chapter = row.sourceChapter,
                paragraphIndex = row.paragraphIndex,
                start = row.start,
                end = row.end,
                quote = row.excerpt,
                detail = parts.getOrNull(1).orEmpty(),
                scope = row.scope,
                verified = row.verified,
                kind = row.observationKind,
                locator = row.locator,
                support = row.support,
                assertion = row.assertion,
                anchorsJson = row.anchorsJson,
            )
        }
    }

    // ---------------- 批内收敛 ----------------

    private val resolutionLocks = ConcurrentHashMap<String, Mutex>()

    private suspend fun converge(
        bookKey: String,
        extracted: List<Extracted>,
        priority: AiPriority,
        onChapterReady: (suspend (Int, Boolean) -> Unit)?,
        control: AiRequestControl?,
        fence: AnalysisDispatchFence?,
    ): Convergence {
        val locked = ArrayList<Mutex>()
        try {
            // 同响应的不同章节分次收敛时，也要先看到上一次提交的身份锚点。
            extracted.map { it.batchId?.let { batchId -> "batch:$batchId" } ?: it.analysisId }
                .distinct().sorted().forEach { id ->
                val mutex = resolutionLocks.getOrPut(id) { Mutex() }
                mutex.lock()
                locked.add(mutex)
            }
            val ready = ArrayList<Int>()
            val pending = extracted.filter { item ->
                val input = item.text.input
                if (input != null && (!raBuild.canUseGeneration(bookKey, item.text.chapterIndex, input.generation) ||
                        !input.matchesContent())
                ) return@filter false
                val current = raBuild.getBuild(bookKey, item.build.sourceKey, item.text.chapterIndex)
                if (current?.analysisId != item.analysisId || current.contentHash != item.text.contentHash) {
                    return@filter false
                }
                if (current.state == RaChapterState.IDENTITY_READY) ready.add(item.text.chapterIndex)
                current == item.build && current.state == RaChapterState.EXTRACTED
            }
            // Resolve successive response runs in reading order. Each run can use verified aliases
            // committed by the previous one, while B keys still belong only to their own response.
            val runs = ArrayList<MutableList<Extracted>>()
            for (item in pending.sortedBy { it.text.chapterIndex }) {
                val last = runs.lastOrNull()
                if (last != null && item.batchId != null && item.batchId == last.last().batchId) {
                    last.add(item)
                } else {
                    runs.add(arrayListOf(item))
                }
            }
            val uncommitted = ArrayList<Int>()
            // 章节短标只在事务外查一次：Room 挂起事务内不允许切线程调阻塞 DAO。
            val chapterLabels = if (extracted.any { it.batchId != null }) {
                catalog.chapterShortLabelsByBookKey(bookKey)
            } else {
                emptyMap()
            }
            for (run in runs) {
                currentCoroutineContext().ensureActive()
                val result = convergeLocked(bookKey, run, priority, chapterLabels, onChapterReady, control, fence)
                ready.addAll(result.ready)
                uncommitted.addAll(result.extracted)
            }
            return Convergence(ready.distinct().sorted(), uncommitted)
        } finally {
            withContext(NonCancellable) { locked.asReversed().forEach { it.unlock() } }
        }
    }

    private suspend fun convergeLocked(
        bookKey: String,
        extracted: List<Extracted>,
        priority: AiPriority,
        chapterLabels: Map<Int, String>,
        onChapterReady: (suspend (Int, Boolean) -> Unit)?,
        control: AiRequestControl?,
        fence: AnalysisDispatchFence?,
    ): Convergence {
        if (extracted.isEmpty()) return Convergence()
        val sourceKey = extracted.first().build.sourceKey
        val targets = extracted.mapNotNull { item ->
            val analysis = raBuild.analysisById(item.analysisId) ?: return@mapNotNull null
            RaIdentityCommit(
                analysis.copy(status = RaAnalysisStatus.RESOLVED, updatedAt = System.currentTimeMillis()),
                item.build.copy(state = RaChapterState.IDENTITY_READY, failReason = ""),
                expectedExtraction = item.build,
                input = item.text.input,
            )
        }
        val itemsById = extracted.associateBy { it.analysisId }
        val context = AiSchedulerContext(
            kind = AiTaskKind.RESOLVE,
            priority = priority,
            bookKey = bookKey,
            chapters = extracted.map { it.text.chapterIndex },
            preemptible = !priority.foreground,
            control = control,
            sourceKey = sourceKey, fence = fence,
        )
        val ready = try {
            val prepared = mergeExtractedSpeakers(bookKey, extracted)
            val answers = resolver.prepareBatch(
                bookKey, convergenceInputs(bookKey, sourceKey, prepared, chapterLabels), context,
            )
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val committed = raBuild.commitIdentity(targets) { eligible ->
                    if (eligible.isEmpty()) return@commitIdentity emptyList()
                    val active = mergeExtractedSpeakers(bookKey, eligible.map { itemsById.getValue(it.analysis.id) })
                    val activeById = active.associateBy { it.analysisId }
                    // 按事务内仍有效的观察包和锚点收敛，部分失效的章不会贡献别名或证据。
                    val inputs = convergenceInputs(bookKey, sourceKey, active, chapterLabels)
                    val resolutions = resolver.applyBatch(bookKey, inputs, answers)
                    val speakersByChapter = inputs.filter { it.publish }.associate { input ->
                        input.chapterIndex to input.speakers.map { speaker ->
                            val resolution = resolutions.getValue(speaker.id)
                            speaker.copy(characterId = resolution.characterId, resolution = resolution.resolution)
                        }
                    }
                    val revisedChapters = inputs.filterNot { it.publish }.mapNotNull { input ->
                        val revised = input.speakers.mapNotNull speaker@{ speaker ->
                            if (speaker.resolution != RaResolution.BATCH_LINKED) return@speaker null
                            val next = resolutions[speaker.id] ?: return@speaker null
                            if (next.characterId == speaker.characterId && next.resolution == speaker.resolution) return@speaker null
                            speaker.copy(characterId = next.characterId, resolution = next.resolution)
                        }
                        if (revised.isEmpty()) null else input to revised
                    }
                    val assigned = speakersByChapter.values.flatten() + revisedChapters.flatMap { it.second }
                    val characterIds = assigned.mapNotNullTo(LinkedHashSet()) { it.characterId }
                    casting.ensureDefaultProfiles(bookKey, characterIds.mapNotNull { raCharacters.character(it) }, "后台")
                    for (target in eligible) {
                        val item = activeById.getValue(target.analysis.id)
                        val speakers = speakersByChapter.getValue(item.text.chapterIndex)
                        val keyToCharacter = speakers.associate { it.localKey to requireNotNull(it.characterId) }
                        val segments = SpeakerBinder.bind(raBuild.segments(item.analysisId), speakers, keyToCharacter,
                            item.payload.seqMap)
                        check(segments.none { it.roleType != SpeechRoleType.Narrator &&
                            (it.seq <= 0 || it.localSpeakerId == null || it.characterId == null) })
                        val mentions = item.mentions.map { mention ->
                            val resolution = resolutions[mention.id] ?: return@map mention
                            mention.copy(characterId = resolution.characterId, resolution = resolution.resolution)
                        }
                        val analysis = if (item === itemsById[item.analysisId]) target.analysis else {
                            val snapshot = JSONObject(target.analysis.observationJson)
                                .put("speakers", packEntries(item.payload.speakers))
                                .put("contexts", JSONObject(item.contextBySpeaker))
                            target.analysis.copy(observationJson = snapshot.toString())
                        }
                        val (attributes, relations) = ObservationAssembly.collectObservations(
                            bookKey, item.text.chapterIndex, item.payload.speakers,
                            keyToCharacter + mentions.mapNotNull { mention ->
                                mention.characterId?.let { mention.localKey to it }
                            }.toMap(), item.evidence, batchAnalysisId = item.analysisId,
                            mentions = item.payload.mentions,
                        )
                        val publication = raBuild.saveAnalysisBundle(
                            analysis = analysis,
                            segments = segments, localSpeakers = speakers, localMentions = mentions, evidence = item.evidence,
                            build = target.build, attributes = attributes, relations = relations,
                            expectedExtraction = target.expectedExtraction,
                            input = target.input,
                        )
                        check(publication == RaBuildPublication.PUBLISHED)
                        pipeline.publishLinePerformance(
                            analysis = analysis, segments = raBuild.segments(analysis.id), directions = item.directions,
                        )
                    }
                    val generation = active.minOf { requireNotNull(it.text.input).generation }
                    for ((input, revised) in revisedChapters) {
                        val analysis = requireNotNull(raBuild.analysisById(revised.first().analysisId))
                        val replacementById = revised.associateBy { it.id }
                        val keyToCharacter = input.speakers.mapNotNull { speaker ->
                            val replacement = replacementById[speaker.id]
                            if (replacement != null) speaker.characterId?.let(characterIds::add)
                            (replacement?.characterId ?: speaker.characterId)?.let { speaker.localKey to it }
                        }.toMap()
                        val (attributes, relations) = ObservationAssembly.collectObservations(
                            bookKey, input.chapterIndex, restoredEntries(JSONObject(analysis.observationJson), "speakers"),
                            keyToCharacter, input.evidence, batchAnalysisId = analysis.id,
                        )
                        raBuild.reviseBatchIdentity(analysis, generation, revised, attributes, relations)
                    }
                    characterIds.forEach { raCharacters.recomputeAppearance(it) }
                    eligible.map { it.build.chapterIndex }
                }
                // 等提交确认后才通知与扣额，Room 回滚不会发出 READY。
                committed.forEach { onChapterReady?.invoke(it, true) }
                committed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.putAnalysis("【V4·后台·收敛】失败：${e.localizedMessage}，章节保留 EXTRACTED", e)
            return Convergence(extracted = extracted.map { it.text.chapterIndex })
        }
        AppLog.putAnalysis("【V4·后台·收敛】完成：${ready.size} 章 → IDENTITY_READY")
        return Convergence(ready, extracted.map { it.text.chapterIndex }.filterNot { it in ready })
    }

    /** Extraction preserves the model keys so a user constraint saved before convergence still applies. */
    private suspend fun mergeExtractedSpeakers(bookKey: String, items: List<Extracted>): List<Extracted> {
        val guard = resolver.chapterMergeGuard(bookKey)
        return items.map { item ->
            val payload = item.payload.mergeSpeakers(guard)
            if (payload === item.payload) return@map item
            val keys = payload.speakers.mapTo(HashSet()) { it.key }
            item.copy(
                payload = payload,
                evidence = ObservationAssembly.buildEvidence(item.analysisId, bookKey, payload.evidence),
                contextBySpeaker = item.contextBySpeaker.filterKeys { it in keys },
            )
        }
    }

    private suspend fun convergenceInputs(
        bookKey: String,
        sourceKey: String,
        extracted: List<Extracted>,
        chapterLabels: Map<Int, String>,
    ): List<IdentityResolver.BatchChapterInput> {
        val scopes = extracted.mapNotNull { it.batchId }.toSet()
        val pendingChapters = extracted.mapTo(HashSet()) { it.text.chapterIndex }
        val generation = extracted.minOf { requireNotNull(it.text.input).generation }
        val context = raBuild.currentBatchAnalyses(bookKey, sourceKey, scopes, pendingChapters, generation)
            .filter { it.resolverVersion == SpeechAnalysisPipelineV4.RESOLVER_VERSION }
        return extracted.map { item ->
            val original = raBuild.localSpeakers(item.analysisId)
            val speakers = if (original.size == item.payload.speakers.size) original else {
                ObservationAssembly.buildLocalSpeakers(item.analysisId, item.payload.speakers)
            }
            IdentityResolver.BatchChapterInput(
                chapterIndex = item.text.chapterIndex,
                chapterLabel = item.text.chapterLabel,
                speakers = speakers,
                evidence = item.evidence,
                contextBySpeaker = item.contextBySpeaker,
                batchId = item.batchId,
                mentions = item.mentions,
            )
        } + context.map { analysis ->
            IdentityResolver.BatchChapterInput(
                analysis.chapterIndex,
                chapterLabels[analysis.chapterIndex] ?: ChapterLabels.of(null, analysis.chapterIndex),
                raBuild.localSpeakers(analysis.id),
                raBuild.evidence(analysis.id), batchId = analysis.batchId, publish = false,
            )
        }
    }
}
