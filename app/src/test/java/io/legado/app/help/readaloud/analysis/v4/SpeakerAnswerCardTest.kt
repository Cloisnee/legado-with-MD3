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
            answer("李四", "B1", "direct", "p1", "掌柜李四对客人张三说"),
            answer("张三", "B2", "direct", "p2", "客人张三转身回答"))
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
            { it.getJSONObject("answers").put("s2", answer("李四", "B1", "direct", "p2", "客人张三转身回答")) },
            { it.getJSONObject("answers").getJSONObject("s1").put("at", "p2") },
            { it.getJSONObject("answers").getJSONObject("s1").put("name", "张三") },
            { it.getJSONObject("answers").getJSONObject("s1").put("text", "改写") },
            { it.put("people", JSONArray().put(person("B1", "李四"))) },
            { it.getJSONArray("people").put(person("B1", "张三")) },
            { it.getJSONObject("answers").getJSONObject("s1").put("quote", "不存在的引文") },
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
        assertTrue(card.prompt.lineSequence().any { it.startsWith("[p2] ") && "[s1 □]" in it &&
            clause in it && utterance in it })
        assertFalse(card.prompt.contains("p2u"))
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
        val (task, segments) = task("“有谁在？”", "“来不及了。”", "匾额上刻着：“一路顺风。”", "叙述者写道：“这是旁白。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val reply = chapterCard(emptyList(),
            answer("待辨", "U", "unknown", "none", "无明确依据"),
            answer("待辨", "U", "unknown", "none", "无明确依据"),
            answer("旁白", "N", "narrator", "p3", "匾额上刻着"),
            answer("旁白", "N", "narrator", "p4", "叙述者写道"))
        val result = decode(card, reply)
        assertEquals(listOf("U1", "U2", "N", "N"), result.seqMap.values.toList())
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
        val first = answer("李四", "B1", "direct", "p1", "李四说")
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
            answer("李四", "B1", "direct", "p1", "李四说"),
            answer("李四", "B1", "direct", "p1", "李四说"))
        reply.put("evidence", JSONArray().put(JSONObject().put("type", "ATTRIBUTE").put("subject", "B1")
            .put("object", "船主").put("detail", "身份").put("at", "p1").put("quote", "李四是船主")))
        val result = decode(card, reply)
        assertEquals(2, result.evidence.size)
        assertEquals(result.evidence[0].quote, result.evidence[1].quote)
        assertNotEquals(result.evidence[0].start, result.evidence[1].start)
        val facts = reply.getJSONArray("evidence")
        facts.put(JSONObject().put("type", "ATTRIBUTE").put("subject", "M99").put("object", "李四")
            .put("detail", "身份").put("at", "p1").put("quote", "李四"))
        assertEquals(result, decode(card, reply))
        facts.getJSONObject(1).put("type", "ALIAS_EQUAL")
        assertEquals("alias-proof", assertThrows(CardRejected::class.java) { decode(card, reply) }.issue)
        facts.remove(1)

        assertTrue(result.evidence.all { it.scope == RaEvidenceScope.MAIN_TEXT })
        val roles = ObservationAssembly.applyStage2(segments, result.seqMap)
        assertEquals(task.paragraphs.single().text, roles.joinToString("") { it.text })
        assertEquals(SpeechIdentity.chapterContentHash(task.paragraphs), task.contentHash)
        reply.getJSONObject("answers").getJSONObject("s2").put("at", "p2")
        assertThrows(CardRejected::class.java) { decode(card, reply) }
    }

    @Test fun `common speech actions and subordinate names keep the actual actor`() {
        for (cue in listOf("张三冷笑一声", "张三叹了口气", "张三补充", "张三插嘴", "张三怒喝",
            "等李四走后张三才说")) {
            val (task, spans) = task("$cue：“请坐。”", "李四说：“谢谢。”")
            val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
            val row = chapterCard(listOf(person("B1", "张三"), person("B2", "李四")),
                answer("张三", "B1", "direct", "p1", cue), answer("李四", "B2", "direct", "p2", "李四说"))
            assertEquals(cue, mapOf(1 to "B1", 2 to "B2"), decode(card, row).seqMap)
        }
    }

    @Test fun `modifier aliases survive but competing people cannot borrow the same short name`() {
        val grey = "穿灰衣的沈七"
        val teacher = "教书的沈七"
        val (task, spans) = task("$grey：“别误会。”", "沈七说：“我来帮忙。”")
        val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
        for ((main, alias) in listOf(grey to "沈七", "沈七" to grey)) {
            val row = chapterCard(listOf(person("B1", main).put("aliases", JSONArray().put(alias))),
                answer(main, "B1", "direct", "p1", grey), answer(main, "B1", "direct", "p2", "沈七说"))
            assertTrue(decode(card, row).speakers.single().allNames.containsAll(listOf(grey, "沈七")))
        }
        val (ambiguousTask, ambiguousSpans) = task("${grey}说：“甲。”", "${teacher}说：“乙。”")
        val ambiguous = SpeakerAnswerCard(ambiguousTask, ambiguousSpans, emptySet(), emptySet())
        val row = chapterCard(listOf(person("B1", grey).put("aliases", JSONArray().put("沈七")),
            person("B2", teacher).put("aliases", JSONArray().put("沈七"))),
            answer(grey, "B1", "direct", "p1", "${grey}说"), answer(teacher, "B2", "direct", "p2", "${teacher}说"))
        assertTrue(decode(ambiguous, row).speakers.all { "沈七" !in it.aliases })
        // A surname suffix is not proof: 王张三 and 张三 can be different people.
        val (suffixTask, suffixSpans) = task("王张三说：“甲。”", "张三说：“乙。”")
        val suffix = SpeakerAnswerCard(suffixTask, suffixSpans, emptySet(), emptySet())
        val suffixRow = chapterCard(listOf(person("B1", "王张三").put("aliases", JSONArray().put("张三"))),
            answer("王张三", "B1", "direct", "p1", "王张三说"), answer("张三", "B1", "direct", "p2", "张三说"))
        assertThrows(CardRejected::class.java) { decode(suffix, suffixRow) }
    }

    @Test fun `a modifier before an action is retained even when the model omitted aliases`() {
        val cue = "穿灰衣的沈七把车停在桥边，说"
        val (task, spans) = task("$cue：“车轮进泥了。”", "沈七说：“帮我。”")
        val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
        val row = chapterCard(listOf(person("B1", "沈七")),
            answer("沈七", "B1", "direct", "p1", cue), answer("沈七", "B1", "direct", "p2", "沈七说"))
        assertEquals(listOf("穿灰衣的沈七"), decode(card, row).speakers.single().aliases)
    }

    @Test fun `cropped identity proof keeps full source qualifiers even with a unit anchor`() {
        for (qualification in listOf("听说", "传闻", "据说", "以为", "并非", "不是", "难道")) {
            val claim = "张三就是青衣客"
            val ending = if (qualification == "难道") "？" else "，但并无证据。"
            val (task, spans) = task("${qualification}$claim$ending", "张三说：“甲。”", "青衣客说：“乙。”")
            val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
            for (at in listOf("p1")) {
                val fact = JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1").put("object", "B2")
                    .put("detail", "就是").put("at", at).put("quote", claim)
                val row = chapterCard(listOf(person("B1", "张三"), person("B2", "青衣客")),
                    answer("张三", "B1", "direct", "p2", "张三说"), answer("青衣客", "B2", "direct", "p3", "青衣客说"))
                    .put("evidence", JSONArray().put(fact))
                assertThrows("$qualification $at", CardRejected::class.java) { decode(card, row) }
            }
        }
    }

    @Test fun `narration cannot hide a character cue by cropping the supplied excerpt`() {
        for (cue in listOf("李四说", "李四问", "李四喊", "李四回答")) {
            val (task, spans) = task("$cue：“请坐。”")
            val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
            for (quote in listOf(cue, "请坐。")) {
                val row = chapterCard(emptyList(), answer("旁白", "N", "narrator", "p1", quote))
                assertThrows(CardRejected::class.java) { decode(card, row) }
            }
        }
    }

    @Test fun `action objects and subordinate names cannot take the subjects voice`() {
        for (cue in listOf("张三拉住李四说", "张三拦住李四说", "等李四走后张三才说", "　　等李四走后张三才说", "张三对李四说")) {
            val (task, spans) = task("$cue：“别走。”", "李四说：“我不走。”")
            val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
            val row = chapterCard(listOf(person("B1", "张三"), person("B2", "李四")),
                answer("张三", "B1", "direct", "p1", cue), answer("李四", "B2", "direct", "p2", "李四说"))
            assertEquals(mapOf(1 to "B1", 2 to "B2"), decode(card, row).seqMap)
            row.getJSONObject("answers").put("s1", answer("李四", "B2", "direct", "p1", cue))
            assertThrows(CardRejected::class.java) { decode(card, row) }
        }
    }

    @Test fun `explicitly different same named actors cannot hide in one card or inferred aliases`() {
        val grey = "穿灰衣的沈七"
        val teacher = "教书的沈七"
        val (task, spans) = task("${grey}说：“我要走了。”", "${teacher}说：“我留下。”", "沈七是两人的共同姓名。")
        val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
        for (aliases in listOf(emptyList(), listOf(grey, teacher))) {
            val row = chapterCard(listOf(person("B1", "沈七").put("aliases", JSONArray(aliases))),
                answer("沈七", "B1", "direct", "p1", "${grey}说"),
                answer("沈七", "B1", "direct", "p2", "${teacher}说"))
            assertEquals("same-name-conflict", assertThrows(CardRejected::class.java) { decode(card, row) }.issue)
        }
        val split = chapterCard(listOf(person("B1", grey), person("B2", teacher)),
            answer(grey, "B1", "direct", "p1", "${grey}说"), answer(teacher, "B2", "direct", "p2", "${teacher}说"))
        assertEquals(mapOf(1 to "B1", 2 to "B2"), decode(card, split).seqMap)
    }

    @Test fun `narrator validation separates people from carriers and each adjacent quote`() {
        for (cue in listOf("张三补充", "书生说")) {
            val name = if (cue.startsWith("张三")) "张三" else "书生"
            val (task, spans) = task("$cue：“请坐。”")
            val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
            assertThrows(CardRejected::class.java) {
                decode(card, chapterCard(emptyList(), answer("旁白", "N", "narrator", "p1", cue)))
            }
            assertEquals(mapOf(1 to "B1"), decode(card, chapterCard(listOf(person("B1", name)),
                answer(name, "B1", "direct", "p1", cue))).seqMap)
        }
        val (task, spans) = task("李四说：“请坐。”匾额上刻着：“宾至如归。”李四问：“看见了吗？”书上写着：“平安。”")
        val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
        val row = chapterCard(listOf(person("B1", "李四")),
            answer("李四", "B1", "direct", "p1", "李四说"),
            answer("旁白", "N", "narrator", "p1", "匾额上刻着"),
            answer("李四", "B1", "direct", "p1", "李四问"),
            answer("旁白", "N", "narrator", "p1", "书上写着"))
        assertEquals(mapOf(1 to "B1", 2 to "N", 3 to "B1", 4 to "N"), decode(card, row).seqMap)
        row.getJSONObject("answers").put("s3", answer("旁白", "N", "narrator", "p1", "看见了吗？"))
        assertThrows(CardRejected::class.java) { decode(card, row) }
    }

    @Test fun `unresolved two-name cues keep the chosen candidate instead of deadlocking`() {
        val people = listOf(person("B1", "张三"), person("B2", "李四"))
        for (cue in listOf("张三拍了拍李四的肩膀说", "张三问李四", "张三打断李四说")) {
            val (task, spans) = task("$cue：“别担心。”", "李四说：“好。”")
            val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
            val bases = if (cue.endsWith("说")) listOf("direct", "context") else listOf("direct")
            for (basis in bases) {
                val row = chapterCard(people,
                    answer("张三", "B1", basis, "p1", cue), answer("李四", "B2", "direct", "p2", "李四说"))
                assertEquals("$cue/$basis", mapOf(1 to "B1", 2 to "B2"), decode(card, row).seqMap)
            }
        }
    }

    @Test fun `unrelated liangren sentence does not kill a single actor chapter`() {
        val (task, spans) = task(
            "张三和李四两人走进客栈。",
            "穿灰衣的沈七说：“茶凉了。”",
            "刚进门的沈七又说：“再换一壶。”")
        val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
        val row = chapterCard(listOf(person("B1", "沈七")),
            answer("沈七", "B1", "direct", "p2", "穿灰衣的沈七说"),
            answer("沈七", "B1", "direct", "p3", "刚进门的沈七又说"))
        assertEquals(mapOf(1 to "B1", 2 to "B1"), decode(card, row).seqMap)
        assertEquals(listOf("穿灰衣的沈七", "刚进门的沈七"), decode(card, row).speakers.single().aliases)
    }

    @Test fun `same-name distinction cannot be bypassed by a modified primary name`() {
        val (task, spans) = task(
            "穿灰衣的沈七说：“我要走了。”",
            "教书的沈七说：“我留下。”",
            "沈七是两人的共同姓名。")
        val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
        val row = chapterCard(listOf(person("B1", "穿灰衣的沈七").put("aliases", JSONArray().put("沈七"))),
            answer("穿灰衣的沈七", "B1", "direct", "p1", "穿灰衣的沈七说"),
            answer("沈七", "B1", "direct", "p2", "教书的沈七说"))
        assertEquals("same-name-conflict", assertThrows(CardRejected::class.java) { decode(card, row) }.issue)
    }

    @Test fun `modified primary name does not absorb another modifier cue as a permanent alias`() {
        val (task, spans) = task(
            "穿灰衣的沈七说：“我要走了。”",
            "教书的沈七说：“我留下。”")
        val card = SpeakerAnswerCard(task, spans, emptySet(), emptySet())
        val row = chapterCard(listOf(person("B1", "穿灰衣的沈七").put("aliases", JSONArray().put("沈七"))),
            answer("穿灰衣的沈七", "B1", "direct", "p1", "穿灰衣的沈七说"),
            answer("沈七", "B1", "direct", "p2", "教书的沈七说"))
        assertEquals(listOf("沈七"), decode(card, row).speakers.single().aliases)
    }

    @Test fun `written predicate allows narration but a trailing speech verb does not`() {
        val (signTask, signSpans) = task("门口木牌上写道：“此路不通。”")
        val sign = SpeakerAnswerCard(signTask, signSpans, emptySet(), emptySet())
        assertEquals(mapOf(1 to "N"), decode(sign, chapterCard(emptyList(),
            answer("旁白", "N", "narrator", "p1", "门口木牌上写道"))).seqMap)

        val (plaqueTask, plaqueSpans) = task("李四指着匾额上刻着的字说：“你看清楚。”")
        val plaque = SpeakerAnswerCard(plaqueTask, plaqueSpans, emptySet(), emptySet())
        assertThrows(CardRejected::class.java) {
            decode(plaque, chapterCard(emptyList(),
                answer("旁白", "N", "narrator", "p1", "李四指着匾额上刻着的字说")))
        }
    }

    @Test fun `stage two schema keeps paragraph anchors only and shares them by ref`() {
        val (task, segments) = task("张三说：“来。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val defs = linkedMapOf<String, org.json.JSONObject>()
        card.shape(card.count, setOf("prevp1")).schema(defs)
        assertFalse(defs.keys.any { it.contains("u1") })
        assertTrue(defs.containsKey("local_c1"))
        assertTrue(defs.containsKey("anchors_c1"))
        assertTrue(defs.getValue("local_c1").toString().contains("p1"))
        assertTrue(defs.getValue("anchors_c1").toString().contains("prevp1"))
        val answer = defs.getValue("answer_c1").toString()
        assertTrue(answer.contains("local_c1"))
        assertTrue(answer.contains("anchors_c1"))
        assertTrue(answer.contains("\$ref"))
        assertFalse(answer.contains("p1u"))
    }

    @Test fun `duplicate cue quotes bind each answer to its own nearest preceding cue`() {
        val (task, segments) = task("张三说：“来。”张三说：“走。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val row = chapterCard(listOf(person("B1", "张三")),
            answer("张三", "B1", "direct", "p1", "张三说"),
            answer("张三", "B1", "direct", "p1", "张三说"))
        val decoded = decode(card, row)
        assertEquals(mapOf(1 to "B1", 2 to "B1"), decoded.seqMap)
        val cues = decoded.evidence.filter { it.type == RaEvidenceType.SPEAKER_ATTRIBUTION }.sortedBy { it.start }
        assertEquals(2, cues.size)
        assertTrue(cues[0].start < cues[1].start)
    }

    @Test fun `alias equality with any hearsay duplicate is rejected as a whole`() {
        val claim = "张三就是青衣客"
        val (task, segments) = task("$claim。听说$claim。", "张三说：“甲。”", "青衣客说：“乙。”")
        val card = SpeakerAnswerCard(task, segments, emptySet(), emptySet())
        val fact = JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1").put("object", "B2")
            .put("detail", "就是").put("at", "p1").put("quote", claim)
        val row = chapterCard(listOf(person("B1", "张三"), person("B2", "青衣客")),
            answer("张三", "B1", "direct", "p2", "张三说"),
            answer("青衣客", "B2", "direct", "p3", "青衣客说"))
            .put("evidence", JSONArray().put(fact))
        assertEquals("alias-proof", assertThrows(CardRejected::class.java) { decode(card, row) }.issue)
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
        AnswerCardStream(mapOf("c1" to card.shape(card.count)))
            .read(StringReader(JSONObject().put("c1", row).toString())) { _, obj -> result = card.decode(obj, emptyMap()) }
        return result
    }
}
