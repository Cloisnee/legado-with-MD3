package io.legado.app.domain.usecase

import io.legado.app.help.readaloud.voice.AiVoiceLineSynthesizer
import io.legado.app.help.readaloud.voice.VoiceDesignService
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
    private val designs: VoiceDesignService? = null,
) {

    suspend operator fun invoke(
        bookKey: String,
        segments: List<RaSegment>,
        useMultiSpeaker: Boolean = true,
        emotionBySegment: Map<String, String> = emptyMap(),
        instructionBySegment: Map<String, String> = emptyMap(),
        cachedScriptGeneration: Long? = null,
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
        val resolvedIds = segments.mapNotNull { it.characterId }.distinct().associateWith { id ->
            cards.resolveInternal(bookKey, id)
        }
        val route = ai?.route()
        val speakers = segments.asSequence().filter { it.roleType == SpeechRoleType.Character }
            .mapNotNull { resolvedIds[it.characterId] }.distinct().filter { cardMap[it]?.roleType == "核心" }.toList()
        var voiceMap = cards.voicesOfBook(bookKey).associateBy { it.internalCardId }
        // 已发布剧本不会再经过 S3。补齐导入时被清空的专属声线，播放与批量缓存共用；
        // 本次刚跑过 S3 的失败卡不立即二次请求，手动选池锁始终优先。
        if (route != null && cachedScriptGeneration != null && designs != null) {
            val missing = speakers.filter { id ->
                val row = voiceMap[id]
                row == null || (row.voiceMode == "pool" && !row.locked)
            }
            if (missing.isNotEmpty()) {
                designs.ensureDesigned(bookKey, missing, cachedScriptGeneration)
                voiceMap = cards.voicesOfBook(bookKey).associateBy { it.internalCardId }
            }
        }
        val exclusive = if (ai == null || !ai.enabled) emptyMap() else speakers.mapNotNull { id ->
            voiceMap[id]?.let { ai.voice(it, route) }?.let { id to it }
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
            val pool = if (internalId !in exclusive) voiceOfTag(voiceTag) else null
            val characterVoice = exclusive[internalId] ?: pool
            val gender = card?.gender ?: "男"
            val unassigned = role == SpeechRoleType.Character && segment.characterId == null && segment.surfaceName == "未指定角色"
            val fallbackDialog = if (role == SpeechRoleType.Narrator || internalId in exclusive) null else dialogVoice(if (unassigned) "" else gender)
            val primary = if (unassigned) fallbackDialog ?: error("请配置默认对白声线") else if (role == SpeechRoleType.Narrator) narrator else characterVoice ?: fallbackDialog ?: narrator
            val fallbackVoices = if (internalId in exclusive || unassigned) emptyList() else listOfNotNull(pool.takeIf { role != SpeechRoleType.Narrator }, fallbackDialog, narrator)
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
