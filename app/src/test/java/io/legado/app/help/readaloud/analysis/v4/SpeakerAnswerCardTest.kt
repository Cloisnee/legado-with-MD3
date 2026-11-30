package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.help.readaloud.analysis.AnswerCardStream
import io.legado.app.help.readaloud.analysis.CardRejected
import io.legado.app.help.readaloud.analysis.QuoteSpeechRules
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.StringReader

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class SpeakerAnswerCardTest {
    @Test fun `addresses are not speakers and needed quotes are anchored`() {
        val (task, segments) = task("掌柜李四对客人张三说：“张三，留步。”", "客人张三转身回答：“好，我等你。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val response = chapterCard(listOf(person("B1", "李四"), person("B2", "张三")),
            answer("李四", "B1", "direct", "p1u1", "掌柜李四对客人张三说"),
            answer("张三", "B2", "direct", "p2u1", "客人张三转身回答"))
        val fullExcerpt = "掌柜李四对客人张三说：“张三，留步。”"
        val fullQuote = JSONObject(response.toString()).apply {
            getJSONObject("answers").put("s1", answer("李四", "B1", "direct", "p1", fullExcerpt))
        }
        assertEquals(fullExcerpt, decode(card, fullQuote).evidence.first().quote)
        fullQuote.getJSONObject("answers").put("s1", answer("张三", "B2", "direct", "p1", fullExcerpt))
        assertEquals("s1:actor-conflict", assertThrows(CardRejected::class.java) { decode(card, fullQuote) }.issue)

        val decoded = decode(card, response)
        assertEquals(mapOf(1 to "B1", 2 to "B2"), decoded.seqMap)
        assertEquals(listOf(0, 1), decoded.evidence.map { it.paragraphIndex })
        assertTrue(decoded.evidence.all { it.verified && it.type == RaEvidenceType.SPEAKER_ATTRIBUTION })
        val wrong = listOf<(JSONObject) -> Unit>(
            { it.getJSONObject("answers").put("s2", answer("李四", "B1", "direct", "p2u1", "客人张三转身回答")) },
            { it.getJSONObject("answers").getJSONObject("s1").put("at", "p2u1") },
            { it.getJSONObject("answers").getJSONObject("s1").put("name", "张三") },
            { it.getJSONObject("answers").getJSONObject("s1").put("text", "改写") },
            { it.put("people", JSONArray().put(person("B1", "李四"))) },
            { it.getJSONArray("people").put(person("B1", "张三")) },
            { it.getJSONObject("answers").getJSONObject("s1").put("quote", "不存在的引文") },
            { it.getJSONObject("answers").put("s1", answer("李四", "B1", "direct", "p1u2", "张三，留步。")) },
        )
        wrong.forEach { mutate ->
            assertThrows(CardRejected::class.java) { decode(card, JSONObject(response.toString()).apply(mutate)) }
        }
    }

    @Test fun `one whole paragraph for speaking and a separate anchor for alias equality`() {
        val identity = "原来顾一就是云客。"
        val utterance = "“先关门。”"
        val clause = "云客抬眼，对老魏说"
        val full = "$clause：$utterance"
        val (task, segments) = task(identity, full)
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        assertTrue("[p2] ${JSONObject.quote(full)}" in card.prompt.lines())
        assertTrue(card.prompt.lineSequence().any { "[s1 □]${JSONObject.quote(utterance)}" in it })
        val person = person("B1", "顾一").put("aliases", JSONArray().put("云客"))
        val fact = JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1").put("object", "云客")
            .put("detail", "就是").put("at", "p1").put("quote", identity)
        val speech = answer("顾一", "B1", "direct", "p2", clause)
        val row = chapterCard(listOf(person), speech).put("evidence", JSONArray().put(fact))

        val decoded = decode(card, row)
        assertEquals(mapOf(1 to "B1"), decoded.seqMap)
        assertEquals(listOf("云客"), decoded.speakers.single().aliases)
        assertEquals(listOf(0, 1), decoded.evidence.map { it.paragraphIndex })
        assertTrue(decoded.evidence.all { it.verified })

        speech.put("quote", identity + clause)
        assertEquals("s1:excerpt", assertThrows(CardRejected::class.java) { decode(card, row) }.issue)
        speech.put("quote", clause)
        fact.put("subject", "顾一")
        assertEquals("alias-proof", assertThrows(CardRejected::class.java) { decode(card, row) }.issue)
    }

    @Test fun `narrator and unknown do not replace a missing answer or add an identity claim`() {
        val (task, segments) = task("“有谁在？”", "“来不及了。”", "匾额上刻着：“一路顺风。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val reply = chapterCard(emptyList(),
            answer("待辨", "U", "unknown", "none", "无明确依据"),
            answer("待辨", "U", "unknown", "none", "无明确依据"),
            answer("旁白", "N", "narrator", "p3u1", "匾额上刻着"))
        val result = decode(card, reply)
        assertEquals(listOf("U1", "U2", "N"), result.seqMap.values.toList())
        assertTrue(result.evidence.isEmpty() && result.speakers.all { it.allNames.isEmpty() })
        val local = ObservationAssembly.buildLocalSpeakers("fixture", result.speakers, true, "random-response")
        assertTrue(local.all { it.batchEntityId == null })
        val bound = SpeakerBinder.bind(ObservationAssembly.applyStage2(segments, result.seqMap), local,
            mapOf("U1" to "provisional-1", "U2" to "provisional-2"), result.seqMap)
        assertEquals(listOf("provisional-1", "provisional-2"), bound.filter { it.seq > 0 }.map { it.characterId })
        assertEquals(SpeechRoleType.Narrator, bound.last().roleType)
        assertEquals(task.paragraphs.joinToString("") { it.text }, bound.joinToString("") { it.text })
    }

    @Test fun `an isolated quote cannot supply its own attribution evidence`() {
        val (task, segments) = task("李四说：“时候到了。”", "风声停了。", "“快走。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val first = answer("李四", "B1", "direct", "p1u1", "李四说")
        val people = listOf(person("B1", "李四"))
        val unsupported = chapterCard(people, first,
            answer("李四", "B1", "context", "p3", "“快走。”"))
        val unreliable = assertThrows(CardRejected::class.java) { decode(card, unsupported) }
        assertEquals("s2:unattributed", unreliable.issue)
        val unknown = answer("待辨", "U", "unknown", "none", "无明确依据")
        val declared = decode(card, chapterCard(people, first, unknown))
        assertEquals(listOf("B1", "U2"), declared.seqMap.values.toList())
        val malformed = chapterCard(people, first, JSONObject(unknown.toString()).put("quote", "“快走。”"))
        assertEquals("answer-case", assertThrows(CardRejected::class.java) { decode(card, malformed) }.issue)
    }

    @Test fun `different repeated source spans stay locked and optional bad facts are dropped`() {
        val (task, segments) = task("李四说：“[s2] }🐳。”李四说：“[s2] }🐳。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val reply = chapterCard(listOf(person("B1", "李四")),
            answer("李四", "B1", "direct", "p1u1", "李四说"),
            answer("李四", "B1", "direct", "p1u3", "李四说"))
        reply.put("evidence", JSONArray().put(JSONObject().put("type", "ATTRIBUTE").put("subject", "B1")
            .put("object", "船主").put("detail", "身份").put("at", "p1u3").put("quote", "李四是船主")))
        val result = decode(card, reply)
        assertEquals(2, result.evidence.size)
        assertEquals(result.evidence[0].quote, result.evidence[1].quote)
        assertNotEquals(result.evidence[0].start, result.evidence[1].start)
        val facts = reply.getJSONArray("evidence")
        facts.put(JSONObject().put("type", "ATTRIBUTE").put("subject", "M99").put("object", "李四")
            .put("detail", "身份").put("at", "p1u1").put("quote", "李四"))
        assertEquals(result, decode(card, reply))
        facts.getJSONObject(1).put("type", "ALIAS_EQUAL")
        assertEquals("alias-proof", assertThrows(CardRejected::class.java) { decode(card, reply) }.issue)
        facts.remove(1)

        assertTrue(result.evidence.all { it.scope == RaEvidenceScope.MAIN_TEXT })
        val roles = ObservationAssembly.applyStage2(segments, result.seqMap)
        assertEquals(task.paragraphs.single().text, roles.joinToString("") { it.text })
        assertEquals(SpeechIdentity.chapterContentHash(task.paragraphs), task.contentHash)
        reply.getJSONObject("answers").getJSONObject("s2").put("at", "p1")
        assertThrows(CardRejected::class.java) { decode(card, reply) }
    }

    private fun task(vararg bodies: String): Pair<BatchAnalysisRunner.ChapterText, List<io.legado.app.domain.model.readaloud.v4.RaSegment>> {
        val paragraphs = bodies.mapIndexed { i, text -> CanonicalSpeechParagraph(i, text, 100 * i) }
        val task = BatchAnalysisRunner.ChapterText(0, "第1章", paragraphs, "", "", SpeechIdentity.chapterContentHash(paragraphs))
        val segments = ObservationAssembly.assemble(paragraphs, paragraphs.flatMap { para ->
            QuoteSpeechRules.quoteSpans(para.text).map { ObservationAssembly.SpRange(para.index, it.first, it.last + 1) }
        })
        return task to segments
    }

    private fun person(key: String, name: String) = JSONObject().put("key", key).put("name", name)
        .put("aliases", JSONArray()).put("gender", "未知").put("age", "未知").put("roleType", "核心")
        .put("genderSource", "default").put("ageSource", "default")

    private fun answer(name: String, key: String, basis: String, at: String, quote: String) = JSONObject()
        .put("name", name).put("ref", key).put("basis", basis).put("at", at).put("quote", quote)

    private fun chapterCard(people: List<JSONObject>, vararg answers: JSONObject) = JSONObject()
        .put("people", JSONArray(people)).put("mentions", JSONArray()).put("evidence", JSONArray())
        .put("answers", JSONObject(answers.withIndex().associate { "s${it.index + 1}" to it.value }))

    private fun decode(card: SpeakerAnswerCard, row: JSONObject): Stage2Payload {
        lateinit var result: Stage2Payload
        AnswerCardStream(mapOf("c1" to card.shape(card.count))) { 8192 }
            .read(StringReader(JSONObject().put("c1", row).toString())) { _, obj -> result = card.decode(obj, emptyMap()) }
        return result
    }
}
