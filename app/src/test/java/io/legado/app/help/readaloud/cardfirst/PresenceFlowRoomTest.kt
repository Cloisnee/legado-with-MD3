package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PresenceFlowRoomTest {
    private val priority = AiPriority.P3_BACKGROUND
    private fun resource(name: String) = JSONObject(javaClass.getResourceAsStream("/r2/$name.json")!!.bufferedReader().use { it.readText() })
    private fun CardFirstIntegrationFixture.body(lines: List<String>): ChapterCardInput {
        var start = 0
        val parts = lines.mapIndexed { n, text -> CanonicalSpeechParagraph(n,text,start).also { start += text.length + 1 } }
        return input(1).copy(paragraphs = parts, contentHash = SpeechIdentity.chapterContentHash(parts), prevText = "昨日的林青")
    }
    private fun CardFirstIntegrationFixture.sent() = user(requests.last { it.getString("model") == "stage1" }).getJSONArray("historyCards")
    @Test fun everyCaseChecksTheNextNetworkWindowAndPersistedOp() = runBlocking {
        val fixture = resource("C_出场与变更")
        val cases = fixture.getJSONArray("cases")
        val lines = fixture.getJSONArray("rows")
        assertEquals(14,cases.length())
        repeat(cases.length()) { i ->
            val spec = cases.getJSONObject(i)
            val tag = spec.getString("id")
            CardFirstIntegrationFixture().use { f ->
                val book = f.bookKey
                val actor = f.room.cards.createCard(book,"林青","核心","男","青年",0,emptyList())
                val initial = requireNotNull(f.room.cards.document(actor)).copy(summary=CardText("林青，守桥人。"),portraitDesign="眉目平和",portraitSource="模型")
                f.db.characterCardDao.upsertCard(actor.copy(cardDocumentJson=f.room.cards.encode(initial)))
                f.witnessed(0,actor)
                f.config.save(f.config.load().copy(coreHistoryChapters=1))
                val body = f.body(List(lines.length()) { lines.getString(it) })
                assertEquals(4,ChapterSlicer.slice(body.paragraphs).size)
                f.response = { req -> if (req.getString("model")=="stage1")
                    JSONObject().put("revisions",JSONArray().put(spec.getJSONObject("revision"))).toString() else f.defaultResponse(req) }
                val result = f.pipeline.ensureCards(body,priority)
                assertTrue("$tag $result",result is CardsOutcome.Ready)
                assertEquals(tag,actor.cardId, f.sent().getJSONObject(0).getString("id"))
                assertEquals(CardPrompts.DEFAULT_S1, f.system(f.requests.first()))
                val id = actor.internalId
                suspend fun events() = f.room.cards.changesOfCard(book,id).filter { it.source=="ai" && it.chapterIndex==1 }
                suspend fun corpus() = f.room.cards.historyCorpus(book,2).single { it.internalId==id }
                var assigned: String? = null
                if (spec.has("s3")) {
                    assertTrue(events().isEmpty()); assertEquals(0,corpus().lastAppearanceChapter)
                    // No nominal actor is allowed to enter S3. This is the real, user-marked
                    // unassigned utterance path, not a fabricated S1 appearance.
                    assertTrue(f.pipeline.ensureScript(body,AiPriority.P0_CURRENT) is ScriptOutcome.Failed)
                    val cut = ChapterSlicer.slice(body.paragraphs).single { it.sliceNo == 4 }
                    f.room.builds.saveOverride(book,1,cut.paragraphIndex,
                        io.legado.app.domain.model.readaloud.spanOverrideKey(cut.text,cut.start,cut.end),null,false)
                    val outcome=f.pipeline.ensureScript(body,AiPriority.P0_CURRENT)
                    assertTrue(outcome.toString(),outcome is ScriptOutcome.Ready)
                    val line = f.room.builds.segmentsOfChapter(book,f.sourceKey,1).single { it.text == spec.getJSONObject("s3").getString("text") }
                    assertNull(line.characterId); assertEquals("[4]", line.sliceNosJson); assertEquals("未指定角色",line.surfaceName)
                    assigned = line.id
                    repeat(2) { f.room.builds.assignSegments(book,1,listOf(line.id),id,"林青") }
                    assertTrue((f.pipeline.ensureScript(body,AiPriority.P0_CURRENT) as ScriptOutcome.Ready).fromCache)
                }
                val changes = events()
                val hit = spec.getBoolean("refresh")
                assertEquals(tag, if (hit) 1 else 0,changes.size)
                assertEquals(tag,if (hit) 1 else 0,corpus().lastAppearanceChapter)
                assertEquals(tag,if (hit) 2 else 1,corpus().appearanceCount)
                if (hit) {
                    val change = changes.single()
                    assertEquals(tag,spec.getString("op"),change.op)
                    assertTrue(tag,change.reason.isNotBlank())
                    if (spec.has("change")) assertTrue(change.reason.contains(spec.getString("change")))
                    val v = requireNotNull(f.room.cards.versionAt(book,id,1))
                    val frozen = requireNotNull(f.room.cards.decode(v.cardDocumentJson))
                    assertEquals(tag,"林青，守桥人。",frozen.summary.text)
                    assertTrue(frozen.events.isEmpty())
                    val proof = frozen.chapterPresence.single()
                    assertEquals(if (assigned==null) "S1" else "S3",proof.source)
                    val ref = proof.refs.single()
                    assertEquals(if (assigned!=null) 4 else if (change.op=="MENTION") 2 else 1,ref.sliceNo)
                    assertEquals(lines.getString(ref.sliceNo-1),f.db.chapterCardDao.slice(v.cardBuildId,ref.sliceNo)?.text)
                } else assertNull(f.room.cards.versionAt(book,id,1))
                f.response = { """{"revisions":[],"newCards":[]}""" }
                assertTrue(f.pipeline.ensureCards(f.input(2,"风又吹过。"),priority) is CardsOutcome.Ready)
                val next = f.sent()
                assertEquals(tag,if (hit) 1 else 0,next.length())
                if (hit) assertEquals(actor.cardId,next.getJSONObject(0).getString("id"))
                assertFalse(next.toString().contains("chapterPresence"));assertFalse(next.toString().contains(id))
                if (assigned != null) {
                    f.room.builds.assignSegments(book,1,listOf(assigned),null,"旁白")
                    assertEquals(0,corpus().lastAppearanceChapter);assertEquals(1,corpus().appearanceCount)
                    assertTrue(events().isEmpty())
                }
                assertTrue(f.visual.assetsOfBook(book).isEmpty())
                println("C03 $tag next=${next.length()} op=${changes.singleOrNull()?.op} count=${changes.size}")
            }
        }
    }
    @Test fun manualPromotionsHaveConservativeSourcesAndNoInventedAppearance() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cards = f.room.cards
            for (kind in listOf("核心", "路人", "特殊")) {
                val row = cards.createCard(f.bookKey, "程小雨", kind, "女", "少年", 0, emptyList())
                suspend fun doc() = requireNotNull(cards.document(requireNotNull(cards.card(row.internalId))))
                assertEquals("保守兜底",doc().portraitSource)
                assertEquals("人形面容，保留自然中性神态，不添加未经确认的显著标记。",doc().portraitDesign)
                assertEquals(kind == "核心",doc().voiceDesign.isNotEmpty())
                cards.updateBase(f.bookKey,row.internalId,roleType="核心",bodyForm="非人形")
                assertEquals("保守兜底",doc().voiceSource);assertTrue(doc().voiceDesign.isNotBlank())
                assertTrue(doc().portraitDesign.startsWith("非人形主体"))
                cards.updateBase(f.bookKey,row.internalId,portraitDesign="绿眼睛")
                assertEquals("手动",doc().portraitSource);assertEquals("绿眼睛",doc().portraitDesign)
                assertTrue(doc().chapterPresence.isEmpty());assertNull(cards.voice(row.internalId))
            }
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty());assertTrue(f.requests.isEmpty())
        }
    }
    @Test fun canonicalFourteenSlicesPublishNineAndLeaveTheAbsentCardAlone() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val selected = mapOf(1 to "老奶奶",5 to "赵六",10 to "王五",12 to "孙七")
            val cards = selected.map { (num,name) ->
                f.room.cards.rememberCardNumber(f.bookKey,num-1)
                val head = f.room.cards.createCard(f.bookKey,name,if(num==1) "路人" else "核心",if(num==1) "女" else "男",
                    when(num) {1->"老年";5->"少年";12->"中年";else->"青年"},0,emptyList())
                assertEquals(num,head.cardNumber)
                val doc = requireNotNull(f.room.cards.document(head))
                val updated = when(num) {
                    1 -> doc.copy(details = CardDetails(identity=listOf(CardFact("家政人员","原文"))), doubts=listOf(CardFact("附身","待解")))
                    5 -> doc.copy(details = CardDetails(identity=listOf(CardFact("学生","原文"))))
                    else -> doc
                }
                head.copy(cardDocumentJson=f.room.cards.encode(updated)).also { f.db.characterCardDao.upsertCard(it) }
            }
            f.witnessed(0,*cards.toTypedArray())
            val rows = resource("S1_14片原文").getJSONArray("rows")
            val input = f.body(List(14) { rows.getJSONArray(it).getString(1) })
            f.response = { req -> check(req.getString("model")=="stage1"); resource("S1_完整标准答卷").toString() }
            val result = f.pipeline.ensureCards(input,priority)
            assertTrue(result.toString(),result is CardsOutcome.Ready)
            val sent = f.sent()
            assertEquals(cards.map { it.cardId }.toSet(), List(sent.length()) { sent.getJSONObject(it).getString("id") }.toSet())
            val published = f.room.cards.currentVersionsAt(f.bookKey,1)
            assertEquals(9,published.size)
            val added = published.filterNot { v -> v.internalCardId in cards.map { it.internalId } }
            val docs = added.map { requireNotNull(f.room.cards.decode(it.cardDocumentJson)) }
            assertEquals(6,docs.size);assertEquals(6,docs.count { it.portraitDesign.isNotBlank() })
            assertEquals(4,docs.count { it.voiceDesign.isNotBlank() })
            assertEquals(cards[2].internalId, docs.single { it.base.name.value=="王五(魔化)" }.voiceFrom)
            assertEquals(2,published.count { it.displayName.startsWith("赵六") })
            assertEquals("张晓梅",f.room.cards.card(cards.first().internalId)?.displayName)
            assertEquals(0,f.room.cards.historyCorpus(f.bookKey,2).single { it.internalId==cards.last().internalId }.lastAppearanceChapter)
            for (version in published) {
                val ref = requireNotNull(f.room.cards.decode(version.cardDocumentJson)).chapterPresence.single().refs.single()
                assertEquals(input.contentHash,ref.contentHash)
                assertEquals(rows.getJSONArray(ref.sliceNo-1).getString(1),f.db.chapterCardDao.slice(version.cardBuildId,ref.sliceNo)?.text)
            }
            assertTrue(f.room.cards.voicesOfBook(f.bookKey).isEmpty())
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            println("C02 rows=14 revisions=3 added=${added.size} verified=${published.size}")
        }
    }
}
