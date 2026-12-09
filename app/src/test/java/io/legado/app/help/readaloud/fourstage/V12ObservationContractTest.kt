package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.v4.ObservationAssembly
import io.legado.app.help.readaloud.analysis.v4.mergeSpeakers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class V12ObservationContractTest {
    private fun fixture(name: String) = javaClass.classLoader!!.getResourceAsStream("fourstage-v12/$name")
        ?.bufferedReader()?.use { it.readText() } ?: File("src/test/resources/fourstage-v12/$name").readText()
    private val sayings = mapOf(4 to "张三", 5 to "张三", 9 to "张三", 10 to "李四", 12 to "张三", 16 to "张三", 19 to "张三")
    private fun decode(root: JSONObject = JSONObject(fixture("s2_v12_full_sample.json"))) =
        ObservationContract.decode(root.toString(), "c1", 19, sayings)
    private fun person(root: JSONObject, index: Int = 0) = root.getJSONObject("chapters").getJSONObject("c1").getJSONArray("people").getJSONObject(index)
    private fun ev(grade: String = "A", vararg lines: Int) = JSONObject().put(grade, JSONArray(lines.toList().ifEmpty { listOf(1) }))
    private fun value(text: String, grade: String = "A") = JSONObject().put("value", text).put("ev", ev(grade))
    private fun localPeople(risk: String? = null, grade: String = "A"): JSONObject {
        val root = JSONObject(fixture("s2_v12_full_sample.json"))
        val a = person(root)
        val b = person(root, 1)
        a.getJSONObject("base").put("aliases", JSONArray().put(JSONObject().put("value", "小张").put("type", "昵称").put("ev", ev(grade))))
        b.getJSONObject("base").put("name", value("小张"))
        a.put("other", JSONObject()); b.put("other", JSONObject())
        if (risk != null) a.getJSONObject("other").put("splitRisks", JSONArray().put(JSONObject()
            .put("target", "小张").put("targetId", "L2").put("kind", risk).put("reason", "两个独立意识").put("ev", ev())))
        root.getJSONObject("chapters").getJSONObject("c1").put("people", JSONArray().put(a).put(b))
        return root
    }

    @Test fun V11_fivePromptsMatchCanonicalIncludingTerminalLf() {
        listOf(FourStagePrompts.DEFAULT_S1 to "1_S1逐号剧本.txt", FourStagePrompts.DEFAULT_S2 to "2_S2归一观察v1.2.txt",
            FourStagePrompts.DEFAULT_S3 to "3_S3身份裁决.txt", FourStagePrompts.DEFAULT_S4 to "4A_S4百科综述.txt",
            FourStagePrompts.DEFAULT_S4_CORRECTION to "4B_S4跨章订正.txt").forEach { (actual, name) ->
            assertArrayEquals(name, fixture("prompts/$name").toByteArray(), actual.toByteArray())
        }
    }
    @Test fun V12_fullSampleKeepsAllSevenGroupsAndTwoOthers() {
        val result = decode()
        assertEquals(3, result.people.size)
        val p = result.people.first()
        assertEquals("张三", p.name)
        assertEquals(listOf(2, 4, 10, 11), p.base.aliases.first().ev.lines("A"))
        assertEquals(listOf(5), p.base.aliases.first().ev.lines("B"))
        assertEquals(listOf(6, 7), p.base.aliases.first().ev.lines("C"))
        assertEquals(2, p.details.actions.size)
        assertEquals(1, p.details.relations.size)
        assertEquals(1, p.other.splitRisks.size)
        assertEquals(3, p.other.voiceChanges.size)
        assertEquals(listOf("DISGUISE", "AGE_PERIOD", "AGE_PERIOD"), result.voices.map { it.kind })
        assertTrue(result.voices.all { it.eligibleForCasting })
        assertTrue(result.edges.any { it.kind == "SHARES_BODY" })
        assertTrue(result.people.last().says.isEmpty())
    }
    @Test fun V13_unknownGenderAndAgeRejectForValidationRetry() {
        for (key in listOf("gender", "age")) {
            val root = JSONObject(fixture("s2_v12_full_sample.json"))
            person(root).getJSONObject("base").getJSONObject(key).put("value", "未知")
            val e = runCatching { decode(root) }.exceptionOrNull()
            assertTrue(e is ObservationRejected)
            assertTrue(e!!.message!!.contains("OBS_UNKNOWN_GENDER_OR_AGE"))
        }
    }
    @Test fun V13_ageSynonymsNormalizeWithoutFreeText() {
        val root = JSONObject(fixture("s2_v12_full_sample.json"))
        person(root).getJSONObject("base").getJSONObject("age").put("value", "女童")
        assertEquals("幼年", decode(root).people.first().base.age.value)
    }
    @Test fun V14_selfAliasIsRemoved() {
        val root = JSONObject(fixture("s2_v12_full_sample.json"))
        person(root).getJSONObject("base").getJSONArray("aliases").put(JSONObject().put("value", " 张三 ").put("ev", ev()))
        assertFalse(decode(root).people.first().base.aliases.any { it.value.trim() == "张三" })
    }
    @Test fun V15_localStrongAliasMergesAndRetargets() {
        val result = decode(localPeople())
        assertEquals(1, result.people.size)
        assertEquals(listOf(4, 5, 9, 10, 12, 16, 19), result.people.single().says)
    }
    @Test fun V15_quickLinkRetainsOriginalKeysForTransactionalCannotRecheck() {
        val result = decode(localPeople())
        assertEquals(1, result.people.size)
        assertEquals(listOf("L1", "L2"), result.originalPeople.map { it.id })
        val paragraphs = (1..19).map { CanonicalSpeechParagraph(it - 1, "原文第${it}行。", (it - 1) * 10) }
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, slices.map {
            ScriptLine(it.sliceNo, sayings[it.sliceNo] ?: "旁白", "平静", "自然朗读")
        })
        val payload = ObservationAdapter.toStage2Payload(result, assembly, slices, 0)
        assertEquals(setOf("L1", "L2"), payload.speakers.map { it.key }.toSet())
        assertEquals(setOf("L1", "L2"), payload.seqMap.values.toSet())
        assertEquals(2, payload.mergeSpeakers({ _, _ -> false }).speakers.size)
        assertEquals(1, payload.mergeSpeakers({ _, _ -> true }).speakers.size)
    }

    @Test fun V15_allFourSplitRisksAbsolutelyForbidLinking() {
        for (risk in listOf("同名不同人", "附身共体", "冒名顶替", "疑似分裂")) {
            assertEquals(risk, 2, decode(localPeople(risk)).people.size)
        }
    }
    @Test fun V18_weakAliasNeverQuickLinks() {
        for (grade in listOf("C", "D")) assertEquals(2, decode(localPeople(grade = grade)).people.size)
    }
    @Test fun V16_identityLongSentenceNeverMapsToAgeBand() {
        assertEquals("年龄细节", "年龄细节".attributeKey())
        assertNull(ObservationContract.normalizeSubKind("年龄细节"))
        val result = decode()
        val paragraphs = (1..19).map { CanonicalSpeechParagraph(it - 1, "原文第${it}行。", (it - 1) * 10) }
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, slices.map {
            ScriptLine(it.sliceNo, sayings[it.sliceNo] ?: "旁白", "平静", "自然朗读")
        })
        val payload = ObservationAdapter.toStage2Payload(result, assembly, slices, 0)
        val identity = payload.evidence.filter { it.kind == "职业身份" }
        assertTrue(identity.isNotEmpty())
        assertTrue(identity.all { it.kind.attributeKey() != "ageBand" })
    }
    @Test fun V17_oneObservationRetainsAllOriginalEvidenceLines() {
        val result = decode()
        val paragraphs = (1..19).map { CanonicalSpeechParagraph(it - 1, "原文第${it}行。", (it - 1) * 10) }
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, slices.map {
            ScriptLine(it.sliceNo, sayings[it.sliceNo] ?: "旁白", "平静", "自然朗读")
        })
        val payload = ObservationAdapter.toStage2Payload(result, assembly, slices, 0)
        val evidence = ObservationAssembly.buildEvidence("a", "book", payload.evidence)
        val (attrs, _) = ObservationAssembly.collectObservations("book", 0, payload.speakers,
            mapOf("L1" to "c1", "L2" to "c2", "L3" to "c3"), evidence, "a", payload.mentions)
        val matching = attrs.filter { it.value == "青云中学语文老师" }
        assertEquals(1, matching.size)
        val row = matching.single()
        assertEquals("[2,6]", row.refsJson)
        assertEquals(2, JSONArray(row.evidenceIdsJson).length())
        assertEquals("A", row.grade)
    }
    @Test fun V18_flatEvidenceGateNeverPromotesCOrD() {
        assertTrue(hasStrongEvidence(EvidenceMap(mapOf("B" to listOf(2), "D" to listOf(1)))))
        assertFalse(hasStrongEvidence(EvidenceMap(mapOf("C" to listOf(2), "D" to listOf(1)))))
        assertEquals("B", highestGrade(EvidenceMap(mapOf("B" to listOf(2), "D" to listOf(1)))))
        assertEquals(emptyList<Int>(), ObservationContract.evidence(JSONObject("""{"A":[[1,2]]}"""), 10).lines)
    }
    @Test fun V12_relationWithAbsentTargetKeepsText() {
        val root = JSONObject(fixture("s2_v12_full_sample.json"))
        person(root).getJSONObject("details").getJSONArray("relations").getJSONObject(0).put("targetId", "L999")
        val relation = decode(root).people.first().details.relations.single()
        assertNull(relation.targetId)
        assertEquals("李四", relation.target)
    }
    @Test fun V12_duplicatePeopleIsolateBothAndDisputedSaysBecomePending() {
        val root = JSONObject(fixture("s2_v12_full_sample.json"))
        person(root, 1).put("id", "L1")
        val result = decode(root)
        assertFalse(result.people.any { it.id == "L1" })
        assertEquals(sayings.keys.sorted(), result.people.first { it.id == "L_PENDING" }.says)
        assertTrue(result.people.all { it.base.gender.value in setOf("男", "女") && it.base.age.value != "未知" })
    }
}
