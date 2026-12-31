package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import java.io.ByteArrayOutputStream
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
class DisguisePublicationRoomTest {
    private val front = AiPriority.P0_CURRENT
    private val fixture = JSONObject(requireNotNull(javaClass.getResourceAsStream("/task25/disguise.json")).bufferedReader().use { it.readText() })
    private val cases = fixture.getJSONArray("cases")
    private val lines = fixture.getJSONArray("chapter")
    private val text = List(lines.length()) { CanonicalSpeechParagraph(it,lines.getString(it),it*80) }
    private fun CardFirstIntegrationFixture.scene(ch: Int) = input(ch).copy(paragraphs=text,contentHash=SpeechIdentity.chapterContentHash(text))
    private fun revision(vararg ids: Int) = JSONObject().put("newCards",JSONArray()).put("revisions",JSONArray(ids.map { id ->
        JSONObject().put("id","正式编号_$id").put("appearanceEv",JSONArray().put(JSONObject().put("kind","提及")
            .put("slices",JSONArray().put(1)).put("reason","本章谈到护送车队的往事")))
    })).toString()
    private fun CardFirstIntegrationFixture.respond(raw: String, resolve: Boolean=false) {
        response = { req -> when (req.getString("model")) {
            "stage1" -> raw
            "stage2" -> {
                val groups = user(req).getJSONArray("groups")
                JSONObject().put("results",JSONArray(List(groups.length()) { i ->
                    val group = groups.getJSONObject(i)
                    val tmp = group.getString("tempId")
                    val main = resolve && tmp == "临时编号_1"
                    JSONObject().put("tempId",tmp).put("decision",if (main) "C" else "A")
                        .put("targetId",if (main) "正式编号_2" else JSONObject.NULL).put("linkedLabel","")
                        .put("reason",if (main) "本人的车队经历一致" else "其余候选并非同一人")
                })).toString()
            }
            else -> """{"lines":{"1":["旁白"],"2":["旁白"],"3":["正式编号_2","平静","如实回忆"],"4":["正式编号_2","平静","如实回忆"]}}"""
        } }
    }
    private suspend fun exercise(index: Int) {
        val case = cases.getJSONObject(index)
        val kind = case.getString("id")
        val outside = kind == "outside" || kind == "maskOnly"
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            f.config.save(f.config.load().copy(coreHistoryChapters=30))
            f.response = { req -> if (req.getString("model")=="stage1") f.newCardResponse("张三") else f.defaultResponse(req) }
            assertTrue(f.pipeline.ensureScript(f.input(0,"张三抵达北门。“稍等。”"),front) is ScriptOutcome.Ready)
            val actor = f.room.cards.cards(book).single().internalId
            RaCharacterRepository(f.room.cards).setDefaultVoice(actor,"张三原声","entry-z")
            val history = case.getJSONArray("history")
            if (history.length() == 2) {
                f.respond(f.newCardResponse("李四"))
                assertTrue(f.pipeline.ensureCards(f.input(1,"李四在门口。"),front) is CardsOutcome.Ready)
            } else if (history.length() == 3) {
                f.respond(cases.getJSONObject(0).getJSONObject("s1").toString())
                assertTrue(f.pipeline.ensureCards(f.scene(1),front) is CardsOutcome.Ready)
            }
            if (outside) {
                f.respond(if (kind=="maskOnly") revision(1,3) else revision(1))
                val setup = f.pipeline.ensureCards(f.input(4,"有人提到张三护送车队的往事。"),front)
                assertTrue("$kind $setup",setup is CardsOutcome.Ready)
                f.config.save(f.config.load().copy(coreHistoryChapters=1))
            }
            val before = f.maintenance.snapshot(book)
            before.checkRuntime()
            assertEquals(history.length(),before.cards.size)
            f.requests.clear()
            f.respond(case.getJSONObject("s1").toString(),outside)
            val result = f.pipeline.ensureScript(f.scene(5),front)
            assertTrue("$kind $result",result is ScriptOutcome.Ready)
            assertEquals(4,f.user(f.requests.last()).getInt("sliceCount"))
            val top = case.getJSONArray("top")
            val sent = f.user(f.requests.first()).getJSONArray("historyCards")
            assertEquals(kind,List(top.length()) { "正式编号_${top.getInt(it)}" }.toSet(),
                List(sent.length()) { sent.getJSONObject(it).getString("id") }.toSet())
            val stages = f.requests.map { it.getString("model") }
            assertEquals(kind,if (outside) listOf("stage1","stage2","stage3") else listOf("stage1","stage3"),stages)
            val after = f.maintenance.snapshot(book)
            after.checkRuntime()
            val pair = after.cards.filter { it.internalId != actor }.associate { it.displayName to it.internalId }
            assertEquals(kind,case.getInt("expectedNew"),after.cards.size-before.cards.size)
            assertEquals(setOf("李四","李四(伪装张三)"),pair.keys)
            val link = after.cardLinks.single()
            assertEquals(pair.values.toSet(),setOf(link.lowCardId,link.highCardId))
            assertEquals(before.cardVoices.single { it.internalCardId==actor },after.cardVoices.single { it.internalCardId==actor })
            assertEquals(before.cardChanges.filter { it.internalCardId==actor }.toSet(),after.cardChanges.filter { it.internalCardId==actor }.toSet())
            assertEquals(before.cardVersions.filter { it.internalCardId==actor }.toSet(),after.cardVersions.filter { it.internalCardId==actor }.toSet())
            assertEquals(before.segments,after.segments.filter { it.chapterIndex==0 })
            assertEquals(before.builds.single { it.chapterIndex==0 },after.builds.single { it.chapterIndex==0 })
            assertEquals(pair["李四"],after.segments.single { it.chapterIndex==5 && it.characterId!=null }.characterId)
            val actual = after.segments.filter { it.chapterIndex == 5 }.sortedBy { it.sliceNoStart }
            assertEquals(listOf(listOf(1),listOf(2),listOf(3,4)),actual.map(CardSegmentMerger::sliceNos))
            assertEquals(listOf(null,null,pair.getValue("李四")),actual.map { it.characterId })
            assertEquals(lines.getString(0)+lines.getString(1),actual.joinToString("") { it.text })
            assertEquals("先前护送车队时，他曾假扮张三。",actual.last().text)
            val scripts = f.user(f.requests.last()).getJSONArray("cards")
            assertEquals(setOf("正式编号_2","正式编号_3"),List(scripts.length()) { scripts.getJSONObject(it).getString("id") }.toSet())
            val zip = ByteArrayOutputStream()
            f.maintenance.exportBooksZip(listOf(book),zip)
            val preview = f.maintenance.previewBooksZip(zip.toByteArray().inputStream())
            val imported = f.maintenance.confirmImportBooksZip(preview.token)
            assertTrue(imported.second,imported.first)
            after.ledger().requireMatches(f.maintenance.snapshot(book).ledger())
            f.maintenance.deleteChapters(book,f.sourceKey,listOf(5))
            val light = f.maintenance.snapshot(book)
            assertEquals(after.cardLinks,light.cardLinks)
            assertEquals(before.segments,light.segments)
            light.checkRuntime()
            println("G41/G43/G47 $kind new=${after.cards.size-before.cards.size} edges=1 stages=$stages")
        }
    }
    @Test fun newPair() = runBlocking { exercise(0) }
    @Test fun mainAlreadyExists() = runBlocking { exercise(1) }
    @Test fun bothAlreadyExist() = runBlocking { exercise(2) }
    @Test fun mainOutsideWindow() = runBlocking { exercise(3) }
    @Test fun onlyMaskInWindow() = runBlocking { exercise(4) }
}
