package io.legado.app.help.readaloud.fourstage

import android.app.Application
import io.legado.app.data.repository.AiModelTestCategory
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.help.readaloud.analysis.v4.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Permanent R2 regressions: original independent six scenario method bodies retained unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12Round2RegressionTest {

    private fun buildTwoSameNameWithRisk(riskKind: String, riskGrade: String = "A", targetId: String? = "L2"): String {
        fun opt(v: String, line: Int) = JSONObject().put("value", v).put("ev", JSONObject().put("A", JSONArray().put(line)))
        val risk = JSONObject()
            .put("target", "林砚")
            .put("targetId", targetId ?: JSONObject.NULL)
            .put("kind", riskKind)
            .put("reason", "同章出现两个独立意识，绝不能合并")
            .put("ev", JSONObject().put(riskGrade, JSONArray().put(2)))
        val p1 = JSONObject()
            .put("id", "L1").put("kind", "说话人").put("roleType", "核心")
            .put("says", JSONArray().put(1)).put("mentions", JSONArray())
            .put("base", JSONObject().put("name", opt("林砚", 1)).put("aliases", JSONArray())
                .put("gender", opt("男", 1)).put("age", opt("少年", 1)))
            .put("details", JSONObject())
            .put("other", JSONObject().put("splitRisks", JSONArray().put(risk)))
        val p2 = JSONObject()
            .put("id", "L2").put("kind", "说话人").put("roleType", "核心")
            .put("says", JSONArray().put(2)).put("mentions", JSONArray())
            .put("base", JSONObject().put("name", opt("林砚", 2)).put("aliases", JSONArray())
                .put("gender", opt("男", 2)).put("age", opt("少年", 2)))
            .put("details", JSONObject())
            .put("other", JSONObject())
        return JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("people", JSONArray().put(p1).put(p2)))).toString()
    }

    private fun buildFresh(raw: String): Pair<Stage2Payload, Triple<List<ChapterSlice>, ObservationResult, ScriptAssemblyResult>> {
        val paragraphs = listOf(
            CanonicalSpeechParagraph(0, "“我是本尊。”", 0),
            CanonicalSpeechParagraph(1, "“不，我才是！”", 10),
        )
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, listOf(
            ScriptLine(1, "林砚", "愤怒", "喝道"),
            ScriptLine(2, "林砚", "冷笑", "回应"),
        ))
        val result = ObservationContract.decode(raw, "c1", 2, mapOf(1 to "林砚", 2 to "林砚"))
        assertEquals("preview must preserve 2 characters under splitRisk", 2, result.people.size)
        val payload = ObservationAdapter.toStage2Payload(result, assembly, slices, 0)
        return payload to Triple(slices, result, assembly)
    }

    @Test fun r2_01_sameNameSharesBodyMustNeverMergeInProduction() {
        val (payload, _) = buildFresh(buildTwoSameNameWithRisk("附身共体"))
        assertEquals("附身共体 (SHARES_BODY) same-name speakers MUST remain 2 separate speakers in production!",
            2, payload.mergeSpeakers({ _, _ -> true }).speakers.size)
    }

    @Test fun r2_02_sameNameImpersonatesMustNeverMergeInProduction() {
        val (payload, _) = buildFresh(buildTwoSameNameWithRisk("冒名顶替"))
        assertEquals("冒名顶替 (IMPERSONATES) same-name speakers MUST remain 2 separate speakers in production!",
            2, payload.mergeSpeakers({ _, _ -> true }).speakers.size)
    }

    @Test fun r2_03_sameNameSuspectedSplitMustNeverMergeInProduction() {
        val (payload, _) = buildFresh(buildTwoSameNameWithRisk("疑似分裂"))
        assertEquals("疑似分裂 same-name speakers MUST remain 2 separate speakers in production!",
            2, payload.mergeSpeakers({ _, _ -> true }).speakers.size)
    }

    @Test fun r2_04_sameNameDifferentPersonWeakGradeOrNullTargetMustNeverMergeInProduction() {
        val (p1, _) = buildFresh(buildTwoSameNameWithRisk("同名不同人", riskGrade = "C", targetId = "L2"))
        val (p2, _) = buildFresh(buildTwoSameNameWithRisk("同名不同人", riskGrade = "A", targetId = null))
        assertEquals("C-grade 同名不同人 must NOT collapse in production!", 2, p1.mergeSpeakers({ _, _ -> true }).speakers.size)
        assertEquals("targetId=null 同名不同人 matching target name must NOT collapse in production!", 2, p2.mergeSpeakers({ _, _ -> true }).speakers.size)
    }

    @Test fun r2_05_extractionSnapshotRestorePreservesSplitRiskBoundary() {
        for (targetId in listOf("L2", null)) {
            val (payload, triple) = buildFresh(buildTwoSameNameWithRisk("冒名顶替", targetId = targetId))
            val (slices, result, assembly) = triple
            val aid = "an_r2_05"
            val localSpeakers = ObservationAssembly.buildLocalSpeakers(aid, payload.speakers)
            val segments = ObservationAssembly.applyStage2(assembly.segments, payload.seqMap, assembly.directions).map { seg ->
                val localKey = payload.seqMap[seg.seq]
                seg.copy(analysisId = aid, bookKey = "b", localSpeakerId = localKey?.let { "$aid#$it" })
            }
            val evidence = ObservationAssembly.buildEvidence(aid, "b", payload.evidence)
            val encoded = ExtractionSnapshot.encode(
                quality = "ok", directions = assembly.directions, payload = payload,
                voices = result.voices, slices = slices, edges = result.edges, risks = result.risks,
                contexts = emptyMap(), s2Fingerprint = "fp1",
            )
            val restored = ExtractionSnapshot.decode(JSONObject(encoded), "fp1", segments, localSpeakers, evidence)
            assertNotNull("checkpoint must restore", restored)
            assertEquals("Restored EXTRACTED payload (targetId=$targetId) must NOT collapse splitRisk same-name speakers!",
                2, restored!!.payload.mergeSpeakers({ _, _ -> true }).speakers.size)
        }
    }

    @Test fun r2_06_http200NullChoicesWithExplicitErrorMustFail() {
        val body = """{"choices":null,"error":{"message":"insufficient quota","code":"insufficient_quota"}}"""
        val res = AiModelTestCategory.response(200, body, 25)
        assertFalse("HTTP 200 with choices:null and explicit error object must fail, got $res", res.ok)
        assertEquals(AiModelTestCategory.QUOTA, res.category)
        val okBoolErr = AiModelTestCategory.response(200, """{"error":false,"status":"ok"}""", 18)
        assertTrue("HTTP 200 with error:false must pass, got $okBoolErr", okBoolErr.ok)
    }
}
