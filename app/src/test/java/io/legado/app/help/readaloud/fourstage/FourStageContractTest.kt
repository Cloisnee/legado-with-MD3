package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [35])
class FourStageContractTest {

    private fun paragraphs(vararg texts: String) = texts.mapIndexed { index, text ->
        CanonicalSpeechParagraph(index = index, text = text, chapterPosition = 0)
    }

    @Test
    fun `切片器保持成对符号整体成片并支持同类嵌套`() {
        val slices = ChapterSlicer.slice(
            paragraphs(
                "张三举起灯：“李四！先别过来。”李四停住脚步。",
                "“他说“你好”然后走了。”",
            ),
        )
        assertEquals(3 + 1, slices.size)
        assertEquals("“李四！先别过来。”", slices[1].text)
        assertEquals("“他说“你好”然后走了。”", slices[3].text)
        assertEquals(2, slices[1].fragIndex)
    }

    @Test
    fun `金样 S1 全量 11 行通过并保持旁白显式`() {
        val slices = ChapterSlicer.slice(
            paragraphs(
                "渡口的掌柜名叫柳砚。",
                "客人停步。",
                "掌柜接通老者声变声器：“凭票过渡。”柳砚关掉变声器：“你认出我了吗？”",
                "他指着旧账上的签名：",
                "“当年守青石桥的掌柜就是我。”",
                "柳砚暗暗捏紧账簿。糟了！追兵到了。",
            ),
        )
        assertEquals(11, slices.size)
        val json = """
            {"chapters":{"c1":{"lines":{
              "1":["旁白"],"2":["旁白","平静","自然朗读"],"3":["旁白"],
              "4":["掌柜","平静","用伪装的老者声音，低缓而简短"],"5":["旁白"],
              "6":["柳砚","期待","恢复本音，轻轻上扬尾音"],"7":["旁白"],
              "8":["柳砚","认真","稍停一下，把最后三个字说清楚"],"9":["旁白"],
              "10":["柳砚","惊慌","内心一紧，压低语速"],"11":["柳砚","惊慌","内心一紧，压低语速"]
            }}}}
        """.trimIndent()
        val result = ScriptContract.decode(json, "c1", slices.size)
        assertEquals(11, result.lines.size)
        assertEquals("旁白", result.lines[0].speaker)
        assertEquals("掌柜", result.lines[3].speaker)
        assertEquals(0, result.softEmotionCount)
    }

    @Test
    fun `S1 单句坏情绪软修而不连坐整章`() {
        val json = """{"chapters":{"c1":{"lines":{"1":["张三","这不是两个字","指导"],"2":["旁白"]}}}}"""
        val result = ScriptContract.decode(json, "c1", 2)
        assertEquals(1, result.softEmotionCount)
        assertEquals("平静", result.lines[0].emotion)
        assertEquals("旁白", result.lines[1].speaker)
    }

    @Test
    fun `S1 缺号硬拒且绝不旁白填洞`() {
        val json = """{"chapters":{"c1":{"lines":{"1":["旁白"],"3":["旁白"]}}}}"""
        val error = runCatching { ScriptContract.decode(json, "c1", 3) }.exceptionOrNull()
        assertTrue(error is ScriptRejected)
        assertTrue(error!!.message!!.contains("SCRIPT_MISSING_ID"))
    }

    @Test
    fun `S1 重复键硬拒`() {
        val json = """{"chapters":{"c1":{"lines":{"1":["旁白"],"1":["旁白"],"2":["旁白"]}}}}"""
        val error = runCatching { ScriptContract.decode(json, "c1", 2) }.exceptionOrNull()
        assertTrue(error is ScriptRejected)
        assertTrue(error!!.message!!.contains("SCRIPT_DUPLICATE_KEY"))
    }

    @Test
    fun `S2 七大类与结构化音色解析`() {
        val raw = javaClass.classLoader!!.getResource("fourstage-v12/s2_v12_full_sample.json")!!.readText()
        val result = ObservationContract.decode(raw, "c1", 19, mapOf(4 to "张三", 5 to "张三", 9 to "张三", 10 to "李四", 12 to "张三", 16 to "张三", 19 to "张三"))
        val person = result.people.first { it.id == "L1" }
        assertEquals("男", person.base.gender.value)
        assertEquals("青年", person.base.age.value)
        assertTrue(person.details.identity.isNotEmpty())
        assertTrue(person.details.appearance.isNotEmpty())
        assertTrue(person.details.behavior.isNotEmpty())
        assertTrue(person.details.ability.isNotEmpty())
        assertTrue(person.details.relations.isNotEmpty())
        assertTrue(person.details.psychology.isNotEmpty())
        assertTrue(person.details.actions.isNotEmpty())
        assertTrue(result.voices.any { it.eligibleForCasting })
        assertFalse(result.noUsableFacts)
    }

    @Test
    fun `S2 性别缺失拒收而耗尽兜底不写未知`() {
        val raw = javaClass.classLoader!!.getResource("fourstage-v12/s2_v12_full_sample.json")!!.readText()
        val root = org.json.JSONObject(raw)
        root.getJSONObject("chapters").getJSONObject("c1").getJSONArray("people").getJSONObject(0)
            .getJSONObject("base").getJSONObject("gender").put("value", "未知")
        val error = runCatching { ObservationContract.decode(root.toString(), "c1", 19, mapOf(4 to "张三", 5 to "张三", 9 to "张三", 10 to "李四", 12 to "张三", 16 to "张三", 19 to "张三")) }.exceptionOrNull()
        assertTrue(error is ObservationRejected)
        assertTrue(error!!.message!!.contains("OBS_UNKNOWN_GENDER_OR_AGE"))
        val fallback = ObservationContract.decode(root.toString(), "c1", 19, mapOf(4 to "张三", 5 to "张三", 9 to "张三", 10 to "李四", 12 to "张三", 16 to "张三", 19 to "张三"), allowBaseFallback = true)
        val gender = fallback.people.first().base.gender
        assertEquals("男", gender.value)
        assertEquals("D", gender.ev.grade)
    }

    @Test
    fun `S2 关系端点缺失不造悬垂身份但保留关系文本`() {
        val raw = javaClass.classLoader!!.getResource("fourstage-v12/s2_v12_full_sample.json")!!.readText()
        val root = org.json.JSONObject(raw)
        val relations = root.getJSONObject("chapters").getJSONObject("c1").getJSONArray("people").getJSONObject(0)
            .getJSONObject("details").getJSONArray("relations")
        relations.getJSONObject(0).put("targetId", "L99").put("target", "未登场对手")
        val result = ObservationContract.decode(root.toString(), "c1", 19, mapOf(4 to "张三", 5 to "张三", 9 to "张三", 10 to "李四", 12 to "张三", 16 to "张三", 19 to "张三"))
        val rel = result.people.first().details.relations.first()
        assertEquals(null, rel.targetId)
        assertEquals("未登场对手", rel.target)
        assertTrue(result.people.none { it.id == "L99" })
    }

    @Test
    fun `S3 低置信与用户CANNOT安全降级UNKNOWN`() {
        val questions = mapOf(
            "q1" to ResolveQuestion("q1", mapOf("k1" to "chr1"), mapOf("p1" to true), cannotCharacterIds = setOf("chr1")),
            "q2" to ResolveQuestion("q2", mapOf("k1" to "chr2"), mapOf("p1" to true)),
        )
        val json = """{"chapters":{"c1":{"decisions":[
            {"questionId":"q1","verdict":"SAME","candidateKey":"k1","proofKeys":["p1"],"confidence":0.95,"reason":"x"},
            {"questionId":"q2","verdict":"SAME","candidateKey":"k1","proofKeys":["p1"],"confidence":0.4,"reason":"y"}
        ]}}}"""
        val decisions = ResolveContract.decode(json, "c1", questions)
        assertEquals("UNKNOWN", decisions.first { it.questionId == "q1" }.verdict)
        assertEquals("UNKNOWN", decisions.first { it.questionId == "q2" }.verdict)
        assertTrue(decisions.all { it.degraded })
    }

    @Test
    fun `S4 每句必须有白名单内proofKey`() {
        val tasks = mapOf("t1" to ArchiveTask("t1", setOf(ObsGroup.IDENTITY), setOf("p1")))
        val json = """{"chapters":{"c1":{"updates":[{"taskKey":"t1","group":"IDENTITY","title":"身份",
            "operation":"summarize","summary":"x","sentences":[
              {"text":"合法句。","proofKeys":["p1"]},
              {"text":"越权句。","proofKeys":["p9"]}],
            "periods":[]}]}}}"""
        val updates = ArchiveContract.decode(json, "c1", tasks)
        assertEquals(1, updates.size)
        assertEquals(1, updates[0].sentences.size)
        assertEquals("合法句。", updates[0].sentences[0].text)
    }

    @Test
    fun `音色映射未知性别走默认对话且标记unknown`() {
        val plan = VoiceCastingMapping.map("核心", "未知", "未知")
        assertTrue(plan.unknownGender)
        assertEquals("默认对话", plan.prefix)
        assertEquals("duihuaA", plan.fallbackKey)
        assertEquals("核心/女老年", VoiceCastingMapping.map("核心", "女", "老年").prefix)
        assertEquals("特殊女", VoiceCastingMapping.map("特殊", "女", "青年").prefix)
    }

    @Test
    fun `普通JSON拒绝尾随说明与截断`() {
        assertTrue(runCatching { FourStageJson.extract("{\"a\":1} 说明") }.isFailure)
        assertTrue(runCatching { FourStageJson.extract("{\"a\":1") }.isFailure)
        assertNotNull(FourStageJson.extract("```json\n{\"a\":1}\n```"))
    }

    @Test
    fun `S2 等价重键整章拒收且不落任何叶`() {
        // 根对象重键（chapters 与 \u0063hapters 等价）
        val rootDup = "{\"chapters\":{\"c1\":{}},\"\\u0063hapters\":{\"c1\":{}}}"
        val rootError = runCatching {
            ObservationContract.decode(rootDup, "c1", 1, emptyMap())
        }.exceptionOrNull()
        assertTrue(rootError is ObservationRejected && rootError.message!!.contains("OBS_DUPLICATE_KEY"))

        // 章体内部重键（people 重复；JSONObject 会静默覆盖，必须在进入前拒绝）
        val bodyDup = """{"chapters":{"c1":{"people":[{"key":"L1","name":"甲"}],"people":[],""" +
            """"facts":[],"edges":[],"risks":[],"voices":[]}}}"""
        val bodyError = runCatching {
            ObservationContract.decode(bodyDup, "c1", 1, mapOf(1 to "甲"))
        }.exceptionOrNull()
        assertTrue(bodyError is ObservationRejected && bodyError.message!!.contains("OBS_DUPLICATE_KEY"))
    }

    @Test
    fun `流式前缀只提交已闭合且无重复的章槽`() {
        val single = """{"chapters":{"c1":{"people":[],"facts":[],"edges":[],"risks":[],"voices":[]}}"""
        val one = FourStageJson.scanClosedSlots(single)
        assertEquals(setOf("c1"), one.slots.keys)
        assertFalse(one.slots.getValue("c1").prefix)
        assertTrue(one.duplicateSlots.isEmpty())

        val two = """{"chapters":{"c1":{"people":[],"facts":[],"edges":[],"risks":[],"voices":[]},""" +
            """"c2":{"people":["""
        val scan = FourStageJson.scanClosedSlots(two)
        assertEquals(setOf("c1"), scan.slots.keys)
        assertTrue(scan.slots.getValue("c1").prefix)

        // 重复章槽：即便先前已完成，也不得提交任何前缀
        val dupSlot = """{"chapters":{"c1":{"people":[],"facts":[],"edges":[],"risks":[],"voices":[]},""" +
            """"c1":{"people":[],"facts":[],"edges":[],"risks":[],"voices":[]},"c2":{"people":["""
        val dupScan = FourStageJson.scanClosedSlots(dupSlot)
        assertEquals(setOf("c1"), dupScan.duplicateSlots)

        // 槽内重复键同样拦截
        val dupKeySlot = """{"chapters":{"c1":{"people":[{"key":"L1","name":"甲"}],"people":[],""" +
            """"facts":[],"edges":[],"risks":[],"voices":[]},"c2":{"people":["""
        val keyScan = FourStageJson.scanClosedSlots(dupKeySlot)
        assertEquals(setOf("c1"), keyScan.duplicateKeys)
    }
}
