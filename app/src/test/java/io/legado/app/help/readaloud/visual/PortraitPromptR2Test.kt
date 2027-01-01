package io.legado.app.help.readaloud.visual

import io.legado.app.data.entities.readaloud.RaBookVisualStyleEntity
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.domain.model.readaloud.cards.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class PortraitPromptR2Test {
    private fun read(name: String) = JSONObject(javaClass.getResourceAsStream("/r2/$name.json")!!.bufferedReader().use { it.readText() })
    private fun render(value: String, form: String = "人形", age: String = "少年"): String {
        fun f(v: String) = CardFact(v,"原文")
        val style = RaVisualRepository.EffectiveStyle(VisualStyleCard("w","水彩","","清透水彩。服装繁复，多人构图"),
            RaBookVisualStyleEntity("s","b",0,"w","近现代。海上城市，穿针织衫。"),"","","")
        val doc = CardDocument(CardBase(f("小五"),f("核心"),f("男"),f(age),bodyForm=f(form)),
            details=CardDetails(personality=listOf(f("沉静"))),summary=CardText("摘要"),portraitDesign=value)
        return headPrompt(RaCardEntity("id","b","正式编号_1",1,"小五",ageBand=age,cardDocumentJson="{}"),doc,style)
    }
    @Test fun editedAnimalAggregateRetainsIdentityButNeverEmbedsTheGeneratedHeaderTwice() {
        fun f(v: String) = CardFact(v,"原文")
        val doc = CardDocument(CardBase(f("小五"),f("核心"),f("男"),f("少年"),bodyForm=f("非人形")),
            details=CardDetails(identity=listOf(f("灵兽"),f("白狐"))),summary=CardText("摘要"))
        val card = RaCardEntity("id","b","正式编号_1",1,"小五",cardDocumentJson="{}")
        val edit = portraitAggregatePreview(card, doc).text + "，金色眼瞳"
        val prefix = card.subjectPrefix(true)
        assertTrue(edit, edit.startsWith("$prefix（灵兽、白狐）"))
        val body = portraitBody(edit,prefix)
        assertFalse("小五" in body || "单一主体" in body)
        for (raw in listOf(edit, body)) {
            val prompt = render(raw, "非人形")
            for (word in listOf("单一主体", "小五", "灵兽", "白狐", "金色眼瞳"))
                assertEquals(prompt,1,prompt.split(word).size-1)
        }
        assertEquals("墨瞳", portraitBody("单人主体，画面仅此一人，墨瞳",card.subjectPrefix(false)))
    }

    @Test fun allTwentyBoundariesAndBodyPhrasesUseActualPortraitPrompt() {
        val fixture = read("D_20个拼词反例")
        val cases = fixture.getJSONArray("cases")
        val bad = fixture.getJSONObject("common").getJSONArray("forbid")
        assertEquals(20,cases.length())
        repeat(cases.length()) { n ->
            val c = cases.getJSONObject(n)
            val prompt = render(c.getString("portraitDesign"),age=c.getString("ageBand"))
            assertTrue(prompt,c.getString("contains") in prompt)
            repeat(bad.length()) { assertFalse(prompt,bad.getString(it) in prompt) }
            assertTrue(prompt,"近现代，海上城市" in prompt && "服装繁复" !in prompt && "多人构图" !in prompt)
            assertEquals(1,Regex("构图规范").findAll(prompt).count())
            println("${c.getString("id")} OK")
        }
        val extra = read("D_头像断言").getJSONArray("phrases")
        repeat(extra.length()) { n ->
            val c = extra.getJSONObject(n)
            val prompt = render(c.getString("portrait"),c.optString("form","人形"))
            for (type in listOf("keep","exclude")) {
                val terms = c.getJSONArray(type)
                repeat(terms.length()) { assertEquals(prompt,type=="keep",terms.getString(it) in prompt) }
            }
        }
    }

    @Test fun storyboardDoesNotTurnDefaultEmployeeFieldsIntoAConfirmedYoungMan() {
        val card = RaCardEntity("id", "b", "正式编号_1", 1, "员工", gender = "男", ageBand = "青年", cardDocumentJson = "{}")
        fun doc(reason: String) = CardDocument(CardBase(CardFact("员工", "原文"), CardFact("路人", "原文"),
            CardFact("男", reason), CardFact("青年", reason)), summary = CardText("员工"))
        assertEquals("年轻男子", card.features(doc("默认")))
        assertEquals("年轻男子", card.features(null))
        assertEquals("年轻男子", card.features(doc("用户手动修改")))
    }

    @Test fun renderingUsesOnlyEvidenceAvailableAtThisStepAndNeverPersistsItsAggregation() {
        val card = RaCardEntity("id", "b", "正式编号_5", 5, "程小雨", gender="女", ageBand="少年", cardDocumentJson = "{}")
        val style = RaVisualRepository.EffectiveStyle(VisualStyleCard("w","水彩","","清透水彩"),
            RaBookVisualStyleEntity("s","b",0,"w","近现代"),"","","")
        fun fact(text: String, ch: Int) = CardFact(text,"原文", listOf(CardRef("b","s",ch,"hash",1)))
        val earlier = CardDocument(CardBase(fact("程小雨",0), fact("核心",0), fact("女",0), CardFact("少年", "默认")),
            summary = CardText("林溪的妹妹。"))
        val later = earlier.copy(base = earlier.base.copy(age = fact("少年",1)),
            details = CardDetails(appearance = listOf(fact("黑发、吊坠、注释",1)), personality = listOf(fact("沉静",1))))
        val a = headPromptPlan(card, earlier, style)
        assertEquals("本地聚合", a.renderedSource); assertTrue("十几岁少女" in a.text)
        assertFalse("黑发" in a.text || "沉静" in a.text)
        for (value in listOf("", "资料不足，无法生成")) {
            val b = headPromptPlan(card, later.copy(portraitDesign = value), style)
            assertEquals("本地聚合", b.renderedSource)
            assertTrue(b.text, "十几岁少女" in b.text && "沉静" in b.text && "黑发" in b.text)
            assertFalse("吊坠" in b.text || "注释" in b.text)
        }
        val model = headPromptPlan(card, later.copy(portraitDesign = "圆脸，浅色眼瞳", portraitSource = "模型"), style)
        assertEquals("模型", model.renderedSource); assertTrue("浅色眼瞳" in model.text)
        assertFalse("少女" in model.text || "沉静" in model.text || "黑发" in model.text)
        val cleared = headPromptPlan(card, later.copy(portraitSource = "手动"), style)
        assertEquals("保守兜底", cleared.renderedSource); assertTrue("人形主体" in cleared.text)
        assertEquals("", earlier.portraitDesign); assertEquals("", later.portraitDesign)
    }

    @Test fun annotationsHobbiesAndBorrowedVocalTraitsNeverBecomeFacialDetails() {
        val style = RaVisualRepository.EffectiveStyle(VisualStyleCard("w", "水彩", "", "水彩"), null, "", "", "")
        val card = RaCardEntity("c", "b", "正式编号_1", 1, "顾言", cardDocumentJson = "{}")
        fun proof(v: String) = CardFact(v, "原文", listOf(CardRef("b", "s", 0, "hash", 1)))
        val doc = CardDocument(CardBase(proof("顾言"), proof("核心"), proof("男"), proof("青年")),
            summary = CardText("顾言"), details = CardDetails(appearance = listOf(proof("喜欢美妆")),
                personality = listOf(proof("喜欢美妆"))))
        val raw = "黑发（注：左眼有虚构印记，勿采用），圆脸(注:服装待定)，不添加未经确认的痣，吊坠"
        val hand = doc.copy(portraitDesign = raw, portraitSource = "手动")
        val drawn = headPromptPlan(card, hand, style)
        assertEquals("手动", drawn.renderedSource); assertEquals(raw, hand.portraitDesign)
        assertEquals("单人主体，画面仅此一人，黑发，圆脸", drawn.text.substringBefore('。'))
        assertEquals("单人主体，画面仅此一人，年轻男子", headPrompt(card, doc, style).substringBefore('。'))
        val mixed = doc.copy(details = CardDetails(appearance = listOf(proof("银色长发与蓝色外套"))))
        assertEquals("单人主体，画面仅此一人，年轻男子，银色长发", headPrompt(card, mixed, style).substringBefore('。'))
        val host = doc.copy(base = doc.base.copy(name = proof("顾言(附身小雨)")))
        val subject = headPrompt(card.copy(displayName = "顾言(附身小雨)"), host, style).substringBefore('。')
        assertEquals("单人主体，画面仅此一人，人形主体", subject)
        val hostFace = host.copy(portraitDesign = "宿主的面貌，银发，慈眉善目", portraitSource = "模型")
        assertEquals("单人主体，画面仅此一人，宿主的面貌，银发，慈眉善目", headPrompt(card, hostFace, style).substringBefore('。'))
    }
    @Test fun r4AggregateUsesSnapshotWithoutRefsAndIsTheExactRenderedSubject() {
        val card = RaCardEntity("c", "book", "正式编号_1", 1, "小五(兽态)【第3章】", cardDocumentJson="{}")
        fun f(v: String) = CardFact(v, "常识推断")
        val doc = CardDocument(CardBase(f("小五"),f("核心"),f("女"),f("幼年"),bodyForm=f("非人形")),
            details = CardDetails(identity = listOf(f("灵兽"), f("幼火犬"), f("第三项")), appearance = listOf(f("橙色皮毛，吊坠")),
                personality = listOf(f("沉稳"), f("机敏"), f("温顺"))), summary=CardText("小五"))
        val style = RaVisualRepository.EffectiveStyle(VisualStyleCard("w", "水彩", "", "水彩"), null, "", "", "")
        val preview = portraitAggregatePreview(card, doc)
        assertEquals("单一主体，画面仅此一个主体：小五（灵兽、幼火犬），幼年态，橙色皮毛，神态气质：沉稳、机敏", preview.text)
        assertEquals(preview.text, headPromptPlan(card, doc, style).text.substringBefore('。'))
        assertEquals("本地聚合", preview.renderedSource); assertEquals("", doc.portraitDesign)
        val human = doc.copy(base = doc.base.copy(bodyForm=f("人形")), details = doc.details.copy(appearance=listOf(f("卷发，外套，鼻尖小痣"))))
        assertEquals("单人主体，画面仅此一人，年幼女孩，卷发，鼻尖小痣，神态气质：沉稳、机敏", portraitAggregatePreview(card, human).text)
        assertEquals("保守兜底", portraitAggregatePreview(card, doc.copy(portraitSource="手动")).renderedSource)
    }

    @Test fun r4FinalPromptHasOneSubjectAndNoEmptyFieldsRepeatedTraitsOrChangeMetadata() {
        val card = RaCardEntity("c", "b", "正式编号_1", 1, "小五(幼年)【第2章】", cardDocumentJson = "{}")
        fun f(s: String) = CardFact(s, "描述")
        val style = RaVisualRepository.EffectiveStyle(VisualStyleCard("w", "水彩", "", "画风要求：清透水彩。，"),
            RaBookVisualStyleEntity("s", "b", 0, "w", "时代背景：北宋年间；。"), "", "", "")
        val doc = CardDocument(CardBase(f("小五"), f("核心"), f("女"), f("青年")),
            details = CardDetails(appearance = listOf(f("银色长发与蓝色外套"), f("银色长发、圆脸（注：眉间红痣）"), f("发带")),
                personality = listOf(f("神态气质：沉稳、沉稳"), f("气质：沉稳"), f("机敏"), f("洒脱"))), summary = CardText("小五"))
        fun check(snapshot: CardDocument, expected: String) {
            val plan = headPromptPlan(card, snapshot, style)
            val actual = ImageGenRequest(plan.text, promptSource = plan.renderedSource).renderPrompt(0)
            assertEquals(expected + "。时代背景：北宋年间。画风要求：清透水彩。", actual.substringBefore("构图规范："))
            assertEquals(1, Regex("构图规范：").findAll(actual).count())
            assertFalse(actual, Regex("[、，。；：]{2}|[（(][）)]|null|未设置|本地聚合|注释|蓝色外套|红痣|[\\[\\]]").containsMatchIn(actual))
            if (snapshot.portraitDesign.isBlank()) assertEquals(expected, portraitAggregatePreview(card, snapshot).text)
        }
        check(doc, "单人主体，画面仅此一人，年轻女子，银色长发，圆脸，神态气质：沉稳、机敏")
        check(doc.copy(portraitSource = "手动"), "单人主体，画面仅此一人，人形主体")
        check(doc.copy(portraitSource = "模型", portraitDesign = "年轻女子，棕眸。。"), "单人主体，画面仅此一人，年轻女子，棕眸")
        check(doc.copy(portraitSource = "手动", portraitDesign = "棕眸。"), "单人主体，画面仅此一人，棕眸")
        check(doc.copy(portraitDesign = "单人主体，画面仅此一人，棕眸，棕眸"), "单人主体，画面仅此一人，棕眸")
        check(doc.copy(details = CardDetails(appearance = listOf(f("外貌：卷发，外貌：卷发")),
            personality = listOf(f("性格：NULL"), f("气质：未知")))), "单人主体，画面仅此一人，年轻女子，卷发")
        assertEquals(headPrompt(card, doc, style), headPrompt(card, doc, style, "平静"))
        val animal = doc.copy(base = doc.base.copy(bodyForm = f("非人形")), details = CardDetails(
            identity = listOf(f("小五"), f("火犬"), f("火犬")), appearance = listOf(f("绿眼睛，尾巴最大"), f("尾巴最大")),
            personality = listOf(f("无"), f("神态气质："), f("null"))))
        check(animal, "单一主体，画面仅此一个主体：小五（火犬），成熟态，绿眼睛、尾巴最大")
        val emptyStyle = style.copy(card = style.card.copy(artPrompt = "画风要求："), row = null)
        assertEquals("单人主体，画面仅此一人，年轻女子，银色长发，圆脸，神态气质：沉稳、机敏。",
            headPrompt(card, doc, emptyStyle).substringBefore("构图规范："))
        assertEquals("单人主体，画面仅此一人，银色长发", headPrompt(card, doc, style,
            evolvedAppearance = "银色长发与蓝色外套").substringBefore('。'))
        assertEquals("单人主体，画面仅此一人，人形主体", headPrompt(card, doc.copy(portraitSource = "手动"), style,
            evolvedAppearance = "银色长发").substringBefore('。'))
    }

}
