package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.data.repository.AiModelRepository
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.fourstage.FourStageJson
import io.legado.app.help.readaloud.fourstage.FourStagePrompts
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.ValidateOutcome
import io.legado.app.help.readaloud.analysis.queueRefs
import org.json.JSONArray
import org.json.JSONObject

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
    val cannotCharacterIds: Set<String> = emptySet(),
    val cannotPairs: Set<Pair<String, String>> = emptySet(),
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
        val questionsJson = org.json.JSONArray()
        questions.forEach { q ->
            val candidates = org.json.JSONArray()
            q.targets.forEach { (key, card) ->
                candidates.put(org.json.JSONObject().apply {
                    put("candidateKey", key.lowercase())
                    put("name", card.displayName)
                    put("profile", cardProjector.toResolverText(card, q.evidence))
                })
            }
            val proofs = org.json.JSONArray()
            q.exhibits.entries.forEachIndexed { index, (_, exhibit) ->
                val row = exhibit.row
                proofs.put(org.json.JSONObject().apply {
                    put("proofKey", "p${index + 1}")
                    put("source", if (exhibit.owner == null) "本章" else "候选")
                    exhibit.owner?.let { put("candidateKey", it.lowercase()) }
                    put("grade", row.grade)
                    put("state", row.state)
                    put("excerpt", row.excerpt)
                    put("chapterLabel", "第${row.sourceChapter}章")
                })
            }
            questionsJson.put(org.json.JSONObject().apply {
                put("questionId", q.key)
                put("subject", q.speaker.localKey)
                put("subjectSummary", "${q.chapterLabel}现场人物：${q.speaker.primaryName}（${q.speaker.surfaceNames.joinToString("、")}）")
                put("candidates", candidates)
                put("proofs", proofs)
                put("constraints", org.json.JSONArray().apply {
                    q.targets.filterValues { it.characterId in q.cannotCharacterIds }.keys.forEach { key ->
                        put(org.json.JSONObject().put("kind", "CANNOT").put("candidateKey", key.lowercase()))
                    }
                    val keysById = q.targets.entries.associate { it.value.characterId to it.key.lowercase() }
                    q.cannotPairs.forEach { (a, b) ->
                        val left = keysById[a]; val right = keysById[b]
                        if (left != null && right != null) put(org.json.JSONObject().put("kind", "CANNOT")
                            .put("leftCandidateKey", left).put("rightCandidateKey", right))
                    }
                })
            })
        }
        val user = org.json.JSONObject().put("chapters", org.json.JSONObject().put("c1",
            org.json.JSONObject().put("questions", questionsJson))).toString()
        var usedModel = ""
        return ai.completeValidated(
            refs = refs,
            system = configStore.load().resolvePrompt.ifBlank { FourStagePrompts.DEFAULT_S3 },
            promptFactory = { failure -> if (failure.isBlank()) user else "$user\n上份外壳不合格：$failure。请整份重新填写。" },
            logTag = "裁决", context = context, onModelUsed = { usedModel = it },
        ) { raw -> validateFourStageDecisions(raw, questions) }?.map { it.copy(modelId = usedModel) }
    }
}

/** 历史测试调用的输入适配；生产只发 v1.1，所有裁决共用 ResolveContract。 */
fun validateIdentityDecisions(raw: String, questions: List<IdentityQuestion>): ValidateOutcome<List<IdentityAnswer>> {
    val normalized = runCatching {
        val (json, duplicates) = FourStageJson.decodeObject(raw)
        if (duplicates.isNotEmpty()) return ValidateOutcome(null, "重复 JSON 键")
        val root = JSONObject(json)
        if (root.has("chapters")) json else {
            val old = root.optJSONArray("decisions") ?: return ValidateOutcome(null, "缺少 decisions 数组")
            val rows = JSONArray()
            for (i in 0 until old.length()) {
                val row = old.optJSONObject(i) ?: continue
                rows.put(JSONObject().apply {
                    put("questionId", row.optString("q")); put("verdict", row.opt("verdict"))
                    put("candidateKey", row.optString("target").lowercase()); put("confidence", row.opt("confidence"))
                    put("reason", row.optString("reason"))
                    put("proofKeys", JSONArray().apply {
                        val proofs = row.optJSONArray("evidence") ?: JSONArray()
                        for (j in 0 until proofs.length()) put(proofs.optString(j).lowercase().replaceFirst("e", "p"))
                    })
                })
            }
            JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("decisions", rows))).toString()
        }
    }.getOrElse { return ValidateOutcome(null, "decisions 外壳无效") }
    return validateFourStageDecisions(normalized, questions)
}

/** 唯一生产 S3 解码入口：JSON 壳由 ResolveContract 校验，逐题候选/证物白名单在此投影。 */
private fun validateFourStageDecisions(raw: String, questions: List<IdentityQuestion>): ValidateOutcome<List<IdentityAnswer>> {
    val contracts = questions.associate { q ->
        val exhibits = q.exhibits.values.toList().mapIndexed { i, exhibit -> "p${i + 1}" to exhibit }.toMap()
        fun strong(exhibit: Exhibit, verdict: String): Boolean {
            val e = exhibit.row
            return exhibit.owner == null && e.subjectLocalId == q.speaker.id && e.verified &&
                e.scope == RaEvidenceScope.MAIN_TEXT && e.support == "DIRECT" &&
                io.legado.app.help.readaloud.fourstage.isStrongGrade(e.grade) &&
                e.mode !in setOf("传闻", "推测", "模仿") && e.storyScope == "现场" &&
                e.excerpt.isNotBlank() && e.end > e.start &&
                (verdict != "SAME" || e.polarity == "肯定") &&
                (verdict == "SAME" && e.type == RaEvidenceType.ALIAS_EQUAL && e.assertion == "AFFIRM" ||
                    verdict == "DIFFERENT" && e.type == RaEvidenceType.CONTRADICTION && e.assertion == "DENY")
        }
        val anchors = q.targets.map { (key, candidate) ->
            val names = q.independentNames[candidate.characterId].orEmpty().map(RaNameUtils::normalize)
                .filter(String::isNotBlank).toSet()
            key.lowercase() to exhibits.filterValues { exhibit ->
                val e = exhibit.row
                if (exhibit.owner == key) e.scope == RaEvidenceScope.MAIN_TEXT && e.support == "DIRECT" && e.assertion == "AFFIRM"
                else strong(exhibit, "SAME") && RaNameUtils.normalize(e.objectText) in names
            }.keys
        }.toMap()
        q.key to io.legado.app.help.readaloud.fourstage.ResolveQuestion(
            q.key, q.targets.mapKeys { it.key.lowercase() }.mapValues { it.value.characterId },
            exhibits.mapValues { strong(it.value, "SAME") || strong(it.value, "DIFFERENT") },
            cannotCharacterIds = q.cannotCharacterIds,
            proofsByVerdict = listOf("SAME", "DIFFERENT").associateWith { verdict ->
                exhibits.filterValues { strong(it, verdict) }.keys
            }, candidateAnchors = anchors,
        )
    }
    val decoded = runCatching { io.legado.app.help.readaloud.fourstage.ResolveContract.decode(raw, "c1", contracts) }
        .getOrElse { return ValidateOutcome(null, it.localizedMessage ?: "缺少 decisions 数组") }
    val byKey = questions.associateBy { it.key }
    return ValidateOutcome(decoded.map { decision ->
        val q = byKey.getValue(decision.questionId)
        val exhibits = q.exhibits.values.toList()
        val selected = decision.proofKeys.mapNotNull { key -> key.drop(1).toIntOrNull()?.minus(1)?.let(exhibits::getOrNull) }
        IdentityAnswer(decision.questionId, RaVerdict.valueOf(decision.verdict), decision.candidateCharacterId,
            decision.confidence, decision.reason, selected.map { it.row.excerpt },
            evidenceIds = selected.map { it.row.id }.distinct())
    })
}
