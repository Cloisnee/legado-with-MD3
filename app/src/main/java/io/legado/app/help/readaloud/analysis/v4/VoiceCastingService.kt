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
            val used = existing.mapNotNull { it.voiceTag.takeIf(String::isNotBlank) }.toMutableSet()
            val groups = runCatching { voicePool.loadActiveVoiceGroups() }.getOrDefault(emptyList())
            val tagEntries = runCatching { voicePool.loadActivePoolTagEntries() }.getOrDefault(emptyMap())
            fun poolTags(roletype: String): List<String> =
                groups.filter { it.effectiveRoleType() == roletype && it.tags.isNotEmpty() }
                    .flatMap(VoiceGroupInfo::tags).distinct()
            fun pick(candidates: List<String>): String {
                if (candidates.isEmpty()) return ""
                val fresh = candidates.filter { it !in used }
                val selected = if (fresh.isNotEmpty()) fresh.random() else candidates.random()
                used.add(selected)
                return selected
            }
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
                val plan = VoiceCastingMapping.map(roleType, gender, age)
                val directPrefix = VoiceCastingMapping.tagPrefix(roleType, gender, age)
                var selected = if (plan.unknownGender) "" else pick(poolTags(roleType).filter { it.startsWith(directPrefix) })
                if (selected.isBlank() && !plan.unknownGender && plan.fallbackPrefix != null) {
                    val fbRole = plan.fallbackPrefix.substringBefore('/', roleType)
                    val fbBand = plan.fallbackPrefix.substringAfter('/', plan.fallbackPrefix)
                    val fbPrefix = if (fbRole == "路人") "路人$fbBand" else fbBand
                    selected = pick(poolTags(fbRole).filter { it.startsWith(fbPrefix) })
                }
                if (selected.isBlank() && roleType == "路人" && !plan.unknownGender) {
                    // 路人池空：退核心池同年龄段（04B §2）
                    selected = pick(poolTags("核心").filter { it.startsWith(plan.castingAgeBand) })
                }
                // 04 §B.1：池为空时明确标记缺配并回退本人 DEFAULT，不假装抽到目标声线。
                val castingKey = if (selected.isBlank()) {
                    "missing:$roleType|$gender|$age"
                } else {
                    "$roleType|$gender|$age"
                }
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
                    voiceEntryId = tagEntries[selected]?.first.orEmpty(),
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
        val used = existing.mapNotNull { it.voiceTag.takeIf(String::isNotBlank) }.toMutableSet()

        fun poolTags(roletype: String): List<String> =
            groups.filter { it.effectiveRoleType() == roletype && it.tags.isNotEmpty() }
                .flatMap(VoiceGroupInfo::tags)
                .distinct()

        fun pickRandom(candidates: List<String>): String {
            val fresh = candidates.filter { it !in used }
            val selected = if (fresh.isNotEmpty()) fresh.random() else candidates.random()
            used.add(selected)
            return selected
        }

        fun castFor(character: RaCharacter): Pair<String, String> {
            val roleType = character.roleType.ifBlank { "核心" }
            val plan = VoiceCastingMapping.map(roleType, character.gender, character.ageBand)
            if (groups.isEmpty()) {
                return "" to if (plan.unknownGender) UNKNOWN_GENDER_CASTING_KEY else "$roleType|${character.gender}|${character.ageBand}"
            }
            if (plan.unknownGender) {
                val fallbackTags = poolTags("默认对话").filter { it.startsWith(plan.fallbackKey) }
                val tag = fallbackTags.takeIf { it.isNotEmpty() }?.random().orEmpty()
                return tag to UNKNOWN_GENDER_CASTING_KEY
            }
            val directPrefix = VoiceCastingMapping.tagPrefix(roleType, character.gender, character.ageBand)
            var selected = poolTags(roleType).filter { it.startsWith(directPrefix) }
                .takeIf { it.isNotEmpty() }?.let(::pickRandom).orEmpty()
            if (selected.isBlank() && plan.fallbackPrefix != null) {
                val fbRole = plan.fallbackPrefix.substringBefore('/', roleType)
                val fbBand = plan.fallbackPrefix.substringAfter('/', plan.fallbackPrefix)
                val fbPrefix = if (fbRole == "路人") "路人$fbBand" else fbBand
                selected = poolTags(fbRole).filter { it.startsWith(fbPrefix) }
                    .takeIf { it.isNotEmpty() }?.let(::pickRandom).orEmpty()
            }
            if (selected.isBlank() && roleType == "路人") {
                selected = poolTags("核心").filter { it.startsWith(plan.castingAgeBand) }
                    .takeIf { it.isNotEmpty() }?.let(::pickRandom).orEmpty()
            }
            if (selected.isBlank()) {
                val fallbackTags = poolTags("默认对话").filter { it.startsWith(plan.fallbackKey) }
                selected = fallbackTags.takeIf { it.isNotEmpty() }?.random().orEmpty()
            }
            return selected to "$roleType|${character.gender}|${character.ageBand}"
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
