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
        val out = ArrayList<ResolveDecision>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val questionId = o.optString("questionId").trim()
            val question = questions[questionId] ?: continue
            if (!seen.add(questionId)) continue
            val rawVerdict = o.optString("verdict").trim().uppercase()
            val candidateKey = o.optString("candidateKey").trim().takeIf { it != "null" && it.isNotEmpty() }
            val proofKeys = buildList {
                val p = o.optJSONArray("proofKeys") ?: return@buildList
                for (j in 0 until p.length()) add(p.optString(j).trim())
            }
            val confidence = o.optDouble("confidence", -1.0).toFloat()
            val reason = o.optString("reason").trim()
            var verdict = rawVerdict.takeIf { it in setOf("SAME", "DIFFERENT") } ?: "UNKNOWN"
            var chosen = candidateKey?.let { question.candidates[it] }
            val validProof = proofKeys.isNotEmpty() && proofKeys.all { it in question.proofs }
            val hasStrong = proofKeys.any { question.proofs[it] == true }
            if (verdict != "UNKNOWN") {
                val violatesCannot = verdict == "SAME" && chosen in question.cannotCharacterIds
                val valid = chosen != null && validProof && hasStrong &&
                    confidence.isFinite() && confidence in 0f..1f && confidence >= 0.75f &&
                    !violatesCannot && chosen !in question.userIds
                if (!valid) {
                    verdict = "UNKNOWN"
                    chosen = null
                }
            }
            out.add(
                ResolveDecision(
                    questionId = questionId,
                    verdict = verdict,
                    candidateCharacterId = chosen,
                    proofKeys = proofKeys.filter { it in question.proofs },
                    confidence = confidence.takeIf { it.isFinite() } ?: 0f,
                    reason = reason,
                    degraded = verdict != rawVerdict,
                ),
            )
        }
        // 缺题安全降级，绝不伪造 SAME/DIFFERENT。
        questions.keys.filter { it !in seen }.forEach { id ->
            out.add(ResolveDecision(id, "UNKNOWN", null, emptyList(), 0f, "模型漏题", degraded = true))
        }
        return out
    }
}
