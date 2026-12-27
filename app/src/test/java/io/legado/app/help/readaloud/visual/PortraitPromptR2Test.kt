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
        assertEquals("单人角色", card.features(doc("默认")))
        assertEquals("单人角色", card.features(null))
        assertEquals("年轻男子", card.features(doc("用户手动修改")))
    }

}
