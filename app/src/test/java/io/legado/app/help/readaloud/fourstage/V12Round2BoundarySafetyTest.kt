package io.legado.app.help.readaloud.fourstage

import android.app.Application
import io.legado.app.data.repository.AiModelTestCategory
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.help.readaloud.analysis.v4.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R2 boundary counterexamples: guards survive remapping without becoming a global merge ban. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12Round2BoundarySafetyTest {
    private fun speaker(key: String, name: String) = Stage2Speaker(key, name, roleType = "核心")
    private fun proof(subject: String, target: String?, name: String, kind: String = "分裂风险") =
        Stage2Evidence(type = if (kind == "ALIAS_EQUAL") RaEvidenceType.ALIAS_EQUAL else RaEvidenceType.ATTRIBUTE,
            kind = kind, subjectKey = subject, objectKey = target, objectText = name,
            chapter = 1, paragraphIndex = 0, start = 0, end = 4, quote = "原文证据",
            detail = if (kind == "分裂风险") name else "", grade = "A")
    private fun sameName() = Stage2Payload(mapOf(1 to "L1", 2 to "L2"),
        listOf(speaker("L1", "林砚"), speaker("L2", "林砚")), emptyList(), emptyList())

    @Test fun V15_r2_safeSameNameStillMergesButCannotStillWins() {
        assertEquals(1, sameName().mergeSpeakers({ _, _ -> true }).speakers.size)
        assertEquals(2, sameName().mergeSpeakers({ _, _ -> false }).speakers.size)
    }

    @Test fun V15_r2_riskOnEitherEndpointBlocksEveryGrade() {
        for (grade in listOf("A", "B", "C", "D")) {
            for ((from, to) in listOf("L1" to "L2", "L2" to "L1")) {
                val payload = sameName().copy(evidence = listOf(proof(from, to, "林砚").copy(grade = grade, verified = false)))
                assertEquals("grade=$grade direction=$from->$to", 2, payload.mergeSpeakers({ _, _ -> true }).speakers.size)
            }
        }
    }

    @Test fun V15_r2_subjectAndObjectRemapProtectChainedStrongAliases() {
        val speakers = listOf(speaker("L1", "林砚"), speaker("L2", "青衣客"), speaker("L3", "沈七"))
        val aliases = listOf(proof("L1", "L2", "青衣客", "ALIAS_EQUAL"), proof("L2", "L3", "沈七", "ALIAS_EQUAL"))
        for (risk in listOf(proof("L2", "L3", "沈七"), proof("L3", "L2", "青衣客"))) {
            val merged = Stage2Payload(mapOf(1 to "L1", 2 to "L2", 3 to "L3"), speakers, emptyList(), aliases + risk)
                .mergeSpeakers({ _, _ -> true })
            assertEquals(2, merged.speakers.size)
            assertEquals(merged.seqMap[1], merged.seqMap[2])
            assertNotEquals(merged.seqMap[2], merged.seqMap[3])
        }
    }

    @Test fun V15_r2_normalizedAliasTargetAndCheckpointAnchorBlockWithoutObjectId() {
        val payload = Stage2Payload(mapOf(1 to "L1", 2 to "L2"),
            listOf(speaker("L1", "林砚"), speaker("L2", "青衣客").copy(aliases = listOf("沈七"))), emptyList(),
            listOf(proof("L1", "L2", "青衣客", "ALIAS_EQUAL")))
        for (risk in listOf(proof("L1", null, " 沈七 "),
            proof("L2", null, "").copy(anchorsJson = """[{"target":" 林砚 "}]"""))) {
            assertEquals(2, payload.copy(evidence = payload.evidence + risk).mergeSpeakers({ _, _ -> true }).speakers.size)
        }
    }

    @Test fun V15_r2_unrelatedContextBlankAndMalformedRisksDoNotBlockSafeMerge() {
        val risks = listOf(proof("L1", "L404", "无关人"), proof("L404", "L2", "林砚"),
            proof("L1", "L2", "林砚").copy(scope = RaEvidenceScope.CONTEXT_CLUE),
            proof("L1", null, "").copy(anchorsJson = "not json"),
            proof("L1", null, "").copy(anchorsJson = "[]"))
        for (risk in risks) assertEquals(risk.toString(), 1,
            sameName().copy(evidence = listOf(risk)).mergeSpeakers({ _, _ -> true }).speakers.size)
    }

    private fun adapterFixture(targetId: String?, mention: Boolean): Stage2Payload {
        val paragraphs = listOf(CanonicalSpeechParagraph(0, "“我是本尊。”", 0), CanonicalSpeechParagraph(1, "“我见过沈七。”", 10))
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices,
            listOf(ScriptLine(1, "林砚", "平静", "自然朗读"), ScriptLine(2, "林砚", "平静", "自然朗读")))
        val ev = EvidenceMap(mapOf("A" to listOf(1)))
        fun person(id: String, name: String, says: List<Int>) = PersonObsV2(id,
            if (says.isEmpty()) "被提及人" else "说话人", "核心", says, if (says.isEmpty()) listOf(2) else emptyList(),
            BaseObs(OptObs(name, ev), emptyList(), OptObs("男", ev), OptObs("少年", ev)))
        val first = person("L1", "林砚", listOf(1, 2)).copy(
            details = DetailsObs(relations = listOf(RelationObs("沈七", "L2", "师徒", ev))),
            other = OtherObs(listOf(SplitRiskObs("沈七", targetId, "疑似分裂", "身份待核", ev)),
                listOf(VoiceChangeObs("伪装", "老者音", null, "男", "老年", "核心", listOf(1), "scene", ev))))
        return ObservationAdapter.toStage2Payload(ObservationResult(listOf(first,
            person("L2", "沈七", if (mention) emptyList() else listOf(2)))), assembly, slices, 0)
    }

    @Test fun V15_r2_adapterKeepsOnlyExistingSpeakerOrMentionRiskTargets() {
        for (mention in listOf(false, true)) {
            for (targetId in listOf("L2", "L404", null)) {
                val payload = adapterFixture(targetId, mention)
                val risk = payload.evidence.single { it.kind == "分裂风险" }
                assertEquals(targetId?.takeIf { it == "L2" }, risk.objectKey)
                assertEquals("沈七", risk.detail)
                assertEquals("沈七", JSONArray(risk.anchorsJson).getJSONObject(0).getString("target"))
                val locals = (payload.speakers + payload.mentions).map { "aid#${it.key}" }.toSet()
                val stored = ObservationAssembly.buildEvidence("aid", "book", payload.evidence)
                assertTrue(stored.all { it.objectLocalId.isEmpty() || it.objectLocalId in locals })
                assertEquals(if (targetId == "L2") "aid#L2" else "", stored.single { it.subKind == "分裂风险" }.objectLocalId)
            }
        }
    }

    @Test fun V15_r2_targetAnchorNeverLeaksToRelationOrVoiceState() {
        val payload = adapterFixture("L2", true)
        val unrelated = payload.evidence.filter { it.type in setOf(RaEvidenceType.RELATION, RaEvidenceType.VOICE_STATE) }
        assertEquals(2, unrelated.size)
        assertTrue(unrelated.all { !JSONArray(it.anchorsJson).getJSONObject(0).has("target") })
        val stored = ObservationAssembly.buildEvidence("aid", "book", unrelated)
        assertEquals("沈七|师徒|L2", stored.single { it.type == RaEvidenceType.RELATION }.objectText)
        assertEquals("老者音|伪装|scene", stored.single { it.type == RaEvidenceType.VOICE_STATE }.objectText)
    }

    @Test fun V08_r2_allThreeNullPayloadKeysWithExplicitErrorFail() {
        for (key in listOf("choices", "candidates", "content")) {
            val raw = JSONObject().put(key, JSONObject.NULL).put("error", JSONObject().put("message", "insufficient quota"))
            val res = AiModelTestCategory.response(200, raw.toString(), 9)
            assertFalse(key, res.ok)
            assertEquals(AiModelTestCategory.QUOTA, res.category)
        }
    }

    @Test fun V08_r2_booleanErrorsAndValidPayloadPrecedence() {
        for (error in listOf(false, JSONObject.NULL, "", JSONObject(), JSONArray())) {
            assertTrue(error.toString(), AiModelTestCategory.response(200,
                JSONObject().put("error", error).put("choices", JSONObject.NULL).toString(), 1).ok)
        }
        val failure = AiModelTestCategory.response(200, """{"error":true}""", 1)
        assertFalse(failure.ok)
        assertEquals(AiModelTestCategory.OTHER, failure.category)
        for (key in listOf("choices", "candidates", "content")) {
            assertTrue(key, AiModelTestCategory.response(200, JSONObject().put(key, JSONArray())
                .put("error", JSONObject().put("message", "unauthorized quota not found")).toString(), 1).ok)
        }
        assertFalse(AiModelTestCategory.response(401, """{"error":false,"choices":[]}""", 1).ok)
    }
}
