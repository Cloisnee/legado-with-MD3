package io.legado.app.help.readaloud.analysis.v4

object V4Prompts {

    fun protocolExample(key: String): String = when (key) {
        "stage1" -> """{"chapters":{"c1":{"lines":{"1":["旁白"],"2":["林砚","克制","压低声音，缓慢吐字"]}}}}"""
        "stage2" -> """{"chapters":{"c1":{"people":[],"facts":[],"edges":[],"risks":[],"voices":[]}}}"""
        "resolve" -> """{"chapters":{"c1":{"decisions":[{"questionId":"Q1","verdict":"SAME","candidateKey":"k1","proofKeys":["p1","p2"],"confidence":0.89,"reason":"本章强证与候选锚点吻合"}]}}}"""
        "archive" -> """{"chapters":{"c1":{"updates":[{"taskKey":"t_1","group":"IDENTITY","title":"身份","operation":"summarize","summary":"渡口掌柜","sentences":[{"text":"他是渡口掌柜。","proofKeys":["p1"]}],"periods":[]}]}}}"""
        else -> """{"items":[]}"""
    }

}
