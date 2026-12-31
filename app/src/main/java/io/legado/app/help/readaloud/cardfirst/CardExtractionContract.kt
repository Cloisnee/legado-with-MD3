package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.gateway.RoleWords

import io.legado.app.domain.model.readaloud.cards.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** S1：只硬守身份、合并目标和关系图；可选信息在单条范围内清洗。 */
data class ValidatedExtraction(
    val extraction: CardExtraction,
    val aliasDropped: Int = 0,
    val blankFactsDropped: Int = 0,
    val submitted: Int = extraction.revisions.size + extraction.newCards.size,
    val structurallyValid: Int = extraction.revisions.size + extraction.newCards.size,
)

object CardExtractionContract {

    private val absentChapterPhrases = listOf(
        "未出场", "未出现", "未登场", "未被提及", "未提及", "未在对话中被提及", "未独立活动", "未实际参与剧情",
        "没出场", "没有出场", "没有出现", "没有被提及", "无出场", "无提及", "无相关剧情", "无直接戏份", "无戏份",
        "无新变化", "无变化", "无任何变化", "没有发生任何变化", "没有新变化", "没有变化", "处于静默状态",
    )
    private val substantiveEventPhrases = listOf(
        "提到", "提及", "提起", "谈及", "谈论", "议论", "描述", "讲述", "说起", "回忆", "想起",
        "寻找", "等待", "收到", "发现", "现身", "露面", "到场", "参与", "出席", "返回", "离开",
        "救下", "救出", "救人", "营救", "救治", "说", "问", "答", "行动", "送",
        "写信", "联系", "打电话", "开口", "发声",
    )
    private val negatedEventTail = Regex("(?:未曾|不曾|没有|没|未|无)(?:在[^，。；;]{0,8})?(?:被|实际|独立|直接|任何)?$")

    internal fun isAbsentChapterText(text: String): Boolean {
        val compact = text.filterNot(Char::isWhitespace)
        if (absentChapterPhrases.none(compact::contains)) return false
        // “未被提及”不是提及；有真实事件的混合句不能按缺席整条删除。
        for (phrase in substantiveEventPhrases) {
            var index = compact.indexOf(phrase)
            while (index >= 0) {
                val prefix = compact.substring(maxOf(0, index - 16), index)
                if (!negatedEventTail.containsMatchIn(prefix)) return false
                index = compact.indexOf(phrase, index + phrase.length)
            }
        }
        return true
    }

    private fun isAbsentOnlyRevision(revision: CardRevision): Boolean {
        if (revision.appearanceEv.isNotEmpty()) return false
        if (revision.baseUpdates != null || revision.detailUpdates.totalCount != 0 || revision.relationAdds.isNotEmpty() ||
            revision.relationRemoves.isNotEmpty() || revision.doubtUpdates.isNotEmpty() ||
            revision.linkedCardAdds.isNotEmpty() || revision.linkedCardRemoves.isNotEmpty() ||
            revision.voiceFrom != null || revision.mergeInto != null || !revision.portraitDesign.isNullOrBlank()
        ) return false
        val event = revision.event
        val summary = revision.summary
        if (event == null && summary == null) return false
        return (event == null || event.ev.isEmpty() && isAbsentChapterText(event.text)) &&
            (summary == null || summary.ev.isEmpty() && isAbsentChapterText(summary.text))
    }

    fun decodeChapter(raw: String, slices: List<ChapterSlice>, history: List<CardHistoryView>, words: RoleWords = RoleWords.empty): ValidatedExtraction {
        val result = decode(raw, slices.size, history.map { it.cardId }, history.associate { it.cardId to it.displayName }, words)
        return ChapterEvidence.verify(result, slices, history, words)
    }

    fun decode(
        raw: String,
        sliceCount: Int,
        historyIds: Collection<String>,
        historyNames: Map<String, String> = emptyMap(),
        words: RoleWords = RoleWords.empty,
    ): ValidatedExtraction {
        val json = CardContractJson.decodeStrict(raw)
        var dropped = 0
        val parsed = try {
            CardJson.decodeFromString<CardExtraction>(CardContractJson.cleanEvidence(json, sliceCount) { dropped++ })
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
        val sanitizer = Sanitizer(sliceCount, history + tempIds, words)
        val newCards = parsed.newCards.mapIndexed(sanitizer::newCard)
        val revisionIds = HashSet<String>()
        var structurallyValid = newCards.size
        val revisions = parsed.revisions.mapIndexedNotNull { index, revision ->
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
            val clean = sanitizer.revision(revision, path.removeSuffix(".id"), historyNames[revision.id])
            structurallyValid++
            clean.takeUnless(::isAbsentOnlyRevision)
        }

        verifyMergeCycles(revisions)
        verifyVoiceCycles(newCards, revisions)

        return ValidatedExtraction(
            extraction = CardExtraction(revisions = revisions, newCards = newCards),
            aliasDropped = sanitizer.aliasDropped,
            blankFactsDropped = sanitizer.blankFactsDropped + dropped,
            submitted = parsed.revisions.size + parsed.newCards.size,
            structurallyValid = structurallyValid,
        )
    }

    fun encode(extraction: CardExtraction): String =
        CardJson.encodeToString(CardExtraction.serializer(), extraction)

    private class Sanitizer(private val count: Int, private val allowed: Set<String>, private val words: RoleWords) {
        var aliasDropped = 0
        var blankFactsDropped = 0

        private fun String.present() = isNotBlank() && trim() != "无"
        private fun ExtractionFact.clean(value: String = this.value.trim()) =
            // Exact editor provenance labels are reserved for app-authored facts. An S1 reason is never a lock.
            copy(value = value, reason = reason.trim().let { if (it in CardDesign.manualReasons) "模型推断：$it" else it },
                ev = CardContractJson.ev(ev, count))
        private fun ExtractionText.clean() = copy(text = text.trim(), ev = CardContractJson.ev(ev, count))
        private fun String.enumKey() = trim().lowercase().replace(punctuation, "")
        private fun ExtractionFact.bodyForm() = when {
            listOf("非人形", "非人", "动物", "兽", "灵兽", "妖兽", "宠物", "机械", "器物", "系统", "物体", "植物", "虫", "鸟", "鱼", "光团", "nonhuman")
                    .any { it in value.trim().lowercase() } -> clean("非人形")
            value.enumKey() in setOf("人形", "人类", "人", "human", "人型") -> clean("人形")
            else -> ExtractionFact("人形", "默认人形")
        }
        private fun ExtractionFact?.revisionEnum(normalize: ExtractionFact.() -> ExtractionFact): ExtractionFact? =
            this?.takeIf { it.value.present() }?.normalize()?.takeUnless { it.reason.startsWith("默认") }
        private fun ExtractionFact.gender(): ExtractionFact { return when (value.enumKey()) {
            "女", "女性", "女生", "女子", "女声", "雌", "雌性" -> "女"
            "男", "男性", "男生", "男子", "男声", "雄", "雄性" -> "男"
            else -> return ExtractionFact("男", "默认男")
        }.let { clean(it) } }
        private fun ExtractionFact.age(): ExtractionFact { return when (value.enumKey()) {
            "幼年", "幼", "儿童", "婴儿", "幼儿", "小孩", "女童", "男童" -> "幼年"
            "少", "少年", "少女", "青少", "青少年", "孩童", "学生" -> "少年"
            "中", "中年", "大叔", "阿姨", "中老年" -> "中年"
            "老", "老年", "老人", "老者", "长者", "爷爷", "奶奶" -> "老年"
            "青年", "青", "成年", "年轻人", "青壮年", "成年人" -> "青年"
            else -> return ExtractionFact("青年", "默认青年")
        }.let { clean(it) } }
        private fun ExtractionFact.role(): ExtractionFact { return when (value.enumKey()) {
            "路", "路人", "群众", "龙套", "旁人", "杂兵" -> "路人"
            "特", "特殊", "系统", "ai", "机械", "旁白", "画外音", "旁声" -> "特殊"
            "核心", "主要", "主角", "核" -> "核心"
            else -> return ExtractionFact("核心", "默认核心")
        }.let { clean(it) } }

        private fun facts(items: List<ExtractionFact>) = items.mapNotNull {
            if (it.value.present()) it.clean() else { blankFactsDropped++; null }
        }.distinctBy { it.value }

        private fun updates(items: List<FactUpdate>) = items.mapNotNull { item ->
            val action = when (item.action.trim().lowercase()) {
                "add", "append", "insert" -> "add"
                "update", "modify", "edit", "replace" -> "update"
                "remove", "delete", "del" -> "remove"
                else -> return@mapNotNull null
            }
            if (action != "add" && item.target.isBlank()) return@mapNotNull null
            if (action != "remove" && !item.value.present()) return@mapNotNull null
            item.copy(action = action, target = if (action == "add") "" else item.target.trim(),
                value = if (action == "remove") "" else item.value.trim(), reason = item.reason.trim(),
                ev = CardContractJson.ev(item.ev, count))
        }

        private fun relations(items: List<ExtractionRelation>) = items.mapNotNull {
            if (it.targetName.isBlank() || it.relation.isBlank()) return@mapNotNull null
            it.copy(targetId = it.targetId?.trim()?.takeIf(allowed::contains), targetName = it.targetName.trim(),
                relation = it.relation.trim(), reason = it.reason.trim(), ev = CardContractJson.ev(it.ev, count))
        }

        private fun String?.reference(self: String) = this?.trim()?.takeIf { it != self && it in allowed }
        private fun links(items: List<ExtractionLink>, self: String) = items.mapNotNull {
            val id = it.id.reference(self) ?: return@mapNotNull null
            it.copy(id = id, label = it.label.trim().ifBlank { "关联" }, reason = it.reason.trim(),
                ev = CardContractJson.ev(it.ev, count))
        }.distinctBy { it.id }

        private fun cleanDesign(raw: String?): String? = raw?.trim()
            ?.takeUnless { it.isEmpty() || it == "无" || it.equals("null", true) }
            ?.let { it.substring(0, it.offsetByCodePoints(0, minOf(240, it.codePointCount(0,it.length)))) }

        fun newCard(index: Int, card: NewCard): NewCard {
            val base = card.base
            val name = base.name.clean(RoleWords.clean(base.name.value))
            if (io.legado.app.utils.ChapterLabels.hasPasserbySuffix(name.value)) throw CardContractException("newCards[$index].base.name", "多重章标")
            if (!name.value.present() || name.value in setOf("他","她","它","我","你","待辨")) throw CardContractException("newCards[$index].base.name.value", "不能为空或无")
            val model = base.roleType.role()
            val role = model.copy(value = words.decide(name.value, model.value).type)
            val alias = base.alias?.clean()?.takeIf {
                it.value.present() && !words.banned(it.value) && role.value != "路人" && it.value != name.value && it.value != card.tempId
            }
            if (base.alias != null && alias == null) aliasDropped++
            val details = with(card.details) {
                ExtractionDetails(facts(identity), facts(faction), facts(ability), facts(appearance),
                    facts(personality), facts(speech), facts(behavior))
            }
            val voice = card.voiceFrom.reference(card.tempId)
            return card.copy(
                base = ExtractionBase(name, role, base.gender.gender(), base.age.age(), alias,
                    base.bodyForm?.takeIf { it.value.present() }?.bodyForm() ?: ExtractionFact("人形", "默认人形")), details = details,
                relations = relations(card.relations), doubts = facts(card.doubts), event = card.event.clean(),
                summary = card.summary.clean(), linkedCards = links(card.linkedCards, card.tempId),
                voiceFrom = voice,
                voiceDesign = if (role.value == "核心" && voice == null) cleanDesign(card.voiceDesign).orEmpty() else "",
                portraitDesign = cleanDesign(card.portraitDesign),
            )
        }

        fun revision(item: CardRevision, path: String, oldName: String?): CardRevision {
            val base = item.baseUpdates?.let { raw ->
                val name = raw.name?.takeIf { it.value.present() }?.clean()
                val aliases = facts(raw.addAliases).filterNot { words.banned(it.value) || it.value == item.id || it.value == (name?.value ?: oldName) }
                aliasDropped += raw.addAliases.size - aliases.size
                BaseUpdates(name, raw.roleType.revisionEnum { role() }, raw.gender.revisionEnum { gender() },
                    raw.age.revisionEnum { age() }, aliases, facts(raw.removeAliases),
                    raw.bodyForm.revisionEnum { bodyForm() }).takeUnless { it == BaseUpdates() }
            }
            val details = with(item.detailUpdates) {
                DetailUpdates(updates(identity), updates(faction), updates(ability), updates(appearance),
                    updates(personality), updates(speech), updates(behavior))
            }
            val merge = item.mergeInto?.let {
                if (!CardIds.isOfficial(it.id) || it.id !in allowed || it.id == item.id) {
                    throw CardContractException("$path.mergeInto.id", "合并目标必须是本次 historyCards 中其他正式编号：${it.id}")
                }
                it.copy(reason = it.reason.trim(), ev = CardContractJson.ev(it.ev, count))
            }
            val voice = when (val v = item.voiceFrom) {
                JsonNull -> JsonNull
                is JsonPrimitive -> v.content.reference(item.id)?.let(::JsonPrimitive)
                else -> null
            }
            return item.copy(
                baseUpdates = base, detailUpdates = details, relationAdds = relations(item.relationAdds),
                relationRemoves = relations(item.relationRemoves), doubtUpdates = updates(item.doubtUpdates),
                event = item.event?.takeIf { it.text.isNotBlank() }?.clean(),
                summary = item.summary?.takeIf { it.text.isNotBlank() }?.clean(),
                linkedCardAdds = links(item.linkedCardAdds, item.id), linkedCardRemoves = links(item.linkedCardRemoves, item.id),
                portraitDesign = cleanDesign(item.portraitDesign),
                voiceFrom = voice, mergeInto = merge,
            )
        }
    }

    private val punctuation = Regex("[\\p{P}\\s]")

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
