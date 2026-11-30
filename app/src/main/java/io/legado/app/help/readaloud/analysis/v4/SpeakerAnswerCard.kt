package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.CardRejected
import io.legado.app.help.readaloud.analysis.CardShape
import io.legado.app.help.readaloud.analysis.objects
import io.legado.app.help.readaloud.analysis.requireCard
import org.json.JSONObject

internal data class CardAnchor(val chapter: Int, val paragraph: Int, val start: Int, val text: String)
internal fun paraKey(index: Int) = "p${index + 1}"
internal fun unitKey(index: Int, unit: Int) = "${paraKey(index)}u${unit + 1}"

internal class SpeakerAnswerCard(
    private val chapter: BatchAnalysisRunner.ChapterText,
    segments: List<RaSegment>,
    private val bareWords: Set<String>,
    private val specialWords: Set<String>,
) {
    private val paragraphs = chapter.paragraphs
    private val lines = segments.filter { it.roleType != SpeechRoleType.Narrator }
    private val whole = paragraphs.joinToString("\n") { it.text }
    private val units = ObservationAssembly.buildParaUnits(paragraphs).associateBy { it.paraIndex }
    private val key = "c${chapter.chapterIndex + 1}"
    private val anchors = buildMap {
        for (para in paragraphs) {
            val index = para.index
            put(paraKey(index), CardAnchor(chapter.chapterIndex + 1, index, 0, para.text))
            units[index]?.units?.forEachIndexed { i, unit ->
                put(unitKey(index, i), CardAnchor(chapter.chapterIndex + 1, index, unit.start, unit.text))
            }
        }
    }

    val count: Int get() = lines.size
    val prompt = buildString {
        appendLine("=== ch=${chapter.chapterIndex + 1} === [$key]")
        val speechStarts = lines.withIndex().associate { (i, line) -> (line.paragraphIndex to line.start) to i + 1 }
        val isolated = lines.filter { isIsolated(it, anchors.getValue(paraKey(it.paragraphIndex)).text) }
            .mapTo(HashSet()) { it.paragraphIndex }
        for (para in paragraphs) {
            val parts = units[para.index]?.units.orEmpty()
            appendLine("[${paraKey(para.index)}] ${JSONObject.quote(para.text)}")
            parts.forEachIndexed { i, part ->
                val s = speechStarts[para.index to part.start]
                append("[${unitKey(para.index, i)}]")
                if (s != null) append("[s$s □]")
                appendLine(JSONObject.quote(part.text))
                if (s != null && para.index in isolated) {
                    appendLine("此格是独立话语；相邻原文没有具体发话依据则选 U。")
                }
            }
        }
    }

    fun shape(maxPeople: Int, context: Set<String> = emptySet()): CardShape.Fields {
        val keys = (1..maxPeople).map { "B$it" }
        val name = CardShape.Text(maxLength = 64)
        val role = CardShape.Text(listOf("核心", "路人", "特殊"))
        val gender = CardShape.Text(listOf("男", "女", "未知"))
        val age = CardShape.Text(ages + "未知")
        val source = CardShape.Text(listOf("explicit", "inferred", "default"))
        val positions = anchors.keys + context
        val evidencePosition = CardShape.Shared("anchors_$key", CardShape.Text(positions))
        val quote = CardShape.Text(maxLength = 160)
        val personFields = linkedMapOf("name" to name, "roleType" to role, "aliases" to CardShape.Items(name),
            "gender" to gender, "age" to age, "genderSource" to source, "ageSource" to source)
        val people = CardShape.Shared("person", CardShape.Fields(linkedMapOf("key" to CardShape.Text(keys)) + personFields))
        val mentions = CardShape.Shared("mention", CardShape.Fields(linkedMapOf("key" to CardShape.Text(maxLength = 12)) + personFields))
        val answerFields = CardShape.Fields(linkedMapOf(
            "ref" to CardShape.Text(keys + listOf("N", "U")), "name" to name,
            "basis" to CardShape.Text(listOf("direct", "context", "narrator", "unknown")),
            "at" to CardShape.Text(positions + "none"), "quote" to quote,
        ))
        val answer = CardShape.Shared("answer_$key", CardShape.TextCases(answerFields, "ref", linkedMapOf(
            keys.toSet() to mapOf("basis" to CardShape.Text(listOf("direct", "context")), "at" to CardShape.Text(positions)),
            setOf("N") to mapOf("name" to CardShape.Text(listOf("旁白")),
                "basis" to CardShape.Text(listOf("narrator")), "at" to CardShape.Text(anchors.keys)),
            setOf("U") to mapOf("name" to CardShape.Text(listOf("待辨")),
                "basis" to CardShape.Text(listOf("unknown")), "at" to CardShape.Text(listOf("none")),
                "quote" to CardShape.Text(listOf("无明确依据"))),
        )))
        val fact = CardShape.Shared("evidence_$key", CardShape.Fields(linkedMapOf(
            "type" to CardShape.Text(factTypes.keys), "subject" to CardShape.Text(maxLength = 12),
            "object" to name, "detail" to name, "at" to evidencePosition, "quote" to quote,
        )))
        return CardShape.Fields(linkedMapOf(
            "people" to CardShape.Items(people),
            "answers" to CardShape.Fields((1..count).associate { "s$it" to answer }, countAnswers = true),
            "mentions" to CardShape.Items(mentions),
            "evidence" to CardShape.Items(fact),
        ))
    }

    fun decode(card: JSONObject, context: Map<String, CardAnchor>): Stage2Payload {
        val people = card.getJSONArray("people").objects().map(::person)
        val mentions = card.getJSONArray("mentions").objects().map(::person)
        val cards = (people + mentions).associateBy { it.key }
        requireCard(cards.size == people.size + mentions.size && mentions.all { mentionKey.matches(it.key) },
            CardFailure.EVIDENCE, "person-keys")
        val allAnchors = anchors + context
        val evidence = card.getJSONArray("evidence").objects().mapNotNull { fact ->
            val type = factTypes.getValue(fact.getString("type"))
            val value = fact.getString("object")
            val actor = cards[fact.getString("subject")]
            val target = if (type in peopleFacts) cards[value] else null
            val unbound = target == null && type in peopleFacts && (batchKey.matches(value) || mentionKey.matches(value))
            if (actor == null || unbound) {
                // Unsupported facts cannot supply an identity link or become observations.
                requireCard(type != RaEvidenceType.ALIAS_EQUAL, CardFailure.EVIDENCE, "alias-proof")
                return@mapNotNull null
            }
            val detail = fact.getString("detail")
            val objectText = target?.name ?: value
            val anchor = allAnchors.getValue(fact.getString("at"))
            val quote = fact.getString("quote")
            val local = anchor.chapter == chapter.chapterIndex + 1
            val start = locate(anchor, quote)
            val supported = start != null && (!local || when (type) {
                RaEvidenceType.ALIAS_EQUAL -> links(actor.allNames, target?.allNames ?: listOf(objectText), quote, aliasVerb) &&
                    !uncertainIdentity.containsMatchIn(quote)
                RaEvidenceType.CONTRADICTION -> links(actor.allNames, target?.allNames ?: listOf(objectText), quote, denialVerb)
                RaEvidenceType.RELATION -> objectText in quote && actor.allNames.any { it in quote } && detail in quote
                RaEvidenceType.ATTRIBUTE, RaEvidenceType.APPEARANCE -> objectText in quote && actor.allNames.any { it in quote }
                RaEvidenceType.VOICE_STATE -> detail in voiceStates && actor.allNames.any { it in quote }
                else -> false
            })
            if (!supported) {
                requireCard(type != RaEvidenceType.ALIAS_EQUAL || !local, CardFailure.EVIDENCE, "alias-proof")
                return@mapNotNull null
            }
            Stage2Evidence(type, actor.key, target?.key, objectText, anchor.chapter, anchor.paragraph,
                requireNotNull(start), start + quote.length, quote, detail = detail,
                scope = if (local) RaEvidenceScope.MAIN_TEXT else RaEvidenceScope.CONTEXT_CLUE,
                verified = local)
        }.distinct()

        val reliableNames = cards.mapValues { (_, person) ->
            val proofs = evidence.filter { it.verified && it.subjectKey == person.key }
            val names = linkedSetOf(person.name)
            val excluded = proofs.filter { it.type == RaEvidenceType.CONTRADICTION }.mapTo(HashSet()) { it.objectText }
            // Accept aliases only if an anchored equality connects them to this card's name.
            var changed: Boolean
            do {
                changed = false
                for (proof in proofs.filter { it.type == RaEvidenceType.ALIAS_EQUAL }) {
                    for (alias in person.aliases) {
                        if (alias !in excluded && names.any { provesName(it, alias, proof.quote) }) {
                            changed = names.add(alias) || changed
                        }
                    }
                }
            } while (changed)
            names
        }
        val seqMap = linkedMapOf<Int, String>()
        val pending = ArrayList<Stage2Speaker>()
        val attribution = ArrayList<Stage2Evidence>()
        val answers = card.getJSONObject("answers")
        val namesInChapter = reliableNames.values.flatten().distinct()
        for ((index, segment) in lines.withIndex()) {
            val seq = index + 1
            val answer = answers.getJSONObject("s$seq")
            val ref = answer.getString("ref")
            val name = answer.getString("name")
            val basis = answer.getString("basis")
            val at = answer.getString("at")
            val quote = answer.getString("quote")
            if (ref == "U") {
                val local = "U$seq"
                pending.add(Stage2Speaker(local, "", genderSource = "default", ageSource = "default"))
                seqMap[seq] = local
                continue
            }
            val anchor = allAnchors[at]
            requireCard(anchor != null)
            val place = requireNotNull(anchor)
            val start = locate(place, quote) ?: throw CardRejected(CardFailure.EVIDENCE, "s$seq:excerpt")
            val local = place.chapter == chapter.chapterIndex + 1
            if (ref == "N") {
                requireCard(local && place.paragraph == segment.paragraphIndex,
                    CardFailure.EVIDENCE, "s$seq:narration")
                seqMap[seq] = ref
                continue
            }
            requireCard(ref in cards && batchKey.matches(ref), CardFailure.EVIDENCE, "s$seq:person-ref")
            val known = reliableNames.getValue(ref)
            requireCard(name in known, CardFailure.EVIDENCE, "s$seq:name")
            val sameParagraph = local && place.paragraph == segment.paragraphIndex
            val inSpeech = local && lines.any { l -> l.paragraphIndex == place.paragraph &&
                start >= l.start && start + quote.length <= l.end }
            val body = anchors.getValue(paraKey(segment.paragraphIndex)).text
            if (basis == "context" && sameParagraph && inSpeech &&
                start >= segment.start && start + quote.length <= segment.end &&
                isIsolated(segment, body)
            ) {
                val selfIntroduction = known.any { quote.startsWith("我是$it") || quote.startsWith("我叫$it") ||
                    quote.startsWith("“我是$it") || quote.startsWith("“我叫$it") }
                requireCard(selfIntroduction, CardFailure.EVIDENCE, "s$seq:unattributed")
            }
            val quotedActors = if (inSpeech) emptySet() else explicitActors(quote, namesInChapter)
            val actorNames = if (basis == "direct" && sameParagraph && !inSpeech) {
                directActors(body, segment, start, start + quote.length, namesInChapter).ifEmpty { quotedActors }
            } else quotedActors
            requireCard(basis != "direct" || local && !inSpeech && actorNames.isNotEmpty(), CardFailure.EVIDENCE, "s$seq:direct")
            if ((basis == "direct" || sameParagraph) && actorNames.isNotEmpty()) {
                requireCard(actorNames.all { it in known }, CardFailure.EVIDENCE, "s$seq:actor-conflict")
            }
            seqMap[seq] = ref
            attribution.add(Stage2Evidence(RaEvidenceType.SPEAKER_ATTRIBUTION, ref, null, "s$seq", place.chapter,
                place.paragraph, start, start + quote.length, quote,
                scope = if (local) RaEvidenceScope.MAIN_TEXT else RaEvidenceScope.CONTEXT_CLUE,
                verified = local && basis == "direct" && actorNames.isNotEmpty()))
        }
        requireCard(people.all { it.key in seqMap.values }, CardFailure.EVIDENCE, "unused-person")
        val promoted = cards.mapValues { (key, person) ->
            calibrate(person.copy(aliases = reliableNames.getValue(key).filter { it != person.name }), evidence)
        }
        return Stage2Payload(seqMap, people.map { promoted.getValue(it.key) } + pending,
            mentions.map { promoted.getValue(it.key) }, evidence + attribution)
    }

    private fun person(row: JSONObject): Stage2Speaker {
        val name = row.getString("name")
        val aliases = row.getJSONArray("aliases").let { list -> (0 until list.length()).map(list::getString) }
        fun original(value: String) = value !in reservedNames && !narratorSuffix.matches(value) &&
            value == value.trim() && value in whole
        requireCard(original(name), CardFailure.EVIDENCE, "person-name")
        val validAliases = aliases.filter { it != name && original(it) }.distinct()
        val gender = row.getString("gender")
        val age = row.getString("age")
        val genderSource = row.getString("genderSource")
        val ageSource = row.getString("ageSource")
        requireCard((gender != "未知" || genderSource == "default") && (age != "未知" || ageSource == "default"),
            CardFailure.EVIDENCE, "person-attributes")
        return Stage2Speaker(row.getString("key"), name, validAliases, row.getString("roleType"), gender, age,
            genderSource, ageSource)
    }

    private fun calibrate(entry: Stage2Speaker, proofs: List<Stage2Evidence>): Stage2Speaker {
        fun bare(s: String) = s.length <= 1 || s in bareWords
        val aliases = entry.aliases.filterNot(::bare)
        val name = if (entry.roleType != "路人" && bare(entry.name)) aliases.firstOrNull() ?: entry.name else entry.name
        val role = when {
            name in specialWords || entry.roleType == "特殊" -> "特殊"
            bare(name) -> "路人"
            else -> entry.roleType
        }
        val attributes = proofs.filter { it.verified && it.subjectKey == entry.key && it.type == RaEvidenceType.ATTRIBUTE }
        val explicitGender = attributes.any { it.objectText == entry.gender }
        val explicitAge = attributes.any { it.objectText == entry.ageBand }
        val gender = when (entry.gender) {
            "男", "女" -> entry.gender
            else -> if (entry.ageBand in femaleAges) "女" else "男"
        }
        val age = when {
            role == "特殊" -> "系统"
            entry.ageBand in ages && entry.ageBand != "系统" -> entry.ageBand
            gender == "女" -> "女青年"
            else -> "男青年"
        }
        return entry.copy(name = name, aliases = if (role == "路人") emptyList() else aliases - name,
            roleType = role, gender = gender, ageBand = age,
            genderSource = if (entry.genderSource == "explicit" && !explicitGender) "default" else entry.genderSource,
            ageSource = if (entry.ageSource == "explicit" && !explicitAge) "default" else entry.ageSource)
    }

    private companion object {
        val ages = listOf("男童", "少年", "男青年", "男中年", "男老年", "女童", "少女", "女青年", "女中年", "女老年", "系统")
        val femaleAges = setOf("女童", "少女", "女青年", "女中年", "女老年")
        val factTypes = RaEvidenceType.entries.filterNot { it == RaEvidenceType.SPEAKER_ATTRIBUTION }.associateBy { it.storageValue }
        val peopleFacts = setOf(RaEvidenceType.ALIAS_EQUAL, RaEvidenceType.CONTRADICTION, RaEvidenceType.RELATION)
        val voiceStates = setOf("DISGUISE_START", "DISGUISE_END", "POSSESSION_START", "POSSESSION_END", "BODY_CHANGE", "EXPLICIT_VOICE_CHANGE")
        val batchKey = Regex("B[1-9][0-9]*")
        val mentionKey = Regex("M[1-9][0-9]*")
        val reservedNames = setOf("你", "我", "他", "她", "它", "祂", "旁白", "待辨")
        val narratorSuffix = Regex("旁白【第[0-9]+章】")
        val aliasVerb = Regex("就是|正是|即是?|名叫|本名|原名|也叫|又叫|又称|也称|人称|外号|绰号|化名|乃是")
        val publicNameVerb = Regex("都叫|都称")
        val denialVerb = Regex("并非|不是|冒充|假扮|不同人|不是同一|并不相识|各是")
        val uncertainIdentity = Regex("并非|不是|冒充|假扮|传闻|据说|听说|以为|可能|难道|是否|[？?]")
        val speechVerb = Regex("(?:说|回话|回答|答|喊|问|叫|应|回|道|心想|暗想|想到|想|写|叮嘱|解释|提醒|吩咐|招呼|嘀咕|感叹|反驳|开口)(?:道|说|了|了一声|了一句)?\\s*[：:]?$")
        val addressVerb = Regex("(?:对|朝|冲|向|给|跟)(?!前|后|左|右|上|下|远|近)")
        val clauseBreak = Regex("[。！？!?；;，,\\n]")

        fun locate(anchor: CardAnchor, quote: String): Int? {
            val start = anchor.text.indexOf(quote)
            return if (start >= 0 && anchor.text.lastIndexOf(quote) == start) anchor.start + start else null
        }

        fun provesName(subject: String, alias: String, quote: String): Boolean =
            !uncertainIdentity.containsMatchIn(quote) && links(listOf(subject), listOf(alias), quote, aliasVerb)

        fun links(subjects: List<String>, objects: List<String>, quote: String, verb: Regex): Boolean {
            if (verb.findAll(quote).any { match ->
                    val before = quote.substring(0, match.range.first)
                    val after = quote.substring(match.range.last + 1)
                    subjects.any { s -> objects.any { o -> s != o && ((s in before && o in after) || (o in before && s in after)) } }
                }) return true
            if (verb != aliasVerb) return false
            // In “众人都叫甲乙”, both names follow the naming verb. Require adjacent names.
            return publicNameVerb.findAll(quote).any { match ->
                val named = quote.substring(match.range.last + 1)
                subjects.any { s -> objects.any { o -> s != o &&
                    listOf("", "为", "作").any { connector -> named.startsWith(s + connector + o) || named.startsWith(o + connector + s) }
                } }
            }
        }

        fun isIsolated(speech: RaSegment, body: String): Boolean =
            body.substring(0, speech.start).isBlank() && body.substring(speech.end).isBlank()

        /** A quote may include the actual utterance, but only its preceding clause identifies the actor. */
        fun directActors(body: String, speech: RaSegment, start: Int, end: Int, names: List<String>): Set<String> {
            if (start >= speech.start || end > speech.end || speech.start - start > 96) return emptySet()
            var clauseStart = maxOf(0, speech.start - 96)
            for (i in speech.start - 1 downTo clauseStart) {
                if (body[i] in "。！？!?；;”」』") { clauseStart = i + 1; break }
            }
            if (start < clauseStart) return emptySet()
            return explicitActors(body.substring(clauseStart, speech.start), names)
        }

        /** Only recognize a small class of explicit subjects. Addressed names after 对/向/朝 are never subjects. */
        fun explicitActors(quote: String, names: List<String>): Set<String> {
            val firstLine = quote.substringBefore('“').substringBefore('「').substringBefore('"')
            val clauses = clauseBreak.split(firstLine.trimEnd('：', ':', ' '))
            val clause = clauses.lastOrNull().orEmpty()
            if (!speechVerb.containsMatchIn(clause)) return emptySet()
            for (part in clauses.takeLast(2).asReversed()) {
                val subject = part.split(addressVerb, limit = 2).first()
                val actor = names.filter { it in subject }.minWithOrNull(
                    compareBy<String> { subject.indexOf(it) }.thenByDescending { it.length },
                )
                if (actor != null) return setOf(actor)
            }
            return emptySet()
        }
    }
}
