package io.legado.app.help.readaloud.fourstage

import org.json.JSONObject

data class ResolveQuestion(
    val questionId: String,
    /** 本题候选白名单 key → characterId。 */
    val candidates: Map<String, String>,
    /** 本题证据白名单 key → 是否 A/B 级有效证据。 */
    val proofs: Map<String, Boolean>,
    /** 用户最新 CANNOT 锁定的 characterId 集合。 */
    val cannotCharacterIds: Set<String> = emptySet(),
    val userIds: Set<String> = emptySet(),
    /** 生产解码器分别检验 SAME / DIFFERENT 的本章主体强证。 */
    val proofsByVerdict: Map<String, Set<String>> = emptyMap(),
    /** 各候选可作为双端锚点的 proofKey；非空 map 时 SAME 必须命中本候选。 */
    val candidateAnchors: Map<String, Set<String>> = emptyMap(),
)

data class ResolveDecision(
    val questionId: String,
    val verdict: String,
    val candidateCharacterId: String?,
    val proofKeys: List<String>,
    val confidence: Float,
    val reason: String,
    val degraded: Boolean = false,
)

object ResolveContract {

    private val VERDICTS = setOf("SAME", "DIFFERENT", "UNKNOWN")

    /** 逐题隔离：任一硬条件不满足仅本题降级 UNKNOWN，不影响同批好题。 */
    fun decode(raw: String, slot: String, questions: Map<String, ResolveQuestion>): List<ResolveDecision> {
        val (json, duplicates) = FourStageJson.decodeObject(raw)
        val root = try { JSONObject(json) } catch (e: Exception) {
            throw ObservationRejected("RESOLVE_JSON_PARSE:${e.localizedMessage}")
        }
        val chapters = root.optJSONObject("chapters") ?: throw ObservationRejected("RESOLVE_NO_CHAPTERS")
        val body = chapters.optJSONObject(slot) ?: throw ObservationRejected("RESOLVE_WRONG_SLOT")
        val arr = body.optJSONArray("decisions") ?: throw ObservationRejected("RESOLVE_NO_DECISIONS")
        if (duplicates.isNotEmpty()) throw ObservationRejected("RESOLVE_DUPLICATE_KEY:${duplicates.first()}")
        val rows = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .groupBy { it.optString("questionId").trim() }
        val out = questions.map { (questionId, question) ->
            val o = rows[questionId]?.singleOrNull()
                ?: return@map ResolveDecision(questionId, "UNKNOWN", null, emptyList(), 0f,
                    "缺答或重复题号", degraded = true)
            val rawVerdict = o.optString("verdict").trim().uppercase()
            val candidateKey = (o.opt("candidateKey") as? String)?.trim()?.lowercase()
            val proofKeys = o.optJSONArray("proofKeys")?.let { p ->
                (0 until p.length()).map { p.optString(it).trim().lowercase() }
            }.orEmpty()
            val confidence = (o.opt("confidence") as? Number)?.toFloat() ?: -1f
            val chosen = candidateKey?.let { question.candidates[it] }
            val validProof = proofKeys.isNotEmpty() && proofKeys.all { it in question.proofs }
            val hasStrong = if (question.proofsByVerdict.isEmpty()) proofKeys.any { question.proofs[it] == true }
                else proofKeys.any { it in question.proofsByVerdict[rawVerdict].orEmpty() }
            val anchored = rawVerdict != "SAME" || question.candidateAnchors.isEmpty() ||
                proofKeys.any { it in question.candidateAnchors[candidateKey].orEmpty() }
            val valid = rawVerdict in VERDICTS && rawVerdict != "UNKNOWN" && chosen != null &&
                validProof && hasStrong && anchored && confidence.isFinite() && confidence in 0f..1f &&
                confidence >= 0.75f && (rawVerdict != "SAME" || chosen !in question.cannotCharacterIds) &&
                chosen !in question.userIds
            ResolveDecision(
                questionId, if (valid) rawVerdict else "UNKNOWN", if (valid) chosen else null,
                proofKeys.filter { it in question.proofs }, if (valid) confidence else 0f,
                o.optString("reason").take(200), degraded = !valid && rawVerdict != "UNKNOWN",
            )
        }
        return out
    }
}
