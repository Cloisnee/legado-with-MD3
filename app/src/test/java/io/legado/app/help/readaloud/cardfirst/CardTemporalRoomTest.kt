package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.domain.model.readaloud.spanOverrideKey
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real publication transactions and controlled network boundaries for temporal card contracts. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CardTemporalRoomTest {
    private fun fact(value: String) = JSONObject().put("value", value).put("reason", "本章依据").put("ev", JSONArray())
    private fun person(f: CardFirstIntegrationFixture, name: String, number: Int = 1): JSONObject =
        JSONObject(f.newCardResponse(name)).getJSONArray("newCards").getJSONObject(0)
            .put("tempId", "临时编号_$number")
    private fun response(vararg people: JSONObject) = JSONObject().put("newCards", JSONArray(people.toList())).toString()
    private fun revisions(vararg changes: JSONObject) = JSONObject().put("revisions", JSONArray(changes.toList())).toString()
    private suspend fun publish(f: CardFirstIntegrationFixture, chapter: Int, raw: String): CardsOutcome {
        f.response = { request -> if (request.getString("model") == "stage1") raw else f.defaultResponse(request) }
        return f.pipeline.ensureCards(f.input(chapter), AiPriority.P3_BACKGROUND)
    }
    private suspend fun ready(f: CardFirstIntegrationFixture, chapter: Int, raw: String) {
        val result = publish(f, chapter, raw)
        assertTrue(result.toString(), result is CardsOutcome.Ready)
    }

    @Test fun revisionWithOnlyIdAndEmptyDeltasKeepFactsButExplicitRemoveDeletesOnlyNamedValue() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val original = person(f, "林砚").put("details", JSONObject().put("ability", JSONArray().put(fact("剑术")).put(fact("医术"))))
            ready(f, 0, response(original))
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_1")))
            val row = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash))
            assertEquals(1, JSONArray(row.cardIdsJson).length())
            ready(f, 2, revisions(JSONObject().put("id", "正式编号_1").put("detailAdds", JSONObject().put("ability", JSONArray()))
                .put("detailRemoves", JSONObject().put("ability", JSONArray()))))
            assertEquals(listOf("剑术", "医术"), f.room.cards.document(f.room.cards.cards(f.bookKey).single())!!.details.ability.map { it.value })
            ready(f, 3, revisions(JSONObject().put("id", "正式编号_1").put("detailRemoves", JSONObject().put("ability", JSONArray().put(fact("剑术"))))))
            assertEquals(listOf("医术"), f.room.cards.document(f.room.cards.cards(f.bookKey).single())!!.details.ability.map { it.value })
        }
    }

    @Test fun oneSidedLinkAndTemporaryRelationPublishAsTwoDistinctCardsWithBidirectionalProjection() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val left = person(f, "张三").put("linkedCards", JSONArray().put(JSONObject().put("id", "临时编号_2")
                .put("label", "幼年面貌").put("reason", "同人不同面貌").put("ev", JSONArray())))
                .put("relations", JSONArray().put(JSONObject().put("targetId", "临时编号_2").put("targetName", "幼年张三")
                    .put("relation", "幼年面貌").put("reason", "本章依据").put("ev", JSONArray())))
            ready(f, 0, response(left, person(f, "幼年张三", 2)))
            val cards = f.room.cards.cards(f.bookKey)
            assertEquals(2, cards.size)
            assertEquals(1, f.room.cards.linksOfBook(f.bookKey).size)
            cards.forEach { assertEquals(1, f.room.cards.linksOfCard(f.bookKey, it.internalId).size) }
            val relation = f.room.cards.document(cards.first())!!.relations.single()
            assertEquals(cards[1].internalId, relation.targetId)
            assertFalse(relation.targetId!!.contains("临时"))
        }
    }

    @Test fun automaticMergeKeepsSpecifiedSurvivorAndOldIdRedirectCanBeUndoneInDependencyOrder() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            ready(f, 0, response(person(f, "林砚"), person(f, "林公子", 2), person(f, "同伴", 3)))
            val originals = f.room.cards.cards(f.bookKey)
            val merge = JSONObject().put("id", "正式编号_2").put("mergeInto", JSONObject().put("id", "正式编号_1")
                .put("reason", "同一人物").put("ev", JSONArray()))
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_1"), merge))
            assertEquals(originals[0].internalId, f.room.cards.resolveInternal(f.bookKey, originals[1].internalId))
            assertEquals("MERGED", f.room.cards.card(originals[1].internalId)?.status)
            assertEquals(2, f.room.cards.cards(f.bookKey).size)
            f.room.builds.deleteChapters(f.bookKey, f.sourceKey, listOf(1), rollbackFrom = 1)
            assertEquals(3, f.room.cards.cards(f.bookKey).size)
            assertEquals("ACTIVE", f.room.cards.card(originals[1].internalId)?.status)
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_1"), merge))
            f.room.cards.mergeCards(f.bookKey, originals[0].internalId, originals[2].internalId, "手动合并")
            assertEquals(originals[2].internalId, f.room.cards.resolveInternal(f.bookKey, originals[1].internalId))
            f.room.cards.unmerge(f.bookKey, originals[0].internalId)
            f.room.cards.unmerge(f.bookKey, originals[1].internalId)
            assertEquals(originals[1].internalId, f.room.cards.resolveInternal(f.bookKey, originals[1].internalId))
            assertEquals(3, f.room.cards.cards(f.bookKey).size)
        }
    }

    @Test fun lockedFieldSurvivesRevisionAndDifferentPersonConstraintPreventsMerge() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            ready(f, 0, response(person(f, "林砚"), person(f, "另一人", 2)))
            val cards = f.room.cards.cards(f.bookKey)
            f.planA.setOverride(f.bookKey, cards[0].internalId, "name", "用户主名", false, true)
            f.room.cards.updateDisplayName(f.bookKey, cards[0].internalId, "用户主名")
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_1").put("baseUpdates", JSONObject().put("name", fact("AI旧名")))))
            assertEquals("用户主名", f.room.cards.card(cards[0].internalId)?.displayName)
            f.planA.setOverride(f.bookKey, cards[0].internalId, "cannotMerge", "正式编号_2", false, true)
            val result = publish(f, 2, revisions(JSONObject().put("id", "正式编号_1").put("mergeInto",
                JSONObject().put("id", "正式编号_2").put("reason", "AI误合").put("ev", JSONArray()))))
            assertTrue(result.toString(), result is CardsOutcome.Failed)
            assertTrue(f.db.characterCardDao.redirectsOfBook(f.bookKey).isEmpty())
            assertEquals(2, f.room.cards.cards(f.bookKey).size)
            assertEquals("用户主名", f.room.cards.card(cards[0].internalId)?.displayName)
        }
    }

    @Test fun twoTemporaryCardsMatchingOneHistoryCardDeduplicateRosterAndRewriteRelationsWithoutSelfLinks() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            ready(f, 0, response(person(f, "林砚")))
            val identity = f.room.cards.cards(f.bookKey).single().internalId
            f.config.save(f.config.load().copy(coreHistoryChapters = 0))
            val left = person(f, "林公子").put("linkedCards", JSONArray().put(JSONObject().put("id", "临时编号_2")
                .put("label", "另一称呼").put("reason", "可能同人").put("ev", JSONArray())))
            ready(f, 1, response(left, person(f, "小林", 2)))
            assertEquals(1, f.room.cards.cards(f.bookKey).size)
            val row = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash))
            assertEquals(listOf(identity), JSONArray(row.cardIdsJson).let { array -> (0 until array.length()).map { array.getString(it) } })
            val maps = JSONObject(row.tempMapJson)
            assertEquals(identity, maps.getJSONObject("临时编号_1").getString("internalId"))
            assertEquals(identity, maps.getJSONObject("临时编号_2").getString("internalId"))
            assertTrue(f.room.cards.linksOfBook(f.bookKey).isEmpty())
        }
    }

    @Test fun publishedCardNumbersSurviveTailRollbackDeletionAndAssetRoundTrip() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            ready(f, 0, response(person(f, "常驻人物")))
            ready(f, 1, response(person(f, "后来人物")))
            assertEquals(listOf(1, 2), f.room.cards.allCards(f.bookKey).map { it.cardNumber })
            f.room.builds.deleteChapters(f.bookKey, f.sourceKey, listOf(1), rollbackFrom = 1)
            assertEquals(3, f.room.chapters.nextCardNumber(f.bookKey))
            val manual = f.room.cards.createCard(f.bookKey, "手动拆出", "核心", "男", "青年", 0, emptyList())
            assertEquals(3, manual.cardNumber)
            f.room.cards.deleteCard(f.bookKey, manual.internalId)
            assertEquals(4, f.room.chapters.nextCardNumber(f.bookKey))
            val exported = java.io.ByteArrayOutputStream()
            f.maintenance.exportBooksJson(listOf(f.bookKey), exported)
            assertTrue(f.maintenance.deleteBook(f.bookKey, "编号回归"))
            assertTrue(f.maintenance.importBooksJson(exported.toByteArray().inputStream()).first)
            assertEquals(4, f.room.chapters.nextCardNumber(f.bookKey))
            val created = f.room.cards.createCard(f.bookKey, "新来人物", "核心", "女", "青年", 0, emptyList())
            assertEquals("正式编号_4", created.cardId)
        }
    }

    @Test fun mergeProjectsHistoricalRelationsAndLinksWithoutLosingOtherPeopleOrUndoOrigins() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            fun relation(id: String, name: String, word: String) = JSONObject().put("targetId", id)
                .put("targetName", name).put("relation", word).put("reason", "原文关系").put("ev", JSONArray())
            val source = person(f, "旧称", 2).put("relations", JSONArray().put(relation("临时编号_3", "同伴", "朋友")))
                .put("linkedCards", JSONArray().put(JSONObject().put("id", "临时编号_3")
                    .put("label", "关联面貌").put("reason", "同章关联").put("ev", JSONArray())))
            val observer = person(f, "旁观者", 4).put("relations", JSONArray()
                .put(relation("临时编号_1", "林砚", "认识"))
                .put(relation("临时编号_2", "旧称", "认识")))
            ready(f, 0, response(person(f, "林砚"), source, person(f, "同伴", 3), observer))
            val original = f.room.cards.allCards(f.bookKey)
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_2").put("mergeInto",
                JSONObject().put("id", "正式编号_1").put("reason", "同一个人").put("ev", JSONArray()))))
            val targetId = original[0].internalId
            val sourceId = original[1].internalId
            val friendId = original[2].internalId
            val observerDoc = f.room.cards.document(requireNotNull(f.room.cards.card(original[3].internalId)))!!
            assertEquals(listOf(targetId), observerDoc.relations.map { it.targetId })
            val targetDoc = f.room.cards.document(requireNotNull(f.room.cards.card(targetId)))!!
            assertTrue(targetDoc.relations.any { it.targetId == friendId && it.relation == "朋友" })
            assertEquals(1, f.room.cards.linksOfCard(f.bookKey, targetId).size)
            assertEquals(1, f.room.cards.linksOfCard(f.bookKey, friendId).size)
            assertEquals(setOf(targetId, friendId), f.room.cards.linksOfBook(f.bookKey).single().let { setOf(it.lowCardId, it.highCardId) })
            val roster = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash))
            assertEquals(listOf(targetId), JSONArray(roster.cardIdsJson).let { array -> (0 until array.length()).map { array.getString(it) } })
            f.room.cards.unmerge(f.bookKey, sourceId)
            assertEquals(setOf(sourceId, friendId), f.room.cards.linksOfBook(f.bookKey).single().let { setOf(it.lowCardId, it.highCardId) })
            assertEquals(2, f.room.cards.document(requireNotNull(f.room.cards.card(original[3].internalId)))!!.relations.size)
        }
    }

    @Test fun historyAppearancesResolveMergedIdsOncePerChapterAndMissingRosterUsesPastLastChapter() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            ready(f, 0, response(person(f, "林砚"), person(f, "林公子", 2)))
            val originals = f.room.cards.cards(f.bookKey)
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_2")))
            f.room.cards.mergeCards(f.bookKey, originals[1].internalId, originals[0].internalId, "同人归并")
            val neverRostered = f.room.cards.createCard(f.bookKey, "手动人物", "核心", "男", "青年", 1, emptyList())
            val futureHead = neverRostered.copy(internalId = "future-head", cardNumber = 4, cardId = "正式编号_4", lastChapter = 5, currentChapter = 0)
            f.db.characterCardDao.upsertCard(futureHead)
            val corpus = f.room.cards.historyCorpus(f.bookKey, 2)
            val merged = corpus.single { it.internalId == originals[0].internalId }
            assertEquals(1, merged.lastAppearanceChapter)
            assertEquals(2, merged.appearanceCount)
            assertFalse(corpus.any { it.internalId == originals[1].internalId })
            assertEquals(1, corpus.single { it.internalId == neverRostered.internalId }.lastAppearanceChapter)
            assertEquals(-1, corpus.single { it.internalId == futureHead.internalId }.lastAppearanceChapter)
        }
    }
    @Test fun voiceCopySelfReferenceAndTwoCardCyclesRejectBeforeAnyPublication() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val self = response(person(f, "甲").put("voiceFrom", "临时编号_1"))
            assertThrows(CardContractException::class.java) { CardExtractionContract.decode(self, 2, emptyList()) }
            val cycle = response(person(f, "甲").put("voiceFrom", "临时编号_2"), person(f, "乙", 2).put("voiceFrom", "临时编号_1"))
            assertThrows(CardContractException::class.java) { CardExtractionContract.decode(cycle, 2, emptyList()) }
            assertTrue(f.room.cards.cards(f.bookKey).isEmpty())
            assertTrue(f.room.chapters.chapterCardsOfBook(f.bookKey).isEmpty())
        }
    }

    @Test fun scriptOnlyReanalysisRunsOnlyS3AndAtomicallyReplacesRows() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val card = f.room.cards.cards(f.bookKey).single()
            val roster = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 0, f.input().contentHash))
            val before = f.requests.count { it.getString("model") == "stage1" }
            f.response = { request -> if (request.getString("model") == "stage3") narrator(f, request) else f.defaultResponse(request) }
            val generation = f.room.chapters.invalidateInFlight(f.bookKey)
            val result = f.pipeline.ensureScript(f.input().copy(generation = generation, rebuildScript = true), AiPriority.P0_CURRENT)
            assertTrue(result.toString(), result is ScriptOutcome.Ready)
            assertEquals(before, f.requests.count { it.getString("model") == "stage1" })
            assertEquals(2, f.requests.count { it.getString("model") == "stage3" })
            assertEquals(roster.cardBuildId, f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 0, f.input().contentHash)?.cardBuildId)
            assertEquals(card.internalId, f.room.cards.cards(f.bookKey).single().internalId)
            assertTrue(f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0).all { it.characterId == null })
        }
    }

    @Test fun cardReanalysisFailurePreservesPlayableVersionAndSuccessReusesIdWhileInvalidatingFuture() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_1")))
            val original = f.room.cards.cards(f.bookKey).single()
            val segments = f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0)
            val voice = f.room.cards.voice(original.internalId)
            f.status = { if (it.getString("model") == "stage1") 401 else 200 }
            val firstGeneration = f.room.chapters.invalidateInFlight(f.bookKey)
            assertTrue(f.pipeline.ensureCards(f.input().copy(generation = firstGeneration, rebuildCards = true), AiPriority.P0_CURRENT) is CardsOutcome.WaitingForModel)
            assertEquals("SCRIPT_READY", f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.state)
            assertEquals(segments, f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0))
            assertEquals("CARDS_READY", f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash)?.status)
            f.status = { 200 }
            f.response = { request -> if (request.getString("model") == "stage1") f.newCardResponse("林砚重建") else f.defaultResponse(request) }
            val generation = f.room.chapters.invalidateInFlight(f.bookKey)
            val result = f.pipeline.ensureCards(f.input().copy(generation = generation, rebuildCards = true), AiPriority.P0_CURRENT)
            assertTrue(result.toString(), result is CardsOutcome.Ready)
            val replacement = f.room.cards.cards(f.bookKey).single()
            assertEquals(original.internalId, replacement.internalId)
            assertEquals(original.cardId, replacement.cardId)
            assertEquals("林砚重建", replacement.displayName)
            assertEquals(voice, f.room.cards.voice(original.internalId))
            assertEquals("STALE", f.room.chapters.publishedRow(f.bookKey, f.sourceKey, 1, f.input(1).contentHash)?.status)
            assertEquals("STALE", f.room.chapters.build(f.bookKey, f.sourceKey, 1)?.state)
            assertNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash))
            assertTrue(f.room.cards.currentVersionsAt(f.bookKey, 1).isEmpty())
            assertEquals(0, replacement.currentChapter)
        }
    }

    @Test fun inFlightCardRebuildCannotOverwriteUserEditOnItsOwnFirstChapter() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val original = f.room.cards.cards(f.bookKey).single()
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.response = { request ->
                if (request.getString("model") == "stage1") {
                    arrived.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    f.newCardResponse("迟到AI旧名")
                } else f.defaultResponse(request)
            }
            val generation = f.room.chapters.invalidateInFlight(f.bookKey)
            val owner = async(Dispatchers.IO) { f.pipeline.ensureCards(f.input().copy(generation = generation, rebuildCards = true), AiPriority.P0_CURRENT) }
            assertTrue(withContext(Dispatchers.IO) { arrived.await(8, TimeUnit.SECONDS) })
            try {
                f.planA.setOverride(f.bookKey, original.internalId, "name", "用户最新名", false, true)
                f.room.cards.updateDisplayName(f.bookKey, original.internalId, "用户最新名")
            } finally { release.countDown() }
            assertEquals(CardsOutcome.Stale, withTimeout(15_000) { owner.await() })
            assertEquals("用户最新名", f.room.cards.card(original.internalId)?.displayName)
            assertEquals("SCRIPT_READY", f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.state)
        }
    }

    @Test fun manualSplitAssignsChosenRealSegmentsAndUnmergeRestoresOriginalIdentity() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val original = f.room.cards.cards(f.bookKey).single()
            val chosen = f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0).first { it.characterId == original.internalId }
            val created = f.room.cards.createCard(f.bookKey, "拆出人物", "核心", "男", "青年", 0, emptyList())
            f.room.builds.assignSegments(f.bookKey, 0, listOf(chosen.id), created.internalId, created.displayName)
            f.room.builds.saveOverride(f.bookKey, 0, chosen.paragraphIndex, spanOverrideKey(chosen.text, chosen.start, chosen.end), created.internalId, false)
            f.room.chapters.attachManualCardToChapters(f.bookKey, f.sourceKey, setOf(0), created.internalId)
            assertEquals(created.internalId, f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0).first { it.id == chosen.id }.characterId)
            assertTrue(created.internalId in f.room.builds.chapterCardIds(f.bookKey, f.sourceKey, 0))
            assertNotNull(f.room.cards.versionAt(f.bookKey, created.internalId, 0))
            f.room.cards.mergeCards(f.bookKey, created.internalId, original.internalId, "手动合并")
            assertEquals(original.internalId, f.room.cards.resolveInternal(f.bookKey, created.internalId))
            f.room.cards.unmerge(f.bookKey, created.internalId)
            assertEquals(created.internalId, f.room.cards.resolveInternal(f.bookKey, created.internalId))
            assertEquals(created.internalId, f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0).first { it.id == chosen.id }.characterId)
        }
    }

    @Test fun legalClosedIdIsAcceptedWithoutSemanticRepairAndNarratorMergeKeepsEverySliceNumber() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val input = f.input(text = "无名人低语。风吹过山间。月色照着石阶。")
            assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            assertEquals(1, f.room.cards.cards(f.bookKey).size)
            assertEquals(2, f.requests.size)
            f.response = { request -> if (request.getString("model") == "stage3") narrator(f, request) else f.defaultResponse(request) }
            val generation = f.room.chapters.invalidateInFlight(f.bookKey)
            assertTrue(f.pipeline.ensureScript(input.copy(generation = generation, rebuildScript = true), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val rows = f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0)
            assertEquals(1, rows.size)
            assertNull(rows.single().characterId)
            assertEquals(ChapterSlicer.slice(input.paragraphs).map { it.sliceNo }, JSONArray(rows.single().sliceNosJson).let { array -> (0 until array.length()).map { array.getInt(it) } })
            assertEquals(1, f.room.cards.cards(f.bookKey).size)
            assertEquals(3, f.requests.size)
        }
    }

    private fun narrator(f: CardFirstIntegrationFixture, request: JSONObject): String = JSONObject().put("lines", JSONObject().apply {
        for (number in 1..f.user(request).getInt("sliceCount")) put(number.toString(), JSONArray().put("旁白"))
    }).toString()
}
