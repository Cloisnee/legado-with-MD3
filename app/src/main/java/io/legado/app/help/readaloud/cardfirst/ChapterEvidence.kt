package io.legado.app.help.readaloud.cardfirst

import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.cards.*
import org.json.JSONArray

/** Resolve the two independent proofs: attributed S1 presence and a published, fully mapped utterance. */
internal object ChapterEvidence {
    private val vague = setOf("他们", "她们", "有人", "众人", "大家", "对方", "此人", "一些人", "人群", "那人")
    private val speak = listOf("道", "说", "问", "答", "喊", "叫", "喝", "开口", "出声", "低语", "斥")
    private val emptyReasons = vague + setOf("他","她","它","我","你","本章","出现","出现了","出场","提及","见原文","根据原文","根据上下文","同上","在场","无","未知","原文","无变化","有出场","被提及","null")
    fun specific(reason: String): Boolean {
        val key = CardDesign.key(reason).removePrefix("本章")
        return key.isNotBlank() && key !in emptyReasons && !key.startsWith("前情") && !key.startsWith("后续") &&
            !key.startsWith("昨日的") && !CardExtractionContract.isAbsentChapterText(key) &&
            !Regex("(?:正式|临时)编号[0-9]+").matches(key)
    }
    fun selected(entries: List<ChapterPresence>) = entries.sortedWith(compareByDescending<ChapterPresence> { it.kind == "出场" }
        .thenByDescending { it.source == "S1" }.thenByDescending { it.refs.isNotEmpty() }).first()
    fun describe(p: ChapterPresence) = "${p.kind} · ${p.reason}" + if (p.refs.isEmpty()) "（未定位切片）" else ""
    internal fun inferred(reason: String) = listOf("推断","推测","默认","常识","无线索","猜测","用户","无依据","不详").any(reason::contains)
    private fun root(value: String): String {
        val valueName = CardTextUtils.baseName(value).substringBefore('(')
        return if (CardTextUtils.isGeneric(valueName)) CardTextUtils.genericBaseName(valueName) else valueName
    }

    fun verify(input: ValidatedExtraction, slices: List<ChapterSlice>, history: List<CardHistoryView>): ValidatedExtraction {
        val rows = slices.associateBy { it.sliceNo }
        val (revisions, fresh) = input.extraction
        val updates = revisions.associateBy { it.id }
        val names = history.associate { old ->
            val update = updates[old.cardId]?.baseUpdates
            old.cardId to (listOfNotNull(update?.name?.value, old.displayName) + old.aliases +
                update?.addAliases.orEmpty().map { it.value })
        } + fresh.associate { it.tempId to listOfNotNull(it.base.name.value, it.base.alias?.value) }
        val owners = names.flatMap { (id, values) -> values.map { root(it) to id } }.distinct().groupBy({it.first}, {it.second})
        val labels = names.mapValues { (_, values) -> CardTextUtils.baseName(values.first()).substringAfter('(', "").substringBefore(')') }
        val claimed = fresh.flatMap { it.appearanceEv.flatMap { e -> e.slices }.distinct() }.groupingBy { it }.eachCount()
        fun terms(id: String) = names[id].orEmpty().map(::root).filter { it.length > 1 && it !in vague }
        fun direct(id: String, text: String) = terms(id).any { term ->
            term in text && owners.keys.none { it != term && term in it && it in text && term !in text.replace(it, "") } &&
                !(CardTextUtils.isGeneric(term) && ("${term}们" in text || "一群$term" in text))
        }
        // Lexical anchors, not a test for verbatim prose. A relationship or distinguishing feature
        // can connect the cited action to the speaker even when their display name is absent.
        val kin = listOf("妹妹","哥哥","姐姐","弟弟","母亲","父亲","儿子","女儿","丈夫","妻子")
        fun anchors(text: String) = text.windowed(2).filter { it.all(Char::isLetterOrDigit) }.toSet()
        val ages = history.associate { it.cardId to it.ageBand } + fresh.associate { it.tempId to it.base.age.value }
        val stagesLinked = fresh.associate { it.tempId to it.linkedCards.map { link -> link.id }.toSet() }
        fun distinguish(id: String, reason: String): Boolean {
            val rivals = terms(id).flatMap { owners[it].orEmpty() }.distinct().minus(id)
            if (rivals.isEmpty() || terms(id).any { owners[it]?.size == 1 && it in reason }) return true
            val age = ages[id].orEmpty()
            if (age.isNotEmpty() && age in reason && rivals.all { rival ->
                    val prior = ages[rival].orEmpty()
                    prior.isNotEmpty() && prior != age &&
                        (rival in stagesLinked[id].orEmpty() || id in stagesLinked[rival].orEmpty())
                }) return true
            val stage = labels[id].orEmpty()
            if (rivals.all { labels[it] != stage }) return true
            val facts = history.firstOrNull { it.cardId == id }?.document?.details?.identity.orEmpty()
            return facts.any { fact -> fact.value in reason && history.none { other -> other.cardId in rivals &&
                other.document.details.identity.any { it.value == fact.value } } }
        }
        var dropped = 0
        data class ProofHint(val value: String, val reason: String, val slices: List<Int>)
        fun independentlySupportedHints(id: String, hints: List<ProofHint>): List<Int> = hints
            .filter { it.value.isNotBlank() && specific(it.reason) && !inferred(it.reason) }
            .flatMap { hint -> hint.slices.distinct().filter { no ->
                val text = rows[no]?.text.orEmpty()
                text.isNotBlank() && direct(id, text) && hint.value in text
            } }.distinct()

        fun prove(id: String, entries: List<AppearanceEvidence>, hints: List<ProofHint>, anonymous: Boolean = false): List<AppearanceEvidence> {
            val verified = entries.mapNotNull { ev ->
                val reason = ev.reason
                if (!specific(reason) || !distinguish(id, reason) || terms(id).any { CardDesign.key(reason).removePrefix(it) in emptyReasons || reason == it }) return@mapNotNull null
                val refs = ev.slices.mapNotNull(rows::get).filter { it.text.isNotBlank() }
                val own = terms(id).flatMap(::anchors).toSet()
                val clue = anchors(reason).minus(setOf("本章","切片","原文","出场","提及"))
                val located = refs.filter { row ->
                    val text = row.text
                    val words = anchors(text)
                    val explicitOther = names.keys.any { it != id && direct(it,text) }
                    val relationship = kin.any { it in text && it in reason }
                    val descriptive = words.any { it in own && it in clue } && terms(id).any { term ->
                        term !in text && !CardTextUtils.isGeneric(term) && anchors(term).any { it in words } }
                    direct(id,text) || relationship || (!explicitOther && descriptive) ||
                        (anonymous && row.dialogue && claimed[row.sliceNo] == 1 && slices.count { it.text == text } == 1)
                }.mapTo(mutableSetOf()) { it.sliceNo }
                // Only extend across the explicitly supplied adjacent chain; never borrow the
                // next chapter, a gap, or an unrelated person's action.
                var changed: Boolean
                do {
                    changed = false
                    for (row in refs) {
                        val n = row.sliceNo
                        if (n in located || (n-1 !in located && n+1 !in located)) continue
                        if (names.keys.any { it != id && direct(it,row.text) } && !direct(id,row.text)) continue
                        if (row.dialogue || row.text.endsWith('：') || anchors(row.text).any(clue::contains) ||
                            (n-1 in located && row.text.first() in "他她它")) changed = located.add(n) || changed
                    }
                } while (changed)
                if (located.isEmpty() && !direct(id,reason) && kin.none(reason::contains) &&
                    (names.keys.any { it != id && direct(it,reason) } || refs.any { reason in it.text })) return@mapNotNull null
                ev.copy(slices = ev.slices.filter { it in located })
            }.distinct()
            dropped += entries.size - verified.size
            if (verified.isNotEmpty()) return verified
            return independentlySupportedHints(id, hints).mapNotNull { no ->
                val text = rows[no]?.text ?: return@mapNotNull null
                if (!distinguish(id,text)) return@mapNotNull null
                val speaking = speak.any(text::contains) && rows[no + 1]?.dialogue == true
                val who = names.getValue(id).first()
                AppearanceEvidence(if (speaking) "出场" else "提及", listOf(no),
                    if (speaking) "$who 的发言引导语连接下一片对白" else "第${no}片明确点名$who")
            }.take(1)
        }
        val valid = revisions.mapNotNull { item ->
            val update = item.baseUpdates
            val hints = listOfNotNull(update?.name?.let { ProofHint(it.value, it.reason, it.ev) }) +
                update?.addAliases.orEmpty().map { ProofHint(it.value, it.reason, it.ev) } +
                item.detailUpdates.fields().values.flatten().map { ProofHint(it.value, it.reason, it.ev) } +
                listOfNotNull(item.event?.takeUnless { CardExtractionContract.isAbsentChapterText(it.text) }
                    ?.let { ProofHint(it.text, "本章明确事件依据", it.ev) })
            val ev = prove(item.id, item.appearanceEv, hints)
            if (ev.isEmpty()) { dropped++; return@mapNotNull null }
            val verified = ev.flatMap { it.slices }.toSet()
            fun supported(numbers: List<Int>) = numbers.any { it in verified || rows[it]?.text?.let { t -> direct(item.id, t) } == true }
            fun confirmed(f: ExtractionFact) = !inferred(f.reason) && supported(f.ev)
            val details = item.detailUpdates
            // Removal is an explicit correction; it needs no positive slice proof, only a valid reason.
            fun supportedItems(items: List<FactUpdate>) = items.filter {
                (it.action == "remove" || supported(it.ev)) && !inferred(it.reason)
            }
            item.copy(appearanceEv = ev,
                baseUpdates = update?.copy(
                    age = update.age?.takeIf(::confirmed), gender = update.gender?.takeIf(::confirmed),
                    bodyForm = update.bodyForm?.takeIf(::confirmed), roleType = update.roleType?.takeIf(::confirmed),
                    name = update.name?.takeIf { supported(it.ev) && it.ev.any { n -> root(it.value) in rows[n]?.text.orEmpty() } },
                    addAliases = update.addAliases.filter(::confirmed), removeAliases = update.removeAliases.filter(::confirmed),
                )?.takeUnless { it == BaseUpdates() },
                detailUpdates = DetailUpdates(supportedItems(details.identity), supportedItems(details.faction),
                    supportedItems(details.ability), supportedItems(details.appearance), supportedItems(details.personality),
                    supportedItems(details.speech), supportedItems(details.behavior)),
                mergeInto = item.mergeInto?.takeIf { supported(it.ev) },
                portraitDesign = item.portraitDesign?.takeIf { supportedItems(details.appearance).isNotEmpty() },
                event = item.event?.takeIf { supported(it.ev) && !CardExtractionContract.isAbsentChapterText(it.text) },
                summary = item.summary?.takeIf { supported(it.ev) && staticSummary(it.text, names[item.id].orEmpty()) },
            )
        }
        val added = fresh.mapNotNull { item ->
            val hints = listOf(ProofHint(item.base.name.value, item.base.name.reason, item.base.name.ev)) +
                listOfNotNull(item.base.alias?.let { ProofHint(it.value, it.reason, it.ev) }) +
                item.details.fields().values.flatten().map { ProofHint(it.value, it.reason, it.ev) } +
                listOfNotNull(item.event.takeUnless { CardExtractionContract.isAbsentChapterText(it.text) }
                    ?.let { ProofHint(it.text, "本章明确事件依据", it.ev) })
            val ev = prove(item.tempId, item.appearanceEv, hints,
                item.base.roleType.value == "路人" && CardTextUtils.isGeneric(item.base.name.value))
            if (ev.isEmpty()) { dropped++; return@mapNotNull null }
            fun checked(f: ExtractionFact) = f.copy(ev = f.ev.filter { no -> !inferred(f.reason) &&
                rows[no]?.text?.let { direct(item.tempId,it) || ev.any { entry -> no in entry.slices } } == true })
            item.copy(appearanceEv = ev,
                base = item.base.copy(gender = checked(item.base.gender), age = checked(item.base.age)),
                details = item.details.copy(appearance = item.details.appearance.map(::checked), personality = item.details.personality.map(::checked)),
                summary = item.summary.takeIf { staticSummary(it.text, names[item.tempId].orEmpty()) && it.ev.isNotEmpty() }
                    ?: ExtractionText(item.base.name.value, item.base.name.ev),
                event = item.event.takeIf { it.ev.isNotEmpty() && !CardExtractionContract.isAbsentChapterText(it.text) } ?: ExtractionText())
        }
        val allowed = history.map { it.cardId }.toSet() + added.map { it.tempId }
        return input.copy(extraction = CardExtraction(valid, added.map { card ->
            card.copy(voiceFrom = card.voiceFrom?.takeIf { it in allowed }, linkedCards = card.linkedCards.filter { it.id in allowed })
        }), blankFactsDropped = input.blankFactsDropped + dropped)
    }

    fun staticSummary(text: String, names: List<String>): Boolean {
        if (text.isBlank() || CardExtractionContract.isAbsentChapterText(text)) return false
        val prose = names.filter { it.length > 1 }.fold(text) { rest, name -> rest.replace(name, "") }
        return listOf("本章", "本回", "这一章", "本节", "这章", "本段").none(prose::contains)
    }

    fun utterance(segment: RaSegmentEntity, slices: Map<Int, ChapterSlice>): List<Int> {
        if (segment.roleType != SpeechRoleType.Character.storageValue || segment.characterId.isNullOrBlank() ||
            segment.text.isBlank() || segment.surfaceName == "未指定角色") return emptyList()
        val raw = runCatching { JSONArray(segment.sliceNosJson) }.getOrNull() ?: return emptyList()
        if (raw.length() !in 1..slices.size) return emptyList()
        val ids = List(raw.length()) { raw.opt(it) as? Int ?: return emptyList() }
        if (ids.first() != segment.sliceNoStart || ids.last() != segment.sliceNoEnd || ids.zipWithNext().any { it.second != it.first + 1 }) return emptyList()
        val parts = ids.map { slices[it] ?: return emptyList() }
        if (parts.any { it.paragraphIndex != segment.paragraphIndex } || parts.first().start != segment.start ||
            parts.last().end != segment.end || parts.joinToString("") { it.text } != segment.text) return emptyList()
        return ids
    }
}
