package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.domain.model.readaloud.cards.CardDocument

/**
 * 人物卡 UI/剧本页使用的窄网关（Room116）：
 * 列表/手动改卡/合并重定向/严格一卡一声线。AI 建卡走 CardFirstPipeline。
 */
interface RaCharacterGateway {

    suspend fun characters(bookKey: String): List<RaCharacterView>

    suspend fun charactersRaw(bookKey: String): List<RaCharacter>

    suspend fun character(id: String): RaCharacter?

    suspend fun document(id: String): CardDocument?

    suspend fun linkedCharacters(bookKey: String, characterId: String): List<RaCharacter>

    suspend fun addCharacterLink(bookKey: String, leftId: String, rightId: String, reason: String)

    suspend fun unmergeCharacter(characterId: String)

    /** 跟随合并重定向得到存活卡内部ID。 */
    suspend fun finalCharacterId(id: String): String

    suspend fun deleteCharacters(characterIds: Collection<String>)

    suspend fun mergeCharacters(fromCharacterId: String, toCharacterId: String, reason: String)

    suspend fun ensureCharacter(
        bookKey: String,
        displayName: String,
        roleType: String,
        gender: String,
        ageBand: String,
        chapterIndex: Int,
        aliases: List<String>,
    ): RaCharacter

    suspend fun updateDisplayName(characterId: String, name: String)

    suspend fun updateAttributes(
        characterId: String,
        roleType: String = "",
        gender: String = "",
        ageBand: String = "",
        bodyForm: String? = null,
    )

    suspend fun setPortraitPath(characterId: String, path: String)

    suspend fun aliasesOf(characterId: String): List<RaCharacterAlias>

    suspend fun replaceAliases(
        bookKey: String,
        characterId: String,
        names: Collection<String>,
        chapterIndex: Int,
        source: String,
    )

    suspend fun setDefaultVoice(characterId: String, voiceTag: String, voiceEntryId: String)

    suspend fun voiceProfilesOf(characterId: String): List<RaVoiceProfile>

    suspend fun saveVoiceProfile(profile: RaVoiceProfile)

    suspend fun updateVoiceProfileVoice(profileId: String, voiceTag: String, voiceEntryId: String, source: String)

    suspend fun setVoiceProfileLocked(profileId: String, locked: Boolean)

    suspend fun deleteVoiceProfile(profileId: String)
}
