package io.legado.app.help.readaloud.fourstage

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.v4.BalancedVoicePool
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.json.JSONArray

/** 所有写入均在一个 Room 事务中；快照只包含实际触及行，不做整库回档。 */
@Serializable
internal data class ProposalApplySnapshot(
    @SerialName("format") val format: String = "ra-proposal-snapshot",
    @SerialName("version") val version: Int = 1,
    @SerialName("proposalId") val proposalId: String,
    @SerialName("kind") val kind: String,
    @SerialName("targetCharacterId") val targetCharacterId: String,
    @SerialName("peerCharacterId") val peerCharacterId: String? = null,
    @SerialName("segments") val segments: List<RaSegmentEntity> = emptyList(),
    @SerialName("attributes") val attributes: List<RaAttributeObsEntity> = emptyList(),
    @SerialName("relations") val relations: List<RaRelationObsEntity> = emptyList(),
    @SerialName("localSpeakers") val localSpeakers: List<RaLocalSpeakerEntity> = emptyList(),
    @SerialName("localMentions") val localMentions: List<RaLocalMentionEntity> = emptyList(),
    @SerialName("characters") val characters: List<RaCharacterEntity> = emptyList(),
    @SerialName("createdVoiceProfiles") val createdVoiceProfiles: List<RaVoiceProfileEntity> = emptyList(),
    @SerialName("createdCharacterId") val createdCharacterId: String? = null,
    @SerialName("delegatedAliases") val delegatedAliases: List<RaCharacterAliasEntity> = emptyList(),
    @SerialName("delegatedProfiles") val delegatedProfiles: List<RaVoiceProfileEntity> = emptyList(),
    @SerialName("delegatedLinks") val delegatedLinks: List<RaIdentityLinkEntity> = emptyList(),
    @SerialName("delegatedRedirects") val delegatedRedirects: List<RaCharacterRedirectEntity> = emptyList(),
    @SerialName("delegatedEvents") val delegatedEvents: List<RaIdentityEventEntity> = emptyList(),
    @SerialName("delegatedEventIdsAfter") val delegatedEventIdsAfter: List<String> = emptyList(),
    @SerialName("delegatedMergeSource") val delegatedMergeSource: String = "",
    @SerialName("delegatedMergeEvent") val delegatedMergeEvent: String = "",
)


/** The import and revert write boundaries share the same global-key ownership checks. */
internal suspend fun ProposalApplySnapshot.isOwnedByBook(
    database: AppDatabase,
    book: String,
    availableActors: Set<String>,
    availableAnalyses: Set<String>,
): Boolean {
    val actors = database.raCharacterDao
    val builds = database.raBuildDao
    val ledger = database.raPlanADao
    suspend fun actor(id: String?): Boolean = id == null ||
        id in availableActors && actors.character(id)?.bookKey?.let { it == book } != false
    suspend fun optionalActor(id: String): Boolean = id.isBlank() || actor(id)
    suspend fun analysis(id: String): Boolean = id in availableAnalyses &&
        builds.getAnalysisById(id)?.bookKey?.let { it == book } != false
    suspend fun voice(id: String?): Boolean = id == null ||
        actors.voiceProfile(id)?.let { it.bookKey == book && actor(it.characterId) } != false
    if (format != "ra-proposal-snapshot" || version != 1 || !actor(targetCharacterId) ||
        !actor(peerCharacterId) || !actor(createdCharacterId) || !optionalActor(delegatedMergeSource)) return false
    for (row in characters) if (row.bookKey != book || !actor(row.id) ||
        row.gender !in setOf("男", "女") || row.ageBand !in setOf("幼年", "少年", "青年", "中年", "老年")) return false
    for (row in segments) if (row.bookKey != book || !actor(row.characterId) || !analysis(row.analysisId) ||
        !voice(row.voiceProfileId) || builds.segment(row.id)?.bookKey?.let { it == book } == false ||
        row.localSpeakerId?.let { builds.localSpeaker(it)?.analysisId?.let { aid -> analysis(aid) } } == false) return false
    for (row in attributes) if (row.bookKey != book || !actor(row.characterId) ||
        actors.attribute(row.id)?.bookKey?.let { it == book } == false ||
        row.evidenceId.takeIf { it.isNotBlank() }?.let { builds.evidenceRow(it)?.bookKey?.let { owner -> owner == book } } == false) return false
    for (row in relations) if (row.bookKey != book || !actor(row.characterId) || !actor(row.targetCharacterId) ||
        actors.relation(row.id)?.bookKey?.let { it == book } == false) return false
    for (row in createdVoiceProfiles + delegatedProfiles) if (row.bookKey != book || !actor(row.characterId) ||
        actors.voiceProfile(row.id)?.bookKey?.let { it == book } == false) return false
    for (row in localSpeakers) if (!analysis(row.analysisId) || !actor(row.characterId) ||
        builds.localSpeaker(row.id)?.analysisId?.let { analysis(it) } == false) return false
    for (row in localMentions) if (!analysis(row.analysisId) || !actor(row.characterId) ||
        builds.localMention(row.id)?.analysisId?.let { analysis(it) } == false) return false
    for (row in delegatedAliases) if (row.bookKey != book || !actor(row.characterId)) return false
    for (row in delegatedLinks) if (row.bookKey != book || !actor(row.aCharacterId) || !actor(row.bCharacterId) ||
        actors.link(row.id)?.bookKey?.let { it == book } == false) return false
    for (row in delegatedRedirects) if (!actor(row.fromCharacterId) || !actor(row.toCharacterId) ||
        actors.redirect(row.fromCharacterId)?.let { actor(it.fromCharacterId) && actor(it.toCharacterId) } == false) return false
    for (row in delegatedEvents) if (row.bookKey != book || !optionalActor(row.sourceId) || !optionalActor(row.targetId) ||
        ledger.eventById(row.id)?.bookKey?.let { it == book } == false) return false
    if (delegatedEventIdsAfter.any { ledger.eventById(it)?.bookKey?.let { owner -> owner == book } == false } ||
        delegatedMergeEvent.takeIf { it.isNotBlank() }?.let { ledger.eventById(it)?.bookKey?.let { owner -> owner == book } } == false) return false
    return true
}

class RaArchiveProposalExecutor(
    private val database: AppDatabase,
    private val characters: RaCharacterGateway,
    private val voicePool: ReadAloudVoicePoolRepository,
    private val archives: RaArchiveService,
) {
    private val dao get() = database.raArchiveDao
    private val actors get() = database.raCharacterDao
    private val builds get() = database.raBuildDao
    private val ledger get() = database.raPlanADao

    suspend fun applyProposal(bookKey: String, proposalId: String): Result<String> = runCatching {
        database.withTransaction {
            val p = requireNotNull(dao.proposal(proposalId)) { "提案不存在" }
            require(p.bookKey == bookKey && p.status == "PENDING") { "提案归属或状态已改变" }
            val actor = requireNotNull(actors.character(p.characterId))
            require(actor.bookKey == bookKey && actor.status != "MERGED")
            val splitMerge = if (p.kind == "SPLIT_WRONG_MERGE") ledger.events(bookKey, Int.MAX_VALUE).firstOrNull {
                it.op == "MERGE" && it.revertedBy.isBlank() && it.targetId == actor.id &&
                    (p.peerCharacterId == null || it.sourceId == p.peerCharacterId)
            } else null
            val peer = p.peerCharacterId?.let { id -> requireNotNull(actors.character(id)).also {
                require(it.bookKey == bookKey && it.id != actor.id &&
                    (it.status != "MERGED" || splitMerge?.sourceId == it.id))
            } }
            require(p.kind in ArchiveCorrectionContract.KINDS && p.fromChapter >= 0 &&
                (p.toChapter == -1 || p.toChapter >= p.fromChapter))
            val evidenceIds = ids(p.evidenceIdsJson)
            val live = characters.liveEvidence(bookKey, evidenceIds)
            val scopeActors = setOfNotNull(actor.id, peer?.id)
            val revoked = ledger.overridesOfBook(bookKey).filter { it.deleted && it.subjectKey in scopeActors }
                .mapTo(HashSet()) { it.fieldKey }
            require(evidenceIds.isNotEmpty() && live.map { it.id }.toSet().containsAll(evidenceIds) &&
                live.any { isStrongGrade(it.grade) } && live.none { proof -> proof.semanticOverrideKeys().any(revoked::contains) }) {
                "订正依据已撤销或已失效"
            }
            val now = System.currentTimeMillis()
            val eventId = "proposal_apply_${System.nanoTime()}"
            // 拆回误合并时 source 始终是被误合并的目标档，peer 是恢复对象而非待迁移源。
            val sourceId = if (p.kind == "DISGUISE_MIGRATE") requireNotNull(peer).id else actor.id
            fun inRange(chapter: Int) = chapter >= p.fromChapter && (p.toChapter == -1 || chapter <= p.toChapter)
            val movable = builds.allSegmentsOf(bookKey).filter {
                it.characterId == sourceId && inRange(it.chapterIndex) && !it.source.equals("user", true)
            }
            val attrs = actors.attributesOf(sourceId).filter { inRange(it.fromChapter) && it.source != "user" }
            val rels = actors.relationsOfBook(bookKey).filter {
                inRange(it.fromChapter) && (it.characterId == sourceId || it.targetCharacterId == sourceId)
            }
            val analyses = builds.allAnalysesOf(bookKey).associateBy { it.id }
            val movedLocalIds = movable.mapNotNull { it.localSpeakerId }.toSet()
            // 只动整条本地来源都在迁移集内的外键；用户单句覆盖的本地来源不被带走。
            val allSegments = builds.allSegmentsOf(bookKey)
            val localSpeakers = builds.localSpeakersOfBook(bookKey).filter { local ->
                local.characterId == sourceId && local.id in movedLocalIds &&
                    analyses[local.analysisId]?.chapterIndex?.let(::inRange) == true &&
                    allSegments.filter { it.localSpeakerId == local.id }.all { it.id in movable.map { row -> row.id } }
            }
            val localMentions = builds.localMentionsOfBook(bookKey).filter { local ->
                local.characterId == sourceId && analyses[local.analysisId]?.chapterIndex?.let(::inRange) == true
            }
            var destination = actor.id
            var createdId: String? = null
            var delegatedSource = ""
            var delegatedEvent = ""
            val createdProfiles = ArrayList<RaVoiceProfileEntity>()
            var delegatedBefore: ProposalApplySnapshot? = null
            var delegatedEventIdsAfter = emptyList<String>()
            if (p.kind == "SPLIT_WRONG_MERGE") {
                val merge = splitMerge
                if (merge != null) {
                    val involved = setOf(actor.id, merge.sourceId)
                    // 保存所有可能由历史撤销触及的行；撤销提案不通过“再次 merge”近似还原。
                    delegatedBefore = ProposalApplySnapshot(proposalId = p.id, kind = p.kind, targetCharacterId = actor.id,
                        segments = builds.allSegmentsOf(bookKey).filter { it.characterId in involved },
                        attributes = actors.attributesOfBook(bookKey).filter { it.characterId in involved },
                        relations = actors.relationsOfBook(bookKey).filter { it.characterId in involved || it.targetCharacterId in involved },
                        localSpeakers = builds.localSpeakersOfBook(bookKey).filter { it.characterId in involved },
                        localMentions = builds.localMentionsOfBook(bookKey).filter { it.characterId in involved },
                        characters = involved.mapNotNull { actors.character(it) },
                        delegatedAliases = actors.aliasesOfBook(bookKey).filter { it.characterId in involved },
                        delegatedProfiles = actors.voiceProfilesOfBook(bookKey).filter { it.characterId in involved },
                        delegatedLinks = actors.linksOfBook(bookKey).filter { it.aCharacterId in involved || it.bCharacterId in involved },
                        delegatedRedirects = actors.redirectsOfBook(bookKey).filter { it.fromCharacterId in involved || it.toCharacterId in involved },
                        delegatedEvents = ledger.events(bookKey, Int.MAX_VALUE))
                    require(io.legado.app.data.repository.revertCharacterMerge(database, merge.sourceId, false, merge.id, user = false)) {
                        "原合并记录无法撤销"
                    }
                    delegatedEventIdsAfter = ledger.events(bookKey, Int.MAX_VALUE).map { it.id } - delegatedBefore.delegatedEvents.map { it.id }.toSet()
                    val restored = requireNotNull(characters.character(merge.sourceId))
                    io.legado.app.help.readaloud.analysis.v4.VoiceCastingService(voicePool, characters)
                        .ensureDefaultProfiles(bookKey, listOf(restored), "订正拆分")
                    delegatedSource = merge.sourceId
                    delegatedEvent = merge.id
                    destination = merge.sourceId
                } else {
                    require(movable.isNotEmpty() || attrs.isNotEmpty()) { "没有可拆分的区间记录" }
                    val newActor = actor.copy(id = RaIds.character(), displayName = p.voiceLabel.ifBlank { "${actor.displayName}·独立" },
                        status = "ACTIVE", userEdited = true, identityRevision = 0, createdAt = now, updatedAt = now)
                    actors.upsertCharacter(newActor)
                    destination = newActor.id
                    createdId = newActor.id
                    actors.upsertAliases(listOf(RaCharacterAliasEntity(bookKey, RaNameUtils.normalize(newActor.displayName),
                        newActor.id, newActor.displayName, source = "user")))
                }
            }
            if (p.kind == "DISGUISE_MIGRATE") require(peer != null && (movable.isNotEmpty() || attrs.isNotEmpty())) { "迁移区间无记录" }
            val needsVoice = (p.kind == "SPLIT_WRONG_MERGE" && createdId != null) ||
                (p.kind != "SPLIT_WRONG_MERGE" && p.voiceStrategy != "NONE")
            var voiceId: String? = null
            if (needsVoice) {
                val existing = actors.voiceProfilesOfBook(bookKey)
                val borrowed = if (p.voiceStrategy == "REUSE_PEER_VOICE") peer?.let { other ->
                    existing.firstOrNull { it.characterId == other.id && it.kind == "DEFAULT" && it.voiceTag.isNotBlank() }
                } else null
                val tag = borrowed?.voiceTag ?: BalancedVoicePool(voicePool.loadActiveVoiceGroups(),
                    characters.voiceProfiles(bookKey)).pick(p.targetRoleType.ifBlank { actor.roleType },
                    p.targetGender.ifBlank { actor.gender }, p.targetAgeBand.ifBlank { actor.ageBand })
                val profile = RaVoiceProfileEntity(
                    id = RaIds.voiceProfile(), bookKey = bookKey, characterId = destination,
                    kind = when (p.kind) { "DISGUISE_MIGRATE" -> "DISGUISE"; "LONG_VOICE_SHIFT" -> "AGE_PERIOD"; else -> "DEFAULT" },
                    label = p.voiceLabel.ifBlank { if (p.kind == "DISGUISE_MIGRATE") "伪装：${peer!!.displayName}" else "成长声线" },
                    castingKey = "${p.targetRoleType}|${p.targetGender}|${p.targetAgeBand}", voiceTag = tag,
                    voiceEntryId = borrowed?.voiceEntryId ?: voicePool.loadActivePoolTagEntries()[tag]?.first.orEmpty(),
                    // 复用时复制实际声线版本，不递增音频键；身份修订不影响播音内容键。
                    voiceRevision = borrowed?.voiceRevision ?: 0,
                    rangeJson = if (p.kind == "SPLIT_WRONG_MERGE") "" else RaJsonCodec.encode(
                        VoiceRangeSpec(mode = "chapters", fromChapter = p.fromChapter, toChapter = p.toChapter)),
                    source = "s4b_proposal", stateKey = "S4B|${p.id}", evidenceIdsJson = p.evidenceIdsJson,
                )
                actors.upsertVoiceProfile(profile)
                createdProfiles.add(profile)
                voiceId = profile.id
            }
            val migrate = p.kind == "DISGUISE_MIGRATE" || p.kind == "SPLIT_WRONG_MERGE" && delegatedSource.isBlank()
            val touchedSegments = if (migrate) movable else emptyList()
            val touchedAttrs = if (migrate) attrs else emptyList()
            val touchedRels = if (migrate) rels else emptyList()
            if (migrate) {
                if (touchedSegments.isNotEmpty()) builds.upsertSegments(touchedSegments.map {
                    it.copy(characterId = destination, voiceProfileId = voiceId, updatedAt = now)
                })
                touchedAttrs.forEach { actors.insertAttribute(it.copy(characterId = destination, updatedAt = now)) }
                touchedRels.forEach { row ->
                    val from = if (row.characterId == sourceId) destination else row.characterId
                    val to = if (row.targetCharacterId == sourceId) destination else row.targetCharacterId
                    // 自环原记录保留在快照，执行时单条删除，撤销时恢复。
                    if (from == to) actors.deleteRelationById(row.id)
                    else actors.insertRelation(row.copy(characterId = from, targetCharacterId = to, updatedAt = now))
                }
                if (localSpeakers.isNotEmpty()) builds.upsertLocalSpeakers(localSpeakers.map { it.copy(characterId = destination, updatedAt = now) })
                if (localMentions.isNotEmpty()) builds.upsertLocalMentions(localMentions.map { it.copy(characterId = destination, updatedAt = now) })
            }
            val snapshot = delegatedBefore?.copy(targetCharacterId = destination, peerCharacterId = peer?.id,
                delegatedMergeSource = delegatedSource, delegatedMergeEvent = delegatedEvent,
                delegatedEventIdsAfter = delegatedEventIdsAfter) ?: ProposalApplySnapshot(proposalId = p.id, kind = p.kind, targetCharacterId = destination,
                peerCharacterId = peer?.id, segments = touchedSegments, attributes = touchedAttrs, relations = touchedRels,
                localSpeakers = if (migrate) localSpeakers else emptyList(), localMentions = if (migrate) localMentions else emptyList(),
                characters = listOfNotNull(actor, peer).distinctBy { it.id }, createdVoiceProfiles = createdProfiles,
                createdCharacterId = createdId, delegatedMergeSource = delegatedSource, delegatedMergeEvent = delegatedEvent)
            ledger.upsertEvent(RaIdentityEventEntity(eventId, bookKey, "PROPOSAL_APPLY", sourceId = sourceId,
                targetId = destination, beforeJson = RaJsonCodec.encode(snapshot), evidenceIds = p.evidenceIdsJson,
                source = "USER", reason = p.reason))
            dao.upsertProposal(p.copy(status = "APPLIED", appliedEventId = eventId, updatedAt = now))
            listOfNotNull(destination, peer?.id, actor.id).distinct().forEach { refresh(bookKey, it) }
            eventId
        }
    }

    suspend fun revertProposalEvent(bookKey: String, eventId: String): Boolean = database.withTransaction {
        val event = ledger.event(bookKey, eventId)?.takeIf { it.op == "PROPOSAL_APPLY" && it.revertedBy.isBlank() }
            ?: return@withTransaction false
        val snap = runCatching { RaJsonCodec.decode<ProposalApplySnapshot>(event.beforeJson) }.getOrNull()
            ?: return@withTransaction false
        val proposal = dao.proposal(snap.proposalId)?.takeIf { it.bookKey == bookKey && it.appliedEventId == eventId }
            ?: return@withTransaction false
        if (proposal.status != "APPLIED" || !snap.isOwnedByBook(database, bookKey,
                actors.allCharacters(bookKey).mapTo(HashSet()) { it.id },
                builds.allAnalysesOf(bookKey).mapTo(HashSet()) { it.id })) return@withTransaction false
        val allOwners = (snap.characters.map { it.id } + listOfNotNull(snap.createdCharacterId)).toSet()
        if (snap.delegatedMergeSource.isNotBlank()) {
            allOwners.forEach { id ->
                actors.deleteAliasesOfCharacter(id); actors.deleteVoiceProfilesOfCharacter(id)
                actors.deleteLinksForCharacter(bookKey, id); actors.deleteRedirectsForCharacter(id)
            }
            if (snap.delegatedAliases.isNotEmpty()) actors.upsertAliases(snap.delegatedAliases)
            snap.delegatedProfiles.forEach { actors.upsertVoiceProfile(it) }
            snap.delegatedLinks.forEach { actors.upsertLink(it) }
            snap.delegatedRedirects.forEach { actors.upsertRedirect(it) }
            snap.delegatedEventIdsAfter.forEach { ledger.deleteEvent(bookKey, it) }
            snap.delegatedEvents.forEach { ledger.upsertEvent(it) }
        }
        if (snap.segments.isNotEmpty()) builds.upsertSegments(snap.segments)
        snap.attributes.forEach { actors.insertAttribute(it) }
        snap.relations.forEach { actors.insertRelation(it) }
        if (snap.localSpeakers.isNotEmpty()) builds.upsertLocalSpeakers(snap.localSpeakers)
        if (snap.localMentions.isNotEmpty()) builds.upsertLocalMentions(snap.localMentions)
        snap.createdVoiceProfiles.forEach { original ->
            val current = actors.voiceProfile(original.id)
            if (current != null && !current.locked && current == original) actors.deleteVoiceProfile(original.id)
        }
        snap.createdCharacterId?.let { id ->
            if (builds.segmentsOfCharacter(id).isEmpty() && actors.attributesOf(id).isEmpty()) {
                // 保留无来源的墓碑身份以维护事件的外键可追溯；档案入口不再展示。
                actors.deleteAliasesOfCharacter(id); actors.deleteVoiceProfilesOfCharacter(id)
                actors.updateStatus(id, "MERGED", System.currentTimeMillis())
            }
        }
        snap.characters.forEach { actors.upsertCharacter(it) }
        val revertId = "proposal_revert_${System.nanoTime()}"
        ledger.upsertEvent(event.copy(revertedBy = revertId))
        ledger.upsertEvent(RaIdentityEventEntity(revertId, bookKey, "PROPOSAL_REVERT", sourceId = event.sourceId,
            targetId = event.targetId, dependencyIds = JSONArray().put(eventId).toString(), source = "USER", reason = "撤销跨章订正"))
        dao.upsertProposal(proposal.copy(status = "PENDING", appliedEventId = "", updatedAt = System.currentTimeMillis()))
        snap.characters.forEach { archives.markStaleAndRequeue(bookKey, it.id) }
        true
    }

    suspend fun dismissProposal(bookKey: String, proposalId: String) = database.withTransaction {
        val p = dao.proposal(proposalId)?.takeIf { it.bookKey == bookKey && it.status == "PENDING" } ?: return@withTransaction
        dao.upsertProposal(p.copy(status = "DISMISSED", updatedAt = System.currentTimeMillis()))
    }

    private suspend fun refresh(book: String, id: String) {
        characters.recomputeAppearance(id)
        actors.bumpIdentityRevision(id, System.currentTimeMillis())
        archives.markStaleAndRequeue(book, id)
    }
    private fun ids(json: String): List<String> = runCatching { JSONArray(json).let { a ->
        (0 until a.length()).map { a.getString(it) }
    } }.getOrDefault(emptyList())
}
