package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.MatchDecision
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 每组独立校验 target：targetId 只能来自该组 candidates。 */
data class S2GroupExpectation(
    val tempId: String,
    val candidateIds: Set<String>,
)

data class ValidatedMatch(
    val results: List<MatchDecision>,
    val cleaned: Int = 0,
)

/**
 * S2 校验：
 * - 每组恰好一项、不丢组不重复；A/B/C 严格三选一；
 * - A=targetId null；B/C=targetId 必须在本组 candidates；
 * - `ev` 与遗留的 `voiceFrom` 等未知字段静默忽略。
 */
object HistoryMatchContract {

    fun decode(raw: String, groups: List<S2GroupExpectation>): ValidatedMatch {
        val json = CardContractJson.decodeStrict(raw)
        val parsed = (CardJson.parseToJsonElement(json) as? JsonObject)?.get("results") as? JsonArray
            ?: throw CardContractException("results", "缺少结果数组")
        val expected = groups.associateBy { it.tempId }
        val seen = HashSet<String>()
        var cleaned = 0
        val results = parsed.mapIndexed { index, node ->
            val path = "results[$index]"
            val obj = node as? JsonObject ?: throw CardContractException(path, "结果必须是对象")
            fun text(key: String): String? {
                val value = obj[key] ?: return null
                if (value is JsonPrimitive && value.isString) return value.content
                if (value !is kotlinx.serialization.json.JsonNull) cleaned++
                return null
            }
            // Mandatory values are checked by branch below. Malformed optional values never
            // poison another group; B's label and B/C's target cannot be defaulted to success.
            val result = MatchDecision(text("tempId").orEmpty(), text("decision").orEmpty(), text("targetId"),
                text("linkedLabel").orEmpty(), text("reason").orEmpty())
            val group = expected[result.tempId]
                ?: throw CardContractException("$path.tempId", "未知分组：${result.tempId}")
            if (!seen.add(result.tempId)) {
                throw CardContractException("$path.tempId", "重复分组：${result.tempId}")
            }
            val target = result.targetId?.trim()?.takeIf { it.isNotEmpty() }
            val decision = when (result.decision.trim().uppercase().replace('（','(').replace('）',')')) {
                "A", "A(新建)", "A-新建", "A(新人)" -> "A"
                "B", "B(副卡)", "B-副卡", "B(关联)", "B(同体异态)" -> "B"
                "C", "C-同一人", "C(同一人)", "C(合并)", "C-合并" -> "C"
                else -> throw CardContractException("$path.decision", "非法分支")
            }
            val label = result.linkedLabel.trim().replace('（','(').replace('）',')')
            if (decision == "B" && !Regex("""[^()]+\([^()]+\)""").matches(label.filterNot(Char::isWhitespace))) {
                throw CardContractException("$path.linkedLabel", "副卡须有单层括号区分名")
            }
            if (decision == "A" && target != null) cleaned++
            if (decision != "B" && label.isNotBlank()) cleaned++
            if (decision != "A" && (target == null || target !in group.candidateIds)) {
                throw CardContractException("$path.targetId", "targetId 必须来自本组 candidates：$target")
            }
            result.copy(
                decision = decision, targetId = if (decision == "A") null else target,
                linkedLabel = if (decision == "B") label else "",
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
        return ValidatedMatch(results, cleaned)
    }
}
