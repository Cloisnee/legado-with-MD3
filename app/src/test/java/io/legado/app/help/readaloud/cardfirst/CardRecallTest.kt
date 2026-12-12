package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.*
import org.junit.Assert.*
import org.junit.Test

class CardRecallTest {
    private fun document(name: String = "独有名字", details: CardDetails = CardDetails()) = CardDocument(
        CardBase(CardFact(name,"原文"),CardFact("核心","原文"),CardFact("男","原文"),CardFact("青年","原文")),
        details = details, summary = CardText(""))
    private fun history(n: Int, name: String = "人物$n", doc: CardDocument = document(name)) = CardHistoryView(
        "uuid-$n", "正式编号_$n", name, doc.base.roleType.value, doc.base.gender.value, doc.base.age.value,
        emptyList(), doc, lastAppearanceChapter = 9)
    private fun temp(n: Int = 1, name: String = "新名字", details: ExtractionDetails = ExtractionDetails()) = NewCard(
        "临时编号_$n", ExtractionBase(ExtractionFact(name,"原文", emptyList()),ExtractionFact("核心","原文", emptyList()),
            gender=ExtractionFact("男","原文", emptyList()),age=ExtractionFact("青年","原文", emptyList())),
        details=details,event=ExtractionText("", emptyList()),summary=ExtractionText("", emptyList()))
    @Test fun equalRankRandomizationIsReproducibleAndChangesWithSeed() {
        val corpus=(1..40).map { history(it) }
        fun selected(seed:Long)=HistoryCardSelector.select(corpus,"正文",10,HistoryWindowSettings(),seed).all.map { it.internalId }
        assertEquals(selected(123),selected(123));assertNotEquals(selected(123),selected(456))
        assertEquals(15,selected(123).size)
    }
    @Test fun rankingUsesBodyThenRecencyThenDoubtsThenDetailsWithoutFilteringEmptyCards() {
        val corpus=listOf(history(1).copy(lastAppearanceChapter=7),history(2).copy(hasOpenDoubts=true),
            history(3).copy(detailCount=7),history(4),history(5).copy(lastAppearanceChapter=8))
        val result=HistoryCardSelector.select(corpus,"人物1出现",10,HistoryWindowSettings(),1).all
        assertEquals("uuid-1",result.first().internalId)
        assertEquals(listOf("uuid-2","uuid-3","uuid-4","uuid-5"),result.drop(1).map { it.internalId })
    }
    @Test fun sameNameKeepsDistinctIdsAndOnlyExplicitLinksFoldCandidateSlots() {
        val corpus=listOf(history(1,"同名"),history(2,"同名"),history(3,"其他"))
        val separate=CandidateRetriever.retrieve(listOf(temp(name="同名")),corpus,emptyList(),emptySet(),5).values.single()
        assertEquals(3,separate.candidates.size)
        assertEquals(setOf("正式编号_1","正式编号_2","正式编号_3"),separate.candidateIds)
        val linked=CandidateRetriever.retrieve(listOf(temp(name="同名")),corpus,listOf("uuid-1" to "uuid-2"),emptySet(),5).values.single()
        assertEquals(2,linked.candidates.size);assertEquals("正式编号_2",linked.candidates.first().linkedCards.single().cardId)
    }
    @Test fun socialRelationshipsDoNotFoldFamilies() {
        val mother=history(1).copy(relationIdKeys=setOf("uuid-2|母子"))
        val child=history(2).copy(relationIdKeys=setOf("uuid-1|母子"))
        val group=CandidateRetriever.retrieve(listOf(temp()),listOf(mother,child),emptyList(),emptySet(),5).values.single()
        assertEquals(2,group.candidateIds.size)
    }
    @Test fun exclusionsCannotReturnThroughLinkedFamilyAndEachNewCardGetsAGroup() {
        val corpus=(1..12).map { history(it) }
        for (k in listOf(1,5,10)) {
            val groups=CandidateRetriever.retrieve((1..8).map { temp(it) },corpus,listOf("uuid-1" to "uuid-2"),setOf("uuid-1"),k)
            assertEquals(8,groups.size)
            groups.values.forEach { group ->
                assertEquals(k,group.candidates.size);assertFalse("正式编号_1" in group.candidateIds)
                assertTrue(group.candidates.flatMap { it.linkedCards }.none { it.cardId=="正式编号_1" })
            }
        }
    }
    @Test fun rareDetailsRecallAcrossDifferentGenderAndAgeAndAllSevenFieldsScore() {
        val details=ExtractionDetails(identity=listOf(ExtractionFact("护山长老","原文", emptyList())),faction=listOf(ExtractionFact("北辰道宗","原文", emptyList())),
            ability=listOf(ExtractionFact("紫电剑术","原文", emptyList())),appearance=listOf(ExtractionFact("眉心剑纹","原文", emptyList())),
            personality=listOf(ExtractionFact("沉稳果决","原文", emptyList())),speech=listOf(ExtractionFact("江南口音","原文", emptyList())),behavior=listOf(ExtractionFact("左手持剑","原文", emptyList())))
        val tokens=details.fields().mapValues { (_,facts)->facts.flatMap { CardTextUtils.cjkBigrams(CardTextUtils.normalize(it.value)) }.toSet() }
        val target=history(9).copy(gender="女",ageBand="老年",detailsByField=tokens)
        val groups=CandidateRetriever.retrieve(listOf(temp(details=details)),listOf(history(1),target),emptyList(),emptySet(),1)
        assertEquals("uuid-9",groups.values.single().candidates.single().internalId)
        assertTrue(groups.values.single().meaningfulMax>0)
        details.fields().forEach { (field,facts) ->
            val single=when(field) {
                "identity" -> ExtractionDetails(identity=facts);"faction" -> ExtractionDetails(faction=facts)
                "ability" -> ExtractionDetails(ability=facts);"appearance" -> ExtractionDetails(appearance=facts)
                "personality" -> ExtractionDetails(personality=facts);"speech" -> ExtractionDetails(speech=facts)
                else -> ExtractionDetails(behavior=facts)
            }
            val result=CandidateRetriever.retrieve(listOf(temp(details=single)),listOf(history(1),target),emptyList(),emptySet(),1).values.single()
            assertTrue("$field must contribute",result.meaningfulMax>0)
        }
    }
    @Test fun jsonShapeRejectsTruncationTrailingRootsAndUnicodeDuplicateKeys() {
        assertEquals("{\"a\":1}",CardJsonShape.extract("```json\n{\"a\":1}\n```"))
        listOf("{\"a\":", "{} {}", "{}说明").forEach { raw -> assertThrows(JsonShapeException::class.java) { CardJsonShape.extract(raw) } }
        assertTrue(CardJsonShape.scan("{\"a\":1,\"\\u0061\":2}").duplicatePaths.isNotEmpty())
    }
}
