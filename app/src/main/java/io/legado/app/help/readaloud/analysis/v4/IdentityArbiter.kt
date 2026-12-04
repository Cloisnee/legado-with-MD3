package io.legado.app.help.readaloud.analysis.v4

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.ValidateOutcome
import io.legado.app.help.readaloud.analysis.queueRefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader

/** E/K 只在各题生效；候选历史证物不能冒充本章主体的陈述。 */
data class IdentityQuestion(
    val key: String,
    val chapterLabel: String,
    val speaker: RaLocalSpeaker,
    val evidence: List<RaEvidence>,
    val contextText: String,
    val candidates: List<RaCharacterCard>,
    val candidateEvidence: Map<String, List<RaEvidence>> = emptyMap(),
    val independentNames: Map<String, Set<String>> = emptyMap(),
) {
    internal val targets = candidates.take(5).mapIndexed { i, card -> "K${i + 1}" to card }.toMap()
    internal val exhibits = buildMap {
        fun append(rows: List<RaEvidence>, owner: String?) {
            for (row in rows.distinctBy { it.id }.sortedBy { it.id }) {
                put("E${size + 1}", Exhibit(row, owner))
            }
        }
        append(evidence, null)
        targets.forEach { (key, card) -> append(candidateEvidence[card.characterId].orEmpty(), key) }
    }
}

internal data class Exhibit(val row: RaEvidence, val owner: String?)

enum class IdentityUpdateOp { PROMOTE_NAME, ADD_ALIAS, ADD_TIMELINE, ADD_RELATION }
data class IdentityUpdate(val op: IdentityUpdateOp, val value: String, val evidenceIds: List<String>)

data class IdentityAnswer(
    val key: String,
    val verdict: RaVerdict,
    val characterId: String?,
    val confidence: Float,
    val reason: String,
    val evidenceQuotes: List<String>,
    val modelId: String = "",
    val evidenceIds: List<String> = emptyList(),
    val updates: List<IdentityUpdate> = emptyList(),
)

interface IdentityArbiter {
    suspend fun decide(bookKey: String, questions: List<IdentityQuestion>): List<IdentityAnswer>?

    suspend fun decide(bookKey: String, questions: List<IdentityQuestion>, context: AiSchedulerContext?): List<IdentityAnswer>? =
        decide(bookKey, questions)
}

class AiIdentityArbiter(
    private val aiModels: AiModelRepository,
    private val ai: AiSpeechClient,
    private val configStore: AnalysisConfigStore,
    private val cardProjector: CharacterCardProjector,
) : IdentityArbiter {
    override suspend fun decide(bookKey: String, questions: List<IdentityQuestion>) = decide(bookKey, questions, null)

    override suspend fun decide(
        bookKey: String, questions: List<IdentityQuestion>, context: AiSchedulerContext?,
    ): List<IdentityAnswer>? {
        if (questions.isEmpty()) return emptyList()
        val refs = aiModels.queueRefs("resolve")
        if (refs.isEmpty()) return null
        val user = buildString {
            questions.forEach { q ->
                appendLine("[${q.key}] ${q.chapterLabel}现场人物：${q.speaker.primaryName}（${q.speaker.surfaceNames.joinToString("、")}）")
                q.targets.forEach { (key, card) -> appendLine("$key：${cardProjector.toResolverText(card, q.evidence)}") }
                q.exhibits.forEach { (key, exhibit) ->
                    val row = exhibit.row
                    val label = exhibit.owner ?: "本题主体"
                    val anchors = runCatching { JSONArray(row.anchorsJson) }.getOrNull()
                    val contextByAnchor = if (anchors == null) emptyList() else (0 until anchors.length()).mapNotNull { i ->
                        anchors.optJSONObject(i)?.optString("context")?.takeIf(String::isNotBlank)
                    }
                    appendLine("$key $label 章${row.sourceChapter} 段${row.paragraphIndex + 1} " +
                        "${row.type.storageValue}/${row.support}/${row.assertion} 对象=${row.objectText} 原文=${row.excerpt}")
                    contextByAnchor.distinct().forEach { appendLine("  上下文：$it") }
                }
                if (q.contextText.isNotBlank()) appendLine("本章语境：${q.contextText}")
            }
        }
        var usedModel = ""
        return ai.completeValidated(
            refs = refs,
            system = V4Prompts.resolve(configStore.load().resolvePrompt),
            promptFactory = { failure -> if (failure.isBlank()) user else "$user\n上份外壳不合格：$failure。请整份重新填写。" },
            logTag = "裁决", context = context, onModelUsed = { usedModel = it },
        ) { raw -> validateIdentityDecisions(raw, questions) }?.map { it.copy(modelId = usedModel) }
    }
}

fun validateIdentityDecisions(raw: String, questions: List<IdentityQuestion>): ValidateOutcome<List<IdentityAnswer>> {
    val body = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    // JSONObject alone accepts duplicate keys (last wins). A duplicate in one independently
    // decodable row invalidates that row, while envelope errors use the existing retry path.
    val root = runCatching { decodeDecisionEnvelope(body) }.getOrNull()
        ?: return ValidateOutcome(null, "decisions 外壳无效")
    val byKey = root.filterNotNull().groupBy { it.opt("q") as? String }
    val results = questions.map { q ->
        val row = byKey[q.key]?.singleOrNull()
        fun unknown(reason: String) = IdentityAnswer(q.key, RaVerdict.UNKNOWN, null, 0f, reason, emptyList())
        if (row == null) return@map unknown("缺答或重复题号")
        val verdict = (row.opt("verdict") as? String)?.let { token -> RaVerdict.entries.firstOrNull { it.name == token } }
            ?: return@map unknown("非法裁决")
        val confidence = (row.opt("confidence") as? Number)?.toDouble()?.takeIf { it in 0.0..1.0 }
            ?: return@map unknown("置信度无效")
        val targetKey = row.opt("target") as? String
        val candidate = q.targets[targetKey]
        val exhibits = q.evidenceSelection(row.optJSONArray("evidence")) ?: return@map unknown("证物越权或格式无效")
        val local = exhibits.filter { it.owner == null && it.row.subjectLocalId == q.speaker.id }.map { it.row }
        val targetNames = candidate?.let { q.independentNames[it.characterId] }.orEmpty()
        val strong = local.any {
            it.verified && it.scope == RaEvidenceScope.MAIN_TEXT && it.support == "DIRECT" &&
                RaNameUtils.normalize(it.objectText) in targetNames &&
                (it.type == RaEvidenceType.ALIAS_EQUAL && it.assertion == "AFFIRM" && verdict == RaVerdict.SAME ||
                    it.type == RaEvidenceType.CONTRADICTION && it.assertion == "DENY" && verdict == RaVerdict.DIFFERENT)
        }
        val candidateAnchor = exhibits.any { exhibit ->
            exhibit.owner == targetKey && exhibit.row.support == "DIRECT" && exhibit.row.assertion == "AFFIRM" &&
                targetNames.any { name -> name in RaNameUtils.normalize(exhibit.row.excerpt) ||
                    name in RaNameUtils.normalize(exhibit.row.anchorsMetadata()?.optString("context").orEmpty()) }
        }
        if (verdict == RaVerdict.UNKNOWN && targetKey != "none" ||
            verdict == RaVerdict.SAME && (candidate == null || confidence < 0.75 || !strong || !candidateAnchor) ||
            verdict == RaVerdict.DIFFERENT && (candidate == null || !strong)) return@map unknown("缺少对应端点的有效证物")
        val updates = row.optJSONArray("updates")?.let { array ->
            (0 until array.length()).mapNotNull { i ->
                val update = array.optJSONObject(i) ?: return@mapNotNull null
                val op = IdentityUpdateOp.entries.firstOrNull { it.name == update.opt("op") } ?: return@mapNotNull null
                val value = (update.opt("value") as? String)?.trim()?.takeIf { it.isNotBlank() && it.length <= 120 }
                    ?: return@mapNotNull null
                val support = q.evidenceSelection(update.optJSONArray("evidence"))?.takeIf { list ->
                    list.isNotEmpty() && list.all { it.owner == null && it.row.subjectLocalId == q.speaker.id }
                } ?: return@mapNotNull null
                IdentityUpdate(op, value, support.map { it.row.id }.sorted())
            }.distinct()
        }.orEmpty()
        IdentityAnswer(q.key, verdict, candidate?.characterId, confidence.toFloat(),
            (row.opt("reason") as? String).orEmpty().take(200), exhibits.map { it.row.excerpt },
            evidenceIds = exhibits.map { it.row.id }.distinct(), updates = updates)
    }
    return ValidateOutcome(results)
}

private fun IdentityQuestion.evidenceSelection(array: JSONArray?): List<Exhibit>? {
    if (array == null) return null
    return (0 until array.length()).map { exhibits[array.opt(it) as? String] ?: return null }.distinctBy { it.row.id }
}

private fun decodeDecisionEnvelope(body: String): List<JSONObject?> = JsonReader(StringReader(body)).use { json ->
    json.strictness = Strictness.STRICT
    json.nestingLimit = 16
    json.beginObject()
    require(json.nextName() == "decisions")
    json.beginArray()
    val rows = buildList {
        while (json.hasNext()) {
            var duplicates = false
            val item = readDecisionValue(json) { duplicates = true } as? JSONObject
            // Keep the question id for duplicate accounting, but strip the invalid row's actions.
            add(if (duplicates && item != null) JSONObject().put("q", item.opt("q")) else item)
        }
    }
    json.endArray()
    json.endObject()
    require(json.peek() == JsonToken.END_DOCUMENT)
    rows
}

private fun readDecisionValue(json: JsonReader, duplicate: () -> Unit): Any = when (json.peek()) {
    JsonToken.BEGIN_OBJECT -> JSONObject().apply {
        json.beginObject()
        while (json.hasNext()) {
            val key = json.nextName()
            val value = readDecisionValue(json, duplicate)
            if (!has(key)) put(key, value) else duplicate()
        }
        json.endObject()
    }
    JsonToken.BEGIN_ARRAY -> JSONArray().apply {
        json.beginArray()
        while (json.hasNext()) put(readDecisionValue(json, duplicate))
        json.endArray()
    }
    JsonToken.STRING -> json.nextString()
    JsonToken.NUMBER -> json.nextDouble()
    JsonToken.BOOLEAN -> json.nextBoolean()
    JsonToken.NULL -> { json.nextNull(); JSONObject.NULL }
    else -> error("Invalid JSON")
}
