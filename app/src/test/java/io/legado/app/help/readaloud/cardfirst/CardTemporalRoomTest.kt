package io.legado.app.help.readaloud.cardfirst

import io.legado.app.support.importBooksZip
import android.app.Application
import io.legado.app.domain.model.readaloud.spanOverrideKey
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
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
    private fun seen(id: String, name: String) = JSONObject().put("id", id).put("appearanceEv", JSONArray()
        .put(JSONObject().put("kind", "出场").put("slices", JSONArray().put(1)).put("reason", "$name 在本章出现")))
    private fun revisions(vararg changes: JSONObject) = JSONObject().put("revisions", JSONArray(changes.toList())).toString()
    private suspend fun publish(f: CardFirstIntegrationFixture, chapter: Int, raw: String, text: String = "林砚说道：“你好。”"): CardsOutcome {
        f.response = { request -> if (request.getString("model") == "stage1") raw else f.defaultResponse(request) }
        return f.pipeline.ensureCards(f.input(chapter, text), AiPriority.P3_BACKGROUND)
    }
    private suspend fun ready(f: CardFirstIntegrationFixture, chapter: Int, raw: String, text: String = "林砚说道：“你好。”") {
        val result = publish(f, chapter, raw, text)
        assertTrue(result.toString(), result is CardsOutcome.Ready)
    }

    @Test fun releasingAliasIsAtomicAndCannotAllocateTwice() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cards = f.room.cards
            val owner = cards.createCard(f.bookKey, "林砚", "核心", "女", "少年", 4, listOf("阿砚", "秦音"))
            cards.createCard(f.bookKey, "秦音", "核心", "男", "青年", 4, emptyList())
            val duplicate = runCatching { cards.releaseAliasAsCard(f.bookKey, owner.internalId, "秦音") }
            assertEquals("已有同名人物卡", duplicate.exceptionOrNull()?.message)
            assertEquals(owner, cards.card(owner.internalId))
            assertTrue(f.planA.overrides(f.bookKey, owner.internalId).isEmpty())
            val child = withTimeout(10_000) { cards.releaseAliasAsCard(f.bookKey, owner.internalId, "阿砚") }
            assertEquals("阿砚", child.displayName)
            assertEquals(3, child.cardNumber)
            assertEquals(owner.roleType, child.roleType)
            assertEquals(owner.gender, child.gender)
            assertEquals(owner.ageBand, child.ageBand)
            assertEquals(owner.firstChapter, child.firstChapter)
            val current = requireNotNull(cards.card(owner.internalId))
            assertEquals(listOf("秦音"), requireNotNull(cards.decode(current.cardDocumentJson)).base.aliases.map { it.value })
            val repeated = runCatching { cards.releaseAliasAsCard(f.bookKey, owner.internalId, "阿砚") }
            assertEquals("该别名已不存在", repeated.exceptionOrNull()?.message)
            assertEquals(3, cards.cards(f.bookKey).size)
            assertEquals(1, f.db.raPlanADao.eventsForActor(f.bookKey, owner.internalId).count { it.op == "SPLIT" })
        }
    }

    @Test fun aliasTombstoneAndUnlockedAgeEditAreProjectedToS1AndSurvivePublication() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val initial = person(f, "林砚").also { card ->
                card.getJSONObject("base").put("age", fact("少年")).put("alias", fact("小胖"))
            }
            ready(f, 0, response(initial))
            val card = f.room.cards.cards(f.bookKey).single()
            val firstVersion = requireNotNull(f.room.cards.versionAt(f.bookKey, card.internalId, 0))
            f.db.characterCardDao.upsertVersion(firstVersion.copy(createdAt = 1L))
            val aliasKey = "alias:${io.legado.app.domain.model.readaloud.cards.CardAliasProjection.normalize("小胖")}"
            f.planA.applyUserOverride(f.bookKey, card.internalId, aliasKey, "小胖", deleted = true, locked = true) {
                f.room.cards.removeAlias(f.bookKey, card.internalId, "小胖")
            }
            f.planA.applyUserOverride(f.bookKey, card.internalId, "age", "青年", deleted = false, locked = false) {
                f.room.cards.updateBase(f.bookKey, card.internalId, ageBand = "青年")
            }
            val resurrect = revisions(seen(card.cardId, "林砚").put("baseUpdates", JSONObject()
                .put("addAliases", JSONArray().put(fact("小胖")))))
            ready(f, 1, resurrect)
            val historyRequest = f.requests.last { it.getString("model") == "stage1" }
            val historyCard = f.user(historyRequest).getJSONArray("historyCards").getJSONObject(0)
            assertEquals("青年", historyCard.getJSONObject("base").getString("age"))
            assertFalse(historyCard.toString().contains("小胖"))
            val current = requireNotNull(f.room.cards.document(f.room.cards.card(card.internalId)!!))
            val version = requireNotNull(f.room.cards.versionAt(f.bookKey, card.internalId, 1))
            assertEquals("青年", current.base.age.value)
            assertFalse(current.base.aliases.any { it.value == "小胖" })
            assertFalse(version.cardDocumentJson.contains("小胖"))

            f.planA.applyUserOverride(f.bookKey, card.internalId, aliasKey, "小胖", deleted = false, locked = true) {
                f.room.cards.addAlias(f.bookKey, card.internalId, "小胖")
            }
            val tryRemove = revisions(seen(card.cardId, "林砚")
                .put("baseUpdates", JSONObject().put("age", fact("中年").put("ev", JSONArray().put(1))).put("removeAliases", JSONArray().put(fact("小胖")))))
            ready(f, 2, tryRemove, "林砚步入中年。")
            val nextHistory = f.requests.last { it.getString("model") == "stage1" }
            assertTrue(f.user(nextHistory).getJSONArray("historyCards").getJSONObject(0).toString().contains("小胖"))
            val restored = requireNotNull(f.room.cards.document(f.room.cards.card(card.internalId)!!))
            val version2 = requireNotNull(f.room.cards.versionAt(f.bookKey, card.internalId, 2))
            assertEquals("中年", restored.base.age.value)
            assertTrue(restored.base.aliases.any { it.value == "小胖" })
            assertTrue(version2.cardDocumentJson.contains("小胖"))
        }
    }

    @Test fun detailAndDoubtUpdatesMergeEvidenceReplaceReasonAndRemoveWithoutValue() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val five = "任星宜出门。任星宜是上班族且疑似兼职。风吹过。大门开了。任星宜做互联网策划并确认兼职。"
            val eight = "任星宜是自由插画师。任星宜兼职画插画。下雨了。天很冷。她回到家。任星宜说画插画就是自由插画师的工作。窗开了。任星宜不再做互联网策划而是自由插画师并确认自己已有兼职工作旧疑点经原文澄清。"
            val initial = person(f, "任星宜").also { card ->
                card.put("details", JSONObject().put("identity", JSONArray().put(fact("上班族").put("ev", JSONArray().put(2)))))
                card.put("doubts", JSONArray().put(fact("疑似兼职").put("ev", JSONArray().put(2))))
            }
            ready(f, 0, response(initial), five)
            val card = f.room.cards.cards(f.bookKey).single()
            val update = JSONObject().put("id", card.cardId)
                .put("detailUpdates", JSONObject().put("identity", JSONArray().put(JSONObject()
                    .put("action", "update").put("target", "上班族").put("value", "互联网策划")
                    .put("reason", "最新综合理由").put("ev", JSONArray().put(5)))))
                .put("doubtUpdates", JSONArray().put(JSONObject().put("action", "update").put("target", "疑似兼职")
                    .put("value", "确认兼职").put("reason", "最新疑点理由").put("ev", JSONArray().put(5))))
            ready(f, 1, revisions(update), five)
            val updated = requireNotNull(f.room.cards.document(f.room.cards.card(card.internalId)!!))
            assertEquals(1, updated.details.identity.size)
            assertEquals("互联网策划", updated.details.identity.single().value)
            assertEquals("最新综合理由", updated.details.identity.single().reason)
            assertEquals(setOf(0, 1), updated.details.identity.single().refs.map { it.chapterIndex }.toSet())
            assertEquals(setOf(2, 5), updated.details.identity.single().refs.map { it.sliceNo }.toSet())
            assertEquals("确认兼职", updated.doubts.single().value)
            assertEquals("最新疑点理由", updated.doubts.single().reason)
            assertEquals(setOf(0, 1), updated.doubts.single().refs.map { it.chapterIndex }.toSet())
            val correction = JSONObject().put("id", card.cardId)
                .put("detailUpdates", JSONObject().put("identity", JSONArray()
                    .put(JSONObject().put("action", "remove").put("target", "互联网策划").put("reason", "任星宜明确说不再做互联网策划").put("ev", JSONArray().put(8)))
                    .put(JSONObject().put("action", "add").put("value", "自由插画师").put("reason", "新职业已确认").put("ev", JSONArray().put(8)))))
                .put("doubtUpdates", JSONArray().put(JSONObject().put("action", "remove").put("target", "确认兼职")
                    .put("reason", "任星宜已有兼职工作，之前关于确认兼职的疑点经原文澄清").put("ev", JSONArray().put(8))))
            ready(f, 2, revisions(correction), eight)
            val corrected = requireNotNull(f.room.cards.document(f.room.cards.card(card.internalId)!!))
            assertEquals(listOf("自由插画师"), corrected.details.identity.map { it.value })
            assertEquals(listOf(2), corrected.details.identity.single().refs.map { it.chapterIndex }.distinct())
            assertEquals(listOf(8), corrected.details.identity.single().refs.map { it.sliceNo }.distinct())
            assertTrue(corrected.doubts.isEmpty())
            val duplicate = JSONObject().put("id", card.cardId).put("detailUpdates", JSONObject()
                .put("identity", JSONArray().put(JSONObject().put("action", "add").put("value", "自由插画师")
                    .put("reason", "同词补充证据").put("ev", JSONArray().put(1)))))
            ready(f, 3, revisions(duplicate), eight)
            val deduped = requireNotNull(f.room.cards.document(f.room.cards.card(card.internalId)!!))
            assertEquals(1, deduped.details.identity.size)
            assertEquals("同词补充证据", deduped.details.identity.single().reason)
            assertEquals(setOf(2, 3), deduped.details.identity.single().refs.map { it.chapterIndex }.toSet())
            val sibling = JSONObject().put("id", card.cardId).put("detailUpdates", JSONObject()
                .put("identity", JSONArray().put(JSONObject().put("action", "add").put("value", "插画师")
                    .put("reason", "新增兼职").put("ev", JSONArray().put(6)))))
            ready(f, 4, revisions(sibling), eight)
            val collision = JSONObject().put("id", card.cardId).put("detailUpdates", JSONObject()
                .put("identity", JSONArray().put(JSONObject().put("action", "update")
                    .put("target", "自由插画师").put("value", "插画师")
                    .put("reason", "近义词合并").put("ev", JSONArray().put(6)))))
            ready(f, 5, revisions(collision), eight)
            val mergedIdentity = requireNotNull(f.room.cards.document(f.room.cards.card(card.internalId)!!))
            assertEquals(listOf("插画师"), mergedIdentity.details.identity.map { it.value })
            assertEquals("近义词合并", mergedIdentity.details.identity.single().reason)
            assertEquals(setOf(2, 3, 4, 5), mergedIdentity.details.identity.single().refs.map { it.chapterIndex }.toSet())
            val refs = mergedIdentity.details.identity.single().refs
            assertEquals(refs.size, refs.distinct().size)
        }
    }

    @Test fun linkedSameNameDifferentAgeGetsRetiredBracketAndHonorsLockedName() = runBlocking {
        suspend fun case(nameLocked: Boolean) {
            CardFirstIntegrationFixture().use { f ->
                val first = person(f, "叶濯").also { it.getJSONObject("base").put("age", fact("少年")) }
                ready(f, 0, response(first), "少年叶濯抬头。")
                val old = f.room.cards.cards(f.bookKey).single()
                if (nameLocked) f.planA.setOverride(f.bookKey, old.internalId, "name", "叶濯", false, true)
                val next = person(f, "叶濯").also { card ->
                    card.getJSONObject("base").put("age", fact("青年").put("ev", JSONArray().put(1)))
                    card.getJSONArray("appearanceEv").getJSONObject(0)
                        .put("reason", "少年叶濯已长成青年叶濯并回到故乡")
                    card.put("linkedCards", JSONArray().put(JSONObject().put("id", old.cardId).put("label", "叶濯")
                        .put("reason", "同一人物成长为新阶段").put("ev", JSONArray().put(1))))
                }
                f.response = { request ->
                    when (request.getString("model")) {
                        "stage1" -> response(next)
                        "stage2" -> {
                            val user = f.user(request)
                            JSONObject().put("results", JSONArray((0 until user.getJSONArray("groups").length()).map { i ->
                                val group = user.getJSONArray("groups").getJSONObject(i)
                                JSONObject().put("tempId", group.getString("tempId")).put("decision", "A")
                                    .put("targetId", JSONObject.NULL).put("reason", "年龄阶段新卡")
                            })).toString()
                        }
                        else -> f.defaultResponse(request)
                    }
                }
                val result = f.pipeline.ensureCards(f.input(1,"少年叶濯已长成青年叶濯并回到故乡。"), AiPriority.P3_BACKGROUND)
                assertTrue(result.toString(), result is CardsOutcome.Ready)
                val cards = f.room.cards.cards(f.bookKey)
                assertEquals(2, cards.size)
                val oldDoc = requireNotNull(f.room.cards.document(cards.single { it.internalId == old.internalId }))
                val newDoc = requireNotNull(f.room.cards.document(cards.single { it.internalId != old.internalId }))
                assertEquals(if (nameLocked) "叶濯" else "叶濯(少年)", oldDoc.base.name.value)
                assertEquals(if (nameLocked) "叶濯(青年)" else "叶濯", newDoc.base.name.value)
                assertEquals("青年", newDoc.base.age.value)
                assertEquals(1, f.room.cards.linksOfBook(f.bookKey).size)
            }
        }
        case(false)
        case(true)
    }

    @Test fun linkedBracketedNamesAreNotModifiedBySameNameFallback() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val first = person(f, "叶濯").also { it.getJSONObject("base").put("age", fact("少年")) }
            ready(f, 0, response(first), "少年叶濯抬头。")
            val old = f.room.cards.cards(f.bookKey).single()
            val next = person(f, "叶濯(老年幻象)").also { card ->
                card.getJSONObject("base").put("age", fact("老年"))
                card.put("linkedCards", JSONArray().put(JSONObject().put("id", old.cardId).put("label", "叶濯")
                    .put("reason", "同一人物叶濯在老年幻象中归来").put("ev", JSONArray().put(1))))
            }
            f.response = { request ->
                when (request.getString("model")) {
                    "stage1" -> response(next)
                    "stage2" -> {
                        val user = f.user(request)
                        JSONObject().put("results", JSONArray((0 until user.getJSONArray("groups").length()).map { i ->
                            val group = user.getJSONArray("groups").getJSONObject(i)
                            JSONObject().put("tempId", group.getString("tempId")).put("decision", "A")
                                .put("targetId", JSONObject.NULL).put("reason", "显式带括号副卡")
                        })).toString()
                    }
                    else -> f.defaultResponse(request)
                }
            }
            val result = f.pipeline.ensureCards(f.input(1,"叶濯(老年幻象)回来了。"), AiPriority.P3_BACKGROUND)
            assertTrue(result.toString(), result is CardsOutcome.Ready)
            val cards = f.room.cards.cards(f.bookKey)
            assertEquals(2, cards.size)
            val oldDoc = requireNotNull(f.room.cards.document(cards.single { it.internalId == old.internalId }))
            val newDoc = requireNotNull(f.room.cards.document(cards.single { it.internalId != old.internalId }))
            assertEquals("叶濯", oldDoc.base.name.value)
            assertEquals("叶濯(老年幻象)", newDoc.base.name.value)
            assertEquals(1, f.room.cards.linksOfBook(f.bookKey).size)
        }
    }

    @Test fun revisionWithOnlyIdAndEmptyDeltasKeepFactsButExplicitRemoveDeletesOnlyNamedValue() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val original = person(f, "林砚").put("details", JSONObject().put("ability", JSONArray()
                .put(fact("剑术").put("ev", JSONArray().put(1)))
                .put(fact("医术").put("ev", JSONArray().put(1)))))
            ready(f, 0, response(original), "林砚精通剑术和医术。")
            ready(f, 1, revisions(JSONObject().put("id", "正式编号_1")))
            val row = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash))
            assertEquals(0, JSONArray(row.cardIdsJson).length())
            assertTrue(f.room.cards.currentVersionsAt(f.bookKey,1).isEmpty())
            assertEquals(listOf("剑术", "医术"), f.room.cards.document(f.room.cards.cards(f.bookKey).single())!!.details.ability.map { it.value })
            ready(f, 2, revisions(seen("正式编号_1", "林砚").put("detailUpdates", JSONObject()
                .put("ability", JSONArray().put(JSONObject().put("action", "add").put("value", "医术")
                    .put("reason", "新增医术事实").put("ev", JSONArray()))))))
            assertEquals(listOf("剑术", "医术"), f.room.cards.document(f.room.cards.cards(f.bookKey).single())!!.details.ability.map { it.value })
            val unsupportedRemove = revisions(seen("正式编号_1", "林砚").put("detailUpdates", JSONObject()
                .put("ability", JSONArray().put(JSONObject().put("action", "remove").put("target", "剑术")
                    .put("reason", "林砚明确说明自己从未练过剑术").put("ev", JSONArray().put(1))))))
            ready(f, 3, unsupportedRemove, "林砚练习剑术，手中长剑挥出一道寒光。")
            assertEquals(listOf("剑术", "医术"), f.room.cards.document(f.room.cards.cards(f.bookKey).single())!!.details.ability.map { it.value })
            val removeSword = revisions(seen("正式编号_1", "林砚").put("detailUpdates", JSONObject()
                .put("ability", JSONArray().put(JSONObject().put("action", "remove").put("target", "剑术")
                    .put("reason", "林砚明确说明自己从未练过剑术").put("ev", JSONArray().put(1))))))
            ready(f, 4, removeSword, "林砚明确说自己从未练过剑术。")
            assertEquals(listOf("医术"), f.room.cards.document(f.room.cards.cards(f.bookKey).single())!!.details.ability.map { it.value })
        }
    }

    @Test fun oneSidedLinkAndTemporaryRelationPublishAsTwoDistinctCardsWithBidirectionalProjection() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val left = person(f, "张三").put("linkedCards", JSONArray().put(JSONObject().put("id", "临时编号_2")
                .put("label", "幼年面貌").put("reason", "张三与幼年张三是同一身体的不同面貌").put("ev", JSONArray().put(1))))
                .put("relations", JSONArray().put(JSONObject().put("targetId", "临时编号_2").put("targetName", "幼年张三")
                    .put("relation", "幼年面貌").put("reason", "张三认出幼年张三是自己幼年时的面貌").put("ev", JSONArray().put(1))))
            ready(f, 0, response(left, person(f, "幼年张三", 2)), "张三看见幼年张三认出那是自己幼年面貌。")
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
            ready(f, 0, response(person(f, "林砚"), person(f, "林公子", 2), person(f, "同伴", 3)), "林砚和林公子向同伴走去。")
            val originals = f.room.cards.cards(f.bookKey)
            val merge = seen("正式编号_2", "林公子").put("mergeInto", JSONObject().put("id", "正式编号_1")
                .put("reason", "同一人物").put("ev", JSONArray().put(1)))
            ready(f, 1, revisions(seen("正式编号_1", "林砚"), merge), "林砚便是林公子。")
            assertEquals(originals[0].internalId, f.room.cards.resolveInternal(f.bookKey, originals[1].internalId))
            assertEquals("MERGED", f.room.cards.card(originals[1].internalId)?.status)
            assertEquals(2, f.room.cards.cards(f.bookKey).size)
            f.room.builds.deleteChapters(f.bookKey, f.sourceKey, listOf(1), rollbackFrom = 1)
            assertEquals(3, f.room.cards.cards(f.bookKey).size)
            assertEquals("ACTIVE", f.room.cards.card(originals[1].internalId)?.status)
            ready(f, 1, revisions(seen("正式编号_1", "林砚"), merge), "林砚便是林公子。")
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
            ready(f, 0, response(person(f, "林砚"), person(f, "另一人", 2)), "林砚和另一人并肩走来。")
            val cards = f.room.cards.cards(f.bookKey)
            f.planA.setOverride(f.bookKey, cards[0].internalId, "name", "用户主名", false, true)
            f.room.cards.updateDisplayName(f.bookKey, cards[0].internalId, "用户主名")
            ready(f, 1, revisions(seen("正式编号_1", "用户主名").put("baseUpdates", JSONObject().put("name", fact("AI旧名").put("ev", JSONArray().put(1))))), "用户主名又叫AI旧名。")
            assertEquals("用户主名", f.room.cards.card(cards[0].internalId)?.displayName)
            f.planA.setOverride(f.bookKey, cards[0].internalId, "cannotMerge", "正式编号_2", false, true)
            val result = publish(f, 2, revisions(seen("正式编号_1", "用户主名").put("mergeInto",
                JSONObject().put("id", "正式编号_2").put("reason", "自述本名表明是同一人").put("ev", JSONArray().put(1)))), "用户主名自述本名就是另一人。")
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
            val left = person(f, "林公子").put("doubts", JSONArray().put(fact("是否为旧称").put("ev", JSONArray().put(1)))).put("linkedCards", JSONArray().put(JSONObject().put("id", "临时编号_2")
                .put("label", "小林").put("reason", "林公子也叫小林，疑为同一人物").put("ev", JSONArray().put(1))))
            val body = "林公子也叫小林但不知是否为旧称。"
            ready(f, 1, response(left, person(f, "小林", 2).put("doubts", JSONArray().put(fact("是否为旧称").put("ev", JSONArray().put(1))))), body)
            assertEquals(1, f.room.cards.cards(f.bookKey).size)
            val row = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1,body).contentHash))
            assertEquals(listOf(identity), JSONArray(row.cardIdsJson).let { array -> (0 until array.length()).map { array.getString(it) } })
            val groups = f.user(f.requests.single { it.getString("model") == "stage2" }).getJSONArray("groups")
            assertEquals(2, groups.length())
            val maps = JSONObject(row.tempMapJson)
            assertEquals(identity, maps.getJSONObject("临时编号_1").getString("internalId"))
            assertEquals(identity, maps.getJSONObject("临时编号_2").getString("internalId"))
            assertTrue(f.room.cards.linksOfBook(f.bookKey).isEmpty())
        }
    }

    @Test fun publishedCardNumbersSurviveTailRollbackDeletionAndAssetRoundTrip() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            ready(f, 0, response(person(f, "常驻人物")), "常驻人物回家。")
            ready(f, 1, response(person(f, "后来人物")), "后来人物向前走去。")
            assertEquals(listOf(1, 2), f.room.cards.allCards(f.bookKey).map { it.cardNumber })
            f.room.builds.deleteChapters(f.bookKey, f.sourceKey, listOf(1), rollbackFrom = 1)
            assertEquals(3, f.room.chapters.nextCardNumber(f.bookKey))
            val manual = f.room.cards.createCard(f.bookKey, "手动拆出", "核心", "男", "青年", 0, emptyList())
            assertEquals(3, manual.cardNumber)
            f.maintenance.confirmDelete(f.maintenance.previewDelete(f.bookKey, listOf(manual.internalId)))
            assertEquals(4, f.room.chapters.nextCardNumber(f.bookKey))
            val exported = java.io.ByteArrayOutputStream()
            f.maintenance.exportBooksZip(listOf(f.bookKey), exported)
            assertTrue(f.maintenance.deleteBook(f.bookKey, "编号回归"))
            assertTrue(f.maintenance.importBooksZip(exported.toByteArray().inputStream()).first)
            assertEquals(4, f.room.chapters.nextCardNumber(f.bookKey))
            val created = f.room.cards.createCard(f.bookKey, "新来人物", "核心", "女", "青年", 0, emptyList())
            assertEquals("正式编号_4", created.cardId)
        }
    }

    @Test fun mergeProjectsHistoricalRelationsAndLinksWithoutLosingOtherPeopleOrUndoOrigins() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            fun relation(id: String, name: String, word: String) = JSONObject().put("targetId", id)
                .put("targetName", name).put("relation", word).put("reason", "$name 与$word").put("ev", JSONArray().put(1))
            val source = person(f, "旧称", 2).put("relations", JSONArray().put(relation("临时编号_3", "同伴", "朋友")))
                .put("linkedCards", JSONArray().put(JSONObject().put("id", "临时编号_4")
                    .put("label", "旧称(魔化)").put("reason", "同一人物的魔化异态").put("ev", JSONArray().put(1))))
            val altered = person(f, "旧称(魔化)", 4).put("linkedCards", JSONArray().put(JSONObject().put("id", "临时编号_2")
                .put("label", "旧称").put("reason", "同一人物的魔化异态").put("ev", JSONArray().put(1))))
            val observer = person(f, "旁观者", 5).put("relations", JSONArray()
                .put(relation("临时编号_1", "林砚", "认识"))
                .put(relation("临时编号_2", "旧称", "认识")))
            val body = "林砚旧称同伴旁观者同行旧称是同伴朋友旧称化为魔化面貌旧称(魔化)仍是旧称本人旁观者认识林砚与旧称"
            ready(f, 0, response(person(f, "林砚"), source, person(f, "同伴", 3), altered, observer), body)
            val original = f.room.cards.allCards(f.bookKey)
            ready(f, 1, revisions(seen("正式编号_2", "旧称").put("mergeInto",
                JSONObject().put("id", "正式编号_1").put("reason", "同一个人").put("ev", JSONArray().put(1)))), "旧称就是林砚。")
            val targetId = original[0].internalId
            val sourceId = original[1].internalId
            val friendId = original[2].internalId
            val alteredId = original[3].internalId
            val observerDoc = f.room.cards.document(requireNotNull(f.room.cards.card(original[4].internalId)))!!
            assertEquals(listOf(targetId), observerDoc.relations.map { it.targetId })
            val targetDoc = f.room.cards.document(requireNotNull(f.room.cards.card(targetId)))!!
            assertTrue(targetDoc.relations.any { it.targetId == friendId && it.relation == "朋友" })
            assertEquals(1, f.room.cards.linksOfCard(f.bookKey, targetId).size)
            assertEquals(1, f.room.cards.linksOfCard(f.bookKey, alteredId).size)
            assertEquals(setOf(targetId, alteredId), f.room.cards.linksOfBook(f.bookKey).single().let { setOf(it.lowCardId, it.highCardId) })
            val roster = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1,"旧称就是林砚。").contentHash))
            assertEquals(listOf(targetId), JSONArray(roster.cardIdsJson).let { array -> (0 until array.length()).map { array.getString(it) } })
            f.room.cards.unmerge(f.bookKey, sourceId)
            assertEquals(setOf(sourceId, alteredId), f.room.cards.linksOfBook(f.bookKey).single().let { setOf(it.lowCardId, it.highCardId) })
            assertEquals(2, f.room.cards.document(requireNotNull(f.room.cards.card(original[4].internalId)))!!.relations.size)
        }
    }

    @Test fun historyAppearancesResolveMergedIdsOncePerChapterAndMissingRosterUsesPastLastChapter() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            ready(f, 0, response(person(f, "林砚"), person(f, "林公子", 2)), "林砚向林公子走去。")
            val originals = f.room.cards.cards(f.bookKey)
            ready(f, 1, revisions(seen("正式编号_2", "林公子")), "林公子回来了。")
            f.room.cards.mergeCards(f.bookKey, originals[1].internalId, originals[0].internalId, "同人归并")
            val neverRostered = f.room.cards.createCard(f.bookKey, "手动人物", "核心", "男", "青年", 1, emptyList())
            val futureHead = neverRostered.copy(internalId = "future-head", cardNumber = 4, cardId = "正式编号_4", lastChapter = 5, currentChapter = 0)
            f.db.characterCardDao.upsertCard(futureHead)
            val corpus = f.room.cards.historyCorpus(f.bookKey, 2)
            val merged = corpus.single { it.internalId == originals[0].internalId }
            assertEquals(1, merged.lastAppearanceChapter)
            assertEquals(2, merged.appearanceCount)
            assertFalse(corpus.any { it.internalId == originals[1].internalId })
            assertEquals(-1, corpus.single { it.internalId == neverRostered.internalId }.lastAppearanceChapter)
            assertEquals(0, corpus.single { it.internalId == neverRostered.internalId }.appearanceCount)
            assertEquals(-1, corpus.single { it.internalId == futureHead.internalId }.lastAppearanceChapter)
        }
    }
    @Test fun voiceCopySelfReferenceDropsAndTwoCardCyclesRejectBeforeAnyPublication() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val self = response(person(f, "甲").put("voiceFrom", "临时编号_1"))
            assertNull(CardExtractionContract.decode(self, 2, emptyList()).extraction.newCards.single().voiceFrom)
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
            assertTrue(f.pipeline.ensureScript(f.input(text = "林砚又称林砚重建，他说道：“你好。”"), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            ready(f, 1, revisions(seen("正式编号_1", "林砚")))
            val original = f.room.cards.cards(f.bookKey).single()
            val segments = f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0)
            val voice = f.room.cards.voice(original.internalId)
            f.status = { if (it.getString("model") == "stage1") 401 else 200 }
            val firstGeneration = f.room.chapters.invalidateInFlight(f.bookKey)
            assertTrue(f.pipeline.ensureScript(f.input(text = "林砚又称林砚重建，他说道：“你好。”").copy(generation = firstGeneration, rebuildCards = true), AiPriority.P0_CURRENT) is ScriptOutcome.WaitingForModel)
            assertEquals("SCRIPT_READY", f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.state)
            assertEquals(segments, f.room.builds.segmentsOfChapter(f.bookKey, f.sourceKey, 0))
            assertEquals("CARDS_READY", f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash)?.status)
            f.status = { 200 }
            f.response = { request -> if (request.getString("model") == "stage1") response(person(f, "林砚重建").apply {
                getJSONObject("base").put("alias", JSONObject().put("value","林砚").put("ev",JSONArray().put(1)).put("reason","本章点明林砚又称林砚重建"))
            }) else f.defaultResponse(request) }
            val generation = f.room.chapters.invalidateInFlight(f.bookKey)
            val result = f.pipeline.ensureScript(f.input(text = "林砚又称林砚重建，他说道：“你好。”").copy(generation = generation, rebuildCards = true), AiPriority.P0_CURRENT)
            assertTrue(result.toString(), result is ScriptOutcome.Ready)
            val replacement = f.room.cards.cards(f.bookKey).single()
            assertEquals(original.internalId, replacement.internalId)
            assertEquals(original.cardId, replacement.cardId)
            val updated = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 0))
            assertEquals("SCRIPT_READY",updated.state)
            assertEquals("林砚重建", f.room.cards.versionsForBuild(f.bookKey, updated.cardBuildId).single().displayName)
            assertEquals(voice, f.room.cards.voice(original.internalId))
            assertEquals("CARDS_READY", f.room.chapters.publishedRow(f.bookKey, f.sourceKey, 1, f.input(1).contentHash)?.status)
            val later = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 1))
            assertEquals("CARDS_READY", later.state)
            assertTrue(JSONArray(later.reviewReasons).getJSONObject(0).getString("id") == original.internalId)
            assertEquals(later.cardBuildId, f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, f.input(1).contentHash)?.cardBuildId)
            assertEquals(original.internalId, f.room.cards.currentVersionsAt(f.bookKey, 1).single().internalCardId)
            assertEquals(1, replacement.currentChapter)
        }
    }

    @Test fun rebuildingThePrefixRetainsIndependentAppearanceWithoutRenamingTheOldScript() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val original = f.input(0, "林砚也叫沈青，他推开门。")
            assertTrue(f.pipeline.ensureScript(original, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val detail = fact("黑发").put("action", "add").put("ev", JSONArray().put(1))
            val rev = seen("正式编号_1", "林砚").put("detailUpdates", JSONObject().put("appearance", JSONArray().put(detail)))
            f.response = { if (it.getString("model") == "stage1") revisions(rev) else f.defaultResponse(it) }
            assertTrue(f.pipeline.ensureScript(f.input(1, "林砚一头黑发。"), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val later = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 1))
            val frozen = f.room.chapters.verifyPublishedScript(later)
            val changed = person(f, "沈青").apply { getJSONObject("base").put("alias", fact("林砚").put("ev", JSONArray().put(1))) }
            f.response = { if (it.getString("model") == "stage1") response(changed) else f.defaultResponse(it) }
            val result = f.pipeline.ensureScript(original.copy(rebuildCards = true, rebuildScript = true), AiPriority.P0_CURRENT)
            assertTrue(result.toString(), result is ScriptOutcome.Ready)
            val current = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 1))
            assertEquals(later, current.copy(reviewReasons = "[]"))
            assertTrue(JSONArray(current.reviewReasons).length() > 0)
            assertEquals(frozen, f.room.chapters.verifyPublishedScript(current))
            assertEquals(setOf("林砚"), frozen.segments.map { it.surfaceName }.toSet())
            val projected = f.room.cards.historyCorpus(f.bookKey, 2, f.sourceKey).single()
            assertEquals("沈青", projected.displayName)
            assertEquals(listOf("黑发"), projected.document.details.appearance.map { it.value })
            assertEquals(2, projected.appearanceCount)
            f.maintenance.snapshot(f.bookKey).checkRuntime()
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
            val owner = async(Dispatchers.IO) { f.pipeline.ensureScript(f.input().copy(generation = generation, rebuildCards = true), AiPriority.P0_CURRENT) }
            assertTrue(withContext(Dispatchers.IO) { arrived.await(8, TimeUnit.SECONDS) })
            try {
                f.planA.setOverride(f.bookKey, original.internalId, "name", "用户最新名", false, true)
                f.room.cards.updateDisplayName(f.bookKey, original.internalId, "用户最新名")
            } finally { release.countDown() }
            assertEquals(ScriptOutcome.Stale, withTimeout(15_000) { owner.await() })
            assertEquals("用户最新名", f.room.cards.card(original.internalId)?.displayName)
            assertEquals("SCRIPT_READY", f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.state)
        }
    }

    @Test fun manualBatchDeduplicatesAndRunsAscendingWithoutInvalidatingItsNextChapter() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..2)
            for (ch in 0..2) {
                val text = requireNotNull(f.textProvider.load(f.book,ch,false))
                val input = f.input(ch).copy(contentHash=text.contentHash,paragraphs=text.paragraphs)
                assertTrue(f.pipeline.ensureScript(input,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            }
            val before = f.room.builds.builds(f.bookKey,f.sourceKey)
            val plan = io.legado.app.domain.model.readaloud.v4.ChapterRerun.preview(f.book.bookUrl,f.bookKey,f.sourceKey,
                before,listOf(2,0,2,1),true,false)
            assertEquals(listOf(0,1,2),plan.parents.map { it.chapterIndex })
            f.requests.clear()
            val events = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(30_000) { f.coordinator.events.take(3).toList() }
            }
            f.coordinator.reanalyzeChapters(plan)
            for (row in before) assertNotEquals(row.publicationId, f.room.chapters.build(f.bookKey,f.sourceKey,row.chapterIndex)?.publicationId)
            assertEquals(listOf(0, 1, 2), events.await().map { it.chapterIndex })
            assertEquals(3, f.requests.count { it.getString("model") == "stage3" })
            for (ch in 0..2) assertEquals("SCRIPT_READY", f.room.chapters.build(f.bookKey, f.sourceKey, ch)?.state)
        }
    }

    @Test fun publishedFacialRevisionCreatesOnePendingVersionWithoutDirectorOrImageModels() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val first = person(f, "林砚").put("details", JSONObject().put("appearance", JSONArray().put(fact("黑发"))))
            ready(f, 0, response(first))
            val card = f.room.cards.cards(f.bookKey).single()
            val anchor = io.legado.app.data.entities.readaloud.RaVisualAssetEntity("frozen", f.bookKey, "portrait_base",
                card.internalId, 0, 0, styleCardId = "urban_modern", status = "READY", filePath = "old.webp", changeSummary = "黑发")
            assertTrue(f.visual.insertAsset(anchor))
            fun add(value: String) = revisions(seen(card.cardId, "林砚").put("detailUpdates",
                JSONObject().put("appearance", JSONArray().put(fact(value).put("ev", JSONArray().put(1)).put("action", "add")))))
            ready(f, 1, add("红色睡裙"), "林砚穿着红色睡裙。")
            assertEquals(listOf(anchor), f.visual.assetsOfBook(f.bookKey))
            ready(f, 2, add("面色苍白"), "林砚面色苍白。")
            ready(f, 3, revisions(seen(card.cardId, "林砚")))
            val rows = f.visual.assetsOfBook(f.bookKey)
            // S2 retains the exact facial fact but cannot create even a PENDING asset.
            assertEquals(listOf(anchor), rows)
            val version = requireNotNull(f.room.cards.versionAt(f.bookKey, card.internalId, 2))
            val face = requireNotNull(f.room.cards.decode(version.cardDocumentJson)).details.appearance.single { it.value == "面色苍白" }
            assertEquals(2, face.refs.single().chapterIndex)
            assertEquals(1, face.refs.single().sliceNo)
            assertEquals("林砚面色苍白。", f.db.chapterCardDao.slice(f.bookKey, version.cardBuildId, 1)?.text)
            assertTrue(f.portraitVisual.generateBasePortraitNow(f.bookKey,card.internalId,2,f.sourceKey).isFailure)
            assertEquals(listOf(anchor), f.visual.assetsOfBook(f.bookKey))
            assertEquals(0, f.imageScheduler.taskCount(f.bookKey))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun savingActorAndNarratorUpdatesRoomOverrideAndVisibleLinesBeforeReanalysis() = runBlocking {
        Dispatchers.setMain(kotlinx.coroutines.test.UnconfinedTestDispatcher())
        val store = androidx.lifecycle.ViewModelStore()
        try {
            CardFirstIntegrationFixture().use { f ->
                org.koin.core.context.loadKoinModules(org.koin.dsl.module {
                    single { f.catalog }; single { f.visual }; single { f.room.cards }
                    single<io.legado.app.domain.gateway.RaCharacterGateway> { io.legado.app.data.repository.RaCharacterRepository(f.room.cards) }
                    single<io.legado.app.domain.gateway.RaBuildGateway> { f.room.builds }
                    single<io.legado.app.domain.gateway.RaDirectionGateway> { io.legado.app.data.repository.RaDirectionRepository(f.db.raDirectionDao) }
                })
                assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
                val actor = f.room.cards.createCard(f.bookKey, "新演员", "核心", "女", "青年", 0, emptyList())
                val vm = io.legado.app.ui.ttssrv.BookManageViewModel()
                store.put("script", vm)
                vm.configure(f.book.bookUrl, true, 0)
                vm.load()
                val line = withTimeout(8000) { vm.uiState.first { it.lines.isNotEmpty() }.lines.first() }
                val id = requireNotNull(f.room.builds.getBuild(f.bookKey, f.sourceKey, 0)?.analysisId)
                f.db.raDirectionDao.upsertPlan(io.legado.app.data.entities.readaloud.RaDirectionPlanEntity(
                    "play-$id", id, f.bookKey, 0, "PLAYBACK_BASE", "READY"))
                for (name in listOf("新演员", "旁白")) {
                    val target = actor.internalId.takeIf { name != "旁白" }
                    vm.savePending(mapOf(0 to name), mapOf(0 to target.orEmpty()))
                    withTimeout(8000) { vm.uiState.first { it.lines.firstOrNull()?.speaker == name } }
                    val saved = requireNotNull(f.db.raBuildDao.segment(line.segmentId))
                    assertEquals(target, saved.characterId)
                    assertEquals(if (target == null) "" else name, saved.surfaceName)
                    assertEquals(if (target == null) "narrator" else "character", saved.roleType)
                    val override = f.room.builds.overrides(f.bookKey, 0).single { it.textHash == line.overrideKey }
                    assertEquals(target, override.characterId)
                    assertEquals(target == null, override.narrator)
                    assertEquals("STALE", f.db.raDirectionDao.plan(id, "PLAYBACK_BASE")?.status)
                }
                store.clear()
            }
        } finally { store.clear(); Dispatchers.resetMain() }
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
            val input = f.input(text = "林砚路过，无名人低语。风吹过山间。月色照着石阶。")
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
