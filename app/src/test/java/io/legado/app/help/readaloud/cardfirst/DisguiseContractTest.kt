package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DisguiseContractTest {
    private val data = Json.parseToJsonElement(requireNotNull(javaClass.getResourceAsStream("/task25/disguise.json"))
        .bufferedReader().use { it.readText() }).jsonObject
    private val cases = data.getValue("cases").jsonArray.map { it.jsonObject }
    private val cuts = data.getValue("chapter").jsonArray.mapIndexed { i,v ->
        val text = v.jsonPrimitive.content
        ChapterSlice(i+1,i,0,0,text.length,text)
    }
    private fun runCase(case: JsonObject, transform: (CardExtraction) -> CardExtraction = { it },
        change: (Map<String,MatchDecision>) -> Map<String,MatchDecision> = { it }): CardPublicationPlan {
        val names = data.getValue("labels").jsonObject.mapValues { it.value.jsonPrimitive.content }
        val history = case.getValue("history").jsonArray.map { item ->
            val n = item.jsonPrimitive.int
            fun fact(value: String) = CardFact(value,"原文")
            val name = names.getValue(n.toString())
            val doc = CardDocument(CardBase(fact(name),fact("核心"),fact("男"),fact("青年")),summary=CardText("车队同行"))
            val links = if (n==1 || !case.getValue("existingLink").jsonPrimitive.boolean) emptyList() else
                listOf(PromptLinkedCard(CardIds.official(5-n),names.getValue((5-n).toString()),"同人异态"))
            CardHistoryView("id$n",CardIds.official(n),name,"核心","男","青年",emptyList(),doc,links)
        }
        val top = case.getValue("top").jsonArray.map { CardIds.official(it.jsonPrimitive.int) }
        val decoded = CardExtractionContract.decodeChapter(case.getValue("s1").toString(),cuts,history.filter { it.cardId in top }, testWords)
        val groups = case.getValue("candidates").jsonObject.map { (key,v) -> S2GroupExpectation(key,v.jsonArray.map { it.jsonPrimitive.content }.toSet()) }
        val matches = if (groups.isEmpty()) emptyMap() else HistoryMatchContract.decode(case.getValue("s2").toString(),groups).results.associateBy { it.tempId }
        return CardPublicationPlanner("book","source",8,"h","第9章",words=testWords).plan(transform(decoded.extraction),change(matches),
            history.associateBy { it.cardId }, history.associateBy { it.internalId },history.size+1,"batch")
    }
    @Test fun allFiveCasesAndReverseAllocation() {
        assertEquals(5,cases.size)
        for (case in cases) for (reversed in listOf(false,true)) {
            val result = runCase(case, { if (reversed) it.copy(newCards=it.newCards.reversed()) else it })
            assertEquals(case.getValue("id").toString(),case.getValue("expectedNew").jsonPrimitive.int,result.cards.count { it.isNew })
            val pair = result.cards.associateBy { it.document.base.name.value }
            assertEquals(setOf("李四", "李四(伪装张三)"), pair.keys)
            assertEquals(2,result.chapterInternalIds.distinct().size)
            assertFalse("id1" in result.chapterInternalIds)
            assertEquals("出场",pair.getValue("李四").document.chapterPresence.single().kind)
            assertEquals("提及",pair.getValue("李四(伪装张三)").document.chapterPresence.single().kind)
            val all = result.links.map { setOf(it.lowInternalId,it.highInternalId) }.toMutableSet()
            if (case.getValue("existingLink").jsonPrimitive.boolean) all += setOf("id2","id3")
            assertEquals(setOf(result.chapterInternalIds.toSet()),all)
            assertTrue(result.redirects.isEmpty())
        }
    }
    @Test fun wrongIdentityIsNotDowngradedToNewPerson() {
        val outside = cases.single { it.getValue("id").jsonPrimitive.content == "outside" }
        for (action in listOf("B","C")) assertThrows(CardContractException::class.java) {
            runCase(outside) { it + ("临时编号_2" to MatchDecision("临时编号_2",action,"正式编号_1",if (action=="B") "张三(伪装李四)" else "")) }
        }
        assertThrows(CardContractException::class.java) { runCase(outside) { it + ("临时编号_1" to MatchDecision("临时编号_1","C","正式编号_1")) } }
        assertThrows(CardContractException::class.java) { runCase(cases.first(), { extraction ->
            extraction.copy(newCards = extraction.newCards.map { it.copy(linkedCards = it.linkedCards.map { link -> link.copy(id="正式编号_1") }) })
        }) }
    }
    @Test fun rolePoolIsolationThirtyBands() {
        for (role in listOf("路人","核心","特殊")) for (gender in listOf("男","女")) for (age in listOf("幼年","少年","青年","中年","老年")) {
            val pools = CardVoiceMapping.fallbackPools(role,gender,age)
            assertEquals(role,pools.first().first)
            assertTrue(pools.dropLast(1).all { it.first == role })
            assertEquals("默认对话" to if (gender=="男") "duihuaA" else "duihuaB",pools.last())
        }
    }
}
