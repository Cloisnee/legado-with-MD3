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
    @Test fun hiddenMainAndWrongBorrowTargetCannotCollapseEitherState() {
        val outside = cases.single { it.getValue("id").jsonPrimitive.content == "outside" }
        val main = "临时编号_1"
        val state = "临时编号_2"
        val actor = "正式编号_2"
        val victim = "正式编号_1"
        val label = "李四(伪装张三)"
        // A missing group does not require a fabricated comparison. A genuine B must resolve to the same actor.
        val skipped = runCase(outside) { it - state }
        val b = HistoryMatchContract.decode("""{"results":[{"tempId":"$state","decision":"B","targetId":"$actor","linkedLabel":"李四（伪装张三）"}]}""",
            listOf(S2GroupExpectation(state,setOf(actor)))).results.single()
        val linked = runCase(outside) { it + (state to b) }
        for (plan in listOf(skipped, linked)) {
            assertEquals(1,plan.cards.count { it.isNew })
            assertEquals("id2",plan.cards.single { it.document.base.name.value=="李四" }.internalId)
            assertEquals(label,plan.cards.single { it.isNew }.document.base.name.value)
            assertEquals(plan.chapterInternalIds.toSet(),plan.links.single().let { setOf(it.lowInternalId,it.highInternalId) })
        }
        for (decision in listOf(b.copy(targetId=victim),MatchDecision(state,"C",victim),MatchDecision(state,"C",actor))) {
            val error = assertThrows(CardContractException::class.java) { runCase(outside) { it + (state to decision) } }
            assertTrue(error.message.orEmpty().contains("伪装身份"))
        }
        val first = cases.first()
        for (mistake in listOf("borrow","alias","self","reverse")) {
            val error = assertThrows(CardContractException::class.java) { runCase(first, { input ->
                input.copy(newCards=input.newCards.map { card -> if (card.tempId==main) card else when (mistake) {
                    "borrow" -> card.copy(voiceFrom=victim)
                    "alias" -> card.copy(base=card.base.copy(alias=card.base.name.copy(value="张三")))
                    "self" -> card.copy(linkedCards=listOf(ExtractionLink(state)))
                    else -> card.copy(base=card.base.copy(name=card.base.name.copy(value="张三(伪装李四)")))
                } })
            }) }
            assertTrue(mistake,error.message.orEmpty().contains("伪装身份"))
        }
        val both = cases.single { it.getValue("id").jsonPrimitive.content=="both" }
        val bad = assertThrows(CardContractException::class.java) { runCase(both, { input ->
            input.copy(revisions=input.revisions.map { it.copy(mergeInto=CardMerge(it.id)) })
        }) }
        assertTrue(bad.message.orEmpty().contains("伪装身份"))
    }

    @Test fun equalNamesIndependentVictimAndPossessionDoNotCreateAnImpersonationMerge() {
        val first = cases.first()
        val plan = runCase(first, { input ->
            val actor = input.newCards.first()
            val sameName = actor.copy(tempId="临时编号_3", base=actor.base.copy(name=actor.base.name.copy(value="张三")),
                linkedCards=emptyList(),voiceFrom="正式编号_1")
            val possession = actor.copy(tempId="临时编号_4",base=actor.base.copy(name=actor.base.name.copy(value="李四(附身木偶)")),
                linkedCards=listOf(ExtractionLink(actor.tempId)))
            input.copy(newCards=input.newCards+sameName+possession, revisions=listOf(CardRevision("正式编号_1",
                appearanceEv=actor.appearanceEv)))
        })
        val victims = plan.cards.filter { it.document.base.name.value=="张三" }
        assertEquals(2,victims.size)
        assertEquals("id1",victims.single { !it.isNew }.internalId)
        assertEquals("id1",victims.single { it.isNew }.document.voiceFrom)
        assertEquals(5,plan.chapterInternalIds.distinct().size)
        assertTrue(plan.redirects.isEmpty());assertEquals(2,plan.links.size)
        val ids = victims.map { it.internalId }
        assertTrue(plan.links.none { it.lowInternalId in ids || it.highInternalId in ids })
        val rename = runCase(first, { input -> CardExtraction(revisions=listOf(CardRevision("正式编号_1",
            baseUpdates=BaseUpdates(name=input.newCards.first().base.name.copy(value="张晓梅")),
            appearanceEv=input.newCards.first().appearanceEv)),newCards=emptyList()) })
        assertEquals("id1",rename.cards.single().internalId)
        assertEquals("张晓梅",rename.cards.single().document.base.name.value)
        assertTrue(rename.links.isEmpty());assertTrue(rename.redirects.isEmpty())
    }

    @Test fun unrelatedExtensionsAndRumoursCannotAuthorizeAnotherLinkOrARevision() {
        val sample = cases.first().getValue("s1").jsonObject
        val extra = JsonObject(sample + ("untrustedExtension" to buildJsonObject {
            put("targetId", "正式编号_1"); put("merge", true)
        }))
        val clean = CardExtractionContract.decodeChapter(sample.toString(), cuts, emptyList(), testWords).extraction
        val enriched = CardExtractionContract.decodeChapter(extra.toString(), cuts, emptyList(), testWords).extraction
        assertEquals(clean, enriched)
        val encoded = CardExtractionContract.encode(enriched)
        assertEquals(setOf("newCards", "revisions"), Json.parseToJsonElement(encoded).jsonObject.keys)
        assertEquals(clean, CardExtractionContract.decodeChapter(encoded, cuts, emptyList(), testWords).extraction)
        val person = clean.newCards.first()
        val invalid = enriched.copy(newCards = listOf(person.copy(tempId = "正式编号_1")))
        val idError = assertThrows(CardContractException::class.java) {
            CardExtractionContract.decodeChapter(CardExtractionContract.encode(invalid), cuts, emptyList(), testWords)
        }
        assertEquals("newCards[0].tempId", idError.path)
        val rumour = runCase(cases.first(), { input ->
            val old = input.newCards.first()
            val doubt = old.base.name.copy(value = "传闻他假扮张三，只有声线相似")
            input.copy(newCards = listOf(old.copy(linkedCards = emptyList(), doubts = listOf(doubt))), revisions = emptyList())
        })
        assertEquals("李四", rumour.cards.single().document.base.name.value)
        assertEquals(1, rumour.chapterInternalIds.size)
        assertTrue(rumour.links.isEmpty())
        assertTrue(rumour.redirects.isEmpty())
    }
}
