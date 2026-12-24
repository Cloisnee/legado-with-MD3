package io.legado.app.help.readaloud.cardfirst

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.readaloud.RaCardVersionEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.CardCheckpoint
import io.legado.app.data.repository.ChapterCardRepository
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ScriptPublication
import io.legado.app.domain.gateway.GenericNameClassifier
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardAliasProjection
import io.legado.app.domain.model.readaloud.cards.ClosedScriptLine
import io.legado.app.domain.model.readaloud.cards.MatchDecision
import io.legado.app.domain.model.readaloud.cards.NewCard
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AiTaskKind
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.ValidateOutcome
import io.legado.app.help.readaloud.cardfirst.ChapterSlicer
import io.legado.app.help.readaloud.cardfirst.ChapterSlice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 唯一业务编排：ensureCards（S1→必要S2）与 ensureScript（S3闭集）。
 * 卡与剧本两个就绪态分离；CARDS_READY 绝不冒充可播。
 * 网络调用之间只持断点，Room 事务只做最终重验和短原子写。
 */
class CardFirstPipeline(
    private val cards: CharacterCardRepository,
    private val chapterCards: ChapterCardRepository,
    private val config: AnalysisConfigStore,
    private val aiModels: AiModelRepository,
    private val ai: AiSpeechClient,
    private val catalog: ReadAloudCatalogRepository,
    private val voiceCasting: CardVoiceCasting,
    private val planA: RaPlanARepository,
    private val raBuild: RaBuildGateway,
    private val owners: CardBuildOwners,
    private val genericNameClassifier: GenericNameClassifier,
    private val portraits: io.legado.app.help.readaloud.visual.PortraitVisualService,
) {

    companion object {
        const val RESOLVER_VERSION = "cards_v1.0"
        const val PROTOCOL = "character-cards-v2"
        const val STAGE_CARDS_DRAFT = "CARDS_DRAFT"
        const val STAGE_CARDS_MATCHED = "CARDS_MATCHED"
        const val STAGE_SCRIPT_DRAFT = "SCRIPT_DRAFT"
    }

    private suspend fun notifyPortraits(input: ChapterCardInput, scriptReady: Boolean) {
        try {
            portraits.onPublished(input.bookKey, input.sourceKey, input.chapterIndex, scriptReady)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            AppLog.putAudioVisual("【视听·面部演进·第${input.chapterIndex + 1}章】失败：${failure.javaClass.simpleName}")
        }
    }

    // ---------------- ensureCards ----------------

    suspend fun ensureCards(input: ChapterCardInput, priority: AiPriority): CardsOutcome =
        owners.cards(ownerKey(input), priority.foreground) { control ->
            buildCards(input.copy(control = control), priority)
        }

    private suspend fun buildCards(input: ChapterCardInput, priority: AiPriority): CardsOutcome =
        withContext(Dispatchers.IO) {
            if (!input.matchesContent()) return@withContext CardsOutcome.Stale
            if (!input.rebuildCards) chapterCards.reusePublishedSource(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash, input.generation,
            ) { input.matchesContent() }
            val existing = chapterCards.chapterCards(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
            )
            if (existing != null && !input.rebuildCards) return@withContext CardsOutcome.Ready(existing, fromCache = true)
            val previousRow = chapterCards.publishedRow(input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash)
            val replacing = input.rebuildCards || previousRow?.status == "STALE"
            val cfg = config.load()
            val slices = ChapterSlicer.slice(input.paragraphs)
            val label = runCatching { catalog.chapterShortLabel(input.bookUrl, input.chapterIndex) }
                .getOrDefault(input.chapterLabel.ifBlank { "第${input.chapterIndex + 1}章" })
            val requestKey = requestKey("cards", input)
            if (slices.isEmpty()) {
                val emptyPlan = CardPublicationPlan(
                    cards = emptyList(), links = emptyList(), redirects = emptyList(),
                    chapterInternalIds = emptyList(), tempMappings = emptyList(),
                )
                val ok = chapterCards.publishCards(
                    plan = emptyPlan, bookKey = input.bookKey, sourceKey = input.sourceKey,
                    chapterIndex = input.chapterIndex, contentHash = input.contentHash,
                    requestKey = requestKey, s1Fingerprint = "empty", s2Fingerprint = "empty",
                    checkpoint = null, generation = input.generation, replaceExisting = replacing, guard = {
                        input.matchesContent() && raBuild.canUseGeneration(
                            input.bookKey, input.chapterIndex, input.generation,
                        )
                    },
                )
                return@withContext if (ok) {
                    val row = chapterCards.chapterCards(
                        input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                    )
                    if (row != null) CardsOutcome.Ready(row) else CardsOutcome.Failed("空章发布失败")
                } else {
                    CardsOutcome.Stale
                }
            }

            val stage1 = aiModels.queueRefs("stage1")
            if (stage1.isEmpty()) {
                return@withContext CardsOutcome.WaitingForModel("阶段1·人物建卡与修订 未配置模型")
            }
            val corpus = cards.historyCorpus(input.bookKey, input.chapterIndex)
            val officialByInternal = corpus.associate { it.internalId to it.cardId }
            val internalByOfficial = corpus.associate { it.cardId to it.internalId }
            val selected = HistoryCardSelector.select(
                cards = corpus,
                chapterBody = input.paragraphs.joinToString("\n") { it.text },
                chapterIndex = input.chapterIndex,
                settings = HistoryWindowSettings(
                    coreChapters = cfg.coreHistoryChapters,
                    coreMaxCards = cfg.coreHistoryMaxCards,
                    passerbyChapters = cfg.passerbyHistoryChapters,
                    passerbyMaxCards = cfg.passerbyHistoryMaxCards,
                ),
                seed = seed(input, cfg),
            )
            val inWindowOfficialByInternal = selected.all.associate { it.internalId to it.cardId }
            val inWindowOfficialIds = inWindowOfficialByInternal.values.toSet()
            val historyJson = kotlinx.serialization.json.buildJsonArray {
                selected.all.forEach { view ->
                    add(
                        CardPromptProjector.historyCard(
                            card = view.promptCard(),
                            beforeChapter = input.chapterIndex,
                            officialOf = { internal -> inWindowOfficialByInternal[internal] },
                            inWindowOfficialIds = inWindowOfficialIds,
                        ),
                    )
                }
            }
            val userConstraints = buildUserConstraints(input.bookKey)
            val selectedIds = selected.all.mapTo(HashSet()) { it.internalId }
            val constraints = userConstraints.filter { it.internalId in selectedIds }.map { snapshot ->
                CardPromptBuilder.Constraint(
                    cardId = snapshot.cardId,
                    lockedFields = snapshot.lockedValues.keys.toList() + if (snapshot.voiceLocked) listOf("voice") else emptyList(),
                    cannotMergeWith = snapshot.cannotMergeWith.toList(),
                )
            }
            val prev = CardPromptBuilder.freezeContext(input.prevText, cfg.prevLimit, true)
            val next = CardPromptBuilder.freezeContext(input.nextText, cfg.nextLimit, false)
            val user = CardPromptBuilder.s1User(
                chapter = label,
                sliceCount = slices.size,
                historyCards = historyJson,
                constraints = constraints,
                slices = slices,
                prev = prev,
                next = next,
            )
            val historyIds = selected.all.map { it.cardId }
            val s1Fingerprint = sha256(
                listOf(
                    PROTOCOL, CardPrompts.SCHEMA_VERSION, ChapterSlicer.VERSION, input.contentHash,
                    sha256(prev), sha256(next),
                    cfg.stage1Prompt.ifBlank { CardPrompts.DEFAULT_S1 },
                    cfg.coreHistoryChapters, cfg.coreHistoryMaxCards,
                    cfg.passerbyHistoryChapters, cfg.passerbyHistoryMaxCards,
                    sha256(historyJson.toString()),
                    userConstraints.joinToString(";") { constraint ->
                        listOf(constraint.cardId, constraint.expectedCardRevision,
                            constraint.overrides.sortedBy { it.fieldKey }.joinToString(",") {
                                "${it.fieldKey}:${it.revision}:${it.locked}:${it.deleted}:${sha256(it.value)}"
                            }, constraint.voiceRevision, constraint.voiceLocked, constraint.voiceTag,
                            constraint.lockedValues.toSortedMap(), constraint.cannotMergeWith.sorted()).joinToString("|")
                    },
                    stage1.joinToString(",") { it.model.id + ":" + it.model.effectiveThinkingMode },
                ).joinToString("|"),
            )

            val savedDraft = if (input.rebuildCards) null else chapterCards.checkpoint(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                STAGE_CARDS_DRAFT, input.generation,
            )?.takeIf { it.inputFingerprint == s1Fingerprint }?.payloadJson?.let { decodeS1Draft(it, slices, selected.all) }

            var draft = savedDraft
            if (draft == null) {
                var modelUsed = ""
                val validated = ai.completeValidated(
                    refs = stage1,
                    system = cfg.stage1Prompt.ifBlank { CardPrompts.DEFAULT_S1 },
                    promptFactory = { failHint ->
                        if (failHint.isBlank()) user else "$user\n\n【上次结构错误】$failHint"
                    },
                    logTag = "S1·$label",
                    logSuccess = false,
                    context = AiSchedulerContext(
                        kind = AiTaskKind.STAGE1,
                        priority = priority,
                        bookKey = input.bookKey,
                        chapters = listOf(input.chapterIndex),
                        preemptible = priority.level >= AiPriority.P2_PRELOAD.level,
                        sourceKey = input.sourceKey,
                        control = input.control, fence = input.fence, canDispatch = input.canDispatch,
                    ),
                    onModelUsed = { modelUsed = it },
                    validate = { raw ->
                        try {
                            ValidateOutcome(
                                CardExtractionContract.decodeChapter(raw, slices, selected.all), "",
                            )
                        } catch (e: CardContractException) {
                            ValidateOutcome(null, e.message.orEmpty().take(300))
                        }
                    },
                ) ?: return@withContext CardsOutcome.WaitingForModel("阶段1请求失败（模型队列耗尽或校验未通过）")
                draft = S1Draft(
                    extraction = validated.extraction,
                    raw = CardExtractionContract.encode(validated.extraction),
                    modelId = modelUsed,
                    fingerprint = s1Fingerprint,
                    aliasDropped = validated.aliasDropped,
                    blankFactsDropped = validated.blankFactsDropped,
                )
                chapterCards.saveCheckpoint(
                    input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                    CardCheckpoint(
                        stage = STAGE_CARDS_DRAFT,
                        fingerprint = s1Fingerprint,
                        payloadJson = encodeS1Draft(draft, slices.size, historyIds),
                        modelId = modelUsed,
                    ),
                    input.generation,
                )
            }
            val extraction = draft.extraction

            val revisionUpdates = extraction.revisions.count {
                it.baseUpdates != null || it.detailUpdates.totalCount > 0 ||
                    it.relationAdds.isNotEmpty() || it.relationRemoves.isNotEmpty() || it.event != null ||
                    it.summary != null || it.doubtUpdates.isNotEmpty() || it.linkedCardAdds.isNotEmpty() ||
                    it.linkedCardRemoves.isNotEmpty() || it.voiceFrom != null || it.mergeInto != null
            }
            AppLog.putAnalysis(
                "【S1·$label】建卡完成：复用 ${extraction.revisions.size}、新卡草稿 ${extraction.newCards.size}、修订 $revisionUpdates",
            )

            // ---- S2 ----
            val decisions = LinkedHashMap<String, MatchDecision>()
            val groups = ArrayList<CardPromptBuilder.S2Group>()
            val groupExpectations = ArrayList<S2GroupExpectation>()
            val skipReasons = ArrayList<String>()
            var s2Fingerprint = ""
            var s2ModelId = "local-skip"
            val links = cards.linksOfBook(input.bookKey).map { it.lowCardId to it.highCardId }
            val excludedBase = selected.all.mapTo(HashSet()) { it.internalId }
            extraction.newCards.forEach { card ->
                if (CandidateRetriever.shouldSkip(card, genericNameClassifier)) {
                    decisions[card.tempId] = localA(card, "纯泛称路人且细节不足、无疑点，本地跳过")
                    skipReasons.add("${card.tempId}:路人跳过")
                    return@forEach
                }
                val linkedExcluded = card.linkedCards.mapNotNull { internalByOfficial[it.id] }.toSet()
                val group = CandidateRetriever.retrieve(
                    tempCards = listOf(card),
                    corpus = corpus,
                    links = links,
                    excludedIds = excludedBase + linkedExcluded,
                    limit = cfg.compareCandidateCount,
                    genericNameClassifier = genericNameClassifier,
                )[card.tempId]
                if (group == null || group.candidates.isEmpty()) {
                    decisions[card.tempId] = localA(
                        card,
                        if (card.doubts.isEmpty()) "无历史候选，本地新卡" else "无疑点候选可比较，保留疑点本地新卡",
                    )
                    skipReasons.add("${card.tempId}:无候选")
                    return@forEach
                }
                if (group.meaningfulMax == 0 && card.doubts.isEmpty()) {
                    decisions[card.tempId] = localA(card, "五通道零相关且无疑点，本地新卡")
                    skipReasons.add("${card.tempId}:零相关")
                    return@forEach
                }
                groups.add(
                    CardPromptBuilder.S2Group(
                        tempId = card.tempId,
                        tempCard = CardPromptProjector.tempCard(card),
                        candidates = group.candidates.map { candidate ->
                            CardPromptProjector.candidate(
                                candidate.promptCard(), input.chapterIndex,
                                { internal -> officialByInternal[internal] },
                            )
                        },
                    ),
                )
                groupExpectations.add(S2GroupExpectation(card.tempId, group.candidateIds))
            }

            if (groups.isNotEmpty()) {
                val stage2 = aiModels.queueRefs("stage2")
                if (stage2.isEmpty()) {
                    return@withContext CardsOutcome.WaitingForModel("阶段2·历史人物卡比对 未配置模型")
                }
                s2Fingerprint = sha256(
                    listOf(
                        s1Fingerprint, "S2", ChapterSlicer.VERSION, input.contentHash,
                        cfg.stage2Prompt.ifBlank { CardPrompts.DEFAULT_S2 },
                        cfg.compareCandidateCount,
                        sha256(CardPromptBuilder.s2User(label, groups)),
                        stage2.joinToString(",") { it.model.id },
                    ).joinToString("|"),
                )
                val savedMatch = if (input.rebuildCards) null else chapterCards.checkpoint(
                    input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                    STAGE_CARDS_MATCHED, input.generation,
                )?.takeIf { it.inputFingerprint == s2Fingerprint }?.payloadJson?.let(::decodeS2Draft)
                var matched = savedMatch
                if (matched == null) {
                    val userS2 = CardPromptBuilder.s2User(label, groups)
                    var modelUsed = ""
                    val result = ai.completeValidated(
                        refs = stage2,
                        system = cfg.stage2Prompt.ifBlank { CardPrompts.DEFAULT_S2 },
                        promptFactory = { failHint ->
                            if (failHint.isBlank()) userS2 else "$userS2\n\n【上次结构错误】$failHint"
                        },
                        logTag = "S2·$label",
                        logSuccess = false,
                        context = AiSchedulerContext(
                            kind = AiTaskKind.STAGE2,
                            priority = priority,
                            bookKey = input.bookKey,
                            chapters = listOf(input.chapterIndex),
                            preemptible = priority.level >= AiPriority.P2_PRELOAD.level,
                            sourceKey = input.sourceKey,
                        control = input.control, fence = input.fence, canDispatch = input.canDispatch,
                        ),
                        onModelUsed = { modelUsed = it },
                        validate = { raw ->
                            try {
                                ValidateOutcome(
                                    HistoryMatchContract.decode(
                                        raw, groupExpectations,
                                    ),
                                    "",
                                )
                            } catch (e: CardContractException) {
                                ValidateOutcome(null, e.message.orEmpty().take(300))
                            }
                        },
                    ) ?: return@withContext CardsOutcome.WaitingForModel("阶段2请求失败（S1草稿已保留）")
                    matched = S2Draft(
                        decisions = result.results.associateBy { it.tempId },
                        fingerprint = s2Fingerprint,
                        modelId = modelUsed,
                        skippedLocalA = skipReasons.toSet(),
                    )
                    chapterCards.saveCheckpoint(
                        input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                        CardCheckpoint(
                            stage = STAGE_CARDS_MATCHED,
                            fingerprint = s2Fingerprint,
                            payloadJson = encodeS2Draft(matched),
                            modelId = modelUsed,
                        ),
                        input.generation,
                    )
                }
                s2ModelId = matched.modelId.ifBlank { "local-skip" }
                matched.decisions.forEach { (tempId, decision) -> decisions[tempId] = decision }
            }
            if (s2Fingerprint.isBlank()) {
                s2Fingerprint = sha256(
                    listOf(
                        s1Fingerprint, "S2-local", cfg.compareCandidateCount,
                        decisions.values.sortedBy { it.tempId }.joinToString(";") {
                            "${it.tempId}:${it.decision}:${it.targetId}"
                        },
                    ).joinToString("|"),
                )
            }

            // ---- 发布 ----
            val planner = CardPublicationPlanner(
                bookKey = input.bookKey,
                sourceKey = input.sourceKey,
                chapterIndex = input.chapterIndex,
                contentHash = input.contentHash,
                chapterLabel = label,
            )
            val historyByOfficial = corpus.associateBy { it.cardId }
            val historyByInternal = corpus.associateBy { it.internalId }
            val publication = try {
                planner.plan(
                    extraction = extraction,
                    decisions = decisions,
                    historyByOfficial = historyByOfficial,
                    historyByInternal = historyByInternal,
                    nextCardNumber = chapterCards.nextCardNumber(input.bookKey),
                    requestKey = requestKey,
                    userConstraints = userConstraints,
                    previousMappings = previousRow?.tempMapJson?.let { raw ->
                        val map = JSONObject(raw)
                        map.keys().asSequence().associateWith { tempId ->
                            val value = map.getJSONObject(tempId)
                            TempMapping(tempId, value.getString("internalId"), value.getString("cardId"), value.optString("decision", "A"))
                        }
                    }.orEmpty(),
                )
            } catch (e: CardContractException) {
                return@withContext CardsOutcome.Failed("发布计划被拒：${e.message}")
            }
            val ok = chapterCards.publishCards(
                plan = publication,
                replaceExisting = replacing,
                bookKey = input.bookKey,
                sourceKey = input.sourceKey,
                chapterIndex = input.chapterIndex,
                contentHash = input.contentHash,
                requestKey = requestKey,
                s1Fingerprint = s1Fingerprint,
                s2Fingerprint = s2Fingerprint,
                slices = slices,
                checkpoint = CardCheckpoint(
                    stage = STAGE_CARDS_MATCHED,
                    fingerprint = s2Fingerprint,
                    payloadJson = encodeS2Draft(
                        S2Draft(decisions, s2Fingerprint, s2ModelId, skipReasons.toSet()),
                    ),
                    modelId = s2ModelId,
                ),
                modelId = "S1:${draft.modelId};S2:$s2ModelId",
                generation = input.generation,
                guard = {
                    input.matchesContent() && raBuild.canUseGeneration(
                        input.bookKey, input.chapterIndex, input.generation,
                    )
                },
            )
            if (!ok) return@withContext CardsOutcome.Stale
            voiceCasting.preheat(input.bookKey, publication.cards.filter { it.document.chapterPresence.isNotEmpty() }.map { it.internalId }, input.generation)
            notifyPortraits(input, scriptReady = false)
            val row = chapterCards.chapterCards(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
            ) ?: return@withContext CardsOutcome.Failed("CARDS_READY 读取失败")
            if (extraction.newCards.isNotEmpty()) {
                val requestedDecisions = groupExpectations.mapNotNull { decisions[it.tempId]?.decision }
                val aCnt = requestedDecisions.count { it == "A" }
                val bCnt = requestedDecisions.count { it == "B" }
                val cCnt = requestedDecisions.count { it == "C" }
                AppLog.putAnalysis(
                    "【S2·$label】比对完成：请求 ${groups.size} 组（A $aCnt/B $bCnt/C $cCnt）、跳过 ${skipReasons.size}",
                )
            }
            recordDiagnostic(
                requestId = requestKey,
                bookKey = input.bookKey,
                chapterIndex = input.chapterIndex,
                stage = "S1",
                modelId = draft.modelId,
                promptHash = sha256(cfg.stage1Prompt.ifBlank { CardPrompts.DEFAULT_S1 }),
                customPrompt = cfg.stage1Prompt.isNotBlank(),
                cardIds = historyIds,
                summary = "rev=${extraction.revisions.size},new=${extraction.newCards.size},skip=${skipReasons.size}",
                outcome = "CARDS_READY",
            )
            if (extraction.newCards.isNotEmpty()) {
                recordDiagnostic(
                    requestId = requestKey,
                    bookKey = input.bookKey,
                    chapterIndex = input.chapterIndex,
                    stage = "S2",
                    modelId = s2ModelId,
                    promptHash = sha256(cfg.stage2Prompt.ifBlank { CardPrompts.DEFAULT_S2 }),
                    customPrompt = cfg.stage2Prompt.isNotBlank(),
                    cardIds = groupExpectations.flatMap { it.candidateIds }.distinct(),
                    summary = "groups=${groups.size},skip=${skipReasons.size}",
                    outcome = "CARDS_READY",
                )
            }
            CardsOutcome.Ready(row)
        }

    // ---------------- ensureScript ----------------

    suspend fun ensureScript(input: ChapterCardInput, priority: AiPriority): ScriptOutcome =
        owners.script(ownerKey(input), priority.foreground) { control ->
            buildScript(input.copy(control = control), priority)
        }

    private suspend fun buildScript(input: ChapterCardInput, priority: AiPriority): ScriptOutcome =
        withContext(Dispatchers.IO) {
            if (!input.matchesContent()) return@withContext ScriptOutcome.Stale
            var cardsRow = chapterCards.chapterCards(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
            )
            if (cardsRow == null || input.rebuildCards) {
                when (val outcome = ensureCards(input, priority)) {
                    is CardsOutcome.Ready -> cardsRow = outcome.chapterCards
                    is CardsOutcome.WaitingForModel -> return@withContext ScriptOutcome.WaitingForModel(outcome.reason)
                    is CardsOutcome.Failed -> return@withContext ScriptOutcome.Failed(outcome.reason)
                    CardsOutcome.Cancelled -> return@withContext ScriptOutcome.Cancelled
                    CardsOutcome.Stale -> return@withContext ScriptOutcome.Stale
                }
            }
            val row = cardsRow
            val published = chapterCards.build(input.bookKey, input.sourceKey, input.chapterIndex)
            if (!input.rebuildScript && !input.rebuildCards && published?.state == "SCRIPT_READY" && published.contentHash == input.contentHash) {
                return@withContext ScriptOutcome.Ready(chapterCards.scripts(published.analysisId.orEmpty()).size, fromCache = true)
            }
            val cfg = config.load()
            val slices = ChapterSlicer.slice(input.paragraphs)
            val label = runCatching { catalog.chapterShortLabel(input.bookUrl, input.chapterIndex) }
                .getOrDefault(input.chapterLabel)
            val analysisId = SpeechIdentity.analysisId(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash, RESOLVER_VERSION,
            )
            val requestKey = requestKey("script", input)

            if (slices.isEmpty()) {
                val publication = ScriptPublication(
                    bookKey = input.bookKey,
                    sourceKey = input.sourceKey,
                    chapterIndex = input.chapterIndex,
                    contentHash = input.contentHash,
                    chapterLabel = label,
                    analysisId = analysisId,
                    slices = emptyList(),
                    segments = emptyList(),
                    directionLines = emptyList(),
                    origin = origin(priority),
                    modelId = "",
                    replaceExisting = input.rebuildScript || input.rebuildCards,
                    expectedCardBuildId = row.cardBuildId,
                )
                val ok = chapterCards.publishScript(
                    publication, requestKey, input.generation,
                    guard = {
                        input.matchesContent() && raBuild.canUseGeneration(
                            input.bookKey, input.chapterIndex, input.generation,
                        )
                    },
                )
                if (ok) notifyPortraits(input, scriptReady = true)
                return@withContext if (ok) ScriptOutcome.Ready(0) else ScriptOutcome.Stale
            }

            val build = chapterCards.build(input.bookKey, input.sourceKey, input.chapterIndex)
            if (!input.rebuildScript && !input.rebuildCards && build?.state == "SCRIPT_READY" && build.contentHash == input.contentHash) {
                return@withContext ScriptOutcome.Ready(
                    chapterCards.scripts(build.analysisId.orEmpty()).size, fromCache = true,
                )
            }
            val stage3 = aiModels.queueRefs("stage3")
            if (stage3.isEmpty()) {
                return@withContext ScriptOutcome.WaitingForModel("阶段3·闭集话语归属 未配置模型")
            }

            val chapterIds = parseArray(row.cardIdsJson)
            val versions = cards.versionsForBuild(input.bookKey, row.cardBuildId)
                .filter { it.internalCardId in chapterIds }
                .associateBy { it.internalCardId }
            val cardViews = chapterIds.mapNotNull { internal ->
                val card = cards.card(internal) ?: return@mapNotNull null
                val version = versions[internal]
                val document = version?.let { cards.decode(it.cardDocumentJson) }
                    ?: cards.document(card)
                    ?: return@mapNotNull null
                CardPromptProjector.scriptCard(
                    cardId = card.cardId,
                    name = document.base.name.value,
                    roleType = document.base.roleType.value,
                    aliases = document.base.aliases.map { it.value },
                    gender = document.base.gender.value,
                    age = document.base.age.value,
                ) to (internal to (version ?: pseudoVersion(card.cardId, internal, document)))
            }
            if (cardViews.isEmpty() && slices.any { it.dialogue } && chapterCards.overrides(input.bookKey, input.chapterIndex).isEmpty()) {
                return@withContext ScriptOutcome.Failed("本章有对白，但没有可核实的发话人，请检查人物卡或重新建卡")
            }
            val cardsJson = kotlinx.serialization.json.buildJsonArray { cardViews.forEach { add(it.first) } }
            val officialToInternal = cardViews.associate { it.second.second.cardId to it.second.first }
            val validOfficialIds = officialToInternal.keys
            val uniqueNames = CardContractJson.uniqueNames(cardViews.map {
                val version = it.second.second
                version.displayName to version.cardId
            })
            val prev = CardPromptBuilder.freezeContext(input.prevText, cfg.prevLimit, true)
            val next = CardPromptBuilder.freezeContext(input.nextText, cfg.nextLimit, false)
            val user = CardPromptBuilder.s3User(label, slices.size, cardsJson, slices, prev, next)
            val versionsHash = cardViews.joinToString(";") {
                val version = it.second.second
                "${version.cardId}:${version.displayName}:${sha256(version.cardDocumentJson)}"
            }
            val fingerprint = sha256(
                listOf(
                    PROTOCOL, CardPrompts.SCHEMA_VERSION, ChapterSlicer.VERSION, input.contentHash,
                    sha256(prev), sha256(next),
                    cfg.stage3Prompt.ifBlank { CardPrompts.DEFAULT_S3 },
                    versionsHash,
                    stage3.joinToString(",") { it.model.id },
                ).joinToString("|"),
            )
            val savedScript = if (input.rebuildScript || input.rebuildCards) null else chapterCards.checkpoint(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                STAGE_SCRIPT_DRAFT, input.generation,
            )?.takeIf { it.inputFingerprint == fingerprint }?.payloadJson?.let(::decodeS3Draft)
            var script = savedScript
            if (script == null) {
                var modelUsed = ""
                val validated = ai.completeValidated(
                    refs = stage3,
                    system = cfg.stage3Prompt.ifBlank { CardPrompts.DEFAULT_S3 },
                    promptFactory = { failHint ->
                        if (failHint.isBlank()) user else "$user\n\n【上次结构错误】$failHint"
                    },
                    logTag = "S3·$label",
                    logSuccess = false,
                    context = AiSchedulerContext(
                        kind = AiTaskKind.STAGE3,
                        priority = priority,
                        bookKey = input.bookKey,
                        chapters = listOf(input.chapterIndex),
                        preemptible = priority.level >= AiPriority.P2_PRELOAD.level,
                        sourceKey = input.sourceKey,
                        control = input.control, fence = input.fence, canDispatch = input.canDispatch,
                    ),
                    onModelUsed = { modelUsed = it },
                    validate = { raw ->
                        try {
                            ValidateOutcome(ClosedScriptContract.decode(raw, slices.size, validOfficialIds, uniqueNames), "")
                        } catch (e: CardContractException) {
                            ValidateOutcome(null, e.message.orEmpty().take(300))
                        }
                    },
                ) ?: return@withContext ScriptOutcome.WaitingForModel("阶段3请求失败（CARDS_READY 已保留）")
                script = S3Draft(
                    lines = validated.lines,
                    fingerprint = fingerprint,
                    modelId = modelUsed,
                    softEmotion = validated.softEmotion,
                    softInstruction = validated.softInstruction,
                    droppedExtras = validated.droppedExtras,
                )
                chapterCards.saveCheckpoint(
                    input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                    CardCheckpoint(
                        stage = STAGE_SCRIPT_DRAFT,
                        fingerprint = fingerprint,
                        payloadJson = encodeS3Draft(script),
                        modelId = modelUsed,
                    ),
                    input.generation,
                )
            }
            val finalScript = script

            val segments = ArrayList<RaSegmentEntity>(slices.size)
            val emotionBySeq = HashMap<Int, String>()
            val instructionBySeq = HashMap<Int, String>()
            var seq = 0
            finalScript.lines.forEach { line ->
                val slice = slices.firstOrNull { it.sliceNo == line.sliceNo } ?: return@forEach
                val paragraph = input.paragraphs.firstOrNull { it.index == slice.paragraphIndex } ?: return@forEach
                if (line.cardId == null) {
                    segments.add(
                        segment(
                            analysisId, input, slice, paragraph,
                            roleType = SpeechRoleType.Narrator,
                            characterId = null,
                            seq = 0,
                            surfaceName = "",
                            source = SpeechResolutionSource.Ai,
                        ),
                    )
                } else {
                    seq++
                    val internal = officialToInternal[line.cardId] ?: return@forEach
                    val document = versions[internal]?.cardDocumentJson?.let(cards::decode)
                        ?: cards.card(internal)?.let { cards.document(it) }
                    emotionBySeq[seq] = line.emotion
                    instructionBySeq[seq] = line.instruction
                    segments.add(
                        segment(
                            analysisId, input, slice, paragraph,
                            roleType = SpeechRoleType.Character,
                            characterId = internal,
                            seq = seq,
                            surfaceName = document?.base?.name?.value.orEmpty(),
                            source = SpeechResolutionSource.Ai,
                        ),
                    )
                }
            }
            val overrides = chapterCards.overrides(input.bookKey, input.chapterIndex)
            val merged = CardSegmentMerger.merge(segments, emotionBySeq, instructionBySeq, overrides)
            val usedInternal = merged.mapNotNull { it.characterId }.distinct()
            val usedCards = usedInternal.mapNotNull { internal ->
                val card = cards.card(internal) ?: return@mapNotNull null
                val document = versions[internal]?.cardDocumentJson?.let(cards::decode)
                    ?: cards.document(card)
                    ?: return@mapNotNull null
                CardVoiceCasting.UsedCard(internal, document)
            }
            val bindings = voiceCasting.ensureBindings(input.bookKey, usedCards, label, input.generation)
                ?: return@withContext ScriptOutcome.Stale
            val lines = merged.mapNotNull { segment ->
                val cardId = segment.characterId ?: return@mapNotNull null
                if (segment.roleType != SpeechRoleType.Character.storageValue) return@mapNotNull null
                if (bindings[cardId] == null) return@mapNotNull null
                RaDirectionLineEntity(
                    planId = "",
                    segmentId = segment.id,
                    emotionTag = emotionBySeq[segment.seq].orEmpty(),
                    instruction = instructionBySeq[segment.seq].orEmpty(),
                )
            }
            val publication = ScriptPublication(
                bookKey = input.bookKey,
                sourceKey = input.sourceKey,
                chapterIndex = input.chapterIndex,
                contentHash = input.contentHash,
                chapterLabel = label,
                analysisId = analysisId,
                slices = slices,
                segments = merged,
                directionLines = lines,
                origin = origin(priority),
                modelId = finalScript.modelId,
                checkpoint = CardCheckpoint(
                    stage = STAGE_SCRIPT_DRAFT,
                    fingerprint = fingerprint,
                    payloadJson = encodeS3Draft(finalScript),
                    modelId = finalScript.modelId,
                ),
                resolverVersion = RESOLVER_VERSION,
                replaceExisting = input.rebuildScript || input.rebuildCards,
                expectedCardBuildId = row.cardBuildId,
            )
            val ok = chapterCards.publishScript(
                publication, requestKey, input.generation,
                guard = {
                    input.matchesContent() && raBuild.canUseGeneration(
                        input.bookKey, input.chapterIndex, input.generation,
                    )
                },
            )
            if (!ok) return@withContext ScriptOutcome.Stale
            notifyPortraits(input, scriptReady = true)
            val charLines = merged.count { it.roleType == SpeechRoleType.Character.storageValue }
            AppLog.putAnalysis(
                "【S3·$label】剧本完成：切片 ${slices.size}、人物台词 $charLines" +
                    "、软修情绪 ${finalScript.softEmotion}/指导 ${finalScript.softInstruction}",
            )
            recordDiagnostic(
                requestId = requestKey,
                bookKey = input.bookKey,
                chapterIndex = input.chapterIndex,
                stage = "S3",
                modelId = finalScript.modelId,
                promptHash = sha256(cfg.stage3Prompt.ifBlank { CardPrompts.DEFAULT_S3 }),
                customPrompt = cfg.stage3Prompt.isNotBlank(),
                cardIds = validOfficialIds.sorted(),
                summary = "slices=${slices.size},char=$charLines,softE=${finalScript.softEmotion},softI=${finalScript.softInstruction}",
                outcome = "SCRIPT_READY",
            )
            ScriptOutcome.Ready(merged.size)
        }

    // ---------------- 诊断 ----------------

    suspend fun missingCardModelReason(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
    ): String? {
        val build = chapterCards.build(bookKey, sourceKey, chapterIndex)
        return when {
            build?.state == "SCRIPT_READY" && build.contentHash == contentHash -> null
            build?.state == "CARDS_READY" || build?.state == "SCRIPT_BUILDING" -> {
                if (aiModels.queueRefs("stage3").isEmpty()) "阶段3·闭集话语归属 未配置模型" else null
            }
            else -> if (aiModels.queueRefs("stage1").isEmpty()) "阶段1·人物建卡与修订 未配置模型" else null
        }
    }

    fun quickLocalSegments(input: ChapterCardInput): List<RaSegmentEntity> {
        val analysisId = SpeechIdentity.analysisId(
            input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash, RESOLVER_VERSION,
        )
        val byIndex = input.paragraphs.associateBy { it.index }
        return ChapterSlicer.slice(input.paragraphs).map { slice ->
            val paragraph = byIndex.getValue(slice.paragraphIndex)
            segment(
                analysisId, input, slice, paragraph,
                roleType = if (slice.dialogue) SpeechRoleType.Character else SpeechRoleType.Narrator,
                characterId = null,
                seq = slice.sliceNo,
                surfaceName = "",
                source = SpeechResolutionSource.Fallback,
            )
        }
    }

    // ---------------- 内部 ----------------

    private suspend fun buildUserConstraints(
        bookKey: String,
    ): List<CardUserConstraint> = cards.allCards(bookKey).map { view ->
        val rows = planA.overrides(bookKey, view.internalId)
        val voice = cards.voice(view.internalId)
        val lockedRows = rows.filter { it.locked && !it.deleted }
        val lockedValues = lockedRows.mapNotNull { row ->
            when (row.fieldKey) {
                "name", "roleType", "gender", "age", "bodyForm", "voiceDesign", "portraitDesign" -> row.fieldKey to row.value
                else -> null
            }
        }.toMap()
        val cannot = rows.asSequence()
            .filter { !it.deleted && (it.fieldKey.startsWith("cannot") || it.fieldKey.startsWith("different")) }
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val lockedAliases = rows.asSequence()
            .filter { it.fieldKey.startsWith("alias:") && !it.deleted && it.locked }
            .map { it.value.trim() }.filter(String::isNotEmpty).distinct().toList()
        val deletedAliases = rows.asSequence()
            .filter { it.fieldKey.startsWith("alias:") && it.deleted && it.locked }
            .flatMap { sequenceOf(it.fieldKey.removePrefix("alias:"), CardAliasProjection.normalize(it.value)) }
            .filter(String::isNotEmpty).toSet()
        CardUserConstraint(
            internalId = view.internalId,
            cardId = view.cardId,
            expectedCardRevision = view.cardRevision,
            overrides = rows.map {
                UserOverrideSnapshot(it.fieldKey, it.value, it.deleted, it.locked, it.revision)
            },
            voiceTag = voice?.voiceTag,
            voiceRevision = voice?.voiceRevision,
            voiceLocked = voice?.locked == true || lockedRows.any { it.fieldKey == "voice" },
            lockedValues = lockedValues,
            cannotMergeWith = cannot,
            lockedAliases = lockedAliases,
            deletedAliases = deletedAliases,
        )
    }

    private fun localA(card: NewCard, reason: String): MatchDecision = MatchDecision(
        tempId = card.tempId,
        decision = "A",
        targetId = null,
        linkedLabel = "",
        reason = reason,
    )

    private fun segment(
        analysisId: String,
        input: ChapterCardInput,
        slice: ChapterSlice,
        paragraph: CanonicalSpeechParagraph,
        roleType: SpeechRoleType,
        characterId: String?,
        seq: Int,
        surfaceName: String,
        source: SpeechResolutionSource,
    ): RaSegmentEntity = RaSegmentEntity(
        id = SpeechIdentity.segmentId(analysisId, slice.paragraphIndex, slice.start, slice.end),
        analysisId = analysisId,
        bookKey = input.bookKey,
        chapterIndex = input.chapterIndex,
        paragraphIndex = slice.paragraphIndex,
        start = slice.start,
        end = slice.end,
        chapterPosition = paragraph.chapterPosition + slice.start,
        text = slice.text,
        roleType = roleType.storageValue,
        seq = seq,
        characterId = characterId,
        surfaceName = surfaceName,
        source = source.storageValue,
        sliceNoStart = slice.sliceNo,
        sliceNoEnd = slice.sliceNo,
        sliceNosJson = "[${slice.sliceNo}]",
    )

    private fun pseudoVersion(
        cardId: String,
        internalId: String,
        document: CardDocument,
    ): RaCardVersionEntity = RaCardVersionEntity(
        id = "",
        bookKey = "",
        internalCardId = internalId,
        cardId = cardId,
        chapterIndex = 0,
        cardBuildId = "",
        displayName = document.base.name.value,
        roleType = document.base.roleType.value,
        gender = document.base.gender.value,
        ageBand = document.base.age.value,
        aliasesJson = JSONArray(document.base.aliases.map { it.value }).toString(),
        hasOpenDoubts = document.doubts.isNotEmpty(),
        detailCount = document.details.effectiveCount,
        cardDocumentJson = cards.encode(document),
        isCurrent = true,
    )

    private fun seed(input: ChapterCardInput, cfg: AnalysisConfigStore.Config): Long {
        val text = listOf(
            input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
            cfg.coreHistoryChapters, cfg.coreHistoryMaxCards,
            cfg.passerbyHistoryChapters, cfg.passerbyHistoryMaxCards,
        ).joinToString("|")
        return sha256(text).take(16).toULong(16).toLong()
    }

    private fun ownerKey(input: ChapterCardInput) = CardBuildOwners.Key(
        input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash, input.generation,
    )

    private fun requestKey(kind: String, input: ChapterCardInput): String =
        "${kind}_${input.sourceKey.hashCode()}_${input.chapterIndex}_${input.contentHash.take(8)}_${input.generation}"

    private fun origin(priority: AiPriority): String =
        if (priority.level >= AiPriority.P3_BACKGROUND.level) "BACKGROUND_BATCH" else "FOREGROUND"

    private fun encodeS1Draft(draft: S1Draft, sliceCount: Int, historyIds: List<String>): String =
        JSONObject().apply {
            put("raw", draft.raw)
            put("sliceCount", sliceCount)
            put("historyIds", JSONArray(historyIds))
            put("modelId", draft.modelId)
            put("fingerprint", draft.fingerprint)
            put("aliasDropped", draft.aliasDropped)
            put("blankFactsDropped", draft.blankFactsDropped)
        }.toString()

    private fun decodeS1Draft(payload: String, slices: List<ChapterSlice>, history: List<CardHistoryView>): S1Draft? = runCatching {
        val root = JSONObject(payload)
        val raw = root.optString("raw")
        val sliceCount = root.optInt("sliceCount", 1)
        val historyIds = root.optJSONArray("historyIds")?.let { array ->
            buildList { for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
        }.orEmpty()
        require(sliceCount == slices.size && historyIds == history.map { it.cardId })
        val validated = CardExtractionContract.decodeChapter(raw, slices, history)
        S1Draft(
            extraction = validated.extraction,
            raw = CardExtractionContract.encode(validated.extraction),
            modelId = root.optString("modelId"),
            fingerprint = root.optString("fingerprint"),
            aliasDropped = validated.aliasDropped,
            blankFactsDropped = validated.blankFactsDropped,
        )
    }.getOrNull()

    private fun encodeS2Draft(draft: S2Draft): String = JSONObject().apply {
        put("modelId", draft.modelId)
        put("fingerprint", draft.fingerprint)
        put("skipped", JSONArray(draft.skippedLocalA.toList()))
        val results = JSONArray()
        draft.decisions.values.forEach { decision ->
            results.put(JSONObject().apply {
                put("tempId", decision.tempId)
                put("decision", decision.decision)
                put("targetId", decision.targetId ?: JSONObject.NULL)
                put("linkedLabel", decision.linkedLabel)
                put("reason", decision.reason)
            })
        }
        put("results", results)
    }.toString()

    private fun decodeS2Draft(payload: String): S2Draft? = runCatching {
        val root = JSONObject(payload)
        val results = root.optJSONArray("results") ?: JSONArray()
        val decisions = LinkedHashMap<String, MatchDecision>()
        for (i in 0 until results.length()) {
            val row = results.optJSONObject(i) ?: continue
            val decision = MatchDecision(
                tempId = row.optString("tempId"),
                decision = row.optString("decision"),
                targetId = row.opt("targetId")?.takeIf { it != JSONObject.NULL }?.toString(),
                linkedLabel = row.optString("linkedLabel"),
                reason = row.optString("reason"),
            )
            decisions[decision.tempId] = decision
        }
        val skipped = root.optJSONArray("skipped")?.let { array ->
            buildSet { for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
        }.orEmpty()
        S2Draft(
            decisions = decisions,
            fingerprint = root.optString("fingerprint"),
            modelId = root.optString("modelId"),
            skippedLocalA = skipped,
        )
    }.getOrNull()

    private fun encodeS3Draft(draft: S3Draft): String = JSONObject().apply {
        put("modelId", draft.modelId)
        put("fingerprint", draft.fingerprint)
        put("softEmotion", draft.softEmotion)
        put("softInstruction", draft.softInstruction)
        put("droppedExtras", draft.droppedExtras)
        val lines = JSONArray()
        draft.lines.forEach { line ->
            lines.put(JSONObject().apply {
                put("sliceNo", line.sliceNo)
                put("cardId", line.cardId ?: JSONObject.NULL)
                put("emotion", line.emotion)
                put("instruction", line.instruction)
                put("softFixed", line.softFixed)
            })
        }
        put("lines", lines)
    }.toString()

    private fun decodeS3Draft(payload: String): S3Draft? = runCatching {
        val root = JSONObject(payload)
        val lines = root.optJSONArray("lines") ?: JSONArray()
        val result = ArrayList<ClosedScriptLine>(lines.length())
        for (i in 0 until lines.length()) {
            val row = lines.optJSONObject(i) ?: continue
            result.add(
                ClosedScriptLine(
                    sliceNo = row.optInt("sliceNo"),
                    cardId = row.opt("cardId")?.takeIf { it != JSONObject.NULL }?.toString(),
                    emotion = row.optString("emotion"),
                    instruction = row.optString("instruction"),
                    softFixed = row.optInt("softFixed"),
                ),
            )
        }
        S3Draft(
            lines = result,
            fingerprint = root.optString("fingerprint"),
            modelId = root.optString("modelId"),
            softEmotion = root.optInt("softEmotion"),
            softInstruction = root.optInt("softInstruction"),
            droppedExtras = root.optInt("droppedExtras"),
        )
    }.getOrNull()

    private fun parseArray(json: String): List<String> = runCatching {
        val array = JSONArray(json)
        buildList { for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
    }.getOrDefault(emptyList())

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 05 §7.2：每阶段终态写 1 条脱敏 JSONL（不含 API Key、原著正文或全量模型库）。 */
    private fun recordDiagnostic(
        requestId: String,
        bookKey: String,
        chapterIndex: Int,
        stage: String,
        modelId: String,
        promptHash: String,
        customPrompt: Boolean,
        cardIds: List<String>,
        summary: String,
        outcome: String,
    ) {
        runCatching {
            val file = config.diagnosticFile()
            file.parentFile?.mkdirs()
            val line = JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("requestId", requestId)
                put("bookKey", bookKey)
                put("chapterIndex", chapterIndex)
                put("stage", stage)
                put("modelId", modelId)
                put("promptHash", promptHash.take(16))
                put("promptMode", if (customPrompt) "custom" else "default")
                put("cardIds", JSONArray(cardIds))
                put("summary", summary)
                put("outcome", outcome)
            }.toString()
            file.appendText(line + "\n")
        }
    }
}
