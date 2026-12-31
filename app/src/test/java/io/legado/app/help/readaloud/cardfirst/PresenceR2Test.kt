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
        assertEquals(answer, CardExtractionContract.decodeChapter(CardExtractionContract.encode(answer), slices, history).extraction)
        val plan = plan(answer,history)
        val standard = read("S1_完整标准答卷")
        val submitted = listOf("revisions", "newCards").flatMap { key ->
            val array = standard.getJSONArray(key)
            List(array.length()) { array.getJSONObject(it) }.filter { it.has("summary") }
        }
        assertEquals(7, submitted.size)
        for (row in submitted) {
            val summary = row.getJSONObject("summary")
            val event = row.getJSONObject("event")
            fun evidence(obj: JSONObject) = obj.getJSONArray("ev").let { refs -> List(refs.length()) { refs.getInt(it) } }
            val doc = plan.cards.single { it.document.summary.text == summary.getString("text") }.document
            assertEquals(evidence(summary), doc.summary.refs.map { it.sliceNo })
            assertEquals(event.getString("text"), doc.events.single().text)
            assertEquals(evidence(event), doc.events.single().refs.map { it.sliceNo })
        }
        assertEquals(9,plan.cards.size); assertFalse("c12" in plan.chapterInternalIds)
        assertEquals(5,plan.cards.count { it.isNew && it.document.portraitDesign.isNotBlank() && it.document.portraitSource == "模型" })
        val employee = plan.cards.single { it.document.base.name.value.substringBefore('【') == "员工" }.document
        assertEquals("", employee.portraitDesign)
        assertEquals("", employee.portraitSource)
        assertEquals(4,plan.cards.count { it.isNew && it.document.voiceDesign.isNotBlank() })
        assertEquals(9,plan.cards.count { it.document.chapterPresence.single().refs.size == 1 })
        assertTrue(plan.cards.flatMap { it.document.chapterPresence }.all { presence ->
            presence.refs.isNotEmpty() && presence.refs.all { ref -> ref.sliceNo in 1..14 && ref.contentHash == "hash" }
        })
        assertEquals("c10",plan.cards.single { it.document.base.name.value == "王五(魔化)" }.document.voiceFrom)
        assertEquals("提及",plan.cards.single { it.internalId == "c5" }.document.chapterPresence.single().kind)
        assertEquals(2, plan.cards.count { it.document.base.name.value.startsWith("赵六") })
        assertEquals("张晓梅",plan.cards.single { it.internalId == "c1" }.document.base.name.value)
    }
    @Test fun eraContextKeepsHistoricalWordsWhileDroppingPortraitClothing() {
        assertEquals("古代背景", CardDesign.cleanContext("古代背景"))
        assertEquals("北宋年间，海上城邦", CardDesign.cleanContext("北宋年间，海上城邦，穿针织衫"))
    }

    @Test fun fieldEvidenceDoesNotBorrowSharedKinshipButKeepsItsOwnCitedFact() {
        val history = listOf(history(5, "程小雨"))
        val slices = listOf(ChapterSlice(1, 0, 1, 0, 24, "程小雨的妹妹提到她要去上学，泪水滑落。"))
        val raw = """{"revisions":[{"id":"正式编号_5","appearanceEv":[{"kind":"提及","slices":[1],"reason":"程小雨被妹妹提及"}],
          "baseUpdates":{"age":{"value":"老年","reason":"妹妹提到她","ev":[1]}},
          "detailUpdates":{"appearance":[{"action":"add","value":"悲伤","reason":"泪水滑落说明她很难过","ev":[1]}]}}]}"""
        val revision = CardExtractionContract.decodeChapter(raw, slices, history).extraction.revisions.single()
        assertEquals(ExtractionFact("老年", "妹妹提到她", listOf(1)), revision.baseUpdates?.age)
        assertEquals("a concrete phrase in this fact's own slice remains supported", "悲伤",
            revision.detailUpdates.appearance.single().value)

        val newCard = """{"newCards":[{"tempId":"临时编号_1","appearanceEv":[{"kind":"出场","slices":[1],"reason":"顾言站在窗边"}],
          "base":{"name":{"value":"顾言","reason":"独立姓名","ev":[1]},
            "roleType":{"value":"核心","reason":"非泛称","ev":[]},
            "gender":{"value":"女","reason":"妹妹提到她","ev":[1]},
            "age":{"value":"老年","reason":"妹妹提到她","ev":[1]}}}],"revisions":[]}"""
        val newSlice = listOf(ChapterSlice(1, 0, 1, 0, 8, "顾言站在窗边。"))
        val fresh = CardExtractionContract.decodeChapter(newCard, newSlice, emptyList()).extraction.newCards.single()
        assertEquals(listOf(1), fresh.base.gender.ev)
        assertEquals(listOf(1), fresh.base.age.ev)
    }

    @Test fun changeDisplayJoinsOnlyOneSeparatorAndKeepsBusinessValuesUntouched() {
        assertEquals("左眉旧疤；新增身份：守桥人",CardDesign.joinChanges(listOf("；；左眉旧疤;;", "；新增身份：守桥人；")))
        assertEquals("左眉；旧疤",CardDesign.joinChanges(listOf("左眉；旧疤")))
    }

    @Test fun independentPresenceAndChanges() {
        val fixture = read("C_出场与变更")
        val history = listOf(history(1,"林青"))
        val rows = fixture.getJSONArray("rows")
        val slices = ChapterSlicer.slice(List(rows.length()) { CanonicalSpeechParagraph(it,rows.getString(it),0) })
        assertEquals(4,slices.size)
        val expected = mapOf(
            "PRES-01" to ("APPEAR" to setOf(1)), "PRES-02" to ("MENTION" to setOf(2)),
            "PRES-03" to (null to emptySet()), "PRES-04" to (null to emptySet()),
            "PRES-05" to ("APPEAR" to emptySet()), "PRES-06" to (null to emptySet()),
            "PRES-07" to (null to emptySet()), "PRES-08" to (null to emptySet()),
            "PRES-09" to (null to emptySet()), "PRES-10" to ("APPEAR" to setOf(1)),
            "PRES-11" to ("UPDATE" to setOf(1)), "PRES-12" to ("APPEAR" to setOf(1)),
            "PRES-13" to (null to emptySet()), "PRES-14" to ("APPEAR" to setOf(1)),
        )
        val cases = fixture.getJSONArray("cases")
        assertEquals(14,cases.length())
        repeat(cases.length()) { i ->
            val c = cases.getJSONObject(i); val id = c.getString("id")
            val (expectedOp, expectedSlices) = expected.getValue(id)
            val answer = CardExtractionContract.decodeChapter("""{"revisions":[${c.getJSONObject("revision")}]}""",slices,history).extraction
            val p = plan(answer,history)
            val chosen = p.cards.singleOrNull()
            assertEquals(id,expectedOp,chosen?.changeOp)
            assertEquals(id,expectedOp != null, p.chapterInternalIds.contains("c1"))
            if (chosen != null) {
                assertTrue(id, chosen.changeReason.isNotBlank())
                assertEquals(id,expectedSlices,chosen.changeRefs.map { it.sliceNo }.toSet())
                assertEquals(id,expectedSlices.isNotEmpty(),chosen.document.chapterPresence.single().refs.isNotEmpty())
                assertEquals(id,history.single().document.summary,chosen.document.summary)
                assertTrue(id,chosen.document.events.isEmpty())
                if (c.has("change")) assertTrue(id,c.getString("change") in chosen.changeReason)
            }
        }
        val outOfRange = CardExtractionContract.decodeChapter(
            """{"revisions":[{"id":"正式编号_1","appearanceEv":[{"kind":"出场","slices":[55],"reason":"林青在门口停留并露出旧疤"}]}]}""",
            slices,history,
        ).extraction
        val reasonOnly = plan(outOfRange,history).cards.single()
        assertEquals("APPEAR",reasonOnly.changeOp); assertTrue(reasonOnly.changeRefs.isEmpty())
        val noReason = CardExtractionContract.decodeChapter(
            """{"revisions":[{"id":"正式编号_1","appearanceEv":[{"kind":"出场","slices":[55],"reason":"根据上下文"}]}]}""",
            slices,history,
        ).extraction
        assertTrue(noReason.revisions.isEmpty())
    }

    @Test fun concreteAppearanceCanRegisterWithoutLocationButNeverBorrowUnrelatedRefs() {
        val rows = listOf("林溪的手机响了。", "妹妹又发来一条消息：", "“姐，到家了没有？”", "灯灭了。")
        val slices = ChapterSlicer.slice(rows.mapIndexed { i, text -> CanonicalSpeechParagraph(i,text,0) })
        assertEquals(rows,slices.map { it.text })
        val old = CardHistoryView("c5","正式编号_5","程小雨","核心","女","青年",emptyList(),
            CardDocument(CardBase(CardFact("程小雨","原文"),CardFact("核心","原文"),CardFact("女","原文"),CardFact("青年","原文")),
                details=CardDetails(identity=listOf(CardFact("林溪唯一的妹妹","历史事实"))),summary=CardText("程小雨是林溪的妹妹。")))
        val history = listOf(old)
        fun run(slicesJson: String, reason: String): Pair<ValidatedExtraction, PlannedCard?> {
            val raw="""{"revisions":[{"id":"正式编号_5","appearanceEv":[{"kind":"出场",$slicesJson"reason":"$reason"}]}]}"""
            val decoded=CardExtractionContract.decodeChapter(raw,slices,history)
            return decoded to decoded.extraction.revisions.singleOrNull()?.let {
                CardPublicationPlanner("book","source",1,"hash","第二章").plan(decoded.extraction,emptyMap(),
                    history.associateBy { it.cardId },history.associateBy { it.internalId },6,"batch").cards.singleOrNull()
            }
        }
        val (located,locatedCard)=run(""""slices":[2,3],""","妹妹主动发来消息，称林溪为姐，符合妹妹身份")
        assertEquals(listOf(2,3),located.extraction.revisions.single().appearanceEv.single().slices)
        assertEquals(setOf(2,3),locatedCard?.changeRefs?.map { it.sliceNo }?.toSet())
        val (mixed,mixedCard)=run(""""slices":[0,"2",2,3,"5-8",3.5,true,99],""","妹妹主动发来消息，称林溪为姐，符合妹妹身份")
        assertEquals(listOf(2,3),mixed.extraction.revisions.single().appearanceEv.single().slices)
        assertEquals(setOf(2,3),mixedCard?.changeRefs?.map { it.sliceNo }?.toSet())
        assertEquals(listOf(4), run("\"slices\":[4],", "妹妹主动发来消息，称林溪为姐，符合妹妹身份").second?.changeRefs?.map { it.sliceNo })
        for (badSlices in listOf("", "\"slices\":[55],")) {
            val (onlyReason,card)=run(badSlices,"妹妹主动发来消息，称林溪为姐，符合妹妹身份")
            assertEquals(emptyList<Int>(),onlyReason.extraction.revisions.single().appearanceEv.single().slices)
            assertEquals("APPEAR",card?.changeOp); assertTrue(card?.changeRefs.orEmpty().isEmpty())
        }
        assertTrue(run("\"slices\":[],","根据上下文").first.extraction.revisions.isEmpty())
        assertTrue(CardExtractionContract.decodeChapter("""{"revisions":[{"id":"正式编号_5"}]}""",slices,history)
            .extraction.revisions.isEmpty())
    }
    @Test fun malformedOptionalRowsDoNotBreakOtherCardsOrSoftenIdentityChecks() {
        val slices = listOf(ChapterSlice(1,0,1,0,5,"林青说。"))
        val raw = """{"revisions":[{"id":"正式编号_1","appearanceEv":[null,{},1,{"kind":"出场","slices":"错类型","reason":5},{"kind":"出场","slices":[1],"reason":"林青在片1开口说话"}],"portraitDesign":{}}]}"""
        val h = listOf(history(1,"林青"))
        val result = CardExtractionContract.decodeChapter(raw,slices,h)
        // 4 malformed appearanceEv members + one wrong-type portraitDesign key.
        assertEquals(5,result.blankFactsDropped); assertEquals(1,result.extraction.revisions.single().appearanceEv.size)
        for (bad in listOf(raw.replace("_1","_5"),raw.replace("\"id\":","\"id\":0,\"id\":"))) {
            assertTrue(runCatching { CardExtractionContract.decodeChapter(bad,slices,h) }.exceptionOrNull() is CardContractException)
        }
        assertEquals("正式编号_1", CardExtractionContract.decodeChapter(raw,slices,h + history(2,"林青")).extraction.revisions.single().id)
    }

    @Test fun separateReasonsAndMissingLocationsDoNotBorrowSlices() {
        val old = listOf(history(1,"林青"))
        val rows = listOf("林青走进门。","林青停在门后。")
        val slices = ChapterSlicer.slice(rows.mapIndexed { i, text -> CanonicalSpeechParagraph(i,text,0) })
        val result = CardExtractionContract.decodeChapter("""{"revisions":[{"id":"正式编号_1","appearanceEv":[
          {"kind":"出场","slices":[1,2,1],"reason":"林青进门停下"},
          {"kind":"出场","slices":[],"reason":"林青进门停下"},
          {"kind":"提及","slices":[2],"reason":"门后的人是林青"}]}]}""", slices, old)
        val card = plan(result.extraction, old).cards.single()
        assertEquals("APPEAR",card.changeOp)
        assertEquals(listOf(1,2),card.changeRefs.map { it.sliceNo })
        assertEquals(listOf(listOf(1,2), emptyList(), listOf(2)),card.document.chapterPresence.map { it.refs.map { r -> r.sliceNo } })
    }


    @Test fun oneStageSummaryCountsEntriesAndEvidenceSeparatelyWithoutText() {
        val ev = listOf(AppearanceEvidence("提及", listOf(2, 3), "早年的事迹"), AppearanceEvidence("出场", emptyList(), "在门口停留"))
        val raw = CardExtraction(revisions = listOf(CardRevision("正式编号_1", appearanceEv = ev)))
        val draft = S1Draft(raw, "不可输出的答卷", submitted = 3, structurallyValid = 2,
            aliasDropped = 1, blankFactsDropped = 3, retries = 2)
        assertEquals("模型条目 3，结构通过 2，保留新卡 0、修订 1，丢卡 1，定位 1，仅理由 1，坏项 3，别名软修 1，校验重试 2", draft.counts())
    }

    @Test fun newNamesAndActionsCannotSelfCertifyMergesRenamesOrAge() {
        val people = listOf(history(5, "程小雨"), history(4, "林溪"))
        fun check(text: String, why: String = "程小雨端着茶走进房间", reason: String = "信件揭开了两重身份",
            ev: List<Int> = listOf(1)): CardRevision? {
            val fact = ExtractionFact("方晴", reason, ev)
            val rev = CardRevision("正式编号_5", BaseUpdates(name = fact, addAliases = listOf(fact.copy(value = "晴晴")), age = fact.copy(value = "老年")),
                mergeInto = CardMerge("正式编号_4", reason, ev),
                appearanceEv = listOf(AppearanceEvidence("出场", listOf(1), why)))
            val json = CardExtractionContract.encode(CardExtraction(listOf(rev)))
            return CardExtractionContract.decodeChapter(json, listOf(ChapterSlice(1,0,1,0,text.length,text)), people)
                .extraction.revisions.singleOrNull()
        }
        val stranger = requireNotNull(check("方晴端着茶走进房间。", ev = emptyList()))
        assertNull(stranger.baseUpdates?.name); assertNull(stranger.mergeInto)
        assertEquals(listOf(1), stranger.appearanceEv.single().slices)
        for (line in listOf("程小雨端着茶走进房间。", "程小雨端着茶走进房间，林溪正等她。", "程小雨并不是林溪。")) {
            for (reason in listOf("根据上下文", "推断方晴就是林溪", "前情说过她的真名")) {
                val result = requireNotNull(check(line, reason = reason))
                assertNull(result.baseUpdates?.name); assertNull(result.mergeInto)
                assertTrue(result.baseUpdates?.addAliases.orEmpty().isEmpty())
                if (ChapterEvidence.inferred(reason)) assertEquals(emptyList<Int>(), result.baseUpdates?.age?.ev)
            }
        }
        assertEquals("方晴", check("程小雨本名方晴。")?.baseUpdates?.name?.value)
        assertEquals("正式编号_4", check("程小雨就是林溪。")?.mergeInto?.id)
        for (age in listOf("65岁", "七十岁", "老年", "64岁")) assertEquals("老年", check("程小雨已经$age。")?.baseUpdates?.age?.value)
        assertNull(check("程小雨已经64岁。", ev = listOf(2))?.baseUpdates?.name)
        listOf("本章有出现", "出现过", "本章有出场", "登场", "程小雨本章有出现").forEach { why ->
            assertNull(why, check("灯灭了。", why))
        }
    }

    @Test fun paraphrasedProseNeedsAttributedCitationsButNotLiteralOverlap() {
        val text = "程小雨在学校教了八年数学。"
        val slices = listOf(text, "林溪在医院值班。").mapIndexed { i, value -> ChapterSlice(i+1, i, 1, 0, value.length, value) }
        val summary = "程小雨是一位有八年教龄的数学教师。"
        fun read(n: Int) = CardExtractionContract.decodeChapter(
            """{"revisions":[{"id":"正式编号_5","appearanceEv":[{"kind":"出场","slices":[1],"reason":"程小雨从事数学教学"}],
                "summary":{"text":"$summary","ev":[$n]},"event":{"text":"在校执教已八年。","ev":[$n]}}]}""",
            slices, listOf(history(5,"程小雨"), history(4,"林溪"))).extraction.revisions.single()
        assertEquals(summary, read(1).summary?.text); assertEquals("在校执教已八年。", read(1).event?.text)
        assertEquals(ExtractionText(summary, listOf(2)), read(2).summary)
        assertEquals(ExtractionText("在校执教已八年。", listOf(2)), read(2).event)
        assertNull(read(3).summary); assertNull(read(3).event)
    }

    @Test fun kinshipDoesNotLocateAnotherFamilyAndUniqueAnonymousSpeechDoesNotNameTheAddressee() {
        val why = "程小雨是林溪的妹妹，她给姐姐发了一条消息"
        val old = history(5, "程小雨").let { it.copy(document = it.document.copy(summary = CardText("林溪唯一的妹妹。"))) }
        fun check(text: String): List<Int> {
            val rev = CardRevision(old.cardId, appearanceEv = listOf(AppearanceEvidence("出场", listOf(1), why)))
            val raw = CardExtractionContract.encode(CardExtraction(listOf(rev)))
            return CardExtractionContract.decodeChapter(raw, listOf(ChapterSlice(1,0,1,0,text.length,text)),
                listOf(old, history(4,"林溪"))).extraction.revisions.single().appearanceEv.single().slices
        }
        assertEquals(listOf(1), check("张三的妹妹正在修车。"))
        assertEquals(listOf(1), check("林溪的妹妹发来消息。"))
        val line = "“程小雨，等等！”"
        val witness = NewCard("临时编号_1", ExtractionBase(ExtractionFact("同学"), ExtractionFact("路人"),
            ExtractionFact("女"), ExtractionFact("少年")), appearanceEv = listOf(AppearanceEvidence("出场", listOf(1), "追赶时开口喊住程小雨")))
        val raw = CardExtractionContract.encode(CardExtraction(newCards = listOf(witness)))
        val result = CardExtractionContract.decodeChapter(raw, listOf(ChapterSlice(1,0,1,0,line.length,line,true)), listOf(old)).extraction
        assertEquals(listOf(1), result.newCards.single().appearanceEv.single().slices)
        assertTrue(result.revisions.isEmpty())
    }

    @Test fun modelCannotClaimManualCertaintyForAnEmployee() {
        val rows = listOf(ChapterSlice(1, 0, 1, 0, 7, "员工站在窗边。"))
        for (claim in listOf("用户手动修改", "用户手动添加", "用户锁定", "用户确认")) {
            val raw = """{"newCards":[{"tempId":"临时编号_1","base":{"name":{"value":"员工"},
                "roleType":{"value":"路人"},"gender":{"value":"男","reason":"$claim","ev":[1]},
                "age":{"value":"青年","reason":"$claim","ev":[1]}},"portraitDesign":null,
                "appearanceEv":[{"kind":"出场","slices":[1],"reason":"员工站在窗边"}]}]}"""
            val answer = CardExtractionContract.decodeChapter(raw, rows, emptyList()).extraction
            val doc = plan(answer, emptyList()).cards.single().document
            val card = io.legado.app.data.entities.readaloud.RaCardEntity("c", "book", "正式编号_1", 1, "员工", cardDocumentJson = "{}")
            val style = io.legado.app.data.repository.RaVisualRepository.EffectiveStyle(
                io.legado.app.help.readaloud.visual.VisualStyleCard("w", "水彩", "", "水彩"), null, "", "", "")
            val view = io.legado.app.help.readaloud.visual.headPromptPlan(card, doc, style)
            assertTrue(doc.base.age.refs.isEmpty() && doc.base.gender.refs.isEmpty())
            assertEquals("", doc.portraitSource); assertEquals("", doc.portraitDesign)
            assertEquals("本地聚合", view.renderedSource); assertTrue("年轻男子" in view.text)
            assertEquals("单人主体，画面仅此一人，年轻男子", view.text.substringBefore('。'))
        }
    }
    @Test fun acceptedAliasAndDescriptiveNameTraceOnlyTheirOwnCitedActionChain() {
        val history = listOf(history(5, "程小雨").copy(aliases = listOf("雨丫头")))
        val rows = (1..33).map { n -> when (n) {
            1 -> "雨丫头打开书包。"
            31 -> "一个戴着厚眼镜的男生举起手。"
            32 -> "他追问道："
            33 -> "“能再讲一遍吗？”"
            else -> "窗外阳光明媚。"
        } }
        val slices = ChapterSlicer.slice(rows.mapIndexed { i, text -> CanonicalSpeechParagraph(i, text, 0) })
        assertEquals(rows, slices.map { it.text })
        val fresh = NewCard("临时编号_1", ExtractionBase(ExtractionFact("戴眼镜男生"), ExtractionFact("核心"),
            ExtractionFact("男"), ExtractionFact("少年")), appearanceEv = listOf(AppearanceEvidence(
            "出场", listOf(31, 32, 33), "戴眼镜的男生举起手，随后追问能否再讲一遍")))
        val old = CardRevision("正式编号_5", appearanceEv = listOf(AppearanceEvidence("出场", listOf(1), "雨丫头打开书包")))
        val raw = CardExtractionContract.encode(CardExtraction(listOf(old), listOf(fresh)))
        val answer = CardExtractionContract.decodeChapter(raw, slices, history).extraction
        assertEquals(listOf(1), answer.revisions.single().appearanceEv.single().slices)
        assertEquals(listOf(31, 32, 33), answer.newCards.single().appearanceEv.single().slices)
        val result = plan(answer, history)
        assertEquals(2, result.chapterInternalIds.size)
        assertEquals(listOf(1), result.cards.single { !it.isNew }.changeRefs.map { it.sliceNo })
        assertEquals(listOf(31, 32, 33), result.cards.single { it.isNew }.changeRefs.map { it.sliceNo })
    }

    @Test fun addRemoveAndUpdateDisplayBoundariesAreNotBusinessChanges() {
        val before = history(5, "程小雨").document.copy(summary = CardText("旧综述；;"),
            details = CardDetails(identity = listOf(CardFact("；教师;；", "原文"))))
        val after = before.copy(summary = CardText("；新综述;"),
            details = CardDetails(identity = listOf(CardFact(";演员；", "原文"))))
        val changes = CardDesign.delta(before, after)
        assertEquals(listOf("移除身份：教师", "新增身份：演员", "综述：旧综述 → 新综述"), changes)
        assertEquals("移除身份：教师；新增身份：演员；综述：旧综述 → 新综述",
            CardDesign.joinChanges(listOf(";；", " ") + changes + "；"))
        assertEquals("；教师;；", before.details.identity.single().value)
        val equivalent = before.copy(summary = CardText("旧综述。"),
            details = CardDetails(identity = listOf(CardFact("教师", "新证据"))))
        assertEquals(emptyList<String>(), CardDesign.delta(before, equivalent))
    }

    @Test fun r4FactsKeepParaphrasesAndFilterBlankInvalidAndInferredCitations() {
        val text = "顾客们远远地看见奶奶走来，" + "人头攒动，".repeat(10) + "那团小家伙朝她扑过去。"
        val rows = listOf(ChapterSlice(1,0,1,0,text.length,text), ChapterSlice(2,1,1,0,1," "))
        val cited = listOf(1,2,3,1)
        fun fact(value: String, why: String = "从叙述得知它尚未长成") = ExtractionFact(value, why, cited)
        val card = NewCard("临时编号_1", ExtractionBase(fact("小五"),fact("核心"),fact("男", "称为小公犬"),
            fact("幼年"), bodyForm = fact("非人形")), details = ExtractionDetails(
            appearance = listOf(fact("火红皮毛"),fact("未知"),fact("方脸", "出现了"),fact("白毛").copy(ev=listOf(2,3))),
            personality = listOf(fact("亲人"),fact("多疑","推测为多疑"))), doubts = listOf(fact("疑有分魂")),
            relations = listOf(ExtractionRelation(null,"李婆婆","祖母","曾祖辈照料幼兽",cited)),
            appearanceEv = listOf(AppearanceEvidence("出场", cited, "小五扑向了祖母")),
            portraitDesign = "幼年雄性火犬，火红皮毛（注：想象），吊坠")
        fun decode(c: NewCard) = CardExtractionContract.decodeChapter(CardExtractionContract.encode(
            CardExtraction(newCards = listOf(c))), rows, emptyList()).extraction.newCards.single()
        val result = decode(card)
        assertEquals("非人形", result.base.bodyForm?.value)
        assertEquals(listOf(1), result.base.bodyForm?.ev); assertEquals(listOf(1), result.appearanceEv.single().slices)
        assertEquals(listOf(1), result.base.age.ev); assertEquals(listOf(1), result.base.gender.ev)
        assertEquals("火红皮毛", result.details.appearance.single().value); assertEquals("亲人", result.details.personality.single().value)
        assertEquals("祖母", result.relations.single().relation); assertEquals("疑有分魂", result.doubts.single().value)
        assertEquals("幼年雄性火犬，火红皮毛", result.portraitDesign)
        val inferred = decode(card.copy(base = card.base.copy(gender=fact("女","常识推断"),age=fact("青年","默认"),
            bodyForm=fact("人形")), portraitDesign="年轻女子，短发，吊坠"))
        assertTrue(inferred.base.gender.ev.isEmpty()); assertTrue(inferred.base.age.ev.isEmpty())
        assertEquals("年轻女子，短发", inferred.portraitDesign)
    }

    @Test fun r4MissingPresenceUsesOnlyCurrentLocatedFactsAndNeverBorrowsFromTheOldCard() {
        val old = history(2, "林砚").let { person ->
            person.copy(aliases = listOf("阿砚"), document = person.document.copy(chapterPresence = listOf(
                ChapterPresence("出场", "S1", listOf(CardRef("book", "source", 0, "old", 1)), "林砚出门"))))
        }
        val slices = listOf("客人进来。", "阿砚每天在诊所替人看病。")
            .mapIndexed { i, s -> ChapterSlice(i + 1, i, 1, 0, s.length, s) }
        val change = FactUpdate("add", value = "医生", reason = "在诊所接诊", ev = listOf(2, 2, 99))
        fun read(update: FactUpdate, appearances: List<AppearanceEvidence> = emptyList(), people: List<CardHistoryView> = listOf(old)): CardExtraction {
            val revision = CardRevision(old.cardId, detailUpdates = DetailUpdates(identity = listOf(update)), appearanceEv = appearances)
            return CardExtractionContract.decodeChapter(CardExtractionContract.encode(CardExtraction(listOf(revision))), slices, people).extraction
        }
        val result = read(change)
        val evidence = result.revisions.single().appearanceEv.single()
        assertEquals("提及", evidence.kind)
        assertEquals(listOf(2), evidence.slices)
        assertEquals(listOf(CardRef("book", "source", 1, "hash", 2, "b")), plan(result, listOf(old)).cards.single().document.chapterPresence.single().refs)
        assertEquals(result, CardExtractionContract.decodeChapter(CardExtractionContract.encode(result), slices, listOf(old)).extraction)
        for (bad in listOf(change.copy(ev = listOf(1)), change.copy(ev = listOf(99)), change.copy(reason = "根据上下文"),
            change.copy(reason = "常识推断"), change.copy(action = "remove", target = "医生", value = ""))) {
            assertTrue(read(bad).revisions.isEmpty())
        }
        assertTrue(read(change, people = listOf(old, history(3, "阿砚"))).revisions.isEmpty())
        val unlocated = listOf(AppearanceEvidence("出场", emptyList(), "林砚走进诊所接诊"))
        assertEquals(unlocated, read(change, unlocated).revisions.single().appearanceEv)
    }

    @Test fun r4RemovalPreservesParaphrasesButDoesNotInvertAnAffirmativeAction() {
        val old = history(1, "林青")
        fun remove(text: String, reason: String, target: String = "医术"): List<FactUpdate> {
            val rev = CardRevision(old.cardId, detailUpdates = DetailUpdates(ability = listOf(
                FactUpdate("remove", target = target, reason = reason, ev = listOf(1)))),
                appearanceEv = listOf(AppearanceEvidence("出场", listOf(1), "林青向家人讲述过去")))
            return CardExtractionContract.decodeChapter(CardExtractionContract.encode(CardExtraction(listOf(rev))),
                listOf(ChapterSlice(1, 0, 1, 0, text.length, text)), listOf(old)).extraction.revisions.single().detailUpdates.ability
        }
        assertTrue(remove("林青学习医术。", "林青从未学过医术").isEmpty())
        assertEquals(1, remove("林青压根没学过医术。", "林青从未学过医术").size)
        assertEquals(1, remove("林青学的并不是医术。", "林青从未学过医术").size)
        assertEquals(1, remove("林青把最后一张行医证交还了。", "已经退隐，取消执业资格").size)
        assertEquals(1, remove("林青从小只跟师傅学算账。", "林青从未学过医术").size)
        assertEquals(1, remove("林青讲起了医术的渊源。", "林青从未学过医术").size)
        assertTrue(remove("林青学习医术。", "根据上下文").isEmpty())
    }

    @Test fun r4NameOnlyForNewCardsNeedsTheActualCitedName() {
        val line = "小五盯着播报器。"
        val rows = listOf(ChapterSlice(1, 0, 1, 0, line.length, line))
        fun read(name: String, reason: String, index: Int): List<NewCard> {
            val fresh = NewCard("临时编号_1", ExtractionBase(ExtractionFact(name), ExtractionFact("核心"),
                ExtractionFact("男"), ExtractionFact("幼年")), appearanceEv = listOf(AppearanceEvidence("出场", listOf(index), reason)))
            return CardExtractionContract.decodeChapter(CardExtractionContract.encode(CardExtraction(newCards = listOf(fresh))),
                rows, emptyList()).extraction.newCards
        }
        assertEquals(listOf(1), read("小五", "小五", 1).single().appearanceEv.single().slices)
        assertTrue(read("小五", "小五", 2).isEmpty())
        assertTrue(read("阿六", "阿六", 1).isEmpty())
        assertTrue(read("小五", "小五出现了", 1).isEmpty())
        assertTrue(read("小五", "根据上下文", 1).isEmpty())
    }

}
