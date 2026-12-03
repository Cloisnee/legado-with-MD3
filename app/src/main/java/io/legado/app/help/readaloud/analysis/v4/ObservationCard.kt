package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.CardShape
import io.legado.app.help.readaloud.analysis.requireCard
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
)

/**
 * 阶段 2：只记录本章看到了什么。发话人来自 1B 冻结索引，本卡不再返回 answers/seqMap。
 * 外壳或数组坏 = 整章协议失败；单条坏叶记录只隔离本记录及依赖它的记录。
 */
internal class ObservationCard(
    private val chapter: BatchAnalysisRunner.ChapterText,
    private val directions: LineDirectionPayload,
    private val segments: List<RaSegment>,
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

    fun shape(cardKey: String = chapterKey()): CardShape.Fields {
        val mention = CardShape.LooseObject(mentionSchema(cardKey, keys.keys))
        val fact = CardShape.LooseObject(factSchema(cardKey, keys.keys))
        return CardShape.Fields(linkedMapOf(
            "mentions" to CardShape.Items(mention),
            "facts" to CardShape.Items(fact),
        ))
    }

    fun decode(card: JSONObject): ObservationPayload {
        val mentionArray = card.optJSONArray("mentions") ?: throw io.legado.app.help.readaloud.analysis.CardRejected(
            CardFailure.SHAPE, "mentions",
        )
        val factArray = card.optJSONArray("facts") ?: throw io.legado.app.help.readaloud.analysis.CardRejected(
            CardFailure.SHAPE, "facts",
        )
        val issues = ArrayList<String>()
        val rawMentions = ArrayList<MentionInput>()
        val mentionKeys = HashSet<String>()
        val duplicateMentions = HashSet<String>()
        for (i in 0 until mentionArray.length()) {
            val obj = mentionArray.optJSONObject(i) ?: run {
                issues.add("mention:#${i + 1}:shape"); continue
            }
            runCatching { parseMention(obj) }.onSuccess { mention ->
                if (!mentionKeys.add(mention.key)) {
                    duplicateMentions.add(mention.key)
                    issues.add("mention:${mention.key}:duplicate")
                }
                rawMentions.add(mention)
            }.onFailure { issues.add("mention:#${i + 1}:${(it as? io.legado.app.help.readaloud.analysis.CardRejected)?.issue ?: "bad"}") }
        }
        val mentions = rawMentions.filterNot { it.key in duplicateMentions }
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
                issues.add("fact:#${i + 1}:${(error as? io.legado.app.help.readaloud.analysis.CardRejected)?.issue ?: "bad"}")
                null
            } ?: continue
            if (fact.support == "CONTESTED") degraded++
            accepted.add(fact)
        }
        return ObservationPayload(mentions, accepted, accepted.size, degraded, discarded, issues)
    }

    private fun parseMention(obj: JSONObject): MentionInput {
        val key = obj.optString("key").trim()
        requireCard(key.matches(Regex("M[1-9][0-9]*")), CardFailure.EVIDENCE, "mention-key")
        val surface = obj.optString("surface").trim()
        requireCard(surface.isNotEmpty() && surface.length <= 64, CardFailure.EVIDENCE, "mention-surface")
        val at = obj.optString("at").trim()
        requireCard(at in keys, CardFailure.EVIDENCE, "mention-at")
        val quote = obj.optString("quote").trim()
        requireCard(quote.isNotEmpty(), CardFailure.EVIDENCE, "mention-quote")
        val located = EvidenceLocator.locate(paragraphs, keys.getValue(at), quote)
            ?: throw io.legado.app.help.readaloud.analysis.CardRejected(CardFailure.EVIDENCE, "mention-locate")
        return MentionInput(key, surface, at, quote, located)
    }

    private fun parseFact(obj: JSONObject, validKeys: Set<String>): FactInput {
        val sub = obj.optString("sub").trim()
        requireCard(sub in validKeys, CardFailure.EVIDENCE, "fact-sub")
        val kind = obj.optString("kind").trim()
        requireCard(kind in KINDS, CardFailure.EVIDENCE, "fact-kind")
        val value = obj.optString("value").trim()
        requireCard(value.isNotEmpty() && value.length <= 120, CardFailure.EVIDENCE, "fact-value")
        val other = obj.optString("other").trim().ifEmpty { "none" }
        requireCard(other == "none" || other.length <= 64, CardFailure.EVIDENCE, "fact-other")
        if (other.matches(Regex("[sM][1-9][0-9]*"))) {
            requireCard(other in validKeys, CardFailure.EVIDENCE, "fact-other-key")
        }
        val mode = obj.optString("mode").trim()
        requireCard(mode in MODES, CardFailure.EVIDENCE, "fact-mode")
        val polarity = obj.optString("polarity").trim()
        requireCard(polarity in POLARITIES, CardFailure.EVIDENCE, "fact-polarity")
        val anchorsJson = obj.optJSONArray("anchors") ?: throw io.legado.app.help.readaloud.analysis.CardRejected(
            CardFailure.EVIDENCE, "fact-anchors",
        )
        requireCard(anchorsJson.length() in 1..8, CardFailure.EVIDENCE, "fact-anchor-count")
        val anchors = ArrayList<AnchorInput>(anchorsJson.length())
        val located = ArrayList<EvidenceLocator.Located>(anchorsJson.length())
        for (i in 0 until anchorsJson.length()) {
            val anchor = anchorsJson.optJSONObject(i)
                ?: throw io.legado.app.help.readaloud.analysis.CardRejected(CardFailure.EVIDENCE, "fact-anchor-shape")
            val at = anchor.optString("at").trim()
            requireCard(at in keys, CardFailure.EVIDENCE, "fact-anchor-at")
            val quote = anchor.optString("quote").trim()
            requireCard(quote.isNotEmpty() && quote.length <= 160, CardFailure.EVIDENCE, "fact-anchor-quote")
            val hit = EvidenceLocator.locate(paragraphs, keys.getValue(at), quote)
                ?: throw io.legado.app.help.readaloud.analysis.CardRejected(CardFailure.EVIDENCE, "fact-anchor-locate")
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

    private fun mentionSchema(cardKey: String, ats: Set<String>) = objectSchema(linkedMapOf(
        "key" to stringSchema(),
        "surface" to stringSchema(),
        "at" to stringSchema(ats),
        "quote" to stringSchema(),
    ))

    private fun factSchema(cardKey: String, ats: Set<String>) = objectSchema(linkedMapOf(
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
                "at" to stringSchema(ats),
                "quote" to stringSchema(),
            ))),
    ))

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

    fun build(
        directions: LineDirectionPayload,
        observation: ObservationPayload,
        chapterIndex: Int,
        paragraphs: List<io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph>,
    ): Stage2Payload {
        val seqMap = LinkedHashMap<Int, String>()
        directions.lines.forEach { line -> seqMap[line.seq] = line.localKey }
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
                roleType = "核心",
                gender = gender,
                ageBand = age,
                genderSource = if (gender.isNotBlank()) "explicit" else "default",
                ageSource = if (age.isNotBlank()) "explicit" else "default",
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
            }?.value?.takeIf { it in setOf("核心", "路人", "特殊") }.orEmpty()
            Stage2Speaker(
                key = speaker.localKey,
                name = speaker.name,
                aliases = speaker.surfaces.drop(1),
                roleType = role,
                gender = gender,
                ageBand = age,
                genderSource = if (gender.isNotBlank()) "explicit" else "default",
                ageSource = if (age.isNotBlank()) "explicit" else "default",
            )
        }
        val uSpeakers = directions.lines.filter { it.localKey.startsWith("U") }.map { line ->
            Stage2Speaker(line.localKey, "", genderSource = "default", ageSource = "default")
        }
        val textByParagraph = paragraphs.associate { it.index to it.text }
        val evidence = observation.facts.mapNotNull { fact -> toEvidence(fact, chapterIndex, textByParagraph) }
        return Stage2Payload(seqMap, directionSpeakers + uSpeakers, mentionSpeakers, evidence)
    }

    private fun toEvidence(
        fact: FactInput,
        chapterIndex: Int,
        textByParagraph: Map<Int, String>,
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
        val objectKey = fact.other.takeIf { it.matches(Regex("[sM][1-9][0-9]*")) }
        val objectText = when (type) {
            RaEvidenceType.RELATION -> "${fact.other}|${fact.value}|${objectKey.orEmpty()}"
            RaEvidenceType.VOICE_STATE -> "${fact.other}|${fact.value}"
            else -> fact.value
        }
        val verified = when (type) {
            RaEvidenceType.ALIAS_EQUAL -> strongIdentity(fact, textByParagraph)
            RaEvidenceType.CONTRADICTION -> fact.support == "DIRECT" && fact.assertion == "DENY"
            else -> fact.support == "DIRECT"
        }
        return Stage2Evidence(
            type = type,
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
            support = fact.support,
            assertion = fact.assertion,
            anchorsJson = JSONArray().apply {
                fact.anchors.forEach { input ->
                    put(JSONObject().put("at", input.at).put("quote", input.quote))
                }
            }.toString(),
        )
    }

    /**
     * 身份等同的强资格：明示肯定、非传闻/否定/模仿，且引文里有等同谓词；
     * 或自我介绍“我叫X”且本句发话人就是主体。
     */
    private fun strongIdentity(fact: FactInput, textByParagraph: Map<Int, String>): Boolean {
        if (fact.support != "DIRECT" || fact.assertion != "AFFIRM" || fact.ambiguous) return false
        val flags = Regex("传闻|据说|听说|猜|以为|可能|难道|是否|冒充|假扮|模仿|学着|假装|不是|并非|并未|无法证实|没有证据")
        if (fact.located.any { hit -> flags.containsMatchIn(sentenceAround(hit, textByParagraph)) }) return false
        val text = buildString {
            append(fact.anchors.joinToString(" ") { it.quote })
            append(' ').append(fact.value)
            fact.located.forEach { append(' ').append(sentenceAround(it, textByParagraph)) }
        }
        val verbs = Regex("就是|正是|即是?|名叫|本名|原名|也叫|又叫|又称|也称|人称|外号|绰号|化名|乃是|我叫|我是")
        return verbs.containsMatchIn(text)
    }

    private fun sentenceAround(hit: EvidenceLocator.Located, textByParagraph: Map<Int, String>): String {
        val paragraph = textByParagraph[hit.paragraph] ?: return ""
        var start = hit.start
        while (start > 0 && paragraph.getOrNull(start - 1)?.let { it !in "。！？!?；;\n" } == true) start--
        var end = hit.end
        while (end < paragraph.length && paragraph[end] !in "。！？!?；;\n") end++
        return paragraph.substring(start, end)
    }
}
