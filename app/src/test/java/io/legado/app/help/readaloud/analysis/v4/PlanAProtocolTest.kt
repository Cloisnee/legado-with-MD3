package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.CardRejected
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [35])
class PlanAProtocolTest {

    private fun chapter(
        index: Int = 0,
        bodies: List<String> = listOf(
            "哭男扶住车门，说：“我叫平树。”",
            "女司机低声问：“白医生到了吗？”",
            "哭男摇了摇头：“还没有。”",
        ),
    ): BatchAnalysisRunner.ChapterText {
        var position = 0
        val paragraphs = bodies.mapIndexed { i, text ->
            CanonicalSpeechParagraph(i, text, position).also { position += text.length + 1 }
        }
        return BatchAnalysisRunner.ChapterText(
            chapterIndex = index, chapterLabel = "第1章", paragraphs = paragraphs,
            prevText = "", nextText = "", contentHash = "hash",
        )
    }

    private fun segments(chapter: BatchAnalysisRunner.ChapterText): List<RaSegment> = listOf(
        segment(chapter, 0, 9, 16),
        segment(chapter, 1, 7, 16),
        segment(chapter, 2, 7, 13),
    )

    private fun segment(chapter: BatchAnalysisRunner.ChapterText, p: Int, start: Int, end: Int): RaSegment {
        val paragraph = chapter.paragraphs[p]
        return RaSegment(
            id = "", analysisId = "", bookKey = "", chapterIndex = 0,
            paragraphIndex = paragraph.index, start = start, end = end,
            chapterPosition = paragraph.chapterPosition + start,
            text = paragraph.text.substring(start, end), roleType = SpeechRoleType.Character,
        )
    }

    @Test
    fun `1B valid card keeps first-slot identity and free emotion`() {
        val text = chapter()
        val card = LineDirectorCard(text, segments(text), 0, 0, listOf("白医生"))
        val payload = card.decode(JSONObject("""
            {"lines":{
              "s1":{"ref":"s1","name":"哭男","emotion":"忐忑","instruction":"略有迟疑地报出名字。","at":"p1"},
              "s2":{"ref":"s2","name":"女司机","emotion":"担忧","instruction":"放轻声音，句尾略扬。","at":"p2"},
              "s3":{"ref":"s1","name":"哭男","emotion":"平静","instruction":"自然朗读","at":"p3"}
            }}
        """.trimIndent()))
        assertEquals(3, payload.lines.size)
        assertEquals(mapOf(1 to "s1", 2 to "s2", 3 to "s1"), payload.seqMap)
        assertEquals(listOf("s1", "s2"), payload.speakers.map { it.localKey })
        assertEquals("忐忑", payload.lines.first().emotion)
    }

    @Test
    fun `1B rejects missing key and forward reference`() {
        val text = chapter()
        val card = LineDirectorCard(text, segments(text), 0, 0, emptyList())
        val rejected = runCatching {
            card.decode(JSONObject("""
                {"lines":{
                  "s1":{"ref":"s2","name":"哭男","emotion":"忐忑","instruction":"读。","at":"p1"},
                  "s2":{"ref":"s2","name":"女司机","emotion":"担忧","instruction":"读。","at":"p2"}
                }}
            """.trimIndent()))
        }.exceptionOrNull()
        assertTrue(rejected is CardRejected)
    }

    @Test
    fun `1B downgrades unsupported narrator correction to unknown`() {
        val text = chapter()
        val card = LineDirectorCard(text, segments(text), 0, 0, emptyList())
        val payload = card.decode(JSONObject("""
            {"lines":{
              "s1":{"ref":"N","name":"旁白","emotion":"平静","instruction":"自然朗读","at":"none"},
              "s2":{"ref":"s2","name":"女司机","emotion":"担忧","instruction":"读。","at":"p2"},
              "s3":{"ref":"s2","name":"女司机","emotion":"平静","instruction":"读。","at":"p3"}
            }}
        """.trimIndent()))
        assertEquals("U1", payload.lines.first().localKey)
        assertEquals(0, payload.narratorCorrections)
    }

    @Test
    fun `observation isolates bad leaves and duplicate mentions`() {
        val text = chapter()
        val directions = LineDirectionPayload(
            lines = listOf(
                LineDirection(1, "s1", "s1", "哭男", "忐忑", "读。", "p1"),
                LineDirection(2, "s2", "s2", "女司机", "担忧", "读。", "p2"),
                LineDirection(3, "s1", "s1", "哭男", "平静", "读。", "p3"),
            ),
            speakers = listOf(
                LineSpeaker("s1", "哭男", listOf("哭男"), 1),
                LineSpeaker("s2", "女司机", listOf("女司机"), 2),
            ),
            narratorCorrections = 0,
        )
        val card = ObservationCard(text, directions, emptyList(), emptyList())
        val result = card.decode(JSONObject("""
            {"mentions":[
              {"key":"M1","surface":"白医生","at":"p2","quote":"白医生"},
              {"key":"M1","surface":"重复","at":"p2","quote":"白医生"},
              {"key":"M2","surface":"无锚","at":"p9","quote":"无锚"}
            ],"facts":[
              {"sub":"s1","kind":"ALIAS_EQUAL","value":"平树","other":"none","mode":"SELF_REPORT","polarity":"AFFIRM","anchors":[{"at":"p1","quote":"我叫平树"}]},
              {"sub":"s2","kind":"RELATION","value":"询问","other":"M1","mode":"NARRATION","polarity":"AFFIRM","anchors":[{"at":"p2","quote":"白医生"}]},
              {"sub":"s1","kind":"BOGUS","value":"x","other":"none","mode":"NARRATION","polarity":"AFFIRM","anchors":[{"at":"p1","quote":"平树"}]},
              {"sub":"M1","kind":"GENDER","value":"女","other":"none","mode":"NARRATION","polarity":"AFFIRM","anchors":[{"at":"p2","quote":"白医生"}]}
            ]}
        """.trimIndent()))
        assertEquals(0, result.mentions.size) // M1 duplicate → both isolated; M2 bad at → isolated
        assertEquals(1, result.accepted) // only s1 self-report remains
        assertEquals(3, result.discarded) // relation to isolated M1, bogus, M1 gender
        assertEquals(0, result.degraded)
    }

    @Test
    fun `ambiguous repeated quote is contested not strong`() {
        val text = chapter(bodies = listOf("他两次念道：“等我。”“等我。”"))
        val directions = LineDirectionPayload(
            lines = listOf(LineDirection(1, "s1", "s1", "他", "平静", "读。", "p1")),
            speakers = listOf(LineSpeaker("s1", "他", listOf("他"), 1)),
            narratorCorrections = 0,
        )
        val card = ObservationCard(text, directions, emptyList(), emptyList())
        val result = card.decode(JSONObject("""
            {"mentions":[],"facts":[
              {"sub":"s1","kind":"EVENT","value":"等待","other":"none","mode":"NARRATION","polarity":"AFFIRM","anchors":[{"at":"p1","quote":"等我"}]}
            ]}
        """.trimIndent()))
        assertEquals(1, result.accepted)
        assertEquals(1, result.degraded)
        assertEquals("CONTESTED", result.facts.single().support)
        assertTrue(result.facts.single().located.single().ambiguous)
    }

    @Test
    fun `alias projection rejects hearsay negation and mimicry`() {
        data class Case(val body: String, val support: String, val polarity: String, val mode: String, val expected: Boolean)
        val cases = listOf(
            Case("哭男扶住车门，说：“我叫平树。”", "DIRECT", "AFFIRM", "SELF_REPORT", true),
            Case("有人猜哭男就是平树，但没人能作证。", "INFERRED", "AFFIRM", "CONJECTURE", false),
            Case("登记员已核对二人的证件：哭男不是平树。", "DIRECT", "DENY", "NARRATION", false),
            Case("哭男模仿车里小孩的语气说道：“我叫平树。”", "DIRECT", "AFFIRM", "SELF_REPORT", false),
        )
        cases.forEach { case ->
            val text = chapter(bodies = listOf(case.body))
            val start = text.paragraphs.first().text.indexOf("平树")
            val fact = FactInput(
                sub = "s1", kind = "ALIAS_EQUAL", value = "平树", other = "none",
                mode = case.mode, polarity = case.polarity,
                anchors = listOf(AnchorInput("p1", "平树")),
                located = listOf(EvidenceLocator.Located(0, start, start + 2, "平树", "EXACT", false)),
                support = case.support, assertion = case.polarity, locator = "EXACT", ambiguous = false,
            )
            val directions = LineDirectionPayload(
                lines = listOf(LineDirection(1, "s1", "s1", "哭男", "平静", "读。", "p1")),
                speakers = listOf(LineSpeaker("s1", "哭男", listOf("哭男"), 1)),
                narratorCorrections = 0,
            )
            val projected = ObservationProjection.build(
                directions, ObservationPayload(listOf(), listOf(fact), 1, 0, 0, emptyList()),
                0, text.paragraphs,
            )
            assertEquals(case.body, case.expected, projected.evidence.firstOrNull()?.verified == true)
        }
    }

    @Test
    fun `checkpoint roundtrip preserves segments and directions`() {
        val text = chapter()
        val segs = segments(text)
        val restored = PlanACheckpoints.decodeSegments(text.paragraphs, PlanACheckpoints.encodeSegments(segs))
        assertEquals(3, restored.size)
        assertEquals(segs[0].start, restored[0].start)
        assertEquals(segs[0].text, restored[0].text)
        val payload = LineDirectionPayload(
            listOf(LineDirection(1, "s1", "s1", "哭男", "忐忑", "读。", "p1")),
            listOf(LineSpeaker("s1", "哭男", listOf("哭男"), 1)), 0,
        )
        val decoded = PlanACheckpoints.decodeDirections(PlanACheckpoints.encodeDirections(payload))
        assertEquals("忐忑", decoded.lines.single().emotion)
        assertEquals("s1", decoded.speakers.single().localKey)
    }
}
