package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.BaseUpdates
import io.legado.app.domain.model.readaloud.cards.CardExtraction
import io.legado.app.domain.model.readaloud.cards.CardIds
import io.legado.app.domain.model.readaloud.cards.CardMerge
import io.legado.app.domain.model.readaloud.cards.CardRevision
import io.legado.app.domain.model.readaloud.cards.DetailUpdates
import io.legado.app.domain.model.readaloud.cards.FactUpdate
import io.legado.app.domain.model.readaloud.cards.ExtractionBase
import io.legado.app.domain.model.readaloud.cards.ExtractionDetails
import io.legado.app.domain.model.readaloud.cards.ExtractionFact
import io.legado.app.domain.model.readaloud.cards.ExtractionLink
import io.legado.app.domain.model.readaloud.cards.ExtractionRelation
import io.legado.app.domain.model.readaloud.cards.ExtractionText
import io.legado.app.domain.model.readaloud.cards.NewCard
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * S1 真·轻校验：
 * - 硬拒：重复 JSON 键、重复临时号、非法枚举、空必填事实、ev 越界、题外 ID、自环/复制环/合并环；
 * - 宽松：9～20 码点细节接收、省略空数组/alias/voiceFrom 自动补默认、event/summary 多余 reason 静默忽略；
 * - 不做 A/B/C/D、置信度、type/subKind、正文动词或全文匹配。
 */
data class ValidatedExtraction(
    val extraction: CardExtraction,
    val aliasDropped: Int = 0,
    val blankFactsDropped: Int = 0,
)

object CardExtractionContract {

    private val ROLE_TYPES = setOf("核心", "路人", "特殊")
    private val GENDERS = setOf("男", "女")
    private val AGES = setOf("幼年", "少年", "青年", "中年", "老年")
    private val UPDATE_ACTIONS = setOf("add", "update", "remove")

    fun decode(
        raw: String,
        sliceCount: Int,
        historyIds: Collection<String>,
    ): ValidatedExtraction {
        val json = CardContractJson.decodeStrict(raw)
        val parsed = try {
            CardJson.decodeFromString<CardExtraction>(json)
        } catch (e: SerializationException) {
            throw CardContractException("$", "字段类型/必填项非法：${e.message}")
        }
        val tempIds = LinkedHashSet<String>()
        parsed.newCards.forEachIndexed { index, card ->
            val path = "newCards[$index].tempId"
            if (!CardIds.isTemporary(card.tempId)) {
                throw CardContractException(path, "非法临时编号：${card.tempId}")
            }
            if (!tempIds.add(card.tempId)) {
                throw CardContractException(path, "重复临时编号：${card.tempId}")
            }
        }
        val history = historyIds.toSet()
        val allowed = history + tempIds
        val counters = intArrayOf(0, 0)

        val newCards = parsed.newCards.mapIndexed { index, card ->
            sanitizeNewCard(card, index, sliceCount, allowed, counters)
        }
        val revisionIds = HashSet<String>()
        val revisions = parsed.revisions.mapIndexed { index, revision ->
            val path = "revisions[$index].id"
            if (!CardIds.isOfficial(revision.id)) {
                throw CardContractException(path, "非法正式编号：${revision.id}")
            }
            if (revision.id !in history) {
                throw CardContractException(path, "${revision.id} 不在本次 historyCards 顶层列表中，请从 revisions 移除并改写入 newCards（使用临时编号交阶段2比对）")
            }
            if (!revisionIds.add(revision.id)) {
                throw CardContractException(path, "重复修订：${revision.id}")
            }
            sanitizeRevision(revision, index, sliceCount, allowed)
        }

        verifyMergeCycles(revisions)
        verifyVoiceCycles(newCards, revisions)

        return ValidatedExtraction(
            extraction = CardExtraction(revisions = revisions, newCards = newCards),
            aliasDropped = counters[0],
            blankFactsDropped = counters[1],
        )
    }

    fun encode(extraction: CardExtraction): String =
        CardJson.encodeToString(CardExtraction.serializer(), extraction)

    fun empty(): CardExtraction = CardExtraction()

    // ---------------- 新卡 ----------------

    private fun sanitizeNewCard(
        card: NewCard,
        index: Int,
        sliceCount: Int,
        allowed: Set<String>,
        counters: IntArray,
    ): NewCard {
        val path = "newCards[$index]"
        val base = card.base
        val name = sanitizeFact(base.name, "$path.base.name", sliceCount, short = false)
        val roleType = sanitizeEnumFact(base.roleType, "$path.base.roleType", ROLE_TYPES, sliceCount)
        val gender = sanitizeEnumFact(base.gender, "$path.base.gender", GENDERS, sliceCount)
        val age = sanitizeEnumFact(base.age, "$path.base.age", AGES, sliceCount)
        val alias = base.alias?.let { raw ->
            val aliasPath = "$path.base.alias"
            val cleaned = raw.value.trim()
            if (cleaned.isEmpty() || cleaned == "无" || roleType.value == "路人" || cleaned == name.value) {
                counters[0]++
                null
            } else {
                CardContractJson.requireShort(cleaned, "$aliasPath.value")
                CardContractJson.requireNonBlank(raw.reason, "$aliasPath.reason")
                raw.copy(
                    value = cleaned,
                    reason = raw.reason.trim(),
                    ev = CardContractJson.ev(raw.ev, sliceCount, "$aliasPath.ev"),
                )
            }
        }
        val relations = sanitizeRelations(card.relations, "$path.relations", sliceCount, allowed)
        val doubts = sanitizeFacts(card.doubts, "$path.doubts", sliceCount, counters, short = false)
        val event = sanitizeText(card.event, "$path.event", sliceCount)
        val summary = sanitizeText(card.summary, "$path.summary", sliceCount)
        val linked = sanitizeLinks(card.linkedCards, "$path.linkedCards", sliceCount, allowed, card.tempId)
        val voiceFrom = card.voiceFrom?.also {
            if (it !in allowed || it == card.tempId) {
                throw CardContractException("$path.voiceFrom", "非法借声来源：$it")
            }
        }
        return card.copy(
            base = ExtractionBase(name = name, roleType = roleType, gender = gender, age = age, alias = alias),
            details = sanitizeDetails(card.details, "$path.details", sliceCount, counters),
            relations = relations,
            event = event,
            doubts = doubts,
            summary = summary,
            linkedCards = linked,
            voiceFrom = voiceFrom,
        )
    }

    // ---------------- 修订 ----------------

    private fun sanitizeRevision(
        revision: CardRevision,
        index: Int,
        sliceCount: Int,
        allowed: Set<String>,
    ): CardRevision {
        val path = "revisions[$index]"
        val updates = revision.baseUpdates?.let { raw ->
            val updatePath = "$path.baseUpdates"
            BaseUpdates(
                name = raw.name?.let { sanitizeFact(it, "$updatePath.name", sliceCount, short = false) },
                roleType = raw.roleType?.let { sanitizeEnumFact(it, "$updatePath.roleType", ROLE_TYPES, sliceCount) },
                gender = raw.gender?.let { sanitizeEnumFact(it, "$updatePath.gender", GENDERS, sliceCount) },
                age = raw.age?.let { sanitizeEnumFact(it, "$updatePath.age", AGES, sliceCount) },
                addAliases = raw.addAliases.mapIndexed { i, fact ->
                    val cleaned = sanitizeFact(fact, "$updatePath.addAliases[$i]", sliceCount, short = true)
                    if (cleaned.value == revision.id) {
                        throw CardContractException("$updatePath.addAliases[$i].value", "别名不能等于主名")
                    }
                    cleaned
                },
                removeAliases = raw.removeAliases.mapIndexed { i, fact ->
                    sanitizeFact(fact, "$updatePath.removeAliases[$i]", sliceCount, short = true)
                },
            )
        }
        val detailUpdates = sanitizeDetailUpdates(revision.detailUpdates, "$path.detailUpdates", sliceCount)
        val relationAdds = sanitizeRelations(revision.relationAdds, "$path.relationAdds", sliceCount, allowed)
        val relationRemoves = sanitizeRelations(revision.relationRemoves, "$path.relationRemoves", sliceCount, allowed)
        val doubtUpdates = revision.doubtUpdates.mapIndexed { i, update ->
            sanitizeFactUpdate(update, "$path.doubtUpdates[$i]", sliceCount, short = false)
        }
        val linkedAdds = sanitizeLinks(revision.linkedCardAdds, "$path.linkedCardAdds", sliceCount, allowed, revision.id)
        val linkedRemoves = sanitizeLinks(
            revision.linkedCardRemoves, "$path.linkedCardRemoves", sliceCount, allowed, revision.id,
            requireLabel = false,
        )
        val mergeInto = revision.mergeInto?.let { merge ->
            val mergePath = "$path.mergeInto"
            val target = merge.id
            if (!CardIds.isOfficial(target) || target !in allowed) {
                throw CardContractException("$mergePath.id", "合并目标必须是本次 historyCards 中的正式编号：$target")
            }
            if (target == revision.id) {
                throw CardContractException("$mergePath.id", "不能自合并")
            }
            CardContractJson.requireNonBlank(merge.reason, "$mergePath.reason")
            CardMerge(
                id = target,
                reason = merge.reason.trim(),
                ev = CardContractJson.ev(merge.ev, sliceCount, "$mergePath.ev"),
            )
        }
        val voiceFrom = when (val element: JsonElement? = revision.voiceFrom) {
            null -> null
            JsonNull -> JsonNull
            is JsonPrimitive -> {
                if (!element.isString) {
                    throw CardContractException("$path.voiceFrom", "必须是正式编号字符串或 null")
                }
                val id = element.content
                if (id !in allowed || id == revision.id) {
                    throw CardContractException("$path.voiceFrom", "非法借声来源：$id")
                }
                element
            }
            else -> throw CardContractException("$path.voiceFrom", "必须是正式编号字符串或 null")
        }
        val event = revision.event?.let { sanitizeText(it, "$path.event", sliceCount) }
        val summary = revision.summary?.let { sanitizeText(it, "$path.summary", sliceCount) }
        return revision.copy(
            baseUpdates = updates,
            detailUpdates = detailUpdates,
            relationAdds = relationAdds,
            relationRemoves = relationRemoves,
            event = event,
            summary = summary,
            doubtUpdates = doubtUpdates,
            linkedCardAdds = linkedAdds,
            linkedCardRemoves = linkedRemoves,
            voiceFrom = voiceFrom,
            mergeInto = mergeInto,
        )
    }

    private fun sanitizeDetailUpdates(raw: DetailUpdates, path: String, sliceCount: Int): DetailUpdates {
        val cleaned = raw.fields().mapValues { (field, updates) ->
            updates.mapIndexed { index, update ->
                sanitizeFactUpdate(update, "$path.$field[$index]", sliceCount, short = true)
            }
        }
        return DetailUpdates(
            identity = cleaned["identity"].orEmpty(), faction = cleaned["faction"].orEmpty(),
            ability = cleaned["ability"].orEmpty(), appearance = cleaned["appearance"].orEmpty(),
            personality = cleaned["personality"].orEmpty(), speech = cleaned["speech"].orEmpty(),
            behavior = cleaned["behavior"].orEmpty(),
        )
    }

    private fun sanitizeFactUpdate(update: FactUpdate, path: String, sliceCount: Int, short: Boolean): FactUpdate {
        if (update.action !in UPDATE_ACTIONS) {
            throw CardContractException("$path.action", "非法动作：${update.action}；合法动作：add / update / remove")
        }
        val target = update.target.trim()
        val value = update.value.trim()
        CardContractJson.requireNonBlank(update.reason, "$path.reason")
        when (update.action) {
            "add" -> {
                if (value.isEmpty() || value == "无") throw CardContractException("$path.value", "add 的 value 不能为空或无")
                if (short) CardContractJson.requireShort(value, "$path.value")
            }
            "update" -> {
                CardContractJson.requireNonBlank(target, "$path.target")
                if (value.isEmpty() || value == "无") throw CardContractException("$path.value", "update 的 value 不能为空或无")
                if (short) CardContractJson.requireShort(value, "$path.value")
            }
            "remove" -> CardContractJson.requireNonBlank(target, "$path.target")
        }
        return update.copy(
            target = if (update.action == "add") "" else target,
            value = if (update.action == "remove") "" else value,
            reason = update.reason.trim(),
            ev = CardContractJson.ev(update.ev, sliceCount, "$path.ev"),
        )
    }

    // ---------------- 基础校验件 ----------------

    private fun sanitizeFact(raw: ExtractionFact, path: String, sliceCount: Int, short: Boolean): ExtractionFact {
        val value = raw.value.trim()
        if (value.isEmpty() || value == "无") throw CardContractException("$path.value", "不能为空或无")
        if (short) CardContractJson.requireShort(value, "$path.value")
        CardContractJson.requireNonBlank(raw.reason, "$path.reason")
        return raw.copy(
            value = value,
            reason = raw.reason.trim(),
            ev = CardContractJson.ev(raw.ev, sliceCount, "$path.ev"),
        )
    }

    private fun sanitizeEnumFact(raw: ExtractionFact, path: String, allowed: Set<String>, sliceCount: Int): ExtractionFact {
        val fact = sanitizeFact(raw, path, sliceCount, short = false)
        if (fact.value !in allowed) {
            throw CardContractException("$path.value", "非法枚举：${fact.value}（允许 ${allowed.joinToString("/")}）")
        }
        return fact
    }

    private fun sanitizeText(raw: ExtractionText, path: String, sliceCount: Int): ExtractionText {
        CardContractJson.requireNonBlank(raw.text, "$path.text")
        return raw.copy(
            text = raw.text.trim(),
            ev = CardContractJson.ev(raw.ev, sliceCount, "$path.ev"),
        )
    }

    private fun sanitizeFacts(
        facts: List<ExtractionFact>,
        path: String,
        sliceCount: Int,
        counters: IntArray,
        short: Boolean,
    ): List<ExtractionFact> {
        val out = ArrayList<ExtractionFact>(facts.size)
        val seen = HashSet<String>()
        facts.forEachIndexed { index, fact ->
            val value = fact.value.trim()
            if (value.isEmpty() || value == "无") {
                counters[1]++
                return@forEachIndexed
            }
            val cleaned = sanitizeFact(fact, "$path[$index]", sliceCount, short)
            if (seen.add(cleaned.value)) out.add(cleaned)
        }
        return out
    }

    private fun sanitizeDetails(
        details: ExtractionDetails,
        path: String,
        sliceCount: Int,
        counters: IntArray,
    ): ExtractionDetails {
        val out = LinkedHashMap<String, List<ExtractionFact>>()
        details.fields().forEach { (key, facts) ->
            out[key] = sanitizeFacts(facts, "$path.$key", sliceCount, counters, short = true)
        }
        return ExtractionDetails(
            identity = out["identity"].orEmpty(),
            faction = out["faction"].orEmpty(),
            ability = out["ability"].orEmpty(),
            appearance = out["appearance"].orEmpty(),
            personality = out["personality"].orEmpty(),
            speech = out["speech"].orEmpty(),
            behavior = out["behavior"].orEmpty(),
        )
    }

    private fun sanitizeRelations(
        relations: List<ExtractionRelation>,
        path: String,
        sliceCount: Int,
        allowed: Set<String>,
    ): List<ExtractionRelation> {
        val out = ArrayList<ExtractionRelation>(relations.size)
        relations.forEachIndexed { index, relation ->
            val relationPath = "$path[$index]"
            val targetName = relation.targetName.trim()
            val relationText = relation.relation.trim()
            CardContractJson.requireNonBlank(targetName, "$relationPath.targetName")
            CardContractJson.requireNonBlank(relationText, "$relationPath.relation")
            CardContractJson.requireShort(relationText, "$relationPath.relation")
            CardContractJson.requireNonBlank(relation.reason, "$relationPath.reason")
            relation.targetId?.let { id ->
                if (id !in allowed) {
                    throw CardContractException("$relationPath.targetId", "题外关系目标：$id")
                }
            }
            out.add(
                relation.copy(
                    targetId = relation.targetId,
                    targetName = targetName,
                    relation = relationText,
                    reason = relation.reason.trim(),
                    ev = CardContractJson.ev(relation.ev, sliceCount, "$relationPath.ev"),
                ),
            )
        }
        return out
    }

    private fun sanitizeLinks(
        links: List<ExtractionLink>,
        path: String,
        sliceCount: Int,
        allowed: Set<String>,
        selfId: String,
        requireLabel: Boolean = true,
    ): List<ExtractionLink> {
        val out = ArrayList<ExtractionLink>(links.size)
        val seen = HashSet<String>()
        links.forEachIndexed { index, link ->
            val linkPath = "$path[$index]"
            if (link.id !in allowed || link.id == selfId) {
                throw CardContractException("$linkPath.id", "非法关联目标：${link.id}")
            }
            if (requireLabel) CardContractJson.requireNonBlank(link.label, "$linkPath.label")
            CardContractJson.requireNonBlank(link.reason, "$linkPath.reason")
            if (seen.add(link.id)) {
                out.add(
                    link.copy(
                        label = link.label.trim(),
                        reason = link.reason.trim(),
                        ev = CardContractJson.ev(link.ev, sliceCount, "$linkPath.ev"),
                    ),
                )
            }
        }
        return out
    }

    // ---------------- 环 ----------------

    private fun verifyMergeCycles(revisions: List<CardRevision>) {
        val edges = revisions.mapNotNull { revision ->
            revision.mergeInto?.let { revision.id to it.id }
        }.toMap()
        edges.forEach { (start, _) ->
            var cursor = start
            val seen = LinkedHashSet<String>()
            while (true) {
                if (!seen.add(cursor)) {
                    throw CardContractException("revisions.mergeInto", "合并环：${seen.joinToString("→")}")
                }
                cursor = edges[cursor] ?: break
            }
        }
    }

    private fun verifyVoiceCycles(newCards: List<NewCard>, revisions: List<CardRevision>) {
        val edges = HashMap<String, String>()
        newCards.forEach { card -> card.voiceFrom?.let { edges[card.tempId] = it } }
        revisions.forEach { revision ->
            val element = revision.voiceFrom
            if (element is JsonPrimitive && element.isString) edges[revision.id] = element.content
        }
        edges.forEach { (start, _) ->
            var cursor = start
            val seen = LinkedHashSet<String>()
            while (true) {
                if (!seen.add(cursor)) {
                    throw CardContractException("voiceFrom", "借声环：${seen.joinToString("→")}")
                }
                cursor = edges[cursor] ?: break
            }
        }
    }
}
