package io.legado.app.help.readaloud.fourstage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 06_观察字段表 61 项的可执行矩阵（属性类 41 项逐项过 S2 合同解析）。
 *
 * 其余 20 项为结构字段（实体/别名/性别年龄/关系端点与方向/计数与证据链），
 * 由 FourStageContractTest 的 S2 结构化用例与审核对抗套件 p02/p03/p18/s04/d01 覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [35])
class ObservationFieldMatrixTest {

    private val attributeFields = linkedMapOf(
        ObsGroup.IDENTITY to listOf(
            "剧情状态", "性别", "年龄", "籍贯出身", "职业", "势力组织", "社会阶层", "伪装身份",
        ),
        ObsGroup.APPEARANCE to listOf(
            "身高体型", "面部特征", "标志特征", "穿着配饰", "体貌矛盾",
        ),
        ObsGroup.BEHAVIOR to listOf(
            "自称习惯", "口头禅", "称呼习惯", "说话方式", "习惯动作", "行为模式", "道具共现",
        ),
        ObsGroup.RELATION to listOf(
            "关系类型", "关系方向", "关系强度", "起止章节", "关系依据", "家族区分",
        ),
        ObsGroup.TIMELINE to listOf(
            "关键事件", "状态变更", "在场人物", "首次登场", "末次登场",
        ),
        ObsGroup.ABILITY to listOf(
            "技能特长", "武器道具", "财物经济", "人脉资源", "弱点把柄",
        ),
        ObsGroup.PSYCHOLOGY to listOf(
            "核心目标", "恐惧顾忌", "秘密", "立场倾向", "心理变化",
        ),
    )

    private fun total() = attributeFields.values.sumOf { it.size }

    @Test
    fun `all attribute fields normalize to the 06 group`() {
        var count = 0
        for ((group, fields) in attributeFields) {
            for (field in fields) {
                assertEquals("$field 应归入 $group", group, ObservationContract.normalizeSubKind(field)?.first)
                count++
            }
        }
        assertEquals(41, count)
        assertEquals(41, total())
    }

    @Test
    fun `all attribute fields decode into typed facts with refs and grade`() {
        val facts = ArrayList<String>()
        var index = 0
        for ((group, fields) in attributeFields) {
            for (field in fields) {
                index++
                val other = if (group == ObsGroup.RELATION) """"other":"L2",""" else ""
                val direction = if (group == ObsGroup.RELATION) """"direction":"双向",""" else ""
                val strength = if (group == ObsGroup.RELATION) """"strength":"强",""" else ""
                facts.add(
                    """{"key":"F$index","sub":"L1","group":"${group.name}","subKind":"$field",""" +
                        """"value":"值$index",$other$direction$strength"grade":"A","refs":[[1,1]]}""",
                )
            }
        }
        val json = """{"chapters":{"c1":{"people":[""" +
            """{"key":"L1","name":"张三","roleType":"核心","says":[1],"mentions":[]},""" +
            """{"key":"L2","name":"李四","roleType":"核心","says":[],"mentions":[1]}""" +
            """],"facts":[${facts.joinToString(",")}],"edges":[],"risks":[],"voices":[]}}}"""
        val result = ObservationContract.decode(json, "c1", 3, mapOf(1 to "张三"))

        assertEquals(total(), result.facts.size)
        val expected = attributeFields.flatMap { (group, fields) -> fields.map { it to group } }
            .toMap()
        for (fact in result.facts) {
            assertEquals(expected[fact.subKind], fact.group)
            assertEquals(listOf(1..1), fact.refs)
            assertEquals("A", fact.grade)
        }
        val relation = result.facts.first { it.subKind == "关系方向" }
        assertEquals("双向", relation.direction)
        assertEquals("强", relation.strength)
        assertEquals("L2", relation.other)
        assertTrue(result.issues.none { it.startsWith("OBS_BAD_") || it.startsWith("OBS_EMPTY_") })
    }
}
