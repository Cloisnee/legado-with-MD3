package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.gateway.RoleWords

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.FrozenCards
import io.legado.app.data.repository.PublicationFence
import io.legado.app.data.repository.PublicationInputs
import io.legado.app.domain.model.readaloud.cards.CardExtraction
import io.legado.app.utils.ChapterLabels
import java.util.UUID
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
) {

    companion object {
        const val RESOLVER_VERSION = "cards_v1.0"
        const val PROTOCOL = "character-cards-v2"
        const val STAGE_CARDS_DRAFT = "CARDS_DRAFT"
        const val STAGE_CARDS_MATCHED = "CARDS_MATCHED"
        const val STAGE_SCRIPT_DRAFT = "SCRIPT_DRAFT"
    }

    @androidx.annotation.VisibleForTesting
    internal var deliverVoices: suspend (String, List<String>, List<String>, Long) -> Unit = voiceCasting::afterCommit

    /** The published pointer is the receipt; a failed downstream queue must not retry S1/S2/S3. */
    private suspend fun notifyVoices(input: ChapterCardInput, used: List<String>, warm: List<String>) {
        try {
            deliverVoices(input.bookKey, used, warm, input.generation)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.putAnalysis("【声音设计】${input.chapterLabel}已发布，声音准备未完成，开口时重新检查")
        }
    }

    // ---------------- ensureCards ----------------

    suspend fun ensureCards(input: ChapterCardInput, priority: AiPriority): CardsOutcome =
        if (input.contentHash != SpeechIdentity.chapterContentHash(input.paragraphs)) CardsOutcome.Failed("正文与输入指纹不符")
        else owners.cards(ownerKey(input), priority.foreground) { control ->
            val frozen = freeze(input)
            if (input.expectedParent != null && frozen.parent != input.expectedParent) return@cards CardsOutcome.Stale
            if (input.rebuildCards && chapterCards.build(input.bookKey, input.sourceKey, input.chapterIndex)?.state == "SCRIPT_READY") {
                return@cards CardsOutcome.Failed("已有剧本，须完整重析")
            }
            prepareCards(input.copy(control = control), priority, frozen)
        }

    private suspend fun freeze(input: ChapterCardInput): PublicationFence = chapterCards.fence(
        input.bookKey, input.sourceKey, input.chapterIndex, buildUserConstraints(input.bookKey),
    )

    private suspend fun prepareCards(input: ChapterCardInput, priority: AiPriority, frozen: PublicationFence,
        stage: ((FrozenCards) -> Unit)? = null): CardsOutcome =
        withContext(Dispatchers.IO) {
            if (!input.matchesContent()) return@withContext CardsOutcome.Stale
            if (stage == null && !input.rebuildCards) chapterCards.reusePublishedSource(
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
            val requestKey = "cards_${UUID.randomUUID()}"
            val words = genericNameClassifier.snapshot()
            suspend fun finish(draft: FrozenCards): CardsOutcome {
                val candidate = draft.copy(wordRevision = words.revision)
                if (stage != null) stage(candidate) else {
                    val ok = genericNameClassifier.publishIfCurrent(words.revision) {
                        chapterCards.publish(candidate, null, null, input.generation, replacing, frozen, input.publicationTicket) {
                            input.matchesContent() && raBuild.canUseGeneration(input.bookKey, input.chapterIndex, input.generation)
                        }
                    }
                    if (!ok) return CardsOutcome.Stale
                    notifyVoices(input, emptyList(), candidate.warm)
                }
                return CardsOutcome.Ready(candidate.row)
            }
            if (slices.isEmpty()) {
                if (input.paragraphs.isEmpty() || input.paragraphs.any { it.text.isNotBlank() }) return@withContext CardsOutcome.Failed("未确认正文为空")
                val empty = CardPublicationPlan(emptyList(), emptyList(), redirects = emptyList(),
                    chapterInternalIds = emptyList(), tempMappings = emptyList())
                return@withContext finish(chapterCards.candidate(empty, input.bookKey, input.sourceKey, input.chapterIndex,
                    input.contentHash, requestKey, "empty", "empty", null, slices, "", label, emptyMap(), PublicationInputs.empty))
            }

            val stage1 = aiModels.queueRefs("stage1")
            if (stage1.isEmpty()) {
                return@withContext CardsOutcome.WaitingForModel("阶段1·人物建卡与修订 未配置模型")
            }
            val guards = frozen.constraints.associateBy { it.internalId }
            val corpus = cards.historyCorpus(input.bookKey, input.chapterIndex, input.sourceKey).map { view ->
                val doc = view.document.classified(words, guards[view.internalId]?.manualType(), null)
                view.copy(document = doc, displayName = doc.base.name.value, roleType = doc.base.roleType.value,
                    aliases = doc.base.aliases.map { it.value })
            }
            val officialByInternal = corpus.associate { it.internalId to it.cardId }
            val internalByOfficial = corpus.associate { it.cardId to it.internalId }
            val window = HistoryWindowSettings(cfg.coreHistoryChapters, cfg.coreHistoryMaxCards,
                cfg.passerbyHistoryChapters, cfg.passerbyHistoryMaxCards)
            val lottery = seed(input, cfg)
            val ranks = HistoryCardSelector.ranks(corpus, input.paragraphs.joinToString("\n") { it.text }, input.chapterIndex, window)
            val byId = corpus.associateBy { it.internalId }
            val chosen = HistoryCardSelector.choose(ranks, window, lottery).map { byId.getValue(it) }
            val inWindowOfficialByInternal = chosen.associate { it.internalId to it.cardId }
            val inWindowOfficialIds = inWindowOfficialByInternal.values.toSet()
            val historyJson = kotlinx.serialization.json.buildJsonArray {
                chosen.forEach { view ->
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
            val userConstraints = frozen.constraints
            val selectedIds = chosen.mapTo(HashSet()) { it.internalId }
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
            val historyIds = chosen.map { it.cardId }
            val s1Fingerprint = sha256(
                listOf(
                    PROTOCOL, CardPrompts.SCHEMA_VERSION, ChapterSlicer.VERSION, input.contentHash, frozen.parent, input.bookKey, input.sourceKey, frozen.water, words.revision,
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

            // A new rerun ignores previously completed work. A paused S2 queue can resume the
            // same S1 request only while its generation, parent and complete input still match.
            val savedDraft = chapterCards.checkpoint(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash,
                STAGE_CARDS_DRAFT, input.generation,
            )?.takeIf { it.inputFingerprint == s1Fingerprint && (!input.rebuildCards || it.parentDigest == "waiting-s2:$s1Fingerprint") }
                ?.payloadJson?.let { decodeS1Draft(it, slices, chosen, words) }?.takeIf { it.fingerprint == s1Fingerprint }

            var draft = savedDraft
            if (draft == null) {
                var answers = 0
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
                        answers++
                        try {
                            ValidateOutcome(
                                CardExtractionContract.decodeChapter(raw, slices, chosen, words), "",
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
                    submitted = validated.submitted, structurallyValid = validated.structurallyValid, retries = answers - 1,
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

            AppLog.putAnalysis("【S1·$label】建卡完成：${draft.counts()}")

            // ---- S2 ----
            val decisions = LinkedHashMap<String, MatchDecision>()
            val groups = ArrayList<CardPromptBuilder.S2Group>()
            val groupExpectations = ArrayList<S2GroupExpectation>()
            val skipReasons = ArrayList<String>()
            var s2Fingerprint = ""
            var s2ModelId = "local-skip"
            val links = corpus.flatMap { view -> view.linkedCards.mapNotNull { link ->
                internalByOfficial[link.cardId]?.takeIf { it > view.internalId }?.let { view.internalId to it }
            } }
            val compared = linkedSetOf<String>()
            val excludedBase = selectedIds
            extraction.newCards.forEach { card ->
                if (CandidateRetriever.shouldSkip(card, words)) {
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
                    genericNameClassifier = words,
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
                for (representative in group.candidates) {
                    compared += representative.internalId
                    representative.linkedCards.mapNotNullTo(compared) { internalByOfficial[it.cardId] }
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
                    if (input.rebuildCards) chapterCards.saveCheckpoint(input.bookKey, input.sourceKey,
                        input.chapterIndex, input.contentHash, CardCheckpoint(stage = STAGE_CARDS_DRAFT,
                            fingerprint = s1Fingerprint, payloadJson = encodeS1Draft(draft, slices.size, historyIds),
                            modelId = draft.modelId, parentDigest = "waiting-s2:$s1Fingerprint"), input.generation)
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
                chapterLabel = label, words = words,
            )
            val historyByOfficial = corpus.associateBy { it.cardId }
            val publication = try {
                planner.plan(
                    extraction = extraction,
                    decisions = decisions,
                    historyByOfficial = historyByOfficial,
                    historyByInternal = byId,
                    nextCardNumber = frozen.water,
                    requestKey = requestKey,
                    userConstraints = userConstraints,
                    previousMappings = samePeople(input, extraction, previousRow?.cardBuildId, words),
                )
            } catch (e: CardContractException) {
                chapterCards.discardRejected(input.bookKey,input.sourceKey,input.chapterIndex,input.contentHash,input.generation,
                    mapOf(STAGE_CARDS_DRAFT to s1Fingerprint,STAGE_CARDS_MATCHED to s2Fingerprint))
                return@withContext CardsOutcome.Failed("发布计划被拒：${e.message}")
            }
            val candidate = chapterCards.candidate(publication, input.bookKey, input.sourceKey, input.chapterIndex,
                input.contentHash, requestKey, s1Fingerprint, s2Fingerprint, CardCheckpoint(
                    STAGE_CARDS_MATCHED, s2Fingerprint, encodeS2Draft(S2Draft(decisions, s2Fingerprint, s2ModelId, skipReasons.toSet())), s2ModelId,
                ), slices, "S1:${draft.modelId};S2:$s2ModelId", label, corpus.associate { it.internalId to it.document },
                PublicationInputs.capture(window, lottery, ranks, selectedIds, compared, byId, links))
            val outcome = finish(candidate)
            if (outcome !is CardsOutcome.Ready) return@withContext outcome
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
                outcome = if (stage == null) "CARDS_READY" else "CANDIDATE",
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
                    outcome = if (stage == null) "CARDS_READY" else "CANDIDATE",
                )
            }
            outcome
        }

    // ---------------- ensureScript ----------------

    suspend fun ensureScript(input: ChapterCardInput, priority: AiPriority): ScriptOutcome =
        if (input.contentHash != SpeechIdentity.chapterContentHash(input.paragraphs)) ScriptOutcome.Failed("正文与输入指纹不符")
        else owners.script(ownerKey(input), priority.foreground) { control ->
            buildScript(input.copy(control = control), priority)
        }

    private suspend fun buildScript(input: ChapterCardInput, priority: AiPriority): ScriptOutcome =
        withContext(Dispatchers.IO) {
            if (!input.matchesContent()) return@withContext ScriptOutcome.Stale
            if (!input.rebuildScript && !input.rebuildCards) chapterCards.reusePublishedSource(
                input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash, input.generation, input.matchesContent)
            var cardsRow = chapterCards.chapterCards(input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash)
            val published = chapterCards.build(input.bookKey, input.sourceKey, input.chapterIndex)
            val playable = published?.state == "SCRIPT_READY" && published.contentHash == input.contentHash && cardsRow != null
            if (!input.rebuildCards && input.rebuildScript && !playable) return@withContext ScriptOutcome.Failed("仅剧本模式要求本源同正文的剧本与名册")
            if (!input.rebuildCards && !input.rebuildScript && playable) {
                return@withContext try {
                    ScriptOutcome.Ready(chapterCards.verifyPublishedScript(published).segments.size, fromCache = true)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    ScriptOutcome.Failed(e.message ?: "本章剧本原片不完整，请重新分析")
                }
            }
            val frozen = freeze(input)
            if (input.expectedParent != null && frozen.parent != input.expectedParent) return@withContext ScriptOutcome.Stale
            var prepared: FrozenCards? = null
            if (cardsRow == null || input.rebuildCards) {
                when (val outcome = prepareCards(input, priority, frozen) { prepared = it }) {
                    is CardsOutcome.Ready -> cardsRow = outcome.chapterCards
                    is CardsOutcome.WaitingForModel -> return@withContext ScriptOutcome.WaitingForModel(outcome.reason)
                    is CardsOutcome.Failed -> return@withContext ScriptOutcome.Failed(outcome.reason)
                    CardsOutcome.Cancelled -> return@withContext ScriptOutcome.Cancelled
                    CardsOutcome.Stale -> return@withContext ScriptOutcome.Stale
                }
            }
            val row = requireNotNull(cardsRow)
            val candidate = prepared
            suspend fun commit(write: suspend () -> Boolean): Boolean = candidate?.wordRevision?.let {
                genericNameClassifier.publishIfCurrent(it,write)
            } ?: write()
            val cfg = config.load()
            val slices = ChapterSlicer.slice(input.paragraphs)
            val label = runCatching { catalog.chapterShortLabel(input.bookUrl, input.chapterIndex) }
                .getOrDefault(input.chapterLabel)
            val analysisId = "script_${UUID.randomUUID()}"
            val requestKey = analysisId
            fun current() = input.matchesContent() && raBuild.canUseGeneration(input.bookKey,input.chapterIndex,input.generation)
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
                if (input.paragraphs.isEmpty() || input.paragraphs.any { it.text.isNotBlank() }) return@withContext ScriptOutcome.Failed("未确认正文为空")
                val ok = commit { chapterCards.publish(candidate, publication, null, input.generation, input.rebuildCards, frozen, input.publicationTicket, ::current) }
                return@withContext if (ok) ScriptOutcome.Ready(0) else ScriptOutcome.Stale
            }

            val stage3 = aiModels.queueRefs("stage3")
            if (stage3.isEmpty()) {
                return@withContext ScriptOutcome.WaitingForModel("阶段3·闭集话语归属 未配置模型")
            }

            val chapterIds = parseArray(row.cardIdsJson)
            val versions = (candidate?.plan?.cards?.map { pseudoVersion(it.cardId, it.internalId, it.document) }
                ?: cards.versionsForBuild(input.bookKey, row.cardBuildId)).associateBy { it.internalCardId }
            if (chapterIds.size != chapterIds.distinct().size) return@withContext ScriptOutcome.Failed("名册身份重复")
            val documents = versions.mapValues { (_, v) -> cards.decode(v.cardDocumentJson)
                ?: return@withContext ScriptOutcome.Failed("人物卡版本损坏：${v.cardId}") }
            val cardViews = chapterIds.map { internal ->
                val version = versions[internal] ?: return@withContext ScriptOutcome.Failed("名册缺少指定版本")
                val document = documents.getValue(internal)
                CardPromptProjector.scriptCard(
                    cardId = version.cardId,
                    name = document.base.name.value,
                    roleType = document.base.roleType.value,
                    aliases = document.base.aliases.map { it.value },
                    gender = document.base.gender.value,
                    age = document.base.age.value,
                ) to (internal to version)
            }
            if (cardViews.isEmpty() && slices.any { it.dialogue } && chapterCards.overrides(input.bookKey, input.chapterIndex, input.sourceKey, input.contentHash).isEmpty()) {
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
                    PROTOCOL, CardPrompts.SCHEMA_VERSION, ChapterSlicer.VERSION, input.contentHash, frozen.parent, input.bookKey, input.sourceKey, frozen.water,
                    sha256(prev), sha256(next),
                    cfg.stage3Prompt.ifBlank { CardPrompts.DEFAULT_S3 },
                    versionsHash, row.s1Fingerprint, row.s2Fingerprint,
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
                ) ?: return@withContext ScriptOutcome.WaitingForModel("阶段3请求失败，未换版")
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
            if (finalScript.lines.map { it.sliceNo } != slices.map { it.sliceNo }) return@withContext ScriptOutcome.Failed("剧本原片覆盖错误")
            val paragraphs = input.paragraphs.associateBy { it.index }
            finalScript.lines.forEach { line ->
                val slice = slices[line.sliceNo - 1]
                val paragraph = paragraphs[slice.paragraphIndex] ?: return@withContext ScriptOutcome.Failed("剧本段落缺失")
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
                    val internal = officialToInternal[line.cardId] ?: return@withContext ScriptOutcome.Failed("剧本人物越界")
                    val document = documents.getValue(internal)
                    emotionBySeq[seq] = line.emotion
                    instructionBySeq[seq] = line.instruction
                    segments.add(
                        segment(
                            analysisId, input, slice, paragraph,
                            roleType = SpeechRoleType.Character,
                            characterId = internal,
                            seq = seq,
                            surfaceName = document.base.name.value,
                            source = SpeechResolutionSource.Ai,
                        ),
                    )
                }
            }
            val overrides = chapterCards.overrides(input.bookKey, input.chapterIndex, input.sourceKey, input.contentHash)
            val merged = CardSegmentMerger.merge(segments, emotionBySeq, instructionBySeq, overrides).map { row ->
                val name = documents[row.characterId]?.base?.name?.value
                if (name != null && row.surfaceName != name) row.copy(surfaceName = name) else row
            }
            val usedInternal = merged.mapNotNull { it.characterId }.distinct()
            val usedCards = usedInternal.map { internal ->
                CardVoiceCasting.UsedCard(internal, documents[internal] ?: return@withContext ScriptOutcome.Failed("人工目标不在当章名册"))
            }
            val bindings = voiceCasting.planBindings(input.bookKey, usedCards, label, roster = documents)
            val lines = merged.filter { it.roleType == SpeechRoleType.Character.storageValue && it.characterId != null }.map { segment ->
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
            val ok = commit { chapterCards.publish(candidate, publication, bindings, input.generation, input.rebuildCards, frozen, input.publicationTicket, ::current) }
            if (!ok) return@withContext ScriptOutcome.Stale
            notifyVoices(input, usedInternal, candidate?.warm.orEmpty())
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
    ): List<CardUserConstraint> {
        val overrides = planA.overridesOfBook(bookKey).groupBy { it.subjectKey }
        val voices = cards.voicesOfBook(bookKey).associateBy { it.internalCardId }
        return cards.allCards(bookKey).map { view ->
        val rows = overrides[view.internalId].orEmpty()
        val voice = voices[view.internalId]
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

    }

    /** A temporary ordinal has no identity value. Require a unique full name AND a shared original slice. */
    private suspend fun samePeople(input: ChapterCardInput, extraction: CardExtraction, batch: String?, words: RoleWords): Map<String, TempMapping> {
        if (batch == null) return emptyMap()
        val old = cards.versionsForBuild(input.bookKey,batch).filter { v -> extraction.revisions.none { it.id == v.cardId } }
            .associateWith { cards.decode(it.cardDocumentJson) ?: error("旧批次档案损坏") }
        val candidates = extraction.newCards.mapNotNull { fresh ->
            val clean = ChapterLabels.stripPasserbySuffix(fresh.base.name.value)
            if (words.banned(clean)) return@mapNotNull null
            val evidence = fresh.appearanceEv.flatMap { it.slices }.toSet()
            val match = old.entries.singleOrNull { (_, doc) ->
                val names = listOf(doc.base.name.value) + doc.base.aliases.map { it.value }
                val former = fresh.base.alias?.takeIf { a -> a.ev.any(evidence::contains) }?.value
                names.any { oldName ->
                    val name = RoleWords.clean(oldName)
                    name == clean || (name == former && !words.banned(name) &&
                        listOf(name, clean).none { '(' in it || '（' in it })
                } &&
                    doc.chapterPresence.any { e -> e.refs.any { it.ownerId == batch && it.sliceNo in evidence } }
            }?.key ?: return@mapNotNull null
            TempMapping(fresh.tempId, match.internalCardId, match.cardId, "A")
        }
        return candidates.groupBy { it.internalId }.values.mapNotNull { it.singleOrNull() }.associateBy { it.tempId }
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

    private suspend fun ownerKey(input: ChapterCardInput) = CardBuildOwners.Key(
        input.bookKey, input.sourceKey, input.chapterIndex, input.contentHash, input.generation,
        "${input.rebuildCards}:${input.rebuildScript}", chapterCards.build(input.bookKey,input.sourceKey,input.chapterIndex)?.publicationId,
    )

    private fun origin(priority: AiPriority): String =
        if (priority.level >= AiPriority.P3_BACKGROUND.level) "BACKGROUND_BATCH" else "FOREGROUND"

    private fun encodeS1Draft(draft: S1Draft, sliceCount: Int, historyIds: List<String>): String =
        JSONObject().apply {
            put("raw", draft.raw)
            put("sliceCount", sliceCount)
            put("historyIds", JSONArray(historyIds))
            put("modelId", draft.modelId)
            put("fingerprint", draft.fingerprint)
            put("submitted", draft.submitted); put("structurallyValid", draft.structurallyValid); put("retries", draft.retries)
            put("aliasDropped", draft.aliasDropped)
            put("blankFactsDropped", draft.blankFactsDropped)
        }.toString()

    private fun decodeS1Draft(payload: String, slices: List<ChapterSlice>, history: List<CardHistoryView>, words: RoleWords): S1Draft? = runCatching {
        val root = JSONObject(payload)
        val raw = root.optString("raw")
        val sliceCount = root.optInt("sliceCount", 1)
        val historyIds = root.optJSONArray("historyIds")?.let { array ->
            buildList { for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
        }.orEmpty()
        require(sliceCount == slices.size && historyIds == history.map { it.cardId })
        val validated = CardExtractionContract.decodeChapter(raw, slices, history, words)
        S1Draft(
            extraction = validated.extraction,
            raw = CardExtractionContract.encode(validated.extraction),
            modelId = root.optString("modelId"),
            fingerprint = root.optString("fingerprint"),
            submitted = root.getInt("submitted"), structurallyValid = root.getInt("structurallyValid"), retries = root.getInt("retries"),
            aliasDropped = root.getInt("aliasDropped"),
            blankFactsDropped = root.getInt("blankFactsDropped"),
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
