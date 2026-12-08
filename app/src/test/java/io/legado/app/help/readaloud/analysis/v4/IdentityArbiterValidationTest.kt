package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.v4.RaCharacterCard
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class IdentityArbiterValidationTest {

    private fun question(): IdentityQuestion {
        val speaker = RaLocalSpeaker(
            id = "a#L1",
            analysisId = "a",
            localKey = "L1",
            surfaceNames = listOf("沈七"),
            primaryName = "沈七",
            roleType = "核心",
        )
        val card = RaCharacterCard(
            characterId = "chr_1",
            displayName = "沈孤鸿",
            aliases = emptyList(),
            roleType = "核心",
            gender = "男",
            ageBand = "男青年",
            firstChapter = 0,
            lastChapter = 0,
            timeline = emptyList(),
            relations = emptyList(),
            voiceProfiles = emptyList(),
            keyEvidence = emptyList(),
        )
        val evidence = RaEvidence(
            id = "ev1",
            bookKey = "bk",
            analysisId = "a",
            sourceChapter = 1,
            paragraphIndex = 0,
            start = 0,
            end = 6,
            excerpt = "沈七即沈孤鸿",
            type = RaEvidenceType.ALIAS_EQUAL,
            subjectLocalId = speaker.id,
            objectText = "沈孤鸿",
            scope = RaEvidenceScope.MAIN_TEXT,
            verified = true,
            grade = "A",
        )
        val candidateEvidence = RaEvidence(
            id = "ev2",
            bookKey = "bk",
            analysisId = "a",
            sourceChapter = 0,
            paragraphIndex = 0,
            start = 0,
            end = 4,
            excerpt = "沈孤鸿推开院门",
            type = RaEvidenceType.ALIAS_EQUAL,
            objectText = "沈孤鸿",
            scope = RaEvidenceScope.MAIN_TEXT,
            verified = true,
            grade = "A",
        )
        return IdentityQuestion(
            key = "Q1",
            chapterLabel = "第2章",
            speaker = speaker,
            evidence = listOf(evidence),
            contextText = "沈七即沈孤鸿",
            candidates = listOf(card),
            candidateEvidence = mapOf("chr_1" to listOf(candidateEvidence)),
            independentNames = mapOf("chr_1" to setOf("沈孤鸿")),
        )
    }

    /**
     * 2026-12-04 验收协议升级（P0-2）：裁决输入从旧 `characterId` + 内联引文
     * 改为 11 §5 的 `target:"K1"` + `evidence:["E1"]` 白名单。断言目标不变：
     * 越权/伪造证物必须降级、有效证物保留置信度、重复/缺失题号不得被当作有效裁决。
     */
    private fun raw(evidence: String = "\"E1\",\"E2\"", duplicate: Boolean = false): String {
        val dup = if (duplicate) {
            "{\"q\":\"Q1\",\"verdict\":\"UNKNOWN\",\"target\":\"none\",\"confidence\":0.2,\"reason\":\"y\",\"evidence\":[]}"
        } else {
            ""
        }
        val second = if (dup.isEmpty()) "" else ",$dup"
        return """
            {"decisions":[
              {"q":"Q1","verdict":"SAME","target":"K1","confidence":0.99,"reason":"x",
               "evidence":[$evidence],"updates":[]}$second
            ]}
        """.trimIndent()
    }

    @Test
    fun `unknown exhibit key cannot keep same confidence`() {
        val outcome = validateIdentityDecisions(raw("\"E9\""), listOf(question()))
        val answer = outcome.data!!.single()
        assertEquals(RaVerdict.UNKNOWN, answer.verdict)
        assertEquals(0f, answer.confidence, 0.001f)
    }

    @Test
    fun `valid exhibits keep same confidence`() {
        val outcome = validateIdentityDecisions(raw(), listOf(question()))
        val answer = outcome.data!!.single()
        assertEquals(RaVerdict.SAME, answer.verdict)
        assertEquals(0.99f, answer.confidence, 0.001f)
    }

    @Test
    fun `duplicate q is downgraded to unknown`() {
        val outcome = validateIdentityDecisions(raw(duplicate = true), listOf(question()))
        assertEquals(RaVerdict.UNKNOWN, outcome.data!!.single().verdict)
    }

    @Test
    fun `missing q is downgraded to unknown`() {
        val outcome = validateIdentityDecisions("""{"decisions":[]}""", listOf(question()))
        assertEquals(RaVerdict.UNKNOWN, outcome.data!!.single().verdict)
    }
    @Test
    fun `v11 cannot wins and wrong candidate anchor never merges`() {
        val q = question().copy(cannotCharacterIds = setOf("chr_1"))
        val raw = """{"chapters":{"c1":{"decisions":[{"questionId":"Q1","verdict":"SAME","candidateKey":"k1","proofKeys":["p1","p2"],"confidence":0.99}]}}}"""
        assertEquals(RaVerdict.UNKNOWN, validateIdentityDecisions(raw, listOf(q)).data!!.single().verdict)
        val unanchored = question().copy(independentNames = mapOf("chr_1" to setOf("李四")), candidateEvidence = emptyMap())
        assertEquals(RaVerdict.UNKNOWN, validateIdentityDecisions(raw.replace(",\"p2\"", ""), listOf(unanchored)).data!!.single().verdict)
    }

    @Test
    fun `v11 duplicate verdict and absent chapter decisions reject envelope`() {
        val good = """{"chapters":{"c1":{"decisions":[{"questionId":"Q1","verdict":"SAME","candidateKey":"k1","proofKeys":["p1","p2"],"confidence":0.99}]}}}"""
        val duplicate = good.replace("\"verdict\":\"SAME\"", "\"verdict\":\"UNKNOWN\",\"verdict\":\"SAME\"")
        assertNull(validateIdentityDecisions(duplicate, listOf(question())).data)
        assertNull(validateIdentityDecisions("""{"chapters":{}}""", listOf(question())).data)
        assertEquals(RaVerdict.SAME, validateIdentityDecisions(good, listOf(question())).data!!.single().verdict)
    }

}
