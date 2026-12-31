package io.legado.app.data.repository

import androidx.room.withTransaction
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
import io.legado.app.help.readaloud.cardfirst.PlannedCard
import io.legado.app.help.readaloud.cardfirst.ChapterSlicer
import io.legado.app.help.readaloud.cardfirst.ChapterSlice
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.utils.ChapterLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.legado.app.domain.model.readaloud.cards.ChapterPresence
import io.legado.app.help.readaloud.cardfirst.ChapterEvidence
import io.legado.app.data.entities.readaloud.RaCardChangeEntity
import java.util.UUID

data class CardCheckpoint(
    val stage: String,
    val fingerprint: String,
    val payloadJson: String,
    val modelId: String = "",
    val parentDigest: String = "",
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
    private val generationGate: RaBuildGenerationGate,
) {

    suspend fun chapterCards(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
    ): RaChapterCardsEntity? = withContext(Dispatchers.IO) {
        chapterCardDao.get(bookKey, sourceKey, chapterIndex, contentHash)?.takeIf { it.status == "CARDS_READY" }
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
                val original = chapterCardDao.atChapter(bookKey, chapterIndex).firstOrNull {
                    it.sourceKey != sourceKey && it.contentHash == contentHash && it.status == "CARDS_READY"
                } ?: return@withTransaction false
                val now = System.currentTimeMillis()
                chapterCardDao.upsert(original.copy(
                    id = stableId("$bookKey|$sourceKey|$chapterIndex|$contentHash"),
                    sourceKey = sourceKey, createdAt = now, updatedAt = now,
                ))
                val build = buildDao.getBuild(bookKey, original.sourceKey, chapterIndex)
                val analysis = build?.analysisId?.let { buildDao.getAnalysisById(it) }
                val scriptReady = build?.state == "SCRIPT_READY" && build.contentHash == contentHash &&
                    analysis?.contentHash == contentHash && analysis.resolverVersion == "cards_v1.0"
                buildDao.upsertBuild(RaChapterBuildEntity(
                    bookKey, sourceKey, chapterIndex, contentHash,
                    state = if (scriptReady) "SCRIPT_READY" else "CARDS_READY",
                    analysisId = if (scriptReady) build.analysisId else null,
                    createdAt = now, updatedAt = now,
                ))
                true
            }
        } ?: false
    }

    suspend fun chapterCardsOfBook(bookKey: String): List<RaChapterCardsEntity> = withContext(Dispatchers.IO) {
        chapterCardDao.ofBook(bookKey)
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
            val document = characterCards.document(card) ?: return@withTransaction
            val now = System.currentTimeMillis()
            chapterIndexes.sorted().forEach { chapter ->
                val build = buildDao.getBuild(bookKey, sourceKey, chapter) ?: return@forEach
                val analysisId = build.analysisId ?: return@forEach
                val row = chapterCardDao.get(bookKey, sourceKey, chapter, build.contentHash) ?: return@forEach
                val ids = runCatching { val array = JSONArray(row.cardIdsJson); (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.toMutableSet() }.getOrDefault(LinkedHashSet())
                ids.add(internalCardId)
                chapterCardDao.upsert(row.copy(cardIdsJson = JSONArray(ids.toList()).toString(), updatedAt = now))
                val previous = cardDao.versionAt(bookKey, internalCardId, chapter)
                cardDao.upsertVersion(
                    RaCardVersionEntity(
                        id = previous?.id ?: stableId("$bookKey|$internalCardId|$chapter|manual"),
                        bookKey = bookKey,
                        internalCardId = internalCardId,
                        cardId = card.cardId,
                        chapterIndex = chapter,
                        cardBuildId = row.cardBuildId,
                        displayName = card.displayName,
                        roleType = card.roleType,
                        gender = card.gender,
                        ageBand = card.ageBand,
                        aliasesJson = card.aliasesJson,
                        hasOpenDoubts = card.hasOpenDoubts,
                        detailCount = document.details.effectiveCount,
                        cardDocumentJson = previous?.cardDocumentJson ?: characterCards.encode(document.copy(chapterPresence = emptyList())),
                        inputRevisionHash = "manual-split:$analysisId",
                        isCurrent = true,
                        createdAt = previous?.createdAt ?: now,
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
        buildDao.getAnalysis(bookKey, sourceKey, chapterIndex, contentHash, resolverVersion) != null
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

    /** CARDS_READY 发布：临时号→正式号、卡/版本/关联/重定向/名册/断点同事务。 */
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
    ): Boolean = withContext(Dispatchers.IO) {
        generationGate.withPublication(bookKey, generation) {
            database.withTransaction {
                if (!generationGate.isCurrent(bookKey, generation) || !guard()) return@withTransaction false
            val existing = chapterCardDao.get(bookKey, sourceKey, chapterIndex, contentHash)
            if (existing?.status == "CARDS_READY" && !replaceExisting) return@withTransaction true
            for (constraint in plan.userConstraints) {
                val current = cardDao.cardByInternalId(constraint.internalId) ?: return@withTransaction false
                if (current.bookKey != bookKey || current.cardRevision != constraint.expectedCardRevision) {
                    return@withTransaction false
                }
                val currentOverrides = planADao.overrides(bookKey, constraint.internalId).map {
                    UserOverrideSnapshot(it.fieldKey, it.value, it.deleted, it.locked, it.revision)
                }
                if (currentOverrides != constraint.overrides) return@withTransaction false
                val currentVoice = cardDao.voice(constraint.internalId)
                val currentVoiceLocked = currentVoice?.locked == true || currentOverrides.any {
                    it.fieldKey == "voice" && it.locked && !it.deleted
                }
                // 上章 S2 在途的自动设计完成不改变用户约束；用户改声线仍须拒绝过期发布。
                val completedDesign = currentVoice?.source == "design" && !currentVoiceLocked &&
                    (constraint.voiceRevision ?: 0L) + 1 == currentVoice.voiceRevision
                if (currentVoiceLocked != constraint.voiceLocked || (!completedDesign &&
                        (currentVoice?.voiceTag != constraint.voiceTag || currentVoice?.voiceRevision != constraint.voiceRevision))
                ) return@withTransaction false
            }
            val nextNumber = characterCards.nextCardNumber(bookKey)
            val newNumbers = plan.cards.filter { cardDao.cardByInternalId(it.internalId) == null }
                .map { number(it.cardId) }
            if (newNumbers.any { it < nextNumber } || newNumbers.distinct().size != newNumbers.size) return@withTransaction false
            plan.cards.maxOfOrNull { number(it.cardId) }?.let { characterCards.rememberCardNumber(bookKey, it) }
            val now = System.currentTimeMillis()
            if (replaceExisting) {
                val future = chapterCardDao.ofSource(bookKey, sourceKey).filter { it.chapterIndex > chapterIndex }
                if (future.isNotEmpty()) cardDao.retireBuildVersions(bookKey, future.map { it.cardBuildId })
                future.forEach { row ->
                    chapterCardDao.upsert(row.copy(status = "STALE", updatedAt = now))
                    buildDao.getBuild(bookKey, sourceKey, row.chapterIndex)?.let { build ->
                        buildDao.upsertBuild(build.copy(state = "STALE", updatedAt = now))
                    }
                }
                // The previous playable result remains intact until this replacement transaction succeeds.
                buildDao.getBuild(bookKey, sourceKey, chapterIndex)?.analysisId?.let { analysis ->
                    buildDao.deleteSegments(analysis)
                    directionDao.deletePlansCompletely(directionDao.plansOfChapter(bookKey, chapterIndex)
                        .filter { it.analysisId == analysis }.map { it.id })
                }
            }
            chapterCardDao.upsertSlices(slices.map { slice ->
                RaChapterSliceEntity(analysisId = requestKey, bookKey = bookKey, chapterIndex = chapterIndex,
                    sliceNo = slice.sliceNo, paragraphIndex = slice.paragraphIndex, fragIndex = slice.fragIndex,
                    start = slice.start, end = slice.end, text = slice.text, splitterVersion = ChapterSlicer.VERSION,
                    contentHash = contentHash, createdAt = now)
            })
            // 本章所有卡共用一个 current 快照：先统一退休旧快照，再逐卡写入本次全量集。
            chapterCardDao.atChapter(bookKey, chapterIndex).filter { it.sourceKey == sourceKey }.forEach {
                cardDao.retireChanges(bookKey, it.cardBuildId, chapterIndex)
            }
            cardDao.retireVersionsAt(bookKey, chapterIndex)

            plan.cards.forEach { planned ->
                val document = planned.document
                val aliasesJson = aliasArray(document)
                val head = cardDao.cardByInternalId(planned.internalId)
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
                    cardDao.updateHead(
                        internalId = planned.internalId,
                        displayName = document.base.name.value,
                        roleType = document.base.roleType.value,
                        gender = document.base.gender.value,
                        ageBand = document.base.age.value,
                        aliasesJson = aliasesJson,
                        hasOpenDoubts = document.doubts.isNotEmpty(),
                        documentJson = characterCards.encode(document),
                        lastChapter = lastChapter,
                        currentChapter = currentChapter,
                        appearanceCount = appearanceCount,
                        updatedAt = now,
                    )
                }
                // 本章所有卡的 current 标记已在循环前统一退休。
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

            if (replaceExisting) {
                // A head from an invalidated future version cannot override the new effective chain.
                cardDao.allCards(bookKey).forEach { head ->
                    val latest = cardDao.latestVersion(bookKey, head.internalId) ?: return@forEach
                    if (latest.chapterIndex < head.currentChapter) {
                        val document = characterCards.decode(latest.cardDocumentJson) ?: return@forEach
                        cardDao.updateHead(head.internalId, document.base.name.value, document.base.roleType.value,
                            document.base.gender.value, document.base.age.value, aliasArray(document),
                            document.doubts.isNotEmpty(), latest.cardDocumentJson, latest.chapterIndex,
                            latest.chapterIndex, head.appearanceCount, now)
                    }
                }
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

            chapterCardDao.upsert(
                RaChapterCardsEntity(
                    id = stableId("$bookKey|$sourceKey|$chapterIndex|$contentHash"),
                    bookKey = bookKey,
                    sourceKey = sourceKey,
                    chapterIndex = chapterIndex,
                    contentHash = contentHash,
                    cardBuildId = requestKey,
                    cardIdsJson = JSONArray(plan.chapterInternalIds).toString(),
                    tempMapJson = tempMapJson(plan),
                    s1Fingerprint = s1Fingerprint,
                    s2Fingerprint = s2Fingerprint,
                    status = "CARDS_READY",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            recountPresence(bookKey, plan.cards.map { it.internalId })
            val currentBuild = buildDao.getBuild(bookKey, sourceKey, chapterIndex)
            buildDao.upsertBuild(
                RaChapterBuildEntity(
                    bookKey = bookKey,
                    sourceKey = sourceKey,
                    chapterIndex = chapterIndex,
                    contentHash = contentHash,
                    state = "CARDS_READY",
                    analysisId = null,
                    failReason = "",
                    attempts = currentBuild?.attempts ?: 0,
                    createdAt = currentBuild?.createdAt ?: now,
                    updatedAt = now,
                ),
            )
            checkpoint?.let { writeCheckpoint(bookKey, sourceKey, chapterIndex, contentHash, it, generation) }
            true
            }
        } ?: false
    }

    /** SCRIPT_READY 发布：切片/最终段/演绎/逐句声线一次性提交；CARDS_READY 不冒充可播。 */
    suspend fun publishScript(
        publication: ScriptPublication,
        requestKey: String,
        generation: Long,
        guard: () -> Boolean = { true },
    ): Boolean = withContext(Dispatchers.IO) {
        generationGate.withPublication(publication.bookKey, generation) {
            database.withTransaction {
                if (!generationGate.isCurrent(publication.bookKey, generation) || !guard()) return@withTransaction false
            val now = System.currentTimeMillis()
            val roster = chapterCardDao.get(publication.bookKey, publication.sourceKey, publication.chapterIndex, publication.contentHash)
            if (roster?.status != "CARDS_READY" || (publication.expectedCardBuildId != null && roster.cardBuildId != publication.expectedCardBuildId)) return@withTransaction false
            val currentBuild = buildDao.getBuild(
                publication.bookKey, publication.sourceKey, publication.chapterIndex,
            )
            if (!publication.replaceExisting && currentBuild?.state == "SCRIPT_READY" &&
                currentBuild.contentHash == publication.contentHash &&
                currentBuild.analysisId == publication.analysisId
            ) {
                return@withTransaction true
            }
            buildDao.deleteSegments(publication.analysisId)
            directionDao.deletePlansCompletely(directionDao.plansOfChapter(publication.bookKey, publication.chapterIndex)
                .filter { it.analysisId == publication.analysisId }.map { it.id })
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
                    batchId = null,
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
            true
            }
        } ?: false
    }

    private suspend fun recountPresence(book: String, ids: Collection<String>) {
        val chapters = chapterCardDao.ofBook(book).filter { it.status == "CARDS_READY" }
        val batches = chapters.groupBy { it.cardBuildId }
        val analyses = buildDao.allAnalysesOf(book).associateBy { it.id }
        val slices = chapterCardDao.slicesOfBook(book).groupBy { it.analysisId }
        fun valid(version: io.legado.app.data.entities.readaloud.RaCardVersionEntity, ref: CardRef): Boolean {
            if (ref.bookKey != book || ref.chapterIndex != version.chapterIndex || ref.sliceNo <= 0 || ref.contentHash.isBlank()) return false
            val row = batches[version.cardBuildId].orEmpty().firstOrNull {
                it.chapterIndex == version.chapterIndex && it.sourceKey == ref.sourceKey && it.contentHash == ref.contentHash
            } ?: return false
            val owners = buildList {
                add(row.cardBuildId)
                analyses.values.filter { it.sourceKey == row.sourceKey && it.chapterIndex == row.chapterIndex &&
                    it.contentHash == row.contentHash && it.bookKey == book }.forEach { add(it.id) }
            }.toSet()
            return owners.any { analysisId -> slices[analysisId].orEmpty().any { slice ->
                slice.sliceNo == ref.sliceNo && slice.bookKey == book && slice.chapterIndex == ref.chapterIndex &&
                    slice.contentHash == ref.contentHash && slice.text.isNotBlank() && slice.start >= 0 && slice.end > slice.start
            } }
        }
        for (id in ids.distinct()) {
            val hits = cardDao.versionsOfCard(book, id).filter { version -> version.isCurrent &&
                characterCards.decode(version.cardDocumentJson)?.chapterPresence.orEmpty().any { presence ->
                    presence.kind in setOf("出场", "提及") && presence.refs.any { valid(version, it) }
                }
            }.map { it.chapterIndex }.distinct()
            cardDao.updatePresence(book, id, hits.size, hits.maxOrNull() ?: -1)
        }
    }

    /** Rebuild the revocable part, never merge S3 proof into S1 facts. Caller holds the Room transaction. */
    private suspend fun updateUtterances(row: RaChapterCardsEntity, analysis: String?) {
        val book = row.bookKey
        val batch = row.cardBuildId
        val analysisRow = analysis?.let { buildDao.getAnalysisById(it) }?.takeIf {
            it.bookKey == book && it.sourceKey == row.sourceKey && it.chapterIndex == row.chapterIndex &&
                it.contentHash == row.contentHash && it.status == "RESOLVED"
        }
        val build = buildDao.getBuild(book, row.sourceKey, row.chapterIndex)?.takeIf {
            it.state == "SCRIPT_READY" && it.analysisId == analysisRow?.id && it.contentHash == row.contentHash
        }
        val activeAnalysis = analysisRow?.id?.takeIf { build != null }
        val slices = activeAnalysis?.let { chapterCardDao.slices(book, it) }.orEmpty().filter {
            it.bookKey == book && it.chapterIndex == row.chapterIndex && it.contentHash == row.contentHash &&
                it.text.isNotBlank() && it.start >= 0 && it.end > it.start
        }.associate { it.sliceNo to ChapterSlice(it.sliceNo, it.paragraphIndex, it.fragIndex, it.start, it.end, it.text) }
        val actors = activeAnalysis?.let { buildDao.segments(it) }.orEmpty().filter {
            it.bookKey == book && it.chapterIndex == row.chapterIndex
        }.groupBy { it.characterId }
        val versions = cardDao.versionsForBuild(book, batch).filter { it.isCurrent && it.chapterIndex == row.chapterIndex }
        val existing = cardDao.allChangesOfBook(book).filter { it.requestKey == batch && it.source == "ai" }
        val substantial = existing.filterNot { it.op in setOf("APPEAR", "MENTION") }.map { it.internalCardId }.toSet()
        cardDao.clearAppearances(book, batch)
        for (v in versions) {
            val old = characterCards.decode(v.cardDocumentJson) ?: continue
            val refs = actors[v.internalCardId].orEmpty().flatMap { ChapterEvidence.utterance(it, slices) }.distinct()
                .map { CardRef(book, row.sourceKey, row.chapterIndex, row.contentHash, it) }
            val s1 = old.chapterPresence.filter { it.source == "S1" }
            val s3 = refs.takeIf { it.isNotEmpty() }?.let {
                ChapterPresence("出场", "S3", it, "本章已校验的台词归属")
            }
            val presence = s1 + listOfNotNull(s3)
            if (presence != old.chapterPresence) cardDao.upsertVersion(v.copy(
                cardDocumentJson = characterCards.encode(old.copy(chapterPresence = presence))))
            if (v.internalCardId in substantial || presence.isEmpty()) continue
            val chosen = ChapterEvidence.selected(presence)
            val prior = existing.firstOrNull { it.internalCardId == v.internalCardId }
            cardDao.insertChange(RaCardChangeEntity(id = prior?.id ?: stableId("$batch|${v.id}|presence"),
                bookKey = book, chapterIndex = row.chapterIndex, internalCardId = v.internalCardId,
                op = if (chosen.kind == "出场") "APPEAR" else "MENTION",
                reason = ChapterEvidence.describe(chosen), refsJson = characterCards.encodeRefs(chosen.refs.distinct()),
                requestKey = batch, modelId = prior?.modelId.orEmpty(), createdAt = prior?.createdAt ?: v.createdAt))
        }
        recountPresence(book, versions.map { it.internalCardId })
    }

    suspend fun assign(book: String, chapter: Int, segments: List<String>, actor: String?, name: String) = database.withTransaction {
        buildDao.assignSegments(book, chapter, segments, actor, if (actor == null) "narrator" else "character", name, System.currentTimeMillis())
        val touched = segments.mapNotNull { buildDao.segment(it)?.analysisId }.distinct()
        for (id in touched) {
            val analysis = buildDao.getAnalysisById(id) ?: continue
            if (analysis.bookKey != book || analysis.chapterIndex != chapter) continue
            val row = chapterCardDao.get(book, analysis.sourceKey, chapter, analysis.contentHash) ?: continue
            if (actor != null) attachManualCardToChapters(book, analysis.sourceKey, setOf(chapter), actor)
            updateUtterances(row, id)
        }
    }

    suspend fun scripts(analysisId: String): List<RaSegmentEntity> = withContext(Dispatchers.IO) {
        buildDao.segments(analysisId)
    }

    suspend fun lines(analysisId: String): List<RaDirectionLineEntity> = withContext(Dispatchers.IO) {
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

    suspend fun overrides(bookKey: String, chapterIndex: Int) = withContext(Dispatchers.IO) {
        buildDao.overrides(bookKey, chapterIndex)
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
            chapters.forEach { planADao.deleteChapterCheckpoints(bookKey, it) }
            val analyses = buildDao.analysesForChapters(bookKey, chapters)
            if (rollbackFrom == null) chapters.forEach { chapter ->
                chapterCardDao.atChapter(bookKey, chapter).distinctBy { it.cardBuildId }.forEach { updateUtterances(it, null) }
            }
            val analysisIds = analyses.map { it.id }
            if (analysisIds.isNotEmpty()) {
                buildDao.deleteSegmentsByAnalysisIds(analysisIds)
                buildDao.deleteAnalysesByIds(analysisIds)
            }
            if (rollbackFrom != null) chapterCardDao.deleteSlicesOfChapters(bookKey, chapters)
            else {
                val owners=chapterCardDao.ofBook(bookKey).map { it.cardBuildId }.toSet()
                analysisIds.filterNot { it in owners }.forEach { chapterCardDao.deleteSlicesOfAnalysis(bookKey, it) }
            }
            buildDao.deleteOverridesOfChapters(bookKey, chapters)
            directionDao.deletePlansCompletely(directionDao.plansOfChapters(bookKey, chapters).map { it.id })
            if (rollbackFrom != null) {
                cardDao.maxCardNumber(bookKey)?.let { characterCards.rememberCardNumber(bookKey, it) }
                cardDao.deleteVersionsFrom(bookKey, rollbackFrom)
                cardDao.deleteChangesFrom(bookKey, rollbackFrom)
                cardDao.deleteLinksFrom(bookKey, rollbackFrom)
                cardDao.deleteRedirectsFrom(bookKey, rollbackFrom)
                chapterCardDao.deleteFrom(bookKey, rollbackFrom)
                chapterCardDao.deleteOriginals(bookKey, rollbackFrom)
            }
            val builds = buildDao.allBuildsOf(bookKey).filter { it.chapterIndex in chapters }
            builds.forEach { build ->
                val hasCards = chapterCardDao.atChapter(bookKey, build.chapterIndex).isNotEmpty()
                if (!hasCards || rollbackFrom != null) {
                    buildDao.deleteBuildsAllSources(bookKey, listOf(build.chapterIndex))
                } else {
                    buildDao.upsertBuild(
                        build.copy(
                            state = "CARDS_READY",
                            analysisId = null,
                            failReason = "",
                            updatedAt = now,
                        ),
                    )
                }
            }
            if (rollbackFrom != null) {
                restoreCardsFromVersions(bookKey, rollbackFrom, now)
            }
            chapters.toSet()
        }
        if (!deferPlanRemoval && affected.isNotEmpty()) AudioPlanStore.delete(bookKey,
            buildDao.identitiesOf(bookKey).mapTo(hashSetOf()) { it.bookUrl }, if(rollbackFrom==null) affected else null, rollbackFrom)
    }

    private suspend fun restoreCardsFromVersions(bookKey: String, fromChapter: Int, now: Long) {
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
            val raw = if (latest!=null) latest.cardDocumentJson.cardDoc() else {
                fun minimal(f: io.legado.app.domain.model.readaloud.cards.CardFact) = f.copy(reason="未证实",refs=emptyList())
                val base=existing.base
                CardDocument(base.copy(name=minimal(base.name),roleType=minimal(base.roleType),gender=minimal(base.gender),age=minimal(base.age),
                    bodyForm=io.legado.app.domain.model.readaloud.cards.CardFact("人形","默认人形"),aliases=emptyList()),
                    summary=io.legado.app.domain.model.readaloud.cards.CardText(""),
                    voiceDesign=existing.voiceDesign.takeIf { existing.voiceSource=="手动" }.orEmpty(),
                    portraitDesign=existing.portraitDesign.takeIf { existing.portraitSource=="手动" }.orEmpty(),
                    voiceSource=existing.voiceSource.takeIf { it=="手动" }.orEmpty(),portraitSource=existing.portraitSource.takeIf { it=="手动" }.orEmpty())
            }
            val doc=io.legado.app.help.readaloud.cardfirst.CardDesign.complete(
                characterCards.applyUserOverrides(raw,latest?.createdAt ?: 0L,overrides))
            cardDao.upsertCard(card.copy(displayName=doc.base.name.value,roleType=doc.base.roleType.value,gender=doc.base.gender.value,
                ageBand=doc.base.age.value,aliasesJson=aliasArray(doc),hasOpenDoubts=doc.doubts.isNotEmpty(),
                cardDocumentJson=characterCards.encode(doc),currentChapter=latest?.chapterIndex ?: -1,
                firstChapter=if (latest==null) -1 else card.firstChapter,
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
