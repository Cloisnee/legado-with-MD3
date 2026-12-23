package io.legado.app.data.repository

import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaCharacterStatus
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.domain.model.readaloud.cards.CardAliasProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Room116 人物卡 UI 适配层：列表投影、手动改卡/合并、严格一卡一声线。
 * AI 建卡不再经过这里；历史窗与全档案永远读仓库全量。
 */
class RaCharacterRepository(
    private val cards: CharacterCardRepository,
) : RaCharacterGateway {

    override suspend fun characters(bookKey: String): List<RaCharacterView> = withContext(Dispatchers.IO) {
        val voices = cards.voicesOfBook(bookKey).associateBy { it.internalCardId }
        cards.cards(bookKey).mapNotNull { card ->
            val document = cards.document(card) ?: return@mapNotNull null
            RaCharacterView(
                id = card.internalId,
                name = card.displayName,
                aliases = CardAliasProjection.visible(document.base.name.value, document.base.aliases.map { it.value }).joinToString("|"),
                roletype = card.roleType,
                gender = card.gender,
                age = card.gender + card.ageBand,
                voice = voices[card.internalId]?.voiceTag.orEmpty(),
                voiceMode = voices[card.internalId]?.voiceMode ?: "pool",
                lastAppearanceChapter = card.lastChapter,
                appearanceCount = card.appearanceCount,
                appearanceChapters = emptyList(),
                status = card.status,
            )
        }
    }

    override suspend fun charactersRaw(bookKey: String): List<RaCharacter> = withContext(Dispatchers.IO) {
        cards.cards(bookKey).map { it.toDomain() }
    }

    override suspend fun character(id: String): RaCharacter? = withContext(Dispatchers.IO) {
        cards.card(id)?.toDomain()
    }

    override suspend fun document(id: String) = withContext(Dispatchers.IO) {
        cards.card(id)?.let { cards.document(it) }
    }

    override suspend fun linkedCharacters(bookKey: String, characterId: String): List<RaCharacter> =
        withContext(Dispatchers.IO) {
            cards.linksOfCard(bookKey, characterId).mapNotNull { link ->
                val other = if (link.lowCardId == characterId) link.highCardId else link.lowCardId
                cards.card(other)?.takeIf { it.bookKey == bookKey && it.status != "MERGED" }?.toDomain()
            }
        }

    override suspend fun addCharacterLink(bookKey: String, leftId: String, rightId: String, reason: String) =
        cards.addLink(bookKey, leftId, rightId, reason)

    override suspend fun unmergeCharacter(characterId: String) = withContext(Dispatchers.IO) {
        val card = cards.card(characterId) ?: return@withContext
        cards.unmerge(card.bookKey, characterId)
    }

    override suspend fun finalCharacterId(id: String): String = withContext(Dispatchers.IO) {
        val card = cards.card(id) ?: return@withContext id
        cards.resolveInternal(card.bookKey, id) ?: id
    }

    override suspend fun deleteCharacters(characterIds: Collection<String>) = withContext(Dispatchers.IO) {
        characterIds.forEach { id ->
            cards.card(id)?.let { cards.deleteCard(it.bookKey, id) }
        }
    }

    override suspend fun mergeCharacters(fromCharacterId: String, toCharacterId: String, reason: String) =
        withContext(Dispatchers.IO) {
            val bookKey = cards.card(fromCharacterId)?.bookKey ?: return@withContext
            cards.mergeCards(bookKey, fromCharacterId, toCharacterId, reason)
        }

    override suspend fun ensureCharacter(
        bookKey: String,
        displayName: String,
        roleType: String,
        gender: String,
        ageBand: String,
        chapterIndex: Int,
        aliases: List<String>,
    ): RaCharacter = withContext(Dispatchers.IO) {
        cards.createCard(
            bookKey = bookKey,
            displayName = displayName,
            roleType = roleType,
            gender = gender,
            ageBand = ageBand,
            chapterIndex = chapterIndex,
            aliases = aliases,
        ).toDomain()
    }

    override suspend fun updateDisplayName(characterId: String, name: String) = withContext(Dispatchers.IO) {
        val card = cards.card(characterId) ?: return@withContext
        cards.updateDisplayName(card.bookKey, characterId, name)
    }

    override suspend fun updateAttributes(
        characterId: String,
        roleType: String,
        gender: String,
        ageBand: String,
        bodyForm: String?,
    ) = withContext(Dispatchers.IO) {
        val card = cards.card(characterId) ?: return@withContext
        cards.updateBase(
            bookKey = card.bookKey,
            internalId = characterId,
            roleType = roleType.takeIf { it.isNotBlank() },
            gender = gender.takeIf { it.isNotBlank() },
            ageBand = ageBand.takeIf { it.isNotBlank() },
            bodyForm = bodyForm?.takeIf { it.isNotBlank() },
        )
    }

    override suspend fun setPortraitPath(characterId: String, path: String) = withContext(Dispatchers.IO) {
        cards.updatePortrait(characterId, path)
    }

    override suspend fun aliasesOf(characterId: String): List<RaCharacterAlias> = withContext(Dispatchers.IO) {
        val card = cards.card(characterId) ?: return@withContext emptyList()
        val document = cards.document(card) ?: return@withContext emptyList()
        CardAliasProjection.visible(document.base.name.value, document.base.aliases.map { it.value }).map { alias ->
            RaCharacterAlias(
                bookKey = card.bookKey,
                normalized = alias,
                characterId = characterId,
                surface = alias,
                source = "user",
                firstChapter = card.firstChapter,
            )
        }
    }

    override suspend fun replaceAliases(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    ) = withContext(Dispatchers.IO) {
        cards.replaceAliases(bookKey, characterId, names)
    }

    override suspend fun setDefaultVoice(characterId: String, voiceTag: String, voiceEntryId: String) =
        withContext(Dispatchers.IO) {
            val card = cards.card(characterId) ?: return@withContext
            val existing = cards.voice(characterId)
            val now = System.currentTimeMillis()
            cards.bindVoice(
                RaCardVoiceEntity(
                    internalCardId = characterId,
                    bookKey = card.bookKey,
                    voiceTag = voiceTag,
                    voiceEntryId = voiceEntryId,
                    castingGender = existing?.castingGender ?: card.gender,
                    castingAge = existing?.castingAge ?: card.ageBand,
                    castingRoleType = existing?.castingRoleType ?: card.roleType,
                    voiceFromCardId = existing?.voiceFromCardId,
                    voiceRevision = (existing?.voiceRevision ?: 0L) + 1,
                    locked = true,
                    source = "user",
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                ),
            )
        }

    override suspend fun voiceProfilesOf(characterId: String): List<RaVoiceProfile> =
        withContext(Dispatchers.IO) {
            cards.voice(characterId)?.toProfile()?.let { listOf(it) }.orEmpty()
        }

    override suspend fun saveVoiceProfile(profile: RaVoiceProfile) = withContext(Dispatchers.IO) {
        val card = cards.card(profile.characterId) ?: return@withContext
        cards.bindVoice(
            RaCardVoiceEntity(
                internalCardId = profile.characterId,
                bookKey = card.bookKey,
                voiceTag = profile.voiceTag,
                voiceEntryId = profile.voiceEntryId,
                voiceMode = profile.voiceMode,
                voiceFromCardId = profile.voiceFromCardId,
                localRefPath = profile.localRefPath,
                refTranscript = profile.refTranscript,
                cloudVoiceId = profile.cloudVoiceId,
                designProviderId = profile.designProviderId,
                designModelId = profile.designModelId,
                designPromptSnapshot = profile.designPromptSnapshot,
                castingGender = card.gender,
                castingAge = card.ageBand,
                castingRoleType = card.roleType,
                voiceRevision = profile.voiceRevision,
                locked = profile.locked,
                source = profile.source,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    override suspend fun updateVoiceProfileVoice(
        profileId: String,
        voiceTag: String,
        voiceEntryId: String,
        source: String,
    ) = withContext(Dispatchers.IO) {
        val voice = cards.voice(profileId) ?: return@withContext
        cards.bindVoice(
            voice.copy(
                voiceTag = voiceTag,
                voiceEntryId = voiceEntryId,
                voiceRevision = voice.voiceRevision + 1,
                source = source,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    override suspend fun setVoiceProfileLocked(profileId: String, locked: Boolean) =
        withContext(Dispatchers.IO) {
            cards.setVoiceLock(profileId, locked)
        }

    override suspend fun deleteVoiceProfile(profileId: String) = withContext(Dispatchers.IO) {
        cards.deleteVoice(profileId)
    }

    // ---------------- 投影 ----------------

    private fun RaCardEntity.toDomain(): RaCharacter = RaCharacter(
        id = internalId,
        bookKey = bookKey,
        displayName = displayName,
        roleType = roleType,
        gender = gender,
        ageBand = ageBand,
        status = when (status) {
            "MERGED" -> RaCharacterStatus.MERGED
            else -> RaCharacterStatus.ACTIVE
        },
        firstChapter = firstChapter,
        lastChapter = lastChapter,
        appearanceCount = appearanceCount,
        userEdited = userEdited,
        identityRevision = cardRevision,
        portraitPath = portraitPath,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun RaCardVoiceEntity.toProfile(): RaVoiceProfile = RaVoiceProfile(
        id = internalCardId,
        bookKey = bookKey,
        characterId = internalCardId,
        voiceMode = voiceMode,
        localRefPath = localRefPath,
        cloudVoiceId = cloudVoiceId,
        designModelId = designModelId,
        refTranscript = refTranscript,
        designProviderId = designProviderId,
        voiceFromCardId = voiceFromCardId,
        designPromptSnapshot = designPromptSnapshot,
        voiceTag = voiceTag,
        voiceEntryId = voiceEntryId,
        locked = locked,
        source = source,
        voiceRevision = voiceRevision,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
