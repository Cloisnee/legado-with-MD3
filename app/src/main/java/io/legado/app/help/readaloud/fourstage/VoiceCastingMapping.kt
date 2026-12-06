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
            return if (gender == "女") VoiceCastPlan("特殊女", "系统", "核心/女青年", "default:duihuaB")
            else VoiceCastPlan("特殊男", "系统", "核心/男青年", "default:duihuaA")
        }
        if (gender != "男" && gender != "女") {
            return VoiceCastPlan("默认对话", "男青年", "默认对话", "default:duihuaA", unknownGender = true)
        }
        val prefix = if (roleType == "路人") "路人" else "核心"
        val band = when (age) {
            "幼年" -> if (gender == "女") "女童" else "男童"
            "少年" -> if (gender == "女") "少女" else "少年"
            "中年" -> if (gender == "女") "女中年" else "男中年"
            "老年" -> if (gender == "女") "女老年" else "男老年"
            else -> if (gender == "女") "女青年" else "男青年"
        }
        val fallbackBand = when (age) {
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
