package io.legado.app.help.readaloud.analysis.v4

object V4Prompts {

    val DEFAULT_RESOLVE_PROMPT = """
只在该题提供的候选和证物中判定身份。只有现场强证与候选的独立锚点指向同一人，才可判 SAME。
只有明确针对某个候选的反证才判 DIFFERENT；同名、属性相似或冲突、近章出现、传闻和单方猜测都不足以定案。拿不准答 UNKNOWN。
各档案变更分别提案，只引用本题主体的原文证物；不能替用户解锁、改台词或配音。
""".trimIndent()

    fun protocolExample(key: String): String = when (key) {
        "stage1" -> """{"chapters":{"c1":{"lines":{"1":["旁白"],"2":["林砚","克制","压低声音，缓慢吐字"]}}}}"""
        "stage2" -> """{"chapters":{"c1":{"people":[],"facts":[],"edges":[],"risks":[],"voices":[]}}}"""
        "resolve" -> """{"decisions":[{"q":"Q1","verdict":"SAME","target":"K1","confidence":0.89,"evidence":["E1","E2"],"reason":"两端均有确名证物","updates":[]}]}"""
        "archive" -> """{"chapters":{"c1":{"updates":[{"taskKey":"t_1","group":"IDENTITY","title":"身份","operation":"summarize","summary":"渡口掌柜","sentences":[{"text":"他是渡口掌柜。","proofKeys":["p1"]}],"periods":[]}]}}}"""
        else -> """{"items":[]}"""
    }

    internal fun resolve(custom: String) = custom.ifBlank { DEFAULT_RESOLVE_PROMPT } + "\n" + """
只交一个 decisions JSON 对象，每题一行，只用该题 Q/K/E 键。target 为 K 编号，UNKNOWN 时为 none。confidence 是 0 至 1 的数。
evidence 为证物 E 编号数组，不写新引文。updates 为 {op,value,evidence:["E1"]} 数组；op 仅 PROMOTE_NAME/ADD_ALIAS/ADD_TIMELINE/ADD_RELATION，无提案则交 []。
""".trimIndent() + "\n" + protocolExample("resolve")
}
