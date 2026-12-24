package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.cards.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class PresenceR2Test {
    private fun read(name: String) = JSONObject(javaClass.getResourceAsStream("/r2/$name.json")!!.bufferedReader().use { it.readText() })
    private fun history(id: Int, name: String, age: String = "青年"): CardHistoryView {
        val role = if (id == 1 && name == "老奶奶") "路人" else "核心"
        val gender = if (role == "路人") "女" else "男"
        fun f(v: String) = CardFact(v,"原文")
        val doc = CardDocument(CardBase(f(name),f(role),f(gender),f(age)), summary = CardText("$name，守桥人。"),portraitDesign = "眉目平和")
        return CardHistoryView("c$id","正式编号_$id",name,role,gender,age,emptyList(),doc)
    }
    private fun plan(answer: CardExtraction, history: List<CardHistoryView>) = CardPublicationPlanner("book","source",1,"hash","第二章")
        .plan(answer, emptyMap(), history.associateBy { it.cardId }, history.associateBy { it.internalId }, 13, "b")
    @Test fun actualFourteenRowsAndStandardAnswerSurviveDraft() {
        val history = listOf(history(1,"老奶奶","老年"),history(5,"赵六","少年"),history(10,"王五"),history(12,"孙七","中年"))
        val rows = read("S1_14片原文").getJSONArray("rows")
        val slices = ChapterSlicer.slice(List(rows.length()) { CanonicalSpeechParagraph(it,rows.getJSONArray(it).getString(1),0) })
        assertEquals(14,slices.size)
        val answer = CardExtractionContract.decodeChapter(read("S1_完整标准答卷").toString(),slices,history).extraction
        assertEquals(3,answer.revisions.size); assertEquals(6,answer.newCards.size)
        assertEquals(9,answer.newCards.sumOf { it.appearanceEv.size } + answer.revisions.sumOf { it.appearanceEv.size })
        assertEquals(answer,CardExtractionContract.decodeChapter(CardExtractionContract.encode(answer),slices,history).extraction)
        val plan = plan(answer,history)
        assertEquals(9,plan.cards.size); assertFalse("c12" in plan.chapterInternalIds)
        assertEquals(6,plan.cards.count { it.isNew && it.document.portraitDesign.isNotBlank() })
        assertEquals(4,plan.cards.count { it.isNew && it.document.voiceDesign.isNotBlank() })
        assertTrue(plan.cards.all { it.document.chapterPresence.single().refs.size == 1 })
        assertEquals("c10",plan.cards.single { it.document.base.name.value == "王五(魔化)" }.document.voiceFrom)
        assertEquals("提及",plan.cards.single { it.internalId == "c5" }.document.chapterPresence.single().kind)
        assertEquals(2, plan.cards.count { it.document.base.name.value.startsWith("赵六") })
        assertEquals("张晓梅",plan.cards.single { it.internalId == "c1" }.document.base.name.value)
    }
    @Test fun independentPresenceAndChanges() {
        val fixture = read("C_出场与变更")
        val history = listOf(history(1,"林青"))
        val rows = fixture.getJSONArray("rows")
        val slices = ChapterSlicer.slice(List(rows.length()) { CanonicalSpeechParagraph(it,rows.getString(it),0) })
        assertEquals(4,slices.size)
        val cases = fixture.getJSONArray("cases")
        assertEquals(14,cases.length())
        repeat(cases.length()) { i ->
            val c = cases.getJSONObject(i); val id = c.getString("id")
            val answer = CardExtractionContract.decodeChapter("""{"revisions":[${c.getJSONObject("revision")}]}""",slices,history).extraction
            val p = plan(answer,history)
            val chosen = p.cards.singleOrNull()
            val expected = if (c.has("s3") || c.isNull("op")) null else c.getString("op")
            assertEquals(id,expected,chosen?.changeOp)
            assertEquals(id,expected != null, p.chapterInternalIds.contains("c1"))
            if (chosen != null) {
                assertTrue(id, chosen.changeReason.isNotEmpty()); assertTrue(id, chosen.changeRefs.isNotEmpty())
                assertEquals(id,history.single().document.summary,chosen.document.summary)
                assertTrue(id,chosen.document.events.isEmpty())
                if (c.has("change")) assertTrue(id,c.getString("change") in chosen.changeReason)
            }
            println("$id S1=${chosen?.changeOp} refs=${chosen?.changeRefs?.size ?: 0}")
        }
    }
    @Test fun malformedOptionalRowsDoNotBreakOtherCardsOrSoftenIdentityChecks() {
        val slices = listOf(ChapterSlice(1,0,1,0,5,"林青说。"))
        val raw = """{"revisions":[{"id":"正式编号_1","appearanceEv":[null,{},1,{"kind":"出场","sliceNo":true,"quote":2},{"kind":"出场","sliceNo":1,"quote":"林青"}],"portraitDesign":{}}]}"""
        val h = listOf(history(1,"林青"))
        val result = CardExtractionContract.decodeChapter(raw,slices,h)
        assertEquals(5,result.blankFactsDropped); assertEquals(1,result.extraction.revisions.single().appearanceEv.size)
        for (bad in listOf(raw.replace("_1","_5"),raw.replace("\"id\":","\"id\":0,\"id\":"))) {
            assertTrue(runCatching { CardExtractionContract.decodeChapter(bad,slices,h) }.exceptionOrNull() is CardContractException)
        }
        assertTrue(CardExtractionContract.decodeChapter(raw,slices,h + history(2,"林青")).extraction.revisions.isEmpty())
    }
}
