package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v1.2 replaces the old 61 subcodes with seven sparse groups; free-text facts stay verbatim. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [35])
class ObservationFieldMatrixTest {
    private val groups = linkedMapOf(
        "identity" to ObsGroup.IDENTITY, "appearance" to ObsGroup.APPEARANCE,
        "behavior" to ObsGroup.BEHAVIOR, "ability" to ObsGroup.ABILITY,
        "relations" to ObsGroup.RELATION, "psychology" to ObsGroup.PSYCHOLOGY,
        "actions" to ObsGroup.TIMELINE,
    )

    @Test fun `all seven sparse groups map to storage without reviving 61 subcodes`() {
        assertEquals(7, groups.size)
        for (group in groups.values) assertEquals(group, ObsGroup.of(group.storage))
        for (old in listOf("职业", "OCCUPATION", "武器道具", "WEAPON", "年龄", "关系方向")) {
            assertNull("old subcode must not return: $old", ObservationContract.normalizeSubKind(old))
        }
        assertEquals(ObsGroup.IDENTITY, ObservationContract.normalizeSubKind("职业身份")!!.first)
        assertEquals(ObsGroup.ABILITY, ObservationContract.normalizeSubKind("个人能力")!!.first)
    }

    @Test fun `every sparse group preserves free text flat refs and all grades through the adapter`() {
        val root = JSONObject(javaClass.classLoader!!.getResource("fourstage-v12/s2_v12_full_sample.json")!!.readText())
        val person = root.getJSONObject("chapters").getJSONObject("c1").getJSONArray("people").getJSONObject(0)
        val details = JSONObject()
        for ((key, _) in groups) {
            details.put(key, JSONArray().apply {
                for ((index, grade) in listOf("A", "B", "C", "D").withIndex()) {
                    val ev = JSONObject().put(grade, JSONArray(listOf(index + 1, index + 5)))
                    put(if (key == "relations") JSONObject().put("target", "李四").put("targetId", "L2")
                        .put("relation", "$key-$grade-自由关系").put("ev", ev)
                    else JSONObject().put("value", "$key-$grade-自由长描述原样保留").put("ev", ev))
                }
            })
        }
        person.put("details", details)
        val s1 = (1..19).associateWith { if (it == 10) "李四" else "张三" }
        val result = ObservationContract.decode(root.toString(), "c1", 19, s1)
        val first = result.people.first { it.id == "L1" }
        assertEquals(4, first.details.identity.size)
        assertEquals(4, first.details.relations.size)
        assertEquals("L2", first.details.relations.first().targetId)
        val paragraphs = (1..19).map { CanonicalSpeechParagraph(it - 1, "原文第${it}行。", 0) }
        val slices = ChapterSlicer.slice(paragraphs)
        val lines = slices.map { ScriptLine(it.sliceNo, s1.getValue(it.sliceNo), "平静", "自然朗读") }
        val payload = ObservationAdapter.toStage2Payload(result, ScriptAssembly.assemble(paragraphs, slices, lines), slices, 0)
        val detailRows = payload.evidence.filter { it.subjectKey == "L1" && it.kind in setOf(
            "职业身份", "外观特征", "行为语言", "个人能力", "社会关系", "心理目标", "本章动线") }
        assertEquals(7 * 4 * 2, detailRows.size)
        for (group in groups.values) {
            val rows = detailRows.filter { JSONArray(it.anchorsJson).getJSONObject(0).getString("group") == group.storage }
            assertEquals(8, rows.size)
            assertEquals(setOf("A", "B", "C", "D"), rows.map { it.grade }.toSet())
            assertTrue(rows.all { JSONArray(it.refsJson).length() == 2 })
        }
        val rel = detailRows.first { it.kind == "社会关系" }
        assertEquals("L2", rel.objectKey)
        assertEquals("李四", rel.objectText)
        assertEquals("relations-A-自由关系", rel.detail)
    }
}
