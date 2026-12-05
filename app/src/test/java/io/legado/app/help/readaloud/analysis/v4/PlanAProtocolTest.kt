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

    @Test
    fun `alias equal ignores model self reference on other`() {
        val bodies = listOf(
            "青衣客走到灯前，说：“别叫我过河，我还要等人。”",
            "李四把门虚掩起来，问：“你拿的是张三的那块牌吗？”",
            "青衣客掸去披风上的水珠，答：“是我昨天留在你那里的。”",
            "原来张三就是青衣客。他上一次渡江时没穿这件披风。",
        )
        val text = chapter(bodies = bodies)
        val directions = LineDirectionPayload(
            lines = listOf(LineDirection(1, "s1", "s1", "青衣客", "平静", "自然朗读", "p1")),
            speakers = listOf(LineSpeaker("s1", "青衣客", listOf("青衣客"), 1)),
            narratorCorrections = 0,
        )
        val card = ObservationCard(text, directions, emptyList(), listOf("张三", "李四"))
        // 真模型会输出 other == sub（把主体自己填进另一端）：
        val result = card.decode(JSONObject("""
            {"mentions":[{"key":"M1","surface":"张三","at":"p4","quote":"原来张三就是青衣客。"}],
             "facts":[{"sub":"s1","kind":"ALIAS_EQUAL","value":"张三","other":"s1","mode":"NARRATION","polarity":"AFFIRM",
                       "anchors":[{"at":"p4","quote":"原来张三就是青衣客。"}]}]}
        """.trimIndent()))
        assertEquals(1, result.facts.size)
        assertEquals("DIRECT", result.facts.single().support)
        val built = ObservationProjection.build(directions, result, 0, text.paragraphs)
        val evidence = built.evidence.single()
        assertEquals("张三", evidence.objectText)
        assertNull(evidence.objectKey)
        assertTrue("other == sub must not reject a genuine ALIAS_EQUAL", evidence.verified)
    }

    @Test
    fun `alias equal resolves other endpoint when value repeats subject name`() {
        val bodies = listOf(
            "青衣客走到灯前，说：“别叫我过河，我还要等人。”",
            "李四把门虚掩起来，问：“你拿的是张三的那块牌吗？”",
            "青衣客掸去披风上的水珠，答：“是我昨天留在你那里的。”",
            "原来张三就是青衣客。他上一次渡江时没穿这件披风。",
        )
        val text = chapter(bodies = bodies)
        val directions = LineDirectionPayload(
            lines = listOf(LineDirection(1, "s1", "s1", "青衣客", "平静", "自然朗读", "p1")),
            speakers = listOf(LineSpeaker("s1", "青衣客", listOf("青衣客"), 1)),
            narratorCorrections = 0,
        )
        val card = ObservationCard(text, directions, emptyList(), listOf("张三", "李四"))
        // 前台真模型另一种输出：sub=M1(张三)，value 又写回主体本名，other=s1(青衣客)。
        val result = card.decode(JSONObject("""
            {"mentions":[{"key":"M1","surface":"张三","at":"p4","quote":"原来张三就是青衣客。"}],
             "facts":[{"sub":"M1","kind":"ALIAS_EQUAL","value":"张三","other":"s1","mode":"NARRATION","polarity":"AFFIRM",
                       "anchors":[{"at":"p4","quote":"原来张三就是青衣客。"}]}]}
        """.trimIndent()))
        assertEquals(1, result.facts.size)
        val built = ObservationProjection.build(directions, result, 0, text.paragraphs)
        val evidence = built.evidence.first { it.subjectKey == "M1" }
        assertEquals("青衣客", evidence.objectText)
        assertEquals("s1", evidence.objectKey)
        assertTrue("value == subject name must fall back to the other endpoint", evidence.verified)
        val mirrored = built.evidence.first { it.subjectKey == "s1" }
        assertEquals("张三", mirrored.objectText)
        assertTrue("发话人端点必须获得同源对称证据", mirrored.verified)
    }

    @Test
    fun `evidence locator prefers exact paragraph over neighbouring duplicates`() {
        val paragraphs = listOf(
            CanonicalSpeechParagraph(0, "哭男扶住车门，说：“我叫平树。”旁边有白医生。", 0),
            CanonicalSpeechParagraph(1, "女司机惊道：“白医生刚才还念叨‘我叫平树’呢！”", 30),
        )
        val unique = EvidenceLocator.locate(paragraphs, atParagraph = 0, quote = "我叫平树")
        assertNotNull(unique)
        assertEquals("EXACT", unique!!.method)
        assertEquals(0, unique.paragraph)
        assertFalse("pN 唯一精确命中不能因邻段同名短语被判歧义", unique.ambiguous)

        val windowOnly = EvidenceLocator.locate(
            listOf(
                CanonicalSpeechParagraph(0, "门外传来一句：等我。", 0),
                CanonicalSpeechParagraph(1, "他没有回应。", 10),
                CanonicalSpeechParagraph(2, "巷口又响起：等我。", 17),
            ),
            atParagraph = 1, quote = "等我",
        )
        assertNotNull(windowOnly)
        assertEquals("REALIGNED", windowOnly!!.method)
        assertTrue("原段 0 命中时窗内双命中仍须歧义", windowOnly.ambiguous)

        val sameParagraphTwice = EvidenceLocator.locate(
            listOf(CanonicalSpeechParagraph(0, "他两次念道：“等我。”“等我。”", 0)),
            atParagraph = 0, quote = "等我",
        )
        assertNotNull(sameParagraphTwice)
        assertTrue("同段双命中仍须歧义", sameParagraphTwice!!.ambiguous)
    }

    @Test
    fun `identity endpoints reject cross speaker mismatch and never merge`() {
        val bodies = listOf(
            "青衣客走到灯前，说：“别叫我过河，我还要等人。”",
            "李四把门虚掩起来，问：“你拿的是张三的那块牌吗？”",
            "青衣客掸去披风上的水珠，答：“是我昨天留在你那里的。”",
            "原来张三就是青衣客。他上一次渡江时没穿这件披风。",
        )
        val text = chapter(bodies = bodies)
        val directions = LineDirectionPayload(
            lines = listOf(
                LineDirection(1, "s1", "s1", "青衣客", "平静", "自然朗读", "p1"),
                LineDirection(2, "s2", "s2", "李四", "平静", "自然朗读", "p2"),
                LineDirection(3, "s1", "s1", "青衣客", "平静", "自然朗读", "p3"),
            ),
            speakers = listOf(
                LineSpeaker("s1", "青衣客", listOf("青衣客"), 1),
                LineSpeaker("s2", "李四", listOf("李四"), 2),
            ),
            narratorCorrections = 0,
        )
        val card = ObservationCard(text, directions, emptyList(), listOf("张三", "李四"))
        // 模型自相矛盾：sub=s1(青衣客)、value=张三、other=s2(李四)，不得据此跨人合并。
        val decoded = card.decode(JSONObject("""
            {"mentions":[{"key":"M1","surface":"张三","at":"p4","quote":"原来张三就是青衣客。"}],
             "facts":[{"sub":"s1","kind":"ALIAS_EQUAL","value":"张三","other":"s2","mode":"NARRATION","polarity":"AFFIRM",
                       "anchors":[{"at":"p4","quote":"原来张三就是青衣客。"}]}]}
        """.trimIndent()))
        val built = ObservationProjection.build(directions, decoded, 0, text.paragraphs)
        val evidence = built.evidence.single()
        assertFalse("端点矛盾不得放行强证", evidence.verified)
        assertNull("矛盾端点不得保留 objectKey", evidence.objectKey)
        val merged = built.mergeSpeakers({ _, _ -> true })
        assertEquals("青衣客与李四绝不能合并", 2, merged.speakers.size)
        assertEquals(listOf("青衣客", "李四"), merged.speakers.map { it.name })
    }

    @Test
    fun `non identity fact keeps value when other names another speaker`() {
        val bodies = listOf(
            "掌柜笑着迎上去，对张三说：“里面请。”",
            "张三点点头：“好。”",
        )
        val text = chapter(bodies = bodies)
        val directions = LineDirectionPayload(
            lines = listOf(
                LineDirection(1, "s1", "s1", "掌柜", "平静", "自然朗读", "p1"),
                LineDirection(2, "s2", "s2", "张三", "平静", "自然朗读", "p2"),
            ),
            speakers = listOf(
                LineSpeaker("s1", "掌柜", listOf("掌柜"), 1),
                LineSpeaker("s2", "张三", listOf("张三"), 2),
            ),
            narratorCorrections = 0,
        )
        val card = ObservationCard(text, directions, emptyList(), listOf("张三"))
        val decoded = card.decode(JSONObject("""
            {"mentions":[],
             "facts":[{"sub":"s1","kind":"OCCUPATION","value":"掌柜","other":"s2","mode":"NARRATION","polarity":"AFFIRM",
                       "anchors":[{"at":"p1","quote":"掌柜笑着迎上去"}]}]}
        """.trimIndent()))
        val built = ObservationProjection.build(directions, decoded, 0, text.paragraphs)
        val evidence = built.evidence.single()
        assertEquals("OCCUPATION", evidence.kind)
        assertEquals("职业词不得被在场他人姓名改写", "掌柜", evidence.objectText)
    }

    @Test
    fun `fortySixCellCard rejects missing keys and accepts complete shuffled card`() {
        val bodies = (1..46).map { i ->
            if (i % 2 == 1) "林砚说：“请核对第${i}号信封。”" else "赵虎说：“请核对第${i}号信封。”"
        }
        val text = chapter(bodies = bodies)
        val segs = bodies.indices.map { i ->
            val paragraph = text.paragraphs[i]
            segment(text, i, paragraph.text.indexOf('“'), paragraph.text.length)
        }
        val card = LineDirectorCard(text, segs, 0, 0, emptyList())
        assertEquals(46, card.count)

        fun line(seq: Int) = JSONObject()
            .put("ref", if (seq % 2 == 1) "s1" else "s2")
            .put("name", if (seq % 2 == 1) "林砚" else "赵虎")
            .put("emotion", "平静").put("instruction", "自然朗读").put("at", "p$seq")

        val missing = JSONObject().put("lines", JSONObject().apply {
            (46 downTo 1).filter { it !in setOf(7, 23, 38) }.forEach { put("s$it", line(it)) }
        })
        val rejected = runCatching { card.decode(missing) }.exceptionOrNull()
        assertTrue("缺格回包必须整卡拒绝", rejected is CardRejected)
        assertEquals("lines-keys", (rejected as CardRejected).issue)

        val complete = JSONObject().put("lines", JSONObject().apply {
            (46 downTo 1).forEach { put("s$it", line(it)) }
        })
        val decoded = card.decode(complete)
        assertEquals(46, decoded.lines.size)
        assertEquals("s1", decoded.lines.first().localKey)
        assertEquals(2, decoded.speakers.size)
    }
}
