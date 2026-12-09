package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.dao.readaloud.RaCharacterDao
import io.legado.app.data.entities.readaloud.RaAttributeObsEntity
import io.legado.app.data.entities.readaloud.RaCharacterAliasEntity
import io.legado.app.data.entities.readaloud.RaCharacterEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.entities.readaloud.RaCharacterRedirectEntity
import io.legado.app.data.entities.readaloud.RaIdentityDecisionEntity
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaIdentityLinkEntity
import io.legado.app.data.entities.readaloud.RaRelationObsEntity
import io.legado.app.data.entities.readaloud.RaVoiceProfileEntity
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaArchiveOverride
import io.legado.app.domain.model.readaloud.v4.RaCharacterRecall
import io.legado.app.domain.model.readaloud.v4.anchorsMetadata
import io.legado.app.domain.model.readaloud.v4.RaPlanKey
import io.legado.app.domain.model.readaloud.v4.overrideKey
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaCharacterStatus
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaIdentityDecision
import io.legado.app.domain.model.readaloud.v4.RaIdentityLink
import io.legado.app.domain.model.readaloud.v4.RaIds
import io.legado.app.domain.model.readaloud.v4.RaLinkKind
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaNameUtils
import io.legado.app.domain.model.readaloud.v4.RaRelationObservation
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaVerdict
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind
import io.legado.app.domain.model.readaloud.v4.RaTextAliasEdge
import io.legado.app.domain.model.readaloud.v4.supportsTextAlias
import io.legado.app.utils.ChapterLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class RaCharacterRepository(
    private val database: AppDatabase,
    private val dao: RaCharacterDao,
    private val buildDao: RaBuildDao,
    private val wordLibrary: WordLibraryRepository,
) : RaCharacterGateway {

    override suspend fun characters(bookKey: String): List<RaCharacterView> = withContext(Dispatchers.IO) {
        val characters = dao.characters(bookKey)
        if (characters.isEmpty()) return@withContext emptyList()
        val aliases = dao.aliasesOfBook(bookKey).groupBy { it.characterId }
        val profiles = dao.voiceProfilesOfBook(bookKey)
            .filter { it.kind == RaVoiceProfileKind.DEFAULT.storageValue }
            .associateBy { it.characterId }
        characters.map { character ->
            val aliasList = aliases[character.id].orEmpty()
                .sortedWith(compareBy({ it.isGeneric }, { it.firstChapter }))
            RaCharacterView(
                id = character.id,
                name = character.displayName,
                aliases = aliasList.joinToString("|") { it.surface },
                roletype = character.roleType,
                gender = character.gender,
                age = character.ageBand,
                voice = profiles[character.id]?.voiceTag.orEmpty(),
                lastAppearanceChapter = character.lastChapter,
                appearanceCount = character.appearanceCount,
                appearanceChapters = listOf(character.firstChapter, character.lastChapter)
                    .distinct()
                    .filter { it >= 0 },
                status = character.status,
            )
        }
    }

    override suspend fun charactersRaw(bookKey: String): List<RaCharacter> = withContext(Dispatchers.IO) {
        dao.characters(bookKey).map(RaCharacterEntity::toDomain)
    }

    override suspend fun provisionalCharacters(bookKey: String): List<RaCharacter> =
        withContext(Dispatchers.IO) {
            dao.provisionalCharacters(bookKey).map(RaCharacterEntity::toDomain)
        }

    override suspend fun attributesOf(characterId: String): List<RaAttributeObservation> =
        withContext(Dispatchers.IO) {
            val actor = dao.character(characterId) ?: return@withContext emptyList()
            val evidence = buildDao.currentEvidenceOfBook(actor.bookKey).map(RaEvidenceEntity::toDomain)
            dao.attributesOf(characterId).map { row ->
                val domain = row.toDomain()
                val first = evidence.firstOrNull { it.id == row.evidenceId }
                val factKey = first?.anchorsMetadata()?.optString("factKey").orEmpty()
                val proofs = if (factKey.isBlank()) listOfNotNull(first) else evidence.filter {
                    it.subjectLocalId == first?.subjectLocalId && it.anchorsMetadata()?.optString("factKey") == factKey
                }
                val grade = listOf("A", "B", "C", "D").firstOrNull { grade -> proofs.any { it.grade == grade } }.orEmpty()
                domain.copy(grade = grade, state = first?.state.orEmpty(), refsJson = first?.refsJson ?: "[]",
                    evidenceIdsJson = org.json.JSONArray(proofs.map { it.id }).toString())
            }
        }

    override suspend fun relationsOf(characterId: String): List<RaRelationObservation> =
        withContext(Dispatchers.IO) {
            dao.relationsOf(characterId).map(RaRelationObsEntity::toDomain)
        }

    override suspend fun archiveOverrides(bookKey: String): List<RaArchiveOverride> = withContext(Dispatchers.IO) {
        database.raPlanADao.overridesOfBook(bookKey).map {
            RaArchiveOverride(it.subjectKey, it.fieldKey, it.value, it.deleted, it.locked)
        }
    }

    override suspend fun recallIndex(bookKey: String): RaCharacterRecall = withContext(Dispatchers.IO) {
        val authority = archiveOverrides(bookKey).filter { it.deleted }.associateBy { it.subjectId to it.key }
        val owners = buildDao.localSpeakersOfBook(bookKey).associate { it.id to it.characterId } +
            buildDao.localMentionsOfBook(bookKey).associate { it.id to it.characterId }
        val evidence = buildDao.currentEvidenceOfBook(bookKey).map(RaEvidenceEntity::toDomain)
        val live = evidence.mapTo(HashSet()) { it.id }
        RaCharacterRecall(
            dao.characters(bookKey).map(RaCharacterEntity::toDomain), aliasesOfBook(bookKey),
            dao.attributesOfBook(bookKey).map(RaAttributeObsEntity::toDomain).filter {
                (it.evidenceId in live || it.source == "user") && (it.characterId to it.overrideKey()) !in authority
            },
            dao.relationsOfBook(bookKey).map(RaRelationObsEntity::toDomain).filter {
                (it.evidenceId.isEmpty() || it.evidenceId in live) && (it.characterId to it.overrideKey()) !in authority
            },
            evidence.mapNotNull { row -> owners[row.subjectLocalId]?.let { it to row } }.groupBy({ it.first }, { it.second }),
        )
    }

    override suspend fun liveEvidence(bookKey: String, ids: Collection<String>): List<RaEvidence> = withContext(Dispatchers.IO) {
        ids.distinct().chunked(500).flatMap { buildDao.liveEvidenceByIds(bookKey, it) }.map(RaEvidenceEntity::toDomain)
    }

    override suspend fun recordAttachment(bookKey: String, localId: String, characterId: String, evidenceIds: List<String>) {
        database.raPlanADao.upsertEvent(RaIdentityEventEntity(
            id = "attach_" + RaPlanARepository.digest("$localId|$characterId").take(32),
            bookKey = bookKey, op = "ATTACH", localId = localId, targetId = characterId,
            evidenceIds = listToJsonArray(evidenceIds), reason = "本章来源挂接到已有档案",
        ))
    }

    override suspend fun promoteNameFromEvidence(bookKey: String, characterId: String, name: String,
        decisionId: String, evidenceIds: List<String>): Boolean = database.withTransaction {
        val character = dao.character(characterId) ?: return@withTransaction false
        if (character.bookKey != bookKey || character.userEdited || character.status != "ACTIVE") return@withTransaction false
        val field = database.raPlanADao.override(bookKey, characterId, "name")
        if (field?.locked == true || field?.deleted == true || character.displayName == name) return@withTransaction false
        if (database.raPlanADao.override(bookKey, characterId, "alias:${RaNameUtils.normalize(name)}")?.deleted == true) {
            return@withTransaction false
        }
        dao.upsertCharacter(character.copy(displayName = name, identityRevision = character.identityRevision + 1,
            updatedAt = System.currentTimeMillis()))
        database.raPlanADao.upsertEvent(RaIdentityEventEntity(
            id = "promote_" + RaPlanARepository.digest("$characterId|$name|${evidenceIds.sorted()}").take(32),
            bookKey = bookKey, op = "FIELD", localId = decisionId, targetId = characterId,
            beforeJson = org.json.JSONObject().put("name", character.displayName).toString(),
            afterJson = org.json.JSONObject().put("name", name).toString(), evidenceIds = listToJsonArray(evidenceIds),
            reason = "有现场强证的主名提案",
        ))
        true
    }

    override suspend fun character(id: String): RaCharacter? = withContext(Dispatchers.IO) {
        dao.character(id)?.toDomain()
    }

    override suspend fun finalCharacterId(id: String): String = withContext(Dispatchers.IO) {
        var current = id
        repeat(8) {
            val redirect = dao.redirect(current) ?: return@withContext current
            current = redirect.toCharacterId
        }
        current
    }

    override suspend fun aliasesOf(characterId: String): List<RaCharacterAlias> =
        withContext(Dispatchers.IO) {
            val book = dao.character(characterId)?.bookKey ?: return@withContext emptyList()
            val deleted = database.raPlanADao.overrides(book, characterId).filter { it.deleted }.mapTo(HashSet()) { it.fieldKey }
            dao.aliasesOf(characterId).filterNot { "alias:${it.normalized}" in deleted }.map(RaCharacterAliasEntity::toDomain)
        }

    override suspend fun aliasesOfBook(bookKey: String): List<RaCharacterAlias> =
        withContext(Dispatchers.IO) {
            visibleAliases(bookKey, dao.aliasesOfBook(bookKey))
        }

    override suspend fun charactersByAliases(
        bookKey: String,
        normalizedNames: Collection<String>,
    ): List<RaCharacterAlias> = withContext(Dispatchers.IO) {
        val names = normalizedNames.filter { it.isNotBlank() }.distinct()
        if (names.isEmpty()) return@withContext emptyList()
        visibleAliases(bookKey, names.chunked(500).flatMap { dao.aliasesByNormalized(bookKey, it) })
    }

    private suspend fun visibleAliases(bookKey: String, rows: List<RaCharacterAliasEntity>): List<RaCharacterAlias> {
        if (rows.isEmpty()) return emptyList()
        val revoked = database.raPlanADao.overridesOfBook(bookKey).filter { it.deleted }
            .mapTo(HashSet()) { it.subjectKey to it.fieldKey }
        return rows.filterNot { (it.characterId to "alias:${it.normalized}") in revoked }.map(RaCharacterAliasEntity::toDomain)
    }

    override suspend fun ensureCharacter(
        bookKey: String,
        displayName: String,
        roleType: String,
        gender: String,
        ageBand: String,
        chapterIndex: Int,
        aliases: List<String>,
        status: String,
        aliasSource: String,
        attributeSource: String,
        chapterLabel: String,
    ): RaCharacter = withContext(Dispatchers.IO) {
        val baseName = displayName.trim()
        val effectiveName = if (roleType == "路人") {
            ChapterLabels.passerbyName(
                baseName,
                chapterLabel.ifBlank { "第${chapterIndex + 1}章" },
            )
        } else {
            baseName
        }
        val now = System.currentTimeMillis()
        val entity = RaCharacterEntity(
            id = RaIds.character(),
            bookKey = bookKey,
            displayName = effectiveName,
            roleType = roleType.ifBlank { "核心" },
            // v1.2 最终写入边界：只允许固定枚举，极端容错只留 D 级默认值。
            gender = gender.trim().takeIf { it in setOf("男", "女") } ?: "男",
            ageBand = ageBand.trim().takeIf { it in setOf("幼年", "少年", "青年", "中年", "老年") } ?: "青年",
            genderState = "推定", genderGrade = "D",
            ageState = "推定", ageGrade = "D",
            status = status,
            firstChapter = chapterIndex,
            lastChapter = chapterIndex,
            appearanceCount = 1,
            createdAt = now,
            updatedAt = now,
        )
        database.withTransaction {
            dao.upsertCharacter(entity)
            val surfaces = LinkedHashSet<String>()
            aliases.map { it.trim() }.filter { it.isNotEmpty() }.forEach(surfaces::add)
            if (baseName.isNotEmpty()) surfaces.add(baseName)
            surfaces.forEach { surface ->
                val normalized = RaNameUtils.normalize(surface)
                if (normalized.isEmpty()) return@forEach
                dao.upsertAliases(
                    listOf(
                        RaCharacterAliasEntity(
                            bookKey = bookKey,
                            normalized = normalized,
                            characterId = entity.id,
                            surface = surface,
                            source = aliasSource,
                            isGeneric = wordLibrary.isBareClassWord(surface) || surface.length <= 1,
                            firstChapter = chapterIndex,
                            createdAt = now,
                            updatedAt = now,
                        ),
                    ),
                )
            }
            if (gender in setOf("男", "女") && attributeSource != "default") {
                dao.insertAttribute(
                    RaAttributeObsEntity(
                        id = "att_${entity.id}_gender_$chapterIndex",
                        bookKey = bookKey,
                        characterId = entity.id,
                        key = "gender",
                        value = gender,
                        fromChapter = chapterIndex,
                        source = attributeSource,
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
            }
            if (ageBand in setOf("幼年", "少年", "青年", "中年", "老年") && attributeSource != "default") {
                dao.insertAttribute(
                    RaAttributeObsEntity(
                        id = "att_${entity.id}_age_$chapterIndex",
                        bookKey = bookKey,
                        characterId = entity.id,
                        key = "ageBand",
                        value = ageBand,
                        fromChapter = chapterIndex,
                        source = attributeSource,
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
            }
        }
        entity.toDomain()
    }

    override suspend fun attachAliasesIfAbsent(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val rows = ArrayList<RaCharacterAliasEntity>()
        names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { surface ->
            val normalized = RaNameUtils.normalize(surface)
            if (normalized.isEmpty()) return@forEach
            rows.add(
                RaCharacterAliasEntity(
                    bookKey = bookKey,
                    normalized = normalized,
                    characterId = characterId,
                    surface = surface,
                    source = source,
                    isGeneric = wordLibrary.isBareClassWord(surface) || surface.length <= 1,
                    firstChapter = chapterIndex,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        if (rows.isNotEmpty()) {
            database.withTransaction {
                val overrides = database.raPlanADao.overrides(bookKey, characterId).associateBy { it.fieldKey }
                val allowed = rows.filterNot { overrides["alias:${it.normalized}"]?.deleted == true }
                dao.insertAliasesIgnore(allowed)
                if (source == RaCharacterAlias.BATCH_PROOF_SOURCE) {
                    dao.confirmBatchAliases(characterId, allowed.filterNot { overrides["alias:${it.normalized}"]?.locked == true }.map { it.normalized }, source, chapterIndex, now)
                }
            }
        }
    }

    override suspend fun attachAliases(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val rows = ArrayList<RaCharacterAliasEntity>()
        names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { surface ->
            val normalized = RaNameUtils.normalize(surface)
            if (normalized.isEmpty()) return@forEach
            rows.add(
                RaCharacterAliasEntity(
                    bookKey = bookKey,
                    normalized = normalized,
                    characterId = characterId,
                    surface = surface,
                    source = source,
                    isGeneric = wordLibrary.isBareClassWord(surface) || surface.length <= 1,
                    firstChapter = chapterIndex,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        if (rows.isNotEmpty()) database.withTransaction {
            val overrides = database.raPlanADao.overrides(bookKey, characterId).associateBy { it.fieldKey }
            dao.upsertAliases(rows.filter { row ->
                source == "user" || overrides["alias:${row.normalized}"]?.let { !it.deleted && !it.locked } != false
            })
        }
    }

    override suspend fun replaceAliases(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    ) = withContext(Dispatchers.IO) {
        val desired = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val desiredNormalized = desired.map(RaNameUtils::normalize).toSet()
        val current = dao.aliasesOf(characterId)
        current.forEach { alias ->
            if (alias.normalized !in desiredNormalized) dao.deleteAlias(characterId, alias.normalized)
        }
        attachAliases(bookKey, characterId, desired, chapterIndex, source)
    }

    override suspend fun setDefaultVoice(
        characterId: String,
        voiceTag: String,
        voiceEntryId: String,
    ) = withContext(Dispatchers.IO) {
        val character = dao.character(characterId) ?: return@withContext
        val now = System.currentTimeMillis()
        val profiles = dao.voiceProfilesOf(characterId)
        val default = profiles.firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT.storageValue }
        if (default != null) {
            dao.updateVoiceProfileVoice(default.id, voiceTag, voiceEntryId, "user", now)
        } else {
            dao.upsertVoiceProfile(
                RaVoiceProfileEntity(
                    id = RaIds.voiceProfile(),
                    bookKey = character.bookKey,
                    characterId = characterId,
                    kind = RaVoiceProfileKind.DEFAULT.storageValue,
                    label = "默认",
                    castingKey = "${character.roleType}|${character.gender}|${character.ageBand}",
                    voiceTag = voiceTag,
                    voiceEntryId = voiceEntryId,
                    source = "user",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
    }

    override suspend fun recomputeAppearance(characterId: String) = withContext(Dispatchers.IO) {
        val character = dao.character(characterId) ?: return@withContext
        val aggregate = buildDao.appearanceOf(characterId)
        dao.refreshAppearance(
            id = characterId,
            firstChapter = aggregate.firstChapter ?: character.firstChapter,
            lastChapter = aggregate.lastChapter ?: character.lastChapter,
            appearanceCount = aggregate.chapterCount,
            updatedAt = System.currentTimeMillis(),
        )
    }

    override suspend fun updateDisplayName(characterId: String, name: String) =
        withContext(Dispatchers.IO) {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return@withContext
            dao.updateDisplayName(characterId, trimmed, System.currentTimeMillis())
        }

    override suspend fun setPortraitPath(characterId: String, path: String) = withContext(Dispatchers.IO) {
        dao.updatePortraitPath(characterId, path, System.currentTimeMillis())
    }

    override suspend fun updateStoryStatus(characterId: String, storyStatus: String) = withContext(Dispatchers.IO) {
        dao.updateStoryStatus(characterId, storyStatus, System.currentTimeMillis())
    }

    override suspend fun updateAttributes(
        characterId: String,
        roleType: String,
        gender: String,
        ageBand: String,
    ) = withContext(Dispatchers.IO) {
        val character = dao.character(characterId) ?: return@withContext
        val now = System.currentTimeMillis()
        if (roleType.isNotBlank() && roleType != character.roleType) {
            dao.updateRoleType(characterId, roleType, now)
        }
        if (gender in setOf("男", "女") && gender != character.gender) {
            dao.updateGender(characterId, gender, now)
            dao.insertAttribute(
                RaAttributeObsEntity(
                    id = "att_${characterId}_gender_${now}",
                    bookKey = character.bookKey,
                    characterId = characterId,
                    key = "gender",
                    value = gender,
                    fromChapter = character.lastChapter,
                    source = "user",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        if (ageBand in setOf("幼年", "少年", "青年", "中年", "老年") && ageBand != character.ageBand) {
            dao.updateAgeBand(characterId, ageBand, now)
            dao.insertAttribute(
                RaAttributeObsEntity(
                    id = "att_${characterId}_age_${now}",
                    bookKey = character.bookKey,
                    characterId = characterId,
                    key = "ageBand",
                    value = ageBand,
                    fromChapter = character.lastChapter,
                    source = "user",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
    }

    override suspend fun deleteCharacters(characterIds: Collection<String>) =
        withContext(Dispatchers.IO) {
            if (characterIds.isEmpty()) return@withContext
            val now = System.currentTimeMillis()
            database.withTransaction {
                characterIds.forEach { id ->
                    val character = dao.character(id)
                    dao.deleteRedirectsForCharacter(id)
                    dao.deleteDecisionsByChosenCharacter(id)
                    character?.let { dao.deleteLinksForCharacter(it.bookKey, id) }
                    dao.voiceProfilesOf(id).forEach { dao.deleteVoiceProfile(it.id) }
                    dao.deleteAttributes(id)
                    dao.deleteRelations(id)
                    dao.deleteAliasesOfCharacter(id)
                    buildDao.clearSegmentCharacter(id, now)
                    dao.deleteCharacter(id)
                }
            }
        }

    override suspend fun mergeCharacters(
        fromCharacterId: String,
        toCharacterId: String,
        reason: String,
    ) = mergeCharactersInternal(fromCharacterId, toCharacterId, reason, "user", emptyList(), "")

    override suspend fun mergeCharactersAsAi(
        fromCharacterId: String,
        toCharacterId: String,
        reason: String,
        evidenceIds: List<String>,
        decisionId: String,
    ) = mergeCharactersInternal(
        fromCharacterId,
        toCharacterId,
        reason,
        "ai",
        evidenceIds,
        decisionId,
    )

    override suspend fun unmergeCharacter(fromCharacterId: String): Boolean =
        unmergeCharacter(fromCharacterId, false, "")

    override suspend fun unmergeCharacter(fromCharacterId: String, confirmDifferent: Boolean, eventId: String): Boolean =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                revertCharacterMerge(database, fromCharacterId, confirmDifferent, eventId, user = true)
            }
        }

    override suspend fun splitAttachment(bookKey: String, eventId: String, confirmDifferent: Boolean): String? =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val ledger = database.raPlanADao
                val event = ledger.event(bookKey, eventId)?.takeIf { it.op == "ATTACH" && it.revertedBy.isBlank() }
                    ?: return@withTransaction null
                val target = dao.character(event.targetId)?.takeIf { it.bookKey == bookKey && it.status != "MERGED" }
                    ?: return@withTransaction null
                val speaker = buildDao.localSpeaker(event.localId)?.takeIf { it.characterId == target.id }
                val mention = buildDao.localMention(event.localId)?.takeIf { it.characterId == target.id }
                val analysis = (speaker?.analysisId ?: mention?.analysisId)?.let { buildDao.getAnalysisById(it) }
                    ?.takeIf { it.bookKey == bookKey } ?: return@withTransaction null
                val build = buildDao.getBuild(bookKey, analysis.sourceKey, analysis.chapterIndex)
                if (build?.analysisId != analysis.id || build.state != "IDENTITY_READY") return@withTransaction null
                val name = (speaker?.primaryName ?: mention?.primaryName).orEmpty().trim()
                if (name.isBlank()) return@withTransaction null
                val now = System.currentTimeMillis()
                val created = ensureCharacter(bookKey, name, speaker?.roleType ?: mention?.roleType.orEmpty(),
                    speaker?.gender ?: mention?.gender.orEmpty(), speaker?.ageBand ?: mention?.ageBand.orEmpty(),
                    analysis.chapterIndex, listOf(name), "ACTIVE", "user", "default")
                if (speaker != null) buildDao.updateLocalSpeaker(speaker.id, created.id, "RESOLVED", now)
                if (mention != null) buildDao.upsertLocalMentions(listOf(mention.copy(characterId = created.id,
                    resolution = "RESOLVED", updatedAt = now)))
                val lines = buildDao.segments(analysis.id).filter {
                    it.localSpeakerId == speaker?.id && speaker != null && it.characterId == target.id && it.source != "user"
                }
                if (lines.isNotEmpty()) {
                    buildDao.upsertSegments(lines.map { it.copy(characterId = created.id, source = "user", updatedAt = now) })
                    lines.forEach { line -> buildDao.upsertOverride(io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity(
                        bookKey, analysis.chapterIndex, line.paragraphIndex, line.spanOverrideKey(), created.id, updatedAt = now,
                    )) }
                }
                val proofs = buildDao.evidence(analysis.id)
                val outbound = proofs.filter { it.subjectLocalId == event.localId }.mapTo(HashSet()) { it.id }
                val inbound = proofs.filter { it.objectLocalId == event.localId }.mapTo(HashSet()) { it.id }
                dao.attributesOf(target.id).filter { it.evidenceId in outbound }.forEach {
                    dao.updateAttributeCharacter(it.id, created.id, now)
                }
                dao.relationsOfBook(bookKey).filter { it.evidenceId in outbound || it.evidenceId in inbound }.forEach {
                    dao.insertRelation(it.copy(
                        characterId = if (it.evidenceId in outbound && it.characterId == target.id) created.id else it.characterId,
                        targetCharacterId = if (it.evidenceId in inbound && it.targetCharacterId == target.id) created.id else it.targetCharacterId,
                        updatedAt = now,
                    ))
                }
                if (confirmDifferent) saveCannotLink(bookKey, created.id, target.id, "user")
                for (proof in proofs.filter { it.id in outbound }) {
                    saveRetraction(database, bookKey, target.id, proof.toDomain(), now)
                }
                val split = event.copy(id = "split_${event.id}", op = "SPLIT", sourceId = target.id,
                    targetId = created.id, source = "USER", dependencyIds = listToJsonArray(listOf(event.id)),
                    beforeJson = listToJsonArray(lines.map { it.id }),
                    afterJson = org.json.JSONObject().put("characterId", created.id).toString(),
                    reason = if (confirmDifferent) "拆开挂错来源并确认不同人" else "拆开挂错来源", createdAt = now)
                ledger.upsertEvent(split)
                ledger.upsertEvent(event.copy(revertedBy = split.id))
                recomputeAppearance(created.id)
                recomputeAppearance(target.id)
                created.id
            }
        }

    private suspend fun mergeCharactersInternal(
        fromCharacterId: String,
        toCharacterId: String,
        reason: String,
        source: String,
        evidenceIds: List<String>,
        decisionId: String,
    ) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val from = finalCharacterId(fromCharacterId)
            val to = finalCharacterId(toCharacterId)
            if (from == to) return@withTransaction
            val fromCharacter = dao.character(from) ?: return@withTransaction
            val toCharacter = dao.character(to) ?: return@withTransaction
            require(fromCharacter.bookKey == toCharacter.bookKey) { "不能合并不同书籍的人物" }
            val book = toCharacter.bookKey
            val links = dao.linksOfBook(book)
            val incompatible = links.any { edge ->
                if (edge.kind != "CANNOT") false else setOf(finalCharacterId(edge.aCharacterId), finalCharacterId(edge.bCharacterId)) == setOf(from, to)
            }
            if (incompatible) {
                if (source == "user") error("两份档案有不同人约束，不能合并")
                return@withTransaction
            }
            val authority = database.raPlanADao.overridesOfBook(book).groupBy { it.subjectKey }
            val fromLocks = authority[from].orEmpty().filter { it.locked || it.deleted }
            val toLocks = authority[to].orEmpty().filter { it.locked || it.deleted }.associateBy { it.fieldKey }
            if (fromLocks.any { lock -> toLocks[lock.fieldKey]?.let { it.value != lock.value || it.deleted != lock.deleted } == true }) {
                if (source == "user") error("双方同一字段的手动锁冲突，不能合并")
                return@withTransaction
            }
            val proofs = if (evidenceIds.isEmpty()) emptyList() else buildDao.evidenceByIds(evidenceIds)
            if (source == "ai" && proofs.any { proof ->
                    toLocks["retract:${RaPlanKey.of(proof.toDomain())}"]?.deleted == true ||
                        authority[from].orEmpty().any { it.deleted && it.fieldKey == "retract:${RaPlanKey.of(proof.toDomain())}" }
                }) return@withTransaction
            val now = System.currentTimeMillis()
            val ledger = database.raPlanADao
            val dependencies = ledger.events(book, Int.MAX_VALUE).filter {
                it.op == "MERGE" && it.revertedBy.isBlank() && it.targetId in setOf(from, to)
            }.map { it.id }
            val snapshot = MergeSnapshot(
                localSpeakers = buildDao.localSpeakersOfCharacter(from),
                localMentions = buildDao.localMentionsOfCharacter(from),
                segments = buildDao.segmentsOfCharacter(from).map { SegmentOwnership(it.id, it.source) },
                aliases = dao.aliasesOf(from),
                attributes = dao.attributesOf(from),
                relations = dao.relationsOfBook(book).filter { it.characterId == from || it.targetCharacterId == from },
                voiceProfiles = dao.voiceProfilesOf(from),
                toAliases = dao.aliasesOf(to),
                toVoiceProfiles = dao.voiceProfilesOf(to),
                overrides = buildDao.overridesOfBook(book).filter { it.characterId == from },
                fromStatus = fromCharacter.status,
            )
            val redirectReason = (if (source == "ai") "ai_merge|" else "user_merge|") + RaJsonCodec.encode(snapshot)
            // 1. 台词与章内说话人外键
            buildDao.reassignSegmentCharacter(from, to, now)
            buildDao.reassignLocalSpeakerCharacter(from, to, now, confirmBatchLink = source == "user")
            buildDao.reassignMentions(from, to, now)
            buildDao.reassignSegmentOverrides(from, to)
            // 2. 别名迁移（同 normalized 已存在时删除来源行）
            val targetNormalized = dao.aliasesOf(to).map { it.normalized }.toSet()
            dao.aliasesOf(from).forEach { alias ->
                if (alias.normalized in targetNormalized) {
                    dao.deleteAlias(from, alias.normalized)
                } else {
                    dao.moveAlias(fromCharacter.bookKey, alias.normalized, from, to, now)
                }
            }
            // 3. 观察迁移
            dao.reassignAttributes(from, to, now)
            dao.reassignRelations(from, to, now)
            dao.reassignRelationTargets(from, to, now)
            // 4. 发声方案冲突（01 §6.4）
            mergeVoiceProfiles(from, to, fromCharacter.displayName, now)
            // 5. 重定向与状态
            dao.upsertRedirect(
                RaCharacterRedirectEntity(
                    fromCharacterId = from,
                    toCharacterId = to,
                    reason = redirectReason,
                    createdAt = now,
                ),
            )
            dao.updateStatus(from, RaCharacterStatus.MERGED.storageValue, now)
            dao.upsertCharacter(
                toCharacter.copy(
                    firstChapter = minOf(fromCharacter.firstChapter, toCharacter.firstChapter),
                    lastChapter = maxOf(fromCharacter.lastChapter, toCharacter.lastChapter),
                    updatedAt = now,
                ),
            )
            dao.bumpIdentityRevision(to, now)
            // Keep existing edges on their original endpoints. Resolver follows redirects;
            // undo doesn't have to reconstruct edges that another decision may still need.
            val a = minOf(from, to)
            val b = maxOf(from, to)
            dao.upsertLink(
                RaIdentityLinkEntity(
                    id = "link_${a}_${b}_SAME",
                    bookKey = toCharacter.bookKey,
                    aCharacterId = a,
                    bCharacterId = b,
                    kind = RaLinkKind.SAME.storageValue,
                    source = source,
                    evidenceIds = listToJsonArray(evidenceIds),
                    decisionId = decisionId,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            database.raPlanADao.upsertEvent(
                RaIdentityEventEntity(
                    id = "ev_merge_${java.util.UUID.randomUUID()}",
                    bookKey = toCharacter.bookKey,
                    op = "MERGE",
                    localId = decisionId,
                    sourceId = from,
                    targetId = to,
                    evidenceIds = listToJsonArray(evidenceIds),
                    dependencyIds = listToJsonArray(dependencies),
                    beforeJson = RaJsonCodec.encode(snapshot),
                    afterJson = org.json.JSONObject().put("from", from).put("to", to).toString(),
                    source = source.uppercase(),
                    reason = reason,
                    createdAt = now,
                ),
            )
            recomputeAppearance(to)
        }
    }

    override suspend fun updateStatus(characterId: String, status: String) =
        withContext(Dispatchers.IO) {
            dao.updateStatus(characterId, status, System.currentTimeMillis())
        }

    private suspend fun mergeVoiceProfiles(
        fromCharacterId: String,
        toCharacterId: String,
        fromDisplayName: String,
        now: Long,
    ) {
        val fromProfiles = dao.voiceProfilesOf(fromCharacterId)
        val toProfiles = dao.voiceProfilesOf(toCharacterId)
        val fromDefault = fromProfiles.firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT.storageValue }
        val toDefault = toProfiles.firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT.storageValue }
        fromProfiles.filter { it.kind != RaVoiceProfileKind.DEFAULT.storageValue }.forEach {
            dao.upsertVoiceProfile(it.copy(characterId = toCharacterId, updatedAt = now))
        }
        when {
            fromDefault == null -> Unit
            toDefault == null -> dao.upsertVoiceProfile(
                fromDefault.copy(characterId = toCharacterId, updatedAt = now),
            )
            fromDefault.locked && !toDefault.locked -> {
                dao.deleteVoiceProfile(toDefault.id)
                dao.upsertVoiceProfile(fromDefault.copy(characterId = toCharacterId, updatedAt = now))
            }
            fromDefault.locked && toDefault.locked -> {
                dao.upsertVoiceProfile(
                    fromDefault.copy(
                        characterId = toCharacterId,
                        kind = RaVoiceProfileKind.CUSTOM.storageValue,
                        label = "合并前·$fromDisplayName",
                        updatedAt = now,
                    ),
                )
            }
            toDefault.locked -> dao.deleteVoiceProfile(fromDefault.id)
            else -> {
                // 都未锁：保留最早创建的（先被听到的声音）
                if (fromDefault.createdAt < toDefault.createdAt) {
                    dao.deleteVoiceProfile(toDefault.id)
                    dao.upsertVoiceProfile(fromDefault.copy(characterId = toCharacterId, updatedAt = now))
                } else {
                    dao.deleteVoiceProfile(fromDefault.id)
                }
            }
        }
    }

    override suspend fun linksOfBook(bookKey: String): List<RaIdentityLink> =
        withContext(Dispatchers.IO) {
            dao.linksOfBook(bookKey).map(RaIdentityLinkEntity::toDomain)
        }

    override suspend fun saveLink(link: RaIdentityLink) = withContext(Dispatchers.IO) {
        val a = minOf(link.aCharacterId, link.bCharacterId)
        val b = maxOf(link.aCharacterId, link.bCharacterId)
        if (a == b) return@withContext
        dao.upsertLink(
            RaIdentityLinkEntity(
                id = link.id.ifBlank { "link_${a}_${b}_${link.kind.storageValue}" },
                bookKey = link.bookKey,
                aCharacterId = a,
                bCharacterId = b,
                kind = link.kind.storageValue,
                source = link.source,
                evidenceIds = listToJsonArray(link.evidenceIds),
                decisionId = link.decisionId,
                createdAt = link.createdAt,
                updatedAt = link.updatedAt,
            ),
        )
    }

    override suspend fun saveCannotLink(
        bookKey: String,
        aCharacterId: String,
        bCharacterId: String,
        source: String,
        evidenceIds: List<String>,
    ) = withContext(Dispatchers.IO) {
        val a = minOf(aCharacterId, bCharacterId)
        val b = maxOf(aCharacterId, bCharacterId)
        if (a == b) return@withContext
        val now = System.currentTimeMillis()
        val prior = dao.linksOf(bookKey, a).firstOrNull { it.kind == "CANNOT" && it.bCharacterId == b && it.aCharacterId == a }
        if (prior?.source == "user" && source != "user") return@withContext
        dao.upsertLink(
            RaIdentityLinkEntity(
                id = "link_${a}_${b}_CANNOT",
                bookKey = bookKey,
                aCharacterId = a,
                bCharacterId = b,
                kind = RaLinkKind.CANNOT.storageValue,
                source = source,
                evidenceIds = listToJsonArray((evidenceIds + jsonArrayToList(prior?.evidenceIds.orEmpty())).distinct()),
                createdAt = prior?.createdAt ?: now,
                updatedAt = now,
            ),
        )
    }

    override suspend fun decisionsForCharacter(characterId: String): List<RaIdentityDecision> =
        withContext(Dispatchers.IO) {
            dao.decisionsForCharacter(characterId).map(RaIdentityDecisionEntity::toDomain)
        }

    override suspend fun retainedTextAliasProofs(characterId: String): Map<RaIdentityDecision, RaEvidence> =
        withContext(Dispatchers.IO) {
            val proofs = dao.decisionsForCharacter(characterId).mapNotNull { row ->
                val edge = RaTextAliasEdge.fromReason(row.reason) ?: return@mapNotNull null
                val decision = row.toDomain()
                if (decision.evidenceIds.size == 1) decision to edge else null
            }
            val evidence = proofs.map { it.first.evidenceIds.single() }.distinct().chunked(500)
                .flatMap { buildDao.evidenceByIds(it) }.associateBy { it.id }
            val owners = HashMap<String, String?>()
            buildMap {
                for ((decision, edge) in proofs) {
                    val excerpt = evidence[decision.evidenceIds.single()]?.toDomain() ?: continue
                    if (!excerpt.supportsTextAlias(edge, decision.localSpeakerId)) continue
                    val owner = owners.getOrPut(decision.localSpeakerId) {
                        buildDao.localSpeaker(decision.localSpeakerId)?.characterId
                            ?: buildDao.localMention(decision.localSpeakerId)?.characterId
                    }
                    if (owner == characterId) put(decision, excerpt)
                }
            }
        }

    override suspend fun saveAttribute(observation: RaAttributeObservation) =
        withContext(Dispatchers.IO) {
            dao.insertAttribute(observation.toEntity())
        }

    override suspend fun saveRelation(observation: RaRelationObservation) =
        withContext(Dispatchers.IO) {
            dao.insertRelation(observation.toEntity())
        }

    override suspend fun saveDecision(
        bookKey: String,
        localSpeaker: RaLocalSpeaker,
        candidateIds: List<String>,
        verdict: String,
        chosenCharacterId: String?,
        confidence: Float,
        reason: String,
        modelId: String,
        evidenceIds: List<String>,
    ): String = withContext(Dispatchers.IO) {
        val id = RaIds.decision()
        dao.insertDecision(
            RaIdentityDecisionEntity(
                id = id,
                bookKey = bookKey,
                localSpeakerId = localSpeaker.id,
                candidateIds = listToJsonArray(candidateIds),
                verdict = verdict,
                chosenCharacterId = chosenCharacterId,
                confidence = confidence,
                reason = reason.take(200),
                evidenceIds = listToJsonArray(evidenceIds),
                modelId = modelId,
            ),
        )
        id
    }

    override suspend fun archiveEntries(
        bookKey: String,
        characterId: String,
    ): List<io.legado.app.domain.model.readaloud.v4.RaArchiveEntry> = withContext(Dispatchers.IO) {
        database.raArchiveDao.entriesOfCharacter(bookKey, characterId).map { row ->
            io.legado.app.domain.model.readaloud.v4.RaArchiveEntry(
                id = row.id,
                groupKey = row.groupKey,
                title = row.title,
                operation = row.operation,
                summary = row.summary,
                sentencesJson = row.sentencesJson,
                periodsJson = row.periodsJson,
                grade = row.grade,
                state = row.state,
                locked = row.locked,
                stale = row.stale,
                watermarkChapter = row.watermarkChapter,
                updatedBy = row.updatedBy,
                updatedAt = row.updatedAt,
            )
        }
    }

    override suspend fun saveArchiveEntry(
        bookKey: String,
        characterId: String,
        entry: io.legado.app.domain.model.readaloud.v4.RaArchiveEntry,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val existing = database.raArchiveDao.entry(entry.id)
        database.raArchiveDao.upsertEntry(
            io.legado.app.data.entities.readaloud.RaArchiveEntryEntity(
                id = entry.id,
                bookKey = bookKey,
                characterId = characterId,
                groupKey = entry.groupKey,
                title = entry.title,
                operation = entry.operation,
                summary = entry.summary,
                sentencesJson = entry.sentencesJson,
                periodsJson = entry.periodsJson,
                grade = entry.grade,
                state = entry.state,
                locked = entry.locked,
                stale = entry.stale,
                watermarkChapter = entry.watermarkChapter,
                baseRevision = (existing?.baseRevision ?: 0L) + 1L,
                updatedBy = entry.updatedBy,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            ),
        )
    }

    override suspend fun markArchiveEntriesStale(bookKey: String, characterId: String) =
        withContext(Dispatchers.IO) {
            database.raArchiveDao.markCharacterStale(bookKey, characterId, true, System.currentTimeMillis())
        }

    override suspend fun saveSplitRisk(
        bookKey: String,
        characterId: String,
        candidateCharacterId: String?,
        surface: String,
        reason: String,
        evidenceIds: List<String>,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val id = "risk_" + RaPlanARepository.digest(
            "$bookKey|$characterId|${candidateCharacterId.orEmpty()}|${surface.trim()}",
        ).take(28)
        database.raArchiveDao.upsertRisk(
            io.legado.app.data.entities.readaloud.RaSplitRiskEntity(
                id = id,
                bookKey = bookKey,
                characterId = characterId,
                candidateCharacterId = candidateCharacterId,
                surface = surface.trim(),
                reason = reason.trim(),
                evidenceIdsJson = listToJsonArray(evidenceIds),
                status = "OPEN",
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    override suspend fun splitRisksOf(
        bookKey: String,
        characterId: String,
    ): List<io.legado.app.data.entities.readaloud.RaSplitRiskEntity> = withContext(Dispatchers.IO) {
        database.raArchiveDao.risksOfBook(bookKey).filter {
            it.characterId == characterId || it.candidateCharacterId == characterId
        }
    }

    override suspend fun voiceProfiles(bookKey: String): List<RaVoiceProfile> =
        withContext(Dispatchers.IO) {
            dao.voiceProfilesOfBook(bookKey).map(RaVoiceProfileEntity::toDomain)
        }

    override suspend fun voiceProfilesOf(characterId: String): List<RaVoiceProfile> =
        withContext(Dispatchers.IO) {
            dao.voiceProfilesOf(characterId).map(RaVoiceProfileEntity::toDomain)
        }

    override suspend fun saveVoiceProfile(profile: RaVoiceProfile) = withContext(Dispatchers.IO) {
        dao.upsertVoiceProfile(profile.toEntity())
    }

    override suspend fun updateVoiceProfileVoice(
        profileId: String,
        voiceTag: String,
        voiceEntryId: String,
        source: String,
    ) = withContext(Dispatchers.IO) {
        dao.updateVoiceProfileVoice(
            profileId,
            voiceTag,
            voiceEntryId,
            source,
            System.currentTimeMillis(),
        )
    }

    override suspend fun setVoiceProfileLocked(profileId: String, locked: Boolean) =
        withContext(Dispatchers.IO) {
            dao.updateVoiceProfileLocked(profileId, locked, System.currentTimeMillis())
        }

    override suspend fun updateVoiceProfileRange(profileId: String, rangeJson: String) =
        withContext(Dispatchers.IO) {
            dao.updateVoiceProfileRange(profileId, rangeJson, System.currentTimeMillis())
        }

    override suspend fun deleteVoiceProfile(profileId: String) = withContext(Dispatchers.IO) {
        dao.deleteVoiceProfile(profileId)
    }

    override suspend fun deleteArchiveEntry(entryId: String) = withContext(Dispatchers.IO) {
        database.raArchiveDao.deleteEntry(entryId)
    }

    /** 主名/别名「入词库」：写入词库，随后移除该别名或转路人/特殊并补真实首出章后缀。 */
    override suspend fun joinWordLibrary(
        bookKey: String,
        characterId: String,
        word: String,
        kind: String,
        removeAlias: Boolean,
        chapterLabels: Map<Int, String>,
        firstChapterHint: Int,
    ): Int = withContext(Dispatchers.IO) {
        val actor = dao.character(characterId) ?: return@withContext 0
        val file = if (kind == "特殊") WordLibraryRepository.SPECIAL_WORDS_FILE
        else WordLibraryRepository.BARE_WORDS_FILE
        val added = wordLibrary.append(file, listOf(word))
        if (removeAlias) {
            val left = dao.aliasesOf(characterId).map { it.surface }.filterNot { it == word }
            replaceAliases(bookKey, characterId, left, actor.lastChapter.coerceAtLeast(0), "user")
        } else {
            applyRoleChange(
                characterId,
                if (kind == "特殊") "特殊" else "路人",
                firstChapterHint,
                chapterLabels,
            )
        }
        added
    }

    /** 配音分类变更：路人自动补/去真实首出章后缀，并同步角色类型。 */
    override suspend fun applyRoleChange(
        characterId: String,
        roleType: String,
        firstChapterHint: Int,
        chapterLabels: Map<Int, String>,
    ) = withContext(Dispatchers.IO) {
        val actor = dao.character(characterId) ?: return@withContext
        val name = actor.displayName
        val adjusted = when {
            actor.roleType != "路人" && roleType == "路人" && !PASSERBY_SUFFIX.containsMatchIn(name) -> {
                val chapter = firstChapterHint.coerceAtLeast(0)
                "$name【${chapterLabels[chapter] ?: "第${chapter + 1}章"}】"
            }
            actor.roleType == "路人" && roleType != "路人" -> name.replace(PASSERBY_SUFFIX, "").trim()
            else -> name
        }
        if (adjusted.isNotEmpty() && adjusted != name) updateDisplayName(characterId, adjusted)
        updateAttributes(characterId, roleType, "", "")
    }

    private companion object {
        val PASSERBY_SUFFIX = Regex("【[^】]+】$")
    }
}

internal fun RaCharacterEntity.toDomain() = RaCharacter(
    id = id,
    bookKey = bookKey,
    displayName = displayName,
    roleType = roleType,
    gender = gender,
    ageBand = ageBand,
    status = RaCharacterStatus.fromStorage(status),
    firstChapter = firstChapter,
    lastChapter = lastChapter,
    appearanceCount = appearanceCount,
    userEdited = userEdited,
    identityRevision = identityRevision,
    storyStatus = storyStatus,
    pinyin = pinyin,
    portraitPath = portraitPath,
    genderState = genderState,
    genderGrade = genderGrade,
    ageState = ageState,
    ageGrade = ageGrade,
    entityConfidence = entityConfidence,
    archiveWatermarkChapter = archiveWatermarkChapter,
    archiveUpdatedAt = archiveUpdatedAt,
    archiveUpdatedBy = archiveUpdatedBy,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaCharacterAliasEntity.toDomain() = RaCharacterAlias(
    bookKey = bookKey,
    normalized = normalized,
    characterId = characterId,
    surface = surface,
    source = source,
    isGeneric = isGeneric,
    firstChapter = firstChapter,
    aliasType = aliasType,
    status = status,
    grade = grade,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaVoiceProfileEntity.toDomain() = RaVoiceProfile(
    id = id,
    bookKey = bookKey,
    characterId = characterId,
    kind = RaVoiceProfileKind.fromStorage(kind),
    label = label,
    castingKey = castingKey,
    voiceTag = voiceTag,
    voiceEntryId = voiceEntryId,
    rangeJson = rangeJson,
    locked = locked,
    source = source,
    voiceRevision = voiceRevision,
    stateKey = stateKey,
    evidenceIdsJson = evidenceIdsJson,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaVoiceProfile.toEntity() = RaVoiceProfileEntity(
    id = id,
    bookKey = bookKey,
    characterId = characterId,
    kind = kind.storageValue,
    label = label,
    castingKey = castingKey,
    voiceTag = voiceTag,
    voiceEntryId = voiceEntryId,
    rangeJson = rangeJson,
    locked = locked,
    source = source,
    voiceRevision = voiceRevision,
    stateKey = stateKey,
    evidenceIdsJson = evidenceIdsJson,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaIdentityLinkEntity.toDomain() = RaIdentityLink(
    id = id,
    bookKey = bookKey,
    aCharacterId = aCharacterId,
    bCharacterId = bCharacterId,
    kind = RaLinkKind.fromStorage(kind),
    source = source,
    evidenceIds = jsonArrayToList(evidenceIds),
    decisionId = decisionId,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaIdentityDecisionEntity.toDomain() = RaIdentityDecision(
    id = id,
    bookKey = bookKey,
    localSpeakerId = localSpeakerId,
    candidateIds = jsonArrayToList(candidateIds),
    verdict = RaVerdict.fromStorage(verdict),
    chosenCharacterId = chosenCharacterId,
    confidence = confidence,
    reason = reason,
    evidenceIds = jsonArrayToList(evidenceIds),
    modelId = modelId,
    createdAt = createdAt,
)

internal fun RaAttributeObsEntity.toDomain() = RaAttributeObservation(
    id = id,
    bookKey = bookKey,
    characterId = characterId,
    key = key,
    value = value,
    fromChapter = fromChapter,
    evidenceId = evidenceId,
    source = source,
    confidence = confidence,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaAttributeObservation.toEntity() = RaAttributeObsEntity(
    id = id,
    bookKey = bookKey,
    characterId = characterId,
    key = key,
    value = value,
    fromChapter = fromChapter,
    evidenceId = evidenceId,
    source = source,
    confidence = confidence,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaRelationObsEntity.toDomain() = RaRelationObservation(
    id = id,
    bookKey = bookKey,
    characterId = characterId,
    relation = relation,
    targetCharacterId = targetCharacterId,
    targetText = targetText,
    fromChapter = fromChapter,
    evidenceId = evidenceId,
    direction = direction,
    strength = strength,
    toChapter = toChapter,
    grade = grade,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun RaRelationObservation.toEntity() = RaRelationObsEntity(
    id = id,
    bookKey = bookKey,
    characterId = characterId,
    relation = relation,
    targetCharacterId = targetCharacterId,
    targetText = targetText,
    fromChapter = fromChapter,
    evidenceId = evidenceId,
    direction = direction,
    strength = strength,
    toChapter = toChapter,
    grade = grade,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
