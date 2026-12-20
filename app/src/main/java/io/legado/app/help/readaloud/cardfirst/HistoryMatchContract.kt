package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.HistoryMatch
import io.legado.app.domain.model.readaloud.cards.MatchDecision
import kotlinx.serialization.SerializationException

/** 每组独立校验 target：targetId 只能来自该组 candidates。 */
data class S2GroupExpectation(
    val tempId: String,
    val candidateIds: Set<String>,
)

data class ValidatedMatch(
    val results: List<MatchDecision>,
)

/**
 * S2 校验：
 * - 每组恰好一项、不丢组不重复；A/B/C 严格三选一；
 * - A=targetId null；B/C=targetId 必须在本组 candidates；
 * - voiceFrom 可引用 S1 已可用卡或本组候选，不得自指；
 * - `ev` 等多余字段静默忽略。
 */
object HistoryMatchContract {

    fun decode(
        raw: String,
        groups: List<S2GroupExpectation>,
        s1Ids: Set<String>,
    ): ValidatedMatch {
        val json = CardContractJson.decodeStrict(raw)
        val parsed = try {
            CardJson.decodeFromString<HistoryMatch>(json)
        } catch (e: SerializationException) {
            throw CardContractException("$", "字段类型/必填项非法：${e.message}")
        }
        val expected = groups.associateBy { it.tempId }
        val seen = HashSet<String>()
        val results = parsed.results.mapIndexed { index, result ->
            val path = "results[$index]"
            val group = expected[result.tempId]
                ?: throw CardContractException("$path.tempId", "未知分组：${result.tempId}")
            if (!seen.add(result.tempId)) {
                throw CardContractException("$path.tempId", "重复分组：${result.tempId}")
            }
            val target = result.targetId?.trim()?.takeIf { it.isNotEmpty() }
            val decision = result.decision.trim().take(1).uppercase()
            if (decision !in setOf("A", "B", "C")) {
                throw CardContractException("$path.decision", "非法分支：${result.decision}")
            }
            if (decision != "A" && (target == null || target !in group.candidateIds)) {
                throw CardContractException("$path.targetId", "targetId 必须来自本组 candidates：$target")
            }
            result.copy(
                decision = decision, targetId = if (decision == "A") null else target,
                linkedLabel = if (decision == "B") result.linkedLabel.trim() else "",
                voiceFrom = result.voiceFrom?.trim()?.takeIf {
                    decision != "C" && it != result.tempId && (it in s1Ids || it in group.candidateIds)
                },
                reason = result.reason.trim().ifBlank { "历史比对判定" },
            )
        }
        groups.forEach { group ->
            if (group.tempId !in seen) {
                throw CardContractException("results", "缺少分组：${group.tempId}")
            }
        }
        if (results.size != groups.size) {
            throw CardContractException("results", "结果数 ${results.size} 与分组数 ${groups.size} 不一致")
        }
        return ValidatedMatch(results)
    }
}
