package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.audio.AudioPlan
import io.legado.app.help.readaloud.audio.AudioPlanStore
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
    @Test fun submittedWrongTargetIsRejectedBeforeS3AndCorrectedRetryActuallyRuns() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            f.respond(f.newCardResponse("张三"))
            assertTrue(f.pipeline.ensureCards(f.input(0,"张三走到门口。"),front) is CardsOutcome.Ready)
            f.respond(f.newCardResponse("李四"))
            assertTrue(f.pipeline.ensureCards(f.input(1,"李四在大厅。"),front) is CardsOutcome.Ready)
            f.config.save(f.config.load().copy(coreHistoryChapters=1))
            val old = f.maintenance.snapshot(book)
            val raw = JSONObject(cases.getJSONObject(3).getJSONObject("s1").toString())
            val fresh = raw.getJSONArray("newCards")
            for (i in 0..1) fresh.getJSONObject(i).put("doubts",JSONArray().put(JSONObject()
                .put("value","车队中同名者待核").put("reason","叙述将两人分别列出").put("ev",JSONArray().put(1))))
            f.requests.clear()
            var mode = "B"
            f.respond(raw.toString(),true)
            val good = f.response
            f.response = { req ->
                val answer = good(req)
                if (req.getString("model") != "stage2" || mode=="A") answer else {
                    val json = JSONObject(answer)
                    val answers = json.getJSONArray("results")
                    for (i in 0 until answers.length()) {
                        val row = answers.getJSONObject(i)
                        if (row.getString("tempId")=="临时编号_2") row.put("decision",mode).put("targetId","正式编号_1")
                            .put("linkedLabel",if (mode=="B") "李四(伪装张三)" else "")
                    }
                    json.toString()
                }
            }
            for (branch in listOf("B","C")) {
                mode = branch
                val result = f.pipeline.ensureScript(f.scene(5),front)
                assertTrue(result.toString(),result is ScriptOutcome.Failed && result.reason.contains("伪装身份"))
                old.ledger().requireMatches(f.maintenance.snapshot(book).ledger())
                assertNull(f.room.chapters.build(book,f.sourceKey,5))
                assertEquals(0,f.requests.count { it.getString("model")=="stage3" })
            }
            mode = "A"
            val accepted = f.pipeline.ensureScript(f.scene(5),front)
            assertTrue(accepted.toString(),accepted is ScriptOutcome.Ready)
            val state = f.maintenance.snapshot(book)
            assertEquals(3,state.cards.size);assertEquals(1,state.cardLinks.size)
            assertEquals(3,f.requests.count { it.getString("model")=="stage2" })
            assertEquals(1,f.requests.count { it.getString("model")=="stage3" })
            state.checkRuntime()
        }
    }

    @Test fun liveDisguiseAndRealVictimSurviveReorderedTemporariesAndRepeatedManualSentence() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            f.response = { if (it.getString("model")=="stage1") f.newCardResponse("张三",true) else f.defaultResponse(it) }
            val rumor = f.input(0,"张三只听说有人模仿他的声音。").copy(nextText="后文李四假扮张三。")
            assertTrue(f.pipeline.ensureScript(rumor,front) is ScriptOutcome.Ready)
            val early = f.maintenance.snapshot(book)
            val victim = early.cards.single().internalId
            assertEquals("张三",early.cards.single().displayName)
            assertTrue(early.cardLinks.isEmpty());assertTrue(early.segments.all { it.characterId==victim })
            val words = listOf("李四假扮张三进门。","“请进。”","李四摘下面具。","“请进。”","真正的张三从后门走了进来。")
            val paragraphs = words.mapIndexed { i,s -> CanonicalSpeechParagraph(i,s,i*80) }
            val input = f.input(1).copy(paragraphs=paragraphs,contentHash=SpeechIdentity.chapterContentHash(paragraphs))
            assertEquals(words,ChapterSlicer.slice(paragraphs).map { it.text })
            val answer = JSONObject(cases.getJSONObject(0).getJSONObject("s1").toString())
            fun present(slice: Int,reason: String) = JSONArray().put(JSONObject().put("kind","出场").put("slices",JSONArray().put(slice)).put("reason",reason))
            val pair = answer.getJSONArray("newCards")
            pair.getJSONObject(0).put("appearanceEv",present(3,"李四摘下面具并回答"))
            pair.getJSONObject(1).put("appearanceEv",present(1,"李四戴着面具以张三身份迎客"))
            answer.put("revisions",JSONArray().put(JSONObject().put("id","正式编号_1").put("appearanceEv",present(5,"真张三独自从后门进来"))))
            f.requests.clear()
            f.response = { req -> when (req.getString("model")) {
                "stage1" -> answer.toString()
                "stage3" -> """{"lines":{"1":["旁白"],"2":["正式编号_3","平静","迎客"],"3":["旁白"],"4":["正式编号_2","平静","答复"],"5":["旁白"]}}"""
                else -> f.defaultResponse(req)
            } }
            val built = f.pipeline.ensureScript(input,front)
            assertTrue(built.toString(),built is ScriptOutcome.Ready)
            val initial = f.maintenance.snapshot(book)
            val ids = initial.cards.associate { it.displayName to it.internalId }
            val actor = ids.getValue("李四");val mask = ids.getValue("李四(伪装张三)")
            val link = initial.cardLinks.single()
            assertEquals(setOf(actor,mask),setOf(link.lowCardId,link.highCardId))
            val presence = initial.cardVersions.filter { it.chapterIndex==1 }.associate { v ->
                val entry = requireNotNull(f.room.cards.decode(v.cardDocumentJson)).chapterPresence.single()
                assertEquals("出场",entry.kind)
                v.internalCardId to entry.refs.single().sliceNo
            }
            assertEquals(mapOf(actor to 3,mask to 1,victim to 5),presence)
            suspend fun rows() = f.room.builds.segmentsOfChapter(book,f.sourceKey,1).filter { it.text==words[1] }.sortedBy { it.paragraphIndex }
            assertEquals(listOf(mask,actor),rows().map { it.characterId })
            val swapped = initial.copy(segments = initial.segments.map { segment ->
                if (segment.chapterIndex != 1 || segment.text != words[1]) segment else
                    segment.copy(characterId = if (segment.characterId == mask) actor else mask)
            })
            assertEquals(initial.segments.map { it.text }, swapped.segments.map { it.text })
            assertEquals(initial.segments.groupingBy { it.characterId }.eachCount(),
                swapped.segments.groupingBy { it.characterId }.eachCount())
            assertTrue(swapped.validateForImport().orEmpty().contains("第2章：台词归属或演绎不符"))
            initial.ledger().requireMatches(f.maintenance.snapshot(book).ledger())
            f.room.builds.assignSegments(book,1,listOf(rows().first().id),null,"",f.sourceKey)
            assertEquals(listOf(null,actor),rows().map { it.characterId })
            assertTrue(f.pipeline.ensureScript(input.copy(rebuildScript=true),front) is ScriptOutcome.Ready)
            assertEquals(listOf(null,actor),rows().map { it.characterId })
            answer.put("newCards",JSONArray().put(pair.getJSONObject(1)).put(pair.getJSONObject(0)))
            val rerun = f.pipeline.ensureScript(input.copy(rebuildCards=true,rebuildScript=true),front)
            assertTrue(rerun.toString(),rerun is ScriptOutcome.Ready)
            assertEquals(listOf("stage1","stage3","stage3","stage1","stage3"),f.requests.map { it.getString("model") })
            assertEquals(listOf(null,actor),rows().map { it.characterId })
            val current=f.maintenance.snapshot(book)
            assertEquals(ids,current.cards.associate { it.displayName to it.internalId })
            assertEquals(1,current.cardLinks.size)
            assertEquals(early.segments,current.segments.filter { it.chapterIndex==0 })
            assertEquals(early.builds.single(),current.builds.single { it.chapterIndex==0 })
            assertTrue(current.segmentOverrides.all { it.paragraphIndex==1 && it.sourceKey==f.sourceKey && it.chapterIndex==1 })
            current.checkRuntime();verifyReplay(f,current)
        }
    }

    @Test fun sharedOpeningKeepsItsLockedPortraitAudioAndWindowAcrossDatabaseReopen() = runBlocking {
        val name = "two-windows-${java.util.UUID.randomUUID()}.db"
        val alt = "https://second.test/source"
        val url = "https://second.test/novel"
        val opening = "张三在北门。“请等一下。”"
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        lateinit var before: ExportBookV8
        lateinit var saved: AudioPlan
        lateinit var picture: java.io.File
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        try {
            CardFirstIntegrationFixture(fileName=name).use { f ->
                val book=f.bookKey
                f.response={ req -> if(req.getString("model")=="stage1") f.newCardResponse("张三") else f.defaultResponse(req) }
                val input = f.input(0,opening)
                assertTrue(f.pipeline.ensureScript(input,front) is ScriptOutcome.Ready)
                val actor=f.room.cards.cards(book).single().internalId
                RaCharacterRepository(f.room.cards).setDefaultVoice(actor,"张三原声","entry-z")
                picture=java.io.File(f.base,"data/visual/$book/portraits/prior.png").apply { parentFile!!.mkdirs();writeBytes(png) }
                val asset=io.legado.app.data.entities.readaloud.RaVisualAssetEntity("manual-$actor",book,"portrait_base",actor,
                    styleCardId=io.legado.app.help.readaloud.visual.VisualStyleStore.DEFAULT,status="READY",filePath=picture.relativeTo(f.base).path,
                    width=1,height=1,modelId="user",source="user")
                assertTrue(f.visual.insertAsset(asset))
                f.room.cards.updatePortrait(actor,picture.absolutePath)
                f.identities.onSourceChanged(input.bookUrl,url,alt)
                f.requests.clear()
                val other = input.copy(bookUrl=url,sourceKey=alt)
                assertTrue(f.pipeline.ensureScript(other,front) is ScriptOutcome.Ready)
                assertTrue(f.requests.isEmpty())
                before=f.maintenance.snapshot(book)
                val shared = requireNotNull(before.builds.map { it.analysisId }.distinct().single())
                saved=AudioPlan(scriptHash=input.contentHash,analysisId=shared,directorRevision=7L)
                assertTrue(AudioPlanStore.save(book,input.bookUrl,0,saved))
                f.respond(cases.getJSONObject(0).getJSONObject("s1").toString())
                assertTrue(f.pipeline.ensureScript(f.scene(1),front) is ScriptOutcome.Ready)
                assertEquals(setOf("张三"),f.room.cards.historyCorpus(book,2,alt).map { it.displayName }.toSet())
                assertEquals(setOf("张三","李四","李四(伪装张三)"),f.room.cards.historyCorpus(book,2,f.sourceKey).map { it.displayName }.toSet())
            }
            CardFirstIntegrationFixture(fileName=name).use { f ->
                val book=f.bookKey
                assertEquals(before.bookKey,book)
                val input = f.input(0,opening)
                for (target in listOf(input.copy(bookUrl=url,sourceKey=alt),input)) {
                    val replay = f.pipeline.ensureScript(target,front)
                    assertTrue(replay is ScriptOutcome.Ready && replay.fromCache)
                    assertEquals(setOf("张三"),f.room.cards.historyCorpus(book,1,target.sourceKey).map { it.displayName }.toSet())
                }
                assertTrue(f.requests.isEmpty())
                f.respond(revision(1))
                val bChapter=f.input(1,"城门口的人又说起张三。").copy(bookUrl=url,sourceKey=alt)
                assertTrue(f.pipeline.ensureCards(bChapter,front) is CardsOutcome.Ready)
                val history=f.user(f.requests.single()).getJSONArray("historyCards")
                assertEquals(1,history.length());assertFalse(history.toString().contains("李四"))
                val after=f.maintenance.snapshot(book)
                val actor=before.cards.single().internalId
                assertEquals(before.visualAssets,after.visualAssets)
                assertArrayEquals(png,picture.readBytes())
                assertEquals(saved,AudioPlanStore.load(book,input.bookUrl,0))
                assertEquals(before.segments,after.segments.filter { it.chapterIndex==0 })
                assertEquals(before.directionLines.toSet(),after.directionLines.filter { it.planId=="line_${saved.analysisId}" }.toSet())
                assertEquals(before.cardVoices.single(),after.cardVoices.single { it.internalCardId==actor })
                assertEquals(before.cardChanges.toSet(),after.cardChanges.filter { it.chapterIndex==0 }.toSet())
                assertEquals(before.builds.toSet(),after.builds.filter { it.chapterIndex==0 }.toSet())
                assertEquals(1,after.cardLinks.size)
                after.checkRuntime()
                AudioPlanStore.deleteBook(book);picture.delete()
                Unit
            }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun independentPortableCopiesPreserveRetainedPeopleAndNeverResurrectRemovedLines() = runBlocking {
        val bytes = ByteArrayOutputStream()
        lateinit var original: ExportBookV8
        CardFirstIntegrationFixture().use { f ->
            f.response = { if (it.getString("model")=="stage1") f.newCardResponse("张三") else f.defaultResponse(it) }
            assertTrue(f.pipeline.ensureScript(f.input(0,"张三抵达北门。"),front) is ScriptOutcome.Ready)
            f.respond(cases.getJSONObject(0).getJSONObject("s1").toString())
            assertTrue(f.pipeline.ensureScript(f.scene(1),front) is ScriptOutcome.Ready)
            original=f.maintenance.snapshot(f.bookKey)
            assertTrue(f.maintenance.estimateExportSizeBytes(listOf(f.bookKey),BookZipExportOptions()).core>0)
            assertEquals(1,f.maintenance.exportBooksZip(listOf(f.bookKey),bytes))
        }
        val book=original.bookKey
        for (action in listOf("tail","person","book")) CardFirstIntegrationFixture().use { f ->
            val m=f.maintenance
            // The fixture normally seeds a URL with its own random book key. Import into an unowned URL.
            f.db.raBuildDao.deleteIdentity(f.book.bookUrl)
            assertTrue(f.db.characterCardDao.allCards(book).isEmpty())
            val preview=m.previewBooksZip(bytes.toByteArray().inputStream())
            val result=m.confirmImportBooksZip(preview.token)
            assertTrue(result.second,result.first)
            val start=m.snapshot(book)
            original.ledger().requireMatches(start.ledger())
            assertEquals(1,start.cardLinks.size)
            val victim=start.cards.single { it.displayName=="张三" }.internalId
            val actor=start.cards.single { it.displayName=="李四" }.internalId
            when (action) {
                "tail" -> {
                    m.deleteChapters(book,f.sourceKey,listOf(1),rollbackFrom=1)
                    val now=m.snapshot(book)
                    assertEquals(victim,now.cards.single().internalId);assertTrue(now.cardLinks.isEmpty())
                    assertEquals(start.cardNumberHighWaterMark,now.cardNumberHighWaterMark)
                    assertEquals(start.segments.filter { it.chapterIndex==0 },now.segments)
                    now.checkRuntime();verifyReplay(f,now)
                }
                "person" -> {
                    val request=m.previewDelete(book,listOf(actor))
                    m.confirmDelete(request)
                    val now=m.snapshot(book)
                    assertTrue(now.cards.none { it.internalId==actor });assertTrue(now.cardLinks.isEmpty())
                    val line=now.segments.single { it.text==start.segments.single { it.characterId==actor }.text }
                    assertNull(line.characterId);assertEquals("未指定角色",line.surfaceName)
                    assertEquals(victim,now.segments.single { it.chapterIndex==0 }.characterId)
                    now.checkRuntime();verifyReplay(f,now)
                }
                else -> {
                    assertTrue(m.deleteBook(book,"回读书"))
                    assertTrue(f.room.cards.cards(book).isEmpty());assertTrue(f.db.raBuildDao.allBuildsOf(book).isEmpty())
                    assertTrue(f.db.chapterCardDao.originals(book).isEmpty());assertTrue(f.room.cards.linksOfBook(book).isEmpty())
                }
            }
            assertTrue(f.requests.isEmpty())
        }
    }
}
