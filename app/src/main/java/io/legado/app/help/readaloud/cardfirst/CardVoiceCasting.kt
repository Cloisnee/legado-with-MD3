package io.legado.app.help.readaloud.cardfirst

import io.legado.app.help.readaloud.voice.VoiceDesignService

import androidx.room.withTransaction
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.data.repository.RaBuildGenerationGate
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.domain.model.readaloud.cards.CardDocument
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 严格一卡一行声线（ra_card_voice PK = internalCardId）：
 * - 首次在 S3 真正使用 / voiceFrom 依赖 / 用户手动指定时懒分配；
 * - voiceFrom 复制源卡绑定（源卡未分配则先按源卡自身分配）；
 * - 改名/路人→核心不变声；性别更正或显著年龄跨档且 !locked 时按契约原地处理；
 * - 池空仍保留卡ID，voiceTag 为空由既有默认对话兜底，不编造不可解析 Tag。
 */
class CardVoiceCasting(
    private val voicePool: ReadAloudVoicePoolRepository,
    private val cards: CharacterCardRepository,
    private val database: AppDatabase,
    private val generationGate: RaBuildGenerationGate,
    private val designs: VoiceDesignService? = null,
) {

    fun preheat(book: String, ids: List<String>, generation: Long) {
        designs?.preheat(book, ids, generation)
    }

    data class UsedCard(
        val internalId: String,
        val document: CardDocument,
    )

    private val bookLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * 为本章真正使用的卡补齐绑定；返回 internalId → 最终绑定，删除代次失效时返回 null。
     * [forceGenderRefresh] 用于 AI 在后续章更正真实性别（未锁定才换）。
     */
    suspend fun ensureBindings(
        bookKey: String,
        usedCards: List<UsedCard>,
        chapterLabel: String,
        generation: Long,
        forceGenderRefresh: Boolean = true,
    ): Map<String, RaCardVoiceEntity>? = bookLocks.getOrPut(bookKey) { Mutex() }.withLock {
        if (usedCards.isEmpty()) return@withLock emptyMap()
        if (!generationGate.isCurrent(bookKey, generation)) return@withLock null
        designs?.ensureDesigned(bookKey, usedCards.map { it.internalId }, generation)
        val planned = planBindings(bookKey, usedCards, chapterLabel, forceGenderRefresh)
        if (planned.writes.isEmpty()) return@withLock planned.result
        val saved = generationGate.withPublication(bookKey, generation) {
            database.withTransaction {
                if (!generationGate.isCurrent(bookKey, generation)) return@withTransaction false
                if (planned.previous != cards.voicesOfBook(bookKey).associateBy { it.internalCardId }) return@withTransaction false
                planned.writes.forEach { cards.bindVoice(it) }
                true
            }
        } ?: false
        if (!saved) null else planned.result
    }

    data class BindingPlan(
        val previous: Map<String, RaCardVoiceEntity>,
        val result: Map<String, RaCardVoiceEntity>,
        val writes: List<RaCardVoiceEntity>,
    )

    suspend fun afterCommit(book: String, used: List<String>, warm: List<String>, generation: Long) {
        designs?.ensureDesigned(book, used.distinct(), generation)
        val remaining = warm.distinct() - used.toSet()
        if (remaining.isNotEmpty()) preheat(book, remaining, generation)
    }

    /** No design, publication lock, DB write or cloud cleanup in the candidate phase. */
    suspend fun planBindings(
        bookKey: String,
        usedCards: List<UsedCard>,
        chapterLabel: String,
        forceGenderRefresh: Boolean = true,
        roster: Map<String, CardDocument> = usedCards.associate { it.internalId to it.document },
    ): BindingPlan {
        val groups = runCatching { voicePool.loadActiveVoiceGroups() }.getOrDefault(emptyList())
        val tagEntries = runCatching { voicePool.loadActivePoolTagEntries() }.getOrDefault(emptyMap())
        val previous = cards.voicesOfBook(bookKey).associateBy { it.internalCardId }
        val existing = previous.toMutableMap()
        val dirty = LinkedHashSet<String>()
        val usage = existing.values.filter { it.voiceTag.isNotBlank() }
            .groupingBy { it.voiceTag }.eachCount().toMutableMap()
        val tagsByPool = groups.groupBy { it.effectiveRoleType() }
            .mapValues { (_, rows) -> rows.flatMap { it.tags }.distinct() }
        val now = System.currentTimeMillis()

        fun pick(roleType: String, gender: String, age: String): String {
            CardVoiceMapping.fallbackPools(roleType, gender, age).forEach { (pool, prefix) ->
                val candidates = tagsByPool[pool].orEmpty().filter { it.startsWith(prefix) }
                if (candidates.isEmpty()) return@forEach
                val min = candidates.minOf { usage[it] ?: 0 }
                val selected = candidates.filter { (usage[it] ?: 0) == min }.random()
                usage[selected] = min + 1
                return selected
            }
            return ""
        }

        fun create(card: UsedCard, voiceFrom: String?): RaCardVoiceEntity {
            val document = card.document
            val roleType = document.base.roleType.value
            val gender = document.base.gender.value
            val age = document.base.age.value
            val tag = pick(roleType, gender, age)
            return RaCardVoiceEntity(
                internalCardId = card.internalId,
                bookKey = bookKey,
                voiceTag = tag,
                voiceEntryId = if (tag.isNotEmpty()) tagEntries[tag]?.first.orEmpty() else "",
                castingGender = gender,
                castingAge = age,
                castingRoleType = roleType,
                voiceFromCardId = voiceFrom,
                voiceRevision = 1,
                locked = false,
                source = if (voiceFrom != null) "voiceFrom" else "auto",
                createdAt = now,
                updatedAt = now,
            )
        }

        fun stage(next: RaCardVoiceEntity): RaCardVoiceEntity {
            val old = previous[next.internalCardId]
            val stable = if (old == null) next else {
                val retained = next.copy(createdAt = old.createdAt, updatedAt = old.updatedAt, voiceRevision = old.voiceRevision)
                if (retained == old) return old
                val changed = retained.voiceTag != old.voiceTag || retained.voiceEntryId != old.voiceEntryId ||
                    retained.voiceFromCardId != old.voiceFromCardId || retained.voiceMode != old.voiceMode
                retained.copy(updatedAt = now, voiceRevision = old.voiceRevision + if (changed) 1 else 0)
            }
            existing[next.internalCardId] = stable
            dirty.add(next.internalCardId)
            return stable
        }

        val resolving = HashSet<String>()
        suspend fun bindingOf(internalId: String, snapshot: CardDocument): RaCardVoiceEntity {
            check(resolving.add(internalId)) { "voiceFrom 复制环：$internalId" }
            try {
                val entity = cards.card(internalId)
                if (entity != null && entity.bookKey != bookKey) {
                    error("借声来源跨书：$internalId")
                }
                val document = snapshot
                val current = existing[internalId]
                val gender = document.base.gender.value
                if (current != null && (current.locked || current.source in setOf("user", "manual", "user-keep", "user-pool"))) return current
                if (current != null && current.voiceMode != "pool") return current
                if (current != null && current.voiceTag.isNotBlank()) {
                    // AI 修正真实性别：严格一卡一行原地换声；改名/类型变化不变声。
                    val ageBands = mapOf("幼年" to 0, "少年" to 1, "青年" to 2, "中年" to 3, "老年" to 4)
                    val oldAgeIndex = ageBands[current.castingAge]
                    val newAgeIndex = ageBands[document.base.age.value]
                    val ageJump = oldAgeIndex != null && newAgeIndex != null &&
                        (kotlin.math.abs(newAgeIndex - oldAgeIndex) >= 2 || (oldAgeIndex == 0) != (newAgeIndex == 0))
                    val genderChanged = current.castingGender in setOf("男", "女") &&
                        gender in setOf("男", "女") && current.castingGender != gender
                    val refreshForGender = forceGenderRefresh && genderChanged
                    if (current.voiceFromCardId == null && (refreshForGender || ageJump)) {
                        val tag = pick(document.base.roleType.value, gender, document.base.age.value)
                        val updated = current.copy(
                            voiceTag = tag,
                            voiceEntryId = if (tag.isNotEmpty()) tagEntries[tag]?.first.orEmpty() else "",
                            castingGender = gender,
                            castingAge = document.base.age.value,
                            castingRoleType = document.base.roleType.value,
                            voiceRevision = if (tag != current.voiceTag) current.voiceRevision + 1 else current.voiceRevision,
                            source = if (genderChanged) "auto-gender-fix" else "auto-age-fix",
                            updatedAt = now,
                        )
                        return stage(updated)
                    }
                    return current
                }
                val voiceFrom = document.voiceFrom
                if (voiceFrom != null && voiceFrom != internalId && document.base.roleType.value == "核心") {
                    val sourceCard = usedCards.firstOrNull { it.internalId == voiceFrom }
                    val sourceBinding = if (sourceCard != null) {
                        bindingOf(sourceCard.internalId, sourceCard.document)
                    } else {
                        val saved = existing[voiceFrom]
                        if (saved != null && (saved.voiceTag.isNotBlank() || saved.voiceMode != "pool")) saved else {
                            val sourceEntity = cards.card(voiceFrom)
                            if (sourceEntity != null && sourceEntity.bookKey != bookKey) {
                                error("借声来源跨书：$voiceFrom")
                            }
                            val sourceDocument = roster[voiceFrom] ?: sourceEntity?.let { cards.document(it) }
                            if (sourceDocument?.base?.roleType?.value != "核心") null else bindingOf(voiceFrom, sourceDocument)
                        }
                    }
                    if (sourceBinding != null) {
                        val copied = sourceBinding.copy(
                            internalCardId = internalId,
                            bookKey = bookKey,
                            voiceFromCardId = voiceFrom,
                            locked = false,
                            source = "voiceFrom",
                            voiceRevision = 1,
                            createdAt = now,
                            updatedAt = now,
                        )
                        return stage(copied)
                    }
                    AppLog.putAnalysis("【S3·$chapterLabel】voiceFrom 源卡不可用，按本卡基础降级选音")
                }
                val created = create(UsedCard(internalId, document), null)
                return stage(created)
            } finally {
                resolving.remove(internalId)
            }
        }

        val result = LinkedHashMap<String, RaCardVoiceEntity>()
        usedCards.forEach { card ->
            result[card.internalId] = bindingOf(card.internalId, card.document)
        }
        return BindingPlan(previous, result, dirty.map { existing.getValue(it) })
    }
}
