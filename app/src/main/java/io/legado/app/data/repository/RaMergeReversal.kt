package io.legado.app.data.repository

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaPlanKey

@Serializable
internal data class SegmentOwnership(
    @SerialName("id") val id: String,
    @SerialName("source") val source: String,
)

/** Ownership before one merge, not a snapshot of the whole book. */
@Serializable
internal data class MergeSnapshot(
    @SerialName("format") val format: String = "ra-merge-snapshot",
    @SerialName("version") val version: Int = 1,
    @SerialName("localSpeakers") val localSpeakers: List<RaLocalSpeakerEntity>,
    @SerialName("localMentions") val localMentions: List<RaLocalMentionEntity>,
    @SerialName("segments") val segments: List<SegmentOwnership>,
    @SerialName("aliases") val aliases: List<RaCharacterAliasEntity>,
    @SerialName("attributes") val attributes: List<RaAttributeObsEntity>,
    @SerialName("relations") val relations: List<RaRelationObsEntity>,
    @SerialName("voiceProfiles") val voiceProfiles: List<RaVoiceProfileEntity>,
    @SerialName("toAliases") val toAliases: List<RaCharacterAliasEntity>,
    @SerialName("toVoiceProfiles") val toVoiceProfiles: List<RaVoiceProfileEntity>,
    @SerialName("overrides") val overrides: List<RaSegmentOverrideEntity>,
    @SerialName("fromStatus") val fromStatus: String,
)

/** Caller owns the Room transaction, including all dependency reversals and the compensation event. */
internal suspend fun revertCharacterMerge(
    db: AppDatabase,
    from: String,
    confirmDifferent: Boolean,
    eventId: String,
    user: Boolean,
): Boolean {
    val builds = db.raBuildDao
    val people = db.raCharacterDao
    val ledger = db.raPlanADao
    val actor = people.character(from) ?: return false
    val book = actor.bookKey
    val redirect = people.redirect(from) ?: return false
    if (!redirect.reason.startsWith("ai_merge|") && !redirect.reason.startsWith("user_merge|")) return false
    val event = ledger.events(book, Int.MAX_VALUE).firstOrNull {
        it.op == "MERGE" && it.sourceId == from && it.revertedBy.isBlank() && (eventId.isBlank() || eventId == it.id)
    } ?: return false
    val to = redirect.toCharacterId
    val snapshot = RaJsonCodec.decode<MergeSnapshot>(event.beforeJson)
    // Undo later merges that consumed the chosen edge, newest first. No unrelated merges are touched.
    val dependents = ledger.events(book, Int.MAX_VALUE).filter {
        it.op == "MERGE" && it.revertedBy.isBlank() && event.id in jsonArrayToList(it.dependencyIds)
    }
    for (dependent in dependents) {
        if (people.redirect(dependent.sourceId) != null) {
            check(revertCharacterMerge(db, dependent.sourceId, false, dependent.id, user))
        }
    }
    val now = System.currentTimeMillis()
    val movedAt = event.createdAt
    val currentSegments = builds.segmentsOfCharacter(to).associateBy { it.id }
    val ownedSegments = snapshot.segments.mapNotNull { original ->
        currentSegments[original.id]?.takeUnless { it.source == "user" && it.updatedAt > movedAt }
            ?.copy(characterId = from, updatedAt = now)
    }
    if (ownedSegments.isNotEmpty()) builds.upsertSegments(ownedSegments)
    val ownedSpeakers = snapshot.localSpeakers.mapNotNull { original ->
        builds.localSpeaker(original.id)?.takeIf { it.characterId == to }
            ?.copy(characterId = from, resolution = original.resolution, updatedAt = now)
    }
    if (ownedSpeakers.isNotEmpty()) builds.upsertLocalSpeakers(ownedSpeakers)
    val ownedMentions = snapshot.localMentions.mapNotNull { original ->
        builds.localMention(original.id)?.takeIf { it.characterId == to }
            ?.copy(characterId = from, resolution = original.resolution, updatedAt = now)
    }
    if (ownedMentions.isNotEmpty()) builds.upsertLocalMentions(ownedMentions)
    snapshot.overrides.forEach { original ->
        val current = builds.override(book, original.chapterIndex, original.paragraphIndex, original.textHash)
        if (current?.characterId == to && current.updatedAt == original.updatedAt) builds.upsertOverride(original)
    }
    val oldAliases = snapshot.toAliases.mapTo(HashSet()) { it.normalized }
    val fromAliases = people.aliasesOf(from).associateBy { it.normalized }
    for (alias in snapshot.aliases) {
        val key = "alias:${alias.normalized}"
        val current = people.aliasesOf(to).firstOrNull { it.normalized == alias.normalized }
        if (alias.normalized !in oldAliases && current?.updatedAt == movedAt && ledger.override(book, to, key) == null) {
            people.deleteAlias(to, alias.normalized)
        }
        if (fromAliases[alias.normalized] == null && ledger.override(book, from, key)?.deleted != true) {
            people.insertAliasesIgnore(listOf(alias))
        }
    }
    val existingAttrs = people.attributesOf(to).mapTo(HashSet()) { it.id }
    snapshot.attributes.filter { it.id in existingAttrs }.forEach { people.updateAttributeCharacter(it.id, from, now) }
    val currentRelations = people.relationsOfBook(book).associateBy { it.id }
    for (relation in snapshot.relations) {
        val row = currentRelations[relation.id] ?: continue
        people.insertRelation(row.copy(
            characterId = if (relation.characterId == from && row.characterId == to) from else row.characterId,
            targetCharacterId = if (relation.targetCharacterId == from && row.targetCharacterId == to) from else row.targetCharacterId,
            updatedAt = now,
        ))
    }
    for (original in snapshot.voiceProfiles) {
        val live = people.voiceProfile(original.id)
        // A late edit to the merged default belongs to its current owner, not the restored source.
        if (live != null && live.characterId == to && live.updatedAt > movedAt && (live.source == "user" || live.locked != original.locked)) {
            people.upsertVoiceProfile(live.copy(id = io.legado.app.domain.model.readaloud.v4.RaIds.voiceProfile()))
        }
        if (live == null || live.characterId == to) people.upsertVoiceProfile(original)
    }
    val originalToVoices = snapshot.toVoiceProfiles.mapTo(HashSet()) { it.id }
    snapshot.toVoiceProfiles.forEach { original ->
        if (people.voiceProfile(original.id) == null) {
            // 合并后用户新增的默认声线保留为自定义，让合并前的默认声线回到 to，避免两个 DEFAULT 并存。
            if (original.kind == io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind.DEFAULT.storageValue) {
                people.voiceProfilesOf(to)
                    .filter { it.kind == original.kind && it.id !in originalToVoices }
                    .forEach { people.upsertVoiceProfile(it.copy(kind = io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind.CUSTOM.storageValue, updatedAt = now)) }
            }
            people.upsertVoiceProfile(original)
        }
    }
    people.deleteRedirect(from)
    people.deleteLink("link_${minOf(from, to)}_${maxOf(from, to)}_SAME")
    people.updateStatus(from, snapshot.fromStatus, now)
    for (id in listOf(from, to)) {
        val row = people.character(id) ?: continue
        val appearance = builds.appearanceOf(id)
        people.refreshAppearance(id, appearance.firstChapter ?: row.firstChapter,
            appearance.lastChapter ?: row.lastChapter, appearance.chapterCount, now)
        people.bumpIdentityRevision(id, now)
    }
    if (confirmDifferent) people.upsertLink(RaIdentityLinkEntity(
        "link_${minOf(from, to)}_${maxOf(from, to)}_CANNOT", book, minOf(from, to), maxOf(from, to), "CANNOT", "user",
    ))
    if (user) {
        val ids = jsonArrayToList(event.evidenceIds)
        for (proof in ids.chunked(500).flatMap { builds.evidenceByIds(it) }) {
            saveRetraction(db, book, to, proof.toDomain(), now)
        }
    }
    val revert = RaIdentityEventEntity("revert_${event.id}", book, "REVERT", sourceId = from, targetId = to,
        evidenceIds = event.evidenceIds, dependencyIds = listToJsonArray(listOf(event.id)),
        beforeJson = event.afterJson, afterJson = event.beforeJson, source = if (user) "USER" else "AUTO",
        reason = if (confirmDifferent) "撤销并确认不同人" else if (user) "用户撤销合并" else "最后一份支持证物已撤回", createdAt = now)
    ledger.upsertEvent(revert)
    ledger.upsertEvent(event.copy(revertedBy = revert.id))
    return true
}

internal suspend fun saveRetraction(db: AppDatabase, book: String, actor: String, proof: RaEvidence, now: Long) {
    val key = "retract:${RaPlanKey.of(proof)}"
    db.raPlanADao.upsertOverride(RaUserOverrideEntity(
        "ov_" + RaPlanARepository.digest("$book|$actor|$key").take(32), book, actor, key,
        deleted = true, locked = true, createdAt = now, updatedAt = now,
    ))
}

internal fun RaSegmentEntity.spanOverrideKey() =
    io.legado.app.domain.model.readaloud.spanOverrideKey(text, start, end)
