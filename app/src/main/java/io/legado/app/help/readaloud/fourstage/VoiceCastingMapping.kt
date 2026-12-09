package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind

/**
 * 档案属性 → 音色池前缀确定性映射（04B §2 唯一真源）。
 * 未知性别绝不写档案；配音层用 fallback:unknown_gender 标记并走默认对话。
 */
data class VoiceCastPlan(
    val prefix: String,
    val castingAgeBand: String,
    val fallbackPrefix: String? = null,
    val fallbackKey: String = "",
    val unknownGender: Boolean = false,
)

object VoiceCastingMapping {

    fun map(roleType: String, gender: String, age: String): VoiceCastPlan {
        if (roleType == "特殊") {
            return if (gender == "女") VoiceCastPlan("特殊女", "系统", "核心/女青年", "duihuaB")
            else VoiceCastPlan("特殊男", "系统", "核心/男青年", "duihuaA")
        }
        if (gender != "男" && gender != "女") {
            return VoiceCastPlan("默认对话", "未知", "默认对话", "duihuaA", unknownGender = true)
        }
        val prefix = if (roleType == "路人") "路人" else "核心"
        val normalizedAge = when (age.trim()) {
            "幼年", "男童", "女童" -> "幼年"
            "少年", "少女" -> "少年"
            "中年", "男中年", "女中年" -> "中年"
            "老年", "男老年", "女老年" -> "老年"
            else -> "青年"
        }
        val band = when (normalizedAge) {
            "幼年" -> if (gender == "女") "女童" else "男童"
            "少年" -> if (gender == "女") "少女" else "少年"
            "中年" -> if (gender == "女") "女中年" else "男中年"
            "老年" -> if (gender == "女") "女老年" else "男老年"
            else -> if (gender == "女") "女青年" else "男青年"
        }
        val fallbackBand = when (normalizedAge) {
            "中年" -> if (gender == "女") "女青年" else "男青年"
            "老年" -> if (gender == "女") "女中年" else "男中年"
            else -> null
        }
        return VoiceCastPlan(
            prefix = "$prefix/$band",
            castingAgeBand = band,
            fallbackPrefix = fallbackBand?.let { "$prefix/$it" },
            fallbackKey = if (gender == "女") "duihuaB" else "duihuaA",
        )
    }

    /** 仅标签前缀（不含「核心/」；路人带「路人」前缀，对齐 VoiceBankRoleType.tagPrefix）。 */
    fun tagPrefix(roleType: String, gender: String, age: String): String {
        val plan = map(roleType, gender, age)
        if (plan.unknownGender) return plan.fallbackKey
        if (roleType == "特殊") return plan.prefix
        return if (roleType == "路人") "路人${plan.castingAgeBand}" else plan.castingAgeBand
    }

    /** 顺序只在某档为零条时向后推进；非空档耗尽仍留在该档均衡复用。 */
    fun fallbackPools(roleType: String, gender: String, age: String): List<Pair<String, String>> {
        val default = "默认对话" to if (gender == "女") "duihuaB" else "duihuaA"
        if (gender !in setOf("男", "女")) return listOf(default)
        if (roleType == "特殊") return listOf(
            "特殊" to if (gender == "女") "特殊女" else "特殊男",
            "核心" to tagPrefix("核心", gender, "青年"), default,
        )
        val ages = when (ObservationContract.normalizeAge(age)) {
            "幼年" -> listOf("幼年", "少年", "青年")
            "少年" -> listOf("少年", "青年")
            "中年" -> listOf("中年", "青年")
            "老年" -> listOf("老年", "中年", "青年")
            else -> listOf("青年")
        }
        val pools = if (roleType == "路人") listOf("路人", "核心") else listOf("核心")
        return pools.flatMap { pool -> ages.map { pool to tagPrefix(pool, gender, it) } } + default
    }

    fun stateKey(kind: String, targetGender: String, targetAgeBand: String, label: String): String =
        "$kind|$targetGender|$targetAgeBand|${normalizeLabel(label)}"

    fun kindOf(kind: String): RaVoiceProfileKind = when (kind) {
        "AGE_PERIOD" -> RaVoiceProfileKind.AGE_PERIOD
        "DISGUISE" -> RaVoiceProfileKind.DISGUISE
        "BODY" -> RaVoiceProfileKind.BODY
        else -> RaVoiceProfileKind.CUSTOM
    }

    private fun normalizeLabel(label: String): String =
        label.trim().lowercase().replace(Regex("[\\s\\p{Punct}]+"), "")
}
