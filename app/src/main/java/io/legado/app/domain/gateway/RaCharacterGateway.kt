package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.v4.RaArchiveOverride
import io.legado.app.domain.model.readaloud.v4.RaCharacterRecall
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaIdentityDecision
import io.legado.app.domain.model.readaloud.v4.RaIdentityLink
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaRelationObservation
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile

interface RaCharacterGateway {

    suspend fun characters(bookKey: String): List<RaCharacterView>

    suspend fun charactersRaw(bookKey: String): List<RaCharacter>

    suspend fun provisionalCharacters(bookKey: String): List<RaCharacter>

    suspend fun attributesOf(characterId: String): List<RaAttributeObservation>

    suspend fun relationsOf(characterId: String): List<RaRelationObservation>

    /** 一次书级批读用于候选召回；不按每个库中人物另查证物。 */
    suspend fun recallIndex(bookKey: String): RaCharacterRecall = RaCharacterRecall(
        charactersRaw(bookKey), aliasesOfBook(bookKey), emptyList(), emptyList(), emptyMap(),
    )

    suspend fun archiveOverrides(bookKey: String): List<RaArchiveOverride> = emptyList()

    suspend fun liveEvidence(bookKey: String, ids: Collection<String>): List<RaEvidence> = emptyList()

    suspend fun promoteNameFromEvidence(bookKey: String, characterId: String, name: String, decisionId: String,
        evidenceIds: List<String>): Boolean = false

    suspend fun recordAttachment(bookKey: String, localId: String, characterId: String, evidenceIds: List<String>) {}

    suspend fun unmergeCharacter(fromCharacterId: String, confirmDifferent: Boolean, eventId: String): Boolean =
        unmergeCharacter(fromCharacterId)

    suspend fun splitAttachment(bookKey: String, eventId: String, confirmDifferent: Boolean): String? = null

    suspend fun character(id: String): RaCharacter?

    /** 跟随合并重定向得到最终人物 ID。 */
    suspend fun finalCharacterId(id: String): String

    suspend fun aliasesOf(characterId: String): List<RaCharacterAlias>

    suspend fun aliasesOfBook(bookKey: String): List<RaCharacterAlias> = emptyList()

    suspend fun charactersByAliases(
        bookKey: String,
        normalizedNames: Collection<String>,
    ): List<RaCharacterAlias>

    suspend fun ensureCharacter(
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
        chapterLabel: String = "",
    ): RaCharacter

    suspend fun replaceAliases(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    )

    suspend fun setDefaultVoice(characterId: String, voiceTag: String, voiceEntryId: String)

    suspend fun attachAliasesIfAbsent(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    )

    suspend fun attachAliases(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    )

    suspend fun recomputeAppearance(characterId: String)

    suspend fun updateDisplayName(characterId: String, name: String)

    /** 人物寸照受管路径；空串 = 无照。 */
    suspend fun setPortraitPath(characterId: String, path: String) {}

    suspend fun updateStoryStatus(characterId: String, storyStatus: String) {}

    suspend fun updateAttributes(
        characterId: String,
        roleType: String,
        gender: String,
        ageBand: String,
    )

    suspend fun deleteCharacters(characterIds: Collection<String>)

    suspend fun mergeCharacters(fromCharacterId: String, toCharacterId: String, reason: String)

    /** AI 复审确认同人时的合并；默认等价于用户合并，假实现可只实现三参版本。 */
    suspend fun mergeCharactersAsAi(fromCharacterId: String, toCharacterId: String, reason: String) {
        mergeCharactersAsAi(fromCharacterId, toCharacterId, reason, emptyList(), "")
    }

    suspend fun mergeCharactersAsAi(
        fromCharacterId: String,
        toCharacterId: String,
        reason: String,
        evidenceIds: List<String>,
        decisionId: String,
    ) {
        mergeCharacters(fromCharacterId, toCharacterId, reason)
    }

    /** 撤销合并；默认实现表示不支持，由真实仓库覆盖。 */
    suspend fun unmergeCharacter(fromCharacterId: String): Boolean = false

    suspend fun updateStatus(characterId: String, status: String) {}

    suspend fun linksOfBook(bookKey: String): List<RaIdentityLink>

    suspend fun saveLink(link: RaIdentityLink)

    suspend fun saveCannotLink(
        bookKey: String,
        aCharacterId: String,
        bCharacterId: String,
        source: String,
        evidenceIds: List<String> = emptyList(),
    )

    suspend fun decisionsForCharacter(characterId: String): List<RaIdentityDecision>

    /** Existing alias decisions backed by a verified quotation and its original local attribution. */
    suspend fun retainedTextAliasProofs(characterId: String): Map<RaIdentityDecision, RaEvidence> = emptyMap()

    suspend fun saveAttribute(observation: RaAttributeObservation)

    suspend fun saveRelation(observation: RaRelationObservation)

    suspend fun saveDecision(
        bookKey: String,
        localSpeaker: RaLocalSpeaker,
        candidateIds: List<String>,
        verdict: String,
        chosenCharacterId: String?,
        confidence: Float,
        reason: String,
        modelId: String,
        evidenceIds: List<String> = emptyList(),
    ): String

    // ---- 发声方案 ----

    /** S4 分组综述；默认空实现供测试假网关使用。 */
    suspend fun archiveEntries(bookKey: String, characterId: String): List<io.legado.app.domain.model.readaloud.v4.RaArchiveEntry> =
        emptyList()

    suspend fun saveArchiveEntry(
        bookKey: String,
        characterId: String,
        entry: io.legado.app.domain.model.readaloud.v4.RaArchiveEntry,
    ) {}

    suspend fun markArchiveEntriesStale(bookKey: String, characterId: String) {}

    suspend fun saveSplitRisk(
        bookKey: String,
        characterId: String,
        candidateCharacterId: String?,
        surface: String,
        reason: String,
        evidenceIds: List<String>,
    ) {}

    suspend fun splitRisksOf(
        bookKey: String,
        characterId: String,
    ): List<io.legado.app.data.entities.readaloud.RaSplitRiskEntity> = emptyList()

    suspend fun voiceProfiles(bookKey: String): List<RaVoiceProfile>

    suspend fun voiceProfilesOf(characterId: String): List<RaVoiceProfile>

    suspend fun saveVoiceProfile(profile: RaVoiceProfile)

    suspend fun updateVoiceProfileVoice(profileId: String, voiceTag: String, voiceEntryId: String, source: String)

    suspend fun setVoiceProfileLocked(profileId: String, locked: Boolean)

    /** 手动方案的精确生效区间（JSON）；空=全书生效。 */
    suspend fun updateVoiceProfileRange(profileId: String, rangeJson: String)

    suspend fun deleteVoiceProfile(profileId: String)

    /** 删除用户手改/自动生成的档案条目；只删条目，不动证物。 */
    suspend fun deleteArchiveEntry(entryId: String)

    /** 主名/别名「入词库」：写词库后移除别名或转路人/特殊（含真实首出章后缀）。返回新增词数。 */
    suspend fun joinWordLibrary(
        bookKey: String,
        characterId: String,
        word: String,
        kind: String,
        removeAlias: Boolean,
        chapterLabels: Map<Int, String>,
        firstChapterHint: Int,
    ): Int

    /** 配音分类变更：路人补/去真实首出章后缀并同步角色类型。 */
    suspend fun applyRoleChange(
        characterId: String,
        roleType: String,
        firstChapterHint: Int,
        chapterLabels: Map<Int, String>,
    )
}
