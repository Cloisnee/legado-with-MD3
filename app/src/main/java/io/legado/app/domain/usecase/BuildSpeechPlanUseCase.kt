package io.legado.app.domain.usecase

import io.legado.app.help.readaloud.voice.AiVoiceLineSynthesizer

import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.playback.SpeechVoiceSource

/**
 * 播放计划：每句台词按固定内部ID → 严格一卡一行 `ra_card_voice` 取声线。
 * 名字不参与选音；重命名/加别名不会改变声音。
 * 无人物台词使用“整章稳定”的默认对话声线（同一章同一性别只取一次）。
 */
class BuildSpeechPlanUseCase(
    private val cards: CharacterCardRepository,
    private val voices: SpeechVoiceSource,
    private val ai: AiVoiceLineSynthesizer? = null,
) {

    suspend operator fun invoke(
        bookKey: String,
        segments: List<RaSegment>,
        useMultiSpeaker: Boolean = true,
        emotionBySegment: Map<String, String> = emptyMap(),
        instructionBySegment: Map<String, String> = emptyMap(),
    ): List<SpeechPlanItem> {
        if (segments.isEmpty()) return emptyList()
        val narrator = voices.narrator()
        if (!useMultiSpeaker) {
            // Book-stable choice, even across pre-synthesis and chapter changes. No card lookup.
            val dialog = if (segments.any { it.roleType == SpeechRoleType.Character }) {
                voices.defaultDialog("男", bookKey.hashCode())
            } else null
            return segments.map { segment ->
                val speech = segment.roleType == SpeechRoleType.Character
                val primary = if (speech) dialog ?: narrator else narrator
                SpeechPlanItem(segment, primary, listOfNotNull(narrator?.takeIf { speech && it.id != primary?.id }))
            }
        }
        val cardMap = cards.cards(bookKey).associateBy { it.internalId }
        val voiceMap = cards.voicesOfBook(bookKey).associateBy { it.internalCardId }
        val resolvedIds = segments.mapNotNull { it.characterId }.distinct().associateWith { id ->
            cards.resolveInternal(bookKey, id)
        }
        val route = ai?.route()
        val exclusive = if (route == null) emptyMap() else voiceMap.mapNotNull { (id, row) ->
            if (cardMap[id]?.roleType != "核心") null else ai.voice(row, route)?.let { id to it }
        }.toMap()
        val chapterIndex = segments.first().chapterIndex
        val chapterSeed = bookKey.hashCode() * 31 + chapterIndex
        val voiceCache = HashMap<String, ReadAloudVoice?>()
        val dialogCache = HashMap<String, ReadAloudVoice?>()

        suspend fun voiceOfTag(tag: String): ReadAloudVoice? {
            if (tag.isBlank()) return null
            return voiceCache.getOrPut(tag) { voices.byTag(tag) }
        }

        suspend fun dialogVoice(gender: String): ReadAloudVoice? =
            dialogCache.getOrPut(gender) { voices.defaultDialog(gender, chapterSeed) }

        return segments.map { segment ->
            val role = segment.roleType
            val internalId = segment.characterId?.let { resolvedIds[it] }
            val card = internalId?.let(cardMap::get)
            val voiceTag = internalId?.let { voiceMap[it]?.voiceTag }.orEmpty()
            val pool = voiceOfTag(voiceTag)
            val characterVoice = exclusive[internalId] ?: pool
            val gender = card?.gender ?: "男"
            val fallbackDialog = if (role == SpeechRoleType.Narrator) null else dialogVoice(gender)
            val primary = if (role == SpeechRoleType.Narrator) narrator else characterVoice ?: fallbackDialog ?: narrator
            val fallbackVoices = listOfNotNull(pool.takeIf { role != SpeechRoleType.Narrator }, fallbackDialog, narrator)
                .distinctBy(ReadAloudVoice::id).filterNot { it.id == primary?.id }
            SpeechPlanItem(
                segment = segment,
                voice = primary,
                fallbackVoices = fallbackVoices,
                emotionTag = if (role == SpeechRoleType.Narrator) "" else emotionBySegment[segment.id].orEmpty(),
                instruction = if (role == SpeechRoleType.Narrator) "" else instructionBySegment[segment.id].orEmpty(),
                characterDisplayName = if (role == SpeechRoleType.Narrator) {
                    ""
                } else {
                    card?.displayName?.ifBlank { segment.surfaceName } ?: segment.surfaceName
                },
            )
        }
    }
}
