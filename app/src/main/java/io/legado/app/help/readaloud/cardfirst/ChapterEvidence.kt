package io.legado.app.help.readaloud.cardfirst

import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.cards.*
import org.json.JSONArray

/** Resolve the two independent proofs: exact S1 quotation and a published, fully mapped utterance. */
internal object ChapterEvidence {
    private val vague = setOf("他们", "她们", "有人", "众人", "大家", "对方", "此人", "一些人", "人群", "那人")
    private val speak = listOf("道", "说", "问", "答", "喊", "叫", "喝", "开口", "出声", "低语", "斥")
    private val stages = listOf("魔化", "化形", "附身", "异化", "兽化", "前世", "分身", "伪装", "幼年", "少年", "青年", "中年", "老年")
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
        // Two plain names are ambiguous unless the new record explicitly links the
        // older stage and the quote singles out just one of their different ages.
        val ages = history.associate { it.cardId to it.ageBand } + fresh.associate { it.tempId to it.base.age.value }
        val stagesLinked = fresh.associate { it.tempId to it.linkedCards.map { link -> link.id }.toSet() }
        val quotes = fresh.flatMap { it.appearanceEv }.groupingBy { it.sliceNo }.eachCount()
        var dropped = 0
        fun matches(id: String, quote: String, entire: String): Boolean = names[id].orEmpty().any { name ->
            val term = root(name)
            if (term.length < 2 || term in vague || term !in quote) return@any false
            if (owners.keys.any { longer -> longer != term && term in longer && longer in entire && term !in entire.replace(longer, "") }) return@any false
            if (CardTextUtils.isGeneric(term) && ("${term}们" in entire || "一群$term" in entire || quote == term)) return@any false
            val rivals = owners[term].orEmpty() - id
            if (rivals.isEmpty()) return@any true
            val stage = labels[id].orEmpty()
            if (stage.isNotBlank()) return@any stage in quote && rivals.none { labels[it] == stage }
            val age = ages[id].orEmpty()
            if (age.isNotEmpty() && age in quote && rivals.all { rival ->
                    val prior = ages[rival].orEmpty()
                    labels[rival].isNullOrEmpty() && prior.isNotEmpty() && prior != age && prior !in quote &&
                        (rival in stagesLinked[id].orEmpty() || id in stagesLinked[rival].orEmpty())
                }) return@any true
            rivals.all { rival ->
                val other = labels[rival].orEmpty()
                other.isNotBlank() && other !in quote && (other in entire || stages.any { it in quote })
            }
        }
        fun prove(id: String, entries: List<AppearanceEvidence>, hints: List<Int>, anonymous: Boolean = false): List<AppearanceEvidence> {
            val verified = entries.filter { ev ->
                val row = rows[ev.sliceNo] ?: return@filter false
                if (ev.quote.isBlank() || ev.quote !in row.text) return@filter false
                matches(id, ev.quote, row.text) || (anonymous && row.dialogue && quotes[ev.sliceNo] == 1 &&
                    row.text.trim() == ev.quote && slices.count { it.text.trim() == ev.quote } == 1) ||
                    (row.dialogue && rows[ev.sliceNo - 1]?.text?.let { lead ->
                        speak.any(lead::contains) && matches(id, lead, lead) && names.keys.none { it != id && matches(it, lead, lead) }
                    } == true)
            }.distinct()
            dropped += entries.size - verified.size
            if (verified.isNotEmpty()) return verified
            return hints.distinct().mapNotNull { no ->
                val text = rows[no]?.text ?: return@mapNotNull null
                if (!matches(id, text, text)) return@mapNotNull null
                val speaking = speak.any(text::contains) && rows[no + 1]?.dialogue == true
                AppearanceEvidence(if (speaking) "出场" else "提及", no, text)
            }
        }
        val valid = revisions.mapNotNull { item ->
            val update = item.baseUpdates
            val ev = prove(item.id, item.appearanceEv, update?.name?.ev.orEmpty() +
                update?.addAliases.orEmpty().flatMap { it.ev } + item.detailUpdates.fields().values.flatten().flatMap { it.ev } +
                item.event?.takeUnless { CardExtractionContract.isAbsentChapterText(it.text) }?.ev.orEmpty())
            if (ev.isEmpty()) { dropped++; return@mapNotNull null }
            val verified = ev.mapTo(hashSetOf()) { it.sliceNo }
            fun supported(numbers: List<Int>) = numbers.any { it in verified || rows[it]?.text?.let { t -> matches(item.id, t, t) } == true }
            val details = item.detailUpdates
            item.copy(appearanceEv = ev,
                baseUpdates = update?.copy(
                    age = update.age?.takeIf { supported(it.ev) }, gender = update.gender?.takeIf { supported(it.ev) },
                    bodyForm = update.bodyForm?.takeIf { supported(it.ev) }, roleType = update.roleType?.takeIf { supported(it.ev) },
                    name = update.name?.takeIf { supported(it.ev) && it.ev.any { n -> root(it.value) in rows[n]?.text.orEmpty() } },
                ),
                detailUpdates = details.copy(appearance = details.appearance.filter { supported(it.ev) }),
                event = item.event?.takeIf { supported(it.ev) && !CardExtractionContract.isAbsentChapterText(it.text) },
                summary = item.summary?.takeIf { supported(it.ev) && staticSummary(it.text, names[item.id].orEmpty()) },
            )
        }
        val added = fresh.mapNotNull { item ->
            val ev = prove(item.tempId, item.appearanceEv, item.base.name.ev + item.base.alias?.ev.orEmpty() +
                item.details.identity.flatMap { it.ev } + item.event.takeUnless { CardExtractionContract.isAbsentChapterText(it.text) }?.ev.orEmpty(),
                item.base.roleType.value == "路人" && CardTextUtils.isGeneric(item.base.name.value))
            if (ev.isEmpty()) { dropped++; return@mapNotNull null }
            item.copy(appearanceEv = ev,
                summary = item.summary.takeIf { staticSummary(it.text, names[item.tempId].orEmpty()) && it.ev.isNotEmpty() }
                    ?: ExtractionText(item.base.name.value, ev.map { it.sliceNo }),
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
