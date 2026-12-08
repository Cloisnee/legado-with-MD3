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

    @Test fun `唯一强动作门禁排除所有未知和弱证据轴`() {
        assertTrue(isStrongAction("A", "肯定", "叙述", "现场", true))
        for (mode in listOf("传闻", "推测", "模仿", "未知")) {
            assertFalse(isStrongAction("A", "肯定", mode, "现场", true))
        }
        for (scope in listOf("想象", "未知")) assertFalse(isStrongAction("A", "肯定", "叙述", scope, true))
        for (grade in listOf("C", "D")) assertFalse(isStrongAction(grade, "肯定", "叙述", "现场", true))
        assertFalse(isStrongAction("A", "肯定", "叙述", "现场", false))
        assertFalse(isStrongAction("A", "否定", "叙述", "现场", true))
        assertTrue(isStrongAction("A", "否定", "叙述", "现场", true, requireAffirm = false))
    }

    @Test fun `事实与身份保留原始离散完整闭区间且D级存疑不发DIRECT`() {
        val paragraphs = listOf(CanonicalSpeechParagraph(0, "第一句。第二句。第三句。第四句。", 0))
        val slices = ChapterSlicer.slice(paragraphs)
        assertEquals(4, slices.size)
        val lines = slices.map { ScriptLine(it.sliceNo, "张三", "平静", "自然朗读") }
        val result = ObservationResult(
            people = listOf(PersonObs("L1", "张三", "核心", says = listOf(1, 2, 3, 4),
                gender = GenderObs("女", "存疑", "D", listOf(1..3, 4..4)))),
            facts = listOf(FactObs("F1", "L1", ObsGroup.IDENTITY, "职业", "掌柜", grade = "A", refs = listOf(1..3, 4..4))),
            edges = emptyList(), risks = emptyList(), voices = emptyList(),
            issues = emptyList(),
        )
        val payload = ObservationAdapter.toStage2Payload(result, ScriptAssembly.assemble(paragraphs, slices, lines), slices, 0)
        val gender = payload.evidence.filter { it.kind == "GENDER" }
        assertEquals(2, gender.size)
        assertTrue(gender.all { !it.verified && it.support == "INFERRED" && it.refsJson == "[[1,3],[4,4]]" })
        assertTrue(payload.evidence.filter { it.kind == "职业" }.all { it.refsJson == "[[1,3],[4,4]]" })
    }
}
