package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.SpeechAnalysisPipelineV4
import io.legado.app.help.readaloud.analysis.v4.V4Prompts
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class FourStageRound2ContractTest {
    @Test fun `设置页与生产唯一S3协议均为chapters而非旧QKE外壳`() {
        assertEquals(FourStagePrompts.DEFAULT_S3, SpeechAnalysisPipelineV4.defaultPrompt("resolve"))
        val example = V4Prompts.protocolExample("resolve")
        assertTrue(example.contains("\"chapters\""))
        assertTrue(example.contains("\"questionId\""))
        assertFalse(example.contains("\"target\""))
        assertFalse(example.contains("\"evidence\""))
        val questions = mapOf("Q1" to ResolveQuestion("Q1", mapOf("k1" to "chr1"), mapOf("p1" to true, "p2" to true)))
        assertEquals("SAME", ResolveContract.decode(example, "c1", questions).single().verdict)
    }

    @Test fun `唯一强动作门禁仅认A与B证据且弱级不能发身份强锚`() {
        assertTrue(isStrongGrade("A")); assertTrue(isStrongGrade("B"))
        for (grade in listOf("C", "D", "未知", "")) {
            assertFalse(isStrongGrade(grade))
            assertFalse(hasStrongEvidence(EvidenceMap(mapOf(grade to listOf(1)))))
        }
        assertTrue(hasStrongEvidence(EvidenceMap(mapOf("B" to listOf(1)))))
        assertFalse(hasStrongEvidence(EvidenceMap(mapOf("A" to emptyList()))))
    }

    @Test fun `事实与身份保留平铺离散行号且D级存疑不发DIRECT`() {
        val paragraphs = listOf(CanonicalSpeechParagraph(0, "第一句。第二句。第三句。第四句。", 0))
        val slices = ChapterSlicer.slice(paragraphs)
        assertEquals(4, slices.size)
        val lines = slices.map { ScriptLine(it.sliceNo, "张三", "平静", "自然朗读") }
        val refs = listOf(1, 2, 3, 4)
        val result = ObservationResult(listOf(PersonObsV2("L1", "说话人", "核心", refs, emptyList(),
            BaseObs(OptObs("张三", EvidenceMap(mapOf("A" to refs))), emptyList(),
                OptObs("女", EvidenceMap(mapOf("D" to refs))), OptObs("青年", EvidenceMap(mapOf("C" to refs)))),
            DetailsObs(identity = listOf(OptObs("掌柜", EvidenceMap(mapOf("A" to refs))))))))
        val payload = ObservationAdapter.toStage2Payload(result, ScriptAssembly.assemble(paragraphs, slices, lines), slices, 0)
        val gender = payload.evidence.filter { it.kind == "GENDER" }
        assertEquals(4, gender.size)
        assertTrue(gender.all { !it.verified && it.support == "INFERRED" && it.refsJson == "[1,2,3,4]" })
        val facts = payload.evidence.filter { it.kind == "职业身份" }
        assertEquals(4, facts.size)
        assertTrue(facts.all { it.refsJson == "[1,2,3,4]" && it.objectText == "掌柜" })
    }
}
