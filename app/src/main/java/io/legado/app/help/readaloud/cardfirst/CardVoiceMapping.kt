package io.legado.app.help.readaloud.cardfirst

/**
 * 档案属性 → 声线池标签前缀（沿用既有均衡池语义）：
 * 档位非空只在该档按最少使用次数随机复用；只有档位 0 条才按年龄/类型降级；
 * 核心男→男童、女→女童；路人男→路人男童、女→路人女童。
 */
object CardVoiceMapping {

    fun normalizeAge(age: String): String = when (age.trim()) {
        "幼年", "男童", "女童" -> "幼年"
        "少年", "少女" -> "少年"
        "中年", "男中年", "女中年" -> "中年"
        "老年", "男老年", "女老年" -> "老年"
        else -> "青年"
    }

    fun tagPrefix(roleType: String, gender: String, age: String): String {
        if (gender != "男" && gender != "女") return if (gender == "女") "duihuaB" else "duihuaA"
        if (roleType == "特殊") return if (gender == "女") "特殊女" else "特殊男"
        val band = when (normalizeAge(age)) {
            "幼年" -> if (gender == "女") "女童" else "男童"
            "少年" -> if (gender == "女") "少女" else "少年"
            "中年" -> if (gender == "女") "女中年" else "男中年"
            "老年" -> if (gender == "女") "女老年" else "男老年"
            else -> if (gender == "女") "女青年" else "男青年"
        }
        return if (roleType == "路人") "路人$band" else band
    }

    /** 顺序只在某档为零条时向后推进；非空档耗尽仍留在该档均衡复用。 */
    fun fallbackPools(roleType: String, gender: String, age: String): List<Pair<String, String>> {
        val default = "默认对话" to if (gender == "女") "duihuaB" else "duihuaA"
        if (gender !in setOf("男", "女")) return listOf(default)
        if (roleType == "特殊") return listOf(
            "特殊" to if (gender == "女") "特殊女" else "特殊男",
            "核心" to tagPrefix("核心", gender, "青年"),
            default,
        )
        val ages = when (normalizeAge(age)) {
            "幼年" -> listOf("幼年", "少年", "青年")
            "少年" -> listOf("少年", "青年")
            "中年" -> listOf("中年", "青年")
            "老年" -> listOf("老年", "中年", "青年")
            else -> listOf("青年")
        }
        val pools = if (roleType == "路人") listOf("路人", "核心") else listOf("核心")
        return pools.flatMap { pool -> ages.map { pool to tagPrefix(pool, gender, it) } } + default
    }
}
