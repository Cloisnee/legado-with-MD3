package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.VoiceGroupInfo
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaIds
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind
import io.legado.app.domain.model.readaloud.v4.VoiceProfileSelector
import io.legado.app.help.readaloud.fourstage.VoiceCastingMapping
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * 从“声线池”为人物创建默认及变声/年龄段发声方案（04B §2 唯一真源）。
 * 未知性别不污染档案，用 `fallback:unknown_gender` 标记并走默认对话；
 * 后续章节确认性别且未锁定时自动升级一次。
 */
class VoiceCastingService(
    private val voicePool: ReadAloudVoicePoolRepository,
    private val characters: RaCharacterGateway,
) {

    /** S2 明确声态 → 同人物非默认声线方案（去重键 stateKey）。 */
    data class VoiceStateSpec(
        val characterId: String,
        val kind: String,
        val label: String,
        val targetGender: String,
        val targetAgeBand: String,
        val targetRoleType: String,
        val applyParagraphFrom: Int,
        val applyParagraphTo: Int,
        val applySlices: List<IntRange> = emptyList(),
        val evidenceIds: List<String> = emptyList(),
        val continuity: String = "scene",
        val narrativeScope: String = "现场",
        val targetCharacterId: String? = null,
        val targetName: String = "",
    ) {
        fun applies(sliceNo: Int): Boolean = applySlices.any { sliceNo in it }
    }

    /**
     * 为本章 S2 `voices[]` 建 AGE_PERIOD/DISGUISE/BODY 方案；同人同 stateKey 复用并追加切片区间，
     * 不覆盖用户锁定或已有方案。返回 spec → profileId。
     */
    suspend fun ensureStateProfiles(
        bookKey: String,
        chapterIndex: Int,
        chapterLabel: String,
        specs: List<VoiceStateSpec>,
        contentHash: String = "",
    ): Map<VoiceStateSpec, String> {
        if (specs.isEmpty()) return emptyMap()
        return bookLocks.getOrPut(bookKey) { Mutex() }.withLock {
            val existing = characters.voiceProfiles(bookKey).toMutableList()
            val groups = runCatching { voicePool.loadActiveVoiceGroups() }.getOrDefault(emptyList())
            val tagEntries = runCatching { voicePool.loadActivePoolTagEntries() }.getOrDefault(emptyMap())
            val allocator = BalancedVoicePool(groups, existing)
            val out = LinkedHashMap<VoiceStateSpec, String>()
            val seen = HashMap<String, RaVoiceProfile>()
            val now = System.currentTimeMillis()
            specs.forEach { spec ->
                val kind = RaVoiceProfileKind.fromStorage(spec.kind)
                val roleType = spec.targetRoleType.takeIf { it in setOf("核心", "路人", "特殊") }
                    ?: characters.character(spec.characterId)?.roleType ?: "核心"
                val gender = spec.targetGender.takeIf { it == "男" || it == "女" } ?: "未知"
                val age = spec.targetAgeBand.takeIf { it in setOf("幼年", "少年", "青年", "中年", "老年") } ?: "青年"
                val stateKey = VoiceCastingMapping.stateKey(kind.storageValue, gender, age, spec.label)
                val key = "${spec.characterId}|$stateKey"
                val found = seen[key] ?: existing.firstOrNull {
                    it.characterId == spec.characterId && it.stateKey == stateKey
                }
                if (found != null) {
                    val updatedRange = if (spec.applySlices.isNotEmpty()) {
                        VoiceProfileSelector.appendSliceRange(found.rangeJson, chapterIndex, contentHash, spec.applySlices)
                    } else found.rangeJson
                    val recordedRange = VoiceProfileSelector.recordContinuity(updatedRange, chapterIndex,
                        spec.continuity, spec.narrativeScope)
                    val priorEvidence = runCatching { org.json.JSONArray(found.evidenceIdsJson) }.getOrNull()
                    val evidenceIds = ((0 until (priorEvidence?.length() ?: 0)).mapNotNull { priorEvidence?.optString(it) } + spec.evidenceIds).distinct()
                    val evidenceJson = org.json.JSONArray(evidenceIds).toString()
                    val updated = if (!found.locked && (recordedRange != found.rangeJson || evidenceJson != found.evidenceIdsJson)) {
                        found.copy(rangeJson = recordedRange, evidenceIdsJson = evidenceJson,
                            updatedAt = now).also {
                            characters.saveVoiceProfile(it)
                        }
                    } else found
                    out[spec] = updated.id
                    seen[key] = updated
                    return@forEach
                }
                val targetId = spec.targetCharacterId ?: if (kind == RaVoiceProfileKind.DISGUISE && spec.targetName.isNotBlank()) {
                    val normalized = io.legado.app.domain.model.readaloud.v4.RaNameUtils.normalize(spec.targetName)
                    val direct = characters.charactersRaw(bookKey).filter { it.status.storageValue == "ACTIVE" &&
                        io.legado.app.domain.model.readaloud.v4.RaNameUtils.normalize(it.displayName) == normalized }.map { it.id }
                    val aliases = characters.charactersByAliases(bookKey, listOf(normalized))
                        .filter { !it.isGeneric }.map { it.characterId }
                    (direct + aliases).distinct().filter { it != spec.characterId }.singleOrNull()
                } else null
                val peer = if (kind == RaVoiceProfileKind.DISGUISE) targetId?.let { peerId ->
                    existing.firstOrNull { it.characterId == peerId && it.kind == RaVoiceProfileKind.DEFAULT && it.voiceTag.isNotBlank() }
                } else null
                val selected = peer?.voiceTag ?: allocator.pick(roleType, gender, age)
                val castingKey = "$roleType|$gender|$age"
                val range = if (spec.applySlices.isNotEmpty()) {
                    VoiceProfileSelector.encodeSliceRange(chapterIndex, contentHash, spec.applySlices)
                } else {
                    rangeJson(chapterIndex, spec.applyParagraphFrom, spec.applyParagraphTo)
                }
                val id = RaIds.voiceProfile()
                val created = RaVoiceProfile(
                    id = id,
                    bookKey = bookKey,
                    characterId = spec.characterId,
                    kind = kind,
                    label = spec.label.ifBlank { kind.storageValue },
                    castingKey = castingKey,
                    voiceTag = selected,
                    voiceEntryId = peer?.voiceEntryId ?: tagEntries[selected]?.first.orEmpty(),
                    voiceRevision = peer?.voiceRevision ?: 0,
                    rangeJson = VoiceProfileSelector.recordContinuity(range, chapterIndex, spec.continuity, spec.narrativeScope),
                    locked = false,
                    source = "auto",
                    stateKey = stateKey,
                    evidenceIdsJson = org.json.JSONArray(spec.evidenceIds).toString(),
                    createdAt = now,
                    updatedAt = now,
                )
                characters.saveVoiceProfile(created)
                existing.add(created)
                out[spec] = id
                seen[key] = created
            }
            if (out.isNotEmpty()) {
                AppLog.putAnalysis(
                    "【V4·$chapterLabel·声态】新增/复用 ${out.size} 个非默认声线方案（S2 voices）",
                )
            }
            out
        }
    }

    private fun rangeJson(chapter: Int, fromParagraph: Int, toParagraph: Int): String {
        val from = fromParagraph.coerceAtLeast(0)
        val to = toParagraph.coerceAtLeast(from)
        return "{\"from\":{\"chapter\":$chapter,\"paragraph\":$from}," +
            "\"to\":{\"chapter\":$chapter,\"paragraph\":$to}}"
    }

    private val bookLocks = ConcurrentHashMap<String, Mutex>()

    /** 为一批人物补齐 DEFAULT 方案；并自动升级此前性别未知（fallback:unknown_gender）的未锁定默认方案。 */
    suspend fun ensureDefaultProfiles(
        bookKey: String,
        charactersInChapter: Collection<RaCharacter>,
        chapterLabel: String,
    ) {
        if (charactersInChapter.isEmpty()) return
        bookLocks.getOrPut(bookKey) { Mutex() }.withLock {
            ensureDefaultProfilesLocked(bookKey, charactersInChapter, chapterLabel)
        }
    }

    private suspend fun ensureDefaultProfilesLocked(
        bookKey: String,
        charactersInChapter: Collection<RaCharacter>,
        chapterLabel: String,
    ) {
        if (charactersInChapter.isEmpty()) return
        val existing = characters.voiceProfiles(bookKey)
        val existingByCharacter = existing.groupBy { it.characterId }

        val need = charactersInChapter.filter { character ->
            character.displayName.isNotBlank() &&
                existingByCharacter[character.id].orEmpty().none { it.kind == RaVoiceProfileKind.DEFAULT }
        }
        val upgradable = charactersInChapter.mapNotNull { character ->
            if (character.gender != "男" && character.gender != "女") return@mapNotNull null
            val def = existingByCharacter[character.id].orEmpty()
                .firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT } ?: return@mapNotNull null
            if (def.locked || def.castingKey != UNKNOWN_GENDER_CASTING_KEY) return@mapNotNull null
            character to def
        }
        if (need.isEmpty() && upgradable.isEmpty()) return

        val groups = runCatching { voicePool.loadActiveVoiceGroups() }.getOrDefault(emptyList())
        val tagEntries = runCatching { voicePool.loadActivePoolTagEntries() }.getOrDefault(emptyMap())
        val allocator = BalancedVoicePool(groups, existing)
        fun castFor(character: RaCharacter): Pair<String, String> {
            val tag = allocator.pick(character.roleType, character.gender, character.ageBand)
            val key = if (character.gender !in setOf("男", "女")) UNKNOWN_GENDER_CASTING_KEY
                else "${character.roleType}|${character.gender}|${character.ageBand}"
            return tag to key
        }

        val now = System.currentTimeMillis()
        var assigned = 0
        var fallback = 0
        need.forEach { character ->
            val (tag, castingKey) = castFor(character)
            val entryId = if (tag.isNotBlank()) tagEntries[tag]?.first.orEmpty() else ""
            if (tag.isNotBlank()) {
                assigned++
                if (castingKey == UNKNOWN_GENDER_CASTING_KEY) fallback++
            }
            characters.saveVoiceProfile(
                RaVoiceProfile(
                    id = RaIds.voiceProfile(),
                    bookKey = bookKey,
                    characterId = character.id,
                    kind = RaVoiceProfileKind.DEFAULT,
                    label = "默认",
                    castingKey = castingKey,
                    voiceTag = tag,
                    voiceEntryId = entryId,
                    source = "auto",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        var upgraded = 0
        upgradable.forEach { (character, existingProfile) ->
            val (tag, castingKey) = castFor(character)
            if (tag.isNotBlank()) {
                val entryId = tagEntries[tag]?.first.orEmpty()
                characters.saveVoiceProfile(
                    existingProfile.copy(
                        castingKey = castingKey,
                        voiceTag = tag,
                        voiceEntryId = entryId,
                        updatedAt = now,
                    ),
                )
                upgraded++
            }
        }
        if (need.isNotEmpty() || upgraded > 0) {
            AppLog.putAnalysis(
                "【V4·$chapterLabel·收敛】发声方案：新建 ${need.size} 个，选音 $assigned" +
                    (if (fallback > 0) "（未知性别兜底 $fallback）" else "") +
                    (if (upgraded > 0) "，性别确认升级 $upgraded" else ""),
            )
        }
    }

    companion object {
        const val UNKNOWN_GENDER_CASTING_KEY = "fallback:unknown_gender"
    }
}

/** 实际调用的纯分配器；默认方案与变声方案共享同一“最少次数”规则。 */
internal class BalancedVoicePool(groups: List<VoiceGroupInfo>, existing: List<RaVoiceProfile>) {
    private val tags = groups.groupBy { it.effectiveRoleType() }.mapValues { (_, rows) -> rows.flatMap { it.tags }.distinct() }
    private val usage = existing.filter { it.voiceTag.isNotBlank() }.groupingBy { it.voiceTag }.eachCount().toMutableMap()
    fun pick(roleType: String, gender: String, age: String): String {
        for ((pool, prefix) in VoiceCastingMapping.fallbackPools(roleType, gender, age)) {
            val candidates = tags[pool].orEmpty().filter { it.startsWith(prefix) }
            if (candidates.isEmpty()) continue
            val min = candidates.minOf { usage[it] ?: 0 }
            val selected = candidates.filter { (usage[it] ?: 0) == min }.random()
            usage[selected] = min + 1
            return selected
        }
        // 未配置任何声线时交由既有默认对话播放兜底，不编造不可解析的 voiceTag。
        return ""
    }
}
