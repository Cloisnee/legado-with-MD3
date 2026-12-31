package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.domain.gateway.RoleWords
import io.legado.app.domain.model.readaloud.cards.CardAliasProjection
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.help.readaloud.cardfirst.CardVoiceMapping
import io.legado.app.help.readaloud.cardfirst.classified
import io.legado.app.utils.ChapterLabels
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An impact is a receipt for a particular head, not an instruction to edit whatever happens to have that name. */
internal data class RoleImpact(
    val card: RaCardEntity, val voice: RaCardVoiceEntity?, val fields: List<RaUserOverrideEntity>,
    val document: CardDocument, val nameMatch: Boolean, val hidden: List<String>, val conflict: String?,
    val canRedraw: Boolean, val choices: List<Pair<String,String>>,
) {
    val id get() = card.internalId
    val role get() = document.base.roleType.value
    val summary get() = buildString {
        append("${card.cardId} ${card.displayName} → ${document.base.name.value} · ${card.roleType} → $role")
        if (fields.any { it.fieldKey == "roleType" && it.locked }) append(" · 类型已锁定")
        if (hidden.isNotEmpty()) append("\n停用别名：${hidden.joinToString("、")}")
        append("\n")
        append(when {
            conflict != null -> conflict
            voice == null || (voice.voiceMode == "pool" && voice.voiceTag.isBlank()) -> "暂无声线，不提前分配"
            canRedraw && choices.isEmpty() -> "新类型暂无可用档，保留原声"
            canRedraw -> "自动池 · ${voice.voiceTag}"
            else -> "保留现有声线"
        })
    }
}
internal data class RolePreview(
    val book: String, val actor: String, val type: String, val locked: Boolean,
    val word: String?, val alias: Boolean, val revision: String, val known: Boolean,
    val generation: Long, val rows: ImmutableList<RoleImpact>,
) {
    val current get() = rows.single { it.id == actor }
}

internal class RoleEdits(
    private val cards: CharacterCardRepository, private val overrides: RaPlanARepository,
    private val words: WordLibraryRepository, private val pool: ReadAloudVoicePoolRepository,
    private val gate: RaBuildGenerationGate,
) {
    private val db = cards.database
    private val dao = db.characterCardDao

    suspend fun preview(book: String, actor: String, type: String, locked: Boolean,
        raw: String? = null, alias: Boolean = false): RolePreview = withContext(Dispatchers.IO) {
        require(type in setOf("核心","路人","特殊") && (raw == null || type != "核心"))
        val generation = gate.generation()
        val rules = words.snapshot()
        val word = raw?.let(RoleWords::clean)
        require(word == null || word.isNotBlank() && !ChapterLabels.hasPasserbySuffix(word))
        val key = word?.let(RoleWords::key)
        val kind = if (type == "特殊") "special" else "bare"
        val known = key != null && rules.exact(key) == kind
        val next = if (key == null || known) rules else rules.plus(key,kind)
        val groups = pool.loadActiveVoiceGroups().groupBy { it.effectiveRoleType() }
        val entries = pool.loadActivePoolTagEntries()
        val rows = db.withTransaction {
            val voices = dao.voicesOfBook(book).associateBy { it.internalCardId }
            val borrowed = voices.values.mapNotNull { it.voiceFromCardId }.toSet()
            val fields = db.raPlanADao.overridesOfBook(book).groupBy { it.subjectKey }
            val candidates = if (word == null) listOfNotNull(dao.cardByInternalId(actor)) else dao.activeCards(book)
            candidates.mapNotNull { card ->
                if (card.bookKey != book || card.status != "ACTIVE") return@mapNotNull null
                fun matches(value: String) = key != null && next.decide(value,"").hit == key
                val main = key == null || matches(card.displayName) && !(alias && card.internalId == actor)
                if (!main && RaJsonCodec.decode<List<String>>(card.aliasesJson).none(::matches)) return@mapNotNull null
                val doc = requireNotNull(cards.decode(card.cardDocumentJson)) { "${card.cardId} 人物档案无法读取" }
                val user = fields[card.internalId].orEmpty().sortedBy { it.id }
                val manual = user.firstOrNull { !it.deleted && it.fieldKey == "roleType" }
                val updated = if (main) doc.classified(next, if (key == null) type else manual?.value, null)
                    else doc.copy(base = doc.base.copy(aliases = doc.base.aliases.filterNot { matches(it.value) }))
                val hidden = (doc.base.aliases - updated.base.aliases.toSet()).map { it.value }
                val conflict = when {
                    key != null && main && manual != null && manual.value != type -> "人工类型已保护，请先单独修改"
                    user.any { field -> field.locked && !field.deleted && field.fieldKey.startsWith("alias:") &&
                        hidden.any { RoleWords.key(it) == RoleWords.key(field.value) } } -> "别名已锁定，请先单独解除"
                    else -> null
                }
                val voice = voices[card.internalId]
                val redraw = updated.base.roleType.value != card.roleType && voice != null && !voice.locked &&
                    voice.voiceMode == "pool" && voice.source.startsWith("auto") && voice.voiceTag.isNotBlank() &&
                    voice.voiceFromCardId == null && doc.voiceFrom == null && card.internalId !in borrowed &&
                    user.none { it.fieldKey == "voice" && !it.deleted }
                val choices = if (!redraw) emptyList() else CardVoiceMapping.fallbackPools(type,card.gender,card.ageBand)
                    .firstNotNullOfOrNull { (role,prefix) -> groups[role].orEmpty().flatMap { it.tags }.distinct()
                        .filter { it.startsWith(prefix) }.mapNotNull { tag -> entries[tag]?.let { tag to it.first } }
                        .takeIf { it.isNotEmpty() } }.orEmpty()
                RoleImpact(card,voice,user,updated,main,hidden,conflict,redraw,choices)
            }
        }
        require(rows.any { it.id == actor && it.nameMatch != alias }) { "当前卡已变化，请重新选择" }
        RolePreview(book,actor,type,locked,word,alias,rules.revision,known,generation,rows.toImmutableList())
    }

    suspend fun apply(plan: RolePreview, selected: Set<String>, redraw: Set<String>): Int = withContext(Dispatchers.IO) {
        val chosen = plan.rows.filter { it.id in selected }
        val protected = plan.word != null && plan.current.conflict != null
        require((protected || plan.actor in selected) && chosen.size == selected.size && chosen.none { it.conflict != null }) {
            "请先解决人工覆盖冲突"
        }
        require(redraw.all { id -> chosen.any { it.id == id && it.canRedraw && it.choices.isNotEmpty() } }) { "声线不可重抽" }
        val current = preview(plan.book,plan.actor,plan.type,plan.locked,plan.word,plan.alias)
        check(current == plan) { "档案、词库或音色池已变化，请重新预览" }
        val file = plan.word?.let { if (plan.type == "特殊") WordLibraryRepository.SPECIAL_WORDS_FILE else WordLibraryRepository.BARE_WORDS_FILE }
        words.change(file,listOfNotNull(plan.word),plan.revision) { rules ->
            val book = plan.book
            val voices = dao.voicesOfBook(book)
            val usage = voices.groupingBy { it.voiceTag }.eachCount().toMutableMap()
            val byId = voices.associateBy { it.internalCardId }
            val fields = db.raPlanADao.overridesOfBook(book).groupBy { it.subjectKey }
            for (row in chosen) {
                val id = row.id
                val card = row.card
                check(gate.isCurrent(book,plan.generation) && dao.cardByInternalId(id) == card && byId[id] == row.voice &&
                    fields[id].orEmpty().sortedBy { it.id } == row.fields && (!row.canRedraw || voices.none { it.voiceFromCardId == id })) {
                    "${card.cardId} 已变更，请重新预览"
                }
                val doc = row.document
                if (plan.word == null) overrides.applyUserOverride(book,id,"roleType",plan.type,false,plan.locked,"修改角色类型")
                if (row.nameMatch && plan.word != null) check(rules.decide(card.displayName,card.roleType).type == row.role)
                for (name in row.hidden) overrides.setOverride(book,id,"alias:${CardAliasProjection.normalize(name)}",name,true,true,"word")
                cards.saveProjection(card,doc)
                if (row.canRedraw) {
                    val old = requireNotNull(row.voice)
                    val next = if (id !in redraw) old.copy(source = "user-keep") else {
                        val (tag,entry) = row.choices.minBy { usage[it.first] ?: 0 }
                        usage[old.voiceTag] = (usage[old.voiceTag] ?: 1) - 1
                        usage[tag] = (usage[tag] ?: 0) + 1
                        val changed = tag != old.voiceTag || entry != old.voiceEntryId
                        old.copy(voiceTag=tag,voiceEntryId=entry,castingRoleType=row.role,castingGender=card.gender,
                            castingAge=card.ageBand,voiceRevision=old.voiceRevision + if (changed) 1L else 0L,source="auto-redraw")
                    }
                    dao.upsertVoice(next.copy(updatedAt=System.currentTimeMillis()))
                }
                cards.recordChange(book,id,card.lastChapter,if (plan.word == null) "FIELD" else "WORD_LIBRARY",
                    "${plan.word?.let { "加入词库：$it · " }.orEmpty()}${row.summary} · ${if (id in redraw) "重抽" else "保留"}")
            }
            check(gate.isCurrent(book,plan.generation)) { "书籍已变化" }
        }
    }
}
