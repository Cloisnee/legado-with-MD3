package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class CardContractTest {

    private fun fact(value: String, reason: String = "原文依据", ev: String = "[1]") =
        "{\"value\":\"$value\",\"reason\":\"$reason\",\"ev\":$ev}"

    private fun s1(
        name: String = "林砚",
        role: String = "核心",
        alias: String? = null,
        age: String = "青年",
        bodyForm: String? = null,
        detail: String? = null,
        ev: String = "[1]",
        optional: String = "",
    ): String = """
        {"newCards":[{"tempId":"临时编号_1","base":{
          "name":${fact(name)},"roleType":${fact(role)},${alias?.let { "\"alias\":${fact(it)}," }.orEmpty()}
          "gender":${fact("男")},"age":${fact(age)}${bodyForm?.let { ",\"bodyForm\":${fact(it)}" }.orEmpty()}},
          ${detail?.let { "\"details\":{\"appearance\":[${fact(it)}]}," }.orEmpty()}
          "event":{"text":"登场","ev":[1]},"summary":{"text":"人物综述","ev":[1]}
          $optional}]}
    """.trimIndent()

    @Test fun acceptsNineCodePointDetailAndFillsOmittedOptionalArrays() {
        val result = CardExtractionContract.decode(s1(detail = "头发花白眉毛黝黑"), 1, emptyList())
        assertEquals("头发花白眉毛黝黑", result.extraction.newCards.single().details.appearance.single().value)
        assertTrue(result.extraction.newCards.single().relations.isEmpty())
        assertTrue(result.extraction.newCards.single().linkedCards.isEmpty())
    }

    @Test fun dropsAliasEqualToMainAndAllPasserbyAliases() {
        val equal = CardExtractionContract.decode(s1(alias = "林砚"), 1, emptyList())
        assertNull(equal.extraction.newCards.single().base.alias)
        assertEquals(1, equal.aliasDropped)
        val passerby = CardExtractionContract.decode(s1(name = "侍卫", role = "路人", alias = "守门人"), 1, emptyList())
        assertNull(passerby.extraction.newCards.single().base.alias)
    }

    @Test fun promptDefaultsMatchCanonicalUtf8FilesByteForByte() {
        val resources = listOf(
            "prompts/1_S1人物建卡与修订.txt" to CardPrompts.DEFAULT_S1,
            "prompts/2_S2历史人物卡比对.txt" to CardPrompts.DEFAULT_S2,
            "prompts/3_S3闭集话语归属.txt" to CardPrompts.DEFAULT_S3,
        )
        resources.forEach { (path, prompt) ->
            val bytes = requireNotNull(javaClass.classLoader?.getResourceAsStream("cardfirst/$path")).use { it.readBytes() }
            assertArrayEquals(path, bytes, prompt.toByteArray(Charsets.UTF_8))
        }
        val s2Bytes = requireNotNull(javaClass.classLoader?.getResourceAsStream("cardfirst/prompts/2_S2历史人物卡比对.txt")).use { it.readBytes() }
        assertArrayEquals(s2Bytes, CardPrompts.DEFAULT_S2.toByteArray(Charsets.UTF_8))
        assertEquals(26, CardPrompts.SCHEMA_VERSION)
        assertEquals(26, io.legado.app.help.readaloud.analysis.AnalysisConfigStore.PROMPT_SCHEMA_VERSION)
        resources.forEach { (path, prompt) ->
            listOf("阶段1", "阶段2", "阶段3", "阶段一", "阶段二", "阶段三", "detailAdds", "detailRemoves", "\"resolve\"")
                .forEach { forbidden -> assertFalse("$path contains forbidden token $forbidden", prompt.contains(forbidden)) }
        }
    }

    @Test fun bookAssetExportUsesBookKeysInsteadOfAmbiguousDisplayNames() {
        val root = Path.of(System.getProperty("user.dir"))
        val gallery = root.resolve("src/main/java/io/legado/app/feature/audiovisual/gallery")
        val screen = Files.readString(gallery.resolve("BookAssetTransfer.kt"))
        val viewModel = Files.readString(gallery.resolve("BookVisualAssetsViewModel.kt"))
        assertTrue(screen.contains("exportSel - b.bookKey else exportSel + b.bookKey"))
        assertTrue(screen.contains("AssetsIntent.Export(pendingExportBooks, uri, options)"))
        assertTrue(viewModel.contains("exportBooks(intent.keys, intent.uri, intent.options)"))
        val submit = screen.substringAfter("title = \"开始打包导出\"").substringBefore("// ---------------- 导入确认")
        val exportAll = submit.substringAfter("if (all) ").substringBefore("else ")
        val exportSelected = submit.substringAfter("else ")
        assertTrue(exportAll, exportAll.contains("pendingExportBooks = exportable.map { it.bookKey }"))
        assertTrue(exportSelected, exportSelected.contains("pendingExportBooks = exportSel.toList()"))
        val packed = viewModel.indexOf("zip.outputStream().use { maintenance.exportBooksZip(bookKeys,it,options) }")
        val offer = viewModel.indexOf("it.copy(selectFolder = zip.name)")
        val destination = viewModel.indexOf("BookExportDestination.save(app,uri,zip)")
        assertTrue(packed >= 0 && offer > packed && destination > offer)
        assertTrue(screen.contains("AssetsIntent.Pack(pendingExportBooks, options)"))
        assertTrue(screen.contains("ActivityResultContracts.OpenDocumentTree()"))
        assertFalse(viewModel.contains("openOutputStream(uri"))
        assertTrue(viewModel.indexOf("finally { zip.delete() }") > destination)
        assertTrue(viewModel.contains("prepared?.file?.delete()"))
        assertFalse(exportAll, Regex("pendingExportBooks\\s*=\\s*[^\\n]*\\.name").containsMatchIn(exportAll))
        assertFalse(exportSelected, Regex("pendingExportBooks\\s*=\\s*[^\\n]*\\.name").containsMatchIn(exportSelected))
    }

    @Test fun unifiedUpdatesDropInvalidRowsAndAllowValueOmissionForRemove() {
        fun decodeUpdate(update: String, field: String = "identity") = CardExtractionContract.decode(
            """{"revisions":[{"id":"正式编号_1","detailUpdates":{"$field":[$update]}}]}""",
            2, listOf("正式编号_1"),
        )
        for (bad in listOf(
            """{"action":"resolve","target":"旧","value":"新","reason":"依据","ev":[1]}""",
            """{"action":"update","value":"新","reason":"依据","ev":[1]}""",
            """{"action":"update","target":"旧","value":"","reason":"依据","ev":[1]}""",
            """{"action":"remove","value":"","reason":"依据","ev":[1]}""",
            """{"action":"add","value":"无"}""",
        )) assertEquals(bad, 0, decodeUpdate(bad).extraction.revisions.single().detailUpdates.totalCount)
        for ((given, expected) in mapOf("APPEND" to "add", "insert" to "add", "modify" to "update",
            "Edit" to "update", "replace" to "update", "delete" to "remove", "DEL" to "remove")) {
            val normalized = decodeUpdate("""{"action":"$given","target":"旧","value":"新"}""")
                .extraction.revisions.single().detailUpdates.identity.single()
            assertEquals(expected, normalized.action)
            assertEquals(if (expected == "remove") "" else "新", normalized.value)
        }
        val removed = decodeUpdate("""{"action":"remove","target":"旧","reason":"已不成立","ev":[2]}""")
            .extraction.revisions.single().detailUpdates.identity.single()
        assertEquals("remove", removed.action)
        assertEquals("", removed.value)
        val doubt = CardExtractionContract.decode(
            """{"revisions":[{"id":"正式编号_1","doubtUpdates":[{"action":"remove","target":"旧疑点","reason":"已澄清","ev":[2]}]}]}""",
            2, listOf("正式编号_1"),
        ).extraction.revisions.single().doubtUpdates.single()
        assertEquals("", doubt.value)
    }

    @Test fun rejectsWindowOutOfficialIdWithActionableNewCardGuidance() {
        val error = assertThrows(CardContractException::class.java) {
            CardExtractionContract.decode("""{"revisions":[{"id":"正式编号_9"}],"newCards":[]}""", 1, listOf("正式编号_1"))
        }
        assertTrue(error.message.orEmpty().contains("不在本次 historyCards 顶层列表中"))
        assertTrue(error.message.orEmpty().contains("从 revisions 移除并改写入 newCards"))
        assertTrue(error.message.orEmpty().contains("临时编号交阶段2比对"))
    }

    @Test fun strictJsonAllowsProseAndTrailingCommasButNeverTruncationOrDuplicateKeys() {
        val wrapped = "好的，结果如下：\n```json\n" +
            """{"newCards":[],"extra":["逗号,}与,]不动，\"{",],}""" + "\n```\n以上供参考。"
        val clean = CardContractJson.decodeStrict(wrapped)
        assertEquals("""{"newCards":[],"extra":["逗号,}与,]不动，\"{"]}""", clean)
        assertTrue(CardExtractionContract.decode(wrapped, 1, emptyList()).extraction.newCards.isEmpty())
        for (bad in listOf("""{"newCards":[],"newCards":[]}""", """{"x":0,"\u0078":1,}""",
            """{"lines":{"1":["旁白"]}""", "{} 后面还有 {}", "[{}]", "{,}", """{"a":[,]}""", """{"x":01}""")) {
            assertThrows(bad, CardContractException::class.java) { CardContractJson.decodeStrict(bad) }
        }
    }

    @Test fun normalizesEnumAndFiltersEvidenceWithoutTruncatingLongFacts() {
        val long = "一二三四五六七八九十一二三四五六七八九十百"
        assertEquals(21, long.codePointCount(0, long.length))
        val raw = s1(role = "系统", age = "女童", alias = long, detail = long, optional = """,
          "relations":[{"targetName":"甲","targetId":"正式编号_999","relation":"$long"},{"relation":"坏行"}],
          "linkedCards":[{"id":"正式编号_1"},{"id":"临时编号_1"},{"id":"正式编号_3"}],"voiceFrom":"错号"""" )
            .replace("男", "女性").replace("\"reason\":\"原文依据\",", "").replace("\"ev\":[1]", "\"ev\":[3,1,-1,0,1,2]")
        val card = CardExtractionContract.decode(raw, 2, listOf("正式编号_1")).extraction.newCards.single()
        assertEquals(listOf("特殊", "女", "幼年"), listOf(card.base.roleType.value, card.base.gender.value, card.base.age.value))
        assertEquals(long, card.base.alias?.value)
        assertEquals(ExtractionFact(long, "", listOf(1, 2)), card.details.appearance.single())
        assertEquals(ExtractionRelation(null, "甲", long), card.relations.single())
        assertEquals(ExtractionLink("正式编号_1", "关联"), card.linkedCards.single())
        assertNull(card.voiceFrom)
        assertEquals("青年", CardExtractionContract.decode(s1(age = "未知"), 1, emptyList()).extraction.newCards.single().base.age.value)
        val badEv = s1().replace("\"ev\":[1]", "\"ev\":[2]")
        assertEquals(emptyList<Int>(), CardExtractionContract.decode(badEv, 1, emptyList()).extraction.newCards.single().base.name.ev)
    }

    @Test fun onlyIdentityAndFinalCyclesAreFatal() {
        val ids = listOf("正式编号_1", "正式编号_2")
        val self = """{"id":"正式编号_1","mergeInto":{"id":"正式编号_1"}}"""
        val one = """{"tempId":"临时编号_1","base":{"name":{"value":"林砚"}}}"""
        for (bad in listOf(s1(name = "无"), s1(name = "  "), """{"newCards":[$one,$one]}""",
            """{"newCards":[${one.replace("临时编号_1", "正式编号_1")}]}""", """{"revisions":[$self]}""",
            """{"revisions":[{"id":"正式编号_1"},{"id":"正式编号_1"}]}""",
            """{"revisions":[{"id":"正式编号_1","mergeInto":{"id":"正式编号_2"}},{"id":"正式编号_2","mergeInto":{"id":"正式编号_1"}}]}""",
            """{"revisions":[{"id":"正式编号_1","voiceFrom":"正式编号_2"},{"id":"正式编号_2","voiceFrom":"正式编号_1"}]}""")) {
            assertThrows(bad, CardContractException::class.java) { CardExtractionContract.decode(bad, 2, ids) }
        }
        val newCard = CardExtractionContract.decode("""{"newCards":[$one]}""", 1, ids).extraction.newCards.single()
        assertEquals("", newCard.summary.text)
        assertEquals("", newCard.event.text)
        val revision = CardExtractionContract.decode("""{"revisions":[{"id":"正式编号_1","voiceFrom":"正式编号_1",
            "baseUpdates":{"addAliases":[{"value":"正式编号_1"},{"value":"林砚"},{"value":"无"},{"value":"小林"}]},
            "event":{"text":" "},"summary":{"text":""},"mergeInto":{"id":"正式编号_2"}}]}""", 1, ids,
            mapOf(ids.first() to "林砚")).extraction.revisions.single()
        assertEquals("小林", revision.baseUpdates?.addAliases?.single()?.value)
        assertEquals("", revision.mergeInto?.reason)
        assertNull(revision.voiceFrom); assertNull(revision.event); assertNull(revision.summary)
    }

    private fun history(id: String = "正式编号_1", internal: String = "internal-1", doc: CardDocument = document()): CardHistoryView =
        CardHistoryView(internal, id, doc.base.name.value, doc.base.roleType.value, doc.base.gender.value,
            doc.base.age.value, emptyList(), doc, firstChapter = 0, lastAppearanceChapter = 0)

    private fun document(name: String = "林砚", details: CardDetails = CardDetails(), events: List<CardEvent> = emptyList()) =
        CardDocument(
            base = CardBase(CardFact(name, "reason"), CardFact("核心", "reason"), CardFact("男", "reason"), CardFact("青年", "reason")),
            details = details,
            events = events,
            summary = CardText("旧综述"),
        )

    private fun newCard() = NewCard(
        tempId = "临时编号_1",
        base = ExtractionBase(ExtractionFact("林砚", "本章姓名", listOf(1)), ExtractionFact("核心", "主线人物", listOf(1)),
            ExtractionFact("男", "男性", listOf(1)), ExtractionFact("青年", "青年", listOf(1))),
        details = ExtractionDetails(ability = listOf(ExtractionFact("剑术", "本章展示剑术", listOf(1)))),
        event = ExtractionText("本章救人", listOf(1)),
        summary = ExtractionText("救人后离开", listOf(1)),
    )

    @Test fun decisionCIncrementallyMergesFactsEventsAndSummaryIntoHistoryCard() {
        val original = history()
        val extraction = CardExtraction(newCards = listOf(newCard()))
        val decision = MatchDecision("临时编号_1", "C", "正式编号_1", reason = "同一人物")
        val plan = CardPublicationPlanner("book", "source", 1, "hash", "第二章")
            .plan(extraction, mapOf(decision.tempId to decision), mapOf(original.cardId to original),
                mapOf(original.internalId to original), 2, "request")
        val published = plan.cards.single()
        assertEquals(original.internalId, published.internalId)
        assertEquals("剑术", published.document.details.ability.single().value)
        assertEquals("救人后离开", published.document.summary.text)
        assertEquals("本章救人", published.document.events.single().text)
    }

    @Test fun historyMatchUsesFiveFieldsAndIgnoresLegacyVoiceFrom() {
        val groups = listOf(S2GroupExpectation("临时编号_1", setOf("正式编号_1")))
        val decoded = HistoryMatchContract.decode(
            """{"results":[{"tempId":"临时编号_1","decision":"B","targetId":"正式编号_1","linkedLabel":"林砚(魔化)","reason":"同体异态","voiceFrom":"正式编号_2"}]}""",
            groups,
        ).results.single()
        val five = HistoryMatchContract.decode(
            """{"results":[{"tempId":"临时编号_1","decision":"B","targetId":"正式编号_1","linkedLabel":"林砚(魔化)","reason":"同体异态"}]}""",
            groups,
        ).results.single()
        assertEquals(five, decoded)
        assertEquals(MatchDecision("临时编号_1", "B", "正式编号_1", "林砚(魔化)", "同体异态"), decoded)
        for (branch in listOf("A", "C")) {
            val result = HistoryMatchContract.decode(
                """{"results":[{"tempId":"临时编号_1","decision":"$branch","targetId":"正式编号_1","linkedLabel":"","reason":"判定","voiceFrom":"正式编号_2"}]}""",
                groups,
            ).results.single()
            assertEquals(MatchDecision("临时编号_1", branch, if (branch == "A") null else "正式编号_1", reason = "判定"), result)
            assertFalse(CardJson.encodeToString(MatchDecision.serializer(), result).contains("voiceFrom"))
        }
        assertFalse(CardJson.encodeToString(MatchDecision.serializer(), decoded).contains("voiceFrom"))
    }

    @Test fun absentOnlyRevisionsAreDroppedButMinimalPresentRowsAndRealUpdatesRemain() {
        val payload = """{"revisions":[
            {"id":"正式编号_1","event":{"text":"裘青枫。本章未出场，未被提及。","ev":[]},"summary":{"text":"裘青枫。本章未出场，未被提及。","ev":[]}},
            {"id":"正式编号_2"},
            {"id":"正式编号_3","baseUpdates":{"name":{"value":"林砚之","reason":"原文","ev":[1]}},"summary":{"text":"本章无相关剧情","ev":[]}},
            {"id":"正式编号_4","baseUpdates":{"roleType":{},"gender":{},"age":{},"bodyForm":{}},"event":{"text":"本章未出场","ev":[]},"summary":{"text":"本章无戏份","ev":[]}}
        ]}"""
        val result = CardExtractionContract.decode(payload, 1,
            listOf("正式编号_1", "正式编号_2", "正式编号_3", "正式编号_4"))
        assertEquals(listOf("正式编号_2", "正式编号_3"), result.extraction.revisions.map { it.id })
        assertNull(result.extraction.revisions[0].baseUpdates)
        listOf("未出场", "未出现", "未被提及", "未在对话中被提及", "无相关剧情", "无直接戏份", "无戏份",
            "未独立活动", "未实际参与剧情", "无新变化", "未登场", "无出场", "无提及", "处于静默状态").forEach {
            assertTrue(it, CardExtractionContract.isAbsentChapterText("裘青枫。 本 章 $it，未被提及。"))
            assertTrue(it, CardExtractionContract.isAbsentChapterText("本章 $it。"))
        }
        assertFalse(CardExtractionContract.isAbsentChapterText("许奶奶提到院长未出场"))
        assertTrue(CardExtractionContract.isAbsentChapterText("裘青枫。本章未出场，未被提及。"))
        assertTrue(CardExtractionContract.isAbsentChapterText("裘青枫未在对话中被提及"))
        assertFalse(CardExtractionContract.isAbsentChapterText("本章未出场，但许奶奶提到院长"))
        assertTrue(CardExtractionContract.isAbsentChapterText("本章未出场，但本章没有发生任何变化"))
        assertTrue(CardExtractionContract.isAbsentChapterText("本章未出场，但许奶奶没有提到院长"))
        assertFalse(CardExtractionContract.isAbsentChapterText("本章未出场，但许奶奶没有提到院长，随后本人却现身"))
        assertFalse(CardExtractionContract.isAbsentChapterText("本章未出场，但有人描述了院长的去向"))
        assertFalse(CardExtractionContract.isAbsentChapterText("本章未出场，但院长在门口露面后离开"))
    }

    @Test fun bodyFormNormalizesAliasesAndDefaultsMissingOrUnknownValuesToHuman() {
        fun decode(form: String?) = CardExtractionContract.decode(s1(bodyForm = form), 1, emptyList()).extraction.newCards.single()
        assertEquals("非人形", decode("非人形").base.bodyForm?.value)
        assertEquals("非人形", decode("灵兽").base.bodyForm?.value)
        assertEquals("非人形", decode("机械造物").base.bodyForm?.value)
        assertEquals("人形", decode("未知").base.bodyForm?.value)
        assertEquals(ExtractionFact("人形", "默认人形"), decode("").base.bodyForm)
        assertEquals("非人形", decode("nonhuman").base.bodyForm?.value)
        assertEquals("人形", decode("人类").base.bodyForm?.value)
        assertEquals("人形", decode(null).base.bodyForm?.value)
        val omitted = CardExtractionContract.decode(s1(), 1, emptyList()).extraction.newCards.single()
        val planned = CardPublicationPlanner("book", "source", 0, "hash", "第一章")
            .plan(CardExtraction(newCards = listOf(omitted)), emptyMap(), emptyMap(), emptyMap(), 1, "request")
        assertEquals("人形", planned.cards.single().document.base.bodyForm.value)
    }

    @Test fun bodyFormProjectsToBothStagesAndLockedValueDefeatsConflictingRevision() {
        val wolf = CardExtractionContract.decode(s1(bodyForm = "非人形"), 1, emptyList()).extraction.newCards.single()
        val planner = CardPublicationPlanner("book", "source", 1, "hash", "第二章")
        val doc = planner.plan(CardExtraction(newCards = listOf(wolf)), emptyMap(), emptyMap(), emptyMap(), 1, "r")
            .cards.single().document
        val original = history(doc = doc)
        val prompt = PromptCard(original.cardId, doc)
        listOf(CardPromptProjector.tempCard(wolf), CardPromptProjector.candidate(prompt, 2, { null }),
            CardPromptProjector.historyCard(prompt, 2, { null })).forEach {
            assertEquals(JsonPrimitive("非人形"), (it.getValue("base") as JsonObject)["bodyForm"])
        }
        val revision = CardExtractionContract.decode(
            """{"revisions":[{"id":"正式编号_1","baseUpdates":{"bodyForm":{"value":"人类"},"age":{"value":"老年"}}}]}""",
            1, listOf(original.cardId),
        ).extraction
        val lock = CardUserConstraint(original.internalId, original.cardId, 0L, emptyList(), null, null, false,
            mapOf("bodyForm" to "非人形"), emptySet())
        fun planned(locks: List<CardUserConstraint>) = planner.plan(revision, emptyMap(), mapOf(original.cardId to original),
            mapOf(original.internalId to original), 2, "r", userConstraints = locks).cards.single().document.base
        assertEquals("人形", planned(emptyList()).bodyForm.value)
        val protected = planned(listOf(lock))
        assertEquals("非人形", protected.bodyForm.value)
        assertEquals("老年", protected.age.value)
    }

    @Test fun historyMatchRejectsMissingGroupAndCrossGroupTarget() {
        val groups = listOf(S2GroupExpectation("临时编号_1", setOf("正式编号_1")), S2GroupExpectation("临时编号_2", setOf("正式编号_2")))
        val missing = """{"results":[{"tempId":"临时编号_1","decision":"A","reason":"新人物"}]}"""
        assertThrows(CardContractException::class.java) { HistoryMatchContract.decode(missing, groups) }
        val cross = """{"results":[{"tempId":"临时编号_1","decision":"C","targetId":"正式编号_2","reason":"误跨组"},{"tempId":"临时编号_2","decision":"A","reason":"新人物"}]}"""
        assertThrows(CardContractException::class.java) { HistoryMatchContract.decode(cross, groups) }
    }

    @Test fun closedScriptRequiresAllNumberedRowsAndExplicitNarrator() {
        val valid = ClosedScriptContract.decode("""{"lines":{"1":["旁白"],"2":["正式编号_1","温柔","轻声说话"]}}""", 2, setOf("正式编号_1"))
        assertEquals(listOf(null, "正式编号_1"), valid.lines.map { it.cardId })
        assertNull(ClosedScriptContract.decode("""{"lines":{"01":["旁白"]}}""", 1, emptySet()).lines.single().cardId)
        assertThrows(CardContractException::class.java) {
            ClosedScriptContract.decode("""{"lines":{"1":["正式编号_1","温柔","自然"]}}""", 2, setOf("正式编号_1"))
        }
    }

    @Test fun linkedBodyStatesInheritTheCanonicalVoiceOnlyForBDecisions() {
        val original = history()
        fun plan(label: String): CardDocument {
            val extraction = CardExtraction(newCards = listOf(newCard()))
            val decision = MatchDecision("临时编号_1", "B", original.cardId, label, "同体异态")
            return CardPublicationPlanner("book", "source", 1, "hash", "第二章")
                .plan(extraction, mapOf(decision.tempId to decision), mapOf(original.cardId to original),
                    mapOf(original.internalId to original), 2, "request").cards.single().document
        }
        assertEquals(original.internalId, plan("林砚(魔化)").voiceFrom)
        assertEquals(original.internalId, plan("林砚(分身)").voiceFrom)
        assertNull(plan("林砚(少年)").voiceFrom)
        assertNull(plan("小美(林砚伪装)").voiceFrom)
        listOf("异化", "妖化", "兽化", "化形", "人形", "化身", "傀儡", "前世", "毁声").forEach {
            assertEquals(it, original.internalId, plan("林砚（$it）").voiceFrom)
        }
        listOf("幼年", "女身", "附身", "人格").forEach { assertNull(it, plan("林砚($it)").voiceFrom) }
        assertNull(plan("魔化林砚(少年)").voiceFrom)
        val other = history("正式编号_2", "internal-2", document("其他人"))
        val explicit = newCard().copy(voiceFrom = other.cardId)
        val decision = MatchDecision(explicit.tempId, "B", original.cardId, "林砚(魔化)", "异态")
        val both = listOf(original, other)
        val explicitPlan = CardPublicationPlanner("book", "source", 1, "hash", "第二章").plan(
            CardExtraction(newCards = listOf(explicit)), mapOf(explicit.tempId to decision),
            both.associateBy { it.cardId }, both.associateBy { it.internalId }, 3, "request",
        )
        assertEquals(other.internalId, explicitPlan.cards.single { it.isNew }.document.voiceFrom)
    }

    @Test fun cMergeKeepsHistoryWhenCompleteAndReplacesOnlyClearlyShortHistory() {
        val longSummary = "林砚长期负责调查旧城失踪案，并与秦音保持稳定合作关系。"
        val original = history(doc = document().copy(summary = CardText(longSummary)))
        fun merged(old: String, fresh: String): String {
            val target = original.copy(document = original.document.copy(summary = CardText(old)))
            val incoming = newCard().copy(summary = ExtractionText(fresh, listOf(1)))
            val decision = MatchDecision("临时编号_1", "C", target.cardId, reason = "同一人物")
            return CardPublicationPlanner("book", "source", 1, "hash", "第二章")
                .plan(CardExtraction(newCards = listOf(incoming)), mapOf(decision.tempId to decision),
                    mapOf(target.cardId to target), mapOf(target.internalId to target), 2, "request")
                .cards.single().document.summary.text
        }
        assertEquals(longSummary, merged(longSummary, "林砚本章返回旧城。"))
        val complete = "甲".repeat(29) + "𠮷"
        val short = "乙".repeat(28) + "𠮷"
        assertEquals(complete, merged(complete, "丙".repeat(60)))
        assertEquals("丙".repeat(30), merged(short, "丙".repeat(30)))
        assertEquals(complete + "补充", merged(complete, complete + "补充"))
        assertEquals(complete, merged(complete, " 本章无相关剧情。 "))
        assertEquals(complete, merged("本章未被提及", complete))
        assertEquals("林砚长期在旧城调查失踪案，并与秦音维持稳定合作关系。", merged("神秘人。", "林砚长期在旧城调查失踪案，并与秦音维持稳定合作关系。"))
    }

    @Test fun cMergeMergesOnlyValidReferencesAndDeduplicatesEvidence() {
        val older = CardRef("book", "source", 0, "before", 1)
        val newer = CardRef("book", "source", 1, "hash", 1, "r")
        fun merge(old: String, fresh: String): CardText {
            val original = history(doc = document().copy(summary = CardText(old, listOf(older))))
            val card = newCard().copy(summary = ExtractionText(fresh, listOf(1, 1)))
            val decision = MatchDecision(card.tempId, "C", original.cardId, reason = "同一人")
            return CardPublicationPlanner("book", "source", 1, "hash", "第二章").plan(
                CardExtraction(newCards = listOf(card)), mapOf(card.tempId to decision), mapOf(original.cardId to original),
                mapOf(original.internalId to original), 2, "r",
            ).cards.single().document.summary
        }
        assertEquals(CardText("身份揭露", listOf(older, newer)), merge("身份", "身份揭露"))
        assertEquals(CardText("院长", listOf(older)), merge("院长", "本章无相关剧情"))
        assertEquals(CardText("院长", listOf(newer)), merge("本章无相关剧情", "院长"))
    }

    @Test fun decisionLetterDoesNotRelaxCandidateBoundary() {
        val groups = listOf(S2GroupExpectation("临时编号_1", setOf("正式编号_1")))
        fun decode(letter: String, id: String) = HistoryMatchContract.decode(
            """{"results":[{"tempId":"临时编号_1","decision":"$letter","targetId":"$id","linkedLabel":"林砚(魔化)","voiceFrom":"临时编号_1"}]}""",
            groups).results.single()
        assertEquals(MatchDecision("临时编号_1", "A", reason = "历史比对判定"), decode("A（新建）", "正式编号_9"))
        assertEquals("B", decode("b", "正式编号_1").decision)
        assertEquals("C", decode("C-同一人", "正式编号_1").decision)
        for (letter in listOf("B", "C", "X")) assertThrows(CardContractException::class.java) { decode(letter, "正式编号_9") }
    }

    @Test fun normalizedLineNumbersAndUniqueSpeakersStillRequireAnExactCover() {
        val ids = setOf("正式编号_1", "正式编号_2")
        val names = CardContractJson.uniqueNames(listOf("甲" to "正式编号_1", "同名" to "正式编号_2", "同名" to "正式编号_1"))
        assertEquals(mapOf("甲" to "正式编号_1"), names)
        fun decode(lines: String, count: Int = 1) = ClosedScriptContract.decode("""{"lines":{$lines}}""", count, ids, names)
        val result = decode(""""[1]":["甲"],"#2":["[正式编号_2]","（愤怒。）"]," 3 ":["正式编号_1（甲）"],"04":[" 叙述者 "]""", 4)
        assertEquals(listOf("正式编号_1", "正式编号_2", "正式编号_1", null), result.lines.map { it.cardId })
        assertEquals(listOf("平静", "愤怒", "平静", ""), result.lines.map { it.emotion })
        assertEquals(List(3) { "自然朗读" }, result.lines.take(3).map { it.instruction })
        for (speaker in listOf("同名", "正式编号_9", "不存在", "", "正式编号_1或正式编号_2")) {
            assertThrows(CardContractException::class.java) { decode(""""1":["$speaker"]""") }
        }
        assertThrows(CardContractException::class.java) { decode(""""1":["甲"],"01":["旁白"]""", 2) }
    }

    @Test fun closedScriptSoftFixesEmotionInstructionAndExtras() {
        val result = ClosedScriptContract.decode(
            """{"lines":{"1":["正式编号_1","很开心","   ","ignored"],"2":["旁白","extra"]}}""",
            2, setOf("正式编号_1"),
        )
        assertEquals("平静", result.lines[0].emotion)
        assertEquals("自然朗读", result.lines[0].instruction)
        assertEquals(1, result.softEmotion)
        assertEquals(1, result.softInstruction)
        assertEquals(2, result.droppedExtras)
        assertEquals(7, result.lines[0].softFixed)
    }

    @Test fun closedScriptInstructionKeepsAllUnicodeCodePoints() {
        val text = "😀".repeat(41)
        val escaped = "\\uD83D\\uDE00".repeat(41)
        val result = ClosedScriptContract.decode("""{"lines":{"1":["正式编号_1","平静","$escaped"]}}""", 1, setOf("正式编号_1"))
        assertEquals(41, result.lines.single().instruction.codePointCount(0, result.lines.single().instruction.length))
        assertEquals(text, result.lines.single().instruction)
        assertEquals(0, result.softInstruction)
    }

    @Test fun promptTextKeepsContextOrderAndFreezesByCodePoint() {
        val slices = listOf(ChapterSlice(1, 0, 1, 0, 2, "本章"))
        val text = CardPromptBuilder.orderedText("前情", slices, "后续")
        assertEquals(listOf("前情", "本章", "后续"), text.map { (it as JsonObject)["section"]!!.let { v -> (v as JsonPrimitive).content } })
        assertEquals("甲乙", CardPromptBuilder.freezeContext("😀甲乙", 2, true))
        assertEquals("😀甲", CardPromptBuilder.freezeContext("😀甲乙", 2, false))
        assertEquals("", CardPromptBuilder.freezeContext("abc", 0, true))
    }

    @Test fun s2ProjectionOmitsReasonAndEvidenceAndCompactsOnlyNonEmptyDoubts() {
        val card = newCard().copy(doubts = listOf(ExtractionFact("身份不明", "疑似冒名", listOf(1))))
        val group = CardPromptBuilder.S2Group("临时编号_1", CardPromptProjector.tempCard(card), emptyList())
        val request = CardPromptBuilder.s2User("第二章", listOf(group))
        assertTrue(request.contains("身份不明（疑似冒名）"))
        assertFalse(request.contains("\"ev\""))
        assertFalse(request.contains("\"reason\""))
        assertFalse(request.contains("sliceCount"))
    }

    @Test fun aliasProjectionUsesNfkcWhitespaceAndExactMainNameOnly() {
        assertEquals(listOf("小张", "张三丰", "张  三"), CardAliasProjection.visible("张三", listOf(" 张三 ", "小张", "小张", "张三丰", "张  三")))
        assertEquals("a b", CardAliasProjection.normalize("Ａ　 B"))
    }

    @Test fun historyWindowSeparatesCoreAndPasserbyAndAppliesConfiguredCaps() {
        fun view(id: Int, role: String, last: Int, name: String = "人物$id", doubts: Boolean = false, details: Int = 0) =
            CardHistoryView("i$id", "正式编号_$id", name, role, "男", "青年", emptyList(), document(name),
                firstChapter = 0, lastAppearanceChapter = last, hasOpenDoubts = doubts, detailCount = details)
        val cards = buildList {
            repeat(18) { add(view(it + 1, "核心", 2, doubts = it == 17, details = it)) }
            repeat(7) { add(view(it + 30, "路人", 4, name = "守卫$it")) }
            add(view(50, "核心", 0, "旧人物"))
        }
        val selected = HistoryCardSelector.select(cards, "人物18", 5, HistoryWindowSettings(), seed = 17)
        assertEquals(15, selected.core.size)
        assertEquals(5, selected.passerby.size)
        assertEquals("正式编号_18", selected.core.first().cardId)
        assertFalse(selected.all.any { it.cardId == "正式编号_50" })
        assertTrue(HistoryCardSelector.select(cards, "", 5, HistoryWindowSettings(coreMaxCards = 0, passerbyMaxCards = 0), 1).all.isEmpty())
    }

    @Test fun skipTruthTableNeedsAllThreePasserbyConditionsAndDoubtOverridesIt() = runBlocking {
        fun candidate(name: String, role: String, detailCount: Int, doubts: Int) = NewCard(
            tempId = "临时编号_1",
            base = ExtractionBase(ExtractionFact(name, "r", listOf(1)), ExtractionFact(role, "r", listOf(1)),
                ExtractionFact("男", "r", listOf(1)), ExtractionFact("青年", "r", listOf(1))),
            details = ExtractionDetails(identity = List(detailCount) { ExtractionFact("细节$it", "r", listOf(1)) }),
            event = ExtractionText("event", listOf(1)),
            doubts = List(doubts) { ExtractionFact("疑点$it", "r", listOf(1)) },
            summary = ExtractionText("summary", listOf(1)),
        )
        val classifier = object : io.legado.app.domain.gateway.GenericNameClassifier {
            override suspend fun isGeneric(name: String) = testWords.banned(name)
        }
        assertTrue(CandidateRetriever.shouldSkip(candidate("侍卫", "路人", 1, 0), classifier))
        assertFalse(CandidateRetriever.shouldSkip(candidate("侍卫", "路人", 1, 1), classifier))
        assertFalse(CandidateRetriever.shouldSkip(candidate("侍卫", "路人", 2, 0), classifier))
        assertFalse(CandidateRetriever.shouldSkip(candidate("张三", "路人", 0, 0), classifier))
        assertFalse(CandidateRetriever.shouldSkip(candidate("侍卫", "核心", 0, 0), classifier))
    }

    @Test fun voicePoolMapsChildAgeToGenderedChildPools() {
        assertEquals("男童", CardVoiceMapping.tagPrefix("核心", "男", "幼年"))
        assertEquals("女童", CardVoiceMapping.tagPrefix("核心", "女", "幼年"))
        assertEquals("路人男童", CardVoiceMapping.tagPrefix("路人", "男", "幼年"))
        assertEquals("路人女童", CardVoiceMapping.tagPrefix("路人", "女", "幼年"))
        assertEquals("少年", CardVoiceMapping.tagPrefix("核心", "男", "少年"))
        assertEquals("女中年", CardVoiceMapping.tagPrefix("核心", "女", "中年"))
        assertEquals("男老年", CardVoiceMapping.tagPrefix("核心", "男", "老年"))
    }
    @Test fun contextSixHundredCodePointsAndZeroPreserveEmojiAtBothBoundaries() {
        val text = "甲".repeat(600) + "🙂" + "乙".repeat(600)
        assertEquals("乙".repeat(600), CardPromptBuilder.freezeContext(text, 600, true))
        assertEquals("甲".repeat(600), CardPromptBuilder.freezeContext(text, 600, false))
        assertEquals("🙂" + "乙".repeat(600), CardPromptBuilder.freezeContext(text, 601, true))
        assertEquals("甲".repeat(600) + "🙂", CardPromptBuilder.freezeContext(text, 601, false))
        assertEquals("", CardPromptBuilder.freezeContext(text, 0, false))
    }

    @Test fun contextOnlyNameWithNoEvidenceKeepsReasonAndAllSevenDetailFields() {
        val fields = listOf("identity", "faction", "ability", "appearance", "personality", "speech", "behavior")
        val details = fields.joinToString(",") { "\"$it\":[${fact("特征$it", ev = "[]")}]" }
        val payload = s1(age = "少年", optional = ",\"details\":{$details},\"doubts\":[${fact("身份存疑", ev = "[]")}]")
            .replace("\"ev\":[1]", "\"ev\":[]")
            .replace("\"value\":\"男\"", "\"value\":\"女\"")
        val card = CardExtractionContract.decode(payload, 1, emptyList()).extraction.newCards.single()
        assertEquals("女", card.base.gender.value)
        assertEquals("少年", card.base.age.value)
        assertEquals(7, card.details.effectiveCount)
        fields.forEach { assertEquals("特征$it", card.details.fields().getValue(it).single().value) }
        assertEquals("原文依据", card.base.name.reason)
        assertTrue(card.base.name.ev.isEmpty())
        assertEquals("身份存疑", card.doubts.single().value)
        val longSummary = "人物经历".repeat(100)
        val result = CardExtractionContract.decode(payload.replace("人物综述", longSummary), 1, emptyList())
        assertEquals(longSummary, result.extraction.newCards.single().summary.text)
    }

    @Test fun passerbyHostSuffixIsAddedOnceAndItsAliasesRemainEmpty() {
        val temp = newCard().copy(appearanceEv = listOf(AppearanceEvidence("出场", listOf(1), "侍卫到场")),
            base = newCard().base.copy(name = ExtractionFact("侍卫", "r", emptyList()),
            roleType = ExtractionFact("路人", "r", emptyList()), alias = null))
        val plan = CardPublicationPlanner("book", "source", 2, "hash", "第3章")
            .plan(CardExtraction(newCards = listOf(temp)), emptyMap(), emptyMap(), emptyMap(), 1, "request")
        val document = plan.cards.single().document
        assertEquals("侍卫【第3章】", document.base.name.value)
        assertTrue(document.base.aliases.isEmpty())
        val suffixed = temp.copy(base = temp.base.copy(name = temp.base.name.copy(value = "侍卫【第3章】")))
        val twice = CardPublicationPlanner("book", "source", 2, "hash", "第3章")
            .plan(CardExtraction(newCards = listOf(suffixed)), emptyMap(), emptyMap(), emptyMap(), 1, "request")
        assertEquals("侍卫【第3章】", twice.cards.single().document.base.name.value)
    }


    @Test fun designsAreSoftCleanedAndBorrowingExampleIsExecutable() {
        val sample = CardPrompts.DEFAULT_S1.substringAfter("【完整 JSON 输出示例】")
            .substringAfter("```json").substringBefore("```")
        val rows = (kotlinx.serialization.json.Json.parseToJsonElement(requireNotNull(javaClass.getResourceAsStream("/r2/S1_14片原文.json"))
            .bufferedReader().use { it.readText() }) as JsonObject).getValue("rows") as JsonArray
        // Keep the R2 fixture unchanged for its own replay. Only two full values changed direction in v26.
        val r2 = requireNotNull(javaClass.getResourceAsStream("/r2/S1_完整标准答卷.json"))
            .bufferedReader().use { it.readText() }
        val previous = "\"上古大能(附身张晓梅)\""
        val canonical = "\"张晓梅(上古大能附身)\""
        assertEquals(2, r2.split(previous).size - 1)
        assertFalse(sample.contains(previous))
        assertEquals(kotlinx.serialization.json.Json.parseToJsonElement(r2.replace(previous, canonical)),
            kotlinx.serialization.json.Json.parseToJsonElement(sample))
        val slices = io.legado.app.help.readaloud.cardfirst.ChapterSlicer.slice(List(rows.size) { i ->
            io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph(i, ((rows[i] as JsonArray)[1] as JsonPrimitive).content, 0)
        })
        val cards = CardExtractionContract.decodeChapter(sample, slices, listOf(1, 5, 10, 12).map { id ->
            val name = when(id) { 1 -> "老奶奶"; 5 -> "赵六"; 10 -> "王五"; else -> "孙七" }
            val role = if(id==1) "路人" else "核心"
            val base = CardBase(CardFact(name,"原文"),CardFact(role,"原文"),CardFact(if(id==1)"女" else "男","原文"),CardFact("青年","原文"))
            CardHistoryView("c$id","正式编号_$id",name,role,if(id==1)"女" else "男","青年", emptyList(),CardDocument(base, summary = CardText(name)))
        }).extraction.newCards
        assertEquals(6, cards.size)
        assertEquals("正式编号_10", cards.single { it.base.name.value == "王五(魔化)" }.voiceFrom)
        assertEquals(5, cards.count { !it.portraitDesign.isNullOrBlank() })
        assertNull(cards.single { it.base.name.value == "员工" }.portraitDesign)
        assertEquals(4, cards.count { it.voiceDesign.isNotBlank() })
        for (role in listOf("核心", "特殊", "路人")) for (borrow in listOf(false, true)) {
            val portrait = "甲".repeat(260)
            val extra = ", \"voiceDesign\":\"  清亮 \", \"portraitDesign\":\"$portrait\"" +
                if (borrow) ", \"voiceFrom\":\"正式编号_1\"" else ""
            val c = CardExtractionContract.decode(s1(role = role, optional = extra), 1, listOf("正式编号_1"))
                .extraction.newCards.single()
            assertEquals(if (role == "核心" && !borrow) "清亮" else "", c.voiceDesign)
            assertEquals("甲".repeat(240), c.portraitDesign)
        }
    }

    @Test fun decisionProtocolRejectsAmbiguousBranchAndRequiresDistinguishingLabel() {
        val groups = listOf(S2GroupExpectation("临时编号_1", setOf("正式编号_1")))
        fun decode(letter: String, label: String, target: String = "正式编号_1") = HistoryMatchContract.decode(
            """{"results":[{"tempId":"临时编号_1","decision":"$letter","targetId":"$target","linkedLabel":"$label"}]}""",groups)
        for (bad in listOf("bad", "Cancel", "C还是A", "A或B", "A/B")) assertThrows(CardContractException::class.java) { decode(bad,"林砚(魔化)") }
        for (bad in listOf("", "旧值", "林砚(魔化(幼年))")) assertThrows(CardContractException::class.java) { decode("B",bad) }
        assertNull(decode("A","无用", "正式编号_1").results.single().targetId)
        assertEquals(2,decode("A","无用", "正式编号_1").cleaned)
    }

    @Test fun officialResolverRejectsNegationAndMultipleIdsButKeepsExplicitWrappers() {
        val ids=setOf("正式编号_1","正式编号_2")
        assertNull(CardContractJson.resolveOfficial("不是正式编号_1",ids,emptyMap()))
        assertNull(CardContractJson.resolveOfficial("正式编号_1或正式编号_2",ids,emptyMap()))
        assertEquals("正式编号_1",CardContractJson.resolveOfficial("[正式编号_1]",ids,emptyMap()))
        assertEquals("正式编号_1",CardContractJson.resolveOfficial("正式编号_1（甲）",ids,emptyMap()))
        assertEquals("正式编号_1",CardContractJson.resolveOfficial("正式编号_1",ids,emptyMap()))
    }

    @Test fun nineLinePromptAnswerRequiresSameClosedRosterAndWholeSentenceDirections() {
        val sample = CardPrompts.DEFAULT_S3.lineSequence().single { it.startsWith("{\"lines\":") }
        val roster = (1..3).map { "正式编号_$it" }.toSet()
        val parsed = ClosedScriptContract.decode(sample, 9, roster)
        assertEquals(listOf(null, "正式编号_1", "正式编号_3", null, null, null, null, "正式编号_2", "正式编号_1"),
            parsed.lines.map { it.cardId })
        assertEquals(0, parsed.softEmotion); assertEquals(0, parsed.softInstruction)
        assertEquals(4, parsed.lines.count { it.cardId != null })
        for (line in parsed.lines.filter { it.cardId != null }) {
            assertTrue(line.instruction.codePointCount(0, line.instruction.length) in 1..40)
            assertFalse(line.instruction.any { it in "[]<>" })
        }
        assertThrows(CardContractException::class.java) { ClosedScriptContract.decode(sample, 9, roster - "正式编号_2") }
    }

    @Test fun optionalMatchTypesAreIsolatedButCandidateAndLabelRemainMandatory() {
        val groups = listOf(S2GroupExpectation("临时编号_1", setOf("正式编号_5")))
        fun decode(fields: String) = HistoryMatchContract.decode("""{"results":[{"tempId":"临时编号_1",$fields}]}""", groups)
        val a = decode(""""decision":"A","reason":{},"linkedLabel":[1],"targetId":{}""")
        assertEquals(3, a.cleaned); assertNull(a.results.single().targetId)
        assertEquals("历史比对判定", a.results.single().reason)
        val c = decode(""""decision":"C","targetId":"正式编号_5","linkedLabel":{}""")
        assertEquals(1, c.cleaned); assertEquals("正式编号_5", c.results.single().targetId)
        for (bad in listOf(""""decision":"C","targetId":{}""", """"decision":"B","targetId":"正式编号_5","linkedLabel":{}""")) {
            assertThrows(CardContractException::class.java) { decode(bad) }
        }
    }

    @Test fun contradictingOrNegativeParenthesesDoNotOverrideTheRoster() {
        val roster = mapOf("程小雨" to "正式编号_5", "林溪" to "正式编号_4")
        fun resolve(label: String) = CardContractJson.resolveOfficial("正式编号_5（$label）", roster.values.toSet(), roster)
        assertEquals("正式编号_5", resolve("程小雨"))
        for (bad in listOf("林溪", "不是她", "并非程小雨", "绝非本人", "女主或林溪", "正式编号_4")) assertNull(bad, resolve(bad))
    }

    @Test fun emptyCardArraysAreExplicitAndBadPortraitTypesOnlyCostOneOptionalField() {
        fun read(raw: String) = CardExtractionContract.decode(raw, 1, emptyList())
        for (raw in listOf("{}", """{"lines":{}}""", """{"newCards":null,"revisions":null}""",
            """{"newCards":[],"revisions":{}}""", """{"newCards":[1]}""", """{"newCards":[],"newCards":[]}""")) {
            assertThrows(raw, CardContractException::class.java) { read(raw) }
        }
        for (raw in listOf("""{"newCards":[]}""", """{"revisions":[],"newCards":null}""", """{"newCards":[],"revisions":[]}""")) {
            assertEquals(CardExtraction(), read(raw).extraction)
        }
        for ((raw, drops) in listOf("null" to 0, "\"null\"" to 0, "\"  \"" to 0, "\"无\"" to 0,
            "{}" to 1, "123" to 1, "true" to 1, "[]" to 1)) {
            val result = read(s1(detail = "眉心红痣", optional = ",\"portraitDesign\":$raw"))
            val good = result.extraction.newCards.single()
            assertEquals(raw, drops, result.blankFactsDropped)
            assertNull(raw, good.portraitDesign)
            assertEquals("眉心红痣", good.details.appearance.single().value)
            assertEquals("林砚", good.base.name.value)
        }
    }

    @Test fun mergeUsesSupportedFaceChangeRatherThanLengthAndHonorsLockedClear() {
        val oldText = "细长眉毛，深色短发，鼻梁上有一颗浅痣，双目清亮，左耳后有一道小疤"
        val old = document().copy(portraitDesign = oldText, portraitSource = "模型", voiceDesign = "原声音", voiceSource = "模型")
        fun merge(look: String?, proof: List<Int>, lock: String? = null): CardDocument {
            val person = history(doc = old)
            val fresh = newCard().copy(portraitDesign = look,
                details = ExtractionDetails(appearance = listOf(ExtractionFact("白发", "一夜白头", proof))))
            val decision = MatchDecision(fresh.tempId, "C", person.cardId, reason = "同一人物")
            val constraints = lock?.let { listOf(CardUserConstraint(person.internalId, person.cardId, 0L,
                emptyList(), null, null, false, mapOf("portraitDesign" to it), emptySet())) }.orEmpty()
            return CardPublicationPlanner("book", "source", 1, "hash", "第二章").plan(
                CardExtraction(newCards = listOf(fresh)), mapOf(fresh.tempId to decision),
                mapOf(person.cardId to person), mapOf(person.internalId to person), 2, "r", userConstraints = constraints,
            ).cards.single().document.also { assertEquals("原声音", it.voiceDesign) }
        }
        val proof = listOf(1)
        assertEquals("白发", merge("白发", proof).portraitDesign)
        assertEquals(oldText, merge("白发", emptyList()).portraitDesign)
        for (bad in listOf(null, "资料不足，无法生成", "（注：保留原来的眼睛）", "穿针织衫")) {
            assertEquals(oldText, merge(bad, proof).portraitDesign)
        }
        for (lock in listOf("", "黑发（注：手写原词保留）")) {
            val result = merge("白发", proof, lock)
            assertEquals(lock, result.portraitDesign); assertEquals("手动", result.portraitSource)
        }
        assertTrue(CardDesign.delta(old, old.copy(portraitDesign = "$oldText；；")).isEmpty())
    }
    @Test fun v25CanonicalDigestsAndAttributionRules() {
        fun digest(text: String) = java.security.MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toHexString()
        val first = CardPrompts.DEFAULT_S1
        assertEquals(25991, first.encodeToByteArray().size)
        assertEquals(7850, CardPrompts.DEFAULT_S2.encodeToByteArray().size)
        assertEquals("614cd8195ef1e3e6eb18a254843a777d5776687afe6054b142b67f644fab0939",digest(CardPrompts.DEFAULT_S2))
        assertTrue("李四(伪装张三)" in first)
        val third = CardPrompts.DEFAULT_S3
        assertEquals("fa655a8c7a6190234ff67d66d7cf61f01d40611c915d52a8ae138f9d29c91efb", digest(first))
        assertEquals("50db55e4c978f617f9f32400bf11d432e7a9c205d526202a360a5cb87ed4366a", digest(third))
        assertTrue(first.encodeToByteArray().size * 10 <= 43242 * 7)
        assertTrue("网友热评" in first && "弹幕" in first && "网友A" in first)
        assertTrue("自由间接引语式内心" in third && "第三方客观心理概括" in third)
        assertEquals(14, first.lineSequence().count { it.matches(Regex("""\[\d+] .+""")) })
        assertEquals(9, ClosedScriptContract.decode(third.lineSequence().single { it.startsWith("{\"lines\":") },
            9, (1..3).map { "正式编号_$it" }.toSet()).lines.size)
    }

}
