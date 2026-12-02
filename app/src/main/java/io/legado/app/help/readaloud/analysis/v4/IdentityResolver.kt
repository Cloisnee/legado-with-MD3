package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.gateway.GenericNameClassifier
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.BATCH_BINDING_CONFIRMATION
import io.legado.app.domain.model.readaloud.v4.BATCH_BINDING_REVISION
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaCharacterCard
import io.legado.app.domain.model.readaloud.v4.RaCharacterStatus
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaLinkKind
import io.legado.app.domain.model.readaloud.v4.RaLocalMention
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaNameUtils
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaVerdict
import io.legado.app.domain.model.readaloud.v4.RaTextAliasEdge
import io.legado.app.domain.model.readaloud.v4.quotedSubjects
import io.legado.app.domain.model.readaloud.v4.reachableTextAliases
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * V4-2 完整身份解析（01 §5.3）：
 *  ① 确定性快速链接：本章 ALIAS_EQUAL 证据 / 非泛称称呼唯一命中，且无 CANNOT、无反证；
 *  ② 否则候选召回 Top-5（非泛称 1.0；泛称+关系 0.4；PROVISIONAL 关联 0.5）；
 *  ③ 无候选 → 新建 ACTIVE；
 *  ④ 有候选 → AI 三态裁决（resolve 队列，最多 8 个/请求）；
 *  ⑤ SAME≥0.75 链接；DIFFERENT 新建并写 CANNOT；UNKNOWN/低置信/失败 → PROVISIONAL。
 *
 * 解析器不读写台词文本，只维护 localSpeaker→characterId 与别名/约束。
 */
class IdentityResolver(
    private val characters: RaCharacterGateway,
    private val genericNames: GenericNameClassifier,
    private val cards: CharacterCardProjector? = null,
    private val arbiter: IdentityArbiter? = null,
) {

    data class Resolution(
        val characterId: String,
        val resolution: RaResolution,
        val created: Boolean,
        val candidateIds: List<String> = emptyList(),
    )

    data class ChapterResult(
        val resolutions: Map<String, Resolution>,
        val created: List<RaCharacter>,
        val mentionResolutions: Map<String, Resolution> = emptyMap(),
        /** 仅靠批内证明衍生称呼才认到身份的合成说话人组，本批写入必须走弱别名。 */
        val proofHintGroups: Set<String> = emptySet(),
    )

    /** 批量收敛输入：一章的说话人/证据/裁决原文。 */
    data class BatchChapterInput(
        val chapterIndex: Int,
        val chapterLabel: String,
        val speakers: List<RaLocalSpeaker>,
        val evidence: List<RaEvidence>,
        val contextBySpeaker: Map<String, String> = emptyMap(),
        val batchId: String? = null,
        // EXTRACTED peers constrain grouping but cannot create identities or aliases by themselves.
        val publish: Boolean = true,
        val mentions: List<RaLocalMention> = emptyList(),
    )

    private data class Candidate(
        val character: RaCharacter,
        val score: Float,
    )

    private data class Pending(
        val speaker: RaLocalSpeaker,
        val evidence: List<RaEvidence>,
        val candidates: List<Candidate>,
        val contextText: String,
        val chapters: Set<Int>,
    ) {
        val chapterIndex: Int get() = chapters.min()
        fun key() = ArbitrationKey(speaker.id, chapters, speaker.surfaceNames, evidence.map { it.id },
            contextText, candidates.mapTo(HashSet()) { it.character.id })
    }

    /**
     * 批内可见的可靠称呼索引：只在一次 applyBatch 的事务内使用，不落库。
     * 用于让前章已确认的 ALIAS_EQUAL 别名/章内简称在同一批的后章说话人分配 ID 前可见。
     */
    private class NameHints {
        /** 称呼 -> characterId -> 是否独立称呼（false 表示仅由 ALIAS_EQUAL 证明揭出）。 */
        private val byName = HashMap<String, LinkedHashMap<String, Boolean>>()

        fun add(characterId: String, names: Collection<String>, proof: Boolean = false) {
            if (characterId.isBlank()) return
            for (raw in names) {
                val name = RaNameUtils.normalize(raw)
                if (name.isEmpty()) continue
                val entries = byName.getOrPut(name) { LinkedHashMap() }
                entries[characterId] = (entries[characterId] == true) || !proof
            }
        }

        fun ids(names: Collection<String>): Set<String> {
            val out = LinkedHashSet<String>()
            for (raw in names) {
                val name = RaNameUtils.normalize(raw)
                if (name.isNotEmpty()) byName[name]?.keys?.let(out::addAll)
            }
            return out
        }

        /**
         * 只经证明衍生称呼命中的 id。后章说话人若仅靠这类称呼才认到已有身份，
         * 其别名必须先落 BATCH_LINK_SOURCE，再由正文证明提升，不能直接当普通别名。
         */
        fun proofOnlyIds(names: Collection<String>): Set<String> {
            val all = LinkedHashSet<String>()
            val independent = HashSet<String>()
            for (raw in names) {
                val name = RaNameUtils.normalize(raw)
                if (name.isEmpty()) continue
                val entries = byName[name] ?: continue
                all.addAll(entries.keys)
                entries.forEach { (id, isIndependent) -> if (isIndependent) independent.add(id) }
            }
            return all - independent
        }
    }

    /** 批内一个成员的称呼/证据摘要：hint 只在本事务内可见，不落库。 */
    private data class HintMember(
        val chapter: Int,
        val speaker: RaLocalSpeaker,
        val names: List<String>,
        /** 该成员本身已由强别名锚定；弱链接成员只能作为证明衍生的来源。 */
        val independent: Boolean,
        val equalities: List<String>,
        val denials: List<String>,
    )

    /** 成员、证据和候选在提交时可能已改变，只有问题仍吻合的裁决可以复用。 */
    internal data class ArbitrationKey(
        val speakerId: String,
        val chapters: Set<Int>,
        val names: List<String>,
        val evidenceIds: List<String>,
        val contextText: String,
        val candidateIds: Set<String>,
    )

    suspend fun resolveChapter(
        bookKey: String,
        chapterIndex: Int,
        chapterLabel: String,
        speakers: List<RaLocalSpeaker>,
        mentions: List<RaLocalMention>,
        evidence: List<RaEvidence>,
        contextBySpeaker: Map<String, String> = emptyMap(),
        context: AiSchedulerContext? = null,
    ): ChapterResult {
        val answers = prepareChapter(bookKey, chapterIndex, chapterLabel, speakers, evidence, contextBySpeaker, context)
        return bookLock(bookKey).withLock {
            applyChapter(bookKey, chapterIndex, speakers, mentions, evidence, contextBySpeaker, answers,
                chapterLabel)
        }
    }

    internal suspend fun chapterMergeGuard(bookKey: String): (List<String>, List<String>) -> Boolean {
        val cannot = cannotPairs(bookKey)
        if (cannot.isEmpty()) return { _, _ -> true }
        val constrained = cannot.flatMapTo(HashSet()) { listOf(it.first, it.second) }
        val owners = characters.aliasesOfBook(bookKey).filter {
            it.characterId in constrained && !it.isGeneric && it.source != RaCharacterAlias.BATCH_LINK_SOURCE
        }.groupBy({ it.normalized }, { it.characterId })
        fun ids(names: List<String>) = RaNameUtils.normalizeAll(names).flatMapTo(HashSet()) { owners[it].orEmpty() }
        return { left, right ->
            val a = ids(left)
            val b = ids(right)
            a.none { from -> b.any { to -> pairOf(from, to) in cannot } }
        }
    }

    /** 先只读召回并调用模型，发布事务中用当前数据重新校验。 */
    internal suspend fun prepareChapter(
        bookKey: String,
        chapterIndex: Int,
        chapterLabel: String,
        speakers: List<RaLocalSpeaker>,
        evidence: List<RaEvidence>,
        contextBySpeaker: Map<String, String>,
        context: AiSchedulerContext?,
    ): Map<ArbitrationKey, IdentityAnswer> {
        if (arbiter == null || speakers.isEmpty()) return emptyMap()
        val pending = ArrayList<Pending>()
        applyChapter(bookKey, chapterIndex, speakers, emptyList(), evidence, contextBySpeaker, emptyMap(),
            collect = pending, chapterLabels = mapOf(chapterIndex to chapterLabel))
        return decideAll(bookKey, chapterLabel.ifBlank { "第${chapterIndex + 1}章" }, pending, context)
    }

    internal suspend fun applyChapter(
        bookKey: String,
        chapterIndex: Int,
        speakers: List<RaLocalSpeaker>,
        mentions: List<RaLocalMention>,
        evidence: List<RaEvidence>,
        contextBySpeaker: Map<String, String>,
        answers: Map<ArbitrationKey, IdentityAnswer>,
        chapterLabel: String,
    ): ChapterResult = applyChapter(bookKey, chapterIndex, speakers, mentions, evidence, contextBySpeaker,
        answers, collect = null, chapterLabels = mapOf(chapterIndex to chapterLabel))

    private suspend fun applyChapter(
        bookKey: String,
        chapterIndex: Int,
        speakers: List<RaLocalSpeaker>,
        mentions: List<RaLocalMention>,
        evidence: List<RaEvidence>,
        contextBySpeaker: Map<String, String>,
        answers: Map<ArbitrationKey, IdentityAnswer>,
        collect: MutableList<Pending>?,
        speakerChapters: Map<String, Set<Int>> = emptyMap(),
        initialOccupancy: Map<Int, Set<String>> = emptyMap(),
        rejectedAnchors: Map<String, Set<String>> = emptyMap(),
        separateFrom: Map<String, Set<String>> = emptyMap(),
        persistAliases: Boolean = true,
        nameHints: NameHints? = null,
        hintMembers: Map<String, List<HintMember>> = emptyMap(),
        revisions: Set<String> = emptySet(),
        chapterLabels: Map<Int, String> = emptyMap(),
    ): ChapterResult {
        val cannotPairs = cannotPairs(bookKey)
        fun isCannot(a: String, b: String): Boolean = pairOf(a, b) in cannotPairs
        val occupancy = initialOccupancy.mapValuesTo(HashMap()) { it.value.toMutableSet() }
        fun chaptersOf(speaker: RaLocalSpeaker): Set<Int> = speakerChapters[speaker.localKey] ?: setOf(chapterIndex)
        fun occupied(speaker: RaLocalSpeaker): Set<String> =
            chaptersOf(speaker).flatMap { occupancy[it].orEmpty() }.toSet()
        val claimed = HashMap<String, String>()
        fun blocked(speaker: RaLocalSpeaker): Set<String> = rejectedAnchors[speaker.localKey].orEmpty() +
            separateFrom[speaker.localKey].orEmpty().mapNotNull(claimed::get)
        fun isAllowed(speaker: RaLocalSpeaker, targetId: String): Boolean =
            targetId !in blocked(speaker) && chaptersOf(speaker).none { targetId in occupancy[it].orEmpty() }
        // 已核验等价证据链强于 bkey 名称分离：只保留显式拒绝与同章占用两道约束。
        fun isFreeForProof(speaker: RaLocalSpeaker, targetId: String): Boolean =
            targetId !in rejectedAnchors[speaker.localKey].orEmpty() &&
                chaptersOf(speaker).none { targetId in occupancy[it].orEmpty() }
        fun claim(speaker: RaLocalSpeaker, targetId: String) {
            claimed[speaker.localKey] = targetId
            chaptersOf(speaker).forEach { occupancy.getOrPut(it) { HashSet() }.add(targetId) }
        }
        val resolutions = LinkedHashMap<String, Resolution>()
        val created = ArrayList<RaCharacter>()
        val pending = ArrayList<Pending>()

        val evidenceBySubject = evidence.groupBy { it.subjectLocalId }
        val verifiedBySpeaker = evidenceBySubject.mapValues { (_, proofs) ->
            proofs.filter { it.verified && it.scope == RaEvidenceScope.MAIN_TEXT }
        }
        val speakersToResolve = if (persistAliases) speakers.map {
            it.withoutProofObjects(evidenceBySubject[it.id].orEmpty())
        } else speakers

        suspend fun createCharacter(
            chapter: Int,
            speaker: RaLocalSpeaker,
            status: RaCharacterStatus,
            reuseConcurrent: Boolean = false,
            blocked: Set<String> = emptySet(),
        ): RaCharacter {
            val names = (speaker.surfaceNames + speaker.primaryName)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val lookup = speaker.copy(surfaceNames = names)
            val reused = if (reuseConcurrent && speaker.roleType != "路人") {
                exactTargets(bookKey, lookup, emptyList(), nameHints)
                    .filter { isAllowed(speaker, it.id) && it.id !in blocked }
                    .singleOrNull()
            } else null
            if (reused != null) return characters.character(characters.finalCharacterId(reused.id)) ?: reused
            return characters.ensureCharacter(
                bookKey = bookKey,
                displayName = speaker.primaryName.ifBlank { names.firstOrNull().orEmpty() },
                roleType = speaker.roleType.ifBlank { "核心" },
                gender = speaker.gender.ifBlank { "男" },
                ageBand = speaker.ageBand.ifBlank { "男青年" },
                chapterIndex = chapter,
                aliases = if (persistAliases) names else emptyList(),
                status = status.storageValue,
                aliasSource = "ai",
                attributeSource = "default",
                chapterLabel = chapterLabels[chapter].orEmpty(),
            )
        }

        val hintIndexed = HashSet<String>()
        val proofHintGroups = HashSet<String>()
        // 按出场顺序处理；确定性链接优先于候选召回
        speakersToResolve.forEach { speaker ->
            val currentChapter = chaptersOf(speaker).minOrNull() ?: chapterIndex
            if (nameHints != null) {
                // 只把严格早于当前章的可靠称呼带入本批后续章节。多章同键组按成员章号
                // 逐一贡献，不能因为组内有一章更晚就整组作废，也不能把弱链接成员当强锚。
                for (known in speakersToResolve) {
                    val resolved = resolutions[known.localKey] ?: continue
                    if (resolved.resolution != RaResolution.RESOLVED || resolved.characterId.isBlank()) continue
                    val members = hintMembers[known.localKey] ?: continue
                    val groupProof = known.localKey in proofHintGroups
                    for (member in members) {
                        if (member.chapter >= currentChapter) continue
                        if (member.speaker.id in revisions) continue
                        // 本批新造的人物，其自身称呼天然属于该人物；只有“弱链接到既有身份”的成员需另证。
                        val namesIndependent = member.independent || resolved.created
                        if (!groupProof && !namesIndependent && member.equalities.isEmpty()) continue
                        if (!hintIndexed.add(member.speaker.id)) continue
                        // 只有独立锚定的成员才贡献强称呼；仅凭等价证据入选的成员同样按证明衍生处理。
                        nameHints.add(resolved.characterId, member.names, proof = groupProof || !namesIndependent)
                        // withoutProofObjects 会先摘掉 ALIAS_EQUAL 的客体称呼；批内传播时必须把
                        // 已核验等价证据揭出的客体名一并带上，否则后章会按客体名新建第二条人物。
                        for (other in member.equalities) {
                            if (isGeneric(other) || member.denials.any { it == other }) continue
                            val raw = namedCharacters(bookKey, listOf(other))
                            val targets = raw.withoutContradictions(bookKey, member.denials)
                            // 同名对象被反证排除时不得当作“未知称呼”继续传播。
                            if ((raw.isEmpty() || (targets.size == 1 && targets.first().id == resolved.characterId))) {
                                nameHints.add(resolved.characterId, listOf(other), proof = true)
                            }
                        }
                    }
                }
            }
            if (speaker.primaryName.isEmpty() && speaker.surfaceNames.isEmpty()) {
                // A card explicitly returned U. This row is only a local FK carrier and has no identity claims.
                if (collect == null) {
                    val placeholder = createCharacter(currentChapter, speaker, RaCharacterStatus.PROVISIONAL)
                    created.add(placeholder)
                    resolutions[speaker.localKey] = Resolution(placeholder.id, RaResolution.PROVISIONAL, true)
                }
                return@forEach
            }
            val verifiedMain = verifiedBySpeaker[speaker.id].orEmpty()
            val contradictions = verifiedMain.objectsOf(RaEvidenceType.CONTRADICTION)
            val equalities = speaker.textEqualities(verifiedMain)
            val ownTargets = if (equalities.isNotEmpty() || speaker.characterId != null) {
                namedCharacters(bookKey, speaker.surfaceNames + speaker.primaryName).mapTo(HashSet()) { it.id }
            } else emptySet()
            val previous = speaker.characterId?.let { characters.finalCharacterId(it) }
            fun conflictsWithIdentity(targetId: String) =
                previous?.let { isCannot(it, targetId) } == true ||
                    (targetId !in ownTargets && ownTargets.any { isCannot(it, targetId) })

            // 已知主体和客体之间的 CANNOT 不依赖新 localSpeaker 是否已经有外键。
            val aliasEqualHints = HashSet<String>()
            val aliasEqualTarget = aliasEqualTarget(bookKey, equalities, contradictions,
                ownTargets + listOfNotNull(previous), cannotPairs, nameHints, aliasEqualHints)
            val proofHintOnly = aliasEqualTarget != null &&
                aliasEqualTarget.id in aliasEqualHints && aliasEqualTarget.id !in ownTargets
            if (aliasEqualTarget != null && (isAllowed(speaker, aliasEqualTarget.id) ||
                    (proofHintOnly && isFreeForProof(speaker, aliasEqualTarget.id)))
            ) {
                claim(speaker, aliasEqualTarget.id)
                if (collect != null) return@forEach
                // 仅经批内证明衍生称呼才认到的身份：本批只能写弱别名，等正文证明提升。
                if (proofHintOnly) proofHintGroups.add(speaker.localKey)
                val matched = equalities.filter { proof ->
                    uniqueAliasTarget(bookKey, listOf(proof.objectText), contradictions)?.id == aliasEqualTarget.id ||
                        aliasEqualTarget.id in nameHints?.ids(listOf(proof.objectText)).orEmpty()
                }
                val evidenceIds = matched.map { it.id }
                val decisionId = charDecision(
                    bookKey = bookKey,
                    speaker = speaker,
                    candidates = listOf(aliasEqualTarget.id),
                    verdict = RaVerdict.SAME,
                    chosen = aliasEqualTarget.id,
                    confidence = 1f,
                    reason = "正文等价证据链接",
                    evidenceIds = evidenceIds,
                )
                if (persistAliases) {
                    // 先登记弱称呼，只有明确引用到的两个称呼才能由正文证明提升。
                    characters.attachAliasesIfAbsent(bookKey, aliasEqualTarget.id, speaker.surfaceNames + speaker.primaryName,
                        currentChapter, source = RaCharacterAlias.BATCH_LINK_SOURCE)
                }
                // 新证据命中正式人物：回溯合并此前同称呼的临时人物
                mergeRelatedProvisionals(
                    bookKey = bookKey,
                    speaker = speaker,
                    target = aliasEqualTarget,
                    evidenceIds = evidenceIds,
                    decisionId = decisionId,
                    cannotPairs = cannotPairs,
                    excluded = blocked(speaker),
                )
                resolutions[speaker.localKey] = link(
                    bookKey = bookKey,
                    chapterIndex = currentChapter,
                    speaker = speaker,
                    target = aliasEqualTarget,
                    candidateIds = listOf(aliasEqualTarget.id),
                    persistAliases = false,
                )
                return@forEach
            }

            // R6：路人不参与跨章确定性快链与候选裁决。
            // 只有原文明确的 ALIAS_EQUAL（A 即 B）才允许跨章认亲；否则一律本章新建，
            // 避免两章各一个「弟子A」因同名被合并成同一人物（01 §4.2）。
            if (speaker.roleType == "路人") {
                if (collect != null) return@forEach
                val character = createCharacter(currentChapter, speaker, RaCharacterStatus.ACTIVE)
                created.add(character)
                resolutions[speaker.localKey] = Resolution(
                    characterId = character.id,
                    resolution = RaResolution.RESOLVED,
                    created = true,
                )
                claim(speaker, character.id)
                return@forEach
            }

            // ①b 非泛称称呼精确命中且唯一 ACTIVE
            val exactProofHints = HashSet<String>()
            val exactTargets = exactTargets(bookKey, speaker, contradictions, nameHints, exactProofHints)
            if (exactTargets.size == 1 && isAllowed(speaker, exactTargets.first().id) &&
                !conflictsWithIdentity(exactTargets.first().id)
            ) {
                val target = exactTargets.first()
                claim(speaker, target.id)
                if (collect != null) return@forEach
                if (target.id in exactProofHints) proofHintGroups.add(speaker.localKey)
                resolutions[speaker.localKey] = link(
                    bookKey = bookKey,
                    chapterIndex = currentChapter,
                    speaker = speaker,
                    target = target,
                    candidateIds = listOf(target.id),
                    persistAliases = persistAliases,
                )
                return@forEach
            }

            // ② 候选召回；排除同场已链接人物、本章明确反证的人物
            val blockedByContradiction = contradictionIds(bookKey, contradictions) + blocked(speaker) +
                cannotPairs.flatMap { (a, b) ->
                    listOfNotNull(a.takeIf(::conflictsWithIdentity), b.takeIf(::conflictsWithIdentity))
                }
            val candidates = recallCandidates(
                bookKey = bookKey,
                speaker = speaker,
                evidence = verifiedMain,
                exclude = occupied(speaker) + blockedByContradiction,
            )
            // 首次快链与候选召回之间，另一章可能刚发布了同一人物。
            // 只复核“原来无精确命中”的窄时序，沿用全部快链/反证/同章占用条件。
            if (exactTargets.isEmpty() && candidates.isNotEmpty()) {
                val recheckProofHints = HashSet<String>()
                val published = exactTargets(bookKey, speaker, contradictions, nameHints, recheckProofHints)
                    .singleOrNull()?.takeIf { target ->
                        isAllowed(speaker, target.id) && target.id !in blockedByContradiction &&
                            !conflictsWithIdentity(target.id)
                    }
                if (published != null) {
                    claim(speaker, published.id)
                    if (collect != null) return@forEach
                    if (published.id in recheckProofHints) proofHintGroups.add(speaker.localKey)
                    resolutions[speaker.localKey] = link(
                        bookKey = bookKey,
                        chapterIndex = currentChapter,
                        speaker = speaker,
                        target = published,
                        candidateIds = listOf(published.id),
                        persistAliases = persistAliases,
                    )
                    return@forEach
                }
            }
            val sameNameCount = candidates.count {
                RaNameUtils.normalize(it.character.displayName) == RaNameUtils.normalize(speaker.primaryName)
            }
            if (sameNameCount >= 3) {
                // 同名已出现多个 ACTIVE：身份不足，不再新建 ACTIVE；
                // 仅当旧临时人物的候选集合与本章候选有交集时才复用（可追踪依据，不按名字硬并）
                val candidateIds = candidates.map { it.character.id }
                val reusable = findReusableProvisional(bookKey, speaker, candidateIds, occupied(speaker) + blocked(speaker))
                if (collect != null) {
                    reusable?.let { claim(speaker, it.id) }
                    return@forEach
                }
                val character = reusable ?: createCharacter(currentChapter, speaker, RaCharacterStatus.PROVISIONAL)
                if (reusable == null) created.add(character)
                charDecision(
                    bookKey = bookKey,
                    speaker = speaker,
                    candidates = candidates.map { it.character.id },
                    verdict = RaVerdict.UNKNOWN,
                    chosen = character.id,
                    confidence = 0f,
                    reason = "同名多实体且无区分证据",
                    evidenceIds = verifiedMain.map { it.id },
                )
                resolutions[speaker.localKey] = Resolution(
                    characterId = character.id,
                    resolution = RaResolution.PROVISIONAL,
                    created = reusable == null,
                    candidateIds = candidateIds,
                )
                claim(speaker, character.id)
                return@forEach
            }
            when {
                candidates.isEmpty() -> {
                    if (collect != null) return@forEach
                    // 同名对象被同章占用/排除，不等于“已证实是新人”：先建临时人物待定
                    val ambiguous = exactTargets.isNotEmpty()
                    val character = createCharacter(
                        currentChapter, speaker,
                        if (ambiguous) RaCharacterStatus.PROVISIONAL else RaCharacterStatus.ACTIVE,
                        reuseConcurrent = !ambiguous,
                        blocked = blockedByContradiction,
                    )
                    created.add(character)
                    if (ambiguous) {
                        charDecision(
                            bookKey = bookKey,
                            speaker = speaker,
                            candidates = exactTargets.map { it.id },
                            verdict = RaVerdict.UNKNOWN,
                            chosen = character.id,
                            confidence = 0f,
                            reason = "同名候选被同章占用，身份未定",
                            evidenceIds = verifiedMain.map { it.id },
                        )
                    }
                    resolutions[speaker.localKey] = Resolution(
                        characterId = character.id,
                        resolution = if (ambiguous) RaResolution.PROVISIONAL else RaResolution.RESOLVED,
                        created = true,
                        candidateIds = exactTargets.map { it.id },
                    )
                    claim(speaker, character.id)
                }
                else -> {
                    pending.add(
                        Pending(
                            speaker = speaker,
                            evidence = verifiedMain,
                            candidates = candidates,
                            contextText = contextBySpeaker[speaker.localKey].orEmpty(),
                            chapters = chaptersOf(speaker),
                        ),
                    )
                }
            }
        }

        if (collect != null) {
            collect.addAll(pending)
            return ChapterResult(emptyMap(), emptyList())
        }
        // 只消费事务外已完成、且仍与当前候选和证据一致的裁决。
        pending.forEach { item ->
            val answer = answers[item.key()]
            val candidateIds = item.candidates.map { it.character.id }
            if (answer == null) {
                // A 策略：没有裁决能力时保持独立临时人物；不以同名强行复用
                val character = createCharacter(item.chapterIndex, item.speaker, RaCharacterStatus.PROVISIONAL)
                created.add(character)
                charDecision(
                    bookKey = bookKey,
                    speaker = item.speaker,
                    candidates = candidateIds,
                    verdict = RaVerdict.UNKNOWN,
                    chosen = character.id,
                    confidence = 0f,
                    reason = "裁决未执行（未配置 resolve 模型或调用失败）",
                    evidenceIds = item.evidence.map { it.id },
                )
                resolutions[item.speaker.localKey] = Resolution(
                    characterId = character.id,
                    resolution = RaResolution.PROVISIONAL,
                    created = true,
                    candidateIds = candidateIds,
                )
                claim(item.speaker, character.id)
                return@forEach
            }
            when {
                answer.verdict == RaVerdict.SAME &&
                    answer.confidence >= 0.75f &&
                    answer.characterId != null -> {
                    val target = characters.character(answer.characterId)
                    val blockedByOwnConstraint = target != null &&
                        item.speaker.characterId != null &&
                        isCannot(item.speaker.characterId, target.id)
                    val linkedSameWithEvidence = target != null &&
                        target.id in occupied(item.speaker) &&
                        answer.evidenceQuotes.isNotEmpty()
                    if (target != null && (isAllowed(item.speaker, target.id) || linkedSameWithEvidence) &&
                        target.id in candidateIds && target.id !in blocked(item.speaker) && !blockedByOwnConstraint
                    ) {
                        val decisionId = charDecision(
                            bookKey = bookKey,
                            speaker = item.speaker,
                            candidates = candidateIds,
                            verdict = RaVerdict.SAME,
                            chosen = target.id,
                            confidence = answer.confidence,
                            reason = answer.reason,
                            evidenceIds = item.evidence.map { it.id },
                            modelId = answer.modelId,
                        )
                        // A 策略回溯：若同一称呼已有独立临时人物，确认同人后带证据链合并
                        if (target.status == RaCharacterStatus.ACTIVE) {
                            item.candidates.firstOrNull {
                                it.character.status == RaCharacterStatus.PROVISIONAL &&
                                    it.character.id !in blocked(item.speaker) &&
                                    !isCannot(it.character.id, target.id) && nameOverlap(it.character, item.speaker)
                            }?.let { provisional ->
                                runCatching {
                                    characters.mergeCharactersAsAi(
                                        provisional.character.id,
                                        target.id,
                                        "AI 复审确认同人",
                                        item.evidence.map { it.id },
                                        decisionId,
                                    )
                                }
                            }
                        }
                        val resolution = link(
                            bookKey = bookKey,
                            chapterIndex = item.chapterIndex,
                            speaker = item.speaker,
                            target = target,
                            candidateIds = candidateIds,
                            persistAliases = persistAliases,
                        )
                        resolutions[item.speaker.localKey] = resolution.copy(
                            candidateIds = candidateIds,
                        )
                        claim(item.speaker, target.id)
                    } else {
                        val character = createCharacter(item.chapterIndex, item.speaker, RaCharacterStatus.PROVISIONAL)
                        created.add(character)
                        charDecision(
                            bookKey = bookKey,
                            speaker = item.speaker,
                            candidates = candidateIds,
                            verdict = RaVerdict.UNKNOWN,
                            chosen = character.id,
                            confidence = answer.confidence,
                            reason = "SAME目标已被本章其他说话人占用或与本章约束冲突",
                            evidenceIds = item.evidence.map { it.id },
                            modelId = answer.modelId,
                        )
                        resolutions[item.speaker.localKey] = Resolution(
                            characterId = character.id,
                            resolution = RaResolution.PROVISIONAL,
                            created = true,
                            candidateIds = candidateIds,
                        )
                        claim(item.speaker, character.id)
                    }
                }
                answer.verdict == RaVerdict.DIFFERENT -> {
                    val evidenceIds = item.evidence.map { it.id }
                    val character = createCharacter(item.chapterIndex, item.speaker, RaCharacterStatus.ACTIVE)
                    created.add(character)
                    // 新建人物与每个被否定候选建立 CANNOT
                    item.candidates.forEach { candidate ->
                        characters.saveCannotLink(
                            bookKey = bookKey,
                            aCharacterId = character.id,
                            bCharacterId = candidate.character.id,
                            source = "ai",
                            evidenceIds = evidenceIds,
                        )
                    }
                    charDecision(
                        bookKey = bookKey,
                        speaker = item.speaker,
                        candidates = candidateIds,
                        verdict = RaVerdict.DIFFERENT,
                        chosen = character.id,
                        confidence = answer.confidence,
                        reason = answer.reason,
                        evidenceIds = evidenceIds,
                        modelId = answer.modelId,
                    )
                    resolutions[item.speaker.localKey] = Resolution(
                        characterId = character.id,
                        resolution = RaResolution.RESOLVED,
                        created = true,
                        candidateIds = candidateIds,
                    )
                    claim(item.speaker, character.id)
                }
                else -> {
                    // A 策略：UNKNOWN/低置信保留临时身份；同称呼组最多复用 3 次，达到上限后保持待定
                    val character = createCharacter(item.chapterIndex, item.speaker, RaCharacterStatus.PROVISIONAL)
                    created.add(character)
                    val linked = Resolution(
                        characterId = character.id,
                        resolution = RaResolution.PROVISIONAL,
                        created = true,
                        candidateIds = candidateIds,
                    )
                    charDecision(
                        bookKey = bookKey,
                        speaker = item.speaker,
                        candidates = candidateIds,
                        verdict = RaVerdict.UNKNOWN,
                        chosen = character.id,
                        confidence = answer.confidence,
                        reason = answer.reason,
                        evidenceIds = item.evidence.map { it.id },
                        modelId = answer.modelId,
                    )
                    resolutions[item.speaker.localKey] = linked
                    claim(item.speaker, character.id)
                }
            }
        }

        val mentionResolutions = if (collect == null && persistAliases) {
            resolveTextMentions(bookKey, mentions.map { chapterIndex to it }, evidenceBySubject)
        } else emptyMap()
        if (collect == null && persistAliases && evidence.any { it.type == RaEvidenceType.ALIAS_EQUAL }) {
            val byId = speakers.mapNotNull { speaker -> resolutions[speaker.localKey]?.let { speaker.id to it } }.toMap()
            val knownMentions = mentions.filter { it.id in mentionResolutions }.map {
                chapterIndex to it.toSpeakerForLookup().withoutProofObjects(evidenceBySubject[it.id].orEmpty())
            }
            registerTextAliases(bookKey, speakersToResolve.map { chapterIndex to it } + knownMentions,
                verifiedBySpeaker, byId + mentionResolutions, cannotPairs)
        }

        if (collect == null && persistAliases) {
            // Keep ordinary mentions on the existing weak-link path.
            for (mention in mentions) {
                val proofs = verifiedBySpeaker[mention.id].orEmpty()
                if (proofs.any { it.type == RaEvidenceType.ALIAS_EQUAL }) continue
                val speaker = mention.toSpeakerForLookup().withoutProofObjects(evidenceBySubject[mention.id].orEmpty())
                val target = exactTargets(bookKey, speaker, proofs.objectsOf(RaEvidenceType.CONTRADICTION), nameHints)
                    .singleOrNull { it.id !in occupancy[chapterIndex].orEmpty() } ?: continue
                attachLinkedAliases(bookKey, target.id, speaker.surfaceNames + speaker.primaryName, chapterIndex)
            }
        }
        return ChapterResult(resolutions, created, mentionResolutions, proofHintGroups)
    }

    private suspend fun resolveTextMentions(
        bookKey: String,
        mentions: List<Pair<Int, RaLocalMention>>,
        evidence: Map<String, List<RaEvidence>>,
    ): Map<String, Resolution> = buildMap {
        for ((chapter, mention) in mentions) {
            val proofs = evidence[mention.id].orEmpty().filter { it.verified && it.scope == RaEvidenceScope.MAIN_TEXT &&
                it.sourceChapter == chapter + 1 }
            val speaker = mention.toSpeakerForLookup().withoutProofObjects(evidence[mention.id].orEmpty())
            if (proofs.none { it.type == RaEvidenceType.ALIAS_EQUAL }) continue
            val target = uniqueAliasTarget(bookKey, speaker.surfaceNames + speaker.primaryName,
                proofs.objectsOf(RaEvidenceType.CONTRADICTION))?.takeIf { it.status == RaCharacterStatus.ACTIVE }
                ?: continue
            put(mention.id, Resolution(target.id, RaResolution.RESOLVED, false))
        }
    }

    /** 兼容单 speaker 入口（旧单测/调用方）。 */
    suspend fun resolve(
        bookKey: String,
        chapterIndex: Int,
        speaker: RaLocalSpeaker,
    ): Resolution {
        val result = resolveChapter(
            bookKey = bookKey,
            chapterIndex = chapterIndex,
            chapterLabel = "",
            speakers = listOf(speaker),
            mentions = emptyList(),
            evidence = emptyList(),
        )
        return result.resolutions[speaker.localKey]
            ?: Resolution("", RaResolution.PENDING, false)
    }

    suspend fun resolveBatch(
        bookKey: String,
        chapters: List<BatchChapterInput>,
        context: AiSchedulerContext? = null,
    ): Map<String, Resolution> {
        val answers = prepareBatch(bookKey, chapters, context)
        return bookLock(bookKey).withLock { applyBatch(bookKey, chapters, answers) }
    }

    internal suspend fun prepareBatch(
        bookKey: String,
        chapters: List<BatchChapterInput>,
        context: AiSchedulerContext?,
    ): Map<ArbitrationKey, IdentityAnswer> {
        if (arbiter == null || chapters.isEmpty()) return emptyMap()
        val pending = ArrayList<Pending>()
        applyBatch(bookKey, chapters, emptyMap(), collect = pending)
        val first = chapters.minBy { it.chapterIndex }
        val last = chapters.maxBy { it.chapterIndex }
        val label = if (first.chapterIndex == last.chapterIndex) first.chapterLabel else "${first.chapterLabel}~${last.chapterLabel}"
        return decideAll(bookKey, label, pending, context)
    }

    internal suspend fun applyBatch(
        bookKey: String,
        chapters: List<BatchChapterInput>,
        answers: Map<ArbitrationKey, IdentityAnswer>,
    ): Map<String, Resolution> = applyBatch(bookKey, chapters, answers, collect = null)

    /** 同次响应的 bkey 是聚合线索，各章的原文和已确认身份优先。 */
    private suspend fun applyBatch(
        bookKey: String,
        chapters: List<BatchChapterInput>,
        answers: Map<ArbitrationKey, IdentityAnswer>,
        collect: MutableList<Pending>?,
    ): Map<String, Resolution> {
        if (chapters.isEmpty()) return emptyMap()
        val ordered = chapters.sortedBy { it.chapterIndex }
        val evidenceBySpeaker = ordered.flatMap { it.evidence }.groupBy { it.subjectLocalId }
        val speakersByChapter = ordered.flatMap { chapter ->
            chapter.speakers.map { chapter.chapterIndex to it.withoutProofObjects(evidenceBySpeaker[it.id].orEmpty()) }
        }
        val publishChapters = ordered.filter { it.publish }.mapTo(HashSet()) { it.chapterIndex }
        val chapterLabels = ordered.associate { it.chapterIndex to it.chapterLabel }
        val finalIds = ordered.flatMap { it.speakers }.mapNotNull { it.characterId }.distinct()
            .associateWith { characters.finalCharacterId(it) }
        val cannotPairs = cannotPairs(bookKey)
        val mentions = ordered.filter { it.publish }.flatMap { chapter ->
            chapter.mentions.map { chapter.chapterIndex to it }
        }
        val mentionSubjects = mentions.map { (chapter, mention) ->
            chapter to mention.toSpeakerForLookup().withoutProofObjects(evidenceBySpeaker[mention.id].orEmpty())
        }
        val recorded = HashSet<Triple<String, String, String>>()
        val anchoredMentions = if (collect == null) resolveTextMentions(bookKey, mentions, evidenceBySpeaker) else emptyMap()
        if (anchoredMentions.isNotEmpty()) {
            // Give verified narration a chance to establish aliases before allocating speaker IDs.
            // Existing bindings and independently anchored speaker claims can still veto an alias.
            val speakersWithOwners = speakersByChapter.mapNotNull { (chapter, speaker) ->
                val previous = speaker.characterId?.let(finalIds::get)
                val proofs = evidenceBySpeaker[speaker.id].orEmpty().filter {
                    it.verified && it.scope == RaEvidenceScope.MAIN_TEXT && it.sourceChapter == chapter + 1
                }
                val denials = proofs.objectsOf(RaEvidenceType.CONTRADICTION)
                val names = speaker.surfaceNames + speaker.primaryName
                val equalities = speaker.textEqualities(proofs)
                val proofTarget = if (previous == null && equalities.isNotEmpty()) {
                    val owners = namedCharacters(bookKey, names).mapTo(HashSet()) { it.id }
                    aliasEqualTarget(bookKey, equalities, denials, owners, cannotPairs)?.id
                } else null
                val actor = previous ?: proofTarget ?: uniqueAliasTarget(bookKey, names, denials)?.id
                actor?.let { speaker.id to Resolution(it, speaker.resolution, false) }
            }.toMap()
            val subjects = speakersByChapter + mentionSubjects
            registerTextAliases(bookKey, subjects, evidenceBySpeaker, speakersWithOwners + anchoredMentions, cannotPairs,
                eligible = subjects.filter { (chapter, speaker) ->
                    chapter in publishChapters || speaker.characterId != null
                }.mapTo(HashSet()) { it.second.id },
                onlyWriters = anchoredMentions.keys, recorded = recorded)
        }
        val proposedGroups = LinkedHashMap<String, MutableList<Pair<Int, RaLocalSpeaker>>>()
        val byChapter = ordered.associateBy { it.chapterIndex }
        for ((chapter, speaker) in speakersByChapter) {
            val key = if (speaker.roleType == "路人" || speaker.batchEntityId.isNullOrBlank()) {
                "solo:${speaker.id}"
            } else {
                "batch:${byChapter.getValue(chapter).batchId ?: speaker.analysisId}#${speaker.batchEntityId}"
            }
            proposedGroups.getOrPut(key) { ArrayList() }.add(chapter to speaker)
        }
        val groups = LinkedHashMap<String, List<Pair<Int, RaLocalSpeaker>>>()
        val separated = HashMap<String, MutableSet<String>>()
        val contextTargets = HashMap<String, RaCharacter>()
        val independentTargets = HashMap<String, String>()
        val confirmationEdges = HashMap<String, List<ProofEdge>>()
        val reverseTargets = HashMap<String, String>()
        val independentAnchors = HashSet<String>()
        val weakGroups = HashSet<String>()
        val revisions = HashMap<String, List<String>>()
        proposedGroups.forEach { (key, members) ->
            val verifiedByMember = members.associate { (_, speaker) ->
                speaker.id to evidenceBySpeaker[speaker.id].orEmpty().filter {
                    it.verified && it.scope == RaEvidenceScope.MAIN_TEXT
                }
            }
            val names = members.associate { (_, speaker) ->
                speaker.id to RaNameUtils.normalizeAll(speaker.surfaceNames + speaker.primaryName)
            }
            val equalities = members.associate { (_, speaker) ->
                speaker.id to speaker.textEqualities(verifiedByMember.getValue(speaker.id))
            }
            val equalNames = equalities.mapValues { (_, evidence) ->
                RaNameUtils.normalizeAll(evidence.objectsOf(RaEvidenceType.ALIAS_EQUAL))
            }
            val denials = verifiedByMember.mapValues { (_, evidence) -> evidence.objectsOf(RaEvidenceType.CONTRADICTION) }
            val deniedNames = denials.mapValues { (_, texts) -> RaNameUtils.normalizeAll(texts) }
            val deniedIds = denials.mapValues { (_, texts) -> contradictionIds(bookKey, texts) }
            val exactByMember = members.associate { (_, speaker) ->
                speaker.id to exactTargets(bookKey, speaker, denials.getValue(speaker.id))
            }
            val namedOwners = if (cannotPairs.isEmpty()) emptyMap() else members.associate { (_, speaker) ->
                speaker.id to namedCharacters(bookKey, speaker.surfaceNames + speaker.primaryName).map { it.id }.toSet()
            }
            val targets = members.associate { (_, speaker) ->
                val contradictions = denials.getValue(speaker.id)
                val stored = speaker.characterId?.takeUnless { speaker.resolution == RaResolution.BATCH_LINKED }
                    ?.let(finalIds::get)
                val claims = equalities.getValue(speaker.id)
                val subjectIds = namedOwners[speaker.id].orEmpty()
                val equalityTarget = aliasEqualTarget(bookKey, claims, contradictions,
                    subjectIds + listOfNotNull(stored), cannotPairs)
                val target = stored?.let { characters.character(it) } ?: equalityTarget
                    ?: exactByMember.getValue(speaker.id).singleOrNull()
                target?.let {
                    independentTargets[speaker.id] = it.id
                    if (hasIndependentAlias(bookKey, it.id, speaker.surfaceNames + speaker.primaryName)) {
                        independentAnchors.add(speaker.id)
                    }
                }
                if (equalityTarget != null && exactByMember.getValue(speaker.id).none { it.id == equalityTarget.id }) {
                    reverseTargets[speaker.id] = equalityTarget.id
                }
                speaker.id to target
            }
            fun denies(a: String, b: String): Boolean {
                val denied = deniedNames.getValue(a)
                if (names.getValue(b).any { it in denied } || equalNames.getValue(b).any { it in denied }) return true
                val target = targets[b] ?: return false
                return target.id in deniedIds.getValue(a) || denials.getValue(a).any { matchesText(target, it) }
            }
            fun hasCannotCandidate(member: String, targetId: String?): Boolean =
                targetId != null && targets[member] == null && namedOwners[member].orEmpty().any {
                    pairOf(it, targetId) in cannotPairs
                }
            var conflict = false
            for (i in members.indices) {
                val (chapter, first) = members[i]
                for ((otherChapter, second) in members.subList(i + 1, members.size)) {
                    val a = first.id
                    val b = second.id
                    val idA = targets[a]?.id
                    val idB = targets[b]?.id
                    if (chapter == otherChapter || denies(a, b) || denies(b, a) ||
                        hasCannotCandidate(a, idB) || hasCannotCandidate(b, idA) ||
                        (idA != null && idB != null && idA != idB)
                    ) {
                        separated.getOrPut(a) { HashSet() }.add(b)
                        separated.getOrPut(b) { HashSet() }.add(a)
                        conflict = true
                    }
                }
            }
            val components = members.map { mutableListOf(it) }.toMutableList()
            val proofEdges = ArrayList<ProofEdge>()
            fun join(a: String, b: String): Boolean {
                val first = components.first { group -> group.any { it.second.id == a } }
                val second = components.first { group -> group.any { it.second.id == b } }
                if (first === second) return true
                if (first.any { (_, x) -> second.any { (_, y) -> y.id in separated[x.id].orEmpty() } }) return false
                first.addAll(second)
                components.remove(second)
                return true
            }
            suspend fun unambiguousName(peers: List<RaLocalSpeaker>, name: String): Boolean =
                name.isNotEmpty() && peers.all {
                    RaNameUtils.normalize(it.primaryName) == name && !isGeneric(it.primaryName) &&
                        exactByMember.getValue(it.id).size <= 1
                } && peers.flatMap { peer ->
                    listOfNotNull(independentTargets[peer.id]) + exactByMember.getValue(peer.id).map { it.id }
                }.distinct().size <= 1 && peers.none { a -> peers.any { b -> b.id in separated[a.id].orEmpty() } }

            for ((_, speaker) in members) {
                for (proof in equalities.getValue(speaker.id)) {
                    val alias = RaNameUtils.normalize(proof.objectText)
                    if (alias.isEmpty() || isGeneric(proof.objectText) || alias in deniedNames.getValue(speaker.id)) continue
                    val peers = members.map { it.second }.filter { it.id != speaker.id && alias in names.getValue(it.id) }
                    if (peers.size > 1 && !unambiguousName(peers, alias)) continue
                    for (peer in peers) {
                        if (join(speaker.id, peer.id)) proofEdges.add(ProofEdge(speaker.id, peer.id, proof.id))
                    }
                }
            }
            // The proof's subject can be a later mention of the character that seeded the group.
            // Equal names alone never promote a bkey or bridge a separated component.
            if (!conflict) {
                members.map { it.second }.groupBy { RaNameUtils.normalize(it.primaryName) }.forEach { (name, peers) ->
                    val peerIds = peers.mapTo(HashSet()) { it.id }
                    if (peers.size > 1 && unambiguousName(peers, name) && components.any { component ->
                            component.any { member -> proofEdges.any { it.from == member.second.id } } &&
                                component.any { it.second.id in peerIds }
                        }
                    ) {
                        peers.drop(1).forEach {
                            if (join(peers.first().id, it.id)) proofEdges.add(ProofEdge(peers.first().id, it.id))
                        }
                    }
                }
            }
            // An answer may reuse B1 for unrelated speakers in independently completed chapters.
            // Two distinct verified speaking names need a text proof or an independent shared owner.
            for (i in components.indices) {
                for (other in components.subList(i + 1, components.size)) {
                    for ((_, first) in components[i]) for ((_, second) in other) {
                        val a = first.id
                        val b = second.id
                        val owner = targets[a]?.id
                        if ((owner != null && owner == targets[b]?.id) ||
                            names.getValue(a).any { it in names.getValue(b) }
                        ) continue
                        if (verifiedByMember.getValue(a).any { it.type == RaEvidenceType.SPEAKER_ATTRIBUTION } &&
                            verifiedByMember.getValue(b).any { it.type == RaEvidenceType.SPEAKER_ATTRIBUTION }
                        ) {
                            separated.getOrPut(a) { HashSet() }.add(b)
                            separated.getOrPut(b) { HashSet() }.add(a)
                            conflict = true
                        }
                    }
                }
            }
            val resolvingThisGroup = members.any { it.first in publishChapters }
            for (component in components) {
                val ids = component.mapTo(LinkedHashSet()) { it.second.id }
                val edges = proofEdges.filter { it.from in ids && it.to in ids }
                ids.forEach { confirmationEdges[it] = edges }
                if (!resolvingThisGroup) continue
                val independentId = ids.mapNotNull(independentTargets::get).distinct().singleOrNull()
                val sameProof = ids.flatMap { verifiedByMember.getValue(it) }
                    .filter { it.type == RaEvidenceType.ALIAS_EQUAL }
                for ((_, speaker) in component) {
                    if (speaker.resolution != RaResolution.BATCH_LINKED) continue
                    val oldId = speaker.characterId ?: continue
                    if (finalIds[oldId] != oldId) continue
                    // A verified denial also applies to compatible peers joined by explicit alias evidence.
                    val formerAnchors = components.filter { other ->
                        other !== component && other.any { independentTargets[it.second.id] == oldId }
                    }.flatten().map { it.second.id }
                    val oldCharacter = characters.character(oldId) ?: continue
                    val refutingMembers = LinkedHashSet<String>()
                    for (id in ids) {
                        if (oldId in deniedIds.getValue(id) || denials.getValue(id).any { matchesText(oldCharacter, it) }) {
                            refutingMembers.add(id)
                        }
                        for (anchor in formerAnchors) {
                            if (denies(id, anchor)) refutingMembers.add(id)
                            if (denies(anchor, id)) refutingMembers.add(anchor)
                        }
                    }
                    val refutations = refutingMembers.flatMap { verifiedByMember.getValue(it) }
                        .filter { it.type == RaEvidenceType.CONTRADICTION }
                    val aliasProvesDifferentTarget = independentId != null && independentId != oldId && sameProof.isNotEmpty()
                    if (refutations.isNotEmpty() || aliasProvesDifferentTarget) {
                        revisions[speaker.id] = (sameProof + refutations).map { it.id }.distinct()
                        conflict = true
                    }
                }
            }
            if (!conflict) {
                groups[key] = members
                if (members.size > 1) weakGroups.add(key)
            } else {
                // A conflicting bkey cannot join anybody by itself. Keep compatible ALIAS_EQUAL edges.
                components.forEach { group ->
                    group.sortBy { it.first }
                    groups["solo:${group.first().second.id}"] = group
                }
            }
            members.forEach { (chapter, speaker) ->
                if (chapter !in publishChapters) targets[speaker.id]?.let { contextTargets[speaker.id] = it }
            }
        }
        val syntheticSpeakers = ArrayList<RaLocalSpeaker>()
        val syntheticEvidence = ArrayList<RaEvidence>()
        val hintMembers = HashMap<String, List<HintMember>>()
        val contexts = HashMap<String, String>()
        val out = LinkedHashMap<String, Resolution>()
        val groupsToResolve = LinkedHashMap<String, List<Pair<Int, RaLocalSpeaker>>>()
        val occupied = HashMap<Int, MutableSet<String>>()
        val rejected = HashMap<String, Set<String>>()
        val separateFrom = HashMap<String, Set<String>>()
        val groupBySpeaker = groups.flatMap { (key, members) -> members.map { it.second.id to key } }.toMap()

        suspend fun assign(
            key: String,
            members: List<Pair<Int, RaLocalSpeaker>>,
            result: Resolution,
            seed: String? = null,
            proofHint: Boolean = false,
        ) {
            val anchors = (independentTargets.filter { (id, target) ->
                target == result.characterId && id in independentAnchors
            }.keys + listOfNotNull(seed))
                .filterNotTo(HashSet()) { it in revisions }
            fun proofOf(speaker: RaLocalSpeaker): List<Set<String>> {
                val edges = confirmationEdges[speaker.id].orEmpty()
                return confirmationPaths(speaker.id, anchors, edges)
            }

            suspend fun recordProof(speaker: RaLocalSpeaker, evidenceIds: List<String>, reassigned: Boolean) {
                characters.saveDecision(bookKey, speaker, listOf(speaker.characterId ?: result.characterId),
                    if (reassigned) RaVerdict.DIFFERENT.storageValue else RaVerdict.SAME.storageValue,
                    result.characterId, 1f, if (reassigned) BATCH_BINDING_REVISION else BATCH_BINDING_CONFIRMATION, "", evidenceIds)
            }

            val seedSpeaker = members.firstOrNull { it.second.id == seed }?.second
            val uniqueSeedName = seedSpeaker?.takeIf {
                exactTargets(bookKey, it.copy(surfaceNames = emptyList()), emptyList()).singleOrNull()?.id == result.characterId
            }?.let { RaNameUtils.normalize(it.primaryName) }
            for ((chapter, speaker) in members) {
                val proof = proofOf(speaker)
                val independent = independentTargets[speaker.id] == result.characterId || speaker.id == seed ||
                    (key in weakGroups && speaker.id !in revisions && RaNameUtils.normalize(speaker.primaryName) == uniqueSeedName)
                val resolution = if (key in weakGroups && !independent && proof.isEmpty()) {
                    RaResolution.BATCH_LINKED
                } else result.resolution
                val revision = revisions[speaker.id]
                val proofs = if (revision != null) listOf(revision.toSet())
                    else proof.takeIf { !independent && resolution == RaResolution.RESOLVED }.orEmpty()
                val names = speaker.surfaceNames + speaker.primaryName
                characters.attachAliasesIfAbsent(bookKey, result.characterId, names, chapter, source = when {
                    resolution == RaResolution.BATCH_LINKED -> RaCharacterAlias.BATCH_LINK_SOURCE
                    proofs.isNotEmpty() -> RaCharacterAlias.BATCH_PROOF_SOURCE
                    // 只凭批内证明衍生称呼认到的身份：先落弱别名，等 registerTextAliases 用证明提升。
                    proofHint -> RaCharacterAlias.BATCH_LINK_SOURCE
                    reverseTargets[speaker.id] == result.characterId ||
                        (independentTargets[speaker.id] == result.characterId && speaker.id !in independentAnchors) ->
                        RaCharacterAlias.BATCH_LINK_SOURCE
                    else -> "ai"
                })
                proofs.forEach { recordProof(speaker, it.toList(), revision != null) }
                out[speaker.id] = result.copy(resolution = resolution)
            }
            if (result.resolution != RaResolution.RESOLVED) return
            for ((chapter, speaker) in groups.getValue(key)) {
                val existing = out[speaker.id] ?: continue
                if (existing.resolution != RaResolution.BATCH_LINKED || speaker.characterId != result.characterId ||
                    existing.characterId != result.characterId || speaker.id in revisions || members.any { it.second.id == speaker.id }
                ) continue
                val proof = proofOf(speaker)
                if (proof.isEmpty()) continue
                characters.attachAliasesIfAbsent(bookKey, result.characterId, speaker.surfaceNames + speaker.primaryName,
                    chapter, source = RaCharacterAlias.BATCH_PROOF_SOURCE)
                proof.forEach { recordProof(speaker, it.toList(), reassigned = false) }
                out[speaker.id] = existing.copy(resolution = RaResolution.RESOLVED)
            }
        }

        groups.values.flatten().forEach { (chapter, speaker) ->
            if (speaker.id in revisions) return@forEach
            val id = speaker.characterId?.let(finalIds::get) ?: return@forEach
            out[speaker.id] = Resolution(id, speaker.resolution, false)
            occupied.getOrPut(chapter) { HashSet() }.add(id)
        }
        // 按各组合成说话人的最小出场章号稳定排序：B1/B2 的编号顺序不能压过章序，
        // 否则先解析的后章说话人看不到前章已核验的称呼。
        groups.entries.sortedBy { (_, members) -> members.minOf { it.first } }.forEach { (key, members) ->
            val pending = members.filter { (chapter, speaker) ->
                speaker.id in revisions || (chapter in publishChapters && speaker.id !in out)
            }
            if (pending.isEmpty()) return@forEach
            val separateIds = members.flatMap { (_, speaker) -> separated[speaker.id].orEmpty() }.toSet()
            val anchorIds = members.mapNotNull { (_, speaker) ->
                out[speaker.id]?.characterId ?: contextTargets[speaker.id]?.id
            }.toSet()
            val separatedTargets = separateIds.mapNotNull { out[it]?.characterId ?: contextTargets[it]?.id }.toSet()
            val excluded = separatedTargets + pending.mapNotNull { (_, speaker) ->
                speaker.characterId?.takeIf { speaker.id in revisions }?.let(finalIds::get)
            }
            val candidate = anchorIds.singleOrNull()?.takeUnless { it in excluded }?.let { characters.character(it) }
            if (candidate != null && pending.none { (chapter, _) -> candidate.id in occupied[chapter].orEmpty() }) {
                if (collect == null) {
                    val (chapter, speaker) = pending.first()
                    assign(key, pending, link(bookKey, chapter, speaker, candidate, listOf(candidate.id), persistAliases = false))
                }
                pending.forEach { (chapter, _) -> occupied.getOrPut(chapter) { HashSet() }.add(candidate.id) }
                return@forEach
            }
            // 拒绝的锚点不再从称呼快链重新进入。
            val rejectedIds = anchorIds + excluded
            if (rejectedIds.isNotEmpty()) rejected[key] = rejectedIds
            if (separateIds.isNotEmpty()) separateFrom[key] = separateIds.mapNotNullTo(HashSet(), groupBySpeaker::get)
            groupsToResolve[key] = pending
            hintMembers[key] = pending.map { (chapter, speaker) ->
                val proofs = evidenceBySpeaker[speaker.id].orEmpty().filter {
                    it.verified && it.scope == RaEvidenceScope.MAIN_TEXT
                }
                HintMember(
                    chapter = chapter,
                    speaker = speaker,
                    names = (speaker.surfaceNames + speaker.primaryName).map { it.trim() }
                        .filter { it.isNotEmpty() }.distinct(),
                    independent = speaker.id in independentAnchors,
                    equalities = speaker.textEqualities(proofs).map { it.objectText.trim() }
                        .filter { it.isNotEmpty() }.distinct(),
                    denials = proofs.objectsOf(RaEvidenceType.CONTRADICTION),
                )
            }
            val first = pending.first().second
            val names = pending.flatMap { (_, sp) -> sp.surfaceNames + sp.primaryName }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            // 用首个成员的真实 id 作为合成 id：证据可重映射，裁决记录也能随原章清理。
            val syntheticId = first.id
            syntheticSpeakers.add(
                first.copy(
                    localKey = key,
                    surfaceNames = names,
                    batchEntityId = null,
                    characterId = null,
                    resolution = RaResolution.PENDING,
                ),
            )
            (if (key in weakGroups) pending else members).forEach { (_, speaker) ->
                evidenceBySpeaker[speaker.id].orEmpty().forEach { e ->
                    syntheticEvidence.add(e.copy(subjectLocalId = syntheticId))
                }
            }
            val text = pending.mapNotNull { (chapterIndex, sp) ->
                byChapter[chapterIndex]?.contextBySpeaker?.get(sp.localKey)
            }.joinToString("\n")
            if (text.isNotBlank()) contexts[key] = text.take(1200)
        }
        val nameHints = NameHints()
        val result = applyChapter(
            bookKey = bookKey,
            chapterIndex = ordered.first().chapterIndex,
            speakers = syntheticSpeakers,
            mentions = emptyList(),
            evidence = syntheticEvidence,
            contextBySpeaker = contexts,
            answers = answers,
            collect = collect,
            speakerChapters = groupsToResolve.mapValues { (_, members) -> members.map { it.first }.toSet() },
            initialOccupancy = occupied,
            rejectedAnchors = rejected,
            separateFrom = separateFrom,
            persistAliases = false,
            nameHints = nameHints,
            hintMembers = hintMembers,
            revisions = revisions.keys,
            chapterLabels = chapterLabels,
        )
        groupsToResolve.forEach { (key, members) ->
            val resolution = result.resolutions[key] ?: return@forEach
            assign(key, members, resolution, seed = members.first().second.id.takeIf { resolution.created },
                proofHint = key in result.proofHintGroups)
        }
        if (collect == null && evidenceBySpeaker.values.any { evidence -> evidence.any { it.type == RaEvidenceType.ALIAS_EQUAL } }) {
            val proofOwners = recorded.mapTo(HashSet()) { it.first }
            val knownMentions = resolveTextMentions(bookKey, mentions, evidenceBySpeaker) +
                anchoredMentions.filterKeys { it in proofOwners }
            val subjects = speakersByChapter + mentionSubjects.filter { it.second.id in knownMentions }
            out.putAll(knownMentions)
            val hintAnchored = result.proofHintGroups.flatMapTo(HashSet()) { key ->
                hintMembers[key].orEmpty().map { it.speaker.id }
            }
            registerTextAliases(bookKey, subjects, evidenceBySpeaker, out, cannotPairs,
                eligible = subjects.filter { (chapter, speaker) ->
                    chapter in publishChapters || speaker.characterId != null
                }.mapTo(HashSet()) { it.second.id },
                revisions = revisions.keys, recorded = recorded, hintAnchored = hintAnchored)
        }
        return out
    }

    private data class ProofEdge(val from: String, val to: String, val evidenceId: String? = null)

    /** Each path is a conjunction. Different paths are independently sufficient. */
    private fun confirmationPaths(start: String, anchors: Set<String>, edges: List<ProofEdge>): List<Set<String>> {
        if (start in anchors || anchors.isEmpty() || edges.isEmpty()) return emptyList()
        // Check each direct proof as well as the shortest chain from each anchor. This does not
        // enumerate an exponential number of paths through a densely connected batch.
        val adjacency = (edges + edges.map { ProofEdge(it.to, it.from, it.evidenceId) }).groupBy { it.from }
        fun search(targets: Set<String>, allowedEvidence: String? = null): Set<String>? {
            val queue = ArrayDeque<Pair<String, Set<String>>>()
            val visited = hashSetOf(start)
            queue.add(start to emptySet())
            while (queue.isNotEmpty()) {
                val (id, proof) = queue.removeFirst()
                if (id in targets) return proof
                for (edge in adjacency[id].orEmpty()) {
                    val evidenceId = edge.evidenceId
                    if (allowedEvidence != null && evidenceId != null && allowedEvidence != evidenceId) continue
                    if (visited.add(edge.to)) queue.add(edge.to to if (evidenceId == null) proof else proof + evidenceId)
                }
            }
            return null
        }
        val paths = edges.mapNotNull { it.evidenceId }.distinct().mapNotNull { search(anchors, it) } +
            anchors.mapNotNull { search(setOf(it)) }
        val distinct = paths.filter { it.isNotEmpty() }.distinct()
        return distinct.filter { path -> distinct.none { it.size < path.size && path.containsAll(it) } }
    }

    private data class TextAliasClaim(
        val chapter: Int,
        val speaker: RaLocalSpeaker,
        val proof: RaEvidence,
        val edge: RaTextAliasEdge,
        val subjectSurface: String,
    )

    private suspend fun registerTextAliases(
        bookKey: String,
        speakers: List<Pair<Int, RaLocalSpeaker>>,
        evidenceBySpeaker: Map<String, List<RaEvidence>>,
        resolved: Map<String, Resolution>,
        cannotPairs: Set<Pair<String, String>>,
        eligible: Set<String> = resolved.keys,
        revisions: Set<String> = emptySet(),
        onlyWriters: Set<String>? = null,
        recorded: MutableSet<Triple<String, String, String>> = HashSet(),
        hintAnchored: Set<String> = emptySet(),
    ) {
        val textBySpeaker = evidenceBySpeaker.mapValues { (_, evidence) -> evidence.filter {
            it.verified && it.scope == RaEvidenceScope.MAIN_TEXT
        } }
        val claims = textBySpeaker.filterKeys { it in eligible }.values.flatten().filter { it.type == RaEvidenceType.ALIAS_EQUAL }
        val claimsByObject = claims.groupBy { RaNameUtils.normalize(it.objectText) }
        val claimsByActor = claims.groupBy { resolved[it.subjectLocalId]?.characterId }
        val denials = textBySpeaker.mapValues { (_, evidence) -> evidence.objectsOf(RaEvidenceType.CONTRADICTION) }
        val deniedByActor = denials.entries.groupBy({ resolved[it.key]?.characterId }, { RaNameUtils.normalizeAll(it.value) })
        val namedPeers = speakers.flatMap { (chapter, speaker) ->
            RaNameUtils.normalizeAll(speaker.surfaceNames + speaker.primaryName).map { it to (chapter to speaker.id) }
        }.groupBy({ it.first }, { it.second })
        val byActor = speakers.filter { (_, speaker) ->
            speaker.id in (onlyWriters ?: eligible) && speaker.id !in revisions && resolved[speaker.id]?.resolution == RaResolution.RESOLVED
        }.groupBy { (_, speaker) -> resolved.getValue(speaker.id).characterId }

        for ((actor, subjects) in byActor) {
            val actorProofs = claimsByActor[actor].orEmpty()
            if (actorProofs.isEmpty()) continue
            val target = characters.character(actor)?.takeIf { it.status == RaCharacterStatus.ACTIVE } ?: continue
            val aliases = characters.aliasesOf(actor).filterNot { it.isGeneric }
            val confirmed = aliases.filterNot { it.source == RaCharacterAlias.BATCH_LINK_SOURCE }
                .mapTo(HashSet()) { it.normalized }
            val roots = aliases.filterNot {
                it.source == RaCharacterAlias.BATCH_LINK_SOURCE || it.source == RaCharacterAlias.BATCH_PROOF_SOURCE
            }.mapTo(HashSet()) { it.normalized }
            val retained = characters.retainedTextAliasProofs(actor)
            val retainedEdges = retained.mapNotNull { (decision, proof) ->
                val edge = RaTextAliasEdge.fromReason(decision.reason) ?: return@mapNotNull null
                edge to proof
            }
            val possibleNames = (retainedEdges.flatMap { (edge, proof) -> listOf(edge.subject, proof.objectText) } +
                actorProofs.map { it.objectText } + aliases.filter { it.normalized in confirmed }.map { it.surface })
                .associateBy(RaNameUtils::normalize)
            val surfaces = possibleNames + aliases.associate { it.normalized to it.surface }
            val denied = deniedByActor[actor].orEmpty().flatten().toSet()
            val contested = HashMap<String, Boolean>()
            suspend fun isContested(name: String): Boolean = contested.getOrPut(name) {
                characters.charactersByAliases(bookKey, listOf(name)).any { hit ->
                    !hit.isGeneric && hit.characterId != actor &&
                        (pairOf(hit.characterId, actor) in cannotPairs ||
                            (hit.source != RaCharacterAlias.BATCH_LINK_SOURCE &&
                                characters.character(hit.characterId)?.status == RaCharacterStatus.ACTIVE))
                }
            }
            suspend fun canUseName(name: String, chapter: Int, ownerId: String): Boolean =
                name !in denied && !isGeneric(name) && !isContested(name) &&
                    namedPeers[name].orEmpty().none { (otherChapter, peer) ->
                        peer != ownerId && (otherChapter == chapter || resolved[peer] != null) &&
                            resolved[peer]?.characterId != actor
                    } && claimsByObject[name].orEmpty().none { claim ->
                        val owner = resolved[claim.subjectLocalId]?.characterId
                        // During early registration, an unassigned speaker's competing claim is still unresolved.
                        owner != actor && (owner != null || onlyWriters != null)
                    }

            val candidates = ArrayList<TextAliasClaim>()
            for ((chapter, speaker) in subjects) {
                val contradictions = denials[speaker.id].orEmpty()
                if (actor in contradictionIds(bookKey, contradictions) || contradictions.any { matchesText(target, it) }) continue
                val ownNames = (speaker.surfaceNames + speaker.primaryName).associateBy(RaNameUtils::normalize)
                val actorAnchored = speaker.id in hintAnchored ||
                    uniqueAliasTarget(bookKey, ownNames.values.toList(), contradictions)?.id == actor
                val searchable = if (actorAnchored) possibleNames + ownNames else ownNames
                for (proof in actorProofs.filter { it.subjectLocalId == speaker.id && it.sourceChapter == chapter + 1 }
                        .distinctBy { it.id }) {
                    val other = RaNameUtils.normalize(proof.objectText)
                    val subject = proof.quotedSubjects(searchable.keys).singleOrNull() ?: continue
                    if (other.isEmpty() || isGeneric(proof.objectText) || isGeneric(subject)) continue
                    if (!actorAnchored && other !in confirmed) continue
                    if (!canUseName(subject, chapter, speaker.id) || !canUseName(other, chapter, speaker.id)) continue
                    val edge = RaTextAliasEdge(subject, other)
                    if (edge.reason().length <= 200) {
                        candidates.add(TextAliasClaim(chapter, speaker, proof, edge, searchable.getValue(subject)))
                    }
                }
            }
            if (candidates.isEmpty()) continue
            val paths = retainedEdges.filter { (edge, proof) ->
                val chapter = proof.sourceChapter - 1
                canUseName(edge.subject, chapter, proof.subjectLocalId) && canUseName(edge.other, chapter, proof.subjectLocalId)
            }
            val reachable = reachableTextAliases(roots,
                paths.map { (edge, proof) -> edge to proof.id } + candidates.map { it.edge to it.proof.id })
            retained.keys.mapNotNullTo(recorded) { decision ->
                decision.evidenceIds.singleOrNull()?.let { Triple(decision.localSpeakerId, decision.reason, it) }
            }
            for ((_, speaker, proof, edge) in candidates) {
                if (edge.subject !in reachable) continue
                val reason = edge.reason()
                if (recorded.add(Triple(speaker.id, reason, proof.id))) {
                    characters.saveDecision(bookKey, speaker, listOf(actor), RaVerdict.SAME.storageValue,
                        actor, 1f, reason, "", listOf(proof.id))
                }
            }
            val newNames = candidates.flatMap { listOf(it.edge.subject to it.subjectSurface, it.edge.other to it.proof.objectText) }
                .toMap()
            val promotions = (reachable.keys - confirmed).map { name -> newNames[name] ?: surfaces.getValue(name) }
            if (promotions.isNotEmpty()) characters.attachAliasesIfAbsent(bookKey, actor, promotions,
                subjects.maxOf { it.first }, source = RaCharacterAlias.BATCH_PROOF_SOURCE)
        }
    }

    private suspend fun decideAll(
        bookKey: String,
        chapterLabel: String,
        pending: List<Pending>,
        context: AiSchedulerContext?,
    ): Map<ArbitrationKey, IdentityAnswer> {
        val arbiter = arbiter ?: return emptyMap()
        if (pending.isEmpty()) return emptyMap()
        val out = LinkedHashMap<ArbitrationKey, IdentityAnswer>()
        pending.chunked(8).forEach { chunk ->
            val questions = chunk.mapIndexed { index, item ->
                IdentityQuestion(
                    key = "Q${index + 1}",
                    chapterLabel = chapterLabel.ifBlank { "第${item.chapterIndex + 1}章" },
                    speaker = item.speaker,
                    evidence = item.evidence,
                    contextText = item.contextText,
                    candidates = buildCards(item.candidates),
                )
            }
            val answers = try {
                arbiter.decide(bookKey, questions, context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
            if (answers != null) {
                val byQuestion = answers.associateBy { it.key }
                questions.forEachIndexed { index, question ->
                    val answer = byQuestion[question.key] ?: return@forEachIndexed
                    out[chunk[index].key()] = answer
                }
            }
        }
        return out
    }

    private suspend fun buildCards(candidates: List<Candidate>): List<RaCharacterCard> {
        val projector = cards ?: return emptyList()
        return candidates.mapNotNull { candidate ->
            runCatching { projector.build(candidate.character.id) }.getOrNull()
        }
    }

    private suspend fun cannotPairs(bookKey: String): Set<Pair<String, String>> =
        characters.linksOfBook(bookKey).filter { it.kind == RaLinkKind.CANNOT }
            .mapTo(HashSet()) { pairOf(it.aCharacterId, it.bCharacterId) }

    private fun pairOf(a: String, b: String) = if (a <= b) a to b else b to a

    private fun List<RaEvidence>.objectsOf(type: RaEvidenceType): List<String> =
        filter { it.type == type }.mapNotNull { it.objectText.trim().takeIf(String::isNotEmpty) }

    private fun RaLocalSpeaker.withoutProofObjects(evidence: List<RaEvidence>): RaLocalSpeaker {
        val objects = RaNameUtils.normalizeAll(evidence.objectsOf(RaEvidenceType.ALIAS_EQUAL))
        if (objects.isEmpty()) return this
        val primary = RaNameUtils.normalize(primaryName)
        return copy(surfaceNames = surfaceNames.filterNot { name ->
            RaNameUtils.normalize(name).let { it != primary && it in objects }
        })
    }

    private fun RaLocalSpeaker.textEqualities(evidence: List<RaEvidence>): List<RaEvidence> =
        evidence.filter { it.type == RaEvidenceType.ALIAS_EQUAL &&
            it.quotedSubjects(surfaceNames + primaryName).isNotEmpty() }

    private suspend fun aliasEqualTarget(
        bookKey: String,
        equalities: List<RaEvidence>,
        contradictions: List<String>,
        subjectIds: Set<String>,
        cannotPairs: Set<Pair<String, String>>,
        hints: NameHints? = null,
        hintHit: MutableSet<String>? = null,
    ): RaCharacter? {
        val names = equalities.objectsOf(RaEvidenceType.ALIAS_EQUAL)
        val direct = uniqueAliasTarget(bookKey, names, contradictions)
        val target = if (direct != null) {
            direct
        } else {
            val ids = hints?.ids(names).orEmpty()
            if (ids.isEmpty()) return null
            val hinted = ids.mapNotNull { characters.character(it) }
                .filter { it.status == RaCharacterStatus.ACTIVE }
                .withoutContradictions(bookKey, contradictions)
                .singleOrNull() ?: return null
            hintHit?.add(hinted.id)
            hinted
        }
        if (subjectIds.any { id -> pairOf(id, target.id) in cannotPairs }) return null
        return target
    }

    private suspend fun uniqueAliasTarget(
        bookKey: String,
        names: List<String>,
        contradictions: List<String>,
    ): RaCharacter? = namedCharacters(bookKey, names).withoutContradictions(bookKey, contradictions).singleOrNull()

    private suspend fun exactTargets(
        bookKey: String,
        speaker: RaLocalSpeaker,
        contradictions: List<String>,
        hints: NameHints? = null,
        proofHintIds: MutableSet<String>? = null,
    ): List<RaCharacter> {
        val direct = namedCharacters(bookKey, speaker.surfaceNames + speaker.primaryName)
            .filter { it.status == RaCharacterStatus.ACTIVE }.withoutContradictions(bookKey, contradictions)
        if (hints == null) return direct
        val names = (speaker.surfaceNames + speaker.primaryName).filterNot { isGeneric(it) }
        val directIds = direct.mapTo(HashSet()) { it.id }
        val hintedIds = hints.ids(names) - directIds
        if (hintedIds.isEmpty()) return direct
        val hinted = hintedIds.mapNotNull { characters.character(it) }
            .filter { it.status == RaCharacterStatus.ACTIVE }
            .withoutContradictions(bookKey, contradictions)
        proofHintIds?.addAll(hints.proofOnlyIds(names) - directIds)
        return (direct + hinted).distinctBy { it.id }
    }

    private suspend fun namedCharacters(bookKey: String, names: List<String>): List<RaCharacter> {
        val normalized = RaNameUtils.normalizeAll(names.filterNot { isGeneric(it) })
        if (normalized.isEmpty()) return emptyList()
        return characters.charactersByAliases(bookKey, normalized)
            .filterNot { it.isGeneric || it.source == RaCharacterAlias.BATCH_LINK_SOURCE }
            .map { it.characterId }.distinct().mapNotNull { characters.character(it) }
            .filter { it.status != RaCharacterStatus.MERGED }
    }

    private suspend fun List<RaCharacter>.withoutContradictions(
        bookKey: String,
        contradictions: List<String>,
    ): List<RaCharacter> {
        if (isEmpty() || contradictions.isEmpty()) return this
        val excluded = contradictionIds(bookKey, contradictions)
        return filterNot { target -> target.id in excluded || contradictions.any { matchesText(target, it) } }
    }

    private suspend fun candidateMatchesRelation(
        candidateId: String,
        relationTargets: List<String>,
        relationTargetIds: Set<String>,
    ): Boolean {
        val relations = runCatching { characters.relationsOf(candidateId) }.getOrDefault(emptyList())
        return relations.any { relation ->
            (relation.targetCharacterId != null && relation.targetCharacterId in relationTargetIds) ||
                relationTargets.any { target ->
                    relation.targetText.isNotBlank() &&
                        (relation.targetText == target ||
                            relation.targetText.contains(target) ||
                            target.contains(relation.targetText))
                }
        }
    }

    private suspend fun recallCandidates(
        bookKey: String,
        speaker: RaLocalSpeaker,
        evidence: List<RaEvidence>,
        exclude: Set<String>,
    ): List<Candidate> {
        val names = (speaker.surfaceNames + speaker.primaryName)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val nonGeneric = names.filterNot { isGeneric(it) }.map(RaNameUtils::normalize).filter { it.isNotEmpty() }
        val generic = names.filter { isGeneric(it) }.map(RaNameUtils::normalize).filter { it.isNotEmpty() }
        val relationTargets = evidence
            .filter { it.type == RaEvidenceType.RELATION }
            .mapNotNull {
                it.objectText.substringBefore('|').trim().takeIf(String::isNotEmpty)
            }
        val relationTargetIds = if (relationTargets.isEmpty()) {
            emptySet()
        } else {
            runCatching {
                characters.charactersByAliases(
                    bookKey,
                    relationTargets.map(RaNameUtils::normalize).filter { it.isNotEmpty() }.distinct(),
                )
            }.getOrDefault(emptyList()).map { it.characterId }.toSet()
        }

        val scores = LinkedHashMap<String, Float>()
        val hitRows: List<RaCharacterAlias> = runCatching {
            characters.charactersByAliases(bookKey, (nonGeneric + generic).distinct())
        }.getOrDefault(emptyList())
        hitRows.forEach { row ->
            if (row.isGeneric) {
                // 泛称不因“同名”进入候选；只有候选已有与该关系对象重合的关系事实才作为弱候选
                if (relationTargets.isNotEmpty() &&
                    candidateMatchesRelation(row.characterId, relationTargets, relationTargetIds)
                ) {
                    scores[row.characterId] = maxOf(scores[row.characterId] ?: 0f, 0.4f)
                }
            } else {
                val score = if (row.source == RaCharacterAlias.BATCH_LINK_SOURCE) 0.3f else 1.0f
                scores[row.characterId] = maxOf(scores[row.characterId] ?: 0f, score)
            }
        }
        // PROVISIONAL 关联：称呼有交集/包含时纳入再审（最多 3 次）
        runCatching { characters.provisionalCharacters(bookKey) }.getOrDefault(emptyList()).forEach { p ->
            if (p.id in exclude) return@forEach
            val related = (p.displayName in names) || names.any { n ->
                val a = RaNameUtils.normalize(n)
                val b = RaNameUtils.normalize(p.displayName)
                a.isNotEmpty() && b.isNotEmpty() && (a == b || a.contains(b) || b.contains(a))
            }
            if (!related) return@forEach
            val count = runCatching { characters.decisionsForCharacter(p.id).size }.getOrDefault(0)
            if (count >= 3) return@forEach
            scores[p.id] = maxOf(scores[p.id] ?: 0f, 0.5f)
        }
        return scores.entries
            .mapNotNull { entry ->
                characters.character(entry.key)?.let { Candidate(it, entry.value) }
            }
            .filter { it.character.status != RaCharacterStatus.MERGED && it.character.id !in exclude }
            .sortedWith(
                compareByDescending<Candidate> { it.score }
                    .thenBy { it.character.firstChapter }
                    .thenBy { it.character.id },
            )
            .take(5)
    }

    private suspend fun findReusableProvisional(
        bookKey: String,
        speaker: RaLocalSpeaker,
        candidateIds: List<String>,
        used: Set<String>,
    ): RaCharacter? {
        if (candidateIds.isEmpty()) return null
        val key = RaNameUtils.normalize(speaker.primaryName)
        if (key.isEmpty()) return null
        return runCatching { characters.provisionalCharacters(bookKey) }.getOrDefault(emptyList())
            .filter { it.id !in used && RaNameUtils.normalize(it.displayName) == key }
            .filter { provisional ->
                runCatching { characters.decisionsForCharacter(provisional.id) }
                    .getOrDefault(emptyList())
                    .any { decision -> decision.candidateIds.any { it in candidateIds } }
            }
            .minByOrNull { it.firstChapter }
    }

    private suspend fun mergeRelatedProvisionals(
        bookKey: String,
        speaker: RaLocalSpeaker,
        target: RaCharacter,
        evidenceIds: List<String>,
        decisionId: String,
        cannotPairs: Set<Pair<String, String>>,
        excluded: Set<String>,
    ) {
        val names = (speaker.surfaceNames + speaker.primaryName)
            .map(RaNameUtils::normalize)
            .filter { it.isNotEmpty() }
            .toSet()
        if (names.isEmpty()) return
        val provisionals = runCatching { characters.provisionalCharacters(bookKey) }
            .getOrDefault(emptyList())
        provisionals.forEach { provisional ->
            if (provisional.id == target.id || provisional.id in excluded) return@forEach
            val pair = if (provisional.id <= target.id) {
                provisional.id to target.id
            } else {
                target.id to provisional.id
            }
            if (pair in cannotPairs) return@forEach
            val provisionalNames = (listOf(provisional.displayName) +
                runCatching { characters.aliasesOf(provisional.id) }.getOrDefault(emptyList())
                    .filterNot { it.source == RaCharacterAlias.BATCH_LINK_SOURCE }.map { it.surface })
                .map(RaNameUtils::normalize)
                .filter { it.isNotEmpty() }
                .toSet()
            if (provisionalNames.intersect(names).isEmpty()) return@forEach
            // 已核验的 MAIN_TEXT ALIAS_EQUAL 是确定性证据：不再要求目标曾进入旧候选集合
            runCatching {
                characters.mergeCharactersAsAi(
                    provisional.id,
                    target.id,
                    "新证据确认同人，回溯合并临时人物",
                    evidenceIds,
                    decisionId,
                )
            }
        }
    }

    private suspend fun link(
        bookKey: String,
        chapterIndex: Int,
        speaker: RaLocalSpeaker,
        target: RaCharacter,
        candidateIds: List<String>,
        persistAliases: Boolean = true,
    ): Resolution {
        val finalId = runCatching { characters.finalCharacterId(target.id) }.getOrDefault(target.id)
        val finalTarget = runCatching { characters.character(finalId) }.getOrNull() ?: target
        if (persistAliases) {
            attachLinkedAliases(bookKey, finalTarget.id, speaker.surfaceNames + speaker.primaryName, chapterIndex)
        }
        return Resolution(
            characterId = finalTarget.id,
            resolution = if (finalTarget.status == RaCharacterStatus.PROVISIONAL) {
                RaResolution.PROVISIONAL
            } else {
                RaResolution.RESOLVED
            },
            created = false,
            candidateIds = candidateIds,
        )
    }

    private suspend fun hasIndependentAlias(bookKey: String, actor: String, names: List<String>): Boolean =
        characters.charactersByAliases(bookKey, RaNameUtils.normalizeAll(names)).any {
            it.characterId == actor && !it.isGeneric && it.source != RaCharacterAlias.BATCH_LINK_SOURCE &&
                it.source != RaCharacterAlias.BATCH_PROOF_SOURCE
        }

    private suspend fun attachLinkedAliases(bookKey: String, actor: String, names: List<String>, chapter: Int) {
        val source = if (hasIndependentAlias(bookKey, actor, names)) "ai" else RaCharacterAlias.BATCH_LINK_SOURCE
        characters.attachAliasesIfAbsent(bookKey, actor, names, chapter, source)
    }

    private val bookLocks = ConcurrentHashMap<String, Mutex>()

    private fun bookLock(bookKey: String): Mutex = bookLocks.getOrPut(bookKey) { Mutex() }

    private suspend fun charDecision(
        bookKey: String,
        speaker: RaLocalSpeaker,
        candidates: List<String>,
        verdict: RaVerdict,
        chosen: String?,
        confidence: Float,
        reason: String,
        evidenceIds: List<String>,
        modelId: String = "",
    ): String {
        return runCatching {
            characters.saveDecision(
                bookKey = bookKey,
                localSpeaker = speaker,
                candidateIds = candidates,
                verdict = verdict.storageValue,
                chosenCharacterId = chosen,
                confidence = confidence,
                reason = reason,
                modelId = modelId,
                evidenceIds = evidenceIds,
            )
        }.getOrDefault("")
    }

    private fun nameOverlap(character: RaCharacter, speaker: RaLocalSpeaker): Boolean {
        val names = (speaker.surfaceNames + speaker.primaryName)
            .map { RaNameUtils.normalize(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        if (names.isEmpty()) return false
        val own = RaNameUtils.normalize(character.displayName)
        return own.isNotEmpty() && names.any { it == own || it.contains(own) || own.contains(it) }
    }

    private fun matchesText(character: RaCharacter, text: String): Boolean {
        val n = RaNameUtils.normalize(text)
        if (n.isEmpty()) return false
        return RaNameUtils.normalize(character.displayName) == n
    }

    private suspend fun contradictionIds(bookKey: String, texts: List<String>): Set<String> {
        if (texts.isEmpty()) return emptySet()
        val normalized = texts.map(RaNameUtils::normalize).filter { it.isNotEmpty() }.distinct()
        if (normalized.isEmpty()) return emptySet()
        return runCatching { characters.charactersByAliases(bookKey, normalized) }
            .getOrDefault(emptyList())
            .filterNot { it.source == RaCharacterAlias.BATCH_LINK_SOURCE }
            .map { it.characterId }
            .toSet()
    }

    private suspend fun isGeneric(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.length <= 1) return true
        return genericNames.isGeneric(trimmed)
    }

    private fun RaLocalMention.toSpeakerForLookup(): RaLocalSpeaker = RaLocalSpeaker(
        id = id,
        analysisId = analysisId,
        localKey = localKey,
        surfaceNames = surfaceNames,
        primaryName = primaryName,
        roleType = roleType,
        gender = gender,
        ageBand = ageBand,
        batchEntityId = batchEntityId,
        characterId = characterId,
        resolution = resolution,
    )
}
