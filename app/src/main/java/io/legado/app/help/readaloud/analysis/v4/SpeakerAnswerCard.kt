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
    private val key = "c${chapter.chapterIndex + 1}"
    /** 只剩段落级锚点：p1..pN（+ 批首/尾的 prevp… / nextp…）。 */
    private val anchors = buildMap {
        for (para in paragraphs) {
            put(paraKey(para.index), CardAnchor(chapter.chapterIndex + 1, para.index, 0, para.text))
        }
    }

    val count: Int get() = lines.size
    val prompt = buildString {
        appendLine("=== ch=${chapter.chapterIndex + 1} === [$key]")
        val speechByParagraph = lines.withIndex().groupBy { it.value.paragraphIndex }
            .mapValues { (_, rows) -> rows.sortedBy { it.value.start } }
        for (para in paragraphs) {
            val text = para.text
            val speeches = speechByParagraph[para.index].orEmpty()
            append("[${paraKey(para.index)}] ")
            var cursor = 0
            for ((index, segment) in speeches) {
                val start = segment.start.coerceIn(cursor, text.length)
                append(text.substring(cursor, start).replace('\n', ' '))
                append("[s${index + 1} □]")
                cursor = start
            }
            appendLine(text.substring(cursor).replace('\n', ' '))
            val isolated = speeches.filter { (_, segment) -> isIsolated(segment, text) }
                .joinToString("") { "[s${it.index + 1}]" }
            if (isolated.isNotEmpty()) {
                appendLine("（$isolated 为独立话语；相邻原文无具体发话依据则选 U。）")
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
        val local = CardShape.Shared("local_$key", CardShape.Text(anchors.keys))
        val positions: CardShape = if (context.isEmpty()) local else
            CardShape.Shared("anchors_$key", CardShape.Text(anchors.keys + context))
        val quote = CardShape.Text(maxLength = 160)
        val personFields = linkedMapOf("name" to name, "roleType" to role, "aliases" to CardShape.Items(name),
            "gender" to gender, "age" to age, "genderSource" to source, "ageSource" to source)
        val people = CardShape.Shared("person", CardShape.Fields(linkedMapOf("key" to CardShape.Text(keys)) + personFields))
        val mentions = CardShape.Shared("mention", CardShape.Fields(linkedMapOf("key" to CardShape.Text(maxLength = 12)) + personFields))
        val answerFields = CardShape.Fields(linkedMapOf<String, CardShape>(
            "ref" to CardShape.Text(keys + listOf("N", "U")), "name" to name,
            "basis" to CardShape.Text(listOf("direct", "context", "narrator", "unknown")),
            "at" to CardShape.Text(anchors.keys + context + "none"), "quote" to quote,
        ))
        val answer = CardShape.Shared("answer_$key", CardShape.TextCases(answerFields, "ref", linkedMapOf(
            keys.toSet() to mapOf<String, CardShape>(
                "basis" to CardShape.Text(listOf("direct", "context")), "at" to positions),
            setOf("N") to mapOf<String, CardShape>("name" to CardShape.Text(listOf("旁白")),
                "basis" to CardShape.Text(listOf("narrator")), "at" to local),
            setOf("U") to mapOf<String, CardShape>("name" to CardShape.Text(listOf("待辨")),
                "basis" to CardShape.Text(listOf("unknown")), "at" to CardShape.Text(listOf("none")),
                "quote" to CardShape.Text(listOf("无明确依据"))),
        )))
        val fact = CardShape.Shared("evidence_$key", CardShape.Fields(linkedMapOf<String, CardShape>(
            "type" to CardShape.Text(factTypes.keys), "subject" to CardShape.Text(maxLength = 12),
            "object" to name, "detail" to name, "at" to positions, "quote" to quote,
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
            val start = locateEvidence(type, anchor, quote, local)
            val supported = start != null && (!local || when (type) {
                RaEvidenceType.ALIAS_EQUAL -> links(actor.allNames, target?.allNames ?: listOf(objectText), quote, aliasVerb) &&
                    !hearsayQualifier.containsMatchIn(sourceSentence(anchor, requireNotNull(start), quote.length)) &&
                    !negatedIdentity.containsMatchIn(sourceClause(anchor, start, quote.length))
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
            // 章内简称/修饰变体由锁定原文自证：两个称呼都在原文出现，且长称呼以短称呼结尾
            // （穿灰衣的沈七 ↔ 沈七）。这类变体无需 ALIAS_EQUAL，也不能被静默剥离，
            // 否则同章后续简称会被误拒、下一章长称呼会因召回不到候选而新建人物换声。
            for (alias in person.aliases) {
                if (alias !in excluded && shortForm(person.name, alias) &&
                    cards.values.none { it.key != person.key && (alias in it.allNames || person.name in it.allNames) }
                ) names.add(alias)
            }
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
        val cueAliases = HashMap<String, LinkedHashSet<String>>()
        val cueModifiers = HashMap<String, LinkedHashSet<String>>()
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
            val local = place.chapter == chapter.chapterIndex + 1
            val start = locateForSegment(place, quote, segment, local)
                ?: throw CardRejected(CardFailure.EVIDENCE, "s$seq:excerpt")
            if (ref == "N") {
                requireCard(local && place.paragraph == segment.paragraphIndex,
                    CardFailure.EVIDENCE, "s$seq:narration")
                // 静态引文（匾额上刻着/书上写着）可以纠错为旁白；明确的发话引导语不行。
                val body = anchors.getValue(paraKey(segment.paragraphIndex)).text
                val previousEnd = lines.filter { it.paragraphIndex == segment.paragraphIndex && it.end <= segment.start }
                    .maxOfOrNull { it.end } ?: 0
                val cue = body.substring(previousEnd, segment.start)
                requireCard(!characterSpeechCue(cue), CardFailure.EVIDENCE, "s$seq:narration")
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
            val direct = basis == "direct"
            // direct 只要求“有发话线索且与所选人物一致”，不承诺靠动词白名单识别所有发话人；
            // 同段冲突检查仍只用带发话动词的强证据，避免把普通描写里的其他人名当成反证。
            val quotedActors = if (inSpeech) emptySet() else explicitActors(quote, namesInChapter, requireCue = !direct)
            val actorNames = if (direct && sameParagraph && !inSpeech) {
                directActors(body, segment, start, start + quote.length, namesInChapter).ifEmpty { quotedActors }
            } else quotedActors
            requireCard(!direct || local && !inSpeech && actorNames.isNotEmpty(), CardFailure.EVIDENCE, "s$seq:direct")
            if ((direct || sameParagraph) && actorNames.isNotEmpty()) {
                // 多候选只说明“所指在候选集内”，不能把全部候选当成唯一主体；
                // 只有规则确定唯一发话人时，与所选人物不符才算冲突。
                requireCard(actorNames.any { it in known }, CardFailure.EVIDENCE, "s$seq:actor-conflict")
            }
            if (direct && local && !inSpeech) {
                // “穿灰衣的沈七说”这类干净引导语把修饰称呼直接锚在原文上，登记为本人物别名，
                // 使下一章的同一长称呼能精确召回到本章人物，而不是新建人物换声。
                val cue = modifierNameInCue(quote, known)
                if (cue != null && cue !in reservedNames && cue.none { it in "和与" }) {
                    // 即使不发布为永久别名，引导语里的修饰称呼也要参与同名歧义统计。
                    cueModifiers.getOrPut(ref) { LinkedHashSet() }.add(cue)
                    val primaryIsModified = modifierBase(cards.getValue(ref).name) != null
                    if (cue !in known && known.any { shortForm(cue, it) } &&
                        namesInChapter.none { it !in known && it in cue } &&
                        !(primaryIsModified && cue != cards.getValue(ref).name)
                    ) {
                        cueAliases.getOrPut(ref) { LinkedHashSet() }.add(cue)
                    }
                }
            }
            seqMap[seq] = ref
            attribution.add(Stage2Evidence(RaEvidenceType.SPEAKER_ATTRIBUTION, ref, null, "s$seq", place.chapter,
                place.paragraph, start, start + quote.length, quote,
                scope = if (local) RaEvidenceScope.MAIN_TEXT else RaEvidenceScope.CONTEXT_CLUE,
                verified = local && basis == "direct" && actorNames.isNotEmpty()))
        }
        requireCard(people.all { it.key in seqMap.values }, CardFailure.EVIDENCE, "unused-person")
        val promoted = cards.mapValues { (key, person) ->
            val names = reliableNames.getValue(key) + cueAliases[key].orEmpty()
            // An explicit same-name distinction in the source cannot be erased by putting both
            // modified names into one card (including aliases inferred from separate cues).
            // Group every modifier of the shared base name, including person.name itself and
            // modifiers seen only in cues (which are observed, not persisted as aliases).
            val byBase = LinkedHashMap<String, LinkedHashSet<String>>()
            for (name in names + cueModifiers[key].orEmpty()) {
                val base = modifierBase(name) ?: continue
                byBase.getOrPut(base) { LinkedHashSet() }.add(name)
            }
            for ((base, aliases) in byBase) {
                if (aliases.size > 1 && sameNameAmbiguity(base, key, evidence)) {
                    requireCard(aliases.all { alias -> evidence.any { proof ->
                        proof.verified && proof.type == RaEvidenceType.ALIAS_EQUAL &&
                            proof.subjectKey == key && provesName(base, alias, proof.quote)
                    } }, CardFailure.EVIDENCE, "same-name-conflict")
                }
            }
            calibrate(person.copy(aliases = names.filter { it != person.name }.distinct()), evidence)
        }
        return Stage2Payload(seqMap, people.map { promoted.getValue(it.key) } + pending,
            mentions.map { promoted.getValue(it.key) }, evidence + attribution)
    }

    private fun shortForm(a: String, b: String): Boolean {
        if (a == b) return false
        val short = if (a.length < b.length) a else b
        val long = if (a.length < b.length) b else a
        return short.length >= 2 && short !in bareWords && long.endsWith("的$short")
    }

    /** “穿灰衣的沈七”和“教书的沈七”按共同基名“沈七”聚合；普通姓名没有修饰基名。 */
    private fun modifierBase(name: String): String? {
        val at = name.lastIndexOf('的')
        if (at <= 0 || at == name.lastIndex) return null
        val base = name.substring(at + 1)
        return base.takeIf { it.length >= 2 && it !in bareWords }
    }

    /**
     * 只有原文明确把共同基名点成“同名不同人”时才允许判同名冲突。
     * 禁止拿孤立的“两人/两位/二人”扫全章，避免普通章节被误杀。
     */
    private fun sameNameAmbiguity(base: String, key: String, proofs: List<Stage2Evidence>): Boolean {
        if (base.length < 2) return false
        if (proofs.any { it.verified && it.type == RaEvidenceType.CONTRADICTION &&
                (it.subjectKey == key || it.objectKey == key) }
        ) return true
        val escaped = Regex.escape(base)
        val explicit = Regex("同名不同人|同名同姓|共同姓名|彼此并不相识")
        val tied = Regex("(?:都叫|都称|两个|两位)\\s*$escaped")
        return whole.split(Regex("[。！？!?；;\\n]")).any { sentence ->
            (explicit.containsMatchIn(sentence) && base in sentence) || tied.containsMatchIn(sentence)
        }
    }

    /** 独立证据摘句：ALIAS_EQUAL 同段重复时必须所有位置都无传闻/否定，不能挑一处绕过。 */
    private fun locateEvidence(type: RaEvidenceType, anchor: CardAnchor, quote: String, local: Boolean): Int? {
        val found = hits(anchor, quote)
        if (found.isEmpty()) return null
        if (found.size == 1) return found.first()
        if (type != RaEvidenceType.ALIAS_EQUAL || !local) return found.first()
        val allClean = found.all { offset ->
            !hearsayQualifier.containsMatchIn(sourceSentence(anchor, offset, quote.length)) &&
                !negatedIdentity.containsMatchIn(sourceClause(anchor, offset, quote.length))
        }
        return if (allClean) found.first() else null
    }

    /** 摘句所属的原文完整句：截短摘句不能丢掉句首“听说/传闻”或句尾“并无证据”。 */
    private fun sourceSentence(anchor: CardAnchor, start: Int, length: Int): String =
        sourceRange(anchor, start, length, sentenceEnd)

    /** 摘句所在的逗号级子句：身份否定只作用于本子句，不误伤同句对第三人的否定。 */
    private fun sourceClause(anchor: CardAnchor, start: Int, length: Int): String =
        sourceRange(anchor, start, length, clauseChars)

    private fun sourceRange(anchor: CardAnchor, start: Int, length: Int, bounds: String): String {
        val text = anchors.getValue(paraKey(anchor.paragraph)).text
        var from = start
        while (from > 0 && text[from - 1] !in bounds) from--
        var to = start + length
        while (to < text.length && text[to] !in bounds) to++
        return text.substring(from, to)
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
        val narratorSuffix = Regex("旁白【[^】]*】")
        val aliasVerb = Regex("就是|正是|即是?|名叫|本名|原名|也叫|又叫|又称|也称|人称|外号|绰号|化名|乃是")
        val publicNameVerb = Regex("都叫|都称")
        val denialVerb = Regex("并非|不是|冒充|假扮|不同人|不是同一|并不相识|各是")
        val uncertainIdentity = Regex("并非|不是|冒充|假扮|传闻|据说|听说|以为|可能|难道|是否|[？?]")
        // 传闻/推测/疑问与“并无证据”类限定作用于整句；身份否定只作用于摘句所在子句。
        val hearsayQualifier = Regex("传闻|据说|听说|以为|可能|难道|是否|[？?]|并无证据|没有证据|并无实据|没有实据|未经证实|不足为证|无法证实")
        val negatedIdentity = Regex("并非|不是|冒充|假扮")
        val speechVerb = Regex("(?:说|回话|回答|答|喊|问|叫|应|回|道|心想|暗想|想到|想|写|叮嘱|解释|提醒|吩咐|招呼|嘀咕|感叹|反驳|开口)(?:道|说|了|了一声|了一句)?\\s*[：:]?$")
        val subordinatePrefix = Regex("^(?:等|待|当|在).+?(?:之后|以后|走后|离开后|后)(?=.+)")
        val objectAction = Regex("拉住|拦住|抓住|扶住|按住|抱住|推开|拉着|拽住|指着|看着|望着|盯着|追上")
        // 书面/静态引文只看引导语末尾谓词，不依赖载体名词表。
        val staticCue = Regex("(?:刻着|刻有|镌刻|写着|写有|写道|书写|印着|印有|记着|记载|记录|题着|题有|题写|标着|标明|显示|载明)\\s*$")
        val spokenCue = Regex("(?:说|问|答|喊|叫|应|道|回话|回答|心想|暗想|想到|叮嘱|解释|提醒|吩咐|招呼|嘀咕|感叹|反驳|开口|补充|插嘴|怒喝|冷笑一声|叹了口气)(?:道|说|了|了一声|了一句)?$")
        val addressVerb = Regex("(?:对|朝|冲|向|给|跟)(?!前|后|左|右|上|下|远|近)")
        val clauseBreak = Regex("[。！？!?；;，,\\n]")
        const val sentenceEnd = "。！？!?；;\n"
        const val clauseChars = "。！？!?；;，,\n"

        fun hits(anchor: CardAnchor, quote: String): List<Int> {
            if (quote.isEmpty()) return emptyList()
            val found = ArrayList<Int>()
            var from = 0
            while (true) {
                val at = anchor.text.indexOf(quote, from)
                if (at < 0) break
                found.add(at)
                from = at + 1
            }
            return found
        }

        /** 台词摘句：同段重复时按“当前台词之前最近 → 台词内部唯一 → 台词之后最近”消歧。 */
        fun locateForSegment(anchor: CardAnchor, quote: String, segment: RaSegment, local: Boolean): Int? {
            val found = hits(anchor, quote)
            if (found.isEmpty()) return null
            if (found.size == 1) return found.first()
            if (!local || anchor.paragraph != segment.paragraphIndex) return found.first()
            found.filter { it + quote.length <= segment.start }.maxOrNull()?.let { return it }
            val inside = found.filter { it >= segment.start && it + quote.length <= segment.end }
            if (inside.size == 1) return inside.first()
            if (inside.isNotEmpty()) return null
            return found.filter { it >= segment.end }.minOrNull()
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
            return explicitActors(body.substring(clauseStart, speech.start), names, requireCue = false)
        }

        /**
         * Only recognize explicit subjects. Addressed names after 对/向/朝 are never subjects.
         * requireCue=true 要求末子句带发话动词（强证据）；false 用于 direct 归属本身，
         * 以覆盖“冷笑一声/叹了口气/补充/插嘴/怒喝”等真实小说常见但无法穷举的引导语。
         * Explicit subordinate clauses and addressed/action objects are different structures.
         * Unresolved multiple names are not promoted to a single verified actor.
         */
        fun explicitActors(quote: String, names: List<String>, requireCue: Boolean = true): Set<String> {
            val firstLine = quote.substringBefore('“').substringBefore('「').substringBefore('"')
            val clauses = clauseBreak.split(firstLine.trimEnd('：', ':', ' '))
            val clause = clauses.lastOrNull().orEmpty()
            if (requireCue && !speechVerb.containsMatchIn(clause)) return emptySet()
            for (part in clauses.takeLast(2).asReversed()) {
                val subject = part.split(addressVerb, limit = 2).first()
                val main = subject.trimStart().replaceFirst(subordinatePrefix, "")
                val candidates = names.filter { it in main }.filter { name ->
                    names.none { other -> other.length > name.length && other in main && name in other }
                }.sortedBy { main.indexOf(it) }
                if (candidates.size == 1) return candidates.toSet()
                if (candidates.size > 1) {
                    val first = candidates.first()
                    val next = candidates[1]
                    val between = main.substring(main.indexOf(first) + first.length, main.indexOf(next))
                    if (objectAction.containsMatchIn(between)) return setOf(first)
                    // Neither earliest nor latest mention alone proves a grammatical subject.
                    return candidates.toSet()
                }
            }
            return emptySet()
        }

        /** Extract only a leading modifier of this already validated actor, not its following action. */
        fun modifierNameInCue(quote: String, names: Set<String>): String? {
            val head = quote.trimStart().substringBefore('“').substringBefore('「').substringBefore('"')
            return names.asSequence().filter { it.length >= 2 }.mapNotNull { short ->
                Regex("^([^，,。！？!?；;：:\\n]{1,12}的${Regex.escape(short)})").find(head)?.groupValues?.get(1)
            }.firstOrNull { name ->
                !name.startsWith("等") && !name.startsWith("如果") && !name.startsWith("当") &&
                    !addressVerb.containsMatchIn(name) && name.none { it in "和与" }
            }
        }

        /** Inspect only the current utterance's adjacent cue, never an earlier quoted passage. */
        fun characterSpeechCue(cue: String): Boolean {
            val head = cue.trim().trimEnd('：', ':', ' ')
            if (head.isEmpty()) return false
            val clauses = clauseBreak.split(head)
            val clause = clauses.lastOrNull().orEmpty().trim()
            // 末尾子句收在书写/镌刻类谓词上才是书面引文；“匾额上刻着”不能短路末尾的“说”。
            if (staticCue.containsMatchIn(clause)) return false
            if (spokenCue.containsMatchIn(clause)) return true
            // A preceding comma may separate the subject/action from a final “说/问”.
            return speechVerb.containsMatchIn(clause) && clauses.size > 1
        }
    }
}
