package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.CardRejected
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.CardShape
import io.legado.app.help.readaloud.analysis.requireCard
import io.legado.app.help.readaloud.analysis.QuoteSpeechRules
import org.json.JSONArray
import org.json.JSONObject

internal data class MentionInput(
    val key: String,
    val surface: String,
    val at: String,
    val quote: String,
    val located: EvidenceLocator.Located,
)

internal data class AnchorInput(val at: String, val quote: String)

internal data class FactInput(
    val sub: String,
    val kind: String,
    val value: String,
    val other: String,
    val mode: String,
    val polarity: String,
    val anchors: List<AnchorInput>,
    val located: List<EvidenceLocator.Located>,
    val support: String,
    val assertion: String,
    val locator: String,
    val ambiguous: Boolean,
)

internal data class ObservationPayload(
    val mentions: List<MentionInput>,
    val facts: List<FactInput>,
    val accepted: Int,
    val degraded: Int,
    val discarded: Int,
    val issues: List<String>,
    /** OK / NO_USABLE_FACTS：全坏观察包不能冒充证物全好。 */
    val quality: String = "OK",
)

/**
 * 阶段 2：只记录本章看到了什么。发话人来自 1B 冻结索引，本卡不再返回 answers/seqMap。
 * 外壳或数组坏 = 整章协议失败；单条坏叶记录只隔离本记录及依赖它的记录。
 */
internal class ObservationCard(
    private val chapter: BatchAnalysisRunner.ChapterText,
    private val directions: LineDirectionPayload,
    @Suppress("UNUSED_PARAMETER") segments: List<RaSegment>,
    private val knownNames: List<String>,
) {
    private val paragraphs = chapter.paragraphs
    private val keys = paragraphs.associate { paraKey(it.index) to it.index }
    private val speakers = directions.speakers

    val prompt: String = buildString {
        appendLine("=== 本章正文 ===")
        appendLine("[${chapterKey()}]")
        paragraphs.forEach { para ->
            append("[${paraKey(para.index)}] ")
            appendLine(para.text.replace('\n', ' '))
        }
        if (speakers.isNotEmpty()) {
            appendLine("【本章发话人·只读】")
            speakers.forEach { speaker ->
                val seqs = directions.lines.filter { it.localKey == speaker.localKey && !it.narratorCorrection }
                    .joinToString(",") { "s${it.seq}" }
                appendLine("[${chapterKey()}] ${speaker.localKey}=${speaker.name}（$seqs）")
            }
        }
        if (knownNames.isNotEmpty()) {
            appendLine("【已知人物参考·只读】[${chapterKey()}] [${knownNames.joinToString(",") { JSONObject.quote(it) }}]")
        }
    }

    fun shape(): CardShape.Fields {
        return CardShape.Fields(linkedMapOf(
            "mentions" to CardShape.LooseItems { defs -> mentionSchema(defs) },
            "facts" to CardShape.LooseItems { defs -> factSchema(defs) },
        ))
    }

    fun decode(card: JSONObject): ObservationPayload {
        val mentionArray = card.optJSONArray("mentions") ?: throw CardRejected(
            CardFailure.SHAPE, "mentions",
        )
        val factArray = card.optJSONArray("facts") ?: throw CardRejected(
            CardFailure.SHAPE, "facts",
        )
        val issues = ArrayList<String>()
        val rawMentions = ArrayList<MentionInput>()
        val duplicateMentions = (0 until mentionArray.length()).mapNotNull {
            (mentionArray.optJSONObject(it)?.opt("key") as? String)?.trim()
        }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        for (i in 0 until mentionArray.length()) {
            val obj = mentionArray.optJSONObject(i) ?: run {
                issues.add("mention:#${i + 1}:shape"); continue
            }
            runCatching { parseMention(obj) }.onSuccess { mention ->
                if (mention.key in duplicateMentions) issues.add("mention-duplicate") else rawMentions.add(mention)
            }.onFailure { issues.add((it as? CardRejected)?.issue ?: "mention-invalid") }
        }

        val mentions = rawMentions
        val validKeys = speakers.mapTo(HashSet()) { it.localKey } + mentions.mapTo(HashSet()) { it.key }

        val accepted = ArrayList<FactInput>()
        var discarded = 0
        var degraded = 0
        for (i in 0 until factArray.length()) {
            val obj = factArray.optJSONObject(i) ?: run {
                discarded++; issues.add("fact:#${i + 1}:shape"); continue
            }
            val fact = runCatching { parseFact(obj, validKeys) }.getOrElse { error ->
                discarded++
                issues.add("fact:#${i + 1}:${(error as? CardRejected)?.issue ?: "bad"}")
                null
            } ?: continue
            if (fact.support in setOf("CONTESTED", "INFERRED", "REPORTED")) degraded++
            accepted.add(fact)
        }
        val quality = if (accepted.isEmpty() && mentions.isEmpty() && (discarded > 0 || issues.isNotEmpty())) {
            "NO_USABLE_FACTS"
        } else "OK"
        return ObservationPayload(mentions, accepted, accepted.size, degraded, discarded, issues, quality)
    }

    private fun JSONObject.field(key: String): String = (opt(key) as? String)?.trim()
        ?: throw CardRejected(CardFailure.EVIDENCE, "leaf-type")

    private fun JSONObject.requireFields(vararg names: String) =
        requireCard(keys().asSequence().toSet() == names.toSet(), CardFailure.EVIDENCE, "leaf-fields")

    private fun parseMention(obj: JSONObject): MentionInput {
        obj.requireFields("key", "surface", "at", "quote")
        val key = obj.field("key").trim()
        requireCard(key.matches(Regex("M[1-9][0-9]*")), CardFailure.EVIDENCE, "mention-key")
        val surface = obj.field("surface").trim()
        requireCard(surface.isNotEmpty() && surface.length <= 64, CardFailure.EVIDENCE, "mention-surface")
        val at = obj.field("at").trim()
        requireCard(at in keys, CardFailure.EVIDENCE, "mention-at")
        val quote = obj.field("quote").trim()
        requireCard(quote.isNotEmpty(), CardFailure.EVIDENCE, "mention-quote")
        val located = EvidenceLocator.locate(paragraphs, keys.getValue(at), quote)
            ?: throw CardRejected(CardFailure.EVIDENCE, "mention-locate")
        requireCard(!located.ambiguous && located.raw.contains(surface), CardFailure.EVIDENCE, "mention-subject")
        return MentionInput(key, surface, at, quote, located)
    }

    private fun parseFact(obj: JSONObject, validKeys: Set<String>): FactInput {
        obj.requireFields("sub", "kind", "value", "other", "mode", "polarity", "anchors")
        val sub = obj.field("sub").trim()
        requireCard(sub in validKeys, CardFailure.EVIDENCE, "fact-sub")
        val kind = obj.field("kind").trim()
        requireCard(kind in KINDS, CardFailure.EVIDENCE, "fact-kind")
        val value = obj.field("value").trim()
        requireCard(value.isNotEmpty() && value.length <= 120, CardFailure.EVIDENCE, "fact-value")
        val other = obj.field("other")
        requireCard(other.isNotBlank() && '|' !in other && '|' !in value, CardFailure.EVIDENCE, "fact-delimiter")
        requireCard(other == "none" || other.length <= 64, CardFailure.EVIDENCE, "fact-other")
        requireCard(kind != "RELATION" || other != "none", CardFailure.EVIDENCE, "relation-target")
        if (other.matches(Regex("[sM][1-9][0-9]*"))) {
            requireCard(other in validKeys, CardFailure.EVIDENCE, "fact-other-key")
        }
        val mode = obj.field("mode").trim()
        requireCard(mode in MODES, CardFailure.EVIDENCE, "fact-mode")
        val polarity = obj.field("polarity").trim()
        requireCard(polarity in POLARITIES, CardFailure.EVIDENCE, "fact-polarity")
        val anchorsJson = obj.optJSONArray("anchors") ?: throw CardRejected(
            CardFailure.EVIDENCE, "fact-anchors",
        )
        requireCard(anchorsJson.length() in 1..8, CardFailure.EVIDENCE, "fact-anchor-count")
        val anchors = ArrayList<AnchorInput>(anchorsJson.length())
        val located = ArrayList<EvidenceLocator.Located>(anchorsJson.length())
        for (i in 0 until anchorsJson.length()) {
            val anchor = anchorsJson.optJSONObject(i)
                ?: throw CardRejected(CardFailure.EVIDENCE, "fact-anchor-shape")
            anchor.requireFields("at", "quote")
            val at = anchor.field("at").trim()
            requireCard(at in keys, CardFailure.EVIDENCE, "fact-anchor-at")
            val quote = anchor.field("quote").trim()
            requireCard(quote.isNotEmpty() && quote.length <= 160, CardFailure.EVIDENCE, "fact-anchor-quote")
            val hit = EvidenceLocator.locate(paragraphs, keys.getValue(at), quote)
                ?: throw CardRejected(CardFailure.EVIDENCE, "fact-anchor-locate")
            anchors.add(AnchorInput(at, quote))
            located.add(hit)
        }
        val ambiguous = located.any { it.ambiguous }
        val support = when {
            ambiguous -> "CONTESTED"
            polarity == "UNCERTAIN" -> "CONTESTED"
            mode == "CONJECTURE" -> "INFERRED"
            mode == "OTHER_REPORT" -> "REPORTED"
            else -> "DIRECT"
        }
        val locator = when {
            located.any { it.method == "NORMALIZED" } -> "NORMALIZED"
            located.any { it.method == "REALIGNED" } -> "REALIGNED"
            else -> "EXACT"
        }
        return FactInput(sub, kind, value, other, mode, polarity, anchors, located, support, polarity, locator, ambiguous)
    }

    private fun mentionSchema(defs: MutableMap<String, JSONObject>) = objectSchema(linkedMapOf(
        "key" to stringSchema(),
        "surface" to stringSchema(),
        "at" to atSchema(defs),
        "quote" to stringSchema(),
    ))

    private fun factSchema(defs: MutableMap<String, JSONObject>) = objectSchema(linkedMapOf(
        "sub" to stringSchema(),
        "kind" to stringSchema(KINDS),
        "value" to stringSchema(),
        "other" to stringSchema(),
        "mode" to stringSchema(MODES),
        "polarity" to stringSchema(POLARITIES),
        "anchors" to JSONObject()
            .put("type", "array")
            .put("minItems", 1)
            .put("maxItems", 8)
            .put("items", objectSchema(linkedMapOf(
                "at" to atSchema(defs),
                "quote" to stringSchema(),
            ))),
    ))

    /** 长章 at 枚举只展开一次，两个 Loose 卡片共用同一个 $defs/$ref。 */
    private fun atSchema(defs: MutableMap<String, JSONObject>): JSONObject =
        CardShape.Shared("obs_at_${chapterKey()}", CardShape.Text(keys.keys)).schema(defs)

    private fun objectSchema(properties: Map<String, JSONObject>) = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject(properties))
        .put("required", JSONArray(properties.keys))
        .put("additionalProperties", false)

    private fun stringSchema(values: Collection<String> = emptyList()) = JSONObject()
        .put("type", "string")
        .apply { if (values.isNotEmpty()) put("enum", JSONArray(values)) }

    private fun chapterKey() = "c${chapter.chapterIndex + 1}"

    private companion object {
        val KINDS = listOf(
            "SURFACE", "ALIAS_EQUAL", "NOT_SAME", "GENDER", "AGE", "APPEARANCE",
            "ROLE", "OCCUPATION", "RELATION", "EVENT", "VOICE_STATE", "CAST_CLASS",
        )
        val MODES = listOf("NARRATION", "SELF_REPORT", "OTHER_REPORT", "CONJECTURE")
        val POLARITIES = listOf("AFFIRM", "DENY", "UNCERTAIN")
    }
}

/**
 * 1B + 2 → 兼容既有身份收敛器的单章观察包。
 * 只投影已在原文定位的证物；`verified` 仅由强资格（明示肯定且非传闻/否定/模仿）导出。
 */
internal object ObservationProjection {

    private data class SpeechSpan(val paragraph: Int, val start: Int, val end: Int)

    fun build(
        directions: LineDirectionPayload,
        observation: ObservationPayload,
        chapterIndex: Int,
        paragraphs: List<io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph>,
        segments: List<RaSegment> = emptyList(),
        bareWords: Set<String> = emptySet(),
        specialWords: Set<String> = emptySet(),
    ): Stage2Payload {
        val seqMap = LinkedHashMap<Int, String>()
        directions.lines.forEach { line -> seqMap[line.seq] = line.localKey }
        fun classify(name: String): String = when {
            name in specialWords -> "特殊"
            name in bareWords -> "路人"
            else -> ""
        }
        val mentionSpeakers = observation.mentions.map { mention ->
            val gender = observation.facts.firstOrNull {
                it.sub == mention.key && it.kind == "GENDER" && it.support == "DIRECT" && it.assertion == "AFFIRM"
            }?.value.orEmpty()
            val age = observation.facts.firstOrNull {
                it.sub == mention.key && it.kind == "AGE" && it.support == "DIRECT" && it.assertion == "AFFIRM"
            }?.value.orEmpty()
            Stage2Speaker(
                key = mention.key,
                name = mention.surface,
                roleType = classify(mention.surface).ifBlank { "核心" },
                gender = gender,
                ageBand = age,
                genderSource = if (gender.isNotBlank()) "explicit" else "casting_default",
                ageSource = if (age.isNotBlank()) "explicit" else "casting_default",
            )
        }
        val directionSpeakers = directions.speakers.map { speaker ->
            val gender = observation.facts.firstOrNull {
                it.sub == speaker.localKey && it.kind == "GENDER" && it.support == "DIRECT" && it.assertion == "AFFIRM"
            }?.value.orEmpty()
            val age = observation.facts.firstOrNull {
                it.sub == speaker.localKey && it.kind == "AGE" && it.support == "DIRECT" && it.assertion == "AFFIRM"
            }?.value.orEmpty()
            val role = observation.facts.firstOrNull {
                it.sub == speaker.localKey && it.kind == "CAST_CLASS" && it.support == "DIRECT" && it.assertion == "AFFIRM"
            }?.value?.takeIf { it in setOf("核心", "路人", "特殊") }
            val classified = classify(speaker.name).ifBlank { role.orEmpty() }
            Stage2Speaker(
                key = speaker.localKey,
                name = speaker.name,
                aliases = speaker.surfaces.drop(1),
                roleType = classified,
                gender = gender,
                ageBand = age,
                genderSource = if (gender.isNotBlank()) "explicit" else "casting_default",
                ageSource = if (age.isNotBlank()) "explicit" else "casting_default",
            )
        }
        val uSpeakers = directions.lines.filter { it.localKey.startsWith("U") }.map { line ->
            Stage2Speaker(line.localKey, "", genderSource = "casting_default", ageSource = "casting_default")
        }
        val textByParagraph = paragraphs.associate { it.index to it.text }
        val nameByKey = HashMap<String, String>()
        directions.speakers.forEach { nameByKey[it.localKey] = it.name }
        observation.mentions.forEach { nameByKey[it.key] = it.surface }
        val spans = speechSpansBySeq(directions, paragraphs, segments)
        val evidence = observation.facts.flatMap { fact ->
            val rows = ArrayList<Stage2Evidence>(2)
            toEvidence(fact, chapterIndex, textByParagraph, nameByKey, spans)?.let(rows::add)
            mirrorToSpeaker(fact, nameByKey)
                ?.let { mirrored -> toEvidence(mirrored, chapterIndex, textByParagraph, nameByKey, spans) }
                ?.let(rows::add)
            rows.distinctBy { it.subjectKey to it.objectText }
        }
        return Stage2Payload(seqMap, directionSpeakers + uSpeakers, mentionSpeakers, evidence)
    }

    /**
     * ALIAS_EQUAL/NOT_SAME 是对称的。真模型会把主体写成仅提及人 M、把另一端写成本章发话人 s；
     * 只给 M 记证据会让发话人另行建档，跨章别名链在前台单章路径上断成两副声线。
     * 这里给发话人补一条同源同锚证据，让两个端点都走既有强证门；是否成立仍由原文谓词双端核验。
     */
    private fun mirrorToSpeaker(fact: FactInput, nameByKey: Map<String, String>): FactInput? {
        if (fact.kind !in setOf("ALIAS_EQUAL", "NOT_SAME")) return null
        if (!fact.sub.matches(Regex("M[1-9][0-9]*"))) return null
        val speakerKey = fact.other.trim().takeIf { it.matches(Regex("s[1-9][0-9]*")) } ?: return null
        val mentionName = nameByKey[fact.sub]?.trim().orEmpty()
        val speakerName = nameByKey[speakerKey]?.trim().orEmpty()
        if (mentionName.isEmpty() || speakerName.isEmpty() || mentionName == speakerName) return null
        // value 必须是两端之一；矛盾值（M1=张三、other=s1(青衣客)、value=王五）不得盲目镜像。
        val value = fact.value.trim()
        if (value != mentionName && value != speakerName) return null
        return fact.copy(sub = speakerKey, value = mentionName, other = "none")
    }

    private fun toEvidence(
        fact: FactInput,
        chapterIndex: Int,
        textByParagraph: Map<Int, String>,
        nameByKey: Map<String, String>,
        speechSpans: Map<String, List<SpeechSpan>>,
    ): Stage2Evidence? {
        val anchor = fact.located.firstOrNull() ?: return null
        val type = when (fact.kind) {
            "ALIAS_EQUAL" -> RaEvidenceType.ALIAS_EQUAL
            "NOT_SAME" -> RaEvidenceType.CONTRADICTION
            "RELATION" -> RaEvidenceType.RELATION
            "VOICE_STATE" -> RaEvidenceType.VOICE_STATE
            "APPEARANCE" -> RaEvidenceType.APPEARANCE
            else -> RaEvidenceType.ATTRIBUTE
        }
        // 端点规范化只服务身份事实：OCCUPATION 等属性事实的 value 是职业/身份词，
        // 不能被 other 指向的在场者姓名改写。
        val isIdentity = type == RaEvidenceType.ALIAS_EQUAL || type == RaEvidenceType.CONTRADICTION
        val endpoints = if (isIdentity) identityEndpoints(fact, nameByKey) else null
        // 身份事实端点矛盾（endpoints == null）时不得回退拾取 fact.other 作 objectKey：
        // 下游 mergeSpeakers 会按 objectKey 跨人合并。
        val objectKey = when {
            isIdentity -> endpoints?.objectKey
            else -> fact.other.trim().takeIf {
                it.matches(Regex("[sM][1-9][0-9]*")) && it != fact.sub
            }
        }
        val otherText = when {
            objectKey != null -> nameByKey[objectKey].orEmpty()
            fact.other.matches(Regex("[sM][1-9][0-9]*")) -> ""
            fact.other != "none" -> fact.other
            else -> ""
        }
        // objectText 只存人类可读文本；RELATION/VOICE_STATE 的结构编码只在
        // ObservationAssembly.buildEvidence 做一次，禁止双拼。
        val objectText = when (type) {
            RaEvidenceType.RELATION, RaEvidenceType.VOICE_STATE -> otherText
            else -> endpoints?.objectName ?: fact.value
        }
        val verified = when (type) {
            RaEvidenceType.ALIAS_EQUAL -> strongIdentity(fact, textByParagraph, nameByKey, speechSpans)
            RaEvidenceType.CONTRADICTION -> strongIdentity(fact, textByParagraph, nameByKey, speechSpans, denial = true)
            else -> false
        }
        val support = if (!verified && type in setOf(RaEvidenceType.CONTRADICTION, RaEvidenceType.ALIAS_EQUAL) &&
            fact.support == "DIRECT") "CONTESTED" else fact.support

        return Stage2Evidence(
            type = type,
            kind = fact.kind,
            subjectKey = fact.sub,
            objectKey = objectKey,
            objectText = objectText,
            chapter = chapterIndex + 1,
            paragraphIndex = anchor.paragraph,
            start = anchor.start,
            end = anchor.end,
            quote = anchor.raw,
            detail = fact.value,
            scope = RaEvidenceScope.MAIN_TEXT,
            verified = verified,
            locator = fact.locator,
            support = support,
            assertion = if (verified && fact.kind == "NOT_SAME") "DENY" else fact.assertion,
            anchorsJson = JSONArray(fact.anchors.zip(fact.located).map { (asked, hit) ->
                JSONObject().put("at", asked.at).put("p", hit.paragraph).put("start", hit.start)
                    .put("end", hit.end).put("quote", hit.raw).put("method", hit.method)
                    .put("ambiguous", hit.ambiguous).put("kind", fact.kind).put("mode", fact.mode)
                    .put("subject", nameByKey[fact.sub].orEmpty())
                    .put("context", contextAround(hit, textByParagraph))
            }).toString(),
        )
    }

    /**
     * ALIAS_EQUAL/NOT_SAME 的两端规范化：真模型会把 `other` 填成 `sub` 自己，也会把
     * 已知另一端写进 `value`。自指键按 none 处理；`value` 若等于主体本名，改用另一端键的现场名。
     * 端点必须自洽：other 指向他人时 value 只能是该他人或主体本名，否则拒收强证。
     * 只决定比较哪两个名字，是否成立仍由原文谓词双端核验决定。
     */
    private data class IdentityEndpoints(val subjectName: String, val objectName: String, val objectKey: String?)

    private fun identityEndpoints(fact: FactInput, names: Map<String, String>): IdentityEndpoints? {
        val subjectName = names[fact.sub]?.trim().orEmpty()
        if (subjectName.isEmpty()) return null
        val other = fact.other.trim()
        val objectKey = other.takeIf { it.matches(Regex("[sM][1-9][0-9]*")) && it != fact.sub }
        val otherName = objectKey?.let { names[it]?.trim() }.orEmpty()
        val value = fact.value.trim()
        // 模型自相矛盾（sub=青衣客、value=张三、other=李四）：直接拒收，矛盾 objectKey 也不得外泄。
        if (objectKey != null && otherName.isNotEmpty() && value.isNotEmpty() &&
            value != subjectName && value != otherName
        ) return null
        val objectName = when {
            value.isNotEmpty() && value != subjectName -> value
            otherName.isNotEmpty() && otherName != subjectName -> otherName
            else -> return null
        }
        return IdentityEndpoints(subjectName, objectName, objectKey)
    }

    /**
     * 身份等同的强资格：明示肯定、非传闻/否定/模仿，且引文里有等同谓词。
     * 自述必须落在 sub 本人的 1B 发话段内；叙述等同必须在本句看到主体称呼与客体值两侧，
     * 防止同段旁人窃取“我叫X”或把别人的引语当主体自述。
     */
    private val indirect = Regex("传闻|据说|听说|有人说|猜|以为|可能|难道|是否|冒充|假扮|模仿|学着|假装|无法证实|没有证据|转述|代读|重复别人的话")
    private val equal = "就是|正是|即是?|名叫|本名(?:是)?|原名(?:是)?|也叫|又叫|又称|也称|人称|外号(?:是)?|绰号(?:是)?|化名(?:为)?|乃是|叫作|叫做|叫|是"
    private val distinct = "绝不是|并不是|并非|不是|绝非|不等于"
    private val address = Regex("(?:对|向|问|朝|冲|跟|给|喊)(?:着|了)?$")

    private fun strongIdentity(
        fact: FactInput,
        text: Map<Int, String>,
        names: Map<String, String>,
        spans: Map<String, List<SpeechSpan>>,
        denial: Boolean = false,
    ): Boolean {
        if (fact.support != "DIRECT" || fact.ambiguous || !denial && fact.assertion != "AFFIRM" ||
            denial && fact.assertion == "UNCERTAIN") return false
        val endpoints = identityEndpoints(fact, names) ?: return false
        val name = endpoints.subjectName
        val obj = endpoints.objectName
        if (obj == name) return false
        val objectName = Regex.escape(obj)
        // 宾语必须在谓词后占据完整称呼位置；不能把「平树生」截成「平树」。
        val end = "(?=$|[。！？!?、，,；;：:\\s”’」』\"）)])"
        if (fact.located.any { indirect.containsMatchIn(sentenceAround(it, text)) }) return false
        return fact.located.any { hit ->
            val paragraph = text[hit.paragraph] ?: return@any false
            val sentence = sentenceAround(hit, text)
            if (sentence.contains('？') || sentence.contains('?')) return@any false
            val own = spans[fact.sub].orEmpty().singleOrNull {
                it.paragraph == hit.paragraph && hit.start >= it.start && hit.end <= it.end
            }
            if (!denial && (fact.mode == "SELF_REPORT" || "我叫" in sentence || "我是" in sentence)) {
                if (own == null || Regex("不是|并非|并未|别以为").containsMatchIn(sentence)) return@any false
                val speech = paragraph.substring(own.start, own.end)
                val declared = Regex("我(?:叫|是)$objectName$end").find(speech) ?: return@any false
                val from = own.start + declared.range.first
                val until = own.start + declared.range.last + 1
                if (hit.start >= until || hit.end <= from || quoteDepth(paragraph, from) > 1) return@any false
                val cue = paragraph.substring(0, own.start).takeLast(100).substringAfterLast('”')
                val prior = if (cue.isBlank()) text[hit.paragraph - 1].orEmpty().takeLast(100) else cue
                // 1B 归属是必要而非充分条件：还需原句引导或独立主体锚，不凭单个模型自证。
                val hitName = prior.lastIndexOf(name)
                if (hitName < 0 || address.containsMatchIn(prior.substring(0, hitName))) return@any false
                val between = prior.substring(hitName + name.length)
                return@any !indirect.containsMatchIn(prior) && !Regex("[。！？!?]|(?:替|冒用|模仿)").containsMatchIn(between)
            }
            if (fact.mode != "NARRATION" || insideQuotes(paragraph, hit.start)) return@any false
            val predicate = if (denial) distinct else equal
            val exactName = Regex.escape(name)
            // 等同关系可反向表述；仍要求两端是同一个谓词的主宾，不接受任意两处姓名。
            val pairs = listOf(exactName to objectName, objectName to exactName)
            val pattern = Regex(pairs.joinToString("|") { (left, right) ->
                "$left\\s*(?:$predicate)\\s*(?:[^。！？、，,；;：:\\s”’」』]{1,12}的)?$right$end"
            })
            pattern.findAll(paragraph).any { match ->
                val start = match.range.first
                val prefix = paragraph.substring(0, start).takeLast(100).substringAfterLast('。').trimEnd()
                hit.start <= match.range.last && hit.end > start &&
                    !insideQuotes(paragraph, start) && !address.containsMatchIn(prefix) &&
                    !Regex("认为|听见|说|坚称|怀疑|问|假装|把|将|误当|传言").containsMatchIn(prefix) &&
                    (denial || !Regex("并非|不是|并未|不等于|绝不").containsMatchIn(match.value))
            }
        }
    }

    private fun contextAround(hit: EvidenceLocator.Located, text: Map<Int, String>): String {
        val paragraph = text[hit.paragraph] ?: return hit.raw
        return paragraph.substring((hit.start - 48).coerceAtLeast(0), (hit.end + 48).coerceAtMost(paragraph.length))
    }

    private fun insideQuotes(text: String, offset: Int): Boolean = quoteDepth(text, offset) > 0

    private fun quoteDepth(text: String, offset: Int): Int {
        var depth = 0
        var i = 0
        while (i < text.length && i < offset) {
            when (text[i]) {
                '“', '‘', '「', '『' -> depth++
                '”', '’', '」', '』' -> if (depth > 0) depth--
            }
            i++
        }
        return depth
    }

    private fun sentenceAround(hit: EvidenceLocator.Located, textByParagraph: Map<Int, String>): String {
        val paragraph = textByParagraph[hit.paragraph] ?: return ""
        var start = hit.start
        while (start > 0 && paragraph.getOrNull(start - 1)?.let { it !in "。！？!?；;\n" } == true) start--
        var end = hit.end
        while (end < paragraph.length && paragraph[end] !in "。！？!?；;\n") end++
        return paragraph.substring(start, end)
    }

    /** 1B 的 sJ → 真实台词 span；没有传 1A 段时按本章引号顺序回退（仅用于纯函数夹具）。 */
    private fun speechSpansBySeq(
        directions: LineDirectionPayload,
        paragraphs: List<io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph>,
        segments: List<RaSegment>,
    ): Map<String, List<SpeechSpan>> {
        val ordered = if (segments.isNotEmpty()) {
            segments.filter { it.roleType != SpeechRoleType.Narrator }
                .sortedWith(compareBy({ it.paragraphIndex }, { it.start }))
                .map { SpeechSpan(it.paragraphIndex, it.start, it.end) }
        } else {
            val out = ArrayList<SpeechSpan>()
            paragraphs.sortedBy { it.index }.forEach { paragraph ->
                QuoteSpeechRules.quoteSpans(paragraph.text).forEach { span ->
                    out.add(SpeechSpan(paragraph.index, span.first, span.last + 1))
                }
            }
            out
        }
        return directions.lines.filter { it.localKey.startsWith('s') && it.seq - 1 in ordered.indices }
            .groupBy({ it.localKey }, { ordered[it.seq - 1] })
    }
}
