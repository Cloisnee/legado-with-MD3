package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.gateway.RoleWords

import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.cards.*
import org.json.JSONArray

/** Resolve the two independent proofs: attributed S1 presence and a published, fully mapped utterance. */
internal object ChapterEvidence {
    private val vague = setOf("他们", "她们", "有人", "众人", "大家", "对方", "此人", "一些人", "人群", "那人")
    private val emptyReasons = vague + setOf("他","她","它","我","你","本章","出现","出现了","出场","提及","见原文","根据原文","根据上下文","同上","在场","无","未知","原文","无变化","有出场","有出现","有被提及","出现过","出场过","有登场","登场","登场了","登场过","出场了","有提及","被提及","null")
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

    // An explicit “never did X” cannot erase X when the cited clause directly shows this person doing it.
    // No positive wording, word overlap or correction keyword is required for an ordinary removal.
    private val deniedExperience = Regex("""(?:从未|未曾|不曾|从没|从来没(?:有)?)(\p{L}+)过$""")
    private fun contradictsAction(change: FactUpdate, actor: String, rows: Map<Int, ChapterSlice>): Boolean {
        val beforeTarget = change.reason.substringBeforeLast(change.target, "")
        val action = deniedExperience.find(beforeTarget)?.groupValues?.get(1) ?: return false
        return change.ev.any { no ->
            val predicate = rows.getValue(no).text.substringAfter(actor, "").trimStart()
                .removePrefix("正").removePrefix("在").substringBefore(change.target, "")
            predicate.startsWith(action) && predicate.all { it.isLetter() && it !in "不未没非无" }
        }
    }

    /** The model owns attribution. We verify real row numbers, not literal proximity or synonyms. */
    fun verify(input: ValidatedExtraction, slices: List<ChapterSlice>, history: List<CardHistoryView>, words: RoleWords = RoleWords.empty): ValidatedExtraction {
        val rows = slices.filter { it.sliceNo in 1..slices.size && it.text.isNotBlank() }.associateBy { it.sliceNo }
        val old = history.associateBy { it.cardId }
        fun refs(ev: List<Int>) = ev.filter(rows::containsKey).distinct()
        fun valid(value: String) = value.isNotBlank() && value.trim().lowercase() !in setOf("无", "未知", "null")
        fun concrete(reason: String) = specific(reason) && !inferred(reason)
        var dropped = input.blankFactsDropped
        fun presence(entries: List<AppearanceEvidence>, name: String, historical: Boolean): List<AppearanceEvidence> {
            val subject = CardDesign.key(CardTextUtils.baseName(name))
            val kept = entries.mapNotNull { item ->
                val reason = CardDesign.key(item.reason)
                if (!specific(reason)) return@mapNotNull null
                val numbers = refs(item.slices)
                if (reason == subject && !historical) {
                    // A brief name citation only establishes the new card at rows actually naming it.
                    val named = numbers.filter { subject in CardDesign.key(rows.getValue(it).text) }
                    return@mapNotNull if (named.isEmpty()) null else item.copy(slices = named)
                }
                if (!specific(reason.removePrefix(subject))) return@mapNotNull null
                // A copied, unattributed sentence is not a reason for reviving a historical card.
                if (historical && subject !in reason && numbers.any { rows.getValue(it).text.trim() == item.reason.trim() })
                    return@mapNotNull null
                item.copy(slices = numbers)
            }.distinct()
            dropped += entries.size - kept.size
            return kept
        }
        fun fact(f: ExtractionFact) = f.copy(ev = if (inferred(f.reason)) emptyList() else refs(f.ev))
        fun located(f: ExtractionFact) = fact(f).takeIf { valid(it.value) && specific(it.reason) && it.ev.isNotEmpty() }
        fun facts(items: List<ExtractionFact>) = items.mapNotNull(::located)
        fun updates(items: List<FactUpdate>, actor: String) = items.mapNotNull { change ->
            val clean = change.copy(ev = refs(change.ev))
            if (clean.ev.isEmpty() || !concrete(clean.reason)) return@mapNotNull null
            if (clean.action == "remove") clean.takeIf { valid(it.target) && !contradictsAction(it, actor, rows) }
            else clean.takeIf { valid(it.value) }
        }
        // Missing presence is not permission to reuse a prior chapter. Only a cited, non-destructive
        // detail naming this one existing identity can establish a mention; never a proposed name or merge.
        fun knownNames(person: CardHistoryView) = (person.aliases + person.displayName).map(CardTextUtils::baseName).distinct()
        val nameCounts by lazy { history.flatMap(::knownNames).groupingBy { it }.eachCount() }
        fun mentioned(person: CardHistoryView, details: DetailUpdates): List<AppearanceEvidence> {
            val candidates = details.fields().values.flatten().filterNot { it.action == "remove" }.flatMap { it.ev }.distinct()
            if (candidates.isEmpty()) return emptyList()
            val names = knownNames(person).filter { it.isNotBlank() && !words.banned(it) && nameCounts[it] == 1 }
            val cited = candidates.filter { no -> names.any(rows.getValue(no).text::contains) }
            if (cited.isEmpty()) return emptyList()
            return listOf(AppearanceEvidence("提及", cited, "本章人物细节所引原文点名${person.displayName}"))
        }
        fun prose(field: ExtractionText?, names: List<String>? = null) = field?.copy(ev = refs(field.ev))?.takeIf {
            it.ev.isNotEmpty() && valid(it.text) && !CardExtractionContract.isAbsentChapterText(it.text) &&
                (names == null || staticSummary(it.text, names))
        }
        val fresh = input.extraction.newCards.mapNotNull { card ->
            val evidence = presence(card.appearanceEv, card.base.name.value, false)
            if (evidence.isEmpty()) { dropped++; null } else card.copy(appearanceEv = evidence)
        }
        val allowed = old.keys + fresh.map { it.tempId }
        fun relations(items: List<ExtractionRelation>) = items.mapNotNull { item ->
            item.copy(ev = refs(item.ev), targetId = item.targetId?.takeIf(allowed::contains)).takeIf {
                valid(it.targetName) && valid(it.relation) && specific(it.reason) && it.ev.isNotEmpty()
            }
        }
        fun links(id: String, items: List<ExtractionLink>) = items.mapNotNull { link ->
            link.copy(ev = refs(link.ev)).takeIf { it.id != id && it.id in allowed && specific(it.reason) && it.ev.isNotEmpty() }
        }
        fun portrait(value: String?, form: String?) = value?.let { CardDesign.validPortrait(it, form == "非人形") }
            ?.takeIf(String::isNotBlank)
        val added = fresh.map { card ->
            val base = card.base
            val name = base.name.value
            val body = base.bodyForm?.takeIf { it.value == "人形" || it.value == "非人形" }
                ?.let { it.copy(ev = refs(it.ev)) } ?: ExtractionFact("人形", "默认人形")
            card.copy(
                base = base.copy(name = fact(base.name), roleType = fact(base.roleType), gender = fact(base.gender),
                    age = fact(base.age), bodyForm = body, alias = base.alias?.let(::located)),
                details = with(card.details) { ExtractionDetails(facts(identity), facts(faction), facts(ability),
                    facts(appearance), facts(personality), facts(speech), facts(behavior)) },
                relations = relations(card.relations), doubts = facts(card.doubts), linkedCards = links(card.tempId, card.linkedCards),
                voiceFrom = card.voiceFrom?.takeIf { it != card.tempId && it in allowed },
                portraitDesign = portrait(card.portraitDesign, body.value),
                summary = prose(card.summary, listOfNotNull(name, base.alias?.value)) ?: ExtractionText(name),
                event = prose(card.event) ?: ExtractionText(),
            )
        }
        val revisions = input.extraction.revisions.mapNotNull { item ->
            val person = old[item.id] ?: return@mapNotNull null
            val actor = CardTextUtils.baseName(person.displayName)
            fun checked(items: List<FactUpdate>) = updates(items, actor)
            val details = with(item.detailUpdates) { DetailUpdates(checked(identity), checked(faction), checked(ability),
                checked(appearance), checked(personality), checked(speech), checked(behavior)) }
            val evidence = if (item.appearanceEv.isEmpty()) mentioned(person, details)
                else presence(item.appearanceEv, person.displayName, true)
            if (evidence.isEmpty()) { dropped++; return@mapNotNull null }
            // Proposed names, aliases and merge targets never supply their own missing citations.
            val base = item.baseUpdates?.run {
                copy(name = name?.let(::located), roleType = roleType?.let(::fact), gender = gender?.let(::fact),
                    age = age?.let(::fact), bodyForm = bodyForm?.let { it.copy(ev = refs(it.ev)) },
                    addAliases = facts(addAliases), removeAliases = facts(removeAliases))
            }?.takeUnless { it == BaseUpdates() }
            item.copy(appearanceEv = evidence, baseUpdates = base, detailUpdates = details,
                relationAdds = relations(item.relationAdds), relationRemoves = relations(item.relationRemoves),
                doubtUpdates = checked(item.doubtUpdates), linkedCardAdds = links(item.id, item.linkedCardAdds),
                linkedCardRemoves = links(item.id, item.linkedCardRemoves),
                mergeInto = item.mergeInto?.run { copy(ev = refs(ev)) }?.takeIf {
                    it.id != item.id && it.id in old && concrete(it.reason) && it.ev.isNotEmpty()
                },
                portraitDesign = portrait(item.portraitDesign, base?.bodyForm?.value ?: person.document.base.bodyForm.value)
                    ?.takeIf { details.appearance.isNotEmpty() },
                event = prose(item.event), summary = prose(item.summary, listOf(person.displayName) + person.aliases),
            )
        }
        return input.copy(extraction = CardExtraction(revisions, added), blankFactsDropped = dropped)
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
