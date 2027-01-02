package io.legado.app.data.repository

import io.legado.app.domain.model.readaloud.cards.CardBase
import io.legado.app.domain.model.readaloud.cards.CardFact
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

/** Exact base and locks seen when opening the sheet. Unchanged fields are NOT manual overrides. */
internal data class BaseEdit(
    val revision: Long, val original: CardBase, val initialLocks: Set<String>,
    val values: Map<String, String>, val locks: Set<String>,
) {
    companion object {
        val keys = listOf("name", "roleType", "gender", "age", "bodyForm")
        fun valuesOf(base: CardBase) = mapOf("name" to RoleWords.clean(base.name.value),
            "roleType" to base.roleType.value, "gender" to base.gender.value, "age" to base.age.value,
            "bodyForm" to base.bodyForm.value.ifBlank { "人形" })
    }
    val changed = valuesOf(original).filter { (k, v) -> values[k] != v || (k in locks) != (k in initialLocks) }.keys
    val summary get() = changed.joinToString(" · ") { key ->
        val field = when (key) { "name" -> "主名"; "gender" -> "性别"; "age" -> "年龄"; "roleType" -> "类型"; else -> "形态" }
        "$field：${valuesOf(original)[key]} → ${values[key]}（${if (key in locks) "锁定" else "未锁定"}）"
    }
    fun project(doc: CardDocument): CardDocument {
        require(values.keys == keys.toSet() && values.getValue("name").isNotBlank() &&
            RoleWords.clean(values.getValue("name")) == values["name"]) { "主名为空或带有重复章标" }
        require(values["gender"] in setOf("男", "女") && values["age"] in setOf("幼年", "少年", "青年", "中年", "老年") &&
            values["bodyForm"] in setOf("人形", "非人形") && values["roleType"] in setOf("核心", "路人", "特殊")) { "基础信息选项无效" }
        fun fact(key: String, old: CardFact) = if (key !in changed || values[key] == old.value) old
            else old.copy(value = values.getValue(key), reason = "用户手动修改")
        val b = doc.base
        return doc.copy(base = b.copy(name = fact("name", b.name), roleType = fact("roleType", b.roleType),
            gender = fact("gender", b.gender), age = fact("age", b.age), bodyForm = fact("bodyForm", b.bodyForm)))
    }
}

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
/** 预览以新输入的词查库，当前卡仍按打开编辑窗时的旧别名定位。 */
internal data class AliasEdit(val original: String, val revision: Long)

internal data class RolePreview(
    val book: String, val actor: String, val type: String, val locked: Boolean,
    val word: String?, val alias: AliasEdit?, val revision: String, val known: Boolean,
    val generation: Long, val rows: ImmutableList<RoleImpact>, val edit: BaseEdit? = null,
) {
    val current get() = rows.single { it.id == actor }
    val canStoreOnly get() = word != null && edit?.changed.isNullOrEmpty() &&
        (alias == null || alias.original == word)
}

internal class RoleEdits(
    private val cards: CharacterCardRepository, private val overrides: RaPlanARepository,
    private val words: WordLibraryRepository, private val pool: ReadAloudVoicePoolRepository,
    private val gate: RaBuildGenerationGate,
) {
    private val db = cards.database
    private val dao = db.characterCardDao

    suspend fun preview(book: String, actor: String, type: String, locked: Boolean,
        raw: String? = null, alias: AliasEdit? = null, edit: BaseEdit? = null): RolePreview = withContext(Dispatchers.IO) {
        require(type in setOf("核心","路人","特殊") && (raw == null || type != "核心"))
        require(alias == null || raw != null)
        require(edit == null || alias == null && (raw == null || RoleWords.clean(raw) == edit.values["name"]))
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
                val draft = edit?.takeIf { card.internalId == actor }
                val name = draft?.values?.get("name") ?: card.displayName
                val source = alias?.takeIf { card.internalId == actor }
                val main = key == null || source == null && matches(name)
                if (source == null && !main && RaJsonCodec.decode<List<String>>(card.aliasesJson).none(::matches)) return@mapNotNull null
                val doc = requireNotNull(cards.decode(card.cardDocumentJson)) { "${card.cardId} 人物档案无法读取" }
                if (source != null) {
                    check(card.cardRevision == source.revision && doc.base.aliases.any { it.value.trim() == source.original }) {
                        "别名已变化，请重新选择"
                    }
                    val newKey = CardAliasProjection.normalize(requireNotNull(word))
                    require(newKey != CardAliasProjection.normalize(name)) { "别名不能与主名相同" }
                    require(doc.base.aliases.none { it.value.trim() != source.original && CardAliasProjection.normalize(it.value) == newKey }) {
                        "别名已存在"
                    }
                }
                val user = fields[card.internalId].orEmpty().sortedBy { it.id }
                val manual = user.firstOrNull { !it.deleted && it.fieldKey == "roleType" }
                if (draft != null) {
                    check(card.cardRevision == draft.revision && draft.original == doc.base &&
                        user.filter { it.locked && !it.deleted && it.fieldKey in BaseEdit.keys }.map { it.fieldKey }.toSet() == draft.initialLocks) {
                        "档案已更新，请重新打开基础信息"
                    }
                }
                val explicit = draft?.takeIf { "roleType" in it.changed }?.values?.get("roleType")
                val manualType = explicit ?: manual?.value
                val proposed = draft?.project(doc) ?: doc
                val updated = when {
                    !main -> doc.copy(base = doc.base.copy(aliases = doc.base.aliases.filterNot {
                        it.value.trim() == source?.original || matches(it.value)
                    }))
                    draft == null -> doc.classified(next, if (key == null) type else manualType, null)
                    key != null || explicit != null || "name" in draft.changed -> proposed.classified(next, manualType, null)
                    else -> proposed
                }
                val hidden = (doc.base.aliases - updated.base.aliases.toSet()).map { it.value }
                val conflict = when {
                    key != null && main && manualType != null && manualType != type -> "人工类型已保护，请先单独修改"
                    user.any { field -> field.locked && !field.deleted && field.fieldKey.startsWith("alias:") &&
                        hidden.any { RoleWords.key(it) == RoleWords.key(field.value) } } -> "别名已锁定，请先单独解除"
                    else -> null
                }
                val voice = voices[card.internalId]
                val redraw = (updated.base.roleType.value != card.roleType || updated.base.gender.value != card.gender ||
                    updated.base.age.value != card.ageBand) && voice != null && !voice.locked &&
                    voice.voiceMode == "pool" && voice.source.startsWith("auto") && voice.voiceTag.isNotBlank() &&
                    voice.voiceFromCardId == null && doc.voiceFrom == null && card.internalId !in borrowed &&
                    user.none { it.fieldKey == "voice" && !it.deleted }
                val choices = if (!redraw) emptyList() else CardVoiceMapping.fallbackPools(updated.base.roleType.value, updated.base.gender.value, updated.base.age.value)
                    .firstNotNullOfOrNull { (role,prefix) -> groups[role].orEmpty().flatMap { it.tags }.distinct()
                        .filter { it.startsWith(prefix) }.mapNotNull { tag -> entries[tag]?.let { tag to it.first } }
                        .takeIf { it.isNotEmpty() } }.orEmpty()
                RoleImpact(card,voice,user,updated,main,hidden,conflict,redraw,choices)
            }
        }
        require(rows.any { it.id == actor && it.nameMatch == (alias == null) }) { "当前卡已变化，请重新选择" }
        RolePreview(book,actor,type,locked,word,alias,rules.revision,known,generation,rows.toImmutableList(), edit)
    }

    suspend fun apply(plan: RolePreview, selected: Set<String>, redraw: Set<String>): Int = withContext(Dispatchers.IO) {
        val chosen = plan.rows.filter { it.id in selected }
        val protected = plan.word != null && plan.current.conflict != null
        require(!protected || plan.canStoreOnly) { "存在冲突，未保存修改或词库" }
        require((protected || plan.actor in selected) && chosen.size == selected.size && chosen.none { it.conflict != null }) {
            "请先解决人工覆盖冲突"
        }
        require(redraw.all { id -> chosen.any { it.id == id && it.canRedraw && it.choices.isNotEmpty() } }) { "声线不可重抽" }
        val current = preview(plan.book,plan.actor,plan.type,plan.locked,plan.word,plan.alias,plan.edit)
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
                val draft = plan.edit?.takeIf { id == plan.actor }
                if (draft != null) {
                    for (key in draft.changed) overrides.applyUserOverride(book, id, key, draft.values.getValue(key),
                        deleted = false, locked = key in draft.locks, reason = "整表编辑基础信息")
                } else if (plan.word == null) {
                    overrides.applyUserOverride(book,id,"roleType",plan.type,false,plan.locked,"修改角色类型")
                }
                if (row.nameMatch && plan.word != null) check(rules.decide(doc.base.name.value,card.roleType).type == row.role)
                for (name in row.hidden) overrides.setOverride(book,id,"alias:${CardAliasProjection.normalize(name)}",name,true,true,"word")
                cards.saveProjection(card,doc)
                if (row.canRedraw) {
                    val old = requireNotNull(row.voice)
                    val next = if (id !in redraw) old.copy(source = "user-keep") else {
                        val (tag,entry) = row.choices.minBy { usage[it.first] ?: 0 }
                        usage[old.voiceTag] = (usage[old.voiceTag] ?: 1) - 1
                        usage[tag] = (usage[tag] ?: 0) + 1
                        val changed = tag != old.voiceTag || entry != old.voiceEntryId
                        old.copy(voiceTag=tag,voiceEntryId=entry,castingRoleType=row.role,castingGender=doc.base.gender.value,
                            castingAge=doc.base.age.value,voiceRevision=old.voiceRevision + if (changed) 1L else 0L,source="auto-redraw")
                    }
                    dao.upsertVoice(next.copy(updatedAt=System.currentTimeMillis()))
                }
                cards.recordChange(book,id,card.lastChapter,if (plan.word == null) "FIELD" else "WORD_LIBRARY",
                    "${draft?.summary?.takeIf { it.isNotEmpty() }?.plus(" · ").orEmpty()}${plan.word?.let { "加入词库：$it · " }.orEmpty()}${row.summary} · ${if (id in redraw) "重抽" else "保留"}")
            }
            check(gate.isCurrent(book,plan.generation)) { "书籍已变化" }
        }
    }
}
