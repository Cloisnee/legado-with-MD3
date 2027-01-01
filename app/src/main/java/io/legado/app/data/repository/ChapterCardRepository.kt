package io.legado.app.data.repository

import io.legado.app.domain.gateway.RoleWords
import io.legado.app.domain.model.readaloud.cards.CardFact
import io.legado.app.domain.model.readaloud.cards.CardText
import io.legado.app.help.readaloud.cardfirst.CardDesign
import io.legado.app.help.readaloud.cardfirst.withWitness
import androidx.room.withTransaction
import io.legado.app.domain.model.readaloud.spanOverrideKey
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.data.entities.readaloud.RaCardPublicationEntity
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.help.readaloud.cardfirst.CardUserConstraint
import io.legado.app.help.readaloud.cardfirst.CardVoiceCasting
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.CharacterCardDao
import io.legado.app.data.dao.readaloud.ChapterCardDao
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.dao.readaloud.RaDirectionDao
import io.legado.app.data.dao.readaloud.RaPlanADao
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaCardVersionEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaChapterCardsEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaStageCheckpointEntity
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardRef
import io.legado.app.help.readaloud.cardfirst.CardPublicationPlan
import io.legado.app.help.readaloud.cardfirst.UserOverrideSnapshot
import io.legado.app.help.readaloud.cardfirst.ChapterSlicer
import io.legado.app.help.readaloud.cardfirst.ChapterSlice
import io.legado.app.help.readaloud.audio.AudioPlanStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.legado.app.data.entities.readaloud.RaCardChangeEntity
import java.util.UUID

data class CardCheckpoint(
    val stage: String,
    val fingerprint: String,
    val payloadJson: String,
    val modelId: String = "",
    val parentDigest: String = "",
)

internal data class FrozenCards(
    val plan: CardPublicationPlan,
    val row: RaChapterCardsEntity,
    val checkpoint: CardCheckpoint?,
    val slices: List<ChapterSlice>,
    val modelId: String,
    val label: String,
    val prior: Map<String, CardDocument>,
    val dependencies: PublicationInputs,
    val wordRevision: String? = null,
) {
    val graph = RaJsonCodec.encode(mapOf(
        "links" to plan.links.map { listOf(it.lowInternalId, it.highInternalId) },
        "removed" to plan.removedLinkPairs.map { listOf(it.first, it.second) },
        "redirects" to plan.redirects.map { listOf(it.fromInternalId, it.toInternalId) },
    ))
    val warm get() = plan.cards.filter { c -> c.document.base.roleType.value == "核心" && c.document.base.bodyForm.value == "人形" &&
        c.document.voiceFrom == null && c.document.chapterPresence.isNotEmpty() }
        .map { it.internalId }
}

internal data class PublicationFence(
    val parent: String?, val water: Int, val prefix: Map<Int, String>,
    val constraints: List<CardUserConstraint>,
)

data class ScriptPublication(
    val bookKey: String,
    val sourceKey: String,
    val chapterIndex: Int,
    val contentHash: String,
    val chapterLabel: String,
    val analysisId: String,
    val slices: List<ChapterSlice>,
    val segments: List<RaSegmentEntity>,
    val directionLines: List<RaDirectionLineEntity>,
    val origin: String = "FOREGROUND",
    val modelId: String = "",
    val checkpoint: CardCheckpoint? = null,
    val resolverVersion: String = "cards_v1.0",
    val replaceExisting: Boolean = false,
    val expectedCardBuildId: String? = null,
)

/** Only manual extensions can differ between two sources pointing at one immutable S1/S2 batch. */
internal suspend fun ChapterCardDao.inSource(
    book: String, source: String?, versions: List<RaCardVersionEntity>,
): List<RaCardVersionEntity> {
    if (source == null || versions.none { it.inputRevisionHash.startsWith("manual-split:") }) return versions
    val keys = versions.filter { it.inputRevisionHash.startsWith("manual-split:") }.mapTo(hashSetOf()) { it.cardBuildId }
    val allowed = active(book, source).filter { it.cardBuildId in keys }.associate {
        it.cardBuildId to RaJsonCodec.decode<List<String>>(it.cardIdsJson).toHashSet()
    }
    return versions.filter { it.cardBuildId !in keys || it.internalCardId in allowed[it.cardBuildId].orEmpty() }
}

/**
 * 章节人物卡/剧本发布：单事务重验代次与正文，写卡、版本、关联、重定向、名册、
 * 切片、最终段、演绎行与两阶段就绪。旧可播版在替代成功前保持只读。
 */
class ChapterCardRepository(
    private val database: AppDatabase,
    private val cardDao: CharacterCardDao,
    private val chapterCardDao: ChapterCardDao,
    private val buildDao: RaBuildDao,
    private val directionDao: RaDirectionDao,
    private val planADao: RaPlanADao,
    private val characterCards: CharacterCardRepository,
    internal val generationGate: RaBuildGenerationGate,
) {

    suspend fun chapterCards(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
    ): RaChapterCardsEntity? = withContext(Dispatchers.IO) {
        val root = buildDao.getBuild(bookKey, sourceKey, chapterIndex)
        if (root == null || root.state !in setOf("CARDS_READY", "SCRIPT_READY") || root.contentHash != contentHash) return@withContext null
        chapterCardDao.get(bookKey, sourceKey, chapterIndex, contentHash)?.takeIf {
            it.status == "CARDS_READY" && it.cardBuildId == root.cardBuildId
        }
    }

    /** 同书、同章、同正文才跨源复用；保留原切片出处和固定 ID，不复制剧本行。 */
    suspend fun reusePublishedSource(
        bookKey: String, sourceKey: String, chapterIndex: Int, contentHash: String,
        generation: Long, guard: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        generationGate.withPublication(bookKey, generation) {
            database.withTransaction {
                if (!generationGate.isCurrent(bookKey, generation) || !guard()) return@withTransaction false
                if (chapterCardDao.get(bookKey, sourceKey, chapterIndex, contentHash) != null) return@withTransaction false
                val candidates = chapterCardDao.atChapter(bookKey, chapterIndex).mapNotNull { c ->
                    if (c.sourceKey == sourceKey || c.contentHash != contentHash || c.status != "CARDS_READY") return@mapNotNull null
                    val b = buildDao.getBuild(bookKey, c.sourceKey, chapterIndex) ?: return@mapNotNull null
                    val proof = chapterCardDao.original(bookKey, c.cardBuildId) ?: return@mapNotNull null
                    if (b.cardBuildId != c.cardBuildId || b.contentHash != contentHash || b.state !in setOf("SCRIPT_READY", "CARDS_READY") ||
                        proof.contentHash != contentHash || proof.chapterIndex != chapterIndex || proof.splitterVersion != ChapterSlicer.VERSION ||
                        proof.cardIdsJson != c.cardIdsJson || buildDao.overrides(bookKey, chapterIndex).any { it.sourceKey == c.sourceKey || it.sourceKey == sourceKey }) return@mapNotNull null
                    val originalSlices = PublicationProof.read(chapterCardDao.slices(bookKey, c.cardBuildId))
                    if (proof.expectedN != originalSlices.size || proof.sliceDigest != PublicationProof.original(originalSlices)) return@mapNotNull null
                    c to b
                }
                val key = candidates.map { (c,b) -> Triple(c.cardBuildId,b.analysisId,b.reviewReasons) }.toSet().singleOrNull() ?: return@withTransaction false
                val (original, build) = candidates.minBy { it.first.sourceKey }
                val analysis = key.second?.let { buildDao.getAnalysisById(it) }
                if (build.state == "SCRIPT_READY" && (analysis == null || analysis.contentHash != contentHash || analysis.bookKey != bookKey ||
                    analysis.chapterIndex != chapterIndex || analysis.cardBuildId != key.first || analysis.status != "RESOLVED" ||
                    analysis.splitterVersion != ChapterSlicer.VERSION || analysis.resolverVersion != "cards_v1.0")) return@withTransaction false
                if (build.state == "SCRIPT_READY") {
                    try {
                        verifyPublishedScript(build)
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: IllegalArgumentException) {
                        return@withTransaction false
                    } catch (_: IllegalStateException) {
                        return@withTransaction false
                    }
                }
                val now = System.currentTimeMillis()
                chapterCardDao.upsert(original.copy(
                    id = stableId("$bookKey|$sourceKey|$chapterIndex|$contentHash"),
                    sourceKey = sourceKey, createdAt = now, updatedAt = now,
                ))
                buildDao.upsertBuild(build.copy(sourceKey = sourceKey, publicationId = UUID.randomUUID().toString(), createdAt = now, updatedAt = now))
                true
            }
        } ?: false
    }

    suspend fun chapterCardsOfBook(bookKey: String): List<RaChapterCardsEntity> = withContext(Dispatchers.IO) {
        chapterCardDao.ofBook(bookKey)
    }

    /** 身份与用户设置可保留。无同时点版本时绝不拷贝未来章的证据、章标、画像、关系或综述。 */
    private fun identityOnly(existing: CardDocument): CardDocument {
        fun minimal(f: CardFact) = CardFact(f.value, "未证实")
        val base = existing.base
        return CardDocument(base.copy(name = CardFact(RoleWords.clean(base.name.value), "未证实"),
            roleType = minimal(base.roleType), gender = minimal(base.gender), age = minimal(base.age),
            bodyForm = CardFact("人形", "默认人形"), aliases = emptyList()), summary = CardText(""),
            voiceDesign = existing.voiceDesign.takeIf { existing.voiceSource == "手动" }.orEmpty(),
            portraitDesign = existing.portraitDesign.takeIf { existing.portraitSource == "手动" }.orEmpty(),
            voiceSource = existing.voiceSource.takeIf { it == "手动" }.orEmpty(),
            portraitSource = existing.portraitSource.takeIf { it == "手动" }.orEmpty())
    }

    suspend fun attachManualCardToChapters(
        bookKey: String,
        sourceKey: String,
        chapterIndexes: Set<Int>,
        internalCardId: String,
    ) = withContext(Dispatchers.IO) {
        if (chapterIndexes.isEmpty()) return@withContext
        database.withTransaction {
            val card = cardDao.cardByInternalId(internalCardId) ?: return@withTransaction
            if (card.bookKey != bookKey) return@withTransaction
            val head = requireNotNull(characterCards.decode(card.cardDocumentJson))
            val edits = planADao.overrides(bookKey, internalCardId)
            val now = System.currentTimeMillis()
            val active = chapterCardDao.active(bookKey, sourceKey).filter {
                internalCardId in RaJsonCodec.decode<List<String>>(it.cardIdsJson)
            }.mapTo(hashSetOf()) { it.cardBuildId }
            val earlier = cardDao.versionsOfCard(bookKey, internalCardId).filter { it.isCurrent && it.cardBuildId in active }
            chapterIndexes.sorted().forEach { chapter ->
                val build = buildDao.getBuild(bookKey, sourceKey, chapter) ?: return@forEach
                val analysisId = build.analysisId ?: return@forEach
                val row = chapterCardDao.get(bookKey, sourceKey, chapter, build.contentHash) ?: return@forEach
                check(build.cardBuildId == row.cardBuildId && build.state == "SCRIPT_READY") { "名册已换版" }
                val ids = RaJsonCodec.decode<List<String>>(row.cardIdsJson)
                check(ids.distinct() == ids && ids.none(String::isBlank)) { "名册身份非法" }
                val previous = cardDao.versionsForBuild(bookKey, row.cardBuildId).singleOrNull { it.internalCardId == internalCardId }
                if (internalCardId in ids) {
                    check(previous != null) { "本章人物版本缺失" }
                    return@forEach
                }
                chapterCardDao.upsert(row.copy(cardIdsJson = RaJsonCodec.encode(ids + internalCardId), updatedAt = now))
                if (previous != null) return@forEach
                val prior = earlier.lastOrNull { it.chapterIndex < chapter }
                val raw = when {
                    prior != null -> requireNotNull(characterCards.decode(prior.cardDocumentJson))
                    card.currentChapter <= chapter && head.base.name.reason == "用户手动添加" && head.chapterPresence.isEmpty() -> head
                    else -> identityOnly(head)
                }
                // The original head may belong to a later chapter or to another source entirely.
                val document = CardDesign.complete(characterCards.applyUserOverrides(raw, prior?.createdAt ?: 0L, edits))
                    .copy(chapterPresence = emptyList())
                cardDao.upsertVersion(
                    RaCardVersionEntity(
                        id = stableId("$bookKey|$internalCardId|$chapter|${row.cardBuildId}|manual"),
                        bookKey = bookKey,
                        internalCardId = internalCardId,
                        cardId = card.cardId,
                        chapterIndex = chapter,
                        cardBuildId = row.cardBuildId,
                        displayName = document.base.name.value,
                        roleType = document.base.roleType.value,
                        gender = document.base.gender.value,
                        ageBand = document.base.age.value,
                        aliasesJson = aliasArray(document),
                        hasOpenDoubts = document.doubts.isNotEmpty(),
                        detailCount = document.details.effectiveCount,
                        cardDocumentJson = characterCards.encode(document),
                        inputRevisionHash = "manual-split:$analysisId",
                        isCurrent = true,
                        createdAt = now,
                    ),
                )
            }
        }
    }

    suspend fun sliceContext(ref: CardRef): List<RaChapterSliceEntity> = withContext(Dispatchers.IO) {
        val valid = when (ref.ownerKind) {
            "cards" -> chapterCardDao.original(ref.bookKey, ref.ownerId)?.let {
                it.sourceKey == ref.sourceKey && it.contentHash == ref.contentHash && it.chapterIndex == ref.chapterIndex
            }
            "script" -> buildDao.getAnalysisById(ref.ownerId)?.let {
                it.bookKey == ref.bookKey && it.sourceKey == ref.sourceKey && it.contentHash == ref.contentHash && it.chapterIndex == ref.chapterIndex
            }
            else -> false
        }
        if (valid != true) return@withContext emptyList()
        val all = chapterCardDao.slices(ref.bookKey, ref.ownerId)
        val index = all.indexOfFirst { it.sliceNo == ref.sliceNo }
        if (index < 0) emptyList() else all.subList(maxOf(0, index - 1), minOf(all.size, index + 2))
    }

    suspend fun hasScriptAnalysis(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val root = buildDao.getBuild(bookKey,sourceKey,chapterIndex) ?: return@withContext false
        val script = root.analysisId?.let { buildDao.getAnalysisById(it) } ?: return@withContext false
        root.state == "SCRIPT_READY" && root.contentHash == contentHash && root.cardBuildId == script.cardBuildId &&
            script.bookKey == bookKey && script.chapterIndex == chapterIndex && script.contentHash == contentHash &&
            script.resolverVersion == resolverVersion && script.status == "RESOLVED"
    }

    suspend fun build(bookKey: String, sourceKey: String, chapterIndex: Int): RaChapterBuildEntity? =
        withContext(Dispatchers.IO) {
            buildDao.getBuild(bookKey, sourceKey, chapterIndex)
        }

    suspend fun publishedRow(bookKey: String, sourceKey: String, chapterIndex: Int, contentHash: String) =
        withContext(Dispatchers.IO) { chapterCardDao.get(bookKey, sourceKey, chapterIndex, contentHash) }

    suspend fun invalidateInFlight(bookKey: String): Long = generationGate.withDeletion(bookKey) {
        generationGate.generation()
    }

    internal suspend fun preserveNumber(book: String, number: Int) = characterCards.rememberCardNumber(book,number)

    suspend fun nextCardNumber(bookKey: String): Int = withContext(Dispatchers.IO) {
        characterCards.nextCardNumber(bookKey)
    }

    internal suspend fun fence(book: String, source: String, chapter: Int, constraints: List<CardUserConstraint>) =
        PublicationFence(buildDao.getBuild(book, source, chapter)?.publicationId, characterCards.nextCardNumber(book),
            buildDao.builds(book, source).filter { it.chapterIndex < chapter }.associate { it.chapterIndex to it.publicationId }, constraints)

    internal fun candidate(plan: CardPublicationPlan, book: String, source: String, chapter: Int, hash: String,
        owner: String, first: String, second: String, checkpoint: CardCheckpoint?, slices: List<ChapterSlice>,
        model: String, label: String, prior: Map<String, CardDocument>, dependencies: PublicationInputs): FrozenCards {
        val row = RaChapterCardsEntity(stableId("$book|$source|$chapter|$hash"), book, source, chapter, hash, owner,
            JSONArray(plan.chapterInternalIds).toString(), tempMapJson(plan), first, second, "CARDS_READY")
        return FrozenCards(plan, row, checkpoint, slices, model, label, prior, dependencies)
    }

    suspend fun publishCards(
        plan: CardPublicationPlan,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        requestKey: String,
        s1Fingerprint: String,
        s2Fingerprint: String,
        checkpoint: CardCheckpoint?,
        slices: List<ChapterSlice> = emptyList(),
        modelId: String = "",
        generation: Long,
        replaceExisting: Boolean = false,
        guard: () -> Boolean = { true },
    ): Boolean {
        val cards = candidate(plan,bookKey,sourceKey,chapterIndex,contentHash,requestKey,s1Fingerprint,s2Fingerprint,
            checkpoint,slices,modelId,"",emptyMap(),PublicationInputs.empty)
        return publish(cards, null, null, generation, replaceExisting, null, guard = guard)
    }

    private suspend fun constraintsMatch(bookKey: String, constraints: List<CardUserConstraint>, heads: Map<String,RaCardEntity>,
        voices: Map<String,RaCardVoiceEntity>): Boolean {
        val overrides = planADao.overridesOfBook(bookKey).groupBy { it.subjectKey }
            for (constraint in constraints) {
                val current = heads[constraint.internalId] ?: return false
                if (current.bookKey != bookKey || current.cardRevision != constraint.expectedCardRevision) {
                    return false
                }
                val currentOverrides = overrides[constraint.internalId].orEmpty().map {
                    UserOverrideSnapshot(it.fieldKey, it.value, it.deleted, it.locked, it.revision)
                }
                if (currentOverrides != constraint.overrides) return false
                val currentVoice = voices[constraint.internalId]
                val currentVoiceLocked = currentVoice?.locked == true || currentOverrides.any {
                    it.fieldKey == "voice" && it.locked && !it.deleted
                }
                // 上章 S2 在途的自动设计完成不改变用户约束；用户改声线仍须拒绝过期发布。
                val completedDesign = currentVoice?.source == "design" && !currentVoiceLocked &&
                    (constraint.voiceRevision ?: 0L) + 1 == currentVoice.voiceRevision
                if (currentVoiceLocked != constraint.voiceLocked || (!completedDesign &&
                        (currentVoice?.voiceTag != constraint.voiceTag || currentVoice?.voiceRevision != constraint.voiceRevision))
                ) return false
            }
        return true
    }

    private class Changed : RuntimeException()

    /** Only this entry takes the non-reentrant publication gate. Every failure after a write rolls back. */
    internal suspend fun publish(candidate: FrozenCards?, script: ScriptPublication?, bindings: CardVoiceCasting.BindingPlan?,
        generation: Long, replace: Boolean, fence: PublicationFence?, ticket: String? = null, guard: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        val publicationId = ticket ?: UUID.randomUUID().toString()
        val row = candidate?.row
        val book = row?.bookKey ?: requireNotNull(script).bookKey
        val source = row?.sourceKey ?: requireNotNull(script).sourceKey
        val chapter = row?.chapterIndex ?: requireNotNull(script).chapterIndex
        if (script != null && row != null) require(script.bookKey == book && script.sourceKey == source && script.chapterIndex == chapter &&
            script.contentHash == row.contentHash && script.expectedCardBuildId == row.cardBuildId && script.slices == requireNotNull(candidate).slices)
        val checkedScript = script?.let { p -> PublicationProof.script(p.analysisId, p.slices, p.segments,
            p.directionLines.map { it.copy(planId = "line_${p.analysisId}") }) }
        val roots = buildDao.builds(book, source)
        val review = if (roots.any { it.chapterIndex > chapter }) {
            PublicationReview.calculate(database, book, chapter, roots, candidate, script)
        } else emptyList()
        try {
            generationGate.withPublication(book, generation) {
                database.withTransaction {
                    if (!generationGate.isCurrent(book, generation) || !guard()) throw Changed()
                    if (roots != buildDao.builds(book, source)) throw Changed()
                    val old = buildDao.getBuild(book,source,chapter)
                    if (fence != null && fence != this@ChapterCardRepository.fence(book,source,chapter,fence.constraints)) throw Changed()
                    if (candidate != null && script == null && old?.state == "SCRIPT_READY") throw Changed()
                    val heads = cardDao.allCards(book).associateBy { it.internalId }
                    val voices = cardDao.voicesOfBook(book).associateBy { it.internalCardId }
                    if (!constraintsMatch(book, fence?.constraints ?: candidate?.plan?.userConstraints.orEmpty(),heads,voices)) throw Changed()
                    if (bindings != null && bindings.previous != voices) throw Changed()
                    val carry = if (script != null && old?.contentHash == script.contentHash) buildDao.overrides(book,chapter).filter {
                        it.sourceKey == source && it.contentHash == old.contentHash && it.analysisId == (old.analysisId ?: old.cardBuildId)
                    } else emptyList()
                    if (candidate != null && !writeCards(candidate, generation, replace, heads, publicationId)) throw Changed()
                    if (script != null && !writeScript(script, generation, requireNotNull(checkedScript), publicationId)) throw Changed()
                    review.forEach { buildDao.upsertBuild(it) }
                    if (script != null) carry.forEach { buildDao.upsertOverride(it.copy(analysisId=script.analysisId)) }
                    bindings?.writes?.forEach { check(it.bookKey == book); cardDao.upsertVoice(it) }
                    currentCoroutineContext().ensureActive()
                    if (!generationGate.isCurrent(book, generation) || !guard()) throw Changed()
                    true
                }
            } ?: false
        } catch (_: Changed) { false }
    }

    private suspend fun writeCards(candidate: FrozenCards, generation: Long, replaceExisting: Boolean,
        heads: Map<String,RaCardEntity>, publicationId: String): Boolean {
        val (plan,row,checkpoint,slices,modelId) = candidate
        val bookKey = row.bookKey
        val sourceKey = row.sourceKey
        val chapterIndex = row.chapterIndex
        val contentHash = row.contentHash
        val requestKey = row.cardBuildId
        val s2Fingerprint = row.s2Fingerprint
            val existing = chapterCardDao.get(bookKey, sourceKey, chapterIndex, contentHash)
            if (existing?.status == "CARDS_READY" && !replaceExisting) return true
            val nextNumber = characterCards.nextCardNumber(bookKey)
            val newNumbers = plan.cards.filter { it.internalId !in heads }
                .map { number(it.cardId) }
            if (newNumbers.any { it < nextNumber } || newNumbers.distinct().size != newNumbers.size) return false
            plan.cards.maxOfOrNull { number(it.cardId) }?.let { characterCards.rememberCardNumber(bookKey, it) }
            val now = System.currentTimeMillis()
            val retired = chapterCardDao.atChapter(bookKey, chapterIndex).filter { it.sourceKey == sourceKey }
            chapterCardDao.deleteChapter(bookKey, sourceKey, chapterIndex)
            val shared = chapterCardDao.atChapter(bookKey, chapterIndex).map { it.cardBuildId }.toSet()
            val exclusive = retired.map { it.cardBuildId }.filterNot { it in shared }
            // Include people omitted by the replacement. Keep their original and user edits,
            // but never publish an appearance for a batch with no remaining active source.
            val omitted = exclusive.flatMap { cardDao.versionsForBuild(bookKey, it) }
                .mapTo(mutableSetOf()) { it.internalCardId } - plan.cards.map { it.internalId }.toSet()
            if (exclusive.isNotEmpty()) cardDao.retireBuildVersions(bookKey, exclusive)
            val remaining = if (omitted.isEmpty()) emptyMap() else
                cardDao.currentVersionsAt(bookKey, chapterIndex).groupBy { it.internalCardId }
            for (id in omitted) {
                val head = heads.getValue(id)
                if (head.currentChapter != chapterIndex) continue
                val doc = requireNotNull(characterCards.decode(head.cardDocumentJson))
                if (doc.chapterPresence.isEmpty()) continue
                val matching = remaining[id].orEmpty().any { other ->
                    characterCards.decode(other.cardDocumentJson)?.chapterPresence == doc.chapterPresence
                }
                if (!matching) cardDao.saveExistingCard(head.copy(
                    cardDocumentJson = characterCards.encode(doc.copy(chapterPresence = emptyList())),
                    cardRevision = head.cardRevision + 1, updatedAt = now))
            }
            chapterCardDao.insertOriginal(RaCardPublicationEntity(bookKey, requestKey, sourceKey, chapterIndex, contentHash,
                ChapterSlicer.VERSION, slices.size, PublicationProof.original(slices), if (slices.isEmpty()) PublicationProof.EMPTY else "",
                row.cardIdsJson, row.tempMapJson, RaJsonCodec.encode(candidate.dependencies), candidate.graph, candidate.label))
            chapterCardDao.upsertSlices(slices.map { slice ->
                RaChapterSliceEntity(analysisId = requestKey, bookKey = bookKey, chapterIndex = chapterIndex,
                    sliceNo = slice.sliceNo, paragraphIndex = slice.paragraphIndex, fragIndex = slice.fragIndex,
                    start = slice.start, end = slice.end, text = slice.text, splitterVersion = ChapterSlicer.VERSION,
                    contentHash = contentHash, createdAt = now)
            })
            plan.cards.forEach { planned ->
                val document = planned.document
                val aliasesJson = aliasArray(document)
                val head = heads[planned.internalId]
                if (head == null) {
                    cardDao.insertCard(
                        RaCardEntity(
                            internalId = planned.internalId,
                            bookKey = bookKey,
                            cardId = planned.cardId,
                            cardNumber = number(planned.cardId),
                            displayName = document.base.name.value,
                            roleType = document.base.roleType.value,
                            gender = document.base.gender.value,
                            ageBand = document.base.age.value,
                            aliasesJson = aliasesJson,
                            hasOpenDoubts = document.doubts.isNotEmpty(),
                            cardDocumentJson = characterCards.encode(document),
                            firstChapter = chapterIndex,
                            summaryText = document.summary.text,
                            firstAppearanceIndex = document.firstAppearanceIndex,
                            firstAppearanceLabel = document.firstAppearanceLabel,
                            typeOrigin = document.classification,
                            lastChapter = chapterIndex,
                            currentChapter = chapterIndex,
                            appearanceCount = if (document.chapterPresence.isEmpty()) 0 else 1,
                            cardRevision = 1,
                            status = "ACTIVE",
                            createdAt = now,
                            updatedAt = now,
                        ),
                    )
                } else if (chapterIndex >= head.currentChapter) {
                    val lastChapter = maxOf(head.lastChapter, chapterIndex)
                    val currentChapter = if (chapterIndex >= head.currentChapter) chapterIndex else head.currentChapter
                    val appearanceCount = if (chapterIndex > head.lastChapter) head.appearanceCount + 1
                    else head.appearanceCount
                    cardDao.saveExistingCard(head.copy(displayName = document.base.name.value,
                        roleType = document.base.roleType.value, gender = document.base.gender.value,
                        ageBand = document.base.age.value, aliasesJson = aliasesJson,
                        hasOpenDoubts = document.doubts.isNotEmpty(), cardDocumentJson = characterCards.encode(document),
                        lastChapter = lastChapter, currentChapter = currentChapter, appearanceCount = appearanceCount,
                        firstAppearanceIndex = document.firstAppearanceIndex, firstAppearanceLabel = document.firstAppearanceLabel,
                        typeOrigin = document.classification, summaryText = document.summary.text,
                        cardRevision = head.cardRevision + 1, updatedAt = now))
                }
                // 仅退休不再被其他来源使用的旧批次。
                val versionId = stableId("$bookKey|${planned.internalId}|$chapterIndex|$requestKey")
                cardDao.upsertVersion(
                    RaCardVersionEntity(
                        id = versionId,
                        bookKey = bookKey,
                        internalCardId = planned.internalId,
                        cardId = planned.cardId,
                        chapterIndex = chapterIndex,
                        cardBuildId = requestKey,
                        displayName = document.base.name.value,
                        roleType = document.base.roleType.value,
                        gender = document.base.gender.value,
                        ageBand = document.base.age.value,
                        aliasesJson = aliasesJson,
                        hasOpenDoubts = document.doubts.isNotEmpty(),
                        detailCount = document.details.effectiveCount,
                        cardDocumentJson = characterCards.encode(document),
                        inputRevisionHash = s2Fingerprint,
                        priorDocumentJson = candidate.prior[planned.internalId]?.let(characterCards::encode).orEmpty(),
                        isCurrent = true,
                        createdAt = now,
                    ),
                )
                if (planned.changeOp.isNotEmpty() && planned.changeReason.isNotBlank()) cardDao.insertChange(
                    RaCardChangeEntity(
                        id = UUID.randomUUID().toString(),
                        bookKey = bookKey,
                        internalCardId = planned.internalId,
                        chapterIndex = chapterIndex,
                        op = planned.changeOp,
                        beforeJson = head?.let { minimalJson(it) } ?: "{}",
                        afterJson = minimalJson(document),
                        reason = planned.changeReason,
                        refsJson = characterCards.encodeRefs(planned.changeRefs),
                        source = "ai",
                        modelId = modelId,
                        requestKey = requestKey,
                        createdAt = now,
                    ),
                )
            }

            plan.removedLinkPairs.forEach { (low, high) ->
                cardDao.deleteLink(bookKey, low, high)
            }
            plan.links.forEach { link ->
                cardDao.upsertLink(
                    io.legado.app.data.entities.readaloud.RaCardLinkEntity(
                        id = stableId("$bookKey|link|${link.lowInternalId}|${link.highInternalId}"),
                        bookKey = bookKey,
                        lowCardId = link.lowInternalId,
                        highCardId = link.highInternalId,
                        reason = link.reason,
                        refsJson = characterCards.encodeRefs(link.refs),
                        sourceChapter = link.sourceChapter,
                        source = "ai",
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
            }
            plan.redirects.forEach { redirect ->
                cardDao.upsertRedirect(
                    io.legado.app.data.entities.readaloud.RaCardRedirectEntity(
                        fromCardId = redirect.fromInternalId,
                        bookKey = bookKey,
                        toCardId = redirect.toInternalId,
                        reason = redirect.reason,
                        source = "ai",
                        createdChapter = redirect.sourceChapter,
                        createdAt = now,
                    ),
                )
                cardDao.updateStatus(redirect.fromInternalId, "MERGED", now)
            }

            chapterCardDao.upsert(row)
            val currentBuild = buildDao.getBuild(bookKey, sourceKey, chapterIndex)
            buildDao.upsertBuild(
                RaChapterBuildEntity(
                    bookKey = bookKey,
                    sourceKey = sourceKey,
                    chapterIndex = chapterIndex,
                    contentHash = contentHash,
                    state = "CARDS_READY",
                    publicationId = publicationId,
                    cardBuildId = requestKey,
                    analysisId = null,
                    failReason = "",
                    attempts = currentBuild?.attempts ?: 0,
                    createdAt = currentBuild?.createdAt ?: now,
                    updatedAt = now,
                ),
            )
            recountPresence(bookKey, omitted + plan.cards.map { it.internalId })
            checkpoint?.let { writeCheckpoint(bookKey, sourceKey, chapterIndex, contentHash, it, generation) }
        return true
    }

    /** SCRIPT_READY 发布：切片/最终段/演绎/逐句声线一次性提交；CARDS_READY 不冒充可播。 */
    suspend fun publishScript(
        publication: ScriptPublication,
        requestKey: String,
        generation: Long,
        guard: () -> Boolean = { true },
    ): Boolean = publish(null, publication, null, generation, publication.replaceExisting, null, guard = guard)

    private suspend fun writeScript(publication: ScriptPublication, generation: Long, digest: String, publicationId: String): Boolean {
            val now = System.currentTimeMillis()
            val roster = chapterCardDao.get(publication.bookKey, publication.sourceKey, publication.chapterIndex, publication.contentHash)
            if (roster?.status != "CARDS_READY" || (publication.expectedCardBuildId != null && roster.cardBuildId != publication.expectedCardBuildId)) return false
            val currentBuild = buildDao.getBuild(
                publication.bookKey, publication.sourceKey, publication.chapterIndex,
            )
            if (!publication.replaceExisting && currentBuild?.state == "SCRIPT_READY" &&
                currentBuild.contentHash == publication.contentHash &&
                currentBuild.analysisId == publication.analysisId
            ) {
                return true
            }
            require(buildDao.getAnalysisById(publication.analysisId) == null) { "剧本原件 ID 冲突" }
            buildDao.upsertAnalysis(
                RaChapterAnalysisEntity(
                    id = publication.analysisId,
                    bookKey = publication.bookKey,
                    sourceKey = publication.sourceKey,
                    chapterIndex = publication.chapterIndex,
                    contentHash = publication.contentHash,
                    resolverVersion = publication.resolverVersion,
                    status = "RESOLVED",
                    origin = publication.origin,
                    batchId = roster.cardBuildId,
                    cardBuildId = roster.cardBuildId,
                    splitterVersion = ChapterSlicer.VERSION,
                    expectedN = publication.slices.size,
                    sliceDigest = PublicationProof.original(publication.slices),
                    emptyReason = if (publication.slices.isEmpty()) PublicationProof.EMPTY else "",
                    scriptDigest = digest,
                    modelId = publication.modelId,
                    createdAt = now,
                    updatedAt = now,
                    observationJson = "",
                ),
            )
            buildDao.upsertSegments(publication.segments)
            chapterCardDao.upsertSlices(
                publication.slices.map { slice ->
                    RaChapterSliceEntity(
                        analysisId = publication.analysisId,
                        bookKey = publication.bookKey,
                        chapterIndex = publication.chapterIndex,
                        sliceNo = slice.sliceNo,
                        paragraphIndex = slice.paragraphIndex,
                        fragIndex = slice.fragIndex,
                        start = slice.start,
                        end = slice.end,
                        text = slice.text,
                        splitterVersion = ChapterSlicer.VERSION,
                        contentHash = publication.contentHash,
                        createdAt = now,
                    )
                },
            )
            val planId = "line_${publication.analysisId}"
            directionDao.deletePlan(publication.analysisId)
            directionDao.savePlan(
                RaDirectionPlanEntity(
                    id = planId,
                    analysisId = publication.analysisId,
                    bookKey = publication.bookKey,
                    chapterIndex = publication.chapterIndex,
                    module = "LINE_PERFORMANCE",
                    status = "READY",
                    directorRevision = 1L,
                    identityRevisionSnapshot = 0L,
                    origin = publication.origin,
                    failReason = "",
                    createdAt = now,
                    updatedAt = now,
                ),
                publication.directionLines.map { it.copy(planId = planId) },
                emptyList(),
            )
            buildDao.upsertBuild(
                RaChapterBuildEntity(
                    bookKey = publication.bookKey,
                    sourceKey = publication.sourceKey,
                    chapterIndex = publication.chapterIndex,
                    contentHash = publication.contentHash,
                    state = "SCRIPT_READY",
                    publicationId = publicationId,
                    cardBuildId = roster.cardBuildId,
                    reviewReasons = currentBuild?.reviewReasons ?: "[]",
                    analysisId = publication.analysisId,
                    failReason = "",
                    attempts = currentBuild?.attempts ?: 0,
                    createdAt = currentBuild?.createdAt ?: now,
                    updatedAt = now,
                ),
            )
            updateUtterances(roster, publication.analysisId)
            publication.checkpoint?.let {
                writeCheckpoint(
                    publication.bookKey, publication.sourceKey, publication.chapterIndex,
                    publication.contentHash, it, generation,
                )
            }
        return true
    }

    private suspend fun recountPresence(book: String, ids: Collection<String>) {
        val roots = buildDao.allBuildsOf(book).filter { it.state == "SCRIPT_READY" || it.state == "CARDS_READY" }
        val active = roots.mapTo(hashSetOf()) { it.cardBuildId }
        val analyses = roots.mapNotNullTo(hashSetOf()) { it.analysisId }
        val owners = chapterCardDao.originals(book).associateBy { it.cardBuildId }
        val hits = hashMapOf<String, MutableSet<Int>>()
        val wanted = ids.toSet()
        for (version in cardDao.versionsOfBook(book)) {
            if (version.internalCardId !in wanted || version.cardBuildId !in active || !version.isCurrent) continue
            val owner = owners.getValue(version.cardBuildId)
            val doc = requireNotNull(characterCards.decode(version.cardDocumentJson))
            if (doc.chapterPresence.any { p -> p.refs.any { ref -> ref.ownerId == owner.cardBuildId &&
                ref.sourceKey == owner.sourceKey && ref.bookKey == book && ref.chapterIndex == owner.chapterIndex &&
                ref.contentHash == owner.contentHash && ref.sliceNo in 1..owner.expectedN } }) {
                hits.getOrPut(version.internalCardId) { hashSetOf() }.add(version.chapterIndex)
            }
        }
        buildDao.allAnalysesOf(book).filter { it.id in analyses }.forEach { script ->
            for (id in SpokenPresence.overlay(script).keys) hits.getOrPut(id) { hashSetOf() }.add(script.chapterIndex)
        }
        for (id in wanted) {
            val chapters = hits[id].orEmpty()
            cardDao.updatePresence(book, id, chapters.size, chapters.maxOrNull() ?: -1)
        }
    }

    private suspend fun updateUtterances(row: RaChapterCardsEntity, analysis: String) {
        val current = requireNotNull(buildDao.getAnalysisById(analysis))
        require(current.cardBuildId == row.cardBuildId && current.bookKey == row.bookKey && current.contentHash == row.contentHash)
        val segments = buildDao.segments(analysis)
        val presence = SpokenPresence.derive(current, segments)
        val ids = RaJsonCodec.decode<List<String>>(row.cardIdsJson)
        require(ids.containsAll(presence.keys)) { "发言身份不在指定名册" }
        buildDao.upsertAnalysis(current.copy(presenceJson = RaJsonCodec.encode(presence)))
        val label = requireNotNull(chapterCardDao.original(row.bookKey, row.cardBuildId)).label
        for (head in cardDao.cards(row.bookKey)) {
            if (head.internalId !in presence || (head.firstAppearanceIndex ?: Int.MAX_VALUE) <= row.chapterIndex) continue
            val doc = requireNotNull(characterCards.decode(head.cardDocumentJson)).withWitness(row.chapterIndex, label, "S3")
            cardDao.saveExistingCard(head.copy(displayName = doc.base.name.value, firstAppearanceIndex = doc.firstAppearanceIndex,
                firstChapter = minOf(head.firstChapter, row.chapterIndex),
                firstAppearanceLabel = doc.firstAppearanceLabel, cardDocumentJson = characterCards.encode(doc),
                cardRevision = head.cardRevision + 1))
        }
        recountPresence(row.bookKey, ids)
    }

    suspend fun saveEdit(book: String, chapter: Int, paragraph: Int, key: String, actor: String?, narrator: Boolean) =
        database.withTransaction {
            val root = buildDao.allBuildsOf(book).single { it.chapterIndex == chapter && it.state in setOf("CARDS_READY", "SCRIPT_READY") }
            val owner = root.analysisId ?: root.cardBuildId
            val cut = chapterCardDao.slices(book, owner).singleOrNull { it.paragraphIndex == paragraph && spanOverrideKey(it.text,it.start,it.end) == key }
            val row = root.analysisId?.let { buildDao.segments(it) }?.singleOrNull { it.paragraphIndex == paragraph && spanOverrideKey(it.text,it.start,it.end) == key }
            require(cut != null || row != null) { "原句无法定位" }
            buildDao.upsertOverride(RaSegmentOverrideEntity(book,chapter,paragraph,key,actor,narrator,
                sourceKey=root.sourceKey,contentHash=root.contentHash,analysisId=owner,
                start=cut?.start ?: requireNotNull(row).start,end=cut?.end ?: requireNotNull(row).end))
        }

    /** A manual assignment and its replay guard are one transaction. Fork shared scripts before changing any sentence. */
    suspend fun assign(book: String, chapter: Int, segments: List<String>, actor: String?, name: String, source: String?) {
        val generation = generationGate.generation()
        checkNotNull(generationGate.withPublication(book,generation) {
            database.withTransaction {
                val old = segments.map { id -> requireNotNull(buildDao.segment(id)) { "原剧本已变化" } }
                val owner = old.map { it.analysisId }.distinct().single()
                val roots = buildDao.allBuildsOf(book).filter { it.analysisId == owner && it.chapterIndex == chapter && it.state == "SCRIPT_READY" }
                val root = roots.single { source == null || it.sourceKey == source }
                val original = requireNotNull(buildDao.getAnalysisById(owner))
                val input = PublicationProof.read(chapterCardDao.slices(book,owner))
                val rows = buildDao.segments(owner)
                val perf = directionDao.lines("line_$owner")
                require(PublicationProof.original(input) == original.sliceDigest && PublicationProof.script(owner,input,rows,perf) == original.scriptDigest)
                val clone = roots.size > 1 || root.sourceKey != original.sourceKey
                val id = if (clone) "script_${UUID.randomUUID()}" else owner
                val now = System.currentTimeMillis()
                val lines = perf.associateBy { it.segmentId }
                val performance = mutableListOf<RaDirectionLineEntity>()
                if (actor != null) {
                    require(cardDao.cardByInternalId(actor)?.bookKey == book)
                    attachManualCardToChapters(book,root.sourceKey,setOf(chapter),actor)
                }
                val roster = requireNotNull(chapterCardDao.get(book,root.sourceKey,chapter,root.contentHash))
                val result = rows.map { line ->
                    val newId = if (clone) SpeechIdentity.segmentId(id,line.paragraphIndex,line.start,line.end) else line.id
                    val row = line.copy(id=newId,analysisId=id)
                    val next = if (line.id !in segments) row else {
                        val fragments = input.filter { it.sliceNo in line.sliceNoStart..line.sliceNoEnd }
                        for (unit in fragments) buildDao.upsertOverride(RaSegmentOverrideEntity(book,chapter,unit.paragraphIndex,
                            spanOverrideKey(unit.text,unit.start,unit.end),actor,actor==null,sourceKey=root.sourceKey,
                            contentHash=root.contentHash,analysisId=id,start=unit.start,end=unit.end))
                        row.copy(characterId=actor,roleType=if(actor==null) "narrator" else "character",
                            surfaceName=if(actor==null) "" else name,source="user",updatedAt=now)
                    }
                    if (next.characterId != null) performance += lines[line.id]?.copy(planId="line_$id",segmentId=newId)
                        ?: RaDirectionLineEntity("line_$id",newId)
                    next
                }
                if (clone) {
                    require(writeScript(ScriptPublication(book,root.sourceKey,chapter,root.contentHash,"",id,input,result,performance,
                        modelId=original.modelId,replaceExisting=true,expectedCardBuildId=root.cardBuildId),generation,
                        PublicationProof.script(id,input,result,performance), UUID.randomUUID().toString()))
                } else {
                    buildDao.upsertSegments(result)
                    directionDao.purgeLines(listOf("line_$id"))
                    if (performance.isNotEmpty()) directionDao.upsertLines(performance)
                    buildDao.upsertAnalysis(original.copy(scriptDigest=PublicationProof.script(id,input,result,performance),updatedAt=now))
                    buildDao.upsertBuild(root.copy(publicationId=UUID.randomUUID().toString(),updatedAt=now))
                    updateUtterances(roster,id)
                }
                directionDao.stalePlaybackPlan(id,now)
                check(generationGate.isCurrent(book,generation))
            }
        })
    }

    internal data class PublishedSpeech(val segments: List<RaSegmentEntity>, val lines: List<RaDirectionLineEntity>)

    /** 共享源沿用原件 owner；合法空章也必须有完整的 0 片凭据。演绎和段在同一快照读出。 */
    internal suspend fun verifyPublishedScript(build: RaChapterBuildEntity): PublishedSpeech {
        val invalid = "本章剧本原片不完整，请重新分析"
        val id = build.analysisId ?: error(invalid)
        return database.withTransaction {
            val analysis = buildDao.getAnalysisById(id) ?: error(invalid)
            check(build.state == "SCRIPT_READY" && analysis.status == "RESOLVED" &&
                analysis.bookKey == build.bookKey && analysis.chapterIndex == build.chapterIndex &&
                analysis.contentHash == build.contentHash && analysis.cardBuildId == build.cardBuildId &&
                analysis.splitterVersion == ChapterSlicer.VERSION) { invalid }
            val original = chapterCardDao.original(build.bookKey,build.cardBuildId) ?: error(invalid)
            check(original.contentHash == analysis.contentHash && original.chapterIndex == build.chapterIndex &&
                original.expectedN == analysis.expectedN && original.sliceDigest == analysis.sliceDigest &&
                original.splitterVersion == analysis.splitterVersion && original.emptyReason == analysis.emptyReason) { invalid }
            val rows = chapterCardDao.slices(build.bookKey, id)
            check(rows.size == analysis.expectedN && rows.all {
                it.chapterIndex == build.chapterIndex && it.contentHash == build.contentHash &&
                    it.splitterVersion == analysis.splitterVersion
            } && analysis.emptyReason == (if (rows.isEmpty()) PublicationProof.EMPTY else "")) { invalid }
            val slices = PublicationProof.read(rows)
            val segments = buildDao.segments(id)
            val plan = directionDao.plan(id, "LINE_PERFORMANCE") ?: error(invalid)
            check(plan.id == "line_$id" && plan.status == "READY" && plan.bookKey == build.bookKey &&
                plan.chapterIndex == build.chapterIndex) { invalid }
            val lines = directionDao.lines(plan.id)
            check(segments.all { it.bookKey == build.bookKey && it.chapterIndex == build.chapterIndex } &&
                PublicationProof.original(slices) == analysis.sliceDigest &&
                PublicationProof.script(id, slices, segments, lines) == analysis.scriptDigest) { invalid }
            check(buildDao.getBuild(build.bookKey, build.sourceKey, build.chapterIndex)?.publicationId == build.publicationId) {
                "本章已换版，请重新读取"
            }
            PublishedSpeech(segments, lines)
        }
    }

    @androidx.annotation.VisibleForTesting
    internal suspend fun scripts(analysisId: String): List<RaSegmentEntity> = withContext(Dispatchers.IO) {
        buildDao.segments(analysisId)
    }

    @androidx.annotation.VisibleForTesting
    internal suspend fun lines(analysisId: String): List<RaDirectionLineEntity> = withContext(Dispatchers.IO) {
        directionDao.plan(analysisId, "LINE_PERFORMANCE")?.let { directionDao.lines(it.id) } ?: emptyList()
    }

    suspend fun checkpoint(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        stage: String,
        generation: Long,
    ): RaStageCheckpointEntity? = withContext(Dispatchers.IO) {
        planADao.checkpoint(bookKey, sourceKey, chapterIndex, contentHash, stage, generation)
    }

    suspend fun overrides(bookKey: String, chapterIndex: Int, source: String, hash: String) = withContext(Dispatchers.IO) {
        val root = buildDao.getBuild(bookKey,source,chapterIndex)
        buildDao.overrides(bookKey, chapterIndex).filter { it.sourceKey == source && it.contentHash == hash &&
            it.analysisId == (root?.analysisId ?: root?.cardBuildId) }
    }

    /** 结构能解码但身份闭集失败的草稿不可反复命中。只撤销同代、同输入的候选。 */
    internal suspend fun discardRejected(book: String, source: String, chapter: Int, hash: String,
        generation: Long, fingerprints: Map<String,String>) {
        generationGate.withPublication(book,generation) {
            database.withTransaction {
                for ((stage,fingerprint) in fingerprints) {
                    planADao.discardCandidate(stableId("$book|$source|$chapter|$hash|$stage|$generation"),fingerprint)
                }
            }
        }
    }

    suspend fun saveCheckpoint(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        check: CardCheckpoint,
        generation: Long,
    ) = withContext(Dispatchers.IO) {
        generationGate.withPublication(bookKey, generation) {
            database.withTransaction {
                if (generationGate.isCurrent(bookKey, generation)) {
                    writeCheckpoint(bookKey, sourceKey, chapterIndex, contentHash, check, generation)
                }
            }
        }
        Unit
    }

    private suspend fun writeCheckpoint(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        check: CardCheckpoint,
        generation: Long = 0L,
    ) {
        val now = System.currentTimeMillis()
        planADao.upsertCheckpoint(
            RaStageCheckpointEntity(
                id = stableId("$bookKey|$sourceKey|$chapterIndex|$contentHash|${check.stage}|$generation"),
                bookKey = bookKey,
                sourceKey = sourceKey,
                chapterIndex = chapterIndex,
                contentHash = contentHash,
                stage = check.stage,
                generation = generation,
                semanticVersion = "cards_v1.0",
                inputFingerprint = check.fingerprint,
                parentDigest = check.parentDigest,
                payloadJson = check.payloadJson,
                modelId = check.modelId,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    // ---------------- 删除 ----------------

    /**
     * 03 §6.3：轻量删章只清剧本/演绎/声景，人物卡保留并降回 CARDS_READY；
     * 尾部回滚删除 >=T 的章版本与派生数据，并按剩余最高版本恢复卡 head。
     */
    suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        chapterIndexes: List<Int>,
        rollbackFrom: Int? = null,
        deferPlanRemoval: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val affected = database.withTransaction {
            val now = System.currentTimeMillis()
            val chapters = if (rollbackFrom != null) {
                val touched = buildDao.allBuildsOf(bookKey).map { it.chapterIndex } + chapterCardDao.ofBook(bookKey).map { it.chapterIndex } +
                    buildDao.allAnalysesOf(bookKey).map { it.chapterIndex } + chapterCardDao.slicesOfBook(bookKey).map { it.chapterIndex } +
                    buildDao.overridesOfBook(bookKey).map { it.chapterIndex } + directionDao.plansOfBook(bookKey).map { it.chapterIndex } +
                    cardDao.versionsOfBook(bookKey).map { it.chapterIndex } + chapterIndexes + rollbackFrom
                planADao.deleteBookCheckpoints(bookKey)
                touched.filter { it>=rollbackFrom }.distinct()
            } else {
                chapterIndexes.distinct()
            }
            if (chapters.isEmpty()) return@withTransaction emptySet<Int>()
            if (rollbackFrom == null) {
                val roots = buildDao.allBuildsOf(bookKey)
                val selected = roots.filter { it.sourceKey == sourceKey && it.chapterIndex in chapters && it.state == "SCRIPT_READY" }
                val others = roots - selected.toSet()
                val retained = others.mapNotNullTo(hashSetOf()) { it.analysisId }
                val roster = chapterCardDao.active(bookKey, sourceKey).associateBy { it.chapterIndex }
                val touched = hashSetOf<String>()
                val remove = hashSetOf<String>()
                for (root in selected) {
                    val id = requireNotNull(root.analysisId)
                    val c = requireNotNull(roster[root.chapterIndex]) { "本源名册已失效" }
                    val a = requireNotNull(buildDao.getAnalysisById(id))
                    check(a.bookKey == bookKey && a.cardBuildId == root.cardBuildId && a.contentHash == root.contentHash &&
                        a.chapterIndex == root.chapterIndex && chapterCardDao.original(bookKey, root.cardBuildId) != null)
                    planADao.deleteChapterCheckpoints(bookKey, sourceKey, root.chapterIndex, root.contentHash)
                    buildDao.deleteScriptEdits(bookKey, sourceKey, root.chapterIndex, root.contentHash, id)
                    if (id !in retained) remove += id
                    touched += RaJsonCodec.decode<List<String>>(c.cardIdsJson)
                    buildDao.upsertBuild(root.copy(state = "CARDS_READY", analysisId = null, failReason = "",
                        publicationId = UUID.randomUUID().toString(), updatedAt = now))
                }
                if (remove.isNotEmpty()) {
                    directionDao.deletePlansCompletely(directionDao.plansOfBook(bookKey).filter { it.analysisId in remove }.map { it.id })
                    remove.forEach { chapterCardDao.deleteSlicesOfAnalysis(bookKey, it) }
                    remove.chunked(800).forEach { buildDao.deleteSegmentsByAnalysisIds(it); buildDao.deleteAnalysesByIds(it) }
                }
                if (touched.isNotEmpty()) recountPresence(bookKey, touched)
                return@withTransaction selected.map { it.chapterIndex }.toSet() - others.map { it.chapterIndex }.toSet()
            }
            val analysisIds = buildDao.allAnalysesOf(bookKey).filter { it.chapterIndex >= rollbackFrom }.map { it.id }
            directionDao.deletePlansCompletely(directionDao.plansOfBook(bookKey).filter { it.chapterIndex >= rollbackFrom }.map { it.id })
            analysisIds.chunked(800).forEach { buildDao.deleteSegmentsByAnalysisIds(it); buildDao.deleteAnalysesByIds(it) }
            chapters.chunked(800).forEach {
                chapterCardDao.deleteSlicesOfChapters(bookKey, it)
                buildDao.deleteOverridesOfChapters(bookKey, it)
                buildDao.deleteBuildsAllSources(bookKey, it)
            }
            cardDao.maxCardNumber(bookKey)?.let { characterCards.rememberCardNumber(bookKey, it) }
            cardDao.deleteVersionsFrom(bookKey, rollbackFrom)
            cardDao.deleteChangesFrom(bookKey, rollbackFrom)
            cardDao.deleteLinksFrom(bookKey, rollbackFrom)
            cardDao.deleteRedirectsFrom(bookKey, rollbackFrom)
            chapterCardDao.deleteFrom(bookKey, rollbackFrom)
            chapterCardDao.deleteOriginals(bookKey, rollbackFrom)
            restoreCardsFromVersions(bookKey, rollbackFrom, now)
            chapters.toSet()
        }
        if (!deferPlanRemoval && affected.isNotEmpty()) AudioPlanStore.delete(bookKey,
            buildDao.identitiesOf(bookKey).mapTo(hashSetOf()) { it.bookUrl }, if(rollbackFrom==null) affected else null, rollbackFrom)
    }

    private suspend fun restoreCardsFromVersions(bookKey: String, fromChapter: Int, now: Long) {
        val activeScripts = buildDao.allBuildsOf(bookKey).mapNotNullTo(hashSetOf()) { it.analysisId }
        val labels = chapterCardDao.originals(bookKey).associate { it.cardBuildId to it.label }
        val spoken = mutableMapOf<String, Pair<Int, String>>()
        buildDao.allAnalysesOf(bookKey).filter { it.id in activeScripts }.sortedBy { it.chapterIndex }.forEach { a ->
            for (id in SpokenPresence.overlay(a).keys) spoken.putIfAbsent(id, a.chapterIndex to labels.getValue(a.cardBuildId))
        }
        for (card in cardDao.allCards(bookKey)) {
            val id = card.internalId
            val latest = cardDao.latestVersionBefore(bookKey,id,fromChapter)
            val overrides = planADao.overrides(bookKey,id)
            val existing = requireNotNull(characterCards.decode(card.cardDocumentJson)) { "人物档案损坏" }
            val user = overrides.any { !it.deleted && it.value.isNotBlank() } || existing.base.name.reason=="用户手动添加" ||
                cardDao.voice(id)?.locked==true || existing.voiceSource=="手动" || existing.portraitSource=="手动"
            if (latest == null && !user) {
                cardDao.deleteLinksOfCard(bookKey,id); cardDao.deleteVoice(id); cardDao.deleteCard(id)
                continue
            }
            val raw = if (latest != null) latest.cardDocumentJson.cardDoc() else identityOnly(existing)
            val restored = CardDesign.complete(characterCards.applyUserOverrides(raw,latest?.createdAt ?: 0L,overrides))
            val doc = spoken[id]?.let { (chapter, label) -> restored.withWitness(chapter, label, "S3") } ?: restored
            cardDao.saveExistingCard(card.copy(displayName=doc.base.name.value,roleType=doc.base.roleType.value,gender=doc.base.gender.value,
                ageBand=doc.base.age.value,aliasesJson=aliasArray(doc),hasOpenDoubts=doc.doubts.isNotEmpty(),
                cardDocumentJson=characterCards.encode(doc),currentChapter=latest?.chapterIndex ?: -1,
                summaryText=doc.summary.text,firstAppearanceIndex=doc.firstAppearanceIndex,
                firstAppearanceLabel=doc.firstAppearanceLabel,typeOrigin=doc.classification,
                cardRevision=card.cardRevision+1,firstChapter=if (latest==null) -1 else minOf(card.firstChapter,latest.chapterIndex),
                status=if (cardDao.redirect(id)==null) "ACTIVE" else "MERGED",updatedAt=now))
        }
        recountPresence(bookKey,cardDao.allCards(bookKey).map { it.internalId })
    }

    suspend fun deleteBook(bookKey: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            buildDao.identitiesOf(bookKey).forEach { buildDao.deleteIdentity(it.bookUrl) }
            cardDao.deleteChangesOfBook(bookKey)
            cardDao.deleteRedirectsOfBook(bookKey)
            cardDao.deleteLinksOfBook(bookKey)
            cardDao.deleteVoicesOfBook(bookKey)
            cardDao.deleteVersionsOfBook(bookKey)
            cardDao.deleteCardsOfBook(bookKey)
            chapterCardDao.deleteOriginals(bookKey)
            chapterCardDao.deleteOfBook(bookKey)
            chapterCardDao.deleteSlicesOfBook(bookKey)
            planADao.deleteBookCheckpoints(bookKey)
            planADao.deleteOverridesOfBook(bookKey)
            planADao.deleteEventsOfBook(bookKey)
            directionDao.deleteLinesOfBook(bookKey)
            directionDao.deleteAudioOfBook(bookKey)
            directionDao.deletePlansOfBook(bookKey)
            buildDao.deleteSegmentsOfBook(bookKey)
            buildDao.deleteAnalysesOfBook(bookKey)
            buildDao.deleteOverridesOfBook(bookKey)
            val builds = buildDao.allBuildsOf(bookKey)
            if (builds.isNotEmpty()) {
                buildDao.deleteBuildsAllSources(bookKey, builds.map { it.chapterIndex }.distinct())
            }
        }
    }

    // ---------------- 内部 ----------------

    private fun aliasArray(document: CardDocument): String {
        val array = JSONArray()
        document.base.aliases.forEach { array.put(it.value) }
        return array.toString()
    }

    private fun minimalJson(card: RaCardEntity): String = JSONObject().apply {
        put("displayName", card.displayName)
        put("roleType", card.roleType)
        put("gender", card.gender)
        put("ageBand", card.ageBand)
        put("status", card.status)
    }.toString()

    private fun minimalJson(document: CardDocument): String = JSONObject().apply {
        put("displayName", document.base.name.value)
        put("roleType", document.base.roleType.value)
        put("gender", document.base.gender.value)
        put("ageBand", document.base.age.value)
        put("doubts", document.doubts.size)
        put("details", document.details.effectiveCount)
    }.toString()

    private fun tempMapJson(plan: CardPublicationPlan): String {
        val root = JSONObject()
        plan.tempMappings.forEach { mapping ->
            root.put(
                mapping.tempId,
                JSONObject().apply {
                    put("internalId", mapping.internalId)
                    put("cardId", mapping.cardId)
                    put("decision", mapping.decision)
                    mapping.targetInternalId?.let { put("target", it) }
                },
            )
        }
        return root.toString()
    }

    private fun number(cardId: String): Int = cardId.substringAfterLast('_').toIntOrNull() ?: 0

    private fun stableId(source: String): String =
        UUID.nameUUIDFromBytes(source.toByteArray(Charsets.UTF_8)).toString()
}
